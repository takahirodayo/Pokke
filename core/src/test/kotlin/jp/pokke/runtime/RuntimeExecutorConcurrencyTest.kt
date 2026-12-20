package jp.pokke.runtime

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Executor concurrency audit (2026-12-20, HEAD 3c6ce148): the same
 * AdmissionResult executed from multiple threads, multiple Effects whose
 * DispatchStarted records could be appended out of EffectSequence order,
 * and retryOutcomeAppend racing normal execution / itself.
 *
 * Every test asserts the safety contract only (Host at most once per
 * Effect, no duplicate Started/Outcome, Started in EffectSequence order,
 * restart Replay succeeds), so each one fails on the pre-fix Executor for
 * the reason named in its comment. Fake ports prove JVM contract only,
 * never real Provider durability.
 */
class RuntimeExecutorConcurrencyTest {
    private val model = ModelRef("tiny-model", "v1", "a".repeat(64))
    private val run1 = RuntimeRunId("run-1")
    private val epoch = RuntimeEpochId(run1, 1)
    private val openId = OperationId(run1, 1)
    private val generation = GenerationId(run1, 1)

    /**
     * Thread-safe Trace fake. Hooks run OUTSIDE the fake's lock, before the
     * record is stored, so a test can hold one append in flight while a
     * second thread races it -- exactly the interleaving a real Provider
     * could produce.
     */
    private class ConcurrentTracePort : RuntimeTracePort {
        private val lock = Any()
        private val entries = mutableListOf<DispatchHistoryEntry>()
        val startedAttempts = AtomicInteger(0)
        val outcomeAttempts = AtomicInteger(0)
        val startedResultQueue = ConcurrentLinkedQueue<TraceAppendResult>()
        val outcomeResultQueue = ConcurrentLinkedQueue<TraceAppendResult>()
        @Volatile var beforeStartedRecord: ((DispatchStartedRecord) -> Unit)? = null
        @Volatile var beforeOutcomeRecord: ((DispatchOutcomeRecord) -> Unit)? = null
        @Volatile var afterStartedRecord: ((DispatchStartedRecord) -> Unit)? = null
        @Volatile var afterOutcomeRecord: ((DispatchOutcomeRecord) -> Unit)? = null
        private val riskAcceptances = mutableListOf<RiskAcceptanceRecord>()

        override fun appendDispatchStarted(
            record: DispatchStartedRecord,
        ): TraceAppendResult {
            startedAttempts.incrementAndGet()
            val result = startedResultQueue.poll() ?: TraceAppendResult.COMMITTED
            if (result != TraceAppendResult.COMMITTED) return result
            beforeStartedRecord?.invoke(record)
            synchronized(lock) { entries += DispatchHistoryEntry.Started(record) }
            afterStartedRecord?.invoke(record)
            return result
        }

        override fun appendDispatchOutcome(
            record: DispatchOutcomeRecord,
        ): TraceAppendResult {
            outcomeAttempts.incrementAndGet()
            val result = outcomeResultQueue.poll() ?: TraceAppendResult.COMMITTED
            if (result != TraceAppendResult.COMMITTED) return result
            beforeOutcomeRecord?.invoke(record)
            synchronized(lock) { entries += DispatchHistoryEntry.Outcome(record) }
            afterOutcomeRecord?.invoke(record)
            return result
        }

        override fun appendDispatchResolution(
            record: DispatchResolutionRecord,
        ): TraceAppendResult {
            synchronized(lock) { entries += DispatchHistoryEntry.Resolution(record) }
            return TraceAppendResult.COMMITTED
        }

        override fun appendRiskAcceptance(
            record: RiskAcceptanceRecord,
        ): TraceAppendResult {
            synchronized(lock) {
                riskAcceptances += record
                entries += DispatchHistoryEntry.RiskAcceptance(record)
            }
            return TraceAppendResult.COMMITTED
        }

        override fun verifyRiskAcceptance(record: RiskAcceptanceRecord): Boolean =
            synchronized(lock) { record in riskAcceptances }

        override fun loadDispatchHistory(): DispatchHistory =
            synchronized(lock) { DispatchHistory(entries.toList()) }

        fun startedSequences(): List<Long> = loadDispatchHistory().entries
            .filterIsInstance<DispatchHistoryEntry.Started>()
            .map { it.record.effectSequence }

        fun outcomeSequences(): List<Long> = loadDispatchHistory().entries
            .filterIsInstance<DispatchHistoryEntry.Outcome>()
            .map { it.record.effectSequence }
    }

    /** Host counting calls per kind; [onGenerate] may block or re-enter. */
    private class CountingHost(
        var onGenerate: (RuntimeEffect.Generate) -> RuntimeIngress? = { effect ->
            RuntimeIngress.SdkEventObserved(
                effect.epoch, GenerationEvent.Started(effect.generationId),
            )
        },
    ) : RuntimeHostBoundary {
        val calls = ConcurrentLinkedQueue<String>()
        fun count(kind: String): Int = calls.count { it == kind }
        override fun execute(effect: RuntimeEffect): RuntimeIngress? {
            calls += effect::class.simpleName ?: "?"
            return when (effect) {
                is RuntimeEffect.Open ->
                    RuntimeIngress.OpenSucceeded(effect.epoch, effect.operationId)
                is RuntimeEffect.Generate -> onGenerate(effect)
                else -> null
            }
        }
    }

    private fun openedExecutor(
        trace: ConcurrentTracePort,
        host: CountingHost,
    ): Pair<RuntimeAdmission, RuntimeEffectExecutor> {
        val gate = DurableDispatchGate(trace, host, run1)
        val admission = RuntimeAdmission(
            PipelineState(runId = run1),
            riskAcceptanceVerifier = gate.riskAcceptanceVerifier(),
            monotonicMillis = { 1_000L },
        )
        val executor = RuntimeEffectExecutor(admission, gate)
        val result = executor.admitAndExecute(
            RuntimeIngress.OpenRequested(epoch, openId, model),
        )
        assertEquals(false, result.halted)
        assertEquals(PipelinePhase.READY, admission.snapshot().phase)
        return admission to executor
    }

    private class Async<T>(private val body: () -> T) {
        private val result = AtomicReference<T?>()
        private val failure = AtomicReference<Throwable?>()
        /** Counted down as the worker's first action, before [body]. */
        val started = CountDownLatch(1)
        val thread: Thread = Thread {
            started.countDown()
            try {
                result.set(body())
            } catch (thrown: Throwable) {
                failure.set(thrown)
            }
        }.apply { isDaemon = true }

        fun start(): Async<T> = apply { thread.start() }

        /**
         * Assert only that the worker thread was scheduled and counted
         * down [started] immediately before invoking [body]; a timeout
         * fails the test instead of letting a race pass unexercised.
         * This does NOT prove the worker entered the code under test,
         * reached a lock, or contended anything: lock contention is
         * proven separately by awaiting the WAITING (parked) state via
         * `awaitParkedOnLock` in the test class.
         */
        fun awaitStarted() {
            assertTrue(
                started.await(10, TimeUnit.SECONDS),
                "worker thread did not start",
            )
        }

        fun join(): T {
            thread.join(TimeUnit.SECONDS.toMillis(10))
            if (thread.isAlive) fail("worker thread did not finish (deadlock?)")
            failure.get()?.let { throw AssertionError("worker failed", it) }
            @Suppress("UNCHECKED_CAST")
            return result.get() as T
        }
    }

    /**
     * Poll [condition] for up to [timeoutMillis]; returns whether it became
     * true. This is a positive synchronization primitive only: callers
     * must assertTrue on the result so a condition that is never reached
     * fails the test. It must not be used as a bounded negative window
     * (assertFalse after a fixed sleep), which proves nothing about
     * whether the racing worker ever reached the contended lock.
     */
    private fun awaitCondition(
        timeoutMillis: Long = 10_000,
        condition: () -> Boolean,
    ): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(5)
        }
        return condition()
    }

    /**
     * Positive proof that this worker reached and parked on the contended
     * fair [java.util.concurrent.locks.ReentrantLock] (Executor execution
     * lock or Gate lock): its thread state becomes WAITING
     * (LockSupport.park inside lock acquisition). In each race test the
     * competing worker's only blocking point before the invariant check
     * is that lock acquisition, so WAITING there means it is queued
     * behind the in-flight boundary and cannot have dispatched, appended,
     * or observed intermediate hold/ledger state. A timeout is a test
     * failure (assertTrue), never a pass. Note the converse is not
     * claimed: WAITING alone does not identify which lock in general --
     * that identification comes from the test setup, where no other
     * blocking call precedes the lock.
     */
    private fun Async<*>.awaitParkedOnLock(description: String) {
        assertTrue(
            awaitCondition { thread.state == Thread.State.WAITING },
            "$description did not park on the contended lock " +
                "(state=${thread.state})",
        )
        assertTrue(thread.isAlive, "$description must still be blocked")
    }

    // Race 1: same AdmissionResult from two threads. Pre-fix both pass the
    // PENDING_REPORT ledger check while the first Host call is in flight,
    // so Host runs twice and Started/Outcome are duplicated.
    @Test
    fun same_admission_result_concurrent_execute_runs_host_at_most_once() {
        val trace = ConcurrentTracePort()
        val hostEntered = CountDownLatch(1)
        val releaseHost = CountDownLatch(1)
        val host = CountingHost { effect ->
            hostEntered.countDown()
            releaseHost.await(10, TimeUnit.SECONDS)
            RuntimeIngress.SdkEventObserved(
                effect.epoch, GenerationEvent.Started(effect.generationId),
            )
        }
        val (admission, executor) = openedExecutor(trace, host)
        val batch = admission.admit(
            RuntimeIngress.GenerationRequested(
                epoch, generation, GenerationRequest("prompt", 128),
            ),
        )
        assertEquals(1, batch.effects.size)

        val first = Async { executor.executeAdmitted(batch) }.start()
        val second: Async<RuntimeExecutionResult>
        try {
            assertTrue(hostEntered.await(10, TimeUnit.SECONDS), "first Host call")
            second = Async { executor.executeAdmitted(batch) }.start()
            second.awaitStarted()
            // Positive synchronization: the second worker must park on the
            // execution lock behind the in-flight Host call. Only then is
            // the invariant check meaningful: it cannot have entered Host,
            // appended Started/Outcome, or seen the ledger transition.
            second.awaitParkedOnLock("second executeAdmitted")
            assertEquals(1, host.count("Generate"), "no concurrent Host entry")
            assertEquals(listOf(1L, 2L), trace.startedSequences())
            assertEquals(listOf(1L), trace.outcomeSequences())
            assertEquals(
                DispatchRecordStatus.PENDING_REPORT,
                admission.snapshot().dispatchLedger[1].status,
                "ledger must not transition before the first report",
            )
        } finally {
            releaseHost.countDown()
        }
        val results = listOf(first.join(), second.join())

        assertEquals(1, host.count("Generate"), "Host must run at most once")
        assertEquals(listOf(1L, 2L), trace.startedSequences())
        assertEquals(listOf(1L, 2L), trace.outcomeSequences())
        assertEquals(1, results.count { !it.halted }, "exactly one execution wins")
        assertEquals(1, results.count { it.halted }, "the loser halts, no dispatch")
        // Restart Replay over the produced history must succeed.
        val replayed = DispatchLedgerReplay.replay(trace.loadDispatchHistory())
        assertEquals(3L, replayed.nextEffectSequence)
        assertTrue(admission.snapshot().startedObserved)
    }

    // Race 2a: admitAndExecute from two threads. Pre-fix admission and
    // execution are not atomic: thread A admits seq2 but its Started append
    // is still in flight while thread B admits seq3 and appends Started
    // first, so the authoritative history is 1,3,2 and Replay fails.
    @Test
    fun concurrent_admit_and_execute_keeps_started_in_sequence_order() {
        val trace = ConcurrentTracePort()
        val host = CountingHost()
        val (admission, executor) = openedExecutor(trace, host)

        val startedAppendEntered = CountDownLatch(1)
        val releaseStartedAppend = CountDownLatch(1)
        val blockOnce = AtomicBoolean(true)
        trace.beforeStartedRecord = { record ->
            if (record.effectSequence == 2L && blockOnce.compareAndSet(true, false)) {
                startedAppendEntered.countDown()
                releaseStartedAppend.await(10, TimeUnit.SECONDS)
            }
        }

        val generate = Async {
            executor.admitAndExecute(
                RuntimeIngress.GenerationRequested(
                    epoch, generation, GenerationRequest("prompt", 128),
                ),
            )
        }.start()
        val cancel: Async<RuntimeExecutionResult>
        try {
            assertTrue(
                startedAppendEntered.await(10, TimeUnit.SECONDS),
                "seq2 Started append in flight",
            )
            cancel = Async {
                executor.admitAndExecute(
                    RuntimeIngress.CancelRequested(epoch, generation),
                )
            }.start()
            cancel.awaitStarted()
            // Positive synchronization: Cancel must park on the execution
            // lock, so it cannot even be admitted (no seq3 ledger record)
            // or append Started before seq2 lands.
            cancel.awaitParkedOnLock("concurrent Cancel admitAndExecute")
            assertEquals(listOf(1L), trace.startedSequences())
            assertEquals(0, host.count("Cancel"))
            assertEquals(
                2, admission.snapshot().dispatchLedger.size,
                "Cancel must not be admitted while seq2 is in flight",
            )
        } finally {
            releaseStartedAppend.countDown()
        }
        val generateResult = generate.join()
        val cancelResult = cancel.join()

        assertEquals(false, generateResult.halted)
        assertEquals(false, cancelResult.halted)
        assertEquals(1, host.count("Generate"))
        assertEquals(1, host.count("Cancel"))
        assertEquals(
            listOf(1L, 2L, 3L), trace.startedSequences(),
            "Started records must be appended in EffectSequence order",
        )
        assertEquals(listOf(1L, 2L, 3L), trace.outcomeSequences())
        val replayed = DispatchLedgerReplay.replay(trace.loadDispatchHistory())
        assertEquals(4L, replayed.nextEffectSequence)
    }

    // Race 2b: pre-admitted Effects executed out of order (seq3 before
    // seq2), including after a proven NotCommitted seq2. The Executor must
    // refuse the out-of-order dispatch without Host call or append, so the
    // caller can retry in order; it must never append Started 3 before 2.
    @Test
    fun out_of_order_execute_admitted_is_refused_until_earlier_effect_runs() {
        val trace = ConcurrentTracePort()
        val host = CountingHost()
        val (admission, executor) = openedExecutor(trace, host)
        val generate = admission.admit(
            RuntimeIngress.GenerationRequested(
                epoch, generation, GenerationRequest("prompt", 128),
            ),
        )
        val cancel = admission.admit(RuntimeIngress.CancelRequested(epoch, generation))

        val early = executor.executeAdmitted(cancel)
        assertTrue(early.halted, "seq3 before seq2 must halt")
        assertEquals(
            2L,
            assertIs<DurableDispatchResult.BlockedOutOfOrder>(
                early.dispatchResults.single(),
            ).expectedEffectSequence,
        )
        assertEquals(0, host.count("Cancel"), "out-of-order Host must not run")
        assertEquals(listOf(1L), trace.startedSequences(), "nothing appended")

        // A proven NotCommitted seq2 does not advance the order either:
        // seq3 stays refused until seq2 is retried successfully.
        trace.startedResultQueue += TraceAppendResult.NOT_COMMITTED
        assertTrue(executor.executeAdmitted(generate).halted)
        assertEquals(0, host.count("Generate"))
        val blockedCancel = executor.executeAdmitted(cancel)
        assertTrue(blockedCancel.halted)
        assertIs<DurableDispatchResult.BlockedOutOfOrder>(
            blockedCancel.dispatchResults.single(),
        )
        assertEquals(0, host.count("Cancel"))
        assertEquals(listOf(1L), trace.startedSequences())

        assertEquals(false, executor.executeAdmitted(generate).halted)
        assertEquals(false, executor.executeAdmitted(cancel).halted)
        assertEquals(1, host.count("Generate"))
        assertEquals(1, host.count("Cancel"))
        assertEquals(listOf(1L, 2L, 3L), trace.startedSequences())
        assertEquals(listOf(1L, 2L, 3L), trace.outcomeSequences())
        val replayed = DispatchLedgerReplay.replay(trace.loadDispatchHistory())
        assertEquals(4L, replayed.nextEffectSequence)
    }

    // Race 3: retryOutcomeAppend racing itself and normal execution.
    // Pre-fix two retries both see the held entry and both append the
    // Outcome, duplicating it in the authoritative history.
    @Test
    fun concurrent_retry_outcome_append_appends_outcome_at_most_once() {
        val trace = ConcurrentTracePort()
        val host = CountingHost()
        val (admission, executor) = openedExecutor(trace, host)
        val generate = admission.admit(
            RuntimeIngress.GenerationRequested(
                epoch, generation, GenerationRequest("prompt", 128),
            ),
        )
        val cancel = admission.admit(RuntimeIngress.CancelRequested(epoch, generation))
        val batch = RuntimeAdmissionResult(
            PipelineAdmission.Accepted(admission.snapshot()),
            generate.effects + cancel.effects,
        )
        trace.outcomeResultQueue += TraceAppendResult.NOT_COMMITTED
        val halted = executor.executeAdmitted(batch)
        assertTrue(halted.halted)
        assertEquals(1, host.count("Generate"))
        assertEquals(0, host.count("Cancel"))
        val held = executor.unresolvedDispatches.single()
        assertEquals(
            UnresolvedDispatchKind.OUTCOME_APPEND_NOT_COMMITTED, held.kind,
        )

        val outcomeAppendEntered = CountDownLatch(1)
        val releaseOutcomeAppend = CountDownLatch(1)
        val blockOnce = AtomicBoolean(true)
        trace.beforeOutcomeRecord = { record ->
            if (record.effectSequence == 2L && blockOnce.compareAndSet(true, false)) {
                outcomeAppendEntered.countDown()
                releaseOutcomeAppend.await(10, TimeUnit.SECONDS)
            }
        }

        val retryA = Async { executor.retryOutcomeAppend(held.target) }.start()
        val retryB: Async<TraceAppendResult?>
        val executeAgain: Async<RuntimeExecutionResult>
        try {
            assertTrue(
                outcomeAppendEntered.await(10, TimeUnit.SECONDS),
                "first retry append in flight",
            )
            retryB = Async { executor.retryOutcomeAppend(held.target) }.start()
            executeAgain = Async { executor.executeAdmitted(batch) }.start()
            retryB.awaitStarted()
            executeAgain.awaitStarted()
            // Positive synchronization: both racers must park on the
            // execution lock behind the in-flight retry append. Only then
            // check that no duplicate Outcome, dispatch, or ledger
            // transition is observable mid-boundary.
            retryB.awaitParkedOnLock("second retryOutcomeAppend")
            executeAgain.awaitParkedOnLock("concurrent executeAdmitted")
            assertEquals(
                listOf(1L), trace.outcomeSequences(),
                "no duplicate Outcome appended concurrently",
            )
            assertEquals(listOf(1L, 2L), trace.startedSequences())
            assertEquals(1, host.count("Generate"))
            assertEquals(0, host.count("Cancel"))
            assertEquals(
                DispatchRecordStatus.PENDING_REPORT,
                admission.snapshot().dispatchLedger[1].status,
                "ledger must not transition before the retry report",
            )
        } finally {
            releaseOutcomeAppend.countDown()
        }
        val retryResults = listOf(retryA.join(), retryB.join())
        val executeResult = executeAgain.join()

        assertEquals(
            1, retryResults.count { it == TraceAppendResult.COMMITTED },
            "exactly one retry commits the Outcome",
        )
        assertEquals(
            1, retryResults.count { it == null },
            "the losing retry finds nothing held",
        )
        assertTrue(executeResult.halted, "normal execution never re-dispatches")
        assertEquals(1, host.count("Generate"), "Host must run at most once")
        assertEquals(0, host.count("Cancel"))
        assertEquals(listOf(1L, 2L), trace.startedSequences())
        assertEquals(
            listOf(1L, 2L), trace.outcomeSequences(),
            "Outcome must not be duplicated",
        )
        assertTrue(executor.unresolvedDispatches.isEmpty())
        assertEquals(
            DispatchRecordStatus.DISPATCHED,
            admission.snapshot().dispatchLedger[1].status,
        )
        val replayed = DispatchLedgerReplay.replay(trace.loadDispatchHistory())
        assertEquals(3L, replayed.nextEffectSequence)
    }

    // Re-entrancy: a Host callback that re-enters the Executor with the
    // same batch while its own dispatch is in flight must not dispatch
    // the Effect a second time, and must not convert the in-flight
    // claim into an unresolved hold: after the outer boundary completes
    // normally, Admission DISPATCHED and an empty unresolved set must
    // agree. (Other threads block on the execution lock; the same
    // thread is refused by the in-progress boundary check, before the
    // claimed-target hold conversion.)
    @Test
    fun host_reentering_executor_with_same_batch_does_not_redispatch() {
        val trace = ConcurrentTracePort()
        val host = CountingHost()
        val (admission, executor) = openedExecutor(trace, host)
        val batch = admission.admit(
            RuntimeIngress.GenerationRequested(
                epoch, generation, GenerationRequest("prompt", 128),
            ),
        )
        val nestedResult = AtomicReference<RuntimeExecutionResult?>()
        val reentered = AtomicBoolean(false)
        host.onGenerate = { effect ->
            if (reentered.compareAndSet(false, true)) {
                nestedResult.set(executor.executeAdmitted(batch))
            }
            RuntimeIngress.SdkEventObserved(
                effect.epoch, GenerationEvent.Started(effect.generationId),
            )
        }

        val result = executor.executeAdmitted(batch)
        assertEquals(false, result.halted)
        assertEquals(1, host.count("Generate"), "Host must run at most once")
        assertTrue(nestedResult.get()?.halted == true, "nested execution halts")
        assertIs<DurableDispatchResult.BlockedOutOfOrder>(
            nestedResult.get()!!.dispatchResults.single(),
            "nested re-entry is refused by the in-progress boundary",
        )
        assertTrue(
            nestedResult.get()!!.unresolvedDispatches.isEmpty(),
            "nested re-entry must not create an unresolved hold",
        )
        assertTrue(
            executor.unresolvedDispatches.isEmpty(),
            "no hold may remain after normal outer completion",
        )
        assertEquals(
            DispatchRecordStatus.DISPATCHED,
            admission.snapshot().dispatchLedger[1].status,
        )
        assertEquals(listOf(1L, 2L), trace.startedSequences())
        assertEquals(listOf(1L, 2L), trace.outcomeSequences())
        val replayed = DispatchLedgerReplay.replay(trace.loadDispatchHistory())
        assertEquals(3L, replayed.nextEffectSequence)
    }

    /** JVM Error (not Exception): must propagate, never be converted. */
    private class SimulatedJvmError : Error("simulated JVM Error")

    private fun generateAndCancel(
        admission: RuntimeAdmission,
    ): Pair<RuntimeAdmissionResult, RuntimeAdmissionResult> {
        val generate = admission.admit(
            RuntimeIngress.GenerationRequested(
                epoch, generation, GenerationRequest("prompt", 128),
            ),
        )
        val cancel = admission.admit(RuntimeIngress.CancelRequested(epoch, generation))
        return generate to cancel
    }

    // JVM Error from the Host: Started is COMMITTED and the Host may have
    // dispatched, so after the Error propagates the same Effect (and any
    // later sequence, whose Started order is now ambiguous) must never be
    // dispatched again through this Executor. Restart Replay reconciles
    // Started-without-Outcome as UNKNOWN_UNRESOLVED.
    @Test
    fun host_jvm_error_propagates_and_effect_is_never_redispatched() {
        val trace = ConcurrentTracePort()
        val host = CountingHost()
        val (admission, executor) = openedExecutor(trace, host)
        val (generate, cancel) = generateAndCancel(admission)
        val error = SimulatedJvmError()
        host.onGenerate = { throw error }

        val thrown = try {
            executor.executeAdmitted(generate)
            null
        } catch (caught: SimulatedJvmError) {
            caught
        }
        assertSame(error, thrown, "the same Error instance must propagate")
        assertEquals(1, host.count("Generate"))
        assertEquals(listOf(1L, 2L), trace.startedSequences())
        assertEquals(listOf(1L), trace.outcomeSequences())
        assertEquals(
            listOf(UnresolvedDispatchKind.EXECUTION_ERROR_UNKNOWN),
            executor.unresolvedDispatches.map { it.kind },
        )

        // Even with a now-healthy Host, re-execution is refused.
        host.onGenerate = { effect ->
            RuntimeIngress.SdkEventObserved(
                effect.epoch, GenerationEvent.Started(effect.generationId),
            )
        }
        assertTrue(executor.executeAdmitted(generate).halted)
        assertEquals(1, host.count("Generate"), "no re-dispatch after Error")
        assertEquals(listOf(1L, 2L), trace.startedSequences(), "no duplicate Started")
        // Later sequences are also refused: Started order is ambiguous
        // until restart/Replay or Resolution reconciles seq2.
        val blockedCancel = executor.executeAdmitted(cancel)
        assertTrue(blockedCancel.halted)
        assertIs<DurableDispatchResult.BlockedOutOfOrder>(
            blockedCancel.dispatchResults.single(),
        )
        assertEquals(0, host.count("Cancel"))
        assertEquals(listOf(1L, 2L), trace.startedSequences())

        val replayed = DispatchLedgerReplay.replay(trace.loadDispatchHistory())
        assertEquals(
            DispatchRecordStatus.UNKNOWN_UNRESOLVED,
            replayed.dispatchLedger[1].status,
        )
        assertEquals(3L, replayed.nextEffectSequence)
    }

    // JVM Error from the Trace Started append, both before the record is
    // stored (commit absent) and after it is stored (commit present but
    // unacknowledged): either way the commit outcome is unknown, the Host
    // must not run on a later retry, and no second Started may be appended.
    @Test
    fun started_append_jvm_error_propagates_and_blocks_redispatch() {
        for (afterRecord in listOf(false, true)) {
            val trace = ConcurrentTracePort()
            val host = CountingHost()
            val (admission, executor) = openedExecutor(trace, host)
            val (generate, _) = generateAndCancel(admission)
            val error = SimulatedJvmError()
            val throwOnce = AtomicBoolean(true)
            val hook: (DispatchStartedRecord) -> Unit = { record ->
                if (record.effectSequence == 2L &&
                    throwOnce.compareAndSet(true, false)
                ) {
                    throw error
                }
            }
            if (afterRecord) trace.afterStartedRecord = hook
            else trace.beforeStartedRecord = hook

            val thrown = try {
                executor.executeAdmitted(generate)
                null
            } catch (caught: SimulatedJvmError) {
                caught
            }
            assertSame(error, thrown, "afterRecord=$afterRecord")
            assertEquals(0, host.count("Generate"), "Host not called yet")
            assertEquals(
                if (afterRecord) listOf(1L, 2L) else listOf(1L),
                trace.startedSequences(),
            )
            assertEquals(
                listOf(UnresolvedDispatchKind.EXECUTION_ERROR_UNKNOWN),
                executor.unresolvedDispatches.map { it.kind },
            )

            trace.beforeStartedRecord = null
            trace.afterStartedRecord = null
            assertTrue(
                executor.executeAdmitted(generate).halted,
                "retry after Started-append Error must halt (afterRecord=$afterRecord)",
            )
            assertEquals(0, host.count("Generate"), "no dispatch after Error")
            assertEquals(
                if (afterRecord) listOf(1L, 2L) else listOf(1L),
                trace.startedSequences(),
                "no duplicate Started after Error",
            )
            // Replay of whichever history actually landed must succeed.
            DispatchLedgerReplay.replay(trace.loadDispatchHistory())
        }
    }

    // JVM Error from the Outcome append after the Host ran: the Outcome
    // may or may not be in the history, so neither re-dispatch nor a blind
    // Outcome re-append (retryOutcomeAppend) is allowed afterwards.
    @Test
    fun outcome_append_jvm_error_propagates_and_blocks_redispatch_and_retry() {
        val trace = ConcurrentTracePort()
        val host = CountingHost()
        val (admission, executor) = openedExecutor(trace, host)
        val (generate, _) = generateAndCancel(admission)
        val error = SimulatedJvmError()
        val throwOnce = AtomicBoolean(true)
        trace.beforeOutcomeRecord = { record ->
            if (record.effectSequence == 2L && throwOnce.compareAndSet(true, false)) {
                throw error
            }
        }

        val thrown = try {
            executor.executeAdmitted(generate)
            null
        } catch (caught: SimulatedJvmError) {
            caught
        }
        assertSame(error, thrown)
        assertEquals(1, host.count("Generate"))
        assertEquals(listOf(1L, 2L), trace.startedSequences())
        assertEquals(listOf(1L), trace.outcomeSequences())
        val held = executor.unresolvedDispatches.single()
        assertEquals(UnresolvedDispatchKind.OUTCOME_APPEND_UNKNOWN, held.kind)

        trace.beforeOutcomeRecord = null
        assertTrue(executor.executeAdmitted(generate).halted)
        assertEquals(1, host.count("Generate"), "no re-dispatch after Error")
        val outcomeAttempts = trace.outcomeAttempts.get()
        assertNull(
            executor.retryOutcomeAppend(held.target),
            "an Error-unknown Outcome append is never blindly retried",
        )
        assertEquals(outcomeAttempts, trace.outcomeAttempts.get())
        assertEquals(listOf(1L), trace.outcomeSequences())
        val replayed = DispatchLedgerReplay.replay(trace.loadDispatchHistory())
        assertEquals(
            DispatchRecordStatus.UNKNOWN_UNRESOLVED,
            replayed.dispatchLedger[1].status,
        )
    }

    // JVM Error from retryOutcomeAppend's own append: the retry outcome
    // becomes unknown, so a second retry must not append again (the first
    // append may have landed) and the Effect must not be re-dispatched.
    @Test
    fun retry_outcome_append_jvm_error_propagates_and_blocks_second_retry() {
        val trace = ConcurrentTracePort()
        val host = CountingHost()
        val (admission, executor) = openedExecutor(trace, host)
        val (generate, _) = generateAndCancel(admission)
        trace.outcomeResultQueue += TraceAppendResult.NOT_COMMITTED
        assertTrue(executor.executeAdmitted(generate).halted)
        assertEquals(1, host.count("Generate"))
        val held = executor.unresolvedDispatches.single()
        assertEquals(
            UnresolvedDispatchKind.OUTCOME_APPEND_NOT_COMMITTED, held.kind,
        )

        val error = SimulatedJvmError()
        val throwOnce = AtomicBoolean(true)
        trace.beforeOutcomeRecord = { record ->
            if (record.effectSequence == 2L && throwOnce.compareAndSet(true, false)) {
                throw error
            }
        }
        val thrown = try {
            executor.retryOutcomeAppend(held.target)
            null
        } catch (caught: SimulatedJvmError) {
            caught
        }
        assertSame(error, thrown)
        assertEquals(listOf(1L), trace.outcomeSequences())
        assertEquals(
            listOf(UnresolvedDispatchKind.OUTCOME_APPEND_UNKNOWN),
            executor.unresolvedDispatches.map { it.kind },
        )

        trace.beforeOutcomeRecord = null
        val outcomeAttempts = trace.outcomeAttempts.get()
        assertNull(
            executor.retryOutcomeAppend(held.target),
            "second retry after Error must not append again",
        )
        assertEquals(outcomeAttempts, trace.outcomeAttempts.get())
        assertTrue(executor.executeAdmitted(generate).halted)
        assertEquals(1, host.count("Generate"), "no re-dispatch after Error")
        assertEquals(listOf(1L, 2L), trace.startedSequences())
        assertEquals(listOf(1L), trace.outcomeSequences())
        DispatchLedgerReplay.replay(trace.loadDispatchHistory())
    }

    // Direct Gate path (defence in depth below the Executor): concurrent
    // dispatch of the same target runs the Host once, a duplicate Outcome
    // appends nothing, and a Host JVM Error keeps the claim so a later
    // direct dispatch is refused instead of re-running the Host.
    @Test
    fun direct_gate_concurrent_duplicate_and_error_keep_claim() {
        val trace = ConcurrentTracePort()
        val hostEntered = CountDownLatch(1)
        val releaseHost = CountDownLatch(1)
        val host = CountingHost { effect ->
            hostEntered.countDown()
            releaseHost.await(10, TimeUnit.SECONDS)
            RuntimeIngress.SdkEventObserved(
                effect.epoch, GenerationEvent.Started(effect.generationId),
            )
        }
        val gate = DurableDispatchGate(trace, host, run1)
        val target = DispatchTarget(run1, RuntimeEpochId(run1, epoch.localSequence), 1, 0, 1)
        val record = DispatchStartedRecord(target, "Generate")
        val effect = RuntimeEffect.Generate(
            EffectId(AdmissionOrdinal(1), 0), epoch, generation,
            GenerationRequest("prompt", 128),
        )
        val first = Async { gate.dispatch(record, effect) }.start()
        val second: Async<DurableDispatchResult>
        try {
            assertTrue(hostEntered.await(10, TimeUnit.SECONDS))
            second = Async { gate.dispatch(record, effect) }.start()
            second.awaitStarted()
            // Positive synchronization: the duplicate dispatch must park
            // on the Gate lock behind the in-flight Host call, so it
            // cannot have entered Host or appended a second Started.
            second.awaitParkedOnLock("duplicate Gate dispatch")
            assertEquals(1, host.count("Generate"), "no concurrent Host entry")
            assertEquals(listOf(1L), trace.startedSequences())
            assertEquals(emptyList(), trace.outcomeSequences())
        } finally {
            releaseHost.countDown()
        }
        val results = listOf(first.join(), second.join())
        assertEquals(1, host.count("Generate"))
        assertEquals(1, results.count { it is DurableDispatchResult.Executed })
        assertEquals(
            1, results.count { it is DurableDispatchResult.BlockedUnresolved },
        )
        assertEquals(listOf(1L), trace.startedSequences())

        assertEquals(
            TraceAppendResult.COMMITTED,
            gate.recordOutcome(DispatchOutcomeRecord(target, DispatchOutcome.DISPATCHED)),
        )
        assertEquals(
            TraceAppendResult.UNKNOWN,
            gate.recordOutcome(DispatchOutcomeRecord(target, DispatchOutcome.DISPATCHED)),
            "duplicate Outcome append must be refused",
        )
        assertEquals(listOf(1L), trace.outcomeSequences())
        DispatchLedgerReplay.replay(trace.loadDispatchHistory())

        // Host Error on a fresh Gate: claim survives the propagation.
        val errorTrace = ConcurrentTracePort()
        val errorHost = CountingHost()
        val errorGate = DurableDispatchGate(errorTrace, errorHost, run1)
        val error = SimulatedJvmError()
        errorHost.onGenerate = { throw error }
        val thrown = try {
            errorGate.dispatch(record, effect)
            null
        } catch (caught: SimulatedJvmError) {
            caught
        }
        assertSame(error, thrown)
        errorHost.onGenerate = { null }
        assertIs<DurableDispatchResult.BlockedUnresolved>(
            errorGate.dispatch(record, effect),
        )
        assertEquals(1, errorHost.count("Generate"), "no re-dispatch after Error")
        assertEquals(listOf(1L), errorTrace.startedSequences())
    }

    // JVM Error from a notification listener while the Host observation
    // (OpenSucceeded) is being re-admitted: the Open Effect already ran
    // and its Outcome is committed, so nothing may dispatch it again and
    // the history must still Replay.
    @Test
    fun observation_listener_jvm_error_propagates_without_redispatch() {
        val trace = ConcurrentTracePort()
        val host = CountingHost()
        val gate = DurableDispatchGate(trace, host, run1)
        val admission = RuntimeAdmission(
            PipelineState(runId = run1),
            riskAcceptanceVerifier = gate.riskAcceptanceVerifier(),
            monotonicMillis = { 1_000L },
        )
        val executor = RuntimeEffectExecutor(admission, gate)
        val error = SimulatedJvmError()
        val throwOnce = AtomicBoolean(true)
        admission.subscribe {
            if (throwOnce.compareAndSet(true, false)) throw error
        }

        val thrown = try {
            executor.admitAndExecute(
                RuntimeIngress.OpenRequested(epoch, openId, model),
            )
            null
        } catch (caught: SimulatedJvmError) {
            caught
        }
        assertSame(error, thrown)
        assertEquals(1, host.count("Open"))
        assertEquals(listOf(1L), trace.startedSequences())
        assertEquals(listOf(1L), trace.outcomeSequences())
        assertEquals(PipelinePhase.READY, admission.snapshot().phase)

        // The same request again must not dispatch Open a second time.
        executor.admitAndExecute(RuntimeIngress.OpenRequested(epoch, openId, model))
        assertEquals(1, host.count("Open"), "no re-dispatch after Error")
        assertEquals(listOf(1L), trace.startedSequences())
        assertEquals(listOf(1L), trace.outcomeSequences())
        val replayed = DispatchLedgerReplay.replay(trace.loadDispatchHistory())
        assertEquals(2L, replayed.nextEffectSequence)
    }

    // retryOutcomeAppend atomicity: while the retried Outcome append has
    // landed but the Admission report has not completed, the hold must
    // not be observable as released and no concurrent retry/execute may
    // interleave. The hold is released only after the report completes,
    // atomically under the execution lock.
    @Test
    fun retry_outcome_append_hold_released_only_after_report_completes() {
        val trace = ConcurrentTracePort()
        val host = CountingHost()
        val (admission, executor) = openedExecutor(trace, host)
        val (generate, _) = generateAndCancel(admission)
        trace.outcomeResultQueue += TraceAppendResult.NOT_COMMITTED
        assertTrue(executor.executeAdmitted(generate).halted)
        val held = executor.unresolvedDispatches.single()
        assertEquals(
            UnresolvedDispatchKind.OUTCOME_APPEND_NOT_COMMITTED, held.kind,
        )
        assertEquals(
            DispatchRecordStatus.PENDING_REPORT,
            admission.snapshot().dispatchLedger[1].status,
        )

        val appendLanded = CountDownLatch(1)
        val releaseAppend = CountDownLatch(1)
        val blockOnce = AtomicBoolean(true)
        trace.afterOutcomeRecord = { record ->
            if (record.effectSequence == 2L && blockOnce.compareAndSet(true, false)) {
                appendLanded.countDown()
                releaseAppend.await(10, TimeUnit.SECONDS)
            }
        }

        val retry = Async { executor.retryOutcomeAppend(held.target) }.start()
        val observer: Async<List<UnresolvedDispatch>>
        val retryAgain: Async<TraceAppendResult?>
        val executeAgain: Async<RuntimeExecutionResult>
        try {
            assertTrue(
                appendLanded.await(10, TimeUnit.SECONDS), "retry append landed",
            )
            // Outcome is in the history, report has not run yet.
            assertEquals(listOf(1L, 2L), trace.outcomeSequences())
            assertEquals(
                DispatchRecordStatus.PENDING_REPORT,
                admission.snapshot().dispatchLedger[1].status,
            )

            observer = Async { executor.unresolvedDispatches }.start()
            retryAgain = Async { executor.retryOutcomeAppend(held.target) }.start()
            executeAgain = Async { executor.executeAdmitted(generate) }.start()
            observer.awaitStarted()
            retryAgain.awaitStarted()
            executeAgain.awaitStarted()
            // Positive synchronization: all three workers must park on the
            // execution lock; none may complete, dispatch, append, or
            // observe the hold as released inside the window.
            observer.awaitParkedOnLock("hold observer")
            retryAgain.awaitParkedOnLock("second retryOutcomeAppend")
            executeAgain.awaitParkedOnLock("concurrent executeAdmitted")
            assertEquals(1, host.count("Generate"))
            assertEquals(listOf(1L, 2L), trace.startedSequences())
            assertEquals(listOf(1L, 2L), trace.outcomeSequences())
        } finally {
            releaseAppend.countDown()
        }
        assertEquals(TraceAppendResult.COMMITTED, retry.join())
        // After completion the release is visible atomically: hold gone,
        // ledger reported, losing retry/execute dispatch nothing.
        assertTrue(observer.join().isEmpty())
        assertNull(retryAgain.join())
        assertTrue(executeAgain.join().halted)
        assertTrue(executor.unresolvedDispatches.isEmpty())
        assertEquals(
            DispatchRecordStatus.DISPATCHED,
            admission.snapshot().dispatchLedger[1].status,
        )
        assertEquals(1, host.count("Generate"), "no re-dispatch in the window")
        assertEquals(listOf(1L, 2L), trace.startedSequences())
        assertEquals(listOf(1L, 2L), trace.outcomeSequences())
        DispatchLedgerReplay.replay(trace.loadDispatchHistory())
    }

    // Outcome COMMITTED, Executor report Rejected because an out-of-band
    // report with the exact same target/status/outcome landed first
    // (execute path): exact-match reconcile -- no hold, observation
    // admitted, Host still exactly once.
    @Test
    fun outcome_committed_exact_match_report_reconciles_execute_path() {
        val trace = ConcurrentTracePort()
        val host = CountingHost()
        val (admission, executor) = openedExecutor(trace, host)
        val (generate, _) = generateAndCancel(admission)
        val target = admission.snapshot().dispatchLedger[1].target!!
        trace.afterOutcomeRecord = { record ->
            if (record.effectSequence == 2L) {
                // Out-of-band report wins; Executor report will reject.
                admission.admit(
                    RuntimeIngress.EffectDispatchReported(
                        target, DispatchOutcome.DISPATCHED,
                    ),
                )
            }
        }

        val result = executor.executeAdmitted(generate)
        assertFalse(result.halted, "exact-match already-reported must reconcile")
        assertEquals(listOf(TraceAppendResult.COMMITTED), result.outcomeAppendResults)
        assertEquals(1, result.observationResults.size)
        assertTrue(executor.unresolvedDispatches.isEmpty(), "no hold on exact match")
        assertEquals(1, host.count("Generate"))
        assertEquals(listOf(1L, 2L), trace.startedSequences())
        assertEquals(listOf(1L, 2L), trace.outcomeSequences())

        trace.afterOutcomeRecord = null
        assertTrue(executor.executeAdmitted(generate).halted)
        assertEquals(1, host.count("Generate"), "no re-dispatch after reconcile")
        assertEquals(listOf(1L, 2L), trace.outcomeSequences())
        DispatchLedgerReplay.replay(trace.loadDispatchHistory())
    }

    // Mismatched already-reported case: out-of-band report carries a
    // DIFFERENT outcome (FAILED) than the committed Trace Outcome
    // (DISPATCHED). Exact-match reconcile must not apply: hold retained,
    // batch halted, observation held, no re-dispatch / retry append.
    @Test
    fun outcome_committed_mismatched_report_keeps_hold_execute_path() {
        val trace = ConcurrentTracePort()
        val host = CountingHost()
        val (admission, executor) = openedExecutor(trace, host)
        val (generate, _) = generateAndCancel(admission)
        val target = admission.snapshot().dispatchLedger[1].target!!
        trace.afterOutcomeRecord = { record ->
            if (record.effectSequence == 2L) {
                admission.admit(
                    RuntimeIngress.EffectDispatchReported(
                        target, DispatchOutcome.FAILED,
                    ),
                )
            }
        }

        val result = executor.executeAdmitted(generate)
        assertTrue(result.halted, "mismatched report must halt the batch")
        assertIs<RuntimeIngress.SdkEventObserved>(result.pendingObservation)
        assertTrue(result.observationResults.isEmpty())
        val held = executor.unresolvedDispatches.single()
        assertEquals(UnresolvedDispatchKind.EXECUTION_ERROR_UNKNOWN, held.kind)
        assertEquals(DispatchOutcome.DISPATCHED, held.outcome)
        assertEquals(1, host.count("Generate"))
        assertEquals(listOf(1L, 2L), trace.startedSequences())
        assertEquals(listOf(1L, 2L), trace.outcomeSequences())

        trace.afterOutcomeRecord = null
        assertTrue(executor.executeAdmitted(generate).halted)
        assertEquals(1, host.count("Generate"), "no re-dispatch after mismatch")
        val outcomeAttempts = trace.outcomeAttempts.get()
        assertNull(executor.retryOutcomeAppend(held.target))
        assertEquals(outcomeAttempts, trace.outcomeAttempts.get())
        DispatchLedgerReplay.replay(trace.loadDispatchHistory())
    }

    // Same exact-match reconcile on the retry path: retried Outcome
    // append COMMITTED, Executor report Rejected because the exact same
    // report already landed -- hold is released, second retry appends
    // nothing.
    @Test
    fun outcome_committed_exact_match_report_reconciles_retry_path() {
        val trace = ConcurrentTracePort()
        val host = CountingHost()
        val (admission, executor) = openedExecutor(trace, host)
        val (generate, _) = generateAndCancel(admission)
        trace.outcomeResultQueue += TraceAppendResult.NOT_COMMITTED
        assertTrue(executor.executeAdmitted(generate).halted)
        val held = executor.unresolvedDispatches.single()
        assertEquals(
            UnresolvedDispatchKind.OUTCOME_APPEND_NOT_COMMITTED, held.kind,
        )

        trace.afterOutcomeRecord = { record ->
            if (record.effectSequence == 2L) {
                admission.admit(
                    RuntimeIngress.EffectDispatchReported(
                        held.target, DispatchOutcome.DISPATCHED,
                    ),
                )
            }
        }
        assertEquals(
            TraceAppendResult.COMMITTED, executor.retryOutcomeAppend(held.target),
        )
        assertTrue(
            executor.unresolvedDispatches.isEmpty(),
            "exact-match already-reported must release the hold",
        )
        assertEquals(1, host.count("Generate"))
        assertEquals(listOf(1L, 2L), trace.startedSequences())
        assertEquals(listOf(1L, 2L), trace.outcomeSequences())

        trace.afterOutcomeRecord = null
        val outcomeAttempts = trace.outcomeAttempts.get()
        assertNull(
            executor.retryOutcomeAppend(held.target),
            "second retry after reconcile must not append again",
        )
        assertEquals(outcomeAttempts, trace.outcomeAttempts.get())
        assertTrue(executor.executeAdmitted(generate).halted)
        assertEquals(1, host.count("Generate"), "no re-dispatch after reconcile")
        assertEquals(listOf(1L, 2L), trace.outcomeSequences())
        DispatchLedgerReplay.replay(trace.loadDispatchHistory())
    }

    // Exact-match reconcile classification, exhaustive over
    // PipelineAdmission variants (negative control): only Accepted and
    // Rejected(INVALID_STATE) -- the duplicate-report decision -- may
    // reconcile on an exact ledger match. ProtocolViolation, Absorbed
    // (FAULTED-state absorption), StaleEpoch, and StaleRun must stay
    // fail-closed (hold kept, batch halted) even with exactMatch=true,
    // and a Rejected report with any other reason must not reconcile
    // either. These variants cannot be produced through the public API
    // for an EffectDispatchReported ingress with the current Reducer
    // (Absorbed/ProtocolViolation are unreachable for that ingress, and
    // StaleEpoch/StaleRun cannot coincide with an exact ledger match),
    // so the classification reportOutcome() delegates to is tested
    // directly as defence-in-depth against a future Reducer change
    // widening the reconcile path. The execute/retry integration tests
    // above cover the reachable Accepted/Rejected paths end to end.
    @Test
    fun outcome_report_reconcile_is_accepted_or_rejected_only() {
        val state = PipelineState(runId = run1, phase = PipelinePhase.FAULTED)
        // Positive controls: exact match reconciles only these two.
        assertTrue(
            isOutcomeReportReconciled(
                PipelineAdmission.Accepted(state), exactMatch = true,
            ),
            "Accepted + exact match must reconcile",
        )
        assertTrue(
            isOutcomeReportReconciled(
                PipelineAdmission.Rejected(
                    state, AdmissionRejection.INVALID_STATE,
                ),
                exactMatch = true,
            ),
            "Rejected(INVALID_STATE) duplicate report + exact match " +
                "must reconcile as already-reported",
        )
        // No exact match: nothing reconciles, not even Accepted.
        assertFalse(
            isOutcomeReportReconciled(
                PipelineAdmission.Accepted(state), exactMatch = false,
            ),
        )
        assertFalse(
            isOutcomeReportReconciled(
                PipelineAdmission.Rejected(
                    state, AdmissionRejection.INVALID_STATE,
                ),
                exactMatch = false,
            ),
        )
        // Negative: every other variant stays fail-closed on exact match.
        val nonReconciling = listOf(
            PipelineAdmission.ProtocolViolation(state),
            PipelineAdmission.Absorbed(state),
            PipelineAdmission.StaleEpoch(state),
            PipelineAdmission.StaleRun(state),
        )
        for (admission in nonReconciling) {
            assertFalse(
                isOutcomeReportReconciled(admission, exactMatch = true),
                "${admission::class.simpleName} + exact match must not " +
                    "reconcile (hold must be kept)",
            )
            assertFalse(
                isOutcomeReportReconciled(admission, exactMatch = false),
            )
        }
        // Negative: Rejected with any reason other than the
        // duplicate-report INVALID_STATE must not reconcile on exact
        // match (e.g. ORDINAL_EXHAUSTED is not proven already-reported).
        for (reason in AdmissionRejection.entries) {
            if (reason == AdmissionRejection.INVALID_STATE) continue
            assertFalse(
                isOutcomeReportReconciled(
                    PipelineAdmission.Rejected(state, reason),
                    exactMatch = true,
                ),
                "Rejected($reason) + exact match must not reconcile",
            )
        }
    }
}
