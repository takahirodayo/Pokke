package jp.pokke.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Design-alignment tests: durable dispatch boundary/replay, RiskAcceptance
 * binding+verification, waiter subscribe+recheck, dispatcher lock-outside
 * callbacks. FakeTracePort is in-memory; these prove JVM contract only.
 */
class RuntimeDesignAlignmentTest {
    private val model = ModelRef("tiny-model", "v1", "a".repeat(64))
    private val epoch = RuntimeEpochId("epoch-1")
    private val openId = OperationId("open-1")

    private fun acceptance(seq: Long, closeId: OperationId = OperationId("close-1")) =
        RiskAcceptanceRecord(
            approvalId = "approval-1", actorId = "human-1",
            targetEpoch = epoch, closeOperationId = closeId,
            unresolvedEffectSequences = setOf(seq),
            reason = "accept unknown dispatch risk",
            evidenceRefs = listOf("evidence-1"),
        )

    private fun admissionWithUnknown(
        verifier: ((RiskAcceptanceRecord) -> Boolean)?,
    ): Pair<RuntimeAdmission, Long> {
        val admission = RuntimeAdmission(PipelineState(), riskAcceptanceVerifier = verifier)
        admission.admit(RuntimeIngress.OpenRequested(epoch, openId, model))
        admission.admit(RuntimeIngress.OpenSucceeded(epoch, openId))
        val seq = admission.snapshot().dispatchLedger.single().effectSequence
        admission.admit(RuntimeIngress.EffectDispatchReported(seq, DispatchOutcome.UNKNOWN))
        return admission to seq
    }

    @Test
    fun emergency_close_requires_independent_verification_and_exact_binding() {
        // No verifier: fail closed even with a well-formed record.
        val (noVerifier, seq1) = admissionWithUnknown(null)
        val rejected = noVerifier.admit(
            RuntimeIngress.EmergencyCloseRequested(epoch, OperationId("close-1"), acceptance(seq1))
        )
        assertEquals(
            AdmissionRejection.RISK_ACCEPTANCE_INVALID,
            assertIs<PipelineAdmission.Rejected>(rejected.admission).reason,
        )
        assertTrue(rejected.effects.isEmpty())

        // Verifier confirms a different record only: rejected.
        val (wrongRecord, seq2) = admissionWithUnknown { it.approvalId == "other" }
        assertIs<PipelineAdmission.Rejected>(
            wrongRecord.admit(
                RuntimeIngress.EmergencyCloseRequested(epoch, OperationId("close-1"), acceptance(seq2))
            ).admission
        )

        // Verified but bound to the wrong unresolved set / close operation: rejected.
        val (mismatch, seq3) = admissionWithUnknown { true }
        assertIs<PipelineAdmission.Rejected>(
            mismatch.admit(
                RuntimeIngress.EmergencyCloseRequested(epoch, OperationId("close-1"), acceptance(seq3 + 99))
            ).admission
        )
        assertIs<PipelineAdmission.Rejected>(
            mismatch.admit(
                RuntimeIngress.EmergencyCloseRequested(
                    epoch, OperationId("close-1"), acceptance(seq3, OperationId("close-x")),
                )
            ).admission
        )

        // Verified exact record: accepted, Close effect emitted.
        val accepted = mismatch.admit(
            RuntimeIngress.EmergencyCloseRequested(epoch, OperationId("close-1"), acceptance(seq3))
        )
        assertIs<PipelineAdmission.Accepted>(accepted.admission)
        assertIs<RuntimeEffect.Close>(accepted.effects.single())
    }

    @Test
    fun trace_replay_reconstructs_ledger_watermark_and_next_sequence() {
        val runId = RuntimeRunId("run-1")
        val history = DispatchHistory(
            started = listOf(
                DispatchStartedRecord(1, "Open", runId, admissionOrdinal = 1, effectIndex = 0),
                DispatchStartedRecord(2, "Generate", runId, admissionOrdinal = 3, effectIndex = 0),
                DispatchStartedRecord(3, "Close", runId, admissionOrdinal = 9, effectIndex = 0),
            ),
            outcomes = listOf(
                DispatchOutcomeRecord(1, DispatchOutcome.DISPATCHED, runId),
                DispatchOutcomeRecord(2, DispatchOutcome.UNKNOWN, runId),
            ),
            resolutions = listOf(DispatchResolutionRecord(2, runId)),
        )
        val replayed = DispatchLedgerReplay.replay(history)
        assertEquals(
            listOf(
                DispatchRecordStatus.REPORTED,
                DispatchRecordStatus.RESOLVED,
                DispatchRecordStatus.UNKNOWN_UNRESOLVED,
            ),
            replayed.dispatchLedger.map { it.status },
        )
        assertEquals(2L, replayed.dispatchWatermark)
        assertEquals(4L, replayed.nextEffectSequence)
    }

    @Test
    fun trace_replay_fails_closed_on_inconsistent_history() {
        val runId = RuntimeRunId("run-1")
        // Gap in EffectSequence.
        assertFailsWith<IllegalArgumentException> {
            DispatchLedgerReplay.replay(
                DispatchHistory(started = listOf(DispatchStartedRecord(2, "Open", runId)))
            )
        }
        // Outcome for unstarted sequence.
        assertFailsWith<IllegalArgumentException> {
            DispatchLedgerReplay.replay(
                DispatchHistory(
                    started = listOf(DispatchStartedRecord(1, "Open", runId)),
                    outcomes = listOf(DispatchOutcomeRecord(2, DispatchOutcome.DISPATCHED, runId)),
                )
            )
        }
        // Resolution without UNKNOWN outcome.
        assertFailsWith<IllegalArgumentException> {
            DispatchLedgerReplay.replay(
                DispatchHistory(
                    started = listOf(DispatchStartedRecord(1, "Open", runId)),
                    outcomes = listOf(DispatchOutcomeRecord(1, DispatchOutcome.DISPATCHED, runId)),
                    resolutions = listOf(DispatchResolutionRecord(1, runId)),
                )
            )
        }
    }

    @Test
    fun gate_exception_is_commit_unknown_and_outcome_append_is_explicit() {
        var executed = false
        val host = RuntimeHostBoundary { executed = true; null }
        val effect = RuntimeEffect.Close(EffectId(AdmissionOrdinal(1), 0), epoch, OperationId("close-1"))
        val throwing = object : RuntimeTracePort {
            override fun appendDispatchStarted(record: DispatchStartedRecord): TraceAppendResult =
                throw IllegalStateException("store down")
            override fun appendDispatchOutcome(record: DispatchOutcomeRecord) = TraceAppendResult.UNKNOWN
            override fun appendDispatchResolution(record: DispatchResolutionRecord) = TraceAppendResult.UNKNOWN
            override fun appendRiskAcceptance(record: RiskAcceptanceRecord) = TraceAppendResult.UNKNOWN
            override fun verifyRiskAcceptance(record: RiskAcceptanceRecord) = false
            override fun loadDispatchHistory() = DispatchHistory()
        }
        assertEquals(
            DurableDispatchResult.CommitUnknown,
            DurableDispatchGate(throwing, host)
                .dispatch(DispatchStartedRecord(1, "Close", RuntimeRunId("run-1")), effect),
        )
        assertEquals(false, executed)
    }

    @Test
    fun delivery_callbacks_run_outside_dispatcher_lock() {
        val seen = mutableListOf<String>()
        lateinit var dispatcher: DeliveryDispatcher
        val generation = GenerationId("generation-1")
        val second = DeliveryTicket(
            DeliveryId(AdmissionOrdinal(2)), epoch, generation,
            GenerationEvent.TokenDelta(generation, "b"),
        )
        dispatcher = DeliveryDispatcher(
            observer = { event ->
                seen += event::class.simpleName ?: "?"
                if (event is GenerationEvent.Started) {
                    // Cross-thread re-entry + join deadlocks if callbacks hold the lock.
                    val thread = Thread { dispatcher.dispatch(second) }
                    thread.start()
                    thread.join(5_000)
                    assertTrue(!thread.isAlive, "cross-thread dispatch deadlocked")
                }
            },
            onAcknowledged = { },
            onDeliveryFailed = { _, _ -> error("must not fail") },
        )
        dispatcher.dispatch(
            DeliveryTicket(DeliveryId(AdmissionOrdinal(1)), epoch, generation, GenerationEvent.Started(generation))
        )
        assertEquals(listOf("Started", "TokenDelta"), seen)
    }

    @Test
    fun waiter_subscribes_rechecks_and_unsubscribes() {
        val admission = RuntimeAdmission(PipelineState())
        val notifications = mutableListOf<RuntimeOperationNotification>()
        val unsubscribe = admission.subscribe { notifications += it }
        admission.admit(RuntimeIngress.OpenRequested(epoch, openId, model))
        var waitedState: OperationState? = null
        val waiterThread = Thread {
            val waiter = OperationWaiter(admission, pollIntervalMillis = 60_000, maxWaitMillis = 10_000)
            waitedState = waiter.await(openId)
        }
        waiterThread.start()
        Thread.sleep(100)
        admission.admit(RuntimeIngress.OpenSucceeded(epoch, openId))
        waiterThread.join(5_000)
        assertTrue(!waiterThread.isAlive, "waiter was not woken by notification")
        assertEquals(OperationState.SUCCEEDED, waitedState)
        assertEquals(1, notifications.size)
        unsubscribe()
        admission.admit(RuntimeIngress.CloseRequested(epoch, OperationId("close-1")))
        admission.admit(RuntimeIngress.CloseSucceeded(OperationId("close-1")))
        assertEquals(1, notifications.size, "unsubscribed listener must not be notified")
    }
}
