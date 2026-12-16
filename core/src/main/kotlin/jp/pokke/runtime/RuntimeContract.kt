package jp.pokke.runtime

/**
 * Runtime-neutral contract shared by Core and a platform-specific inference adapter.
 *
 * This module deliberately contains no LiteRT-LM, Android, coroutine, filesystem, or
 * native-handle types. A platform adapter owns those resources and reports observed facts.
 */
@JvmInline
value class OperationId(val value: String) {
    init { require(value.isNotBlank()) }
}

@JvmInline
value class GenerationId(val value: String) {
    init { require(value.isNotBlank()) }
}

data class ModelRef(
    val id: String,
    val version: String,
    /** Optional until the host has independently verified the model bytes. */
    val sha256: String? = null,
) {
    init {
        require(id.isNotBlank())
        require(version.isNotBlank())
        require(sha256 == null || sha256.matches(Regex("[a-f0-9]{64}")))
    }
}

enum class RuntimeBackendPreference { DEFAULT, CPU, GPU, NPU }

data class RuntimeOptions(
    val backendPreference: RuntimeBackendPreference = RuntimeBackendPreference.DEFAULT,
    /** Tool execution is owned by Pokke Core; automatic Runtime tool execution is forbidden. */
    val automaticToolCalling: Boolean = false,
) {
    init { require(!automaticToolCalling) { "Automatic tool calling must remain disabled." } }
}

data class GenerationRequest(
    val prompt: String,
    val maxOutputTokens: Int,
) {
    init {
        require(prompt.isNotBlank())
        require(maxOutputTokens > 0)
    }
}

enum class RuntimePhase {
    CLOSED,
    INITIALIZING,
    READY,
    GENERATING,
    CANCELLING,
    RESET_REQUIRED,
    CLOSING,
    FAULTED,
}

enum class RuntimeErrorCode {
    INITIALIZATION_FAILED,
    GENERATION_FAILED,
    CANCELLATION_FAILED,
    TERMINAL_EVENT_MISSING,
    CONVERSATION_RESET_FAILED,
    CLOSE_FAILED,
    BACKEND_UNAVAILABLE,
    PROTOCOL_VIOLATION,
}

data class RuntimeFailure(val code: RuntimeErrorCode)

data class RuntimeSnapshot(
    val phase: RuntimePhase,
    val model: ModelRef?,
    val activeGenerationId: GenerationId?,
    /** Set after cancellation until a fresh Conversation has been created. */
    val invalidatedConversationGenerationId: GenerationId?,
    val failure: RuntimeFailure?,
)

sealed interface CancelRequestResult {
    data object Accepted : CancelRequestResult
    data object AlreadyRequested : CancelRequestResult
    data object NoMatchingGeneration : CancelRequestResult
    data object RejectedByState : CancelRequestResult
}

sealed interface GenerationEvent {
    val generationId: GenerationId

    data class Started(override val generationId: GenerationId) : GenerationEvent
    data class TokenDelta(override val generationId: GenerationId, val text: String) : GenerationEvent
    data class Completed(override val generationId: GenerationId, val finishReason: String) : GenerationEvent
    data class Failed(override val generationId: GenerationId, val failure: RuntimeFailure) : GenerationEvent
    data class Cancelled(override val generationId: GenerationId) : GenerationEvent
    data class TerminalUnknown(override val generationId: GenerationId, val failure: RuntimeFailure) : GenerationEvent
}

fun interface GenerationObserver {
    fun onEvent(event: GenerationEvent)
}

interface RuntimeOpenObserver {
    fun onOpened(operationId: OperationId, model: ModelRef)
    fun onFailed(operationId: OperationId, failure: RuntimeFailure)
}

interface RuntimeCloseObserver {
    fun onClosed(operationId: OperationId)
    fun onFailed(operationId: OperationId, failure: RuntimeFailure)
}

/**
 * Asynchronous Runtime boundary. Methods may reject synchronously by throwing
 * IllegalStateException; accepted work reports its terminal observation through its observer.
 *
 * cancel() reports only whether a cancellation request was accepted. It does not confirm that
 * generation stopped. A terminal GenerationEvent is the only completion observation.
 */
interface RuntimePort {
    fun snapshot(): RuntimeSnapshot
    fun open(model: ModelRef, options: RuntimeOptions, observer: RuntimeOpenObserver): OperationId
    fun start(request: GenerationRequest, observer: GenerationObserver): GenerationId
    fun cancel(generationId: GenerationId): CancelRequestResult
    fun close(observer: RuntimeCloseObserver): OperationId
}

/**
 * Deterministic lifecycle reducer used by adapters to enforce the contract.
 * All transitions are synchronized; invalid or stale callbacks are rejected without mutation.
 *
 * After Cancelled, the old Conversation is invalid. The adapter must close it and create a new
 * Conversation, then call conversationRecreated() before another generation can start.
 */
class RuntimeLifecycle {
    private var phase = RuntimePhase.CLOSED
    private var model: ModelRef? = null
    private var openingOperation: OperationId? = null
    private var closingOperation: OperationId? = null
    private var activeGeneration: GenerationId? = null
    private var invalidatedGeneration: GenerationId? = null
    private var failure: RuntimeFailure? = null
    private val seenOperationIds = mutableSetOf<OperationId>()
    private val seenGenerationIds = mutableSetOf<GenerationId>()

    @Synchronized
    fun snapshot() = RuntimeSnapshot(
        phase, model, activeGeneration, invalidatedGeneration, failure
    )

    @Synchronized
    fun beginOpen(operationId: OperationId, modelRef: ModelRef): Boolean {
        if (phase != RuntimePhase.CLOSED || !seenOperationIds.add(operationId)) return false
        phase = RuntimePhase.INITIALIZING
        openingOperation = operationId
        model = modelRef
        failure = null
        return true
    }

    @Synchronized
    fun openSucceeded(operationId: OperationId): Boolean {
        if (phase != RuntimePhase.INITIALIZING || openingOperation != operationId) return false
        openingOperation = null
        phase = RuntimePhase.READY
        return true
    }

    @Synchronized
    fun openFailed(operationId: OperationId, error: RuntimeFailure): Boolean {
        if (phase != RuntimePhase.INITIALIZING || openingOperation != operationId) return false
        openingOperation = null
        phase = RuntimePhase.FAULTED
        failure = error
        return true
    }

    @Synchronized
    fun beginGeneration(generationId: GenerationId): Boolean {
        if (phase != RuntimePhase.READY || !seenGenerationIds.add(generationId)) return false
        activeGeneration = generationId
        phase = RuntimePhase.GENERATING
        return true
    }

    @Synchronized
    fun requestCancel(generationId: GenerationId): CancelRequestResult {
        if (activeGeneration != generationId) return CancelRequestResult.NoMatchingGeneration
        return when (phase) {
            RuntimePhase.GENERATING -> {
                phase = RuntimePhase.CANCELLING
                CancelRequestResult.Accepted
            }
            RuntimePhase.CANCELLING -> CancelRequestResult.AlreadyRequested
            else -> CancelRequestResult.RejectedByState
        }
    }

    /** A normal completion wins a race with a pending cancellation request. */
    @Synchronized
    fun generationCompleted(generationId: GenerationId): Boolean {
        if (activeGeneration != generationId ||
            (phase != RuntimePhase.GENERATING && phase != RuntimePhase.CANCELLING)
        ) return false
        activeGeneration = null
        phase = RuntimePhase.READY
        return true
    }

    @Synchronized
    fun generationCancelled(generationId: GenerationId): Boolean {
        if (phase != RuntimePhase.CANCELLING || activeGeneration != generationId) return false
        activeGeneration = null
        invalidatedGeneration = generationId
        phase = RuntimePhase.RESET_REQUIRED
        return true
    }

    @Synchronized
    fun conversationRecreated(cancelledGenerationId: GenerationId): Boolean {
        if (phase != RuntimePhase.RESET_REQUIRED ||
            invalidatedGeneration != cancelledGenerationId
        ) return false
        invalidatedGeneration = null
        phase = RuntimePhase.READY
        return true
    }

    @Synchronized
    fun conversationResetFailed(
        cancelledGenerationId: GenerationId,
        error: RuntimeFailure = RuntimeFailure(RuntimeErrorCode.CONVERSATION_RESET_FAILED),
    ): Boolean {
        if (phase != RuntimePhase.RESET_REQUIRED ||
            invalidatedGeneration != cancelledGenerationId
        ) return false
        phase = RuntimePhase.FAULTED
        failure = error
        return true
    }

    @Synchronized
    fun generationFailed(generationId: GenerationId, error: RuntimeFailure): Boolean =
        faultGeneration(generationId, error)

    @Synchronized
    fun terminalUnknown(generationId: GenerationId): Boolean =
        faultGeneration(
            generationId,
            RuntimeFailure(RuntimeErrorCode.TERMINAL_EVENT_MISSING),
        )

    private fun faultGeneration(generationId: GenerationId, error: RuntimeFailure): Boolean {
        if (activeGeneration != generationId ||
            (phase != RuntimePhase.GENERATING && phase != RuntimePhase.CANCELLING)
        ) return false
        activeGeneration = null
        phase = RuntimePhase.FAULTED
        failure = error
        return true
    }

    @Synchronized
    fun beginClose(operationId: OperationId): Boolean {
        if (phase !in setOf(
                RuntimePhase.READY,
                RuntimePhase.RESET_REQUIRED,
                RuntimePhase.FAULTED,
            ) || !seenOperationIds.add(operationId)
        ) return false
        closingOperation = operationId
        phase = RuntimePhase.CLOSING
        return true
    }

    @Synchronized
    fun closeSucceeded(operationId: OperationId): Boolean {
        if (phase != RuntimePhase.CLOSING || closingOperation != operationId) return false
        closingOperation = null
        model = null
        activeGeneration = null
        invalidatedGeneration = null
        failure = null
        phase = RuntimePhase.CLOSED
        return true
    }

    @Synchronized
    fun closeFailed(operationId: OperationId, error: RuntimeFailure): Boolean {
        if (phase != RuntimePhase.CLOSING || closingOperation != operationId) return false
        closingOperation = null
        phase = RuntimePhase.FAULTED
        failure = error
        return true
    }
}

/**
 * Serializes observer delivery and allows at most one terminal event for a generation.
 * Protocol violations (wrong ID, invalid ordering, duplicate Started, reentrancy) and observer
 * failures poison the gate so no later event can be delivered. This does not manufacture a
 * terminal event when the underlying Runtime omits one.
 */
class GenerationEventGate(
    private val generationId: GenerationId,
    private val observer: GenerationObserver,
) {
    private var startedObserved = false
    private var terminalObserved = false
    private var gatePoisoned = false
    private var delivering = false

    @Synchronized
    fun emit(event: GenerationEvent): Boolean {
        if (event.generationId != generationId) {
            gatePoisoned = true
            throw IllegalArgumentException("Generation ID mismatch.")
        }
        if (terminalObserved || gatePoisoned) return false
        if (delivering) {
            gatePoisoned = true
            throw IllegalStateException("Reentrant event delivery is not allowed.")
        }
        if (event !is GenerationEvent.Started && !startedObserved) {
            gatePoisoned = true
            return false
        }
        when (event) {
            is GenerationEvent.Started -> {
                if (startedObserved) {
                    gatePoisoned = true
                    return false
                }
                startedObserved = true
            }
            is GenerationEvent.Completed,
            is GenerationEvent.Failed,
            is GenerationEvent.Cancelled,
            is GenerationEvent.TerminalUnknown -> terminalObserved = true
            is GenerationEvent.TokenDelta -> Unit
        }
        delivering = true
        try {
            observer.onEvent(event)
        } catch (failure: Throwable) {
            // The event has already been consumed. Poison the gate rather than delivering
            // later events into an observer whose state may now be inconsistent.
            gatePoisoned = true
            throw failure
        } finally {
            delivering = false
        }
        return true
    }

    @Synchronized
    fun hasTerminalEvent(): Boolean = terminalObserved
}
