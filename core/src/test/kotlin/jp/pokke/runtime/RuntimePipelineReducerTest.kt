package jp.pokke.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class RuntimePipelineReducerTest {
    private val model = ModelRef("tiny-model", "v1", "a".repeat(64))
    private val epoch = RuntimeEpochId("epoch-1")
    private val generation = GenerationId("generation-1")
    private val openId = OperationId("open-1")

    private fun opened(): PipelineState {
        var state = PipelineState()
        state = accepted(state, RuntimeIngress.OpenRequested(epoch, openId, model))
        state = accepted(state, RuntimeIngress.OpenSucceeded(epoch, openId))
        return state
    }

    private fun generating(): PipelineState {
        val state = opened()
        return accepted(state, RuntimeIngress.GenerationRequested(epoch, generation))
    }

    private fun accepted(state: PipelineState, ingress: RuntimeIngress): PipelineState =
        assertIs<PipelineAdmission.Accepted>(
            RuntimePipelineReducer.reduce(state, ingress)
        ).state

    @Test
    fun completed_terminal_is_observed_before_delivery_ack_commits_ready() {
        var state = generating()
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Started(generation), DeliveryId("d-start"),
            ),
        )
        val terminal = GenerationEvent.Completed(generation, "STOP")
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(epoch, terminal, DeliveryId("d-terminal")),
        )
        assertEquals(PipelinePhase.TERMINAL_DELIVERY_PENDING, state.phase)
        assertEquals(terminal, state.terminalObservation)

        state = accepted(
            state,
            RuntimeIngress.DeliveryAcknowledged(epoch, DeliveryId("d-start")),
        )
        assertEquals(PipelinePhase.TERMINAL_DELIVERY_PENDING, state.phase)
        state = accepted(
            state,
            RuntimeIngress.DeliveryAcknowledged(epoch, DeliveryId("d-terminal")),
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
                epoch, GenerationEvent.Started(generation), DeliveryId("d-start"),
            ),
        )
        val terminal = GenerationEvent.Completed(generation, "STOP")
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(epoch, terminal, DeliveryId("d-terminal")),
        )
        state = accepted(
            state,
            RuntimeIngress.DeliveryAcknowledged(epoch, DeliveryId("d-start")),
        )
        state = accepted(
            state,
            RuntimeIngress.DeliveryFailed(
                epoch,
                DeliveryId("d-terminal"),
                RuntimeFailure(RuntimeErrorCode.GENERATION_FAILED),
            ),
        )

        assertEquals(PipelinePhase.FAULTED, state.phase)
        assertEquals(terminal, state.terminalObservation)
        assertEquals(emptyList(), state.pendingDeliveries)
        assertIs<PipelineAdmission.Rejected>(
            RuntimePipelineReducer.reduce(
                state,
                RuntimeIngress.DeliveryAcknowledged(epoch, DeliveryId("d-terminal")),
            )
        )
    }

    @Test
    fun cancelled_ack_requires_a_fresh_conversation_epoch() {
        var state = generating()
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Started(generation), DeliveryId("d-start"),
            ),
        )
        state = accepted(
            state,
            RuntimeIngress.CancelRequested(epoch, generation),
        )
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Cancelled(generation), DeliveryId("d-cancelled"),
            ),
        )
        state = accepted(
            state,
            RuntimeIngress.DeliveryAcknowledged(epoch, DeliveryId("d-start")),
        )
        state = accepted(
            state,
            RuntimeIngress.DeliveryAcknowledged(epoch, DeliveryId("d-cancelled")),
        )
        assertEquals(PipelinePhase.RESET_REQUIRED, state.phase)

        val nextEpoch = RuntimeEpochId("epoch-2")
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
            RuntimeIngress.GenerationRequested(RuntimeEpochId("old-epoch"), generation),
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
                epoch, GenerationEvent.TokenDelta(generation, "early"), DeliveryId("d-early"),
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
                epoch, GenerationEvent.Started(generation), DeliveryId("d-start"),
            ),
        )
        state = accepted(state, RuntimeIngress.CancelRequested(epoch, generation))
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Completed(generation, "STOP"), DeliveryId("d-done"),
            ),
        )
        state = accepted(
            state,
            RuntimeIngress.DeliveryAcknowledged(epoch, DeliveryId("d-start")),
        )
        state = accepted(
            state,
            RuntimeIngress.DeliveryAcknowledged(epoch, DeliveryId("d-done")),
        )
        assertEquals(PipelinePhase.READY, state.phase)
    }

    @Test
    fun close_invalidates_epoch_before_close_result_arrives() {
        val state = opened()
        val closing = accepted(
            state,
            RuntimeIngress.CloseRequested(epoch, OperationId("close-1")),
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
            RuntimeIngress.CloseSucceeded(OperationId("close-1")),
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
                epoch, GenerationEvent.Started(generation), DeliveryId("d-start"),
            ),
        )
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Completed(generation, "STOP"), DeliveryId("d-done"),
            ),
        )
        val result = RuntimePipelineReducer.reduce(
            state,
            RuntimeIngress.DeliveryAcknowledged(epoch, DeliveryId("wrong-id")),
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
                epoch, GenerationEvent.Started(generation), DeliveryId("d-start"),
            ),
        )
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.TokenDelta(generation, "token"), DeliveryId("d-token"),
            ),
        )

        val result = RuntimePipelineReducer.reduce(
            state,
            RuntimeIngress.DeliveryFailed(
                epoch,
                DeliveryId("d-token"),
                RuntimeFailure(RuntimeErrorCode.GENERATION_FAILED),
            ),
        )

        assertIs<PipelineAdmission.Rejected>(result)
        assertEquals(AdmissionRejection.DELIVERY_OUT_OF_ORDER, result.reason)
        assertEquals(state, result.state)
        assertEquals(PipelinePhase.GENERATING, result.state.phase)
        assertEquals(listOf(DeliveryId("d-start"), DeliveryId("d-token")), result.state.pendingDeliveries.map { it.id })
    }

    @Test
    fun duplicate_terminal_in_current_epoch_is_a_protocol_violation() {
        var state = generating()
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Started(generation), DeliveryId("d-start"),
            ),
        )
        state = accepted(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Completed(generation, "STOP"), DeliveryId("d-done"),
            ),
        )
        val result = RuntimePipelineReducer.reduce(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch, GenerationEvent.Cancelled(generation), DeliveryId("d-cancel"),
            ),
        )
        assertIs<PipelineAdmission.ProtocolViolation>(result)
        assertEquals(PipelinePhase.FAULTED, result.state.phase)
    }
}
