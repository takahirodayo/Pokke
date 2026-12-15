package jp.pokke.core

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Versioned canonical JSON request hashing for scalar command arguments.
 *
 * The canonical object has fixed top-level field order and ordinally sorted
 * argument keys, compact separators, UTF-8 and JSON string escaping. Null and
 * empty string remain distinct. Unpaired UTF-16 surrogates are rejected.
 *
 * CommandId, ExpectedSequence, WriterEpoch and ProcessRunId are intentionally
 * excluded: they identify a delivery/CAS attempt, not the logical request.
 * Callers must normalize domain values before hashing. Numbers are represented
 * as canonical decimal strings by the caller; floating-point values are not
 * accepted by this API.
 */
object CanonicalRequestHasher {
    const val CANONICALIZATION_VERSION: Int = 1

    fun canonicalJson(commandType: String, targetId: String?, arguments: Map<String, String?>): String {
        require(commandType.isNotBlank())
        val sorted = arguments.toSortedMap()
        require(sorted.keys.none { it.isBlank() })
        return buildString {
            append("{\"arguments\":{")
            sorted.entries.forEachIndexed { index, entry ->
                if (index > 0) append(',')
                appendJsonString(entry.key)
                append(':')
                appendNullableJsonString(entry.value)
            }
            append("},\"canonicalizationVersion\":")
            append(CANONICALIZATION_VERSION)
            append(",\"commandType\":")
            appendJsonString(commandType)
            append(",\"targetId\":")
            appendNullableJsonString(targetId)
            append('}')
        }
    }

    fun hash(commandType: String, targetId: String?, arguments: Map<String, String?>): CanonicalRequestHash {
        val canonical = canonicalJson(commandType, targetId, arguments)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(StandardCharsets.UTF_8))
        return CanonicalRequestHash(digest.joinToString("") { "%02x".format(it) })
    }

    private fun StringBuilder.appendNullableJsonString(value: String?) {
        if (value == null) append("null") else appendJsonString(value)
    }

    private fun StringBuilder.appendJsonString(value: String) {
        validateUnicode(value)
        append('"')
        value.forEach { ch ->
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append("\\u")
                    append(ch.code.toString(16).padStart(4, '0'))
                } else append(ch)
            }
        }
        append('"')
    }

    private fun validateUnicode(value: String) {
        var index = 0
        while (index < value.length) {
            val ch = value[index]
            when {
                ch.isHighSurrogate() -> {
                    require(index + 1 < value.length && value[index + 1].isLowSurrogate()) {
                        "Invalid Unicode: unpaired high surrogate"
                    }
                    index += 2
                }
                ch.isLowSurrogate() -> throw IllegalArgumentException("Invalid Unicode: unpaired low surrogate")
                else -> index++
            }
        }
    }
}


/** Immutable snapshot of the semantic command used to derive RequestHash. */
class CanonicalCommand private constructor(
    val commandType: String,
    val targetId: String?,
    arguments: Map<String, String?>
) {
    val arguments: Map<String, String?> = java.util.Collections.unmodifiableMap(java.util.TreeMap(arguments))
    val requestHash: CanonicalRequestHash
        get() = CanonicalRequestHasher.hash(commandType, targetId, arguments)

    fun toRequest(
        workspaceId: WorkspaceId,
        commandId: CommandId,
        expectedLastSequence: Long,
        writerEpoch: WriterEpoch,
        processRunId: ProcessRunId
    ): CommandRequest = CommandRequest(
        workspaceId, commandId, requestHash, expectedLastSequence, writerEpoch, processRunId
    )

    companion object {
        fun create(commandType: String, targetId: String?, arguments: Map<String, String?>): CanonicalCommand {
            require(commandType.isNotBlank())
            require(arguments.keys.none { it.isBlank() })
            return CanonicalCommand(commandType, targetId, arguments)
        }
    }
}

/** A process-local writer claim. Persistence/fencing is supplied by the DB provider. */
data class WriterClaim(val workspaceId: WorkspaceId, val processRunId: ProcessRunId, val epoch: WriterEpoch)

interface WriterAuthority {
    fun acquire(workspaceId: WorkspaceId, processRunId: ProcessRunId): WriterClaim
    fun assertCurrent(claim: WriterClaim)
}

data class ApprovalConsumption(
    val approvalId: ApprovalId,
    val workspaceId: WorkspaceId,
    val actionId: ActionId,
    val requestHash: CanonicalRequestHash,
    val targetVersionId: VersionId,
    val processRunId: ProcessRunId,
    val nonceId: String,
    val consumedAtMonotonicNanos: Long
)

interface ApprovalAuthority {
    /** Validate all bindings and consume nonce atomically with caller's dispatch intent. */
    fun consumeForDispatch(
        grant: ApprovalGrant,
        expectedWorkspaceId: WorkspaceId,
        expectedProcessRunId: ProcessRunId,
        expectedActionId: ActionId,
        expectedRequestHash: CanonicalRequestHash,
        expectedTargetVersionId: VersionId,
        nowMonotonicNanos: Long
    ): Boolean

    fun invalidatePreviousRuns(workspaceId: WorkspaceId, activeProcessRunId: ProcessRunId)
}

/** Recovery decisions append facts; they never rewrite historical dispatch facts. */
data class RecoveryDecision(
    val incidentRef: String,
    val resolution: RecoveryResolutionKind,
    val ownerPrincipalId: MemberId,
    val reason: String,
    val evidenceRefs: List<BodyRef>,
    val decidedAtMonotonicNanos: Long
) {
    init {
        require(incidentRef.isNotBlank())
        require(reason.isNotBlank())
        require(evidenceRefs.isNotEmpty())
        require(decidedAtMonotonicNanos >= 0)
    }
}
