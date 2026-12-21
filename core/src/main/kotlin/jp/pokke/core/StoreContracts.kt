package jp.pokke.core

/**
 * Storage-neutral contracts for UNIT-PROD-02A/02B.
 *
 * PR #4 scope is workspace-core only; this contract does not claim three-Stream
 * integration or a Workspace-global sequence.
 *
 * This file deliberately contains no SQLite/Room/provider assumptions. A concrete
 * provider must implement the atomicity and durability guarantees documented by
 * the EventStore port; these value types alone do not claim persistence.
 */
@JvmInline value class WorkspaceId(val value: String) {
    init { require(value.isNotBlank()) }
}
@JvmInline value class CommandId(val value: String) {
    init { require(value.isNotBlank()) }
}
@JvmInline value class ActionId(val value: String) {
    init { require(value.isNotBlank()) }
}
@JvmInline value class ProcessRunId(val value: String) {
    init { require(value.isNotBlank()) }
}
@JvmInline value class ApprovalId(val value: String) {
    init { require(value.isNotBlank()) }
}
@JvmInline value class CanonicalRequestHash(val value: String) {
    init { require(value.matches(Regex("[a-f0-9]{64}"))) }
}
@JvmInline value class PolicyVersion(val value: String) {
    init { require(value.isNotBlank()) }
}
@JvmInline value class WriterEpoch(val value: Long) {
    init { require(value > 0) }
}

/** All time values in this contract are monotonic nanoseconds, never wall-clock time. */
data class ApprovalGrant(
    val approvalId: ApprovalId,
    val workspaceId: WorkspaceId,
    val processRunId: ProcessRunId,
    val actionId: ActionId,
    val requestHash: CanonicalRequestHash,
    val targetVersionId: VersionId,
    val policyVersion: PolicyVersion,
    val principalId: MemberId,
    val nonceId: String,
    val issuedAtMonotonicNanos: Long,
    val expiresAtMonotonicNanos: Long
) {
    init {
        require(nonceId.isNotBlank())
        require(issuedAtMonotonicNanos >= 0)
        require(expiresAtMonotonicNanos > issuedAtMonotonicNanos)
        require(expiresAtMonotonicNanos - issuedAtMonotonicNanos <= APPROVAL_TTL_NANOS)
    }

    fun isUsable(processRun: ProcessRunId, nowMonotonicNanos: Long): Boolean =
        processRun == processRunId &&
            nowMonotonicNanos >= issuedAtMonotonicNanos &&
            nowMonotonicNanos < expiresAtMonotonicNanos

    companion object {
        const val APPROVAL_TTL_NANOS: Long = 5L * 60L * 1_000_000_000L
    }
}

/**
 * Stable command metadata. Retries must reuse commandId, requestHash,
 * expectedLastSequence, writerEpoch and processRunId exactly.
 */
data class CommandRequest(
    val workspaceId: WorkspaceId,
    val commandId: CommandId,
    val requestHash: CanonicalRequestHash,
    val expectedLastSequence: Long,
    val writerEpoch: WriterEpoch,
    val processRunId: ProcessRunId,
    val canonicalizationVersion: Int = CanonicalRequestHasher.CANONICALIZATION_VERSION
) {
    init {
        require(expectedLastSequence >= 0)
        require(canonicalizationVersion >= 1)
    }
}

data class PendingEvent(
    val event: DomainEvent,
    val sourceKind: EventSourceKind,
    val sourceId: String
) {
    init { require(sourceId.isNotBlank()) }
}

/**
 * Opaque, in-process evidence tying the exact immutable batch submitted by one
 * Coordinator.execute call to the complete stable CommandRequest identity.
 *
 * This value is not a durable Intent and must not be reconstructed from a Receipt
 * or Event readback. After restart, callers that cannot recover the original
 * Intent-bound value must remain Unknown. The upstream Application Owner remains
 * responsible for deriving the CommandRequest and Event batch from the same
 * immutable business intent.
 */
class CommandBatchExpectation private constructor(
    val workspaceId: WorkspaceId,
    val commandId: CommandId,
    val requestHash: CanonicalRequestHash,
    val expectedLastSequence: Long,
    val writerEpoch: WriterEpoch,
    val processRunId: ProcessRunId,
    val canonicalizationVersion: Int,
    val eventCount: Int,
    val eventBatchHash: CanonicalRequestHash
) {
    init {
        require(expectedLastSequence >= 0)
        require(canonicalizationVersion >= 1)
        require(eventCount > 0)
    }

    internal fun isBoundTo(request: CommandRequest): Boolean =
        workspaceId == request.workspaceId &&
            commandId == request.commandId &&
            requestHash == request.requestHash &&
            expectedLastSequence == request.expectedLastSequence &&
            writerEpoch == request.writerEpoch &&
            processRunId == request.processRunId &&
            canonicalizationVersion == request.canonicalizationVersion

    companion object {
        /** Production construction is called only by CommandCoordinator after snapshotting. */
        internal fun fromCoordinatorSnapshot(
            request: CommandRequest,
            immutableBatch: List<PendingEvent>
        ): CommandBatchExpectation {
            require(immutableBatch.isNotEmpty())
            return CommandBatchExpectation(
                workspaceId = request.workspaceId,
                commandId = request.commandId,
                requestHash = request.requestHash,
                expectedLastSequence = request.expectedLastSequence,
                writerEpoch = request.writerEpoch,
                processRunId = request.processRunId,
                canonicalizationVersion = request.canonicalizationVersion,
                eventCount = immutableBatch.size,
                eventBatchHash = EventBatchHasher.hashPending(immutableBatch)
            )
        }
    }
}

data class CommandReceipt(
    val commandId: CommandId,
    val requestHash: CanonicalRequestHash,
    val firstSequence: Long,
    val lastSequence: Long,
    val writerEpoch: WriterEpoch,
    val processRunId: ProcessRunId,
    val resultCode: String,
    val eventBatchHash: CanonicalRequestHash,
    val canonicalizationVersion: Int = CanonicalRequestHasher.CANONICALIZATION_VERSION
) {
    init {
        require(firstSequence > 0)
        require(lastSequence >= firstSequence)
        require(resultCode.isNotBlank())
        require(canonicalizationVersion >= 1)
    }
}

sealed interface CommandExecutionResult {
    data class Committed(val receipt: CommandReceipt) : CommandExecutionResult
    /** Rejected and Conflict must leave every persisted and projected state unchanged. */
    data class Rejected(val reasonCode: String) : CommandExecutionResult
    data class Conflict(val reasonCode: String) : CommandExecutionResult
    /** Never retry the mutation automatically; reconcile using the same CommandId. */
    data class CommitUnknown(val incidentRef: String) : CommandExecutionResult {
        init { require(incidentRef.isNotBlank()) }
    }
}

sealed interface CommandReconciliation {
    /**
     * Provider-returned Receipt candidate found by CommandId + RequestHash.
     * This is untrusted evidence, not a committed-success assertion. The
     * Coordinator must validate it against the original CommandBatchExpectation.
     */
    data class ReceiptCandidate(val receipt: CommandReceipt) : CommandReconciliation
    /**
     * Observation only: this lookup found no Receipt. It is not proof that no
     * transaction committed or can still commit. Coordinator maps it to Unknown.
     */
    data object NoReceiptCandidate : CommandReconciliation
    /** The CommandId exists in durable history but is bound to a different RequestHash. */
    data object CommandHashConflict : CommandReconciliation
    data class RemainsUnknown(val incidentRef: String) : CommandReconciliation {
        init { require(incidentRef.isNotBlank()) }
    }
}

/**
 * Raw provider read result. Sequence continuity is intentionally NOT enforced
 * by this transport DTO: the Coordinator must verify every returned row because
 * provider data is untrusted evidence, not a self-validating assertion.
 */
data class EventPage(val events: List<RecordedEvent>, val lastSequence: Long) {
    init {
        require(lastSequence >= 0)
        require(events.isEmpty() || events.last().sequence == lastSequence)
    }
}

/**
 * Provider port. Implementations must commit all events and the receipt atomically.
 * A Committed result is valid only after the commit outcome is known. If commit ACK
 * is ambiguous, return CommitUnknown and require reconciliation before any retry.
 *
 * reconcile is a read-only identity lookup. ReceiptCandidate is deliberately not
 * named ConfirmedCommitted: it is a provider-supplied candidate that the
 * CommandCoordinator must independently verify against the request, original
 * CommandBatchExpectation and persisted Event range/hash. NoReceiptCandidate is
 * only an observation and never proves NotCommitted.
 */
interface TransactionalEventStore {
    fun execute(request: CommandRequest, events: List<PendingEvent>): CommandExecutionResult
    fun reconcile(commandId: CommandId, requestHash: CanonicalRequestHash): CommandReconciliation
    fun readEvents(afterSequence: Long, limit: Int): EventPage
}

/** Independent outcome dimensions; do not collapse them into a single success flag. */
data class OperationOutcome(
    val command: CommandOutcome,
    val store: StoreOutcome,
    val dispatch: DispatchOutcome,
    val verification: VerificationOutcome,
    val cancellation: CancellationOutcome
)

enum class CommandOutcome { ACCEPTED, REJECTED, CONFLICT, UNKNOWN }
enum class StoreOutcome { COMMITTED, NOT_COMMITTED, COMMIT_UNKNOWN }
enum class DispatchOutcome { NOT_STARTED, STARTED, CONFIRMED_RESULT, DISPATCH_UNKNOWN }
enum class VerificationOutcome { NOT_OBSERVED, EFFECT_OBSERVED, EFFECT_NOT_OBSERVED, VERIFICATION_UNKNOWN }
enum class CancellationOutcome { NOT_REQUESTED, CANCEL_REQUESTED, CANCEL_CONFIRMED, CANCEL_UNKNOWN }

enum class RecoveryResolutionKind { CONFIRMED_NOT_EXECUTED, ABANDONED_WITH_RISK_ACCEPTED }

/**
 * Legacy pre-verifier DTO retained only to make the unsafe shape explicit.
 * A caller-asserted Boolean is not authentication and must never authorize recovery.
 * Use RecoveryResolutionCommand with RecoverySecurityVerifier instead.
 */
@Deprecated(
    message = "Caller-asserted reauthenticated is not a security proof; use RecoveryResolutionCommand.",
    level = DeprecationLevel.ERROR
)
data class RecoveryResolutionRequest(
    val incidentRef: String,
    val kind: RecoveryResolutionKind,
    val evidenceRefs: List<BodyRef>,
    val reason: String,
    val humanPrincipalId: MemberId,
    val reauthenticated: Boolean
) {
    init {
        require(incidentRef.isNotBlank())
        require(reason.isNotBlank())
        require(evidenceRefs.isNotEmpty())
        require(reauthenticated)
    }
}
