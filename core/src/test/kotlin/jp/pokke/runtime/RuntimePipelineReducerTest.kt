package jp.pokke.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class RuntimePipelineReducerTest {
    private val model = ModelRef("tiny-model", "v1", "a".repeat(64))
    private val epoch = RuntimeEpochId(RuntimeRunId("run-local"), 1)
    private val generation = GenerationId(RuntimeRunId("run-local"), 1)
    private val openId = OperationId(RuntimeRunId("run-local"), 1)

    private fun opened(): PipelineState {
        var state = PipelineState()
        state = accepted(state, RuntimeIngress.OpenRequested(epoch, openId, model))
        state = accepted(state, RuntimeIngress.OpenSucceeded(epoch, openId))
        return state
    }

    private fun generating(): PipelineState {
        val state = opened()
        return accepted(state, RuntimeIngress.GenerationRequested(epoch, generation, GenerationRequest("prompt", 128)))
    }

    private fun accepted(state: PipelineState, ingress: RuntimeIngress): PipelineState =
        assertIs<PipelineAdmission.Accepted>(
            RuntimePipelineReducer.reduce(state, ingress)
        ).state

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

    @Test
    fun completed_terminal_is_observed_before_delivery_ack_commits_ready() {
        var state = generating()
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Started(generation),
            ),
        )
        val terminal = GenerationEvent.Completed(generation, "STOP")
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(epoch, terminal),
        )
        assertEquals(PipelinePhase.TERMINAL_DELIVERY_PENDING, state.phase)
        assertEquals(terminal, state.terminalObservation)

        state = accepted(
            state,
            RuntimeIngress.DeliveryAcknowledged(epoch, state.pendingDeliveries.first().id),
        )
        assertEquals(PipelinePhase.TERMINAL_DELIVERY_PENDING, state.phase)
        state = accepted(
            state,
            RuntimeIngress.DeliveryAcknowledged(epoch, state.pendingDeliveries.first().id),
        )
        assertEquals(PipelinePhase.READY, state.phase)
        assertEquals(terminal, state.terminalObservation)
    }

    @Test
    fun observer_failure_preserves_terminal_observation_and_faults_without_redelivery() {
        var state = generating()
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Started(generation),
            ),
        )
        val terminal = GenerationEvent.Completed(generation, "STOP")
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(epoch, terminal),
        )
        state = accepted(
            state,
            RuntimeIngress.DeliveryAcknowledged(epoch, state.pendingDeliveries.first().id),
        )
        state = accepted(
            state,
            RuntimeIngress.DeliveryFailed(
                epoch,
                state.pendingDeliveries.first().id,
                RuntimeFailure(RuntimeErrorCode.GENERATION_FAILED),
            ),
        )

        assertEquals(PipelinePhase.FAULTED, state.phase)
        assertEquals(terminal, state.terminalObservation)
        assertEquals(emptyList(), state.pendingDeliveries)
        assertIs<PipelineAdmission.Rejected>(
            RuntimePipelineReducer.reduce(
                state,
                RuntimeIngress.DeliveryAcknowledged(epoch, DeliveryId(AdmissionOrdinal(5))),
            )
        )
    }

    @Test
    fun cancelled_ack_requires_a_fresh_conversation_epoch() {
        var state = generating()
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Started(generation),
            ),
        )
        state = accepted(
            state,
            RuntimeIngress.CancelRequested(epoch, generation),
        )
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Cancelled(generation),
            ),
        )
        state = accepted(
            state,
            RuntimeIngress.DeliveryAcknowledged(epoch, state.pendingDeliveries.first().id),
        )
        state = accepted(
            state,
            RuntimeIngress.DeliveryAcknowledged(epoch, state.pendingDeliveries.first().id),
        )
        assertEquals(PipelinePhase.RESET_REQUIRED, state.phase)

        val nextEpoch = RuntimeEpochId(RuntimeRunId("run-local"), 2)
        state = accepted(
            state,
            RuntimeIngress.ConversationResetSucceeded(epoch, generation, nextEpoch),
        )
        assertEquals(PipelinePhase.READY, state.phase)
        assertEquals(nextEpoch, state.epoch)
        assertEquals(null, state.invalidatedGenerationId)
    }

    @Test
    fun stale_epoch_callback_is_state_neutral() {
        val state = opened()
        val result = RuntimePipelineReducer.reduce(
            state,
            RuntimeIngress.GenerationRequested(RuntimeEpochId(RuntimeRunId("run-local"), 8), generation, GenerationRequest("prompt", 128)),
        )
        assertIs<PipelineAdmission.StaleEpoch>(result)
        assertEquals(state, result.state)
    }

    @Test
    fun current_epoch_event_before_started_fails_closed() {
        val state = generating()
        val result = RuntimePipelineReducer.reduce(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.TokenDelta(generation, "early"),
            ),
        )
        assertIs<PipelineAdmission.ProtocolViolation>(result)
        assertEquals(PipelinePhase.FAULTED, result.state.phase)
    }

    @Test
    fun completion_observed_after_cancel_request_wins_admission_order() {
        var state = generating()
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Started(generation),
            ),
        )
        state = accepted(state, RuntimeIngress.CancelRequested(epoch, generation))
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Completed(generation, "STOP"),
            ),
        )
        state = accepted(
            state,
            RuntimeIngress.DeliveryAcknowledged(epoch, state.pendingDeliveries.first().id),
        )
        state = accepted(
            state,
            RuntimeIngress.DeliveryAcknowledged(epoch, state.pendingDeliveries.first().id),
        )
        assertEquals(PipelinePhase.READY, state.phase)
    }

    @Test
    fun close_invalidates_epoch_before_close_result_arrives() {
        val state = reportPendingDispatches(opened())
        val closing = accepted(
            state,
            RuntimeIngress.CloseRequested(epoch, OperationId(RuntimeRunId("run-local"), 2)),
        )
        assertEquals(PipelinePhase.CLOSING, closing.phase)
        assertEquals(null, closing.epoch)
        assertEquals(epoch, closing.invalidatedEpoch)

        val stale = RuntimePipelineReducer.reduce(
            closing,
            RuntimeIngress.OpenSucceeded(epoch, openId),
        )
        assertIs<PipelineAdmission.StaleEpoch>(stale)
        assertEquals(closing, stale.state)

        val closed = accepted(
            closing,
            RuntimeIngress.CloseSucceeded(OperationId(RuntimeRunId("run-local"), 2)),
        )
        assertEquals(PipelinePhase.CLOSED, closed.phase)
        assertEquals(epoch, closed.invalidatedEpoch)
    }

    @Test
    fun mismatched_delivery_ack_cannot_advance_terminal_state() {
        var state = generating()
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Started(generation),
            ),
        )
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Completed(generation, "STOP"),
            ),
        )
        val result = RuntimePipelineReducer.reduce(
            state,
            RuntimeIngress.DeliveryAcknowledged(epoch, DeliveryId(AdmissionOrdinal(999))),
        )
        assertIs<PipelineAdmission.Rejected>(result)
        assertEquals(PipelinePhase.TERMINAL_DELIVERY_PENDING, result.state.phase)
    }

    @Test
    fun out_of_order_delivery_failure_cannot_skip_the_fifo_head() {
        var state = generating()
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Started(generation),
            ),
        )
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.TokenDelta(generation, "token"),
            ),
        )

        val result = RuntimePipelineReducer.reduce(
            state,
            RuntimeIngress.DeliveryFailed(
                epoch,
                state.pendingDeliveries[1].id,
                RuntimeFailure(RuntimeErrorCode.GENERATION_FAILED),
            ),
        )

        assertIs<PipelineAdmission.Rejected>(result)
        assertEquals(AdmissionRejection.DELIVERY_OUT_OF_ORDER, result.reason)
        assertEquals(state, result.state)
        assertEquals(PipelinePhase.GENERATING, result.state.phase)
        assertEquals(2, result.state.pendingDeliveries.map { it.id }.toSet().size)
    }

    @Test
    fun duplicate_terminal_in_current_epoch_is_a_protocol_violation() {
        var state = generating()
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Started(generation),
            ),
        )
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Completed(generation, "STOP"),
            ),
        )
        val result = RuntimePipelineReducer.reduce(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Cancelled(generation),
            ),
        )
        assertIs<PipelineAdmission.ProtocolViolation>(result)
        assertEquals(PipelinePhase.FAULTED, result.state.phase)
    }

    @Test
    fun operation_generation_and_epoch_ids_cannot_be_reused_after_close_and_reopen() {
        var state = reportPendingDispatches(opened())
        state = accepted(state, RuntimeIngress.CloseRequested(epoch, OperationId(RuntimeRunId("run-local"), 7)))
        state = accepted(state, RuntimeIngress.CloseSucceeded(OperationId(RuntimeRunId("run-local"), 7)))

        val reusedOpen = RuntimePipelineReducer.reduce(
            state,
            RuntimeIngress.OpenRequested(RuntimeEpochId(RuntimeRunId("run-local"), 2), openId, model),
        )
        assertIs<PipelineAdmission.Rejected>(reusedOpen)
        assertEquals(AdmissionRejection.IDENTIFIER_REUSED, reusedOpen.reason)

        val freshOpen = accepted(
            state,
            RuntimeIngress.OpenRequested(RuntimeEpochId(RuntimeRunId("run-local"), 2), OperationId(RuntimeRunId("run-local"), 3), model),
        )
        val ready = accepted(
            freshOpen,
            RuntimeIngress.OpenSucceeded(RuntimeEpochId(RuntimeRunId("run-local"), 2), OperationId(RuntimeRunId("run-local"), 3)),
        )
        val closing = accepted(
            reportPendingDispatches(ready),
            RuntimeIngress.CloseRequested(RuntimeEpochId(RuntimeRunId("run-local"), 2), OperationId(RuntimeRunId("run-local"), 6)),
        )
        val closed = accepted(closing, RuntimeIngress.CloseSucceeded(OperationId(RuntimeRunId("run-local"), 6)))
        val epochReuse = RuntimePipelineReducer.reduce(
            closed,
            RuntimeIngress.OpenRequested(epoch, OperationId(RuntimeRunId("run-local"), 8), model),
        )
        assertIs<PipelineAdmission.Rejected>(epochReuse)
        assertEquals(AdmissionRejection.IDENTIFIER_REUSED, epochReuse.reason)
    }

    @Test
    fun generation_ids_cannot_be_reused_and_delivery_ids_are_minted_fresh() {
        var state = generating()
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(epoch, GenerationEvent.Started(generation)),
        )
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(epoch, GenerationEvent.Completed(generation, "STOP")),
        )
        state = accepted(state, RuntimeIngress.DeliveryAcknowledged(epoch, state.pendingDeliveries.first().id))
        state = accepted(state, RuntimeIngress.DeliveryAcknowledged(epoch, state.pendingDeliveries.first().id))

        val generationReuse = RuntimePipelineReducer.reduce(
            state,
            RuntimeIngress.GenerationRequested(epoch, generation, GenerationRequest("prompt", 128)),
        )
        assertIs<PipelineAdmission.Rejected>(generationReuse)
        assertEquals(AdmissionRejection.IDENTIFIER_REUSED, generationReuse.reason)

        val nextGeneration = accepted(
            state,
            RuntimeIngress.GenerationRequested(epoch, GenerationId(RuntimeRunId("run-local"), 2), GenerationRequest("prompt", 128)),
        )
        // DeliveryIds are minted by the reducer from the AdmissionOrdinal, so a
        // later generation structurally receives a fresh ID; callers cannot
        // resubmit an old one because SdkEventObserved carries no DeliveryId.
        val nextStarted = assertIs<PipelineAdmission.Accepted>(
            RuntimePipelineReducer.reduce(
                nextGeneration,
                RuntimeIngress.SdkEventObserved(
                    epoch,
                    GenerationEvent.Started(GenerationId(RuntimeRunId("run-local"), 2)),
                ),
            )
        )
        assertEquals(
            nextStarted.admissionOrdinal,
            nextStarted.delivery?.id?.ordinal,
        )
    }

    @Test
    fun failed_close_can_be_retried_without_reviving_invalidated_epoch() {
        var state = reportPendingDispatches(opened())
        state = accepted(state, RuntimeIngress.CloseRequested(epoch, OperationId(RuntimeRunId("run-local"), 9)))
        state = accepted(
            state,
            RuntimeIngress.CloseFailed(
                OperationId(RuntimeRunId("run-local"), 9),
                RuntimeFailure(RuntimeErrorCode.CLOSE_FAILED),
            ),
        )
        assertEquals(PipelinePhase.FAULTED, state.phase)
        assertEquals(null, state.epoch)
        assertEquals(epoch, state.invalidatedEpoch)

        // The failed Close Effect's own report must land before retry:
        // its PENDING_REPORT record is unresolved-for-close.
        val retry = accepted(
            reportPendingDispatches(state),
            RuntimeIngress.CloseRequested(epoch, OperationId(RuntimeRunId("run-local"), 10)),
        )
        assertEquals(PipelinePhase.CLOSING, retry.phase)
        assertEquals(null, retry.epoch)
        assertEquals(epoch, retry.invalidatedEpoch)

        val stale = RuntimePipelineReducer.reduce(
            retry,
            RuntimeIngress.OpenSucceeded(epoch, openId),
        )
        assertIs<PipelineAdmission.StaleEpoch>(stale)
        assertEquals(retry, stale.state)

        val closed = accepted(retry, RuntimeIngress.CloseSucceeded(OperationId(RuntimeRunId("run-local"), 10)))
        assertEquals(PipelinePhase.CLOSED, closed.phase)
        assertEquals(epoch, closed.invalidatedEpoch)
    }


    @Test
    fun conversation_reset_cannot_reuse_any_epoch_from_earlier_in_lifecycle() {
        var state = generating()
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(epoch, GenerationEvent.Started(generation)),
        )
        state = accepted(state, RuntimeIngress.CancelRequested(epoch, generation))
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(epoch, GenerationEvent.Cancelled(generation)),
        )
        state = accepted(state, RuntimeIngress.DeliveryAcknowledged(epoch, state.pendingDeliveries.first().id))
        state = accepted(state, RuntimeIngress.DeliveryAcknowledged(epoch, state.pendingDeliveries.first().id))

        val epoch2 = RuntimeEpochId(RuntimeRunId("run-local"), 2)
        state = accepted(
            state,
            RuntimeIngress.ConversationResetSucceeded(epoch, generation, epoch2),
        )
        val generation2 = GenerationId(RuntimeRunId("run-local"), 2)
        state = accepted(state, RuntimeIngress.GenerationRequested(epoch2, generation2, GenerationRequest("prompt", 128)))
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(epoch2, GenerationEvent.Started(generation2)),
        )
        state = accepted(state, RuntimeIngress.CancelRequested(epoch2, generation2))
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(epoch2, GenerationEvent.Cancelled(generation2)),
        )
        state = accepted(state, RuntimeIngress.DeliveryAcknowledged(epoch2, state.pendingDeliveries.first().id))
        state = accepted(state, RuntimeIngress.DeliveryAcknowledged(epoch2, state.pendingDeliveries.first().id))

        val reusedOldEpoch = RuntimePipelineReducer.reduce(
            state,
            RuntimeIngress.ConversationResetSucceeded(epoch2, generation2, epoch),
        )
        assertIs<PipelineAdmission.ProtocolViolation>(reusedOldEpoch)
        assertEquals(PipelinePhase.FAULTED, reusedOldEpoch.state.phase)
    }

}
