package jp.pokke.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class InMemoryTransactionalEventStoreTest {
    private val workspace = WorkspaceId("ws")
    private val run = ProcessRunId("run-1")
    private val hash = CanonicalRequestHash("a".repeat(64))

    private fun request(
        id: String,
        expected: Long = 0L,
        hashValue: CanonicalRequestHash = hash
    ) = CommandRequest(workspace, CommandId(id), hashValue, expected, WriterEpoch(1L), run)

    private fun event(id: String) = PendingEvent(
        WorkCreated(EventId(id), workId = WorkId("work-" + id)),
        EventSourceKind.HUMAN,
        "human-1"
    )

    @Test
    fun sameCommandAndHashReturnsOriginalReceiptWithoutAppendingAgain() {
        val store = InMemoryTransactionalEventStore()
        val first = assertIs<CommandExecutionResult.Committed>(store.execute(request("cmd-1"), listOf(event("e1"))))
        val retry = assertIs<CommandExecutionResult.Committed>(store.execute(request("cmd-1"), listOf(event("e1"))))
        assertEquals(first.receipt, retry.receipt)
        assertEquals(1, store.snapshot().first.size)
        assertEquals(1, store.snapshot().second.size)
    }

    @Test
    fun sameCommandWithDifferentHashConflictsWithoutMutation() {
        val store = InMemoryTransactionalEventStore()
        store.execute(request("cmd-1"), listOf(event("e1")))
        val before = store.snapshot()
        val conflict = store.execute(
            request("cmd-1", hashValue = CanonicalRequestHash("b".repeat(64))),
            listOf(event("e2"))
        )
        assertIs<CommandExecutionResult.Conflict>(conflict)
        assertEquals(
            CommandReconciliation.CommandHashConflict,
            store.reconcile(
                CommandId("cmd-1"),
                CanonicalRequestHash("b".repeat(64))
            )
        )
        assertEquals(before, store.snapshot())
    }

    @Test
    fun staleSequenceIsRejectedAndStateNeutral() {
        val store = InMemoryTransactionalEventStore()
        store.execute(request("cmd-1"), listOf(event("e1")))
        val before = store.snapshot()
        val result = store.execute(request("cmd-2", expected = 0L), listOf(event("e2")))
        assertIs<CommandExecutionResult.Rejected>(result)
        assertEquals(before, store.snapshot())
    }

    @Test
    fun commitUnknownCanBeReconciledWithoutReexecution() {
        val store = InMemoryTransactionalEventStore()
        store.loseNextCommitAcknowledgement = true
        val unknown = assertIs<CommandExecutionResult.CommitUnknown>(
            store.execute(request("cmd-1"), listOf(event("e1")))
        )
        assertEquals("commit-ack-lost:cmd-1", unknown.incidentRef)
        val reconciled = assertIs<CommandReconciliation.ConfirmedCommitted>(
            store.reconcile(CommandId("cmd-1"), hash)
        )
        val retry = assertIs<CommandExecutionResult.Committed>(
            store.execute(request("cmd-1"), listOf(event("e1")))
        )
        assertEquals(reconciled.receipt, retry.receipt)
        assertEquals(1, store.snapshot().first.size)
    }

    @Test
    fun duplicateEventIdBatchIsRejectedAtomically() {
        val store = InMemoryTransactionalEventStore()
        val result = store.execute(request("cmd-1"), listOf(event("same"), event("same")))
        assertIs<CommandExecutionResult.Rejected>(result)
        assertEquals(emptyList(), store.snapshot().first)
        assertEquals(emptyMap(), store.snapshot().second)
    }

    @Test
    fun preCommitFailuresAtEachStagingBoundaryLeaveNoPartialRowsAndCanBeRetried() {
        InMemoryStoreFailurePoint.entries.forEach { point ->
            val store = InMemoryTransactionalEventStore()
            store.failNextAt = point

            val failed = assertIs<CommandExecutionResult.Rejected>(
                store.execute(request("cmd-1"), listOf(event("e1"), event("e2")))
            )
            assertEquals("INJECTED_PRE_COMMIT_FAILURE", failed.reasonCode)
            assertEquals(emptyList(), store.snapshot().first)
            assertEquals(emptyMap(), store.snapshot().second)

            val retry = assertIs<CommandExecutionResult.Committed>(
                store.execute(request("cmd-1"), listOf(event("e1"), event("e2")))
            )
            assertEquals(1L, retry.receipt.firstSequence)
            assertEquals(2L, retry.receipt.lastSequence)
            assertEquals(2, store.snapshot().first.size)
            assertEquals(1, store.snapshot().second.size)
        }
    }

    @Test
    fun receiptSequenceRangeCoversTheEntireCommittedBatch() {
        val store = InMemoryTransactionalEventStore()
        val committed = assertIs<CommandExecutionResult.Committed>(
            store.execute(request("cmd-1"), listOf(event("e1"), event("e2"), event("e3")))
        )

        assertEquals(1L, committed.receipt.firstSequence)
        assertEquals(3L, committed.receipt.lastSequence)
        assertEquals(3, store.snapshot().first.size)
        assertEquals(1, store.snapshot().second.size)
    }
}
