package jp.pokke.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InMemoryAuthoritiesTest {
    private val workspace = WorkspaceId("workspace-1")
    private val run1 = ProcessRunId("run-1")
    private val run2 = ProcessRunId("run-2")
    private val action = ActionId("action-1")
    private val hash = CanonicalRequestHash("a".repeat(64))
    private val version = VersionId("version-1")

    private fun grant(run: ProcessRunId = run1) = ApprovalGrant(
        approvalId = ApprovalId("approval-1"),
        workspaceId = workspace,
        processRunId = run,
        actionId = action,
        requestHash = hash,
        targetVersionId = version,
        policyVersion = PolicyVersion("policy-v1"),
        principalId = MemberId("human-1"),
        nonceId = "nonce-1",
        issuedAtMonotonicNanos = 100L,
        expiresAtMonotonicNanos = 100L + ApprovalGrant.APPROVAL_TTL_NANOS
    )

    @Test
    fun writerEpochIncrementsAndFencesPreviousClaim() {
        val authority = InMemoryWriterAuthority()
        val first = authority.acquire(workspace, run1)
        authority.assertCurrent(first)
        val second = authority.acquire(workspace, run2)
        assertEquals(first.epoch.value + 1L, second.epoch.value)
        assertFailsWith<IllegalStateException> { authority.assertCurrent(first) }
        authority.assertCurrent(second)
    }

    @Test
    fun approvalIsConsumedOnlyOnceForExactBindings() {
        val authority = InMemoryApprovalAuthority()
        authority.invalidatePreviousRuns(workspace, run1)
        val approval = grant()
        assertTrue(authority.consumeForDispatch(approval, workspace, run1, action, hash, version, 101L))
        assertFalse(authority.consumeForDispatch(approval, workspace, run1, action, hash, version, 102L))
    }

    @Test
    fun approvalCannotBeUsedForDifferentActionHashOrVersion() {
        val authority = InMemoryApprovalAuthority()
        authority.invalidatePreviousRuns(workspace, run1)
        val approval = grant()
        assertFalse(authority.consumeForDispatch(approval, workspace, run1, ActionId("other"), hash, version, 101L))
        assertFalse(authority.consumeForDispatch(approval, workspace, run1, action, CanonicalRequestHash("b".repeat(64)), version, 101L))
        assertFalse(authority.consumeForDispatch(approval, workspace, run1, action, hash, VersionId("other"), 101L))
        assertTrue(authority.consumeForDispatch(approval, workspace, run1, action, hash, version, 101L))
    }

    @Test
    fun approvalFromPreviousProcessRunIsInvalidated() {
        val authority = InMemoryApprovalAuthority()
        authority.invalidatePreviousRuns(workspace, run2)
        assertFalse(authority.consumeForDispatch(grant(run1), workspace, run1, action, hash, version, 101L))
    }

    @Test
    fun approvalCannotBeUsedAtExpiryBoundary() {
        val authority = InMemoryApprovalAuthority()
        authority.invalidatePreviousRuns(workspace, run1)
        val approval = grant()
        assertFalse(authority.consumeForDispatch(approval, workspace, run1, action, hash, version, approval.expiresAtMonotonicNanos))
    }
    @Test
    fun approvalCannotCrossWorkspaceBoundary() {
        val authority = InMemoryApprovalAuthority()
        authority.invalidatePreviousRuns(workspace, run1)
        assertFalse(authority.consumeForDispatch(grant(), WorkspaceId("other-workspace"), run1, action, hash, version, 101L))
    }
}