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
    private val epoch = RuntimeEpochId(RuntimeRunId("run-local"), 1)
    private val openId = OperationId(RuntimeRunId("run-local"), 1)

    private fun acceptance(seq: Long, closeId: OperationId = OperationId(RuntimeRunId("run-local"), 2)) =
        RiskAcceptanceRecord.create(
            approvalId = "approval-1", acceptanceId = "acceptance-1",
            resolutionId = "resolution-1", actorId = "human-1",
            targetEpoch = epoch, closeOperationId = closeId,
            unresolvedEffectSequences = setOf(seq),
            reason = "accept unknown dispatch risk",
            evidenceRefs = listOf("evidence-1"),
            deadline = RiskAcceptanceDeadline(
                RuntimeRunId("run-local"), System.nanoTime() / 1_000_000L,
            ),
            reauthenticationRef = "reauth-1",
        )

    private fun verifier(ok: (RiskAcceptanceRecord) -> Boolean) =
        RiskAcceptanceVerifier { record, _ ->
            RiskAcceptanceVerification(
                ok(record), record.approvalId, record.canonicalHash, record.actorId,
            )
        }

    private fun admissionWithUnknown(
        verifier: RiskAcceptanceVerifier?,
    ): Pair<RuntimeAdmission, Long> {
        val admission = RuntimeAdmission(PipelineState(), riskAcceptanceVerifier = verifier)
        admission.admit(RuntimeIngress.OpenRequested(epoch, openId, model))
        admission.admit(RuntimeIngress.OpenSucceeded(epoch, openId))
        val seq = admission.snapshot().dispatchLedger.single().effectSequence
        admission.admit(RuntimeIngress.EffectDispatchReported(
            admission.snapshot().dispatchLedger.single().target!!, DispatchOutcome.UNKNOWN,
        ))
        return admission to seq
    }

    @Test
    fun emergency_close_requires_independent_verification_and_exact_binding() {
        // No verifier: fail closed even with a well-formed record.
        val (noVerifier, seq1) = admissionWithUnknown(null)
        val rejected = noVerifier.admit(
            RuntimeIngress.EmergencyCloseRequested(epoch, OperationId(RuntimeRunId("run-local"), 2), acceptance(seq1))
        )
        assertEquals(
            AdmissionRejection.RISK_ACCEPTANCE_INVALID,
            assertIs<PipelineAdmission.Rejected>(rejected.admission).reason,
        )
        assertTrue(rejected.effects.isEmpty())

        // Verifier confirms a different record only: rejected.
        val (wrongRecord, seq2) = admissionWithUnknown(verifier { it.approvalId == "other" })
        assertIs<PipelineAdmission.Rejected>(
            wrongRecord.admit(
                RuntimeIngress.EmergencyCloseRequested(epoch, OperationId(RuntimeRunId("run-local"), 2), acceptance(seq2))
            ).admission
        )

        // Verified but bound to the wrong unresolved set / close operation: rejected.
        val (mismatch, seq3) = admissionWithUnknown(verifier { true })
        assertIs<PipelineAdmission.Rejected>(
            mismatch.admit(
                RuntimeIngress.EmergencyCloseRequested(epoch, OperationId(RuntimeRunId("run-local"), 2), acceptance(seq3 + 99))
            ).admission
        )
        assertIs<PipelineAdmission.Rejected>(
            mismatch.admit(
                RuntimeIngress.EmergencyCloseRequested(
                    epoch, OperationId(RuntimeRunId("run-local"), 2), acceptance(seq3, OperationId(RuntimeRunId("run-local"), 4)),
                )
            ).admission
        )

        // Verified exact record: accepted, Close effect emitted.
        val accepted = mismatch.admit(
            RuntimeIngress.EmergencyCloseRequested(epoch, OperationId(RuntimeRunId("run-local"), 2), acceptance(seq3))
        )
        assertIs<PipelineAdmission.Accepted>(accepted.admission)
        assertIs<RuntimeEffect.Close>(accepted.effects.single())
    }

    @Test
    fun trace_replay_reconstructs_ledger_watermark_and_next_sequence() {
        val runId = RuntimeRunId("run-1")
        fun target(ordinal: Long, seq: Long) =
            DispatchTarget(runId, RuntimeEpochId(runId, epoch.localSequence), ordinal, 0, seq)
        val history = DispatchHistory(
            entries = listOf(
                DispatchHistoryEntry.Started(DispatchStartedRecord(target(1, 1), "Open")),
                DispatchHistoryEntry.Started(DispatchStartedRecord(target(3, 2), "Generate")),
                DispatchHistoryEntry.Started(DispatchStartedRecord(target(9, 3), "Close")),
                DispatchHistoryEntry.Outcome(
                    DispatchOutcomeRecord(target(1, 1), DispatchOutcome.DISPATCHED)
                ),
                DispatchHistoryEntry.Outcome(
                    DispatchOutcomeRecord(target(3, 2), DispatchOutcome.UNKNOWN)
                ),
                DispatchHistoryEntry.Resolution(
                    DispatchResolutionRecord.create(
                        "resolution-1", target(3, 2),
                        ResolutionClassification.CONFIRMED_DISPATCHED,
                        "human-1", "acceptance-1", "verified dispatched",
                        listOf("evidence-1"),
                    )
                ),
            ),
        )
        val replayed = DispatchLedgerReplay.replay(history)
        assertEquals(
            listOf(
                DispatchRecordStatus.DISPATCHED,
                DispatchRecordStatus.RESOLVED_CONFIRMED_DISPATCHED,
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
                DispatchHistory(entries = listOf(
                    DispatchHistoryEntry.Started(
                        DispatchStartedRecord(DispatchTarget(runId, RuntimeEpochId(runId, epoch.localSequence), 1, 0, 2), "Open")
                    )
                ))
            )
        }
        // Outcome for unstarted sequence.
        assertFailsWith<IllegalArgumentException> {
            DispatchLedgerReplay.replay(
                DispatchHistory(entries = listOf(
                    DispatchHistoryEntry.Started(
                        DispatchStartedRecord(DispatchTarget(runId, RuntimeEpochId(runId, epoch.localSequence), 1, 0, 1), "Open")
                    ),
                    DispatchHistoryEntry.Outcome(
                        DispatchOutcomeRecord(
                            DispatchTarget(runId, RuntimeEpochId(runId, epoch.localSequence), 2, 0, 2), DispatchOutcome.DISPATCHED,
                        )
                    ),
                ))
            )
        }
        // Resolution without UNKNOWN outcome.
        assertFailsWith<IllegalArgumentException> {
            DispatchLedgerReplay.replay(
                DispatchHistory(entries = listOf(
                    DispatchHistoryEntry.Started(
                        DispatchStartedRecord(DispatchTarget(runId, RuntimeEpochId(runId, epoch.localSequence), 1, 0, 1), "Open")
                    ),
                    DispatchHistoryEntry.Outcome(
                        DispatchOutcomeRecord(
                            DispatchTarget(runId, RuntimeEpochId(runId, epoch.localSequence), 1, 0, 1), DispatchOutcome.DISPATCHED,
                        )
                    ),
                    DispatchHistoryEntry.Resolution(
                        DispatchResolutionRecord.create(
                            "resolution-1", DispatchTarget(runId, RuntimeEpochId(runId, epoch.localSequence), 1, 0, 1),
                            ResolutionClassification.CONFIRMED_DISPATCHED,
                            "human-1", "acceptance-1", "verified", listOf("evidence-1"),
                        )
                    ),
                ))
            )
        }
    }

    @Test
    fun gate_exception_is_commit_unknown_and_outcome_append_is_explicit() {
        var executed = false
        val host = RuntimeHostBoundary { executed = true; null }
        val effect = RuntimeEffect.Close(EffectId(AdmissionOrdinal(1), 0), RuntimeEpochId(RuntimeRunId("run-1"), epoch.localSequence), OperationId(RuntimeRunId("run-1"), 2))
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
            DurableDispatchGate(throwing, host, RuntimeRunId("run-1"))
                .dispatch(
                    DispatchStartedRecord(
                        DispatchTarget(RuntimeRunId("run-1"), RuntimeEpochId(RuntimeRunId("run-1"), epoch.localSequence), 1, 0, 1), "Close",
                    ), effect,
                ),
        )
        assertEquals(false, executed)
    }

    @Test
    fun delivery_callbacks_run_outside_dispatcher_lock() {
        val seen = mutableListOf<String>()
        lateinit var dispatcher: DeliveryDispatcher
        val generation = GenerationId(RuntimeRunId("run-local"), 1)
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
            onDeliveryDiscarded = { _, _ -> error("must not discard") },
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
        // Report the Open dispatch first: PENDING_REPORT bars normal Close.
        admission.admit(
            RuntimeIngress.EffectDispatchReported(
                admission.snapshot().dispatchLedger.single().target!!,
                DispatchOutcome.DISPATCHED,
            )
        )
        admission.admit(RuntimeIngress.CloseRequested(epoch, OperationId(RuntimeRunId("run-local"), 2)))
        admission.admit(RuntimeIngress.CloseSucceeded(OperationId(RuntimeRunId("run-local"), 2)))
        assertEquals(1, notifications.size, "unsubscribed listener must not be notified")
    }
}
