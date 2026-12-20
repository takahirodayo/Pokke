package jp.pokke.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * P0/P1 follow-up audit fixes (2026-12-20), composition coverage:
 * RuntimeEffectExecutor + RuntimeAdmission + FakeTracePort, asserting Host
 * calls, Outcome appends, Observation re-admissions, Close/EmergencyClose
 * decisions, and restart sequence/recovery. Fake ports prove JVM contract
 * only, never real Provider durability.
 */
class RuntimeP0P1FixTest {
    private val model = ModelRef("tiny-model", "v1", "a".repeat(64))
    private val run1 = RuntimeRunId("run-1")
    private val epoch = RuntimeEpochId(run1, 1)
    private val openId = OperationId(run1, 1)
    private val generation = GenerationId(run1, 1)

    /** Host that records every call kind and answers Open/Generate. */
    private fun recordingHost(
        calls: MutableList<String>,
        generateFails: Boolean = false,
    ) = RuntimeHostBoundary { effect ->
        calls += effect::class.simpleName ?: "?"
        when (effect) {
            is RuntimeEffect.Open ->
                RuntimeIngress.OpenSucceeded(effect.epoch, effect.operationId)
            is RuntimeEffect.Generate -> {
                if (generateFails) throw IllegalStateException("host boom")
                RuntimeIngress.SdkEventObserved(
                    effect.epoch, GenerationEvent.Started(effect.generationId),
                )
            }
            else -> null
        }
    }

    /** Admission+Executor opened through the Gate (Open seq1 DISPATCHED). */
    private fun openedExecutor(
        trace: FakeTracePort,
        host: RuntimeHostBoundary,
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

    /**
     * Generate (seq2) + Cancel (seq3) Effects from two admissions, combined
     * into one batch so loop continuation/halt is observable. Phase is
     * CANCELLING and Started has not been observed yet.
     */
    private fun generateAndCancelBatch(
        admission: RuntimeAdmission,
    ): RuntimeAdmissionResult {
        val generate = admission.admit(
            RuntimeIngress.GenerationRequested(
                epoch, generation, GenerationRequest("prompt", 128),
            ),
        )
        val cancel = admission.admit(RuntimeIngress.CancelRequested(epoch, generation))
        return RuntimeAdmissionResult(
            PipelineAdmission.Accepted(admission.snapshot()),
            generate.effects + cancel.effects,
        )
    }

    private fun acceptance(
        seqs: Set<Long>,
        targetEpoch: RuntimeEpochId = epoch,
        closeId: OperationId = OperationId(run1, 2),
        approvalId: String = "approval-1",
    ) = RiskAcceptanceRecord.create(
        approvalId = approvalId, acceptanceId = "acceptance-1",
        resolutionId = "resolution-1", actorId = "human-1",
        targetEpoch = targetEpoch, closeOperationId = closeId,
        unresolvedEffectSequences = seqs,
        reason = "accept unresolved dispatch risk",
        evidenceRefs = listOf("evidence-1"),
        deadline = RiskAcceptanceDeadline(targetEpoch.runId, 0),
        reauthenticationRef = "reauth-1",
    )

    // Positive control: a clean multi-Effect batch runs every Effect,
    // appends every Outcome, and re-admits the Host observation.
    @Test
    fun executor_clean_batch_runs_all_effects_and_readmits_observation() {
        val trace = FakeTracePort()
        val calls = mutableListOf<String>()
        val (admission, executor) = openedExecutor(trace, recordingHost(calls))
        val result = executor.executeAdmitted(generateAndCancelBatch(admission))

        assertEquals(false, result.halted)
        assertEquals(listOf("Open", "Generate", "Cancel"), calls)
        assertEquals(
            listOf(TraceAppendResult.COMMITTED, TraceAppendResult.COMMITTED),
            result.outcomeAppendResults,
        )
        assertEquals(1, result.observationResults.size)
        assertTrue(admission.snapshot().startedObserved)
        assertEquals(
            listOf(
                DispatchRecordStatus.DISPATCHED,
                DispatchRecordStatus.DISPATCHED,
                DispatchRecordStatus.DISPATCHED,
            ),
            admission.snapshot().dispatchLedger.map { it.status },
        )
        assertTrue(executor.unresolvedDispatches.isEmpty())
        assertTrue(admission.snapshot().unresolvedForCloseEffectSequences.isEmpty())
    }

    // P0-1: Gate NotCommitted / CommitUnknown / BindingMismatch halt the
    // batch: later Effects and observations never run.
    @Test
    fun executor_halts_batch_on_gate_not_committed_commit_unknown_and_mismatch() {
        for (append in listOf(
            TraceAppendResult.NOT_COMMITTED, TraceAppendResult.UNKNOWN,
        )) {
            val trace = FakeTracePort()
            val calls = mutableListOf<String>()
            val (admission, executor) = openedExecutor(trace, recordingHost(calls))
            val batch = generateAndCancelBatch(admission)
            trace.startedResultQueue += append

            val result = executor.executeAdmitted(batch)
            assertTrue(result.halted, "append=$append must halt")
            assertEquals(1, result.dispatchResults.size)
            assertEquals(listOf("Open"), calls, "Host must not run for $append")
            assertEquals(2, trace.startedAttempts, "Cancel must not be attempted")
            assertEquals(1, trace.outcomeAttempts, "no Outcome append for $append")
            assertTrue(result.observationResults.isEmpty())
            assertEquals(false, admission.snapshot().startedObserved)
            assertEquals(
                listOf(
                    DispatchRecordStatus.DISPATCHED,
                    DispatchRecordStatus.PENDING_REPORT,
                    DispatchRecordStatus.PENDING_REPORT,
                ),
                admission.snapshot().dispatchLedger.map { it.status },
            )
            assertEquals(
                setOf(2L, 3L),
                admission.snapshot().unresolvedForCloseEffectSequences,
            )

            if (append == TraceAppendResult.NOT_COMMITTED) {
                // Proven absent + Host provably not called: explicit retry
                // of the same batch is safe and completes.
                assertTrue(executor.unresolvedDispatches.isEmpty())
                val retry = executor.executeAdmitted(batch)
                assertEquals(false, retry.halted)
                assertEquals(listOf("Open", "Generate", "Cancel"), calls)
            } else {
                // CommitUnknown is held unresolved; re-execution is refused
                // without Host call or any further append attempt.
                assertEquals(
                    listOf(UnresolvedDispatchKind.STARTED_COMMIT_UNKNOWN),
                    executor.unresolvedDispatches.map { it.kind },
                )
                val again = executor.executeAdmitted(batch)
                assertTrue(again.halted)
                assertIs<DurableDispatchResult.BlockedUnresolved>(
                    again.dispatchResults.single(),
                )
                assertEquals(listOf("Open"), calls)
                assertEquals(2, trace.startedAttempts)
                assertEquals(1, trace.outcomeAttempts)
            }
        }

        // BindingMismatch (Effect with no ledger record) also halts before
        // the following real Effect.
        val trace = FakeTracePort()
        val calls = mutableListOf<String>()
        val (admission, executor) = openedExecutor(trace, recordingHost(calls))
        val batch = generateAndCancelBatch(admission)
        val fabricated = RuntimeEffect.Close(
            EffectId(AdmissionOrdinal(99), 0), epoch, OperationId(run1, 4),
        )
        val result = executor.executeAdmitted(
            batch.copy(effects = listOf(fabricated) + batch.effects),
        )
        assertTrue(result.halted)
        assertEquals(
            listOf<DurableDispatchResult>(DurableDispatchResult.BindingMismatch),
            result.dispatchResults,
        )
        assertEquals(listOf("Open"), calls)
        assertEquals(1, trace.startedAttempts)
        assertTrue(result.observationResults.isEmpty())
    }

    // P0-1: Outcome append NOT_COMMITTED after Host execution: no later
    // Effect, no observation re-admission, no re-dispatch; only the proven
    // Outcome append may be retried, then the observation may be admitted.
    @Test
    fun executor_outcome_not_committed_halts_and_only_outcome_append_retries() {
        val trace = FakeTracePort()
        val calls = mutableListOf<String>()
        val (admission, executor) = openedExecutor(trace, recordingHost(calls))
        val batch = generateAndCancelBatch(admission)
        trace.outcomeResultQueue += TraceAppendResult.NOT_COMMITTED

        val result = executor.executeAdmitted(batch)
        assertTrue(result.halted)
        assertEquals(listOf("Open", "Generate"), calls, "Cancel must not run")
        assertEquals(2, trace.outcomeAttempts)
        assertTrue(result.observationResults.isEmpty())
        assertIs<RuntimeIngress.SdkEventObserved>(result.pendingObservation)
        assertEquals(false, admission.snapshot().startedObserved)
        assertEquals(
            DispatchRecordStatus.PENDING_REPORT,
            admission.snapshot().dispatchLedger[1].status,
        )
        val held = executor.unresolvedDispatches.single()
        assertEquals(UnresolvedDispatchKind.OUTCOME_APPEND_NOT_COMMITTED, held.kind)
        assertEquals(DispatchOutcome.DISPATCHED, held.outcome)

        // Re-executing the batch never re-dispatches the Host.
        val again = executor.executeAdmitted(batch)
        assertIs<DurableDispatchResult.BlockedUnresolved>(again.dispatchResults.single())
        assertEquals(listOf("Open", "Generate"), calls)
        assertEquals(2, trace.outcomeAttempts)

        // Retry only the Outcome append; then admit the held observation.
        assertEquals(
            TraceAppendResult.COMMITTED, executor.retryOutcomeAppend(held.target),
        )
        assertEquals(
            DispatchRecordStatus.DISPATCHED,
            admission.snapshot().dispatchLedger[1].status,
        )
        assertTrue(executor.unresolvedDispatches.isEmpty())
        val observation = executor.admitAndExecute(result.pendingObservation!!)
        assertEquals(false, observation.halted)
        assertTrue(admission.snapshot().startedObserved)
        assertEquals(1, admission.snapshot().pendingDeliveries.size)
        // Cancel was never dispatched and remains unresolved-for-close.
        assertEquals(setOf(3L), admission.snapshot().unresolvedForCloseEffectSequences)
    }

    // P0-1 + P1-5: Outcome append UNKNOWN is never blindly re-appended or
    // re-dispatched; restart replay restores it UNKNOWN_UNRESOLVED and an
    // exact-target Resolution from the old Run reconciles it.
    @Test
    fun executor_outcome_unknown_restart_replay_and_old_run_resolution() {
        val trace = FakeTracePort()
        val calls = mutableListOf<String>()
        val (admission, executor) = openedExecutor(trace, recordingHost(calls))
        val batch = generateAndCancelBatch(admission)
        trace.outcomeResultQueue += TraceAppendResult.UNKNOWN

        val result = executor.executeAdmitted(batch)
        assertTrue(result.halted)
        assertEquals(listOf("Open", "Generate"), calls)
        assertTrue(result.observationResults.isEmpty())
        assertIs<RuntimeIngress.SdkEventObserved>(result.pendingObservation)
        val held = executor.unresolvedDispatches.single()
        assertEquals(UnresolvedDispatchKind.OUTCOME_APPEND_UNKNOWN, held.kind)

        // No blind Outcome re-append, no re-dispatch.
        assertNull(executor.retryOutcomeAppend(held.target))
        assertEquals(2, trace.outcomeAttempts)
        val again = executor.executeAdmitted(batch)
        assertIs<DurableDispatchResult.BlockedUnresolved>(again.dispatchResults.single())
        assertEquals(listOf("Open", "Generate"), calls)

        // Restart: Started-without-Outcome restores UNKNOWN_UNRESOLVED,
        // sequence continues globally, Cancel (never started) is absent.
        val restoredCalls = mutableListOf<String>()
        val restored = RuntimeEffectExecutor.restore(
            trace, recordingHost(restoredCalls), RuntimeRunId("run-2"),
        )
        val state = restored.admission.snapshot()
        assertEquals(RuntimeRunId("run-2"), state.runId)
        assertEquals(PipelinePhase.CLOSED, state.phase)
        assertEquals(
            listOf(
                DispatchRecordStatus.DISPATCHED,
                DispatchRecordStatus.UNKNOWN_UNRESOLVED,
            ),
            state.dispatchLedger.map { it.status },
        )
        assertEquals(3L, state.nextEffectSequence)
        assertEquals(setOf(2L), state.unresolvedForCloseEffectSequences)
        assertTrue(restoredCalls.isEmpty(), "restore must not re-dispatch")

        // Exact old-Run target Resolution is the reconciliation path.
        val resolved = restored.admission.admit(
            RuntimeIngress.DispatchResolved(
                DispatchResolutionRecord.create(
                    "resolution-1", held.target,
                    ResolutionClassification.CONFIRMED_DISPATCHED,
                    "human-1", "acceptance-1", "verified dispatched",
                    listOf("evidence-1"),
                ),
            ),
        )
        assertIs<PipelineAdmission.Accepted>(resolved.admission)
        assertTrue(resolved.effects.isEmpty(), "Resolution never re-dispatches")
        assertTrue(
            restored.admission.snapshot()
                .unresolvedForCloseEffectSequences.isEmpty(),
        )
    }

    // P0-1: Host exception (Outcome UNKNOWN, durably recorded) halts the
    // batch and the Effect is never re-dispatched.
    @Test
    fun executor_host_exception_unknown_halts_and_never_redispatches() {
        val trace = FakeTracePort()
        val calls = mutableListOf<String>()
        val (admission, executor) =
            openedExecutor(trace, recordingHost(calls, generateFails = true))
        val batch = generateAndCancelBatch(admission)

        val result = executor.executeAdmitted(batch)
        assertTrue(result.halted)
        assertIs<DurableDispatchResult.HostFailedUnknown>(result.dispatchResults.single())
        assertEquals(listOf(TraceAppendResult.COMMITTED), result.outcomeAppendResults)
        assertEquals(listOf("Open", "Generate"), calls, "Cancel must not run")
        assertTrue(result.observationResults.isEmpty())
        assertEquals(
            DispatchRecordStatus.UNKNOWN_UNRESOLVED,
            admission.snapshot().dispatchLedger[1].status,
        )
        assertEquals(
            listOf(UnresolvedDispatchKind.HOST_OUTCOME_UNKNOWN),
            executor.unresolvedDispatches.map { it.kind },
        )
        assertEquals(
            setOf(2L, 3L), admission.snapshot().unresolvedForCloseEffectSequences,
        )

        val again = executor.executeAdmitted(batch)
        assertTrue(again.halted)
        assertEquals(listOf("Open", "Generate"), calls, "no re-dispatch")
    }

    // P0-2/P0-3: PENDING_REPORT bars normal Close; EmergencyClose verifier
    // context and Reducer binding use the complete unresolved-for-close
    // set; empty or partial approval is rejected.
    @Test
    fun pending_report_bars_close_and_emergency_binds_complete_set() {
        val trace = FakeTracePort()
        val gate = DurableDispatchGate(
            trace, RuntimeHostBoundary { null }, run1,
        )
        var capturedContext: RiskAcceptanceVerificationContext? = null
        val admission = RuntimeAdmission(
            PipelineState(runId = run1),
            riskAcceptanceVerifier = RiskAcceptanceVerifier { record, context ->
                capturedContext = context
                gate.riskAcceptanceVerifier().verify(record, context)
            },
            monotonicMillis = { 1_000L },
        )
        admission.admit(RuntimeIngress.OpenRequested(epoch, openId, model))
        admission.admit(RuntimeIngress.OpenSucceeded(epoch, openId))
        assertEquals(PipelinePhase.READY, admission.snapshot().phase)
        assertEquals(setOf(1L), admission.snapshot().unresolvedForCloseEffectSequences)
        assertEquals(false, admission.snapshot().hasUnresolvedDispatchUnknown)

        // Normal Close cannot bypass the pending report.
        val blocked = admission.admit(
            RuntimeIngress.CloseRequested(epoch, OperationId(run1, 2)),
        )
        assertEquals(
            AdmissionRejection.DISPATCH_UNKNOWN_PENDING,
            assertIs<PipelineAdmission.Rejected>(blocked.admission).reason,
        )
        assertTrue(blocked.effects.isEmpty())
        assertEquals(PipelinePhase.READY, admission.snapshot().phase)

        // Empty approval cannot even be constructed.
        assertFailsWith<IllegalArgumentException> { acceptance(emptySet()) }

        // Approval bound to a different set is rejected, and the verifier
        // context shows the pending sequence.
        val wrongSet = acceptance(setOf(99L))
        assertEquals(
            TraceAppendResult.COMMITTED, gate.recordRiskAcceptance(wrongSet),
        )
        assertIs<PipelineAdmission.Rejected>(
            admission.admit(
                RuntimeIngress.EmergencyCloseRequested(
                    epoch, OperationId(run1, 2), wrongSet,
                ),
            ).admission,
        )
        assertEquals(setOf(1L), capturedContext?.unresolvedEffectSequences)

        // Approval bound to exactly the pending set, recorded in Trace,
        // authorises EmergencyClose.
        val exact = acceptance(setOf(1L), approvalId = "approval-2")
        assertEquals(TraceAppendResult.COMMITTED, gate.recordRiskAcceptance(exact))
        val emergency = admission.admit(
            RuntimeIngress.EmergencyCloseRequested(
                epoch, OperationId(run1, 2), exact,
            ),
        )
        assertIs<PipelineAdmission.Accepted>(emergency.admission)
        assertIs<RuntimeEffect.Close>(emergency.effects.single())
        assertEquals(setOf(1L), capturedContext?.unresolvedEffectSequences)

        // Mixed UNKNOWN + PENDING: partial (UNKNOWN-only) approval rejects,
        // complete-set approval accepts; normal Close is barred.
        val mixedState = PipelineState(
            phase = PipelinePhase.READY, epoch = epoch, runId = run1,
            dispatchLedger = listOf(
                DispatchRecord(
                    effectSequence = 1, kind = "Open",
                    status = DispatchRecordStatus.UNKNOWN_UNRESOLVED,
                    admissionOrdinal = 1, effectIndex = 0,
                    runId = run1, epoch = epoch, outcome = DispatchOutcome.UNKNOWN,
                ),
                DispatchRecord(
                    effectSequence = 2, kind = "Generate",
                    status = DispatchRecordStatus.PENDING_REPORT,
                    admissionOrdinal = 3, effectIndex = 0,
                    runId = run1, epoch = epoch,
                ),
            ),
            nextEffectSequence = 3,
        )
        var mixedContext: RiskAcceptanceVerificationContext? = null
        val mixed = RuntimeAdmission(
            mixedState,
            riskAcceptanceVerifier = RiskAcceptanceVerifier { record, context ->
                mixedContext = context
                RiskAcceptanceVerification(
                    true, record.approvalId, record.canonicalHash, record.actorId,
                )
            },
            monotonicMillis = { 1_000L },
        )
        assertEquals(setOf(1L, 2L), mixed.snapshot().unresolvedForCloseEffectSequences)
        assertIs<PipelineAdmission.Rejected>(
            mixed.admit(RuntimeIngress.CloseRequested(epoch, OperationId(run1, 2)))
                .admission,
        )
        assertIs<PipelineAdmission.Rejected>(
            mixed.admit(
                RuntimeIngress.EmergencyCloseRequested(
                    epoch, OperationId(run1, 2), acceptance(setOf(1L)),
                ),
            ).admission,
        )
        assertEquals(setOf(1L, 2L), mixedContext?.unresolvedEffectSequences)
        assertIs<PipelineAdmission.Accepted>(
            mixed.admit(
                RuntimeIngress.EmergencyCloseRequested(
                    epoch, OperationId(run1, 2),
                    acceptance(setOf(1L, 2L), approvalId = "approval-3"),
                ),
            ).admission,
        )
    }

    // P1-4: mandatory expected RunId on the direct Gate path, target Epoch
    // Run consistency, and Executor/Gate/Admission Run binding.
    @Test
    fun gate_expected_run_id_is_mandatory_on_direct_path() {
        val trace = FakeTracePort()
        var executed = false
        val gate = DurableDispatchGate(
            trace, RuntimeHostBoundary { executed = true; null }, run1,
        )
        // Record belongs to a foreign Run; Gate expected Run is run1.
        val effect = RuntimeEffect.Close(
            EffectId(AdmissionOrdinal(1), 0), epoch, OperationId(run1, 2),
        )
        val wrongRun = DispatchStartedRecord(
            DispatchTarget(RuntimeRunId("run-other"), RuntimeEpochId(RuntimeRunId("run-other"), epoch.localSequence), 1, 0, 1), "Close",
        )
        assertEquals(DurableDispatchResult.BindingMismatch, gate.dispatch(wrongRun, effect))
        assertEquals(false, executed)
        assertTrue(trace.started.isEmpty())

        val rightRun = DispatchStartedRecord(
            DispatchTarget(run1, RuntimeEpochId(run1, epoch.localSequence), 1, 0, 1), "Close",
        )
        assertIs<DurableDispatchResult.Executed>(gate.dispatch(rightRun, effect))
        assertEquals(true, executed)

        // A target whose Epoch carries a different Run cannot be built.
        assertFailsWith<IllegalArgumentException> {
            DispatchTarget(
                run1, RuntimeEpochId(RuntimeRunId("run-other"), 1), 1, 0, 1,
            )
        }
        // Executor refuses a Gate bound to a different Run than Admission.
        assertFailsWith<IllegalArgumentException> {
            RuntimeEffectExecutor(
                RuntimeAdmission(PipelineState(runId = run1)),
                DurableDispatchGate(
                    FakeTracePort(), RuntimeHostBoundary { null },
                    RuntimeRunId("run-2"),
                ),
            )
        }
    }

    // P1-5: restart factory injects Replay projection, sequence continues
    // globally across Runs, old-Run unresolved bars Close in the new Run
    // until RiskAcceptance bound to the complete set; recovery barrier
    // rejects fresh Admission over existing history and RunId reuse.
    @Test
    fun restart_factory_continues_sequence_and_old_unresolved_bars_close() {
        val trace = FakeTracePort()
        val calls = mutableListOf<String>()
        val (admission, executor) =
            openedExecutor(trace, recordingHost(calls, generateFails = true))
        val batch = generateAndCancelBatch(admission)
        assertTrue(executor.executeAdmitted(batch).halted)
        // History: seq1 Open DISPATCHED, seq2 Generate UNKNOWN.
        assertEquals(2, trace.started.size)

        val run2 = RuntimeRunId("run-2")
        val restoredCalls = mutableListOf<String>()
        val restored = RuntimeEffectExecutor.restore(
            trace, recordingHost(restoredCalls), run2, monotonicMillis = { 1_000L },
        )
        assertEquals(3L, restored.admission.snapshot().nextEffectSequence)
        assertEquals(
            setOf(2L), restored.admission.snapshot().unresolvedForCloseEffectSequences,
        )

        val epoch2 = RuntimeEpochId(run2, 2)
        val open2 = OperationId(run2, 3)
        val opened = restored.admitAndExecute(
            RuntimeIngress.OpenRequested(epoch2, open2, model),
        )
        assertEquals(false, opened.halted)
        assertEquals(listOf("Open"), restoredCalls)
        // New Run's first Effect continues the global sequence at 3.
        assertEquals(3L, trace.started.last().effectSequence)
        assertEquals(run2, trace.started.last().runId)
        assertEquals(PipelinePhase.READY, restored.admission.snapshot().phase)
        assertEquals(
            setOf(2L), restored.admission.snapshot().unresolvedForCloseEffectSequences,
        )

        // Old-Run unresolved bars normal Close in the new Run.
        val close2 = OperationId(run2, 6)
        val blocked = restored.admission.admit(
            RuntimeIngress.CloseRequested(epoch2, close2),
        )
        assertEquals(
            AdmissionRejection.DISPATCH_UNKNOWN_PENDING,
            assertIs<PipelineAdmission.Rejected>(blocked.admission).reason,
        )
        assertTrue(blocked.effects.isEmpty())

        // RiskAcceptance bound to the complete set {2}, recorded in Trace,
        // authorises EmergencyClose; the Close Effect takes sequence 4.
        val record = acceptance(setOf(2L), targetEpoch = epoch2, closeId = close2)
        assertEquals(
            TraceAppendResult.COMMITTED, restored.gate.recordRiskAcceptance(record),
        )
        val emergency = restored.admission.admit(
            RuntimeIngress.EmergencyCloseRequested(epoch2, close2, record),
        )
        assertIs<PipelineAdmission.Accepted>(emergency.admission)
        assertIs<RuntimeEffect.Close>(emergency.effects.single())
        assertEquals(
            4L, restored.admission.snapshot().dispatchLedger.last().effectSequence,
        )

        // RunId reuse over existing history is refused.
        assertFailsWith<IllegalArgumentException> {
            RuntimeEffectExecutor.restore(
                trace, recordingHost(mutableListOf()), run1,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            RuntimeEffectExecutor.restore(
                trace, recordingHost(mutableListOf()), run2,
            )
        }
        // Fresh Admission (sequence at 1) over existing history is refused
        // by the Executor recovery barrier.
        assertFailsWith<IllegalArgumentException> {
            RuntimeEffectExecutor(
                RuntimeAdmission(PipelineState(runId = RuntimeRunId("run-3"))),
                DurableDispatchGate(
                    trace, RuntimeHostBoundary { null }, RuntimeRunId("run-3"),
                ),
            )
        }
        // Empty history is the only case where sequence starts at 1.
        val fresh = RuntimeEffectExecutor.restore(
            FakeTracePort(), recordingHost(mutableListOf()), RuntimeRunId("run-9"),
        )
        assertEquals(1L, fresh.admission.snapshot().nextEffectSequence)
        assertTrue(fresh.admission.snapshot().dispatchLedger.isEmpty())
    }

    // P1-5: Replay sequence scope is global across Runs; old-Run
    // Resolution may follow a newer Run's Started, but a Started from an
    // earlier Run after a newer Run (split-brain) fails closed. Recorded
    // RiskAcceptance approvals replay as consumed.
    @Test
    fun replay_global_sequence_across_runs_and_run_reversion_fails() {
        val run2 = RuntimeRunId("run-2")
        val epoch2 = RuntimeEpochId(run2, 2)
        fun target(run: RuntimeRunId, ep: RuntimeEpochId, ordinal: Long, seq: Long) =
            DispatchTarget(run, ep, ordinal, 0, seq)
        val history = DispatchHistory(
            listOf(
                DispatchHistoryEntry.Started(
                    DispatchStartedRecord(target(run1, epoch, 1, 1), "Open"),
                ),
                DispatchHistoryEntry.Outcome(
                    DispatchOutcomeRecord(
                        target(run1, epoch, 1, 1), DispatchOutcome.UNKNOWN,
                    ),
                ),
                DispatchHistoryEntry.Started(
                    DispatchStartedRecord(target(run2, epoch2, 1, 2), "Open"),
                ),
                DispatchHistoryEntry.Outcome(
                    DispatchOutcomeRecord(
                        target(run2, epoch2, 1, 2), DispatchOutcome.DISPATCHED,
                    ),
                ),
                DispatchHistoryEntry.Resolution(
                    DispatchResolutionRecord.create(
                        "resolution-1", target(run1, epoch, 1, 1),
                        ResolutionClassification.CONFIRMED_NOT_DISPATCHED,
                        "human-1", "acceptance-1", "verified not dispatched",
                        listOf("evidence-1"),
                    ),
                ),
                DispatchHistoryEntry.RiskAcceptance(
                    acceptance(setOf(2L), targetEpoch = epoch2),
                ),
            ),
        )
        val replayed = DispatchLedgerReplay.replay(history)
        assertEquals(
            listOf(
                DispatchRecordStatus.RESOLVED_CONFIRMED_NOT_DISPATCHED,
                DispatchRecordStatus.DISPATCHED,
            ),
            replayed.dispatchLedger.map { it.status },
        )
        assertEquals(3L, replayed.nextEffectSequence)
        assertEquals(2L, replayed.dispatchWatermark)
        assertEquals(setOf("approval-1"), replayed.consumedRiskApprovalIds)
        assertEquals(setOf(run1, run2), replayed.historyRunIds)

        // Split-brain: earlier Run Started after newer Run Started.
        assertFailsWith<IllegalArgumentException> {
            DispatchLedgerReplay.replay(
                DispatchHistory(
                    history.entries + DispatchHistoryEntry.Started(
                        DispatchStartedRecord(target(run1, epoch, 9, 3), "Close"),
                    ),
                ),
            )
        }
    }
}
