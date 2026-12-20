package jp.pokke.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class RuntimeAdmissionTest {
    private val model = ModelRef("tiny-model", "v1")
    private val epoch = RuntimeEpochId(RuntimeRunId("run-local"), 1)
    private val generation = GenerationId(RuntimeRunId("run-local"), 1)
    private val openId = OperationId(RuntimeRunId("run-local"), 1)

    private fun accepted(result: RuntimeAdmissionResult): PipelineState =
        assertIs<PipelineAdmission.Accepted>(result.admission).state

    @Test
    fun accepted_requests_return_effects_without_executing_them() {
        val admission = RuntimeAdmission(PipelineState())
        val open = admission.admit(RuntimeIngress.OpenRequested(epoch, openId, model))

        assertEquals(
            listOf(RuntimeEffect.Open(EffectId(AdmissionOrdinal(1), 0), epoch, openId, model, RuntimeOptions())),
            open.effects,
        )
        assertEquals(PipelinePhase.INITIALIZING, admission.snapshot().phase)

        val opened = admission.admit(RuntimeIngress.OpenSucceeded(epoch, openId))
        assertEquals(
            listOf(RuntimeOperationNotification.Opened(openId, model)),
            opened.notifications,
        )
        assertEquals(emptyList(), opened.effects)

        val generationResult = admission.admit(
            RuntimeIngress.GenerationRequested(epoch, generation, GenerationRequest("prompt", 128))
        )
        assertEquals(
            listOf(RuntimeEffect.Generate(EffectId(AdmissionOrdinal(3), 0), epoch, generation, GenerationRequest("prompt", 128))),
            generationResult.effects,
        )
        assertEquals(PipelinePhase.GENERATING, admission.snapshot().phase)
    }

    @Test
    fun rejected_or_stale_ingress_never_emits_dispatch_instructions() {
        val admission = RuntimeAdmission(PipelineState())
        val rejected = admission.admit(
            RuntimeIngress.GenerationRequested(epoch, generation, GenerationRequest("prompt", 128))
        )

        assertIs<PipelineAdmission.StaleEpoch>(rejected.admission)
        assertEquals(emptyList(), rejected.effects)
        assertEquals(emptyList(), rejected.deliveries)
        assertEquals(emptyList(), rejected.notifications)
        assertEquals(PipelineState(runId = admission.runId), admission.snapshot())

        accepted(admission.admit(RuntimeIngress.OpenRequested(epoch, openId, model)))
        val stateAfterOpenRequest = admission.snapshot()

        val stale = admission.admit(
            RuntimeIngress.OpenSucceeded(RuntimeEpochId(RuntimeRunId("run-local"), 3), openId)
        )
        assertIs<PipelineAdmission.StaleEpoch>(stale.admission)
        assertEquals(emptyList(), stale.effects)
        assertEquals(stateAfterOpenRequest, admission.snapshot())
    }

    @Test
    fun cancelled_terminal_ack_emits_conversation_recreation_effect() {
        val admission = RuntimeAdmission(PipelineState())
        accepted(admission.admit(RuntimeIngress.OpenRequested(epoch, openId, model)))
        accepted(admission.admit(RuntimeIngress.OpenSucceeded(epoch, openId)))
        accepted(admission.admit(RuntimeIngress.GenerationRequested(epoch, generation, GenerationRequest("prompt", 128))))

        val started = admission.admit(
            RuntimeIngress.SdkEventObserved(
                epoch,
                GenerationEvent.Started(generation),
            )
        )
        assertEquals(1, started.deliveries.size)

        admission.admit(RuntimeIngress.CancelRequested(epoch, generation))
        val cancelled = admission.admit(
            RuntimeIngress.SdkEventObserved(
                epoch,
                GenerationEvent.Cancelled(generation),
            )
        )
        assertEquals(1, cancelled.deliveries.size)

        admission.admit(
            RuntimeIngress.DeliveryAcknowledged(epoch, started.deliveries.first().id)
        )
        val terminalAck = admission.admit(
            RuntimeIngress.DeliveryAcknowledged(epoch, cancelled.deliveries.first().id)
        )

        assertEquals(
            listOf(RuntimeEffect.RecreateConversation(EffectId(AdmissionOrdinal(8), 0), epoch, generation)),
            terminalAck.effects,
        )
        assertEquals(PipelinePhase.RESET_REQUIRED, admission.snapshot().phase)
    }

    @Test
    fun protocol_violation_updates_the_single_owned_state_but_emits_no_effect() {
        val admission = RuntimeAdmission(PipelineState())
        accepted(admission.admit(RuntimeIngress.OpenRequested(epoch, openId, model)))
        accepted(admission.admit(RuntimeIngress.OpenSucceeded(epoch, openId)))
        accepted(admission.admit(RuntimeIngress.GenerationRequested(epoch, generation, GenerationRequest("prompt", 128))))

        val result = admission.admit(
            RuntimeIngress.SdkEventObserved(
                epoch,
                GenerationEvent.TokenDelta(generation, "before-start"),
            )
        )

        assertIs<PipelineAdmission.ProtocolViolation>(result.admission)
        assertEquals(emptyList(), result.effects)
        assertEquals(PipelinePhase.FAULTED, admission.snapshot().phase)
        assertEquals(admission.snapshot(), result.admission.state)
    }
}
