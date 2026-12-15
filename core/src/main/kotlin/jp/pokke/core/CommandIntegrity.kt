package jp.pokke.core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Canonical request hashing.
 *
 * The caller supplies the semantic command name, target and scalar arguments.
 * Argument keys are sorted ordinally; strings are encoded as UTF-8 with a
 * 32-bit byte-length prefix. Null and empty string are distinct. CommandId,
 * ExpectedSequence, WriterEpoch and ProcessRunId are intentionally excluded:
 * they identify the delivery/CAS attempt, not the logical request.
 *
 * Callers must normalize domain values before passing them here (e.g. enum
 * names, normalized identifiers, decimal integers). Floating-point values and
 * locale-sensitive formatting are deliberately unsupported.
 */
object CanonicalRequestHasher {
    fun hash(
        commandType: String,
        targetId: String?,
        arguments: Map<String, String?>
    ): CanonicalRequestHash {
        require(commandType.isNotBlank())
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(1) // canonical encoding version
            writeUtf8(out, commandType)
            writeNullableUtf8(out, targetId)
            val sorted = arguments.toSortedMap()
            out.writeInt(sorted.size)
            sorted.forEach { (key, value) ->
                require(key.isNotBlank())
                writeUtf8(out, key)
                writeNullableUtf8(out, value)
            }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray())
        return CanonicalRequestHash(digest.joinToString("") { "%02x".format(it) })
    }

    private fun writeUtf8(out: DataOutputStream, value: String) {
        val encoded = value.toByteArray(StandardCharsets.UTF_8)
        out.writeInt(encoded.size)
        out.write(encoded)
    }

    private fun writeNullableUtf8(out: DataOutputStream, value: String?) {
        if (value == null) {
            out.writeInt(-1)
        } else {
            writeUtf8(out, value)
        }
    }
}

/** A process-local writer claim. Persistence/fencing is supplied by the DB provider. */
data class WriterClaim(
    val workspaceId: WorkspaceId,
    val processRunId: ProcessRunId,
    val epoch: WriterEpoch
)

/**
 * Provider port for monotonic WriterEpoch fencing.
 * A provider must persist the epoch and reject every command with a stale epoch.
 * MVP permits one active process/coordinator/writer per Workspace only.
 */
interface WriterAuthority {
    fun acquire(workspaceId: WorkspaceId, processRunId: ProcessRunId): WriterClaim
    fun assertCurrent(claim: WriterClaim)
}

/** Approval consumption is one-shot and must be committed with DispatchStarted. */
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

    /** Pending approvals are invalidated when a new ProcessRun starts. */
    fun invalidatePreviousRuns(workspaceId: WorkspaceId, activeProcessRunId: ProcessRunId)
}

/**
 * A recovery decision is an audited authorization, not a mutation of historical
 * Dispatch facts. Confirmed-not-executed requires evidence; risk-accepted never
 * rewrites DispatchUnknown to NotExecuted.
 */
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
