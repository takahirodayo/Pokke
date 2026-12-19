package jp.pokke.core

/** Test-only in-memory authorities; they do not prove cross-process fencing or secure authentication. */
internal class InMemoryWriterAuthority : WriterAuthority {
    private val epochs = mutableMapOf<WorkspaceId, Long>()
    private val current = mutableMapOf<WorkspaceId, WriterClaim>()

    @Synchronized
    override fun acquire(workspaceId: WorkspaceId, processRunId: ProcessRunId): WriterClaim {
        val next = (epochs[workspaceId] ?: 0L) + 1L
        val claim = WriterClaim(workspaceId, processRunId, WriterEpoch(next))
        epochs[workspaceId] = next
        current[workspaceId] = claim
        return claim
    }

    @Synchronized
    override fun assertCurrent(claim: WriterClaim) {
        check(current[claim.workspaceId] == claim) { "STALE_WRITER" }
    }
}

internal class InMemoryApprovalAuthority : ApprovalAuthority {
    private val activeRuns = mutableMapOf<WorkspaceId, ProcessRunId>()
    private val consumedApprovals = mutableSetOf<ApprovalId>()
    private val consumedNonces = mutableSetOf<String>()

    @Synchronized
    override fun consumeForDispatch(
        grant: ApprovalGrant,
        expectedWorkspaceId: WorkspaceId,
        expectedProcessRunId: ProcessRunId,
        expectedActionId: ActionId,
        expectedRequestHash: CanonicalRequestHash,
        expectedTargetVersionId: VersionId,
        nowMonotonicNanos: Long
    ): Boolean {
        if (activeRuns[expectedWorkspaceId] != expectedProcessRunId) return false
        if (grant.workspaceId != expectedWorkspaceId || grant.actionId != expectedActionId) return false
        if (grant.requestHash != expectedRequestHash || grant.targetVersionId != expectedTargetVersionId) return false
        if (!grant.isUsable(expectedProcessRunId, nowMonotonicNanos)) return false
        if (grant.approvalId in consumedApprovals || grant.nonceId in consumedNonces) return false
        consumedApprovals += grant.approvalId
        consumedNonces += grant.nonceId
        return true
    }

    @Synchronized
    override fun invalidatePreviousRuns(workspaceId: WorkspaceId, activeProcessRunId: ProcessRunId) {
        activeRuns[workspaceId] = activeProcessRunId
    }
}