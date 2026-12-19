package jp.pokke.runtime

/**
 * External work requested by an admitted state transition. Descriptions only;
 * the host executes them after [RuntimeAdmission.admit] returns, outside the
 * admission monitor, and reports observations back as [RuntimeIngress].
 * RuntimeOptions/GenerationRequest travel Ingress -> Effect -> Host and are
 * never copied into PipelineState. The host drops its reference once the SDK
 * no longer needs the input (initialisation / inference / cancel / error
 * determination); SDK-internal retention is outside this contract's control.
 */
sealed interface RuntimeEffect {
    data class Open(
        val effectId: EffectId,
        val epoch: RuntimeEpochId,
        val operationId: OperationId,
        val model: ModelRef,
        val options: RuntimeOptions,
    ) : RuntimeEffect

    data class Generate(
        val effectId: EffectId,
        val epoch: RuntimeEpochId,
        val generationId: GenerationId,
        val request: GenerationRequest,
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

/**
 * Wake-up notifications only. Operation terminal state in PipelineState is
 * authoritative; waiters must re-query after notification. Notification loss,
 * duplication, or waiter disconnect never changes the Operation state.
 */
sealed interface RuntimeOperationNotification {
    data class Opened(val operationId: OperationId, val model: ModelRef) : RuntimeOperationNotification
    data class OpenFailed(val operationId: OperationId, val failure: RuntimeFailure) : RuntimeOperationNotification
    data class Closed(val operationId: OperationId) : RuntimeOperationNotification
    data class CloseFailed(val operationId: OperationId, val failure: RuntimeFailure) : RuntimeOperationNotification
}

/**
 * Stateless Host boundary replacing the old RuntimePort interface. The host
 * executes Effects and returns observed facts as Ingress; it owns no Runtime
 * state. Returning null means the observation arrives later via admit().
 */
fun interface RuntimeHostBoundary {
    fun execute(effect: RuntimeEffect): RuntimeIngress?
}

data class RuntimeAdmissionResult(
    val admission: PipelineAdmission,
    val effects: List<RuntimeEffect> = emptyList(),
    val deliveries: List<DeliveryTicket> = emptyList(),
    val notifications: List<RuntimeOperationNotification> = emptyList(),
)

/**
 * Sole mutable owner of PipelineState. Admission only serializes calls, lets
 * the Reducer decide transitions and EffectInstructions, mints EffectIds from
 * the consumed AdmissionOrdinal, and returns results. No SDK, observer,
 * dispatcher, or user callback is invoked here.
 */
class RuntimeAdmission(
    initialState: PipelineState = PipelineState(runId = RuntimeRunId.generate()),
) {
    private var currentState: PipelineState = initialState

    val runId: RuntimeRunId get() = currentState.runId

    @Synchronized
    fun snapshot(): PipelineState = currentState

    /** Authoritative Operation state query for waiter re-checks. */
    @Synchronized
    fun operationState(operationId: OperationId): OperationState? =
        currentState.operationStates[operationId]

    @Synchronized
    fun admit(ingress: RuntimeIngress): RuntimeAdmissionResult {
        val decision = RuntimePipelineReducer.reduce(currentState, ingress)
        when (decision) {
            is PipelineAdmission.Accepted -> {
                currentState = decision.state
                val effects = decision.effectInstructions.mapIndexed { index, instruction ->
                    val effectId = EffectId(decision.admissionOrdinal, index)
                    when (instruction) {
                        is EffectInstruction.Open -> RuntimeEffect.Open(
                            effectId, instruction.epoch, instruction.operationId,
                            instruction.model, instruction.options,
                        )
                        is EffectInstruction.Generate -> RuntimeEffect.Generate(
                            effectId, instruction.epoch, instruction.generationId, instruction.request,
                        )
                        is EffectInstruction.Cancel -> RuntimeEffect.Cancel(
                            effectId, instruction.epoch, instruction.generationId,
                        )
                        is EffectInstruction.RecreateConversation -> RuntimeEffect.RecreateConversation(
                            effectId, instruction.invalidatedEpoch, instruction.generationId,
                        )
                        is EffectInstruction.Close -> RuntimeEffect.Close(
                            effectId, instruction.invalidatedEpoch, instruction.operationId,
                        )
                    }
                }
                return RuntimeAdmissionResult(
                    decision,
                    effects,
                    decision.delivery?.let(::listOf) ?: emptyList(),
                    decision.notifications,
                )
            }
            is PipelineAdmission.ProtocolViolation,
            is PipelineAdmission.Absorbed -> {
                currentState = decision.state
                return RuntimeAdmissionResult(decision)
            }
            is PipelineAdmission.Rejected,
            is PipelineAdmission.StaleEpoch,
            is PipelineAdmission.StaleRun -> return RuntimeAdmissionResult(decision)
        }
    }
}

/**
 * Waiter contract: query before subscribing, re-query after subscribing, on
 * notification, at a finite interval, and finally at timeout. Terminal
 * determination is by re-query only. Ending a wait while Pending never
 * changes the Operation to Failed. Interval/timeout values are injected.
 */
class OperationWaiter(
    private val admission: RuntimeAdmission,
    private val pollIntervalMillis: Long,
    private val maxWaitMillis: Long,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
) {
    init {
        require(pollIntervalMillis > 0)
        require(maxWaitMillis >= 0)
    }

    /** Returns the terminal state, or Pending/null if the wait timed out. */
    fun await(operationId: OperationId): OperationState? {
        val deadline = nowMillis() + maxWaitMillis
        while (true) {
            val state = admission.operationState(operationId)
            if (state != null && state != OperationState.PENDING) return state
            if (nowMillis() >= deadline) {
                // Final query at timeout; Pending stays Pending.
                return admission.operationState(operationId)
            }
            sleep(minOf(pollIntervalMillis, maxOf(1L, deadline - nowMillis())))
        }
    }
}
