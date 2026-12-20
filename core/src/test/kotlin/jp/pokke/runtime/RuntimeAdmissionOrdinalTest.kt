package jp.pokke.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/**
 * AdmissionOrdinal / EffectId / DeliveryId identity rules.
 *
 * IDs are minted only by the reducer/Admission from the consumed ordinal, so
 * uniqueness does not depend on caller-supplied values or seen-ID sets.
 */
class RuntimeAdmissionOrdinalTest {
    private val model = ModelRef("tiny-model", "v1")
    private val epoch = RuntimeEpochId(RuntimeRunId("run-local"), 1)
    private val generation = GenerationId(RuntimeRunId("run-local"), 1)
    private val openId = OperationId(RuntimeRunId("run-local"), 1)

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

    private fun opened(): PipelineState {
        var state = PipelineState()
        state = accepted(state, RuntimeIngress.OpenRequested(epoch, openId, model))
        state = accepted(state, RuntimeIngress.OpenSucceeded(epoch, openId))
        return state
    }

    @Test
    fun accepted_and_protocol_violation_consume_ordinal_rejected_and_stale_do_not() {
        val initial = PipelineState()
        assertEquals(AdmissionOrdinal(1), initial.nextAdmissionOrdinal)

        val stale = RuntimePipelineReducer.reduce(
            initial,
            RuntimeIngress.GenerationRequested(epoch, generation, GenerationRequest("prompt", 128)),
        )
        assertIs<PipelineAdmission.StaleEpoch>(stale)
        assertNull(stale.admissionOrdinal)
        assertEquals(initial, stale.state)

        val openResult = RuntimePipelineReducer.reduce(
            initial,
            RuntimeIngress.OpenRequested(epoch, openId, model),
        )
        val openAccepted = assertIs<PipelineAdmission.Accepted>(openResult)
        assertEquals(AdmissionOrdinal(1), openAccepted.admissionOrdinal)
        assertEquals(AdmissionOrdinal(2), openAccepted.state.nextAdmissionOrdinal)

        // Rejected: generation is not valid while INITIALIZING.
        val rejected = RuntimePipelineReducer.reduce(
            openAccepted.state,
            RuntimeIngress.GenerationRequested(epoch, generation, GenerationRequest("prompt", 128)),
        )
        assertIs<PipelineAdmission.Rejected>(rejected)
        assertNull(rejected.admissionOrdinal)
        assertEquals(openAccepted.state, rejected.state)

        var state = accepted(
            openAccepted.state,
            RuntimeIngress.OpenSucceeded(epoch, openId),
        )
        state = accepted(state, RuntimeIngress.GenerationRequested(epoch, generation, GenerationRequest("prompt", 128)))
        assertEquals(AdmissionOrdinal(4), state.nextAdmissionOrdinal)

        // ProtocolViolation commits the FAULTED state, so it consumes ordinal 4.
        val violation = RuntimePipelineReducer.reduce(
            state,
            RuntimeIngress.SdkEventObserved(
                epoch,
                GenerationEvent.TokenDelta(generation, "before-start"),
            ),
        )
        val violationResult = assertIs<PipelineAdmission.ProtocolViolation>(violation)
        assertEquals(AdmissionOrdinal(4), violationResult.admissionOrdinal)
        assertEquals(AdmissionOrdinal(5), violationResult.state.nextAdmissionOrdinal)
        assertEquals(PipelinePhase.FAULTED, violationResult.state.phase)
    }

    @Test
    fun ordinal_is_not_reset_by_close_and_reopen() {
        var state = reportPendingDispatches(opened())
        state = accepted(state, RuntimeIngress.CloseRequested(epoch, OperationId(RuntimeRunId("run-local"), 2)))
        state = accepted(state, RuntimeIngress.CloseSucceeded(OperationId(RuntimeRunId("run-local"), 2)))
        assertEquals(PipelinePhase.CLOSED, state.phase)
        // OpenRequested, OpenSucceeded, EffectDispatchReported,
        // CloseRequested, CloseSucceeded consumed 1..5.
        assertEquals(AdmissionOrdinal(6), state.nextAdmissionOrdinal)

        val epoch2 = RuntimeEpochId(RuntimeRunId("run-local"), 2)
        val reopened = assertIs<PipelineAdmission.Accepted>(
            RuntimePipelineReducer.reduce(
                state,
                RuntimeIngress.OpenRequested(epoch2, OperationId(RuntimeRunId("run-local"), 3), model),
            )
        )
        assertEquals(AdmissionOrdinal(6), reopened.admissionOrdinal)
        assertEquals(AdmissionOrdinal(7), reopened.state.nextAdmissionOrdinal)
    }

    @Test
    fun effect_ids_are_unique_across_transitions_and_within_one_transition() {
        val admission = RuntimeAdmission(PipelineState())
        val open = admission.admit(RuntimeIngress.OpenRequested(epoch, openId, model))
        admission.admit(RuntimeIngress.OpenSucceeded(epoch, openId))
        val generate = admission.admit(
            RuntimeIngress.GenerationRequested(epoch, generation, GenerationRequest("prompt", 128))
        )
        val cancel = admission.admit(RuntimeIngress.CancelRequested(epoch, generation))

        val effectIds = (open.effects + generate.effects + cancel.effects).map {
            when (it) {
                is RuntimeEffect.Open -> it.effectId
                is RuntimeEffect.Generate -> it.effectId
                is RuntimeEffect.Cancel -> it.effectId
                is RuntimeEffect.RecreateConversation -> it.effectId
                is RuntimeEffect.Close -> it.effectId
            }
        }
        assertEquals(effectIds.size, effectIds.toSet().size)
        assertEquals(
            listOf(
                EffectId(AdmissionOrdinal(1), 0),
                EffectId(AdmissionOrdinal(3), 0),
                EffectId(AdmissionOrdinal(4), 0),
            ),
            effectIds,
        )
        // The index component distinguishes multiple Effects of one transition.
        assertNotEquals(
            EffectId(AdmissionOrdinal(1), 0),
            EffectId(AdmissionOrdinal(1), 1),
        )
    }

    @Test
    fun delivery_ids_are_minted_from_ordinal_and_forged_ack_is_rejected() {
        var state = opened()
        state = accepted(state, RuntimeIngress.GenerationRequested(epoch, generation, GenerationRequest("prompt", 128)))

        val started = assertIs<PipelineAdmission.Accepted>(
            RuntimePipelineReducer.reduce(
                state,
                RuntimeIngress.SdkEventObserved(
                    epoch,
                    GenerationEvent.Started(generation),
                ),
            )
        )
        val token = assertIs<PipelineAdmission.Accepted>(
            RuntimePipelineReducer.reduce(
                started.state,
                RuntimeIngress.SdkEventObserved(
                    epoch,
                    GenerationEvent.TokenDelta(generation, "token"),
                ),
            )
        )
        val startedId = started.delivery?.id
        val tokenId = token.delivery?.id
        assertEquals(DeliveryId(AdmissionOrdinal(4)), startedId)
        assertEquals(DeliveryId(AdmissionOrdinal(5)), tokenId)
        assertNotEquals(startedId, tokenId)

        // An ID that was never minted cannot acknowledge the FIFO head.
        val forged = RuntimePipelineReducer.reduce(
            token.state,
            RuntimeIngress.DeliveryAcknowledged(epoch, DeliveryId(AdmissionOrdinal(999))),
        )
        assertIs<PipelineAdmission.Rejected>(forged)
        assertEquals(token.state, forged.state)
    }

    @Test
    fun ordinal_overflow_fails_closed_without_wrapping_or_reuse() {
        val exhausted = PipelineState(
            nextAdmissionOrdinal = AdmissionOrdinal(Long.MAX_VALUE),
            admissionOrdinalExhausted = true,
        )
        val result = RuntimePipelineReducer.reduce(
            exhausted,
            RuntimeIngress.OpenRequested(epoch, openId, model),
        )
        val rejected = assertIs<PipelineAdmission.Rejected>(result)
        assertEquals(AdmissionRejection.ORDINAL_EXHAUSTED, rejected.reason)
        assertEquals(exhausted, rejected.state)
        assertNull(rejected.admissionOrdinal)
    }
}
