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

/**
 * Structural Runtime IDs: exactly `(runId, localSequence)`.
 *
 * There is deliberately no nullable-Run / arbitrary-String legacy form in
 * the production contract. A callback from another Run therefore always
 * carries a Run identity Admission can compare, and local uniqueness is a
 * monotonic sequence minted by [RuntimeIdAllocator], never a caller-chosen
 * string that could be reused after restart.
 */
/**
 * Constructors are internal: outside this module IDs can only be minted by
 * [RuntimeIdAllocator], so the sole-allocator contract cannot be bypassed
 * by pairing an arbitrary Run with a chosen sequence.
 */
class OperationId internal constructor(val runId: RuntimeRunId, val localSequence: Long) {
    init { require(localSequence > 0) { "localSequence must be positive." } }
    override fun equals(other: Any?): Boolean =
        other is OperationId && runId == other.runId && localSequence == other.localSequence
    override fun hashCode(): Int = 31 * runId.hashCode() + localSequence.hashCode()
    override fun toString(): String = "OperationId(runId=$runId, localSequence=$localSequence)"
}

class GenerationId internal constructor(val runId: RuntimeRunId, val localSequence: Long) {
    init { require(localSequence > 0) { "localSequence must be positive." } }
    override fun equals(other: Any?): Boolean =
        other is GenerationId && runId == other.runId && localSequence == other.localSequence
    override fun hashCode(): Int = 31 * runId.hashCode() + localSequence.hashCode()
    override fun toString(): String = "GenerationId(runId=$runId, localSequence=$localSequence)"
}

/**
 * Sole allocator for Epoch/Operation/Generation local sequences in one Run.
 *
 * All three ID kinds share one sequence, so a local sequence is never reused
 * for a different kind within the Run. Allocation is serialized; after
 * [Long.MAX_VALUE] has been minted the allocator is exhausted and every
 * further allocation fails closed with [IllegalStateException] instead of
 * wrapping or reusing a sequence. A restarted Runtime must use a fresh
 * [RuntimeRunId]; sequences may then restart because the Run differs.
 *
 * Composition contract (one allocator per Run): uniqueness holds only
 * within one allocator instance. This constructor is public and
 * [firstLocalSequence] is caller-chosen, so two allocators created for
 * the same [RuntimeRunId] mint duplicate `(runId, localSequence)` IDs --
 * instance synchronization cannot prevent that. The production
 * composition root must therefore create exactly one allocator per Run
 * and share that instance with Admission, the Host boundary, and every
 * ID-minting call site; no second allocator for the same Run may exist.
 * This JVM slice has no composition root / RunContext enforcing that, so
 * single-instance sharing is a production integration gate, not a
 * property this class proves. The duplicate-minting behaviour is pinned
 * by a negative-control test so the boundary stays visible.
 */
class RuntimeIdAllocator(
    val runId: RuntimeRunId,
    firstLocalSequence: Long = 1,
) {
    private var nextLocalSequence: Long = firstLocalSequence
    private var exhausted: Boolean = false

    init {
        require(firstLocalSequence > 0) { "firstLocalSequence must be positive." }
    }

    @Synchronized
    fun nextEpochId(): RuntimeEpochId = RuntimeEpochId(runId, mint())

    @Synchronized
    fun nextOperationId(): OperationId = OperationId(runId, mint())

    @Synchronized
    fun nextGenerationId(): GenerationId = GenerationId(runId, mint())

    private fun mint(): Long {
        check(!exhausted) {
            "Runtime local ID sequence exhausted for Run $runId; refusing reuse."
        }
        val minted = nextLocalSequence
        if (minted == Long.MAX_VALUE) exhausted = true else nextLocalSequence = minted + 1
        return minted
    }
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
