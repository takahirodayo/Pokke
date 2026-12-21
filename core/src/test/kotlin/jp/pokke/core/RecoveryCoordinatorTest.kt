package jp.pokke.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class RecoveryCoordinatorTest {
    private val workspace = WorkspaceId("workspace-1")
    private val originalAction = ActionId("action-original")
    private val human = MemberId("owner-1")
    private val incidentRef = "incident-1"

    private fun incident(
        dispatch: DispatchOutcome = DispatchOutcome.DISPATCH_UNKNOWN,
        started: Boolean = true,
        status: RecoveryIncidentStatus = RecoveryIncidentStatus.OPEN
    ) = RecoveryIncidentSnapshot(incidentRef, workspace, originalAction, dispatch, started, status)

    private fun approval(action: ActionId = ActionId("action-replacement")) = ApprovalGrant(
        ApprovalId("approval-new"), workspace, ProcessRunId("run-current"), action,
        CanonicalRequestHash("b".repeat(64)), VersionId("version-new"), PolicyVersion("policy-v1"),
        human, "nonce-new", 100L, 100L + ApprovalGrant.APPROVAL_TTL_NANOS
    )

    private fun command(
        resolution: RecoveryResolutionKind = RecoveryResolutionKind.CONFIRMED_NOT_EXECUTED,
        evidence: List<RecoveryEvidenceReference> = listOf(
            RecoveryEvidenceReference(BodyRef("evidence-1"), RecoveryEvidenceKind.EXECUTOR_ATTESTED_NOT_EXECUTED)
        ),
        action: ActionId? = null,
        grant: ApprovalGrant? = null,
        commandId: String = "recovery-command-1"
    ): RecoveryResolutionCommand {
        val unbound = RecoveryResolutionCommand(
            CommandId(commandId), CanonicalRequestHash("0".repeat(64)), incidentRef, resolution, evidence,
            "Reviewed evidence and recovery decision", human, BodyRef("reauth-proof"), 500L,
            action, grant
        )
        return unbound.copy(requestHash = RecoveryResolutionHasher.hash(unbound))
    }

    private class AllowSecurity : RecoverySecurityVerifier {
        var ownerAllowed = true
        var evidenceAllowed = true
        var replacementApprovalAllowed = true
        var ownerChecks = 0
        var evidenceChecks = 0

        override fun verifyWorkspaceOwnerHumanAndReauthenticated(
            workspaceId: WorkspaceId, principalId: MemberId, reauthenticationProofRef: BodyRef
        ): Boolean {
            ownerChecks++
            return ownerAllowed && workspaceId == WorkspaceId("workspace-1") &&
                principalId == MemberId("owner-1") && reauthenticationProofRef.value.isNotBlank()
        }

        override fun verifyNotExecutedEvidence(
            incident: RecoveryIncidentSnapshot, evidence: List<RecoveryEvidenceReference>
        ): RecoveryEvidenceVerification {
            evidenceChecks++
            return if (evidenceAllowed) RecoveryEvidenceVerification.VerifiedNotExecuted("verified:executor-query")
            else RecoveryEvidenceVerification.Insufficient("EVIDENCE_NOT_AUTHENTIC")
        }

        override fun verifyReplacementApproval(
            grant: ApprovalGrant, workspaceId: WorkspaceId, replacementActionId: ActionId
        ): Boolean = replacementApprovalAllowed &&
            grant.workspaceId == workspaceId &&
            grant.actionId == replacementActionId &&
            replacementActionId != ActionId("action-used") &&
            grant.processRunId == ProcessRunId("run-current") &&
            grant.requestHash == CanonicalRequestHash("b".repeat(64)) &&
            grant.targetVersionId == VersionId("version-new") &&
            grant.policyVersion == PolicyVersion("policy-v1") &&
            grant.principalId == MemberId("owner-1") &&
            grant.nonceId.isNotBlank() &&
            grant.isUsable(ProcessRunId("run-current"), 500L)
    }

    private class InMemoryRecoveryDecisionStore(initial: RecoveryIncidentSnapshot) : RecoveryDecisionStore {
        private var incident = initial
        private val byCommand = mutableMapOf<CommandId, RecoveryResolutionRecord>()
        private val hashes = mutableMapOf<CommandId, CanonicalRequestHash>()
        var failBeforeCommit = false
        var mutateDispatchFactsBeforeAppend = false
        var tamperReturnedRecord = false
        var throwOnAppend = false
        var loseNextAcknowledgement = false
        var appendCalls = 0
        var reconcileCalls = 0
        var forceUnknownReconciliation = false
        var tamperReconcileReason = false
        var tamperReconcileWorkspace = false
        var tamperIncidentStatus: RecoveryIncidentStatus? = null
        // Fault injection: append reports success but leaves the incident
        // in this (wrong) status instead of the resolution's terminal one.
        var incidentStatusAfterAppend: RecoveryIncidentStatus? = null
        // Fault injection: a concurrent writer applied the same record
        // between reconciliation and append, so appendIfOpen returns
        // AlreadyApplied on the first resolve() call.
        var forceAlreadyAppliedOnAppend = false

        override fun loadIncident(incidentRef: String): RecoveryIncidentSnapshot? =
            incident.takeIf { it.incidentRef == incidentRef }?.let { snapshot ->
                tamperIncidentStatus?.let { snapshot.copy(status = it) } ?: snapshot
            }

        private fun returnedRecord(record: RecoveryResolutionRecord): RecoveryResolutionRecord {
            if (!tamperReturnedRecord) return record
            tamperReturnedRecord = false
            return record.copy(reason = "store-returned-tampered-reason")
        }

        override fun appendIfOpen(record: RecoveryResolutionRecord): RecoveryAppendResult {
            appendCalls++
            if (mutateDispatchFactsBeforeAppend) {
                mutateDispatchFactsBeforeAppend = false
                incident = incident.copy(dispatchOutcome = DispatchOutcome.CONFIRMED_RESULT)
            }
            if (throwOnAppend) {
                throwOnAppend = false
                throw IllegalStateException("simulated ambiguous append failure")
            }
            if (forceAlreadyAppliedOnAppend) {
                forceAlreadyAppliedOnAppend = false
                byCommand[record.commandId] = record
                hashes[record.commandId] = record.requestHash
                incident = incident.copy(
                    status = incidentStatusAfterAppend ?: when (record.resolution) {
                        RecoveryResolutionKind.CONFIRMED_NOT_EXECUTED ->
                            RecoveryIncidentStatus.RESOLVED_NOT_EXECUTED
                        RecoveryResolutionKind.ABANDONED_WITH_RISK_ACCEPTED ->
                            RecoveryIncidentStatus.ABANDONED_WITH_RISK_ACCEPTED
                    }
                )
                return RecoveryAppendResult.AlreadyApplied(returnedRecord(record))
            }
            val existing = byCommand[record.commandId]
            if (existing != null) return if (hashes[record.commandId] == record.requestHash) {
                RecoveryAppendResult.AlreadyApplied(returnedRecord(existing))
            } else RecoveryAppendResult.Conflict("COMMAND_ID_HASH_MISMATCH")
            if (incident.incidentRef != record.incidentRef ||
                incident.workspaceId != record.workspaceId ||
                incident.originalActionId != record.originalActionId
            ) return RecoveryAppendResult.Rejected("INCIDENT_BINDING_MISMATCH")
            if (incident.dispatchOutcome != record.originalDispatchOutcome ||
                incident.dispatchStartedRecorded != record.originalDispatchStartedRecorded
            ) return RecoveryAppendResult.Rejected("INCIDENT_DISPATCH_SNAPSHOT_MISMATCH")
            if (incident.status != RecoveryIncidentStatus.OPEN) {
                return RecoveryAppendResult.Conflict("INCIDENT_ALREADY_RESOLVED")
            }
            if (failBeforeCommit) {
                failBeforeCommit = false
                return RecoveryAppendResult.Rejected("INJECTED_PRE_COMMIT_FAILURE")
            }
            val nextStatus = when (record.resolution) {
                RecoveryResolutionKind.CONFIRMED_NOT_EXECUTED -> RecoveryIncidentStatus.RESOLVED_NOT_EXECUTED
                RecoveryResolutionKind.ABANDONED_WITH_RISK_ACCEPTED -> RecoveryIncidentStatus.ABANDONED_WITH_RISK_ACCEPTED
            }
            byCommand[record.commandId] = record
            hashes[record.commandId] = record.requestHash
            incident = incident.copy(status = incidentStatusAfterAppend ?: nextStatus)
            if (loseNextAcknowledgement) {
                loseNextAcknowledgement = false
                return RecoveryAppendResult.CommitUnknown("recovery-ack-lost:" + record.commandId.value)
            }
            return RecoveryAppendResult.Appended(returnedRecord(record))
        }

        override fun reconcile(
            commandId: CommandId, requestHash: CanonicalRequestHash
        ): RecoveryAppendReconciliation {
            reconcileCalls++
            if (forceUnknownReconciliation) return RecoveryAppendReconciliation.RemainsUnknown("test-oracle:recovery-unknown")
            val record = byCommand[commandId] ?: return RecoveryAppendReconciliation.ConfirmedNotApplied(
                "test-oracle:no-record:" + commandId.value
            )
            if (hashes[commandId] != requestHash) return RecoveryAppendReconciliation.CommandHashConflict
            var returned = record
            if (tamperReconcileReason) returned = returned.copy(reason = "tampered-reconcile-reason")
            if (tamperReconcileWorkspace) returned = returned.copy(workspaceId = WorkspaceId("workspace-other"))
            return RecoveryAppendReconciliation.AppliedCandidate(returned)
        }

        fun snapshot() = incident
        fun records() = byCommand.values.toList()
    }

    private fun coordinator(
        initial: RecoveryIncidentSnapshot = incident(),
        security: AllowSecurity = AllowSecurity()
    ): Triple<RecoveryCoordinator, InMemoryRecoveryDecisionStore, AllowSecurity> {
        val store = InMemoryRecoveryDecisionStore(initial)
        return Triple(RecoveryCoordinator(store, security), store, security)
    }

    @Test fun dispatchUnknownEligibilityUsesTheImmutableEvidenceSnapshot() {
        val (coordinator, store, security) = coordinator()
        val weak = RecoveryEvidenceReference(BodyRef("weak"), RecoveryEvidenceKind.TIMEOUT)
        val eligible = RecoveryEvidenceReference(
            BodyRef("executor-attestation"),
            RecoveryEvidenceKind.EXECUTOR_ATTESTED_NOT_EXECUTED
        )
        var reads = 0
        val changingEvidence = object : AbstractList<RecoveryEvidenceReference>() {
            override val size: Int get() = 1
            override fun get(index: Int): RecoveryEvidenceReference {
                require(index == 0)
                reads++
                return if (reads <= 2) weak else eligible
            }
        }

        val result = coordinator.resolve(command(evidence = changingEvidence))

        assertEquals(
            RecoveryResolutionResult.Rejected("INSUFFICIENT_NOT_EXECUTED_EVIDENCE"),
            result
        )
        assertEquals(0, security.evidenceChecks)
        assertEquals(0, store.appendCalls)
        assertEquals(RecoveryIncidentStatus.OPEN, store.snapshot().status)
    }

    @Test fun evidenceMutationBetweenHashCreationAndResolveIsRejected() {
        val weak = RecoveryEvidenceReference(BodyRef("weak"), RecoveryEvidenceKind.TIMEOUT)
        val eligible = RecoveryEvidenceReference(
            BodyRef("executor-attestation"),
            RecoveryEvidenceKind.EXECUTOR_ATTESTED_NOT_EXECUTED
        )
        var reads = 0
        val changingEvidence = object : AbstractList<RecoveryEvidenceReference>() {
            override val size: Int get() = 1
            override fun get(index: Int): RecoveryEvidenceReference {
                require(index == 0)
                reads++
                return if (reads == 1) weak else eligible
            }
        }
        val request = command(evidence = changingEvidence)
        val (coordinator, store, security) = coordinator()

        assertEquals(
            RecoveryResolutionResult.Conflict("REQUEST_HASH_MISMATCH"),
            coordinator.resolve(request)
        )
        assertEquals(0, store.reconcileCalls)
        assertEquals(0, store.appendCalls)
        assertEquals(0, security.ownerChecks)
    }

    @Test fun executorAttestationCanResolveDispatchUnknown() {
        val (coordinator, store) = coordinator()
        val result = assertIs<RecoveryResolutionResult.Appended>(coordinator.resolve(command()))
        assertEquals(BodyRef("reauth-proof"), result.record.reauthenticationProofRef)
        assertEquals(RecoveryIncidentStatus.RESOLVED_NOT_EXECUTED, store.snapshot().status)
        assertEquals(DispatchOutcome.DISPATCH_UNKNOWN, result.record.originalDispatchOutcome)
        assertEquals(true, result.record.originalDispatchStartedRecorded)
        assertEquals("verified:executor-query", result.record.evidenceVerificationRef)
    }

    @Test fun preDispatchProofWorksOnlyBeforeDispatchStarted() {
        val (coordinator, store) = coordinator(incident(DispatchOutcome.NOT_STARTED, false))
        val evidence = listOf(RecoveryEvidenceReference(BodyRef("boundary"), RecoveryEvidenceKind.PRE_DISPATCH_INVOKE_IMPOSSIBLE))
        val result = assertIs<RecoveryResolutionResult.Appended>(coordinator.resolve(command(evidence = evidence)))
        assertEquals(false, result.record.originalDispatchStartedRecorded)
        assertEquals(RecoveryIncidentStatus.RESOLVED_NOT_EXECUTED, store.snapshot().status)
    }

    @Test fun timeoutAloneCannotProveNotExecuted() = weakEvidenceRejected(RecoveryEvidenceKind.TIMEOUT)
    @Test fun processExitAloneCannotProveNotExecuted() = weakEvidenceRejected(RecoveryEvidenceKind.PROCESS_EXIT)
    @Test fun cancellationAloneCannotProveNotExecuted() = weakEvidenceRejected(RecoveryEvidenceKind.CANCELLATION)
    @Test fun logGapAloneCannotProveNotExecuted() = weakEvidenceRejected(RecoveryEvidenceKind.LOG_GAP)
    @Test fun userRecollectionAloneCannotProveNotExecuted() = weakEvidenceRejected(RecoveryEvidenceKind.USER_RECOLLECTION)

    private fun weakEvidenceRejected(kind: RecoveryEvidenceKind) {
        val (coordinator, store, security) = coordinator()
        val result = coordinator.resolve(command(evidence = listOf(RecoveryEvidenceReference(BodyRef("weak"), kind))))
        assertEquals(RecoveryResolutionResult.Rejected("INSUFFICIENT_NOT_EXECUTED_EVIDENCE"), result)
        assertEquals(0, security.evidenceChecks)
        assertEquals(0, store.appendCalls)
        assertEquals(RecoveryIncidentStatus.OPEN, store.snapshot().status)
    }

    @Test fun executorEvidenceMustPassAuthenticityVerifier() {
        val security = AllowSecurity().apply { evidenceAllowed = false }
        val (coordinator, store) = coordinator(security = security)
        assertEquals(RecoveryResolutionResult.Rejected("EVIDENCE_NOT_AUTHENTIC"), coordinator.resolve(command()))
        assertEquals(RecoveryIncidentStatus.OPEN, store.snapshot().status)
    }

    @Test fun contradictoryDispatchStartedFactsFailClosed() {
        val (coordinator, store) = coordinator(incident(DispatchOutcome.NOT_STARTED, true))
        val evidence = listOf(RecoveryEvidenceReference(BodyRef("boundary"), RecoveryEvidenceKind.PRE_DISPATCH_INVOKE_IMPOSSIBLE))
        assertEquals(RecoveryResolutionResult.Rejected("INSUFFICIENT_NOT_EXECUTED_EVIDENCE"), coordinator.resolve(command(evidence = evidence)))
        assertEquals(RecoveryIncidentStatus.OPEN, store.snapshot().status)
    }

    @Test fun notStartedWithoutBoundaryProofCannotBeResolved() {
        val (coordinator, store) = coordinator(incident(DispatchOutcome.NOT_STARTED, false))
        assertEquals(
            RecoveryResolutionResult.Rejected("INSUFFICIENT_NOT_EXECUTED_EVIDENCE"),
            coordinator.resolve(command())
        )
        assertEquals(RecoveryIncidentStatus.OPEN, store.snapshot().status)
    }

    @Test fun dispatchUnknownWithoutRecordedStartCannotUseExecutorQueryShortcut() {
        val (coordinator, store) = coordinator(incident(DispatchOutcome.DISPATCH_UNKNOWN, false))
        assertEquals(RecoveryResolutionResult.Rejected("INSUFFICIENT_NOT_EXECUTED_EVIDENCE"), coordinator.resolve(command()))
        assertEquals(RecoveryIncidentStatus.OPEN, store.snapshot().status)
    }

    @Test fun ownerReauthenticationIsMandatory() {
        val security = AllowSecurity().apply { ownerAllowed = false }
        val (coordinator, store) = coordinator(security = security)
        assertEquals(RecoveryResolutionResult.Rejected("OWNER_REAUTH_REQUIRED"), coordinator.resolve(command()))
        assertEquals(0, store.appendCalls)
        assertEquals(RecoveryIncidentStatus.OPEN, store.snapshot().status)
    }

    @Test fun riskAcceptanceRequiresRecordedDispatchStart() {
        val (coordinator, store) = coordinator(incident(DispatchOutcome.DISPATCH_UNKNOWN, false))
        val newAction = ActionId("action-new")
        val result = coordinator.resolve(command(
            resolution = RecoveryResolutionKind.ABANDONED_WITH_RISK_ACCEPTED,
            action = newAction,
            grant = approval(newAction),
            evidence = listOf(RecoveryEvidenceReference(BodyRef("risk-context"), RecoveryEvidenceKind.OTHER))
        ))

        assertEquals(
            RecoveryResolutionResult.Rejected("RISK_ACCEPTANCE_REQUIRES_DISPATCH_UNKNOWN"),
            result
        )
        assertEquals(0, store.appendCalls)
        assertEquals(RecoveryIncidentStatus.OPEN, store.snapshot().status)
    }

    @Test fun riskAcceptanceRequiresNewActionAndApprovalAndPreservesUnknown() {
        val (coordinator, store) = coordinator()
        val newAction = ActionId("action-new")
        val result = assertIs<RecoveryResolutionResult.Appended>(coordinator.resolve(command(
            resolution = RecoveryResolutionKind.ABANDONED_WITH_RISK_ACCEPTED,
            action = newAction,
            grant = approval(newAction),
            evidence = listOf(RecoveryEvidenceReference(BodyRef("risk-context"), RecoveryEvidenceKind.OTHER))
        )))
        assertEquals(RecoveryIncidentStatus.ABANDONED_WITH_RISK_ACCEPTED, store.snapshot().status)
        assertEquals(DispatchOutcome.DISPATCH_UNKNOWN, result.record.originalDispatchOutcome)
        assertEquals(newAction, result.record.replacementActionId)
        assertEquals(ApprovalId("approval-new"), result.record.replacementApprovalId)
    }

    @Test fun riskAcceptanceCannotReuseOriginalAction() {
        val (coordinator, store) = coordinator()
        assertEquals(RecoveryResolutionResult.Rejected("REPLACEMENT_BINDING_MISMATCH"), coordinator.resolve(command(
            resolution = RecoveryResolutionKind.ABANDONED_WITH_RISK_ACCEPTED,
            action = originalAction,
            grant = approval(originalAction)
        )))
        assertEquals(RecoveryIncidentStatus.OPEN, store.snapshot().status)
    }
    @Test fun riskAcceptanceCannotReuseAnExistingReplacementActionId() {
        val (coordinator, store) = coordinator()
        val existingAction = ActionId("action-used")
        assertEquals(
            RecoveryResolutionResult.Rejected("REPLACEMENT_APPROVAL_INVALID"),
            coordinator.resolve(command(
                resolution = RecoveryResolutionKind.ABANDONED_WITH_RISK_ACCEPTED,
                action = existingAction,
                grant = approval(existingAction)
            ))
        )
        assertEquals(RecoveryIncidentStatus.OPEN, store.snapshot().status)
        assertTrue(store.records().isEmpty())
    }


    @Test fun riskAcceptanceRequiresVerifiedFreshApproval() {
        val security = AllowSecurity().apply { replacementApprovalAllowed = false }
        val (coordinator, store) = coordinator(security = security)
        val newAction = ActionId("action-new")
        assertEquals(RecoveryResolutionResult.Rejected("REPLACEMENT_APPROVAL_INVALID"), coordinator.resolve(command(
            resolution = RecoveryResolutionKind.ABANDONED_WITH_RISK_ACCEPTED,
            action = newAction, grant = approval(newAction)
        )))
        assertEquals(RecoveryIncidentStatus.OPEN, store.snapshot().status)
    }
    @Test fun replacementApprovalMustMatchEveryBoundContextAndBeUnexpired() {
        val newAction = ActionId("action-new")
        val valid = approval(newAction)
        val invalidGrants = listOf(
            valid.copy(processRunId = ProcessRunId("run-old")),
            valid.copy(requestHash = CanonicalRequestHash("c".repeat(64))),
            valid.copy(targetVersionId = VersionId("version-old")),
            valid.copy(policyVersion = PolicyVersion("policy-old")),
            valid.copy(principalId = MemberId("other-human")),
            valid.copy(expiresAtMonotonicNanos = 500L)
        )

        invalidGrants.forEach { invalidGrant ->
            val (coordinator, store) = coordinator()
            assertEquals(
                RecoveryResolutionResult.Rejected("REPLACEMENT_APPROVAL_INVALID"),
                coordinator.resolve(command(
                    resolution = RecoveryResolutionKind.ABANDONED_WITH_RISK_ACCEPTED,
                    action = newAction,
                    grant = invalidGrant
                ))
            )
            assertEquals(RecoveryIncidentStatus.OPEN, store.snapshot().status)
            assertTrue(store.records().isEmpty())
        }
    }


    @Test fun terminalIncidentCannotBeResolvedAgain() {
        val (coordinator, store) = coordinator(initial = incident(status = RecoveryIncidentStatus.RESOLVED_NOT_EXECUTED))
        assertEquals(RecoveryResolutionResult.Conflict("INCIDENT_ALREADY_RESOLVED"), coordinator.resolve(command()))
        assertEquals(0, store.appendCalls)
    }

    @Test fun sameCommandAndHashIsIdempotent() {
        val (coordinator, store) = coordinator()
        assertIs<RecoveryResolutionResult.Appended>(coordinator.resolve(command()))
        assertIs<RecoveryResolutionResult.AlreadyApplied>(coordinator.resolve(command()))
        assertEquals(1, store.records().size)
        assertEquals(1, store.appendCalls)
    }

    @Test fun recoveryRequestHashBindsAllSemanticInputs() {
        val original = command()
        val changedReason = original.copy(reason = "different reason")
        val changedEvidence = original.copy(
            evidence = listOf(RecoveryEvidenceReference(BodyRef("other-evidence"), RecoveryEvidenceKind.EXECUTOR_ATTESTED_NOT_EXECUTED))
        )
        val changedResolution = original.copy(resolution = RecoveryResolutionKind.ABANDONED_WITH_RISK_ACCEPTED)
        val riskAccepted = command(
            resolution = RecoveryResolutionKind.ABANDONED_WITH_RISK_ACCEPTED,
            action = ActionId("action-new"),
            grant = approval(ActionId("action-new"))
        )
        val changedApproval = riskAccepted.copy(
            replacementApproval = riskAccepted.replacementApproval!!.copy(nonceId = "different-nonce")
        )
        assertNotEquals(RecoveryResolutionHasher.hash(original), RecoveryResolutionHasher.hash(changedReason))
        assertNotEquals(RecoveryResolutionHasher.hash(original), RecoveryResolutionHasher.hash(changedEvidence))
        assertNotEquals(RecoveryResolutionHasher.hash(original), RecoveryResolutionHasher.hash(changedResolution))
        assertNotEquals(RecoveryResolutionHasher.hash(riskAccepted), RecoveryResolutionHasher.hash(changedApproval))
    }

    @Test fun mismatchedRecoveryRequestHashIsRejectedBeforeStoreOrVerifierCalls() {
        val (coordinator, store, security) = coordinator()
        val changed = command().copy(reason = "tampered reason")
        assertEquals(RecoveryResolutionResult.Conflict("REQUEST_HASH_MISMATCH"), coordinator.resolve(changed))
        assertEquals(0, store.reconcileCalls)
        assertEquals(0, store.appendCalls)
        assertEquals(0, security.ownerChecks)
    }

    @Test fun sameCommandDifferentHashConflicts() {
        val (coordinator, store) = coordinator()
        val original = command()
        coordinator.resolve(original)
        val changedUnbound = original.copy(reason = "different but internally canonical request")
        val changed = changedUnbound.copy(requestHash = RecoveryResolutionHasher.hash(changedUnbound))
        assertEquals(RecoveryResolutionResult.Conflict("COMMAND_ID_HASH_MISMATCH"), coordinator.resolve(changed))
        assertEquals(2, store.reconcileCalls)
        assertEquals(1, store.appendCalls)
        assertEquals(1, store.records().size)
    }

    @Test fun confirmedResultCannotBeRewrittenAsNotExecuted() {
        val (coordinator, store) = coordinator(incident(DispatchOutcome.CONFIRMED_RESULT, true))
        assertEquals(
            RecoveryResolutionResult.Rejected("INSUFFICIENT_NOT_EXECUTED_EVIDENCE"),
            coordinator.resolve(command())
        )
        assertEquals(RecoveryIncidentStatus.OPEN, store.snapshot().status)
    }

    @Test fun retryAfterAcknowledgementLossReturnsExistingDecisionWithoutAppend() {
        val (coordinator, store) = coordinator()
        store.loseNextAcknowledgement = true
        assertIs<RecoveryResolutionResult.CommitUnknown>(coordinator.resolve(command()))
        assertIs<RecoveryResolutionResult.AlreadyApplied>(coordinator.resolve(command()))
        assertEquals(1, store.appendCalls)
        assertEquals(1, store.records().size)
    }

    @Test fun unresolvedCommandReconciliationBlocksAppend() {
        val (coordinator, store) = coordinator()
        store.forceUnknownReconciliation = true
        assertIs<RecoveryResolutionResult.CommitUnknown>(coordinator.resolve(command()))
        assertEquals(0, store.appendCalls)
        assertEquals(RecoveryIncidentStatus.OPEN, store.snapshot().status)
    }

    @Test fun persistedEvidenceListIsImmutable() {
        val (coordinator, _) = coordinator()
        val result = assertIs<RecoveryResolutionResult.Appended>(coordinator.resolve(command()))
        assertFailsWith<UnsupportedOperationException> {
            (result.record.evidence as MutableList).clear()
        }
    }

    @Test fun acknowledgementLossIsReconciledWithoutReapplying() {
        val (coordinator, store) = coordinator()
        store.loseNextAcknowledgement = true
        assertIs<RecoveryResolutionResult.CommitUnknown>(coordinator.resolve(command()))
        assertIs<RecoveryResolutionLookup.AppliedCandidate>(
            coordinator.lookupByIdempotencyKey(CommandId("recovery-command-1"), command().requestHash)
        )
        assertEquals(1, store.records().size)
        assertEquals(RecoveryIncidentStatus.RESOLVED_NOT_EXECUTED, store.snapshot().status)
    }

    @Test fun appendExceptionReturnsCommitUnknownWithTheActualIncidentReference() {
        val (coordinator, store) = coordinator()
        store.throwOnAppend = true
        val result = assertIs<RecoveryResolutionResult.CommitUnknown>(coordinator.resolve(command()))
        assertEquals(incidentRef, result.incidentRef)
        assertEquals(RecoveryIncidentStatus.OPEN, store.snapshot().status)
        assertTrue(store.records().isEmpty())
        assertEquals(1, store.appendCalls)
    }


    @Test fun appendRejectsWhenDispatchFactsChangeAfterVerificationSnapshot() {
        val (coordinator, store) = coordinator()
        store.mutateDispatchFactsBeforeAppend = true

        assertEquals(
            RecoveryResolutionResult.Rejected("INCIDENT_DISPATCH_SNAPSHOT_MISMATCH"),
            coordinator.resolve(command())
        )
        assertEquals(RecoveryIncidentStatus.OPEN, store.snapshot().status)
        assertTrue(store.records().isEmpty())
    }
    @Test fun storeReturnedRecoveryRecordMustMatchTheRequestedDecision() {
        val (coordinator, store) = coordinator()
        store.tamperReturnedRecord = true

        assertEquals(
            RecoveryResolutionResult.RecoveryRequired("APPENDED_RECOVERY_RECORD_MISMATCH"),
            coordinator.resolve(command())
        )
        assertEquals(1, store.records().size)
        assertEquals("Reviewed evidence and recovery decision", store.records().single().reason)
        assertEquals(RecoveryIncidentStatus.RESOLVED_NOT_EXECUTED, store.snapshot().status)
    }

    @Test fun preCommitFailureLeavesIncidentOpenAndNoDecision() {
        val (coordinator, store) = coordinator()
        store.failBeforeCommit = true
        assertEquals(RecoveryResolutionResult.Rejected("INJECTED_PRE_COMMIT_FAILURE"), coordinator.resolve(command()))
        assertEquals(RecoveryIncidentStatus.OPEN, store.snapshot().status)
        assertTrue(store.records().isEmpty())
    }

    @Test fun resolveInitialConfirmedAppliedMustMatchCommandSemantically() {
        val (coordinator, store, _) = coordinator()
        val cmd = command()
        assertIs<RecoveryResolutionResult.Appended>(coordinator.resolve(cmd))
        val appends = store.appendCalls
        store.tamperReconcileReason = true
        val result = coordinator.resolve(cmd)
        assertIs<RecoveryResolutionResult.RecoveryRequired>(result)
        assertEquals("RECONCILED_RECOVERY_RECORD_MISMATCH", result.reasonCode)
        assertEquals(appends, store.appendCalls)
    }

    @Test fun reconcileWithCommandValidatesReturnedRecord() {
        val (coordinator, store, _) = coordinator()
        val cmd = command()
        assertIs<RecoveryResolutionResult.Appended>(coordinator.resolve(cmd))
        // Positive control: untampered record reconciles.
        assertIs<RecoveryResolutionReconciliation.ConfirmedApplied>(coordinator.reconcile(cmd))
        store.tamperReconcileReason = true
        val result = coordinator.reconcile(cmd)
        assertIs<RecoveryResolutionReconciliation.RecoveryRequired>(result)
        assertEquals("RECONCILED_RECOVERY_RECORD_MISMATCH", result.reasonCode)
    }

    @Test fun reconciliationRejectsOpenOrOppositeTerminalIncidentStatus() {
        val (coordinator, store) = coordinator()
        val cmd = command()
        assertIs<RecoveryResolutionResult.Appended>(coordinator.resolve(cmd))

        // A committed resolution record is not sufficient if the incident
        // projection is still OPEN.
        store.tamperIncidentStatus = RecoveryIncidentStatus.OPEN
        assertIs<RecoveryResolutionReconciliation.RecoveryRequired>(coordinator.reconcile(cmd))
        assertIs<RecoveryResolutionResult.RecoveryRequired>(coordinator.resolve(cmd))

        // Nor may a different terminal resolution be accepted as this record.
        store.tamperIncidentStatus = RecoveryIncidentStatus.ABANDONED_WITH_RISK_ACCEPTED
        assertIs<RecoveryResolutionLookup.RecoveryRequired>(
            coordinator.lookupByIdempotencyKey(cmd.commandId, cmd.requestHash)
        )
    }

    @Test fun lookupByIdempotencyKeyReturnsCandidateAndValidatesIncidentBinding() {
        val (coordinator, store, _) = coordinator()
        val cmd = command()
        assertIs<RecoveryResolutionResult.Appended>(coordinator.resolve(cmd))
        assertIs<RecoveryResolutionLookup.AppliedCandidate>(
            coordinator.lookupByIdempotencyKey(cmd.commandId, cmd.requestHash)
        )
        store.tamperReconcileWorkspace = true
        val result = coordinator.lookupByIdempotencyKey(cmd.commandId, cmd.requestHash)
        assertIs<RecoveryResolutionLookup.RecoveryRequired>(result)
        assertEquals("RECONCILED_RECOVERY_RECORD_MISMATCH", result.reasonCode)
    }

    @Test fun appendedResultRequiresMatchingIncidentTerminalStatus() {
        // Negative controls: the Store returns Appended(record) while the
        // incident is still OPEN, or in the opposite terminal state.
        // Neither may be reported as success.
        for (wrongStatus in listOf(
            RecoveryIncidentStatus.OPEN,
            RecoveryIncidentStatus.ABANDONED_WITH_RISK_ACCEPTED
        )) {
            val (coordinator, store) = coordinator()
            store.incidentStatusAfterAppend = wrongStatus
            assertEquals(
                RecoveryResolutionResult.RecoveryRequired("APPENDED_INCIDENT_STATUS_MISMATCH"),
                coordinator.resolve(command()),
                "status after append: $wrongStatus"
            )
        }
        // Positive control: correct terminal status still succeeds.
        val (coordinator, _) = coordinator()
        assertIs<RecoveryResolutionResult.Appended>(coordinator.resolve(command()))
    }

    @Test fun alreadyAppliedResultRequiresMatchingIncidentTerminalStatus() {
        for (wrongStatus in listOf(
            RecoveryIncidentStatus.OPEN,
            RecoveryIncidentStatus.ABANDONED_WITH_RISK_ACCEPTED
        )) {
            val (coordinator, store) = coordinator()
            store.forceAlreadyAppliedOnAppend = true
            store.incidentStatusAfterAppend = wrongStatus
            assertEquals(
                RecoveryResolutionResult.RecoveryRequired("ALREADY_APPLIED_INCIDENT_STATUS_MISMATCH"),
                coordinator.resolve(command()),
                "status after append: $wrongStatus"
            )
        }
        // Positive control: AlreadyApplied with the correct terminal
        // status is still accepted.
        val (coordinator, store) = coordinator()
        store.forceAlreadyAppliedOnAppend = true
        assertIs<RecoveryResolutionResult.AlreadyApplied>(coordinator.resolve(command()))
    }
}
