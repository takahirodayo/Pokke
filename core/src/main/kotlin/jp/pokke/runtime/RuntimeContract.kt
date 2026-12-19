package jp.pokke.runtime

/**
 * Runtime-neutral contract shared by Core and a platform-specific inference adapter.
 *
 * This module deliberately contains no LiteRT-LM, Android, coroutine, filesystem, or
 * native-handle types. A platform adapter owns those resources and reports observed facts.
 */
/**
 * Identity of one Runtime process run. Generated at Runtime startup and renewed on
 * every process restart / Runtime re-initialisation, never within one run. Embedding
 * it in Epoch/Operation/Generation IDs makes cross-restart ID reuse structurally
 * impossible; callbacks carrying a previous run's ID are rejected as StaleRun.
 */
@JvmInline
value class RuntimeRunId(val value: String) {
    init { require(value.isNotBlank()) }
    companion object {
        fun generate(): RuntimeRunId = RuntimeRunId(java.util.UUID.randomUUID().toString())
    }
}

/** Structural ID: (runId, local). A null runId is a legacy/local-only ID. */
data class OperationId(val runId: RuntimeRunId?, val local: String) {
    constructor(value: String) : this(null, value)
    init { require(local.isNotBlank()) }
    val value: String get() = local
}

data class GenerationId(val runId: RuntimeRunId?, val local: String) {
    constructor(value: String) : this(null, value)
    init { require(local.isNotBlank()) }
    val value: String get() = local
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

sealed interface GenerationEvent {
    val generationId: GenerationId

    data class Started(override val generationId: GenerationId) : GenerationEvent
    data class TokenDelta(override val generationId: GenerationId, val text: String) : GenerationEvent
    data class Completed(override val generationId: GenerationId, val finishReason: String) : GenerationEvent
    data class Failed(override val generationId: GenerationId, val failure: RuntimeFailure) : GenerationEvent
    data class Cancelled(override val generationId: GenerationId) : GenerationEvent
    data class TerminalUnknown(override val generationId: GenerationId, val failure: RuntimeFailure) : GenerationEvent
}
