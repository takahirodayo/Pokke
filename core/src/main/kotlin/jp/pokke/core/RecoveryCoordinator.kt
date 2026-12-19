package jp.pokke.core

import java.util.ArrayList
import java.util.Collections

/**
 * Canonical request hash for RecoveryResolutionCommand.
 * CommandId is an idempotency key and is intentionally excluded; all semantic
 * decision inputs, evidence references, and replacement Approval bindings are included.
 */
object RecoveryResolutionHasher {
    fun hash(command: RecoveryResolutionCommand): CanonicalRequestHash {
        val arguments = linkedMapOf<String, String?>(
            "resolution" to command.resolution.name,
            "reason" to command.reason,
            "humanPrincipalId" to command.humanPrincipalId.value,
            "reauthenticationProofRef" to command.reauthenticationProofRef.value,
            "decidedAtMonotonicNanos" to command.decidedAtMonotonicNanos.toString(),
            "evidence.count" to command.evidence.size.toString(),
            "replacementActionId" to command.replacementActionId?.value,
            "replacementApproval.present" to (command.replacementApproval != null).toString()
        )
        command.evidence.forEachIndexed { index, evidence ->
            arguments["evidence.$index.kind"] = evidence.kind.name
            arguments["evidence.$index.ref"] = evidence.ref.value
        }
        command.replacementApproval?.let { grant ->
            arguments["replacementApproval.id"] = grant.approvalId.value
            arguments["replacementApproval.workspaceId"] = grant.workspaceId.value
            arguments["replacementApproval.processRunId"] = grant.processRunId.value
            arguments["replacementApproval.actionId"] = grant.actionId.value
            arguments["replacementApproval.requestHash"] = grant.requestHash.value
            arguments["replacementApproval.targetVersionId"] = grant.targetVersionId.value
            arguments["replacementApproval.policyVersion"] = grant.policyVersion.value
            arguments["replacementApproval.principalId"] = grant.principalId.value
            arguments["replacementApproval.nonceId"] = grant.nonceId
            arguments["replacementApproval.issuedAtMonotonicNanos"] = grant.issuedAtMonotonicNanos.toString()
            arguments["replacementApproval.expiresAtMonotonicNanos"] = grant.expiresAtMonotonicNanos.toString()
        }
        return CanonicalRequestHasher.hash("RecoveryResolution", command.incidentRef, arguments)
    }
}

/** Provider-neutral append-only recovery decision boundary. */
enum class RecoveryIncidentStatus { OPEN, RESOLVED_NOT_EXECUTED, ABANDONED_WITH_RISK_ACCEPTED }

data class RecoveryIncidentSnapshot(
    val incidentRef: String,
    val workspaceId: WorkspaceId,
    val originalActionId: ActionId,
    val dispatchOutcome: DispatchOutcome,
    val dispatchStartedRecorded: Boolean,
    val status: RecoveryIncidentStatus
) { init { require(incidentRef.isNotBlank()) } }

enum class RecoveryEvidenceKind {
    EXECUTOR_ATTESTED_NOT_EXECUTED,
    PRE_DISPATCH_INVOKE_IMPOSSIBLE,
    TIMEOUT, PROCESS_EXIT, CANCELLATION, LOG_GAP, USER_RECOLLECTION, OTHER
}

data class RecoveryEvidenceReference(val ref: BodyRef, val kind: RecoveryEvidenceKind)

data class RecoveryResolutionCommand(
    val commandId: CommandId,
    val requestHash: CanonicalRequestHash,
    val incidentRef: String,
    val resolution: RecoveryResolutionKind,
    val evidence: List<RecoveryEvidenceReference>,
    val reason: String,
    val humanPrincipalId: MemberId,
    val reauthenticationProofRef: BodyRef,
    val decidedAtMonotonicNanos: Long,
    val replacementActionId: ActionId? = null,
    val replacementApproval: ApprovalGrant? = null
) {
    init {
        require(incidentRef.isNotBlank())
        require(evidence.isNotEmpty())
        require(reason.isNotBlank())
        require(decidedAtMonotonicNanos >= 0)
    }
}

data class RecoveryResolutionRecord(
    val commandId: CommandId,
    val requestHash: CanonicalRequestHash,
    val incidentRef: String,
    val workspaceId: WorkspaceId,
    val originalActionId: ActionId,
    val resolution: RecoveryResolutionKind,
    val ownerPrincipalId: MemberId,
    /** Durable reference to the fresh authentication proof used for this decision. */
    val reauthenticationProofRef: BodyRef,
    val reason: String,
    val evidence: List<RecoveryEvidenceReference>,
    val decidedAtMonotonicNanos: Long,
    /** Original dispatch facts, retained unchanged by either resolution. */
    val originalDispatchOutcome: DispatchOutcome,
    val originalDispatchStartedRecorded: Boolean,
    val evidenceVerificationRef: String? = null,
    val replacementActionId: ActionId? = null,
    val replacementApprovalId: ApprovalId? = null
)

sealed interface RecoveryEvidenceVerification {
    data class VerifiedNotExecuted(val verificationRef: String) : RecoveryEvidenceVerification
    data class Insufficient(val reasonCode: String) : RecoveryEvidenceVerification
}

interface RecoverySecurityVerifier {
    /**
     * Fail closed unless the proof authenticates this exact principal as HUMAN,
     * establishes current Workspace Owner authority for this Workspace, is fresh
     * for this decision, and is bound to a one-time/replay-resistant challenge.
     * Caller-supplied role flags or a non-empty reference alone are never proof.
     * Verifier unavailability, cancellation, stale proof, or replay must return false.
     */
    fun verifyWorkspaceOwnerHumanAndReauthenticated(
        workspaceId: WorkspaceId,
        principalId: MemberId,
        reauthenticationProofRef: BodyRef
    ): Boolean

    /**
     * Verify the referenced evidence bytes and their provenance, authenticity,
     * freshness, non-replay, and exact Workspace/incident/original-Action scope.
     * PRE_DISPATCH_INVOKE_IMPOSSIBLE must establish that Executor invocation was
     * impossible before durable DispatchStarted; EXECUTOR_ATTESTED_NOT_EXECUTED
     * must be an authoritative target-side attestation/query, not a local timeout
     * or process observation. Return VerifiedNotExecuted only with a durable,
     * non-blank verification reference; otherwise fail closed.
     */
    fun verifyNotExecutedEvidence(
        incident: RecoveryIncidentSnapshot,
        evidence: List<RecoveryEvidenceReference>
    ): RecoveryEvidenceVerification

    /**
     * Verify that the replacement ActionId is newly allocated and unused, and
     * that the grant is authentic, unused, unexpired on the current ProcessRun's
     * monotonic clock, and exactly bound to Workspace, replacement ActionId,
     * canonical replacement RequestHash, target Version, PolicyVersion, issuing
     * Human principal, nonce, and current ProcessRun. Expiry is exclusive:
     * now >= expiresAt is invalid. The verifier must fail closed on unavailable
     * ledger/clock or replay. This check does not consume the grant; consumption
     * belongs atomically with the replacement Command's Event/Receipt commit.
     */
    fun verifyReplacementApproval(
        grant: ApprovalGrant,
        workspaceId: WorkspaceId,
        replacementActionId: ActionId
    ): Boolean
}

sealed interface RecoveryAppendResult {
    data class Appended(val record: RecoveryResolutionRecord) : RecoveryAppendResult
    data class AlreadyApplied(val record: RecoveryResolutionRecord) : RecoveryAppendResult
    data class Conflict(val reasonCode: String) : RecoveryAppendResult
    data class Rejected(val reasonCode: String) : RecoveryAppendResult
    data class CommitUnknown(val incidentRef: String) : RecoveryAppendResult {
        init { require(incidentRef.isNotBlank()) }
    }
}

sealed interface RecoveryAppendReconciliation {
    /** Provider-returned record candidate; semantic confirmation belongs to RecoveryCoordinator. */
    data class AppliedCandidate(val record: RecoveryResolutionRecord) : RecoveryAppendReconciliation
    data class ConfirmedNotApplied(val evidenceRef: String) : RecoveryAppendReconciliation
    data object CommandHashConflict : RecoveryAppendReconciliation
    data class RemainsUnknown(val incidentRef: String) : RecoveryAppendReconciliation {
        init { require(incidentRef.isNotBlank()) }
    }
}

/**
 * Durable Recovery decision boundary.
 *
 * appendIfOpen must atomically compare-and-set the incident from OPEN, verify that
 * WorkspaceId, original ActionId, DispatchOutcome and DispatchStarted-recorded
 * facts still equal the snapshot used to build the decision, append one immutable
 * decision record, and reserve the unique CommandId/RequestHash. Same
 * CommandId + same hash returns the original record; same CommandId + different
 * hash conflicts. No partial record or terminal status may survive a rejected
 * pre-commit operation. Ambiguous commit/acknowledgement returns CommitUnknown.
 *
 * reconcile is read-only and authoritative: ConfirmedNotApplied requires durable
 * evidence that this CommandId/hash was not committed; if that cannot be proven,
 * return RemainsUnknown. It must never reapply a decision.
 */
interface RecoveryDecisionStore {
    fun loadIncident(incidentRef: String): RecoveryIncidentSnapshot?
    fun appendIfOpen(record: RecoveryResolutionRecord): RecoveryAppendResult
    fun reconcile(commandId: CommandId, requestHash: CanonicalRequestHash): RecoveryAppendReconciliation
}

sealed interface RecoveryResolutionResult {
    data class Appended(val record: RecoveryResolutionRecord) : RecoveryResolutionResult
    data class AlreadyApplied(val record: RecoveryResolutionRecord) : RecoveryResolutionResult
    data class Rejected(val reasonCode: String) : RecoveryResolutionResult
    data class Conflict(val reasonCode: String) : RecoveryResolutionResult
    data class CommitUnknown(val incidentRef: String) : RecoveryResolutionResult
    data class RecoveryRequired(val reasonCode: String) : RecoveryResolutionResult
}

sealed interface RecoveryResolutionReconciliation {
    data class ConfirmedApplied(val record: RecoveryResolutionRecord) : RecoveryResolutionReconciliation
    data class ConfirmedNotApplied(val evidenceRef: String) : RecoveryResolutionReconciliation
    data class Conflict(val reasonCode: String) : RecoveryResolutionReconciliation
    /** reference is an incident reference when known, otherwise an opaque diagnostic reference. */
    data class Unknown(val reference: String) : RecoveryResolutionReconciliation {
        init { require(reference.isNotBlank()) }
    }
    /** Returned evidence contradicts the supplied command/incident; stop. */
    data class RecoveryRequired(val reasonCode: String) : RecoveryResolutionReconciliation
}

sealed interface RecoveryResolutionLookup {
    /** Identity-key lookup only; does not prove semantic equality with an original command. */
    data class AppliedCandidate(val record: RecoveryResolutionRecord) : RecoveryResolutionLookup
    data class ConfirmedNotApplied(val evidenceRef: String) : RecoveryResolutionLookup
    data class Conflict(val reasonCode: String) : RecoveryResolutionLookup
    data class Unknown(val reference: String) : RecoveryResolutionLookup {
        init { require(reference.isNotBlank()) }
    }
    data class RecoveryRequired(val reasonCode: String) : RecoveryResolutionLookup
}

class RecoveryCoordinator(
    private val decisionStore: RecoveryDecisionStore,
    private val securityVerifier: RecoverySecurityVerifier
) {
    fun resolve(command: RecoveryResolutionCommand): RecoveryResolutionResult {
        // Snapshot caller-owned collections before any validation or external call.
        val evidenceSnapshot = try {
            Collections.unmodifiableList(ArrayList(command.evidence))
        } catch (_: Exception) {
            return RecoveryResolutionResult.Rejected("INVALID_EVIDENCE_SNAPSHOT")
        }
        if (evidenceSnapshot.isEmpty()) return RecoveryResolutionResult.Rejected("EMPTY_EVIDENCE")
        val stableCommand = command.copy(evidence = evidenceSnapshot)
        if (RecoveryResolutionHasher.hash(stableCommand) != stableCommand.requestHash) {
            return RecoveryResolutionResult.Conflict("REQUEST_HASH_MISMATCH")
        }

        // Reconcile first so a retry after a terminal transition returns the
        // original result instead of being rejected as a second resolution.
        val prior = try {
            decisionStore.reconcile(stableCommand.commandId, stableCommand.requestHash)
        } catch (_: Exception) {
            return RecoveryResolutionResult.RecoveryRequired("RECOVERY_COMMAND_LOOKUP_UNKNOWN")
        }
        when (prior) {
            is RecoveryAppendReconciliation.AppliedCandidate ->
                return if (recordMatchesCommand(prior.record, stableCommand)) {
                    RecoveryResolutionResult.AlreadyApplied(prior.record)
                } else {
                    RecoveryResolutionResult.RecoveryRequired("RECONCILED_RECOVERY_RECORD_MISMATCH")
                }
            is RecoveryAppendReconciliation.CommandHashConflict ->
                return RecoveryResolutionResult.Conflict("COMMAND_ID_HASH_MISMATCH")
            is RecoveryAppendReconciliation.RemainsUnknown ->
                return RecoveryResolutionResult.CommitUnknown(prior.incidentRef)
            is RecoveryAppendReconciliation.ConfirmedNotApplied -> Unit
        }

        val incident = try {
            decisionStore.loadIncident(stableCommand.incidentRef)
        } catch (_: Exception) {
            return RecoveryResolutionResult.RecoveryRequired("INCIDENT_LOOKUP_UNKNOWN")
        } ?: return RecoveryResolutionResult.Rejected("INCIDENT_NOT_FOUND")

        if (incident.status != RecoveryIncidentStatus.OPEN) {
            return RecoveryResolutionResult.Conflict("INCIDENT_ALREADY_RESOLVED")
        }

        val ownerVerified = try {
            securityVerifier.verifyWorkspaceOwnerHumanAndReauthenticated(
                incident.workspaceId, stableCommand.humanPrincipalId, stableCommand.reauthenticationProofRef
            )
        } catch (_: Exception) { false }
        if (!ownerVerified) return RecoveryResolutionResult.Rejected("OWNER_REAUTH_REQUIRED")

        val replacementActionId: ActionId?
        val replacementApprovalId: ApprovalId?
        var evidenceVerificationRef: String? = null
        when (stableCommand.resolution) {
            RecoveryResolutionKind.CONFIRMED_NOT_EXECUTED -> {
                if (stableCommand.replacementActionId != null || stableCommand.replacementApproval != null) {
                    return RecoveryResolutionResult.Rejected("UNEXPECTED_REPLACEMENT_BINDING")
                }
                val eligible = when {
                    incident.dispatchOutcome == DispatchOutcome.NOT_STARTED &&
                        !incident.dispatchStartedRecorded ->
                        evidenceSnapshot.any { it.kind == RecoveryEvidenceKind.PRE_DISPATCH_INVOKE_IMPOSSIBLE }
                    incident.dispatchOutcome == DispatchOutcome.DISPATCH_UNKNOWN &&
                        incident.dispatchStartedRecorded ->
                        evidenceSnapshot.any { it.kind == RecoveryEvidenceKind.EXECUTOR_ATTESTED_NOT_EXECUTED }
                    else -> false
                }
                if (!eligible) return RecoveryResolutionResult.Rejected("INSUFFICIENT_NOT_EXECUTED_EVIDENCE")
                val verification = try {
                    securityVerifier.verifyNotExecutedEvidence(incident, evidenceSnapshot)
                } catch (_: Exception) {
                    RecoveryEvidenceVerification.Insufficient("EVIDENCE_VERIFIER_UNAVAILABLE")
                }
                if (verification !is RecoveryEvidenceVerification.VerifiedNotExecuted ||
                    verification.verificationRef.isBlank()
                ) {
                    return RecoveryResolutionResult.Rejected(
                        (verification as? RecoveryEvidenceVerification.Insufficient)?.reasonCode
                            ?: "INVALID_NOT_EXECUTED_EVIDENCE"
                    )
                }
                evidenceVerificationRef = verification.verificationRef
                replacementActionId = null
                replacementApprovalId = null
            }

            RecoveryResolutionKind.ABANDONED_WITH_RISK_ACCEPTED -> {
                if (incident.dispatchOutcome != DispatchOutcome.DISPATCH_UNKNOWN || !incident.dispatchStartedRecorded) {
                    return RecoveryResolutionResult.Rejected("RISK_ACCEPTANCE_REQUIRES_DISPATCH_UNKNOWN")
                }
                val newAction = stableCommand.replacementActionId
                    ?: return RecoveryResolutionResult.Rejected("NEW_ACTION_REQUIRED")
                val newApproval = stableCommand.replacementApproval
                    ?: return RecoveryResolutionResult.Rejected("NEW_APPROVAL_REQUIRED")
                if (newAction == incident.originalActionId ||
                    newApproval.workspaceId != incident.workspaceId ||
                    newApproval.actionId != newAction
                ) return RecoveryResolutionResult.Rejected("REPLACEMENT_BINDING_MISMATCH")
                val approvalVerified = try {
                    securityVerifier.verifyReplacementApproval(newApproval, incident.workspaceId, newAction)
                } catch (_: Exception) { false }
                if (!approvalVerified) return RecoveryResolutionResult.Rejected("REPLACEMENT_APPROVAL_INVALID")
                replacementActionId = newAction
                replacementApprovalId = newApproval.approvalId
            }
        }

        val record = RecoveryResolutionRecord(
            stableCommand.commandId, stableCommand.requestHash, incident.incidentRef, incident.workspaceId,
            incident.originalActionId, stableCommand.resolution, stableCommand.humanPrincipalId,
            stableCommand.reauthenticationProofRef, stableCommand.reason,
            evidenceSnapshot, stableCommand.decidedAtMonotonicNanos, incident.dispatchOutcome,
            incident.dispatchStartedRecorded, evidenceVerificationRef, replacementActionId, replacementApprovalId
        )
        val appended = try {
            decisionStore.appendIfOpen(record)
        } catch (_: Exception) {
            return RecoveryResolutionResult.CommitUnknown(stableCommand.incidentRef)
        }
        return when (appended) {
            // A matching returned record is not enough: the incident
            // projection must also have reached the terminal status this
            // resolution implies. A Store that reports success while the
            // incident is still OPEN (or in the opposite terminal state)
            // would otherwise let a second decision be appended.
            is RecoveryAppendResult.Appended -> when {
                appended.record != record ->
                    RecoveryResolutionResult.RecoveryRequired("APPENDED_RECOVERY_RECORD_MISMATCH")
                !recordMatchesIncident(appended.record) ->
                    RecoveryResolutionResult.RecoveryRequired("APPENDED_INCIDENT_STATUS_MISMATCH")
                else -> RecoveryResolutionResult.Appended(appended.record)
            }
            is RecoveryAppendResult.AlreadyApplied -> when {
                appended.record != record ->
                    RecoveryResolutionResult.RecoveryRequired("RECONCILED_RECOVERY_RECORD_MISMATCH")
                !recordMatchesIncident(appended.record) ->
                    RecoveryResolutionResult.RecoveryRequired("ALREADY_APPLIED_INCIDENT_STATUS_MISMATCH")
                else -> RecoveryResolutionResult.AlreadyApplied(appended.record)
            }
            is RecoveryAppendResult.Conflict -> RecoveryResolutionResult.Conflict(appended.reasonCode)
            is RecoveryAppendResult.Rejected -> RecoveryResolutionResult.Rejected(appended.reasonCode)
            is RecoveryAppendResult.CommitUnknown -> RecoveryResolutionResult.CommitUnknown(appended.incidentRef)
        }
    }

    /**
     * Read-only reconciliation against the full semantic command; never
     * reapplies a resolution. A Store-returned record is accepted only if it
     * exactly matches the command and the incident facts it claims to resolve.
     */
    fun reconcile(command: RecoveryResolutionCommand): RecoveryResolutionReconciliation {
        val evidenceSnapshot = try {
            Collections.unmodifiableList(ArrayList(command.evidence))
        } catch (_: Exception) {
            return RecoveryResolutionReconciliation.RecoveryRequired("INVALID_EVIDENCE_SNAPSHOT")
        }
        if (evidenceSnapshot.isEmpty()) {
            return RecoveryResolutionReconciliation.RecoveryRequired("EMPTY_EVIDENCE")
        }
        val stableCommand = command.copy(evidence = evidenceSnapshot)
        if (RecoveryResolutionHasher.hash(stableCommand) != stableCommand.requestHash) {
            return RecoveryResolutionReconciliation.Conflict("REQUEST_HASH_MISMATCH")
        }
        val result = try {
            decisionStore.reconcile(stableCommand.commandId, stableCommand.requestHash)
        } catch (_: Exception) {
            return RecoveryResolutionReconciliation.Unknown(
                "recovery-reconcile-exception:" + stableCommand.commandId.value
            )
        }
        return when (result) {
            is RecoveryAppendReconciliation.AppliedCandidate ->
                if (recordMatchesCommand(result.record, stableCommand)) {
                    RecoveryResolutionReconciliation.ConfirmedApplied(result.record)
                } else {
                    RecoveryResolutionReconciliation.RecoveryRequired("RECONCILED_RECOVERY_RECORD_MISMATCH")
                }
            is RecoveryAppendReconciliation.ConfirmedNotApplied ->
                RecoveryResolutionReconciliation.ConfirmedNotApplied(result.evidenceRef)
            is RecoveryAppendReconciliation.CommandHashConflict ->
                RecoveryResolutionReconciliation.Conflict("COMMAND_ID_HASH_MISMATCH")
            is RecoveryAppendReconciliation.RemainsUnknown ->
                RecoveryResolutionReconciliation.Unknown(result.incidentRef)
        }
    }

    /**
     * Read-only lookup by idempotency key only. The result is intentionally an
     * AppliedCandidate, never ConfirmedApplied: without the semantic command
     * this API cannot prove that the record is the decision the caller intended.
     * Use [reconcile] with the full command for semantic confirmation.
     */
    fun lookupByIdempotencyKey(
        commandId: CommandId,
        requestHash: CanonicalRequestHash
    ): RecoveryResolutionLookup {
        val result = try {
            decisionStore.reconcile(commandId, requestHash)
        } catch (_: Exception) {
            return RecoveryResolutionLookup.Unknown("recovery-reconcile-exception:" + commandId.value)
        }
        return when (result) {
            is RecoveryAppendReconciliation.AppliedCandidate ->
                if (result.record.commandId == commandId &&
                    result.record.requestHash == requestHash &&
                    recordMatchesIncident(result.record)
                ) {
                    RecoveryResolutionLookup.AppliedCandidate(result.record)
                } else {
                    RecoveryResolutionLookup.RecoveryRequired("RECONCILED_RECOVERY_RECORD_MISMATCH")
                }
            is RecoveryAppendReconciliation.ConfirmedNotApplied ->
                RecoveryResolutionLookup.ConfirmedNotApplied(result.evidenceRef)
            is RecoveryAppendReconciliation.CommandHashConflict ->
                RecoveryResolutionLookup.Conflict("COMMAND_ID_HASH_MISMATCH")
            is RecoveryAppendReconciliation.RemainsUnknown ->
                RecoveryResolutionLookup.Unknown(result.incidentRef)
        }
    }

    private fun recordMatchesCommand(
        record: RecoveryResolutionRecord,
        command: RecoveryResolutionCommand
    ): Boolean =
        record.commandId == command.commandId &&
            record.requestHash == command.requestHash &&
            record.incidentRef == command.incidentRef &&
            record.resolution == command.resolution &&
            record.ownerPrincipalId == command.humanPrincipalId &&
            record.reauthenticationProofRef == command.reauthenticationProofRef &&
            record.reason == command.reason &&
            record.evidence == command.evidence &&
            record.decidedAtMonotonicNanos == command.decidedAtMonotonicNanos &&
            record.replacementActionId == command.replacementActionId &&
            record.replacementApprovalId == command.replacementApproval?.approvalId &&
            evidenceVerificationConsistent(record) &&
            recordMatchesIncident(record)

    private fun recordMatchesIncident(record: RecoveryResolutionRecord): Boolean {
        val incident = try {
            decisionStore.loadIncident(record.incidentRef)
        } catch (_: Exception) {
            return false
        } ?: return false
        val expectedTerminalStatus = when (record.resolution) {
            RecoveryResolutionKind.CONFIRMED_NOT_EXECUTED ->
                RecoveryIncidentStatus.RESOLVED_NOT_EXECUTED
            RecoveryResolutionKind.ABANDONED_WITH_RISK_ACCEPTED ->
                RecoveryIncidentStatus.ABANDONED_WITH_RISK_ACCEPTED
        }
        return incident.incidentRef == record.incidentRef &&
            incident.workspaceId == record.workspaceId &&
            incident.originalActionId == record.originalActionId &&
            incident.dispatchOutcome == record.originalDispatchOutcome &&
            incident.dispatchStartedRecorded == record.originalDispatchStartedRecorded &&
            incident.status == expectedTerminalStatus &&
            evidenceVerificationConsistent(record)
    }

    private fun evidenceVerificationConsistent(record: RecoveryResolutionRecord): Boolean =
        when (record.resolution) {
            RecoveryResolutionKind.CONFIRMED_NOT_EXECUTED ->
                !record.evidenceVerificationRef.isNullOrBlank() &&
                    record.replacementActionId == null && record.replacementApprovalId == null
            RecoveryResolutionKind.ABANDONED_WITH_RISK_ACCEPTED ->
                record.evidenceVerificationRef == null &&
                    record.replacementActionId != null && record.replacementApprovalId != null
        }
}
