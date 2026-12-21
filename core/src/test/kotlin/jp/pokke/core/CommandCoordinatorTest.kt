package jp.pokke.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class CommandCoordinatorTest {
    private val workspace = WorkspaceId("workspace-1")
    private val run = ProcessRunId("run-1")
    private val hash = CanonicalRequestHash("a".repeat(64))

    private fun request(
        commandId: String = "command-1",
        epoch: Long = 1L,
        expectedLastSequence: Long = 0L
    ) = CommandRequest(
        workspaceId = workspace,
        commandId = CommandId(commandId),
        requestHash = hash,
        expectedLastSequence = expectedLastSequence,
        writerEpoch = WriterEpoch(epoch),
        processRunId = run
    )

    private fun claim(epoch: Long = 1L, processRunId: ProcessRunId = run) =
        WriterClaim(workspace, processRunId, WriterEpoch(epoch))

    private fun events() = listOf(
        PendingEvent(
            WorkCreated(EventId("event-1"), workId = WorkId("work-1")),
            EventSourceKind.HUMAN,
            "human-1"
        )
    )

    private fun expectation(
        request: CommandRequest,
        batch: List<PendingEvent> = events()
    ): CommandBatchExpectation {
        val authority = InMemoryWriterAuthority()
        val acquired = authority.acquire(workspace, run)
        val store = StubEventStore(
            executeResult = CommandExecutionResult.CommitUnknown("capture-expectation")
        )
        val result = CommandCoordinator(authority, store).execute(request, acquired, batch)
        return assertIs<CoordinatedCommandResult.CommitUnknown>(result).expectation
    }

    private fun receipt(
        request: CommandRequest,
        commandId: CommandId = request.commandId,
        first: Long = 1L,
        last: Long = 1L,
        epoch: Long = request.writerEpoch.value,
        batchHash: CanonicalRequestHash = EventBatchHasher.hashPending(events())
    ) = CommandReceipt(
        commandId = commandId,
        requestHash = request.requestHash,
        firstSequence = first,
        lastSequence = last,
        writerEpoch = WriterEpoch(epoch),
        processRunId = request.processRunId,
        resultCode = "COMMITTED",
        eventBatchHash = batchHash,
        canonicalizationVersion = request.canonicalizationVersion
    )

    private fun eventPage(event: DomainEvent = events().single().event, sourceKind: EventSourceKind = EventSourceKind.HUMAN, sourceId: String = "human-1") =
        EventPage(listOf(RecordedEvent(1L, event, sourceKind, sourceId)), 1L)

    private class StubEventStore(
        var executeResult: CommandExecutionResult = CommandExecutionResult.Rejected("UNSET"),
        var reconciliation: CommandReconciliation = CommandReconciliation.RemainsUnknown("unknown"),
        var throwOnExecute: Boolean = false,
        var throwOnRead: Boolean = false,
        var readPage: EventPage = EventPage(emptyList(), 0L),
        var returnReadPageDirectly: Boolean = false
    ) : TransactionalEventStore {
        var executeCalls = 0
        var reconcileCalls = 0
        var readCalls = 0
        var observedEvents: List<PendingEvent> = emptyList()

        override fun execute(request: CommandRequest, events: List<PendingEvent>): CommandExecutionResult {
            executeCalls++
            observedEvents = events.toList()
            if (throwOnExecute) throw IllegalStateException("simulated ambiguous provider failure")
            return executeResult
        }

        override fun reconcile(
            commandId: CommandId,
            requestHash: CanonicalRequestHash
        ): CommandReconciliation {
            reconcileCalls++
            return reconciliation
        }

        override fun readEvents(afterSequence: Long, limit: Int): EventPage {
            readCalls++
            if (throwOnRead) throw IllegalStateException("simulated unavailable Event readback")
            if (returnReadPageDirectly) return readPage
            val page = readPage.events.filter { it.sequence > afterSequence }.take(limit)
            return EventPage(page, page.lastOrNull()?.sequence ?: afterSequence)
        }
    }

    @Test
    fun validClaimCommitsAndReceiptIsChecked() {
        val authority = InMemoryWriterAuthority()
        val acquired = authority.acquire(workspace, run)
        val store = InMemoryTransactionalEventStore()
        val coordinator = CommandCoordinator(authority, store)

        val result = coordinator.execute(request(), acquired, events())

        assertIs<CoordinatedCommandResult.Committed>(result)
        assertEquals(1, store.snapshot().first.size)
        assertEquals(1, store.snapshot().second.size)
    }
    @Test
    fun freshCommitReceiptMustMatchRequestWriterEpochAndProcessRun() {
        val req = request()
        val mismatchedReceipts = listOf(
            receipt(req).copy(writerEpoch = WriterEpoch(2L)),
            receipt(req).copy(processRunId = ProcessRunId("different-run"))
        )

        mismatchedReceipts.forEach { mismatchedReceipt ->
            val authority = InMemoryWriterAuthority()
            val acquired = authority.acquire(workspace, run)
            val store = StubEventStore(
                executeResult = CommandExecutionResult.Committed(mismatchedReceipt),
                readPage = eventPage()
            )
            val result = CommandCoordinator(authority, store).execute(req, acquired, events())
            assertEquals(
                CoordinatedCommandResult.RecoveryRequired("RECEIPT_WRITER_BINDING_MISMATCH"),
                result
            )
        }
    }


    @Test
    fun staleWriterIsRejectedBeforeStoreIsCalled() {
        val authority = InMemoryWriterAuthority()
        val stale = authority.acquire(workspace, run)
        authority.acquire(workspace, ProcessRunId("run-2"))
        val store = StubEventStore()
        val coordinator = CommandCoordinator(authority, store)

        val result = coordinator.execute(request(), stale, events())

        assertEquals(CoordinatedCommandResult.Rejected("STALE_WRITER"), result)
        assertEquals(0, store.executeCalls)
    }

    @Test
    fun claimMustMatchWorkspaceRunAndEpochInRequest() {
        val authority = InMemoryWriterAuthority()
        val acquired = authority.acquire(workspace, run)
        val store = StubEventStore()
        val coordinator = CommandCoordinator(authority, store)

        val result = coordinator.execute(request(epoch = 2L), acquired, events())

        assertEquals(CoordinatedCommandResult.Rejected("WRITER_CLAIM_MISMATCH"), result)
        assertEquals(0, store.executeCalls)
    }

    @Test
    fun emptyBatchIsRejectedBeforeStoreIsCalled() {
        val authority = InMemoryWriterAuthority()
        val acquired = authority.acquire(workspace, run)
        val store = StubEventStore()
        val coordinator = CommandCoordinator(authority, store)

        val result = coordinator.execute(request(), acquired, emptyList())

        assertEquals(CoordinatedCommandResult.Rejected("EMPTY_EVENT_BATCH"), result)
        assertEquals(0, store.executeCalls)
    }
    @Test
    fun callerCannotReplaceEventBatchDuringWriterPreflight() {
        val original = events().single()
        val replacement = PendingEvent(
            WorkCreated(EventId("event-replaced"), workId = WorkId("work-replaced")),
            EventSourceKind.HUMAN,
            "human-2"
        )
        val callerOwnedBatch = mutableListOf(original)
        val authority = object : WriterAuthority {
            override fun acquire(workspaceId: WorkspaceId, processRunId: ProcessRunId): WriterClaim =
                WriterClaim(workspaceId, processRunId, WriterEpoch(1L))

            override fun assertCurrent(claim: WriterClaim) {
                callerOwnedBatch.clear()
                callerOwnedBatch.add(replacement)
            }
        }
        val store = StubEventStore(executeResult = CommandExecutionResult.CommitUnknown("capture"))
        val result = CommandCoordinator(authority, store).execute(request(), claim(), callerOwnedBatch)
        val unknown = assertIs<CoordinatedCommandResult.CommitUnknown>(result)

        assertEquals(listOf(original), store.observedEvents)
        assertEquals(EventBatchHasher.hashPending(listOf(original)), unknown.expectation.eventBatchHash)
        assertEquals(listOf(replacement), callerOwnedBatch)
    }


    @Test
    fun mismatchedReceiptRequiresRecoveryAndIsNotReportedCommitted() {
        val authority = InMemoryWriterAuthority()
        val acquired = authority.acquire(workspace, run)
        val req = request()
        val store = StubEventStore(
            executeResult = CommandExecutionResult.Committed(
                receipt(req, commandId = CommandId("different-command"))
            )
        )
        val coordinator = CommandCoordinator(authority, store)

        val result = coordinator.execute(req, acquired, events())

        assertEquals(CoordinatedCommandResult.RecoveryRequired("RECEIPT_MISMATCH"), result)
        assertEquals(1, store.executeCalls)
    }

    @Test
    fun receiptSequenceRangeMustMatchEventBatchSize() {
        val authority = InMemoryWriterAuthority()
        val acquired = authority.acquire(workspace, run)
        val req = request()
        val store = StubEventStore(
            executeResult = CommandExecutionResult.Committed(receipt(req, first = 1L, last = 2L))
        )
        val coordinator = CommandCoordinator(authority, store)

        val result = coordinator.execute(req, acquired, events())

        assertEquals(CoordinatedCommandResult.RecoveryRequired("RECEIPT_MISMATCH"), result)
    }

    @Test
    fun storeExceptionBecomesCommitUnknownWithoutAutomaticRetry() {
        val authority = InMemoryWriterAuthority()
        val acquired = authority.acquire(workspace, run)
        val store = StubEventStore(throwOnExecute = true)
        val coordinator = CommandCoordinator(authority, store)

        val result = coordinator.execute(request(), acquired, events())

        val unknown = assertIs<CoordinatedCommandResult.CommitUnknown>(result)
        assertEquals("store-exception:command-1", unknown.reference)
        assertEquals(1, unknown.expectation.eventCount)
        assertEquals(1, store.executeCalls)
    }

    @Test
    fun unavailablePostCommitReadbackReturnsUnknownWithOriginalExpectation() {
        val req = request()
        val authority = InMemoryWriterAuthority()
        val acquired = authority.acquire(workspace, run)
        val store = StubEventStore(
            executeResult = CommandExecutionResult.Committed(receipt(req)),
            reconciliation = CommandReconciliation.ReceiptCandidate(receipt(req)),
            throwOnRead = true,
            readPage = eventPage()
        )
        val coordinator = CommandCoordinator(authority, store)

        val unknown = assertIs<CoordinatedCommandResult.CommitUnknown>(
            coordinator.execute(req, acquired, events())
        )
        assertEquals(1, unknown.expectation.eventCount)

        store.throwOnRead = false
        assertIs<CoordinatedReconciliationResult.ConfirmedCommitted>(
            coordinator.reconcile(req, unknown.expectation)
        )
        assertEquals(1, store.executeCalls)
        assertEquals(1, store.reconcileCalls)
    }

    @Test
    fun reconciliationRejectsReceiptRangeCountDifferentFromExpectation() {
        val req = request()
        val store = StubEventStore(
            reconciliation = CommandReconciliation.ReceiptCandidate(
                receipt(req, first = 1L, last = 2L)
            ),
            readPage = eventPage()
        )
        val result = CommandCoordinator(InMemoryWriterAuthority(), store)
            .reconcile(req, expectation(req))

        assertEquals(
            CoordinatedReconciliationResult.RecoveryRequired("RECONCILED_RECEIPT_MISMATCH"),
            result
        )
        assertEquals(0, store.readCalls)
    }

    @Test
    fun reconciliationAcceptsOnlyMatchingReceipt() {
        val req = request()
        val store = StubEventStore(
            reconciliation = CommandReconciliation.ReceiptCandidate(receipt(req)),
            readPage = eventPage()
        )
        val coordinator = CommandCoordinator(InMemoryWriterAuthority(), store)

        val result = coordinator.reconcile(req, expectation(req))

        assertIs<CoordinatedReconciliationResult.ConfirmedCommitted>(result)
        assertEquals(1, store.reconcileCalls)
    }
    @Test
    fun receiptCandidateAloneIsNotConfirmedWithoutMatchingPersistedEventRange() {
        val req = request()
        val store = StubEventStore(
            reconciliation = CommandReconciliation.ReceiptCandidate(receipt(req)),
            readPage = EventPage(emptyList(), 0L)
        )

        val result = CommandCoordinator(InMemoryWriterAuthority(), store).reconcile(req, expectation(req))

        assertEquals(
            CoordinatedReconciliationResult.RecoveryRequired("RECONCILED_EVENT_RANGE_MISMATCH"),
            result
        )
        assertEquals(1, store.reconcileCalls)
    }

    @Test
    fun reconciliationSurfacesCommandIdHashConflictExplicitly() {
        val req = request()
        val store = StubEventStore(reconciliation = CommandReconciliation.CommandHashConflict)
        val result = CommandCoordinator(InMemoryWriterAuthority(), store).reconcile(req, expectation(req))

        assertEquals(
            CoordinatedReconciliationResult.Conflict("COMMAND_ID_HASH_MISMATCH"),
            result
        )
    }


    @Test
    fun reconciliationAcceptsHistoricalReceiptFromDifferentWriterEpoch() {
        val req = request(epoch = 1L)
        val store = StubEventStore(
            reconciliation = CommandReconciliation.ReceiptCandidate(
                receipt(req, epoch = 2L)
            ),
            readPage = eventPage()
        )
        val coordinator = CommandCoordinator(InMemoryWriterAuthority(), store)

        val result = coordinator.reconcile(req, expectation(req))

        assertIs<CoordinatedReconciliationResult.ConfirmedCommitted>(result)
    }

    @Test
    fun receiptFirstSequenceMustFollowExpectedSequenceTail() {
        val authority = InMemoryWriterAuthority()
        val acquired = authority.acquire(workspace, run)
        val req = request(expectedLastSequence = 5L)
        val store = StubEventStore(
            executeResult = CommandExecutionResult.Committed(receipt(req, first = 1L, last = 1L)),
            readPage = eventPage()
        )
        val result = CommandCoordinator(authority, store).execute(req, acquired, events())
        assertEquals(CoordinatedCommandResult.RecoveryRequired("RECEIPT_MISMATCH"), result)
    }

    @Test
    fun committedReceiptRequiresMatchingPersistedEventPayloadAndSource() {
        val authority = InMemoryWriterAuthority()
        val acquired = authority.acquire(workspace, run)
        val req = request()
        val tampered = WorkCreated(EventId("event-1"), workId = WorkId("tampered-work"))
        val store = StubEventStore(
            executeResult = CommandExecutionResult.Committed(receipt(req)),
            readPage = eventPage(event = tampered)
        )
        val result = CommandCoordinator(authority, store).execute(req, acquired, events())
        assertEquals(CoordinatedCommandResult.RecoveryRequired("EVENT_RANGE_MISMATCH"), result)
    }

    @Test
    fun receiptAndPersistedEventsCannotAgreeOnAChangedBatch() {
        val authority = InMemoryWriterAuthority()
        val acquired = authority.acquire(workspace, run)
        val req = request()
        val changedEvent = WorkCreated(EventId("event-1"), workId = WorkId("other-work"))
        val changedBatch = listOf(PendingEvent(changedEvent, EventSourceKind.HUMAN, "human-1"))
        val store = StubEventStore(
            executeResult = CommandExecutionResult.Committed(
                receipt(req, batchHash = EventBatchHasher.hashPending(changedBatch))
            ),
            readPage = eventPage(event = changedEvent)
        )
        val result = CommandCoordinator(authority, store).execute(req, acquired, events())
        assertEquals(CoordinatedCommandResult.RecoveryRequired("RECEIPT_MISMATCH"), result)
    }

    @Test
    fun reconciliationRejectsExpectationForDifferentBatch() {
        val req = request()
        val store = StubEventStore(
            reconciliation = CommandReconciliation.ReceiptCandidate(receipt(req)),
            readPage = eventPage()
        )
        val changedBatch = listOf(PendingEvent(
            WorkCreated(EventId("event-other"), workId = WorkId("other-work")),
            EventSourceKind.HUMAN,
            "human-1"
        ))
        val result = CommandCoordinator(InMemoryWriterAuthority(), store).reconcile(
            req,
            expectation(req, changedBatch)
        )
        assertEquals(CoordinatedReconciliationResult.RecoveryRequired("RECONCILED_RECEIPT_MISMATCH"), result)
    }

    @Test
    fun reconciliationRejectsPersistedEventBatchHashMismatch() {
        val req = request()
        val tampered = WorkCreated(EventId("event-1"), workId = WorkId("tampered-work"))
        val store = StubEventStore(
            reconciliation = CommandReconciliation.ReceiptCandidate(receipt(req)),
            readPage = eventPage(event = tampered)
        )
        val result = CommandCoordinator(InMemoryWriterAuthority(), store).reconcile(req, expectation(req))
        assertEquals(CoordinatedReconciliationResult.RecoveryRequired("RECONCILED_EVENT_RANGE_MISMATCH"), result)
    }
    @Test
    fun reconciliationRejectsDuplicateAndSkippedSequencesEvenWhenBatchHashMatches() {
        val req = request()
        val recorded = listOf(
            RecordedEvent(1L, WorkCreated(EventId("event-1"), workId = WorkId("work-1")), EventSourceKind.HUMAN, "human-1"),
            RecordedEvent(1L, WorkCreated(EventId("event-2"), workId = WorkId("work-2")), EventSourceKind.HUMAN, "human-1"),
            RecordedEvent(3L, WorkCreated(EventId("event-3"), workId = WorkId("work-3")), EventSourceKind.HUMAN, "human-1")
        )
        val batchHash = EventBatchHasher.hashRecorded(recorded)
        val store = StubEventStore(
            reconciliation = CommandReconciliation.ReceiptCandidate(
                receipt(req, first = 1L, last = 3L, batchHash = batchHash)
            ),
            readPage = EventPage(recorded, 3L)
        )

        val result = CommandCoordinator(InMemoryWriterAuthority(), store)
            .reconcile(req, expectation(req, recorded.map { PendingEvent(it.event, it.sourceKind, it.sourceId) }))

        assertEquals(
            CoordinatedReconciliationResult.RecoveryRequired("RECONCILED_EVENT_RANGE_MISMATCH"),
            result
        )
    }

    @Test
    fun reconciliationAcceptsAContiguousMultiEventSequenceRange() {
        val req = request()
        val recorded = listOf(
            RecordedEvent(1L, WorkCreated(EventId("event-1"), workId = WorkId("work-1")), EventSourceKind.HUMAN, "human-1"),
            RecordedEvent(2L, WorkCreated(EventId("event-2"), workId = WorkId("work-2")), EventSourceKind.HUMAN, "human-1"),
            RecordedEvent(3L, WorkCreated(EventId("event-3"), workId = WorkId("work-3")), EventSourceKind.HUMAN, "human-1")
        )
        val batchHash = EventBatchHasher.hashRecorded(recorded)
        val store = StubEventStore(
            reconciliation = CommandReconciliation.ReceiptCandidate(
                receipt(req, first = 1L, last = 3L, batchHash = batchHash)
            ),
            readPage = EventPage(recorded, 3L)
        )

        val result = CommandCoordinator(InMemoryWriterAuthority(), store)
            .reconcile(req, expectation(req, recorded.map { PendingEvent(it.event, it.sourceKind, it.sourceId) }))

        assertIs<CoordinatedReconciliationResult.ConfirmedCommitted>(result)
    }


    @Test
    fun reconciliationRejectsReceiptWithDifferentCommandId() {
        val req = request()
        val store = StubEventStore(
            reconciliation = CommandReconciliation.ReceiptCandidate(
                receipt(req, commandId = CommandId("other"))
            )
        )
        val coordinator = CommandCoordinator(InMemoryWriterAuthority(), store)

        val result = coordinator.reconcile(req, expectation(req))

        assertEquals(
            CoordinatedReconciliationResult.RecoveryRequired("RECONCILED_RECEIPT_MISMATCH"),
            result
        )
    }

    @Test
    fun receiptAbsenceIsOnlyAnObservationAndMapsToUnknown() {
        val req = request()
        val store = StubEventStore(reconciliation = CommandReconciliation.NoReceiptCandidate)
        val result = CommandCoordinator(InMemoryWriterAuthority(), store)
            .reconcile(req, expectation(req))

        assertEquals(CoordinatedReconciliationResult.Unknown("no-receipt-candidate:command-1"), result)
        assertEquals(1, store.reconcileCalls)
        assertEquals(0, store.executeCalls)
    }

    @Test
    fun missingOriginalExpectationReturnsUnknownWithoutStoreLookup() {
        val req = request()
        val store = StubEventStore(
            reconciliation = CommandReconciliation.ReceiptCandidate(receipt(req)),
            readPage = eventPage()
        )
        val result = CommandCoordinator(InMemoryWriterAuthority(), store).reconcile(req)

        assertEquals(
            CoordinatedReconciliationResult.Unknown("original-intent-expectation-unavailable:command-1"),
            result
        )
        assertEquals(0, store.reconcileCalls)
    }

    @Test
    fun expectationFromAnotherCommandCannotConfirmReceipt() {
        val originalRequest = request(commandId = "command-original")
        val otherRequest = request(commandId = "command-other")
        val store = StubEventStore(
            reconciliation = CommandReconciliation.ReceiptCandidate(receipt(otherRequest)),
            readPage = eventPage()
        )
        val result = CommandCoordinator(InMemoryWriterAuthority(), store)
            .reconcile(otherRequest, expectation(originalRequest))

        assertEquals(
            CoordinatedReconciliationResult.RecoveryRequired("EXPECTATION_COMMAND_BINDING_MISMATCH"),
            result
        )
        assertEquals(0, store.reconcileCalls)
    }

    @Test
    fun expectationCannotBeReusedWithDifferentStableRequestBinding() {
        val original = request()
        val originalExpectation = expectation(original)
        val alteredRequests = listOf(
            original.copy(workspaceId = WorkspaceId("other-workspace")),
            original.copy(requestHash = CanonicalRequestHash("b".repeat(64))),
            original.copy(expectedLastSequence = 1L),
            original.copy(writerEpoch = WriterEpoch(2L)),
            original.copy(processRunId = ProcessRunId("other-run")),
            original.copy(canonicalizationVersion = original.canonicalizationVersion + 1)
        )

        alteredRequests.forEach { altered ->
            val store = StubEventStore(
                reconciliation = CommandReconciliation.ReceiptCandidate(receipt(altered)),
                readPage = eventPage()
            )
            val result = CommandCoordinator(InMemoryWriterAuthority(), store)
                .reconcile(altered, originalExpectation)

            assertEquals(
                CoordinatedReconciliationResult.RecoveryRequired("EXPECTATION_COMMAND_BINDING_MISMATCH"),
                result
            )
            assertEquals(0, store.reconcileCalls)
        }
    }

    @Test
    fun duplicateEventIdInSubmittedBatchIsRejectedBeforeStoreIsCalled() {
        val store = StubEventStore()
        val coordinator = CommandCoordinator(InMemoryWriterAuthority(), store)
        val duplicateBatch = listOf(
            PendingEvent(WorkCreated(EventId("event-dup"), workId = WorkId("work-1")), EventSourceKind.HUMAN, "human-1"),
            PendingEvent(WorkCompleted(EventId("event-dup"), workId = WorkId("work-1")), EventSourceKind.HUMAN, "human-1")
        )
        val result = coordinator.execute(request(), claim(), duplicateBatch)
        assertIs<CoordinatedCommandResult.Rejected>(result)
        assertEquals("DUPLICATE_EVENT_ID_IN_BATCH", result.reasonCode)
        assertEquals(0, store.executeCalls)
    }

    @Test
    fun returnedEventPageIsSnapshottedBeforeIntegrityVerification() {
        val req = request()
        val pending = events()
        val recorded = RecordedEvent(1L, pending.single().event, pending.single().sourceKind, pending.single().sourceId)
        // Arm the mutation only after EventPage construction: the
        // constructor reads events.last(), and that construction-time read
        // must not consume the one stable read the snapshot relies on.
        val changingPage = object : AbstractList<RecordedEvent>() {
            var armed = false
            private var reads = 0
            override val size: Int get() = 1
            override fun get(index: Int): RecordedEvent {
                if (!armed) return recorded
                reads++
                return if (reads == 1) recorded else recorded.copy(sequence = 99L)
            }
        }
        val readPage = EventPage(changingPage, 1L)
        changingPage.armed = true
        val store = StubEventStore(
            executeResult = CommandExecutionResult.Committed(receipt(req)),
            readPage = readPage,
            returnReadPageDirectly = true
        )
        val authority = InMemoryWriterAuthority()
        val writerClaim = authority.acquire(workspace, run)
        val coordinator = CommandCoordinator(authority, store)

        // Validation must use one stable provider snapshot, not re-read a
        // mutable transport collection across sequence and hash checks.
        assertEquals(
            CoordinatedCommandResult.Committed(receipt(req)),
            coordinator.execute(req, writerClaim, pending)
        )
    }

    @Test
    fun reconciliationRejectsDuplicateEventIdsInReturnedPage() {
        val req = request()
        val duplicatePage = listOf(
            RecordedEvent(1L, WorkCreated(EventId("event-dup"), workId = WorkId("work-1")), EventSourceKind.HUMAN, "human-1"),
            RecordedEvent(2L, WorkCompleted(EventId("event-dup"), workId = WorkId("work-1")), EventSourceKind.HUMAN, "human-1")
        )
        val validBatch = listOf(
            PendingEvent(WorkCreated(EventId("event-1"), workId = WorkId("work-1")), EventSourceKind.HUMAN, "human-1"),
            PendingEvent(WorkCompleted(EventId("event-2"), workId = WorkId("work-2")), EventSourceKind.HUMAN, "human-1")
        )
        val matchingReceipt = receipt(
            req, first = 1L, last = 2L,
            batchHash = EventBatchHasher.hashPending(validBatch)
        )
        val store = StubEventStore(
            reconciliation = CommandReconciliation.ReceiptCandidate(matchingReceipt),
            readPage = EventPage(duplicatePage, 2L)
        )
        val coordinator = CommandCoordinator(InMemoryWriterAuthority(), store)
        val result = coordinator.reconcile(req, expectation(req, validBatch))
        assertIs<CoordinatedReconciliationResult.RecoveryRequired>(result)
        assertEquals("RECONCILED_EVENT_RANGE_MISMATCH", result.reasonCode)
    }
}
