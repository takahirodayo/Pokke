package jp.pokke.runtime

/**
 * Immutable JVM-side state model for the v0.5 Runtime pipeline.
 *
 * This reducer owns protocol/state decisions only. Admission serialization and bounded
 * ingress/delivery dispatchers are separate orchestration concerns and must not be
 * implemented by calling SDK APIs or observers from this reducer.
 */
@JvmInline
value class RuntimeEpochId(val value: String) {
    init { require(value.isNotBlank()) }
}

@JvmInline
value class DeliveryId(val value: String) {
    init { require(value.isNotBlank()) }
}

enum class PipelinePhase {
    CLOSED,
    INITIALIZING,
    READY,
    GENERATING,
    CANCELLING,
    TERMINAL_DELIVERY_PENDING,
    RESET_REQUIRED,
    CLOSING,
    FAULTED,
}

data class DeliveryTicket(
    val id: DeliveryId,
    val epoch: RuntimeEpochId,
    val generationId: GenerationId,
    val event: GenerationEvent,
)

data class PipelineState(
    val phase: PipelinePhase = PipelinePhase.CLOSED,
    val epoch: RuntimeEpochId? = null,
    /** The most recently invalidated epoch is retained to prevent accidental reuse. */
    val invalidatedEpoch: RuntimeEpochId? = null,
    val model: ModelRef? = null,
    val openingOperationId: OperationId? = null,
    val closingOperationId: OperationId? = null,
    val activeGenerationId: GenerationId? = null,
    val startedObserved: Boolean = false,
    /** SDK observation is retained independently from observer delivery outcome. */
    val terminalObservation: GenerationEvent? = null,
    val pendingDeliveries: List<DeliveryTicket> = emptyList(),
    val invalidatedGenerationId: GenerationId? = null,
    val failure: RuntimeFailure? = null,
    /** IDs remain reserved for the full Runtime lifecycle, including after close/reopen. */
    val seenEpochIds: Set<RuntimeEpochId> = emptySet(),
    val seenOperationIds: Set<OperationId> = emptySet(),
    val seenGenerationIds: Set<GenerationId> = emptySet(),
    val seenDeliveryIds: Set<DeliveryId> = emptySet(),
)

sealed interface RuntimeIngress {
    data class OpenRequested(
        val newEpoch: RuntimeEpochId,
        val operationId: OperationId,
        val model: ModelRef,
    ) : RuntimeIngress

    data class OpenSucceeded(
        val epoch: RuntimeEpochId,
        val operationId: OperationId,
    ) : RuntimeIngress

    data class OpenFailed(
        val epoch: RuntimeEpochId,
        val operationId: OperationId,
        val failure: RuntimeFailure,
    ) : RuntimeIngress

    data class GenerationRequested(
        val epoch: RuntimeEpochId,
        val generationId: GenerationId,
    ) : RuntimeIngress

    data class CancelRequested(
        val epoch: RuntimeEpochId,
        val generationId: GenerationId,
    ) : RuntimeIngress

    data class SdkEventObserved(
        val epoch: RuntimeEpochId,
        val event: GenerationEvent,
        val deliveryId: DeliveryId,
    ) : RuntimeIngress

    data class DeliveryAcknowledged(
        val epoch: RuntimeEpochId,
        val deliveryId: DeliveryId,
    ) : RuntimeIngress

    data class DeliveryFailed(
        val epoch: RuntimeEpochId,
        val deliveryId: DeliveryId,
        val failure: RuntimeFailure,
    ) : RuntimeIngress

    data class ConversationResetSucceeded(
        val epoch: RuntimeEpochId,
        val generationId: GenerationId,
        val newEpoch: RuntimeEpochId,
    ) : RuntimeIngress

    data class ConversationResetFailed(
        val epoch: RuntimeEpochId,
        val generationId: GenerationId,
        val failure: RuntimeFailure,
    ) : RuntimeIngress

    data class CloseRequested(
        val epoch: RuntimeEpochId,
        val operationId: OperationId,
    ) : RuntimeIngress

    data class CloseSucceeded(val operationId: OperationId) : RuntimeIngress
    data class CloseFailed(
        val operationId: OperationId,
        val failure: RuntimeFailure,
    ) : RuntimeIngress
}

enum class AdmissionRejection {
    INVALID_STATE,
    NO_MATCHING_GENERATION,
    ALREADY_REQUESTED,
    DELIVERY_NOT_PENDING,
    DELIVERY_OUT_OF_ORDER,
    IDENTIFIER_REUSED,
}

sealed interface PipelineAdmission {
    val state: PipelineState

    data class Accepted(
        override val state: PipelineState,
        val delivery: DeliveryTicket? = null,
    ) : PipelineAdmission

    data class Rejected(
        override val state: PipelineState,
        val reason: AdmissionRejection,
    ) : PipelineAdmission

    /** Late callbacks from an invalidated or superseded epoch are state-neutral. */
    data class StaleEpoch(override val state: PipelineState) : PipelineAdmission

    /** A malformed event within the current epoch fails the pipeline closed. */
    data class ProtocolViolation(
        override val state: PipelineState,
        val failure: RuntimeFailure = RuntimeFailure(RuntimeErrorCode.PROTOCOL_VIOLATION),
    ) : PipelineAdmission
}

/**
 * Pure transition function. The caller (single Admission processor) assigns ordering and
 * serializes calls. This class has no mutable state, locks, executors, SDK references or
 * observer callbacks.
 */
object RuntimePipelineReducer {
    fun reduce(state: PipelineState, ingress: RuntimeIngress): PipelineAdmission =
        when (ingress) {
            is RuntimeIngress.OpenRequested -> openRequested(state, ingress)
            is RuntimeIngress.OpenSucceeded -> withEpoch(state, ingress.epoch) {
                if (state.phase != PipelinePhase.INITIALIZING ||
                    state.openingOperationId != ingress.operationId
                ) return@withEpoch protocolFault(state)
                PipelineAdmission.Accepted(
                    state.copy(
                        phase = PipelinePhase.READY,
                        openingOperationId = null,
                        failure = null,
                    )
                )
            }
            is RuntimeIngress.OpenFailed -> withEpoch(state, ingress.epoch) {
                if (state.phase != PipelinePhase.INITIALIZING ||
                    state.openingOperationId != ingress.operationId
                ) return@withEpoch protocolFault(state)
                PipelineAdmission.Accepted(
                    state.copy(
                        phase = PipelinePhase.FAULTED,
                        openingOperationId = null,
                        failure = ingress.failure,
                    )
                )
            }
            is RuntimeIngress.GenerationRequested -> withEpoch(state, ingress.epoch) {
                if (state.phase != PipelinePhase.READY || state.activeGenerationId != null) {
                    return@withEpoch PipelineAdmission.Rejected(
                        state,
                        AdmissionRejection.INVALID_STATE,
                    )
                }
                if (ingress.generationId in state.seenGenerationIds) {
                    return@withEpoch PipelineAdmission.Rejected(
                        state,
                        AdmissionRejection.IDENTIFIER_REUSED,
                    )
                }
                PipelineAdmission.Accepted(
                    state.copy(
                        phase = PipelinePhase.GENERATING,
                        activeGenerationId = ingress.generationId,
                        startedObserved = false,
                        terminalObservation = null,
                        pendingDeliveries = emptyList(),
                        invalidatedGenerationId = null,
                        failure = null,
                        seenGenerationIds = state.seenGenerationIds + ingress.generationId,
                    )
                )
            }
            is RuntimeIngress.CancelRequested -> withEpoch(state, ingress.epoch) {
                if (state.activeGenerationId != ingress.generationId) {
                    return@withEpoch PipelineAdmission.Rejected(
                        state,
                        AdmissionRejection.NO_MATCHING_GENERATION,
                    )
                }
                when (state.phase) {
                    PipelinePhase.GENERATING -> PipelineAdmission.Accepted(
                        state.copy(phase = PipelinePhase.CANCELLING)
                    )
                    PipelinePhase.CANCELLING -> PipelineAdmission.Rejected(
                        state,
                        AdmissionRejection.ALREADY_REQUESTED,
                    )
                    else -> PipelineAdmission.Rejected(
                        state,
                        AdmissionRejection.INVALID_STATE,
                    )
                }
            }
            is RuntimeIngress.SdkEventObserved -> sdkEventObserved(state, ingress)
            is RuntimeIngress.DeliveryAcknowledged -> deliveryAcknowledged(state, ingress)
            is RuntimeIngress.DeliveryFailed -> deliveryFailed(state, ingress)
            is RuntimeIngress.ConversationResetSucceeded -> withEpoch(state, ingress.epoch) {
                if (state.phase != PipelinePhase.RESET_REQUIRED ||
                    state.invalidatedGenerationId != ingress.generationId ||
                    ingress.newEpoch == ingress.epoch ||
                    ingress.newEpoch == state.invalidatedEpoch
                ) return@withEpoch protocolFault(state)
                PipelineAdmission.Accepted(
                    state.copy(
                        phase = PipelinePhase.READY,
                        epoch = ingress.newEpoch,
                        invalidatedEpoch = ingress.epoch,
                        seenEpochIds = state.seenEpochIds + ingress.newEpoch,
                        activeGenerationId = null,
                        startedObserved = false,
                        terminalObservation = null,
                        pendingDeliveries = emptyList(),
                        invalidatedGenerationId = null,
                        failure = null,
                    )
                )
            }
            is RuntimeIngress.ConversationResetFailed -> withEpoch(state, ingress.epoch) {
                if (state.phase != PipelinePhase.RESET_REQUIRED ||
                    state.invalidatedGenerationId != ingress.generationId
                ) return@withEpoch protocolFault(state)
                PipelineAdmission.Accepted(
                    state.copy(phase = PipelinePhase.FAULTED, failure = ingress.failure)
                )
            }
            is RuntimeIngress.CloseRequested -> closeRequested(state, ingress)
            is RuntimeIngress.CloseSucceeded -> {
                if (state.phase != PipelinePhase.CLOSING ||
                    state.closingOperationId != ingress.operationId
                ) {
                    PipelineAdmission.Rejected(state, AdmissionRejection.INVALID_STATE)
                } else {
                    PipelineAdmission.Accepted(
                        state.copy(
                            phase = PipelinePhase.CLOSED,
                            epoch = null,
                            model = null,
                            openingOperationId = null,
                            closingOperationId = null,
                            activeGenerationId = null,
                            startedObserved = false,
                            terminalObservation = null,
                            pendingDeliveries = emptyList(),
                            invalidatedGenerationId = null,
                            failure = null,
                        )
                    )
                }
            }
            is RuntimeIngress.CloseFailed -> {
                if (state.phase != PipelinePhase.CLOSING ||
                    state.closingOperationId != ingress.operationId
                ) {
                    PipelineAdmission.Rejected(state, AdmissionRejection.INVALID_STATE)
                } else {
                    PipelineAdmission.Accepted(
                        state.copy(
                            phase = PipelinePhase.FAULTED,
                            closingOperationId = null,
                            failure = ingress.failure,
                        )
                    )
                }
            }
        }

    private fun openRequested(
        state: PipelineState,
        ingress: RuntimeIngress.OpenRequested,
    ): PipelineAdmission {
        if (state.phase != PipelinePhase.CLOSED || state.epoch != null) {
            return PipelineAdmission.Rejected(state, AdmissionRejection.INVALID_STATE)
        }
        if (ingress.newEpoch in state.seenEpochIds ||
            ingress.operationId in state.seenOperationIds
        ) return PipelineAdmission.Rejected(state, AdmissionRejection.IDENTIFIER_REUSED)
        return PipelineAdmission.Accepted(
            state.copy(
                phase = PipelinePhase.INITIALIZING,
                epoch = ingress.newEpoch,
                model = ingress.model,
                openingOperationId = ingress.operationId,
                closingOperationId = null,
                activeGenerationId = null,
                startedObserved = false,
                terminalObservation = null,
                pendingDeliveries = emptyList(),
                invalidatedGenerationId = null,
                failure = null,
                seenEpochIds = state.seenEpochIds + ingress.newEpoch,
                seenOperationIds = state.seenOperationIds + ingress.operationId,
            )
        )
    }

    private fun sdkEventObserved(
        state: PipelineState,
        ingress: RuntimeIngress.SdkEventObserved,
    ): PipelineAdmission = withEpoch(state, ingress.epoch) {
        if (state.activeGenerationId != ingress.event.generationId) {
            return@withEpoch protocolFault(state)
        }
        if (state.phase !in setOf(
                PipelinePhase.GENERATING,
                PipelinePhase.CANCELLING,
            )
        ) return@withEpoch protocolFault(state)

        val started = state.startedObserved
        val terminal = state.terminalObservation != null
        when (val event = ingress.event) {
            is GenerationEvent.Started -> {
                if (started || terminal) return@withEpoch protocolFault(state)
                enqueueDelivery(
                    state.copy(startedObserved = true),
                    ingress,
                )
            }
            is GenerationEvent.TokenDelta -> {
                if (!started || terminal) return@withEpoch protocolFault(state)
                enqueueDelivery(state, ingress)
            }
            is GenerationEvent.Completed,
            is GenerationEvent.Cancelled,
            is GenerationEvent.Failed,
            is GenerationEvent.TerminalUnknown -> {
                if (!started || terminal) return@withEpoch protocolFault(state)
                val nextPhase = when (event) {
                    is GenerationEvent.Completed,
                    is GenerationEvent.Cancelled -> PipelinePhase.TERMINAL_DELIVERY_PENDING
                    is GenerationEvent.Failed,
                    is GenerationEvent.TerminalUnknown -> PipelinePhase.FAULTED
                    else -> error("Unreachable terminal event.")
                }
                val failure = when (event) {
                    is GenerationEvent.Failed -> event.failure
                    is GenerationEvent.TerminalUnknown -> event.failure
                    else -> state.failure
                }
                enqueueDelivery(
                    state.copy(
                        phase = nextPhase,
                        terminalObservation = event,
                        failure = failure,
                    ),
                    ingress,
                )
            }
        }
    }

    private fun enqueueDelivery(
        state: PipelineState,
        ingress: RuntimeIngress.SdkEventObserved,
    ): PipelineAdmission {
        val ticket = DeliveryTicket(
            id = ingress.deliveryId,
            epoch = ingress.epoch,
            generationId = ingress.event.generationId,
            event = ingress.event,
        )
        if (ticket.id in state.seenDeliveryIds) return protocolFault(state)
        return PipelineAdmission.Accepted(
            state.copy(
                pendingDeliveries = state.pendingDeliveries + ticket,
                seenDeliveryIds = state.seenDeliveryIds + ticket.id,
            ),
            delivery = ticket,
        )
    }

    private fun deliveryAcknowledged(
        state: PipelineState,
        ingress: RuntimeIngress.DeliveryAcknowledged,
    ): PipelineAdmission = withEpoch(state, ingress.epoch) {
        val first = state.pendingDeliveries.firstOrNull()
            ?: return@withEpoch PipelineAdmission.Rejected(
                state,
                AdmissionRejection.DELIVERY_NOT_PENDING,
            )
        if (first.id != ingress.deliveryId) {
            val reason = if (state.pendingDeliveries.any { it.id == ingress.deliveryId }) {
                AdmissionRejection.DELIVERY_OUT_OF_ORDER
            } else {
                AdmissionRejection.DELIVERY_NOT_PENDING
            }
            return@withEpoch PipelineAdmission.Rejected(state, reason)
        }
        val remaining = state.pendingDeliveries.drop(1)
        val terminal = first.event
        if (terminal is GenerationEvent.Completed || terminal is GenerationEvent.Cancelled) {
            if (remaining.isNotEmpty()) return@withEpoch protocolFault(state)
            val next = if (terminal is GenerationEvent.Completed) {
                PipelinePhase.READY
            } else {
                PipelinePhase.RESET_REQUIRED
            }
            return@withEpoch PipelineAdmission.Accepted(
                state.copy(
                    phase = next,
                    activeGenerationId = null,
                    invalidatedGenerationId = if (terminal is GenerationEvent.Cancelled) {
                        first.generationId
                    } else {
                        null
                    },
                    pendingDeliveries = remaining,
                )
            )
        }
        PipelineAdmission.Accepted(state.copy(pendingDeliveries = remaining))
    }

    private fun deliveryFailed(
        state: PipelineState,
        ingress: RuntimeIngress.DeliveryFailed,
    ): PipelineAdmission = withEpoch(state, ingress.epoch) {
        val first = state.pendingDeliveries.firstOrNull()
            ?: return@withEpoch PipelineAdmission.Rejected(
                state,
                AdmissionRejection.DELIVERY_NOT_PENDING,
            )
        if (first.id != ingress.deliveryId) {
            val reason = if (state.pendingDeliveries.any { it.id == ingress.deliveryId }) {
                AdmissionRejection.DELIVERY_OUT_OF_ORDER
            } else {
                AdmissionRejection.DELIVERY_NOT_PENDING
            }
            return@withEpoch PipelineAdmission.Rejected(state, reason)
        }
        PipelineAdmission.Accepted(
            state.copy(
                phase = PipelinePhase.FAULTED,
                pendingDeliveries = emptyList(),
                failure = ingress.failure,
                // Keep the SDK terminal observation independently from delivery outcome.
                terminalObservation = state.terminalObservation,
            )
        )
    }

    /**
     * Close retries are permitted after CloseFailed, but only against the already-invalidated
     * epoch. The old epoch is never restored as active and callbacks from it remain stale.
     */
    private fun closeRequested(
        state: PipelineState,
        ingress: RuntimeIngress.CloseRequested,
    ): PipelineAdmission {
        val retryingFailedClose =
            state.phase == PipelinePhase.FAULTED &&
                state.epoch == null &&
                state.invalidatedEpoch == ingress.epoch
        if (state.epoch != ingress.epoch && !retryingFailedClose) {
            return PipelineAdmission.StaleEpoch(state)
        }
        if (state.phase !in setOf(
                PipelinePhase.READY,
                PipelinePhase.RESET_REQUIRED,
                PipelinePhase.FAULTED,
            )
        ) return PipelineAdmission.Rejected(state, AdmissionRejection.INVALID_STATE)
        if (ingress.operationId in state.seenOperationIds) {
            return PipelineAdmission.Rejected(state, AdmissionRejection.IDENTIFIER_REUSED)
        }
        return PipelineAdmission.Accepted(
            state.copy(
                phase = PipelinePhase.CLOSING,
                epoch = null,
                invalidatedEpoch = ingress.epoch,
                closingOperationId = ingress.operationId,
                activeGenerationId = null,
                pendingDeliveries = emptyList(),
                seenOperationIds = state.seenOperationIds + ingress.operationId,
            )
        )
    }

    private inline fun withEpoch(
        state: PipelineState,
        epoch: RuntimeEpochId,
        transition: () -> PipelineAdmission,
    ): PipelineAdmission {
        if (state.epoch != epoch) return PipelineAdmission.StaleEpoch(state)
        return transition()
    }

    private fun protocolFault(state: PipelineState) = PipelineAdmission.ProtocolViolation(
        state.copy(
            phase = PipelinePhase.FAULTED,
            pendingDeliveries = emptyList(),
            failure = RuntimeFailure(RuntimeErrorCode.PROTOCOL_VIOLATION),
        )
    )
}
