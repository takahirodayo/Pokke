package jp.pokke.runtime

/**
 * External work requested by an admitted state transition.
 *
 * These are descriptions only. RuntimeAdmission never executes them; the host must dispatch
 * them after [RuntimeAdmission.admit] has returned, outside the admission monitor.
 */
sealed interface RuntimeEffect {
    data class Open(
        val effectId: EffectId,
        val epoch: RuntimeEpochId,
        val operationId: OperationId,
        val model: ModelRef,
    ) : RuntimeEffect

    data class Generate(
        val effectId: EffectId,
        val epoch: RuntimeEpochId,
        val generationId: GenerationId,
    ) : RuntimeEffect

    data class Cancel(
        val effectId: EffectId,
        val epoch: RuntimeEpochId,
        val generationId: GenerationId,
    ) : RuntimeEffect

    data class RecreateConversation(
        val effectId: EffectId,
        val invalidatedEpoch: RuntimeEpochId,
        val generationId: GenerationId,
    ) : RuntimeEffect

    data class Close(
        val effectId: EffectId,
        val invalidatedEpoch: RuntimeEpochId,
        val operationId: OperationId,
    ) : RuntimeEffect
}

/** Notifications are delivered by a separate dispatcher, never from Admission. */
sealed interface RuntimeOperationNotification {
    data class Opened(
        val operationId: OperationId,
        val model: ModelRef,
    ) : RuntimeOperationNotification

    data class OpenFailed(
        val operationId: OperationId,
        val failure: RuntimeFailure,
    ) : RuntimeOperationNotification

    data class Closed(
        val operationId: OperationId,
    ) : RuntimeOperationNotification

    data class CloseFailed(
        val operationId: OperationId,
        val failure: RuntimeFailure,
    ) : RuntimeOperationNotification
}

/**
 * The immutable result of one serialized Admission decision.
 *
 * [admission] remains the reducer's authoritative decision. The other collections are
 * dispatch instructions derived only from an Accepted transition; they are not evidence
 * that an external operation was dispatched or completed.
 */
data class RuntimeAdmissionResult(
    val admission: PipelineAdmission,
    val effects: List<RuntimeEffect> = emptyList(),
    val deliveries: List<DeliveryTicket> = emptyList(),
    val notifications: List<RuntimeOperationNotification> = emptyList(),
)

/**
 * The sole mutable owner of PipelineState for the JVM Runtime pipeline.
 *
 * Calls are serialized and state is replaced only with the reducer's returned state.
 * No SDK method, observer, dispatcher, Trace writer, or user callback is invoked here.
 *
 * This is the synchronous single-owner core, not yet the bounded ingress-queue processor.
 * Queue capacity, backpressure, timeout, and worker-stall policy remain explicit integration
 * requirements and must not be inferred from this class.
 */
class RuntimeAdmission(
    initialState: PipelineState = PipelineState(),
) {
    private var currentState: PipelineState = initialState

    @Synchronized
    fun snapshot(): PipelineState = currentState

    @Synchronized
    fun admit(ingress: RuntimeIngress): RuntimeAdmissionResult {
        val previousState = currentState
        val decision = RuntimePipelineReducer.reduce(previousState, ingress)

        if (decision !is PipelineAdmission.Accepted &&
            decision !is PipelineAdmission.ProtocolViolation
        ) {
            return RuntimeAdmissionResult(decision)
        }

        currentState = decision.state
        if (decision !is PipelineAdmission.Accepted) {
            return RuntimeAdmissionResult(decision)
        }

        // EffectIds are minted here, never supplied by callers: the consumed
        // AdmissionOrdinal plus the Effect's index within this transition.
        val effectFactories: List<(EffectId) -> RuntimeEffect> = when (ingress) {
            is RuntimeIngress.OpenRequested -> listOf({ effectId ->
                RuntimeEffect.Open(effectId, ingress.newEpoch, ingress.operationId, ingress.model)
            })
            is RuntimeIngress.GenerationRequested -> listOf({ effectId ->
                RuntimeEffect.Generate(effectId, ingress.epoch, ingress.generationId)
            })
            is RuntimeIngress.CancelRequested -> listOf({ effectId ->
                RuntimeEffect.Cancel(effectId, ingress.epoch, ingress.generationId)
            })
            is RuntimeIngress.DeliveryAcknowledged -> {
                val acknowledged = previousState.pendingDeliveries.firstOrNull()
                if (acknowledged?.id == ingress.deliveryId &&
                    acknowledged.event is GenerationEvent.Cancelled
                ) {
                    listOf({ effectId ->
                        RuntimeEffect.RecreateConversation(
                            effectId,
                            ingress.epoch,
                            acknowledged.generationId,
                        )
                    })
                } else {
                    emptyList()
                }
            }
            is RuntimeIngress.CloseRequested -> listOf({ effectId ->
                RuntimeEffect.Close(effectId, ingress.epoch, ingress.operationId)
            })
            else -> emptyList()
        }
        val effects = effectFactories.mapIndexed { index, factory ->
            factory(EffectId(decision.admissionOrdinal, index))
        }

        val notifications = when (ingress) {
            is RuntimeIngress.OpenSucceeded -> listOf(
                RuntimeOperationNotification.Opened(
                    ingress.operationId,
                    decision.state.model
                        ?: error("Accepted OpenSucceeded must retain the opened model."),
                )
            )
            is RuntimeIngress.OpenFailed -> listOf(
                RuntimeOperationNotification.OpenFailed(ingress.operationId, ingress.failure)
            )
            is RuntimeIngress.CloseSucceeded -> listOf(
                RuntimeOperationNotification.Closed(ingress.operationId)
            )
            is RuntimeIngress.CloseFailed -> listOf(
                RuntimeOperationNotification.CloseFailed(ingress.operationId, ingress.failure)
            )
            else -> emptyList()
        }

        val deliveries = decision.delivery?.let(::listOf) ?: emptyList()
        return RuntimeAdmissionResult(decision, effects, deliveries, notifications)
    }
}
