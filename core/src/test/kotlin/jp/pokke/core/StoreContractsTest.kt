package jp.pokke.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StoreContractsTest {
    private val workspace = WorkspaceId("workspace-1")
    private val processRun = ProcessRunId("run-1")
    private val action = ActionId("action-1")
    private val requestHash = CanonicalRequestHash("a".repeat(64))
    private val targetVersion = VersionId("version-1")
    private val human = MemberId("human-1")

    private fun grant(
        run: ProcessRunId = processRun,
        issued: Long = 1_000L,
        expires: Long = issued + ApprovalGrant.APPROVAL_TTL_NANOS
    ) = ApprovalGrant(
        approvalId = ApprovalId("approval-1"),
        workspaceId = workspace,
        processRunId = run,
        actionId = action,
        requestHash = requestHash,
        targetVersionId = targetVersion,
        policyVersion = PolicyVersion("policy-v1"),
        principalId = human,
        nonceId = "nonce-1",
        issuedAtMonotonicNanos = issued,
        expiresAtMonotonicNanos = expires
    )

    @Test
    fun approvalExpiresAtExactMonotonicDeadline() {
        val approval = grant()
        assertTrue(approval.isUsable(processRun, 1_000L))
        assertTrue(approval.isUsable(processRun, approval.expiresAtMonotonicNanos - 1))
        assertFalse(approval.isUsable(processRun, approval.expiresAtMonotonicNanos))
    }

    @Test
    fun approvalCannotCrossProcessRunBoundary() {
        val approval = grant()
        assertFalse(approval.isUsable(ProcessRunId("run-after-restart"), 1_001L))
    }

    @Test
    fun approvalCannotExceedFiveMinuteTtl() {
        assertFailsWith<IllegalArgumentException> {
            grant(expires = 1_000L + ApprovalGrant.APPROVAL_TTL_NANOS + 1L)
        }
    }

    @Test
    fun commandRequestRejectsNegativeExpectedSequence() {
        assertFailsWith<IllegalArgumentException> {
            CommandRequest(workspace, CommandId("cmd-1"), requestHash, -1L, WriterEpoch(1L), processRun)
        }
    }

    @Test
    fun commandReceiptRequiresNonEmptySequenceRange() {
        assertFailsWith<IllegalArgumentException> {
            CommandReceipt(CommandId("cmd-1"), requestHash, 3L, 2L, WriterEpoch(1L), processRun, "OK")
        }
    }

    @Test
    fun eventPageRequiresContiguousSequenceAndMatchingTail() {
        assertFailsWith<IllegalArgumentException> {
            EventPage(
                events = listOf(
                    RecordedEvent(2L, WorkCreated(EventId("event-1"), workId = WorkId("work-1")), EventSourceKind.HUMAN, "human-1"),
                    RecordedEvent(4L, WorkCompleted(EventId("event-2"), workId = WorkId("work-1")), EventSourceKind.HUMAN, "human-1")
                ),
                lastSequence = 4L
            )
        }
    }

    @Test
    fun validEventPageAcceptsContiguousTail() {
        val page = EventPage(
            events = listOf(
                RecordedEvent(1L, WorkCreated(EventId("event-1"), workId = WorkId("work-1")), EventSourceKind.HUMAN, "human-1"),
                RecordedEvent(2L, WorkCompleted(EventId("event-2"), workId = WorkId("work-1")), EventSourceKind.HUMAN, "human-1")
            ),
            lastSequence = 2L
        )
        assertEquals(2L, page.lastSequence)
        assertEquals(2, page.events.size)
    }

    @Test
    fun rejectedAndUnknownResultsRemainDistinctTypes() {
        assertIs<CommandExecutionResult.Rejected>(CommandExecutionResult.Rejected("INVALID"))
        assertIs<CommandExecutionResult.CommitUnknown>(CommandExecutionResult.CommitUnknown("incident-1"))
        assertEquals(300_000_000_000L, ApprovalGrant.APPROVAL_TTL_NANOS)
    }
}
