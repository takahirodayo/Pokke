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
            CommandReceipt(CommandId("cmd-1"), requestHash, 3L, 2L, WriterEpoch(1L), processRun, "OK", CanonicalRequestHash("b".repeat(64)))
        }
    }

    @Test
    fun eventPageCarriesRawNonContiguousRowsForCoordinatorVerification() {
        val page = EventPage(
            events = listOf(
                RecordedEvent(2L, WorkCreated(EventId("event-1"), workId = WorkId("work-1")), EventSourceKind.HUMAN, "human-1"),
                RecordedEvent(4L, WorkCompleted(EventId("event-2"), workId = WorkId("work-1")), EventSourceKind.HUMAN, "human-1")
            ),
            lastSequence = 4L
        )
        assertEquals(listOf(2L, 4L), page.events.map { it.sequence })
        assertEquals(4L, page.lastSequence)
    }

    @Test
    fun eventPageStillRejectsAnInconsistentLastSequenceMarker() {
        assertFailsWith<IllegalArgumentException> {
            EventPage(
                events = listOf(
                    RecordedEvent(1L, WorkCreated(EventId("event-1"), workId = WorkId("work-1")), EventSourceKind.HUMAN, "human-1")
                ),
                lastSequence = 2L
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
    @Test
    fun canonicalRequestHashIsIndependentOfMapInsertionOrder() {
        val first = CanonicalRequestHasher.hash(
            "SubmitDeliverable", "deliverable-1",
            linkedMapOf("version" to "v2", "note" to "review", "optional" to null)
        )
        val second = CanonicalRequestHasher.hash(
            "SubmitDeliverable", "deliverable-1",
            linkedMapOf("optional" to null, "note" to "review", "version" to "v2")
        )
        assertEquals(first, second)
    }

    @Test
    fun canonicalRequestHashDistinguishesNullFromEmpty() {
        val absent = CanonicalRequestHasher.hash("Update", null, mapOf("comment" to null))
        val empty = CanonicalRequestHasher.hash("Update", null, mapOf("comment" to ""))
        assertFalse(absent == empty)
    }

    @Test
    fun canonicalRequestHashChangesWhenSemanticInputChanges() {
        val original = CanonicalRequestHasher.hash("CompleteWork", "work-1", mapOf("result" to "done"))
        val changed = CanonicalRequestHasher.hash("CompleteWork", "work-1", mapOf("result" to "blocked"))
        assertFalse(original == changed)
    }

    @Test
    fun canonicalRequestHashIsLowercaseSha256Hex() {
        val hash = CanonicalRequestHasher.hash("NoOp", null, emptyMap())
        assertTrue(hash.value.matches(Regex("[a-f0-9]{64}")))
    }

    @Test
    fun canonicalRequestHashRejectsBlankArgumentNames() {
        assertFailsWith<IllegalArgumentException> {
            CanonicalRequestHasher.hash("Update", null, mapOf(" " to "x"))
        }
    }

    @Test
    fun canonicalJsonUsesStableFieldAndKeyOrder() {
        val json = CanonicalRequestHasher.canonicalJson("Update", null, linkedMapOf("z" to "last", "a" to "first"))
        assertEquals("{\"arguments\":{\"a\":\"first\",\"z\":\"last\"},\"canonicalizationVersion\":1,\"commandType\":\"Update\",\"targetId\":null}", json)
    }

    @Test
    fun canonicalJsonEscapesControlCharactersAndQuotes() {
        val json = CanonicalRequestHasher.canonicalJson("Update", null, mapOf("text" to "a\n\"b"))
        assertTrue(json.contains("\\n"))
        assertTrue(json.contains("\\\""))
    }

    @Test
    fun canonicalJsonRejectsUnpairedSurrogates() {
        assertFailsWith<IllegalArgumentException> {
            CanonicalRequestHasher.canonicalJson("Update", null, mapOf("text" to "\uD800"))
        }
    }
    @Test
    fun canonicalRequestHashMatchesGoldenVector() {
        val hash = CanonicalRequestHasher.hash("Update", null, linkedMapOf("z" to "last", "a" to "first"))
        assertEquals("366274d4417dc8d564853f8c17438a2c0146ad4b84324252ca32bf451a68e1c5", hash.value)
    }
    @Test
    fun canonicalCommandSnapshotsMutableInputMap() {
        val args = mutableMapOf<String, String?>("status" to "done")
        val command = CanonicalCommand.create("CompleteWork", "work-1", args)
        val before = command.requestHash
        args["status"] = "blocked"
        assertEquals(before, command.requestHash)
    }

    @Test
    fun canonicalCommandBuildsStableCommandRequest() {
        val command = CanonicalCommand.create("CompleteWork", "work-1", mapOf("status" to "done"))
        val request = command.toRequest(workspace, CommandId("cmd-1"), 4L, WriterEpoch(3L), processRun)
        assertEquals(command.requestHash, request.requestHash)
        assertEquals(4L, request.expectedLastSequence)
        assertEquals(3L, request.writerEpoch.value)
    }
    @Test
    fun canonicalizationVersionTravelsWithCommandRequest() {
        val command = CanonicalCommand.create("CompleteWork", "work-1", mapOf("status" to "done"))
        val request = command.toRequest(workspace, CommandId("cmd-v1"), 0L, WriterEpoch(1L), processRun)
        assertEquals(CanonicalRequestHasher.CANONICALIZATION_VERSION, request.canonicalizationVersion)
    }
}
