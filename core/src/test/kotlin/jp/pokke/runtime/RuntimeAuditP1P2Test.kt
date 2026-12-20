package jp.pokke.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Regression tests for the 2026-12-20 additional Runtime audit:
 * P1-1 Run identity / local-sequence allocator, P1-2 DeliveryDispatcher
 * JVM Error current-ticket state, P2-1 OperationWaiter monotonic time.
 */
class RuntimeAuditP1P2Test {
    private val model = ModelRef("tiny-model", "v1", "a".repeat(64))
    private val run = RuntimeRunId("run-audit")

    // P1-1: one shared monotonic local sequence across ID kinds; a fresh
    // Run may restart sequences because the Run identity differs.
    @Test
    fun id_allocator_mints_shared_monotonic_local_sequences_per_run() {
        val allocator = RuntimeIdAllocator(run)
        val epoch = allocator.nextEpochId()
        val operation = allocator.nextOperationId()
        val generation = allocator.nextGenerationId()
        assertEquals(listOf(1L, 2L, 3L), listOf(
            epoch.localSequence, operation.localSequence, generation.localSequence,
        ))
        assertTrue(listOf(epoch.runId, operation.runId, generation.runId).all { it == run })

        val restarted = RuntimeIdAllocator(RuntimeRunId("run-audit-restarted"))
        val restartedEpoch = restarted.nextEpochId()
        assertEquals(1L, restartedEpoch.localSequence)
        assertTrue(restartedEpoch != epoch, "same sequence in a new Run is a different ID")
    }

    // P1-1: overflow fails closed; Long.MAX_VALUE is minted once, never wrapped.
    @Test
    fun id_allocator_overflow_fails_closed_without_reuse() {
        val allocator = RuntimeIdAllocator(run, firstLocalSequence = Long.MAX_VALUE)
        assertEquals(Long.MAX_VALUE, allocator.nextOperationId().localSequence)
        assertFailsWith<IllegalStateException> { allocator.nextEpochId() }
        assertFailsWith<IllegalStateException> { allocator.nextGenerationId() }
        assertFailsWith<IllegalArgumentException> { RuntimeIdAllocator(run, 0) }
        assertFailsWith<IllegalArgumentException> { OperationId(run, 0) }
        assertFailsWith<IllegalArgumentException> { GenerationId(run, -1) }
        assertFailsWith<IllegalArgumentException> { RuntimeEpochId(run, 0) }
    }

    // P1-1: every ingress ID carries a Run; any foreign-Run Epoch/Operation/
    // Generation is StaleRun and state-neutral (no null-Run bypass exists).
    @Test
    fun foreign_run_ids_are_stale_run_and_state_neutral() {
        val allocator = RuntimeIdAllocator(run)
        val epoch = allocator.nextEpochId()
        val openId = allocator.nextOperationId()
        val admission = RuntimeAdmission(PipelineState(runId = run))
        assertIs<PipelineAdmission.Accepted>(
            admission.admit(RuntimeIngress.OpenRequested(epoch, openId, model)).admission,
        )
        val before = admission.snapshot()
        val foreign = RuntimeIdAllocator(RuntimeRunId("run-foreign"))
        val foreignEpoch = foreign.nextEpochId()
        val foreignOperation = foreign.nextOperationId()
        val foreignGeneration = foreign.nextGenerationId()
        val generation = allocator.nextGenerationId()

        for (ingress in listOf(
            RuntimeIngress.OpenSucceeded(foreignEpoch, openId),
            RuntimeIngress.OpenSucceeded(epoch, foreignOperation),
            RuntimeIngress.GenerationRequested(epoch, foreignGeneration, GenerationRequest("prompt", 128)),
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Started(foreignGeneration),
            ),
            RuntimeIngress.CloseRequested(epoch, foreignOperation),
        )) {
            assertIs<PipelineAdmission.StaleRun>(admission.admit(ingress).admission)
            assertEquals(before, admission.snapshot())
        }
        // Positive control: same-Run IDs still proceed.
        assertIs<PipelineAdmission.Accepted>(
            admission.admit(RuntimeIngress.OpenSucceeded(epoch, openId)).admission,
        )
        assertIs<PipelineAdmission.Accepted>(
            admission.admit(RuntimeIngress.GenerationRequested(epoch, generation, GenerationRequest("prompt", 128))).admission,
        )
    }

    // P1-2: JVM Error leaves the current ticket explicitly unresolved:
    // no Ack/Failed/Discarded for it, queued/later tickets discarded,
    // Error propagates unchanged, unresolved ticket retained.
    @Test
    fun delivery_error_keeps_current_ticket_explicitly_unresolved() {
        val allocator = RuntimeIdAllocator(run)
        val epoch = allocator.nextEpochId()
        val generation = allocator.nextGenerationId()
        fun ticket(ordinal: Long, text: String) = DeliveryTicket(
            DeliveryId(AdmissionOrdinal(ordinal)), epoch, generation,
            GenerationEvent.TokenDelta(generation, text),
        )
        val acknowledged = mutableListOf<DeliveryTicket>()
        val failed = mutableListOf<DeliveryTicket>()
        val discarded = mutableListOf<DeliveryTicket>()
        lateinit var dispatcher: DeliveryDispatcher
        dispatcher = DeliveryDispatcher(
            observer = { event ->
                if ((event as GenerationEvent.TokenDelta).text == "first") {
                    dispatcher.dispatch(ticket(2, "queued"))
                    throw OutOfMemoryError("simulated")
                }
            },
            onAcknowledged = { acknowledged += it },
            onDeliveryFailed = { t, _ -> failed += t },
            onDeliveryDiscarded = { t, _ -> discarded += t },
        )
        val first = ticket(1, "first")
        assertNull(dispatcher.unresolvedTicket)
        assertFailsWith<OutOfMemoryError> { dispatcher.dispatch(first) }
        assertEquals(first, dispatcher.unresolvedTicket)
        // Re-query after catching the Error: current ticket unresolved,
        // queued ticket already discarded (not queued), dispatcher failed.
        assertEquals(DeliveryTicketState.UNRESOLVED_ERROR, dispatcher.ticketState(first))
        assertEquals(
            DeliveryTicketState.NOT_QUEUED,
            dispatcher.ticketState(ticket(2, "queued")),
        )
        assertTrue(dispatcher.isFailed)
        assertTrue(acknowledged.isEmpty(), "Error ticket must not be acknowledged")
        assertTrue(failed.isEmpty(), "Error ticket must not get a failure callback")
        assertEquals(listOf(2L), discarded.map { it.id.ordinal.value })
        // Failed state: later tickets discarded explicitly; unresolved kept.
        dispatcher.dispatch(ticket(3, "late"))
        assertEquals(listOf(2L, 3L), discarded.map { it.id.ordinal.value })
        assertEquals(first, dispatcher.unresolvedTicket)
        assertEquals(DeliveryTicketState.UNRESOLVED_ERROR, dispatcher.ticketState(first))
    }

    // Typed deadline: TTL is fixed at exactly five minutes; expiry is
    // derived from issuance and cannot be caller-extended.
    @Test
    fun risk_acceptance_deadline_is_typed_and_fixed_five_minutes() {
        val deadline = RiskAcceptanceDeadline(run, issuedMonotonicMillis = 1_000L)
        assertEquals(300_000L, RiskAcceptanceDeadline.TTL_MILLIS)
        assertEquals(301_000L, deadline.expiresMonotonicMillis)
        assertTrue(1_000L in deadline)
        assertTrue(300_999L in deadline)
        assertTrue(301_000L !in deadline)
        assertTrue(999L !in deadline)
        assertFailsWith<IllegalArgumentException> {
            RiskAcceptanceDeadline(run, Long.MAX_VALUE)
        }
    }

    // P2-1: monotonic ticker difference stays correct when the ticker
    // wraps past Long.MAX_VALUE during the wait (no deadline addition).
    @Test
    fun waiter_monotonic_elapsed_survives_ticker_wraparound() {
        val allocator = RuntimeIdAllocator(run)
        val epoch = allocator.nextEpochId()
        val openId = allocator.nextOperationId()
        val admission = RuntimeAdmission(PipelineState(runId = run))
        admission.admit(RuntimeIngress.OpenRequested(epoch, openId, model))
        var ticker = Long.MAX_VALUE - 5_000_000L // 5 ms before wraparound
        val waiter = OperationWaiter(
            admission, pollIntervalMillis = 10, maxWaitMillis = 30,
            sleep = { ticker += it * 1_000_000L },
            tickerNanos = { ticker },
        )
        assertEquals(OperationState.PENDING, waiter.await(openId))
        assertEquals(OperationState.PENDING, admission.operationState(openId))
    }

    // P2-1: a huge timeout saturates instead of overflowing into an
    // already-expired deadline; the wait ends on the terminal state.
    @Test
    fun waiter_huge_timeout_does_not_overflow_to_expired() {
        val allocator = RuntimeIdAllocator(run)
        val epoch = allocator.nextEpochId()
        val openId = allocator.nextOperationId()
        val admission = RuntimeAdmission(PipelineState(runId = run))
        admission.admit(RuntimeIngress.OpenRequested(epoch, openId, model))
        var ticker = 0L
        val sleepIntervals = mutableListOf<Long>()
        val waiter = OperationWaiter(
            admission, pollIntervalMillis = 10, maxWaitMillis = Long.MAX_VALUE,
            sleep = {
                sleepIntervals += it
                ticker += it * 1_000_000L
                admission.admit(RuntimeIngress.OpenSucceeded(epoch, openId))
            },
            tickerNanos = { ticker },
        )
        assertEquals(OperationState.SUCCEEDED, waiter.await(openId))
        // The ceil-to-millis conversion must not overflow near
        // Long.MAX_VALUE remaining and collapse the poll wait to 1 ms:
        // with a huge timeout the full poll interval is used.
        assertEquals(listOf(10L), sleepIntervals)
    }

    // Negative control (composition boundary): uniqueness holds only
    // within one allocator instance. Two allocators for the same Run
    // mint duplicate (runId, localSequence) IDs, so the production
    // composition root must create exactly one allocator per Run and
    // share it; this slice has no RunContext enforcing that. The same
    // localSequence under a different RunId remains a different ID.
    @Test
    fun two_allocators_for_same_run_mint_duplicate_ids() {
        val first = RuntimeIdAllocator(run).nextOperationId()
        val second = RuntimeIdAllocator(run).nextOperationId()
        assertEquals(first, second, "same-Run allocators are not coordinated")
        assertEquals(1L, first.localSequence)
        val otherRun = RuntimeIdAllocator(RuntimeRunId("run-other"))
            .nextOperationId()
        assertTrue(otherRun != first, "different Run, same sequence: distinct")
        assertEquals(1L, otherRun.localSequence)
    }

    // Negative control (issuance trust boundary): the deadline type
    // proves the five-minute width and window, not that issuance was
    // sampled at actual Human acceptance. A future-dated issuance is
    // constructible and simply not yet valid; it becomes valid when
    // monotonic time reaches it. Preventing future-dating is the
    // trusted Approval issuer's duty, outside this slice.
    @Test
    fun future_dated_deadline_is_not_yet_valid_but_constructible() {
        val nowMonotonicMillis = 5_000L
        val futureDated = RiskAcceptanceDeadline(
            run, issuedMonotonicMillis = nowMonotonicMillis + 60_000L,
        )
        assertTrue(nowMonotonicMillis !in futureDated)
        assertTrue(nowMonotonicMillis + 60_000L in futureDated)
        assertEquals(
            RiskAcceptanceDeadline.TTL_MILLIS,
            futureDated.expiresMonotonicMillis -
                futureDated.issuedMonotonicMillis,
        )
    }
}
