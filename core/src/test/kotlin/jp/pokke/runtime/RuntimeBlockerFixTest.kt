package jp.pokke.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * B1-B7 blocker-fix tests (2026-12-20 re-audit): Run/Epoch target binding,
 * Resolution evidence, RiskAcceptance binding/TTL/one-shot, Gate identity,
 * Replay append-order validation, Admission->Gate executor path, explicit
 * Delivery discard + Error propagation. Fake ports prove JVM contract only.
 */
class RuntimeBlockerFixTest {
    private val model = ModelRef("tiny-model", "v1", "a".repeat(64))
    private val epoch = RuntimeEpochId(RuntimeRunId("run-local"), 1)
    private val openId = OperationId(RuntimeRunId("run-local"), 1)

    private fun openedAdmission(
        verifier: RiskAcceptanceVerifier? = null,
        nowMillis: () -> Long = { 1_000L },
        monotonicMillis: () -> Long = nowMillis,
    ): RuntimeAdmission {
        val admission = RuntimeAdmission(
            PipelineState(), riskAcceptanceVerifier = verifier,
            nowMillis = nowMillis, monotonicMillis = monotonicMillis,
        )
        admission.admit(RuntimeIngress.OpenRequested(epoch, openId, model))
        admission.admit(RuntimeIngress.OpenSucceeded(epoch, openId))
        return admission
    }

    private fun unknownTarget(admission: RuntimeAdmission): DispatchTarget {
        val target = admission.snapshot().dispatchLedger.single().target!!
        admission.admit(RuntimeIngress.EffectDispatchReported(target, DispatchOutcome.UNKNOWN))
        return target
    }

    private fun resolution(
        target: DispatchTarget,
        classification: ResolutionClassification,
        id: String = "resolution-1",
        reason: String = "verified",
    ) = DispatchResolutionRecord.create(
        id, target, classification, "human-1", "acceptance-1", reason,
        listOf("evidence-1"),
    )

    private fun acceptance(
        seq: Long,
        approvalId: String = "approval-1",
        actorId: String = "human-1",
        expiresAtMillis: Long = 10_000L,
        evidenceRefs: List<String> = listOf("evidence-1"),
    ) = RiskAcceptanceRecord.create(
        approvalId = approvalId, acceptanceId = "acceptance-1",
        resolutionId = "resolution-1", actorId = actorId,
        targetEpoch = epoch, closeOperationId = OperationId(RuntimeRunId("run-local"), 2),
        unresolvedEffectSequences = setOf(seq),
        reason = "accept unknown dispatch risk", evidenceRefs = evidenceRefs,
        deadline = RiskAcceptanceDeadline(expiresAtMillis - RiskAcceptanceDeadline.TTL_MILLIS),
        reauthenticationRef = "reauth-1",
    )

    // B1: old-Run / wrong-Epoch callbacks never mutate the current ledger.
    @Test
    fun stale_run_and_epoch_dispatch_callbacks_are_state_neutral() {
        val admission = openedAdmission()
        val target = admission.snapshot().dispatchLedger.single().target!!
        val before = admission.snapshot()

        val oldRun = target.copy(
            runId = RuntimeRunId("run-old"),
            epoch = RuntimeEpochId(RuntimeRunId("run-old"), epoch.localSequence),
        )
        val staleRun = admission.admit(
            RuntimeIngress.EffectDispatchReported(oldRun, DispatchOutcome.DISPATCHED)
        )
        assertIs<PipelineAdmission.StaleRun>(staleRun.admission)
        assertEquals(before, admission.snapshot())

        val wrongEpoch = target.copy(epoch = RuntimeEpochId(RuntimeRunId("run-local"), 4))
        val staleEpoch = admission.admit(
            RuntimeIngress.EffectDispatchReported(wrongEpoch, DispatchOutcome.DISPATCHED)
        )
        assertIs<PipelineAdmission.StaleEpoch>(staleEpoch.admission)
        assertEquals(before, admission.snapshot())

        // Same sequence, wrong EffectId: rejected, ledger unchanged.
        val wrongEffect = target.copy(effectOrdinal = target.effectOrdinal + 99)
        assertIs<PipelineAdmission.Rejected>(
            admission.admit(
                RuntimeIngress.EffectDispatchReported(wrongEffect, DispatchOutcome.DISPATCHED)
            ).admission
        )
        assertEquals(before, admission.snapshot())

        // Resolution from old Run likewise cannot resolve the current record.
        admission.admit(RuntimeIngress.EffectDispatchReported(target, DispatchOutcome.UNKNOWN))
        val beforeResolve = admission.snapshot()
        assertIs<PipelineAdmission.StaleRun>(
            admission.admit(
                RuntimeIngress.DispatchResolved(
                    resolution(oldRun, ResolutionClassification.CONFIRMED_DISPATCHED)
                )
            ).admission
        )
        assertEquals(beforeResolve, admission.snapshot())
    }

    // B2: classification, STILL_UNKNOWN, idempotency, no auto re-dispatch.
    @Test
    fun resolution_classifications_idempotency_and_no_redispatch() {
        val admission = openedAdmission()
        val target = unknownTarget(admission)

        val stillUnknown = admission.admit(
            RuntimeIngress.DispatchResolved(
                resolution(target, ResolutionClassification.STILL_UNKNOWN)
            )
        )
        assertIs<PipelineAdmission.Accepted>(stillUnknown.admission)
        assertTrue(stillUnknown.effects.isEmpty())
        assertEquals(
            DispatchRecordStatus.UNKNOWN_UNRESOLVED,
            admission.snapshot().dispatchLedger.single().status,
        )
        assertTrue(admission.snapshot().hasUnresolvedDispatchUnknown)

        val confirmed = resolution(
            target, ResolutionClassification.CONFIRMED_NOT_DISPATCHED, id = "resolution-2",
        )
        val resolved = admission.admit(RuntimeIngress.DispatchResolved(confirmed))
        assertIs<PipelineAdmission.Accepted>(resolved.admission)
        assertTrue(resolved.effects.isEmpty(), "ConfirmedNotDispatched must not re-dispatch")
        assertEquals(
            DispatchRecordStatus.RESOLVED_CONFIRMED_NOT_DISPATCHED,
            admission.snapshot().dispatchLedger.single().status,
        )

        // Exact re-delivery (same id + hash) is idempotent.
        val again = admission.admit(RuntimeIngress.DispatchResolved(confirmed))
        assertIs<PipelineAdmission.Accepted>(again.admission)
        assertTrue(again.effects.isEmpty())

        // Same id, different content: rejected.
        val conflicting = resolution(
            target, ResolutionClassification.CONFIRMED_DISPATCHED,
            id = "resolution-2", reason = "different",
        )
        assertEquals(
            AdmissionRejection.IDENTIFIER_REUSED,
            assertIs<PipelineAdmission.Rejected>(
                admission.admit(RuntimeIngress.DispatchResolved(conflicting)).admission
            ).reason,
        )

        // Tampered canonical hash cannot even be constructed.
        assertFailsWith<IllegalArgumentException> {
            confirmed.copy(reason = "tampered")
        }
    }

    // B3: TTL, verifier result binding, Trace append + independent verify, one-shot.
    @Test
    fun risk_acceptance_ttl_binding_trace_verify_and_one_shot() {
        val trace = FakeTracePort()
        val gate = DurableDispatchGate(trace, RuntimeHostBoundary { null }, RuntimeRunId("run-local"))

        // Unrecorded record does not verify; after append it does.
        val admission = openedAdmission(verifier = gate.riskAcceptanceVerifier())
        val target = unknownTarget(admission)
        val record = acceptance(target.effectSequence)
        assertEquals(false, gate.verifyRiskAcceptance(record))
        assertIs<PipelineAdmission.Rejected>(
            admission.admit(
                RuntimeIngress.EmergencyCloseRequested(epoch, OperationId(RuntimeRunId("run-local"), 2), record)
            ).admission
        )
        assertEquals(TraceAppendResult.COMMITTED, gate.recordRiskAcceptance(record))
        assertEquals(true, gate.verifyRiskAcceptance(record))
        // A different fact (different evidence/hash) does not verify.
        assertEquals(
            false,
            gate.verifyRiskAcceptance(
                acceptance(target.effectSequence, evidenceRefs = listOf("evidence-2"))
            ),
        )
        val accepted = admission.admit(
            RuntimeIngress.EmergencyCloseRequested(epoch, OperationId(RuntimeRunId("run-local"), 2), record)
        )
        assertIs<PipelineAdmission.Accepted>(accepted.admission)
        assertTrue(record.approvalId in admission.snapshot().consumedRiskApprovalIds)

        // Expired TTL: rejected even with a confirming verifier.
        val expiredAdmission = openedAdmission(
            verifier = RiskAcceptanceVerifier { rec, _ ->
                RiskAcceptanceVerification(true, rec.approvalId, rec.canonicalHash, rec.actorId)
            },
            nowMillis = { 20_000L },
        )
        val expiredTarget = unknownTarget(expiredAdmission)
        assertIs<PipelineAdmission.Rejected>(
            expiredAdmission.admit(
                RuntimeIngress.EmergencyCloseRequested(
                    epoch, OperationId(RuntimeRunId("run-local"), 2),
                    acceptance(expiredTarget.effectSequence, expiresAtMillis = 10_000L),
                )
            ).admission
        )

        // Verifier confirming a different actor/hash cannot authorise.
        val mismatchAdmission = openedAdmission(
            verifier = RiskAcceptanceVerifier { rec, _ ->
                RiskAcceptanceVerification(true, rec.approvalId, rec.canonicalHash, "someone-else")
            },
        )
        val mismatchTarget = unknownTarget(mismatchAdmission)
        assertIs<PipelineAdmission.Rejected>(
            mismatchAdmission.admit(
                RuntimeIngress.EmergencyCloseRequested(
                    epoch, OperationId(RuntimeRunId("run-local"), 2), acceptance(mismatchTarget.effectSequence),
                )
            ).admission
        )
    }

    // B3 TTL boundary / verifier TOCTOU: the TTL window is
    // [issuedAtMillis, expiresAtMillis). Admission checks it before the
    // verifier runs, but verification itself can take time: if the clock
    // crosses the expiry while/after the verifier confirms the record,
    // Admission must re-check the TTL after verification (atomically
    // with the state transition) and reject as expired -- the
    // EmergencyClose must not execute and the one-shot Approval must not
    // be consumed. Exactly at expiresAtMillis is already expired;
    // expiresAtMillis - 1 is the last valid instant (positive control).
    @Test
    fun risk_acceptance_ttl_rechecked_after_verifier_at_expiry_boundary() {
        // Each scenario: clock starts inside the TTL (1_000, record
        // issued 0 / expires 10_000); the verifier confirms the exact
        // record but advances the clock to [advanceTo] before returning,
        // modelling verification that straddles the expiry.
        fun scenario(advanceTo: Long): Pair<RuntimeAdmission, RuntimeAdmissionResult> {
            var now = 1_000L
            var verifierContextNow: Long? = null
            val admission = openedAdmission(
                verifier = RiskAcceptanceVerifier { rec, context ->
                    verifierContextNow = context.nowMillis
                    now = advanceTo
                    RiskAcceptanceVerification(
                        true, rec.approvalId, rec.canonicalHash, rec.actorId,
                    )
                },
                nowMillis = { now },
            )
            val target = unknownTarget(admission)
            val result = admission.admit(
                RuntimeIngress.EmergencyCloseRequested(
                    epoch, OperationId(RuntimeRunId("run-local"), 2),
                    acceptance(target.effectSequence, expiresAtMillis = 10_000L),
                ),
            )
            // The verifier was entered with a still-valid TTL, so any
            // rejection below is the post-verifier re-check, not the
            // pre-verifier check.
            assertEquals(1_000L, verifierContextNow)
            return admission to result
        }

        // Positive control: verifier returns at expiresAt - 1, still
        // inside the TTL: EmergencyClose is accepted and executes.
        val (validAdmission, valid) = scenario(advanceTo = 9_999L)
        assertIs<PipelineAdmission.Accepted>(valid.admission)
        assertEquals(1, valid.effects.size, "Close effect must be emitted")
        assertEquals(PipelinePhase.CLOSING, validAdmission.snapshot().phase)
        assertTrue(
            "approval-1" in validAdmission.snapshot().consumedRiskApprovalIds,
        )

        // Exactly at expiry and just after it: rejected as expired even
        // though the verifier confirmed the record, no Close effect, no
        // state transition, Approval not consumed, record still
        // unresolved-for-close.
        for (advanceTo in listOf(10_000L, 10_001L)) {
            val (admission, result) = scenario(advanceTo)
            assertEquals(
                AdmissionRejection.RISK_ACCEPTANCE_INVALID,
                assertIs<PipelineAdmission.Rejected>(result.admission).reason,
                "clock at $advanceTo (expiry 10_000) after verifier must reject",
            )
            assertTrue(result.effects.isEmpty(), "no Close effect may execute")
            assertEquals(PipelinePhase.READY, admission.snapshot().phase)
            assertTrue(
                admission.snapshot().consumedRiskApprovalIds.isEmpty(),
                "expired-after-verifier must not consume the Approval",
            )
            assertEquals(
                DispatchRecordStatus.UNKNOWN_UNRESOLVED,
                admission.snapshot().dispatchLedger.single().status,
            )
            assertTrue(admission.snapshot().hasUnresolvedForClose)
        }

        // Wall-clock rollback during verification must not extend the
        // TTL: wall time returns inside the window, but monotonic elapsed
        // reaches the remaining TTL, so the Approval is expired.
        var wall = 9_000L
        var monotonic = 9_000L
        val rollbackAdmission = openedAdmission(
            verifier = RiskAcceptanceVerifier { rec, _ ->
                wall = 1_000L // rollback: wall clock back inside the window
                monotonic = 10_000L // 1_000 ms elapsed = remaining TTL
                RiskAcceptanceVerification(
                    true, rec.approvalId, rec.canonicalHash, rec.actorId,
                )
            },
            nowMillis = { wall },
            monotonicMillis = { monotonic },
        )
        val rollbackTarget = unknownTarget(rollbackAdmission)
        val rollback = rollbackAdmission.admit(
            RuntimeIngress.EmergencyCloseRequested(
                epoch, OperationId(RuntimeRunId("run-local"), 2),
                acceptance(rollbackTarget.effectSequence, expiresAtMillis = 10_000L),
            ),
        )
        assertEquals(
            AdmissionRejection.RISK_ACCEPTANCE_INVALID,
            assertIs<PipelineAdmission.Rejected>(rollback.admission).reason,
            "wall rollback must not extend RiskAcceptance TTL",
        )
        assertTrue(rollback.effects.isEmpty())
        assertTrue(rollbackAdmission.snapshot().consumedRiskApprovalIds.isEmpty())
    }

    // B4: mismatched record/effect never reaches the host or the Trace.
    @Test
    fun gate_rejects_mismatched_record_effect_identity() {
        var executed = false
        val host = RuntimeHostBoundary { executed = true; null }
        val trace = FakeTracePort()
        val gate = DurableDispatchGate(trace, host, RuntimeRunId("run-1"))
        val effect = RuntimeEffect.Close(
            EffectId(AdmissionOrdinal(1), 0),
            RuntimeEpochId(RuntimeRunId("run-1"), epoch.localSequence),
            OperationId(RuntimeRunId("run-1"), 2),
        )
        val good = DispatchTarget(RuntimeRunId("run-1"), RuntimeEpochId(RuntimeRunId("run-1"), epoch.localSequence), 1, 0, 1)
        val mismatches = listOf(
            DispatchStartedRecord(good.copy(effectOrdinal = 2), "Close"),
            DispatchStartedRecord(good.copy(epoch = RuntimeEpochId(RuntimeRunId("run-1"), 5)), "Close"),
            DispatchStartedRecord(good, "Open"),
            DispatchStartedRecord(good.copy(effectIndex = 1), "Close"),
        )
        for (record in mismatches) {
            assertEquals(DurableDispatchResult.BindingMismatch, gate.dispatch(record, effect))
        }
        assertEquals(false, executed)
        assertTrue(trace.started.isEmpty(), "mismatch must not append DispatchStarted")
        assertIs<DurableDispatchResult.Executed>(
            gate.dispatch(DispatchStartedRecord(good, "Close"), effect)
        )
        assertEquals(true, executed)
    }

    // B5: append order, Run/target mismatch, duplicates, outcome preservation.
    @Test
    fun replay_validates_append_order_and_preserves_outcomes() {
        val runId = RuntimeRunId("run-1")
        fun target(ordinal: Long, seq: Long, run: RuntimeRunId = runId) =
            DispatchTarget(run, RuntimeEpochId(run, epoch.localSequence), ordinal, 0, seq)
        fun started(ordinal: Long, seq: Long, run: RuntimeRunId = runId) =
            DispatchHistoryEntry.Started(
                DispatchStartedRecord(target(ordinal, seq, run), "Open")
            )

        // Reversed Started append order is not sorted away.
        assertFailsWith<IllegalArgumentException> {
            DispatchLedgerReplay.replay(DispatchHistory(listOf(started(2, 2), started(1, 1))))
        }
        // Outcome before its Started entry.
        assertFailsWith<IllegalArgumentException> {
            DispatchLedgerReplay.replay(
                DispatchHistory(
                    listOf(
                        DispatchHistoryEntry.Outcome(
                            DispatchOutcomeRecord(target(1, 1), DispatchOutcome.DISPATCHED)
                        ),
                        started(1, 1),
                    )
                )
            )
        }
        // Run mismatch between Started and Outcome.
        assertFailsWith<IllegalArgumentException> {
            DispatchLedgerReplay.replay(
                DispatchHistory(
                    listOf(
                        started(1, 1),
                        DispatchHistoryEntry.Outcome(
                            DispatchOutcomeRecord(
                                target(1, 1, RuntimeRunId("run-old")),
                                DispatchOutcome.DISPATCHED,
                            )
                        ),
                    )
                )
            )
        }
        // Duplicate Outcome.
        assertFailsWith<IllegalArgumentException> {
            DispatchLedgerReplay.replay(
                DispatchHistory(
                    listOf(
                        started(1, 1),
                        DispatchHistoryEntry.Outcome(
                            DispatchOutcomeRecord(target(1, 1), DispatchOutcome.DISPATCHED)
                        ),
                        DispatchHistoryEntry.Outcome(
                            DispatchOutcomeRecord(target(1, 1), DispatchOutcome.FAILED)
                        ),
                    )
                )
            )
        }
        // DISPATCHED vs FAILED preserved distinctly; watermark advances over both.
        val replayed = DispatchLedgerReplay.replay(
            DispatchHistory(
                listOf(
                    started(1, 1), started(2, 2),
                    DispatchHistoryEntry.Outcome(
                        DispatchOutcomeRecord(target(1, 1), DispatchOutcome.DISPATCHED)
                    ),
                    DispatchHistoryEntry.Outcome(
                        DispatchOutcomeRecord(target(2, 2), DispatchOutcome.FAILED)
                    ),
                )
            )
        )
        assertEquals(
            listOf(DispatchRecordStatus.DISPATCHED, DispatchRecordStatus.FAILED),
            replayed.dispatchLedger.map { it.status },
        )
        assertEquals(
            listOf(DispatchOutcome.DISPATCHED, DispatchOutcome.FAILED),
            replayed.dispatchLedger.map { it.outcome },
        )
        assertEquals(2L, replayed.dispatchWatermark)
    }

    // B6 + gate append matrix: executor is the Admission->Gate path.
    @Test
    fun executor_runs_effects_only_through_gate_and_records_outcome() {
        val trace = FakeTracePort()
        val executedKinds = mutableListOf<String>()
        val host = RuntimeHostBoundary { effect ->
            executedKinds += effect::class.simpleName ?: "?"
            when (effect) {
                is RuntimeEffect.Open -> RuntimeIngress.OpenSucceeded(effect.epoch, effect.operationId)
                else -> null
            }
        }
        val admission = RuntimeAdmission(PipelineState())
        val executor = RuntimeEffectExecutor(admission, DurableDispatchGate(trace, host, admission.runId))
        val result = executor.admitAndExecute(
            RuntimeIngress.OpenRequested(epoch, openId, model)
        )
        assertEquals(listOf("Open"), executedKinds)
        assertIs<DurableDispatchResult.Executed>(result.dispatchResults.single())
        assertEquals(listOf(TraceAppendResult.COMMITTED), result.outcomeAppendResults)
        assertEquals(1, trace.started.size)
        assertEquals(1, trace.outcomes.size)
        assertEquals(DispatchOutcome.DISPATCHED, trace.outcomes.single().outcome)
        assertEquals(
            DispatchRecordStatus.DISPATCHED,
            admission.snapshot().dispatchLedger.single().status,
        )
        assertEquals(PipelinePhase.READY, admission.snapshot().phase)
    }

    @Test
    fun gate_and_outcome_append_results_are_individually_surfaced() {
        val effect = RuntimeEffect.Close(
            EffectId(AdmissionOrdinal(1), 0),
            RuntimeEpochId(RuntimeRunId("run-1"), epoch.localSequence),
            OperationId(RuntimeRunId("run-1"), 2),
        )
        val started = DispatchStartedRecord(
            DispatchTarget(RuntimeRunId("run-1"), RuntimeEpochId(RuntimeRunId("run-1"), epoch.localSequence), 1, 0, 1), "Close",
        )
        for ((append, expected) in listOf(
            TraceAppendResult.NOT_COMMITTED to DurableDispatchResult.NotCommitted,
            TraceAppendResult.UNKNOWN to DurableDispatchResult.CommitUnknown,
        )) {
            var executed = false
            val gate = DurableDispatchGate(
                FakeTracePort(appendResult = append),
                RuntimeHostBoundary { executed = true; null },
                RuntimeRunId("run-1"),
            )
            assertEquals(expected, gate.dispatch(started, effect))
            assertEquals(false, executed)
        }
        // Host exception after COMMITTED: UNKNOWN, never FAILED.
        val throwingGate = DurableDispatchGate(
            FakeTracePort(),
            RuntimeHostBoundary { throw IllegalStateException("host boom") },
            RuntimeRunId("run-1"),
        )
        assertIs<DurableDispatchResult.HostFailedUnknown>(throwingGate.dispatch(started, effect))
        // Outcome append results pass through individually.
        for (append in TraceAppendResult.entries) {
            val gate = DurableDispatchGate(
                FakeTracePort(appendResult = append), RuntimeHostBoundary { null },
                RuntimeRunId("run-1"),
            )
            assertEquals(
                append,
                gate.recordOutcome(
                    DispatchOutcomeRecord(started.target, DispatchOutcome.DISPATCHED)
                ),
            )
        }
    }

    // B7: explicit discard facts, failed-state discard, Error propagation.
    @Test
    fun delivery_failure_discards_queued_tickets_explicitly_and_error_propagates() {
        val generation = GenerationId(RuntimeRunId("run-local"), 1)
        fun ticket(ordinal: Long, text: String) = DeliveryTicket(
            DeliveryId(AdmissionOrdinal(ordinal)), epoch, generation,
            GenerationEvent.TokenDelta(generation, text),
        )
        val failed = mutableListOf<DeliveryTicket>()
        val discarded = mutableListOf<DeliveryTicket>()
        lateinit var dispatcher: DeliveryDispatcher
        dispatcher = DeliveryDispatcher(
            observer = { event ->
                if ((event as GenerationEvent.TokenDelta).text == "first") {
                    dispatcher.dispatch(ticket(2, "queued-1"))
                    dispatcher.dispatch(ticket(3, "queued-2"))
                    throw IllegalStateException("observer boom")
                }
            },
            onAcknowledged = { },
            onDeliveryFailed = { t, _ -> failed += t },
            onDeliveryDiscarded = { t, _ -> discarded += t },
        )
        dispatcher.dispatch(ticket(1, "first"))
        assertEquals(listOf(1L), failed.map { it.id.ordinal.value })
        assertEquals(listOf(2L, 3L), discarded.map { it.id.ordinal.value })
        // Failed state: later tickets are explicitly discarded, not dropped.
        dispatcher.dispatch(ticket(4, "late"))
        assertEquals(listOf(2L, 3L, 4L), discarded.map { it.id.ordinal.value })

        // JVM Error: queued tickets still discarded explicitly, Error propagates.
        val errorDiscarded = mutableListOf<DeliveryTicket>()
        lateinit var errorDispatcher: DeliveryDispatcher
        errorDispatcher = DeliveryDispatcher(
            observer = { event ->
                if ((event as GenerationEvent.TokenDelta).text == "first") {
                    errorDispatcher.dispatch(ticket(2, "queued"))
                    throw OutOfMemoryError("simulated")
                }
            },
            onAcknowledged = { },
            onDeliveryFailed = { _, _ -> error("Error must not become failure callback") },
            onDeliveryDiscarded = { t, _ -> errorDiscarded += t },
        )
        assertFailsWith<OutOfMemoryError> { errorDispatcher.dispatch(ticket(1, "first")) }
        assertEquals(listOf(2L), errorDiscarded.map { it.id.ordinal.value })
    }
}
