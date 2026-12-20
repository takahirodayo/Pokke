package jp.pokke.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Migration tests for the 21 legacy Lifecycle/Gate tests (#4/#17 covered elsewhere). */
class RuntimeMigrationTest {
    private val model = ModelRef("tiny-model", "v1", "a".repeat(64))
    private val epoch = RuntimeEpochId(RuntimeRunId("run-local"), 1)
    private val generation = GenerationId(RuntimeRunId("run-local"), 1)
    private val openId = OperationId(RuntimeRunId("run-local"), 1)
    private val request = GenerationRequest("prompt", 128)

    private fun accepted(state: PipelineState, ingress: RuntimeIngress): PipelineState =
        assertIs<PipelineAdmission.Accepted>(RuntimePipelineReducer.reduce(state, ingress)).state

    /**
     * Reports every PENDING_REPORT dispatch as DISPATCHED, as the Executor
     * composition does before a normal Close: PENDING_REPORT is part of
     * the unresolved-for-close set and bars Close (P0-2).
     */
    private fun reportPendingDispatches(state: PipelineState): PipelineState {
        var current = state
        for (record in state.dispatchLedger.filter {
            it.status == DispatchRecordStatus.PENDING_REPORT
        }) {
            current = accepted(
                current,
                RuntimeIngress.EffectDispatchReported(
                    record.target!!, DispatchOutcome.DISPATCHED,
                ),
            )
        }
        return current
    }

    private fun opened(): PipelineState {
        var state = PipelineState()
        state = accepted(state, RuntimeIngress.OpenRequested(epoch, openId, model))
        return accepted(state, RuntimeIngress.OpenSucceeded(epoch, openId))
    }

    private fun generating(): PipelineState =
        accepted(opened(), RuntimeIngress.GenerationRequested(epoch, generation, request))

    private fun started(): PipelineState =
        accepted(generating(), RuntimeIngress.SdkEventObserved(epoch, GenerationEvent.Started(generation)))

    @Test
    fun duplicate_open_and_mismatched_open_success_are_rejected() {
        var state = accepted(PipelineState(), RuntimeIngress.OpenRequested(epoch, openId, model))
        assertIs<PipelineAdmission.Rejected>(
            RuntimePipelineReducer.reduce(state, RuntimeIngress.OpenRequested(epoch, OperationId(RuntimeRunId("run-local"), 3), model))
        )
        assertIs<PipelineAdmission.ProtocolViolation>(
            RuntimePipelineReducer.reduce(state, RuntimeIngress.OpenSucceeded(epoch, OperationId(RuntimeRunId("run-local"), 5)))
        )
        // Generation before open confirmation is rejected (fresh state).
        state = accepted(PipelineState(), RuntimeIngress.OpenRequested(epoch, openId, model))
        assertIs<PipelineAdmission.Rejected>(
            RuntimePipelineReducer.reduce(state, RuntimeIngress.GenerationRequested(epoch, generation, request))
        )
    }

    @Test
    fun second_generation_start_is_rejected_while_generating() {
        val state = generating()
        assertIs<PipelineAdmission.Rejected>(
            RuntimePipelineReducer.reduce(
                state,
                RuntimeIngress.GenerationRequested(epoch, GenerationId(RuntimeRunId("run-local"), 2), request),
            )
        )
        assertIs<PipelineAdmission.Rejected>(
            RuntimePipelineReducer.reduce(state, RuntimeIngress.GenerationRequested(epoch, generation, request))
        )
    }

    @Test
    fun cancel_acceptance_keeps_cancelling_until_terminal() {
        var state = started()
        state = accepted(state, RuntimeIngress.CancelRequested(epoch, generation))
        assertEquals(PipelinePhase.CANCELLING, state.phase)
        assertEquals(generation, state.activeGenerationId)
        val again = RuntimePipelineReducer.reduce(state, RuntimeIngress.CancelRequested(epoch, generation))
        assertEquals(
            AdmissionRejection.ALREADY_REQUESTED,
            assertIs<PipelineAdmission.Rejected>(again).reason,
        )
        assertIs<PipelineAdmission.Rejected>(
            RuntimePipelineReducer.reduce(
                state,
                RuntimeIngress.GenerationRequested(epoch, GenerationId(RuntimeRunId("run-local"), 2), request),
            )
        )
    }

    @Test
    fun generation_before_recreation_is_rejected() {
        var state = started()
        state = accepted(state, RuntimeIngress.CancelRequested(epoch, generation))
        state = accepted(state, RuntimeIngress.SdkEventObserved(epoch, GenerationEvent.Cancelled(generation)))
        // Ack Started first, then Cancelled.
        state = accepted(state, RuntimeIngress.DeliveryAcknowledged(epoch, state.pendingDeliveries.first().id))
        state = accepted(state, RuntimeIngress.DeliveryAcknowledged(epoch, state.pendingDeliveries.first().id))
        assertEquals(PipelinePhase.RESET_REQUIRED, state.phase)
        assertIs<PipelineAdmission.Rejected>(
            RuntimePipelineReducer.reduce(
                state,
                RuntimeIngress.GenerationRequested(epoch, GenerationId(RuntimeRunId("run-local"), 2), request),
            )
        )
        assertIs<PipelineAdmission.ProtocolViolation>(
            RuntimePipelineReducer.reduce(
                state,
                RuntimeIngress.ConversationResetSucceeded(epoch, GenerationId(RuntimeRunId("run-local"), 3), RuntimeEpochId(RuntimeRunId("run-local"), 2)),
            )
        )
    }

    @Test
    fun reset_failure_faults_until_close_then_reopen() {
        var state = started()
        state = accepted(state, RuntimeIngress.CancelRequested(epoch, generation))
        state = accepted(state, RuntimeIngress.SdkEventObserved(epoch, GenerationEvent.Cancelled(generation)))
        state = accepted(state, RuntimeIngress.DeliveryAcknowledged(epoch, state.pendingDeliveries.first().id))
        state = accepted(state, RuntimeIngress.DeliveryAcknowledged(epoch, state.pendingDeliveries.first().id))
        state = accepted(
            state,
            RuntimeIngress.ConversationResetFailed(
                epoch, generation, RuntimeFailure(RuntimeErrorCode.CONVERSATION_RESET_FAILED),
            ),
        )
        assertEquals(PipelinePhase.FAULTED, state.phase)
        assertEquals(RuntimeErrorCode.CONVERSATION_RESET_FAILED, state.primaryFault?.code)
        assertIs<PipelineAdmission.Rejected>(
            RuntimePipelineReducer.reduce(
                state,
                RuntimeIngress.OpenRequested(RuntimeEpochId(RuntimeRunId("run-local"), 2), OperationId(RuntimeRunId("run-local"), 3), model),
            )
        )
        state = accepted(
            reportPendingDispatches(state),
            RuntimeIngress.CloseRequested(epoch, OperationId(RuntimeRunId("run-local"), 2)),
        )
        state = accepted(state, RuntimeIngress.CloseSucceeded(OperationId(RuntimeRunId("run-local"), 2)))
        state = accepted(
            state,
            RuntimeIngress.OpenRequested(RuntimeEpochId(RuntimeRunId("run-local"), 2), OperationId(RuntimeRunId("run-local"), 3), model),
        )
        assertEquals(PipelinePhase.INITIALIZING, state.phase)
    }

    @Test
    fun missing_terminal_faults_without_fabricating_sdk_event() {
        val state = started()
        val next = accepted(state, RuntimeIngress.TerminalObservationMissing(epoch, generation))
        assertEquals(PipelinePhase.FAULTED, next.phase)
        assertEquals(RuntimeErrorCode.TERMINAL_EVENT_MISSING, next.primaryFault?.code)
        assertEquals(null, next.terminalObservation)
        assertIs<PipelineAdmission.Rejected>(
            RuntimePipelineReducer.reduce(
                next,
                RuntimeIngress.GenerationRequested(epoch, GenerationId(RuntimeRunId("run-local"), 2), request),
            )
        )
    }

    @Test
    fun generation_failure_faults_and_stale_callback_is_neutral() {
        var state = started()
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch,
                GenerationEvent.Failed(generation, RuntimeFailure(RuntimeErrorCode.GENERATION_FAILED)),
            ),
        )
        assertEquals(PipelinePhase.FAULTED, state.phase)
        val absorbed = RuntimePipelineReducer.reduce(
            state,
            RuntimeIngress.SdkEventObserved(epoch, GenerationEvent.Completed(generation, "stop")),
        )
        assertIs<PipelineAdmission.Absorbed>(absorbed)
        assertEquals(RuntimeErrorCode.GENERATION_FAILED, absorbed.state.primaryFault?.code)
        assertEquals(state.nextAdmissionOrdinal, absorbed.state.nextAdmissionOrdinal)
    }

    @Test
    fun mismatched_close_success_is_rejected() {
        var state = reportPendingDispatches(opened())
        state = accepted(state, RuntimeIngress.CloseRequested(epoch, OperationId(RuntimeRunId("run-local"), 2)))
        assertIs<PipelineAdmission.Rejected>(
            RuntimePipelineReducer.reduce(state, RuntimeIngress.CloseSucceeded(OperationId(RuntimeRunId("run-local"), 4)))
        )
        state = accepted(state, RuntimeIngress.CloseSucceeded(OperationId(RuntimeRunId("run-local"), 2)))
        assertEquals(PipelinePhase.CLOSED, state.phase)
        assertEquals(null, state.model)
    }

    @Test
    fun close_failed_rejects_reopen_and_foreign_epoch_retry() {
        var state = reportPendingDispatches(opened())
        state = accepted(state, RuntimeIngress.CloseRequested(epoch, OperationId(RuntimeRunId("run-local"), 2)))
        state = accepted(
            state,
            RuntimeIngress.CloseFailed(OperationId(RuntimeRunId("run-local"), 2), RuntimeFailure(RuntimeErrorCode.CLOSE_FAILED)),
        )
        assertEquals(PipelinePhase.FAULTED, state.phase)
        // Reopen rejected while CloseFailed unresolved.
        assertIs<PipelineAdmission.Rejected>(
            RuntimePipelineReducer.reduce(
                state,
                RuntimeIngress.OpenRequested(RuntimeEpochId(RuntimeRunId("run-local"), 2), OperationId(RuntimeRunId("run-local"), 3), model),
            )
        )
        // Retry against a foreign epoch is stale, not accepted.
        assertIs<PipelineAdmission.StaleEpoch>(
            RuntimePipelineReducer.reduce(
                state,
                RuntimeIngress.CloseRequested(RuntimeEpochId(RuntimeRunId("run-local"), 6), OperationId(RuntimeRunId("run-local"), 6)),
            )
        )
        // Retry against the invalidated epoch is allowed once the failed
        // Close Effect's dispatch report has landed (PENDING_REPORT bars
        // normal Close).
        state = accepted(
            reportPendingDispatches(state),
            RuntimeIngress.CloseRequested(epoch, OperationId(RuntimeRunId("run-local"), 6)),
        )
        assertEquals(PipelinePhase.CLOSING, state.phase)
    }

    @Test
    fun token_delta_after_terminal_is_rejected() {
        var state = started()
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(epoch, GenerationEvent.Completed(generation, "stop")),
        )
        assertIs<PipelineAdmission.ProtocolViolation>(
            RuntimePipelineReducer.reduce(
                state,
                RuntimeIngress.SdkEventObserved(epoch, GenerationEvent.TokenDelta(generation, "late")),
            )
        )
    }

    @Test
    fun events_after_poison_are_absorbed_without_delivery() {
        var state = generating()
        val violation = RuntimePipelineReducer.reduce(
            state,
            RuntimeIngress.SdkEventObserved(epoch, GenerationEvent.TokenDelta(generation, "early")),
        )
        state = assertIs<PipelineAdmission.ProtocolViolation>(violation).state
        assertEquals(PipelinePhase.FAULTED, state.phase)
        val absorbed = RuntimePipelineReducer.reduce(
            state,
            RuntimeIngress.SdkEventObserved(epoch, GenerationEvent.Started(generation)),
        )
        assertIs<PipelineAdmission.Absorbed>(absorbed)
        assertTrue(absorbed.state.pendingDeliveries.isEmpty())
        assertEquals(1, absorbed.state.diagnosticAbsorbedCount)
    }

    @Test
    fun duplicate_started_is_protocol_violation() {
        val state = started()
        assertIs<PipelineAdmission.ProtocolViolation>(
            RuntimePipelineReducer.reduce(
                state,
                RuntimeIngress.SdkEventObserved(epoch, GenerationEvent.Started(generation)),
            )
        )
    }

    @Test
    fun reentrant_observer_delivery_is_serialized() {
        val seen = mutableListOf<String>()
        lateinit var dispatcher: DeliveryDispatcher
        val second = DeliveryTicket(
            DeliveryId(AdmissionOrdinal(2)), epoch, generation,
            GenerationEvent.TokenDelta(generation, "b"),
        )
        dispatcher = DeliveryDispatcher(
            observer = { event ->
                seen += event::class.simpleName ?: "?"
                if (event is GenerationEvent.Started) dispatcher.dispatch(second)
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
    fun generation_id_mismatch_three_way_classification() {
        val state = started()
        // Old epoch: StaleEpoch, state-neutral.
        val stale = RuntimePipelineReducer.reduce(
            state,
            RuntimeIngress.SdkEventObserved(
                RuntimeEpochId(RuntimeRunId("run-local"), 7),
                GenerationEvent.TokenDelta(generation, "x"),
            ),
        )
        assertIs<PipelineAdmission.StaleEpoch>(stale)
        assertEquals(state, stale.state)
        // Current epoch, mismatched generation ID: ProtocolViolation.
        val violation = RuntimePipelineReducer.reduce(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch,
                GenerationEvent.TokenDelta(GenerationId(RuntimeRunId("run-local"), 3), "x"),
            ),
        )
        assertIs<PipelineAdmission.ProtocolViolation>(violation)
        // FAULTED, same generation late event: absorbed, invariants unchanged.
        val faulted = violation.state
        val absorbed = RuntimePipelineReducer.reduce(
            faulted,
            RuntimeIngress.SdkEventObserved(epoch, GenerationEvent.TokenDelta(generation, "late")),
        )
        assertIs<PipelineAdmission.Absorbed>(absorbed)
        assertEquals(faulted.primaryFault, absorbed.state.primaryFault)
        assertEquals(faulted.nextAdmissionOrdinal, absorbed.state.nextAdmissionOrdinal)
        assertEquals(faulted.nextEffectSequence, absorbed.state.nextEffectSequence)
        assertEquals(faulted.pendingDeliveries, absorbed.state.pendingDeliveries)
        assertEquals(faulted.dispatchWatermark, absorbed.state.dispatchWatermark)
    }

    @Test
    fun non_terminal_observer_failure_faults_without_redelivery() {
        val failures = mutableListOf<DeliveryTicket>()
        val dispatcher = DeliveryDispatcher(
            observer = { throw IllegalStateException("observer boom") },
            onAcknowledged = { error("must not ack") },
            onDeliveryFailed = { ticket, _ -> failures += ticket },
            onDeliveryDiscarded = { ticket, _ -> failures += ticket },
        )
        val ticket = DeliveryTicket(
            DeliveryId(AdmissionOrdinal(1)), epoch, generation, GenerationEvent.Started(generation),
        )
        dispatcher.dispatch(ticket)
        assertEquals(listOf(ticket), failures)
        // Reducer side: DeliveryFailed faults and clears pending without redelivery.
        var state = started()
        val first = state.pendingDeliveries.first()
        state = accepted(
            state,
            RuntimeIngress.DeliveryFailed(
                epoch, first.id, RuntimeFailure(RuntimeErrorCode.PROTOCOL_VIOLATION),
            ),
        )
        assertEquals(PipelinePhase.FAULTED, state.phase)
        assertTrue(state.pendingDeliveries.isEmpty())
    }

    @Test
    fun operation_id_cross_reuse_is_rejected() {
        val state = opened()
        assertIs<PipelineAdmission.Rejected>(
            RuntimePipelineReducer.reduce(state, RuntimeIngress.CloseRequested(epoch, openId))
        )
    }

    @Test
    fun concurrent_generation_starts_allow_one_winner() {
        val admission = RuntimeAdmission(PipelineState())
        admission.admit(RuntimeIngress.OpenRequested(epoch, openId, model))
        admission.admit(RuntimeIngress.OpenSucceeded(epoch, openId))
        val results = java.util.Collections.synchronizedList(mutableListOf<PipelineAdmission>())
        val threads = (1..8).map { i ->
            Thread {
                results += admission.admit(
                    RuntimeIngress.GenerationRequested(epoch, GenerationId(RuntimeRunId("run-local"), 100L + i), request)
                ).admission
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(1, results.count { it is PipelineAdmission.Accepted })
    }

    @Test
    fun runtime_options_reject_automatic_tool_execution() {
        assertFailsWith<IllegalArgumentException> {
            RuntimeOptions(automaticToolCalling = true)
        }
        assertEquals(false, RuntimeOptions().automaticToolCalling)
    }

    @Test
    fun cancel_does_not_notify_cancelled_until_terminal() {
        val admission = RuntimeAdmission(PipelineState())
        admission.admit(RuntimeIngress.OpenRequested(epoch, openId, model))
        admission.admit(RuntimeIngress.OpenSucceeded(epoch, openId))
        admission.admit(RuntimeIngress.GenerationRequested(epoch, generation, request))
        val startedResult = admission.admit(
            RuntimeIngress.SdkEventObserved(epoch, GenerationEvent.Started(generation))
        )
        admission.admit(RuntimeIngress.CancelRequested(epoch, generation))
        assertEquals(PipelinePhase.CANCELLING, admission.snapshot().phase)
        assertTrue(startedResult.notifications.isEmpty())
        val terminal = admission.admit(
            RuntimeIngress.SdkEventObserved(epoch, GenerationEvent.Cancelled(generation))
        )
        assertEquals(PipelinePhase.TERMINAL_DELIVERY_PENDING, admission.snapshot().phase)
        assertTrue(terminal.deliveries.single().event is GenerationEvent.Cancelled)
    }

    @Test
    fun options_and_request_travel_ingress_to_effect_without_state_copy() {
        val admission = RuntimeAdmission(PipelineState())
        val options = RuntimeOptions(backendPreference = RuntimeBackendPreference.CPU)
        val open = admission.admit(RuntimeIngress.OpenRequested(epoch, openId, model, options))
        assertEquals(options, assertIs<RuntimeEffect.Open>(open.effects.single()).options)
        admission.admit(RuntimeIngress.OpenSucceeded(epoch, openId))
        val gen = admission.admit(RuntimeIngress.GenerationRequested(epoch, generation, request))
        assertEquals(request, assertIs<RuntimeEffect.Generate>(gen.effects.single()).request)
        // PipelineState has no prompt/options field by construction; ledger records kinds only.
        assertEquals(listOf("Open", "Generate"), admission.snapshot().dispatchLedger.map { it.kind })
    }

    @Test
    fun dispatch_unknown_blocks_normal_close_until_resolution() {
        val admission = RuntimeAdmission(PipelineState(), riskAcceptanceVerifier = RiskAcceptanceVerifier { record, _ ->
            RiskAcceptanceVerification(true, record.approvalId, record.canonicalHash, record.actorId)
        })
        admission.admit(RuntimeIngress.OpenRequested(epoch, openId, model))
        admission.admit(RuntimeIngress.OpenSucceeded(epoch, openId))
        val seq = admission.snapshot().dispatchLedger.single().effectSequence
        val target = admission.snapshot().dispatchLedger.single().target!!
        admission.admit(RuntimeIngress.EffectDispatchReported(target, DispatchOutcome.UNKNOWN))
        assertEquals(seq, admission.snapshot().dispatchWatermark)
        assertTrue(admission.snapshot().hasUnresolvedDispatchUnknown)
        val blocked = admission.admit(RuntimeIngress.CloseRequested(epoch, OperationId(RuntimeRunId("run-local"), 2)))
        assertEquals(
            AdmissionRejection.DISPATCH_UNKNOWN_PENDING,
            assertIs<PipelineAdmission.Rejected>(blocked.admission).reason,
        )
        assertTrue(blocked.effects.isEmpty())
        // Emergency close requires a bound, independently verified RiskAcceptanceRecord.
        val emergency = admission.admit(
            RuntimeIngress.EmergencyCloseRequested(
                epoch, OperationId(RuntimeRunId("run-local"), 2),
                RiskAcceptanceRecord.create(
                    approvalId = "approval-1", acceptanceId = "acceptance-1",
                    resolutionId = "resolution-1", actorId = "human-1",
                    targetEpoch = epoch, closeOperationId = OperationId(RuntimeRunId("run-local"), 2),
                    unresolvedEffectSequences = setOf(seq),
                    reason = "accept unknown dispatch risk",
                    evidenceRefs = listOf("evidence-1"),
                    deadline = RiskAcceptanceDeadline(
                        RuntimeRunId("run-local"), System.nanoTime() / 1_000_000L,
                    ),
                    reauthenticationRef = "reauth-1",
                ),
            )
        )
        assertIs<PipelineAdmission.Accepted>(emergency.admission)
        assertIs<RuntimeEffect.Close>(emergency.effects.single())
        // Resolution emits no effect (no automatic re-dispatch).
        val resolved = admission.admit(
            RuntimeIngress.DispatchResolved(
                DispatchResolutionRecord.create(
                    "resolution-1", target,
                    ResolutionClassification.CONFIRMED_NOT_DISPATCHED,
                    "human-1", "acceptance-1", "verified not dispatched",
                    listOf("evidence-1"),
                )
            )
        )
        assertIs<PipelineAdmission.Accepted>(resolved.admission)
        assertTrue(resolved.effects.isEmpty())
    }

    @Test
    fun stale_run_callback_is_rejected_state_neutral() {
        val runId = RuntimeRunId("run-1")
        val state = PipelineState(runId = runId)
        val oldEpoch = RuntimeEpochId(RuntimeRunId("run-0"), 1)
        val result = RuntimePipelineReducer.reduce(
            state,
            RuntimeIngress.OpenRequested(oldEpoch, OperationId(RuntimeRunId("run-0"), 1), model),
        )
        assertIs<PipelineAdmission.StaleRun>(result)
        assertEquals(state, result.state)
    }

    @Test
    fun waiter_requeries_and_pending_timeout_does_not_fail_operation() {
        val admission = RuntimeAdmission(PipelineState())
        admission.admit(RuntimeIngress.OpenRequested(epoch, openId, model))
        var now = 0L
        val waiter = OperationWaiter(
            admission, pollIntervalMillis = 10, maxWaitMillis = 30,
            sleep = { now += it }, tickerNanos = { now * 1_000_000L },
        )
        assertEquals(OperationState.PENDING, waiter.await(openId))
        assertEquals(OperationState.PENDING, admission.operationState(openId))
        admission.admit(RuntimeIngress.OpenSucceeded(epoch, openId))
        assertEquals(OperationState.SUCCEEDED, waiter.await(openId))
    }

    @Test
    fun dispatch_started_must_commit_before_effect_execution() {
        var executed = false
        val host = RuntimeHostBoundary { executed = true; null }
        val effect = RuntimeEffect.Close(EffectId(AdmissionOrdinal(1), 0), RuntimeEpochId(RuntimeRunId("run-1"), epoch.localSequence), OperationId(RuntimeRunId("run-1"), 2))
        val started = DispatchStartedRecord(
            DispatchTarget(RuntimeRunId("run-1"), RuntimeEpochId(RuntimeRunId("run-1"), epoch.localSequence), 1, 0, 1), "Close",
        )
        val failingTrace = FakeTracePort(appendResult = TraceAppendResult.NOT_COMMITTED)
        val result = DurableDispatchGate(failingTrace, host, RuntimeRunId("run-1")).dispatch(started, effect)
        assertEquals(DurableDispatchResult.NotCommitted, result)
        assertEquals(false, executed)

        val unknownTrace = FakeTracePort(appendResult = TraceAppendResult.UNKNOWN)
        assertEquals(
            DurableDispatchResult.CommitUnknown,
            DurableDispatchGate(unknownTrace, host, RuntimeRunId("run-1")).dispatch(started, effect),
        )
        assertEquals(false, executed)

        val okTrace = FakeTracePort()
        val gate = DurableDispatchGate(okTrace, host, RuntimeRunId("run-1"))
        assertIs<DurableDispatchResult.Executed>(gate.dispatch(started, effect))
        assertEquals(true, executed)
        // Restart restore: Started without Outcome restores as DispatchUnknown.
        val restored = gate.restoreUnresolved()
        assertEquals(DispatchRecordStatus.UNKNOWN_UNRESOLVED, restored.single().status)
        assertEquals(2L, gate.restoreLedger().nextEffectSequence)
    }
}

/** In-memory Fake Trace/EventStore port; proves JVM contract only, not durability. */
class FakeTracePort(
    var appendResult: TraceAppendResult = TraceAppendResult.COMMITTED,
) : RuntimeTracePort {
    val started = mutableListOf<DispatchStartedRecord>()
    val outcomes = mutableListOf<DispatchOutcomeRecord>()
    val resolutions = mutableListOf<DispatchResolutionRecord>()
    val riskAcceptances = mutableListOf<RiskAcceptanceRecord>()

    val entries = mutableListOf<DispatchHistoryEntry>()

    /**
     * Per-kind append results consumed in order before falling back to
     * [appendResult], plus attempt counters that count every call --
     * including NOT_COMMITTED/UNKNOWN attempts that record nothing -- so
     * composition tests can assert exactly what was (not) attempted.
     */
    val startedResultQueue = mutableListOf<TraceAppendResult>()
    val outcomeResultQueue = mutableListOf<TraceAppendResult>()
    var startedAttempts = 0
    var outcomeAttempts = 0

    override fun appendDispatchStarted(record: DispatchStartedRecord): TraceAppendResult {
        startedAttempts++
        val result = if (startedResultQueue.isEmpty()) {
            appendResult
        } else {
            startedResultQueue.removeAt(0)
        }
        if (result == TraceAppendResult.COMMITTED) {
            started += record
            entries += DispatchHistoryEntry.Started(record)
        }
        return result
    }
    override fun appendDispatchOutcome(record: DispatchOutcomeRecord): TraceAppendResult {
        outcomeAttempts++
        val result = if (outcomeResultQueue.isEmpty()) {
            appendResult
        } else {
            outcomeResultQueue.removeAt(0)
        }
        if (result == TraceAppendResult.COMMITTED) {
            outcomes += record
            entries += DispatchHistoryEntry.Outcome(record)
        }
        return result
    }
    override fun appendDispatchResolution(record: DispatchResolutionRecord): TraceAppendResult {
        if (appendResult == TraceAppendResult.COMMITTED) {
            resolutions += record
            entries += DispatchHistoryEntry.Resolution(record)
        }
        return appendResult
    }
    override fun appendRiskAcceptance(record: RiskAcceptanceRecord): TraceAppendResult {
        if (appendResult == TraceAppendResult.COMMITTED) {
            riskAcceptances += record
            entries += DispatchHistoryEntry.RiskAcceptance(record)
        }
        return appendResult
    }
    override fun verifyRiskAcceptance(record: RiskAcceptanceRecord): Boolean =
        record in riskAcceptances
    override fun loadDispatchHistory(): DispatchHistory = DispatchHistory(entries.toList())
}
