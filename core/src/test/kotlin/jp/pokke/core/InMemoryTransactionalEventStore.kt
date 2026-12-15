package jp.pokke.core

/** Test-only fault points before the in-memory oracle publishes its transaction. */
internal enum class InMemoryStoreFailurePoint {
    AFTER_EVENT_STAGING,
    AFTER_RECEIPT_STAGING
}

/**
 * Test oracle only. Not a production persistence provider.
 * Stages all rows off to the side and publishes them together under the monitor.
 */
internal class InMemoryTransactionalEventStore(
    private var currentEpoch: WriterEpoch = WriterEpoch(1L),
    private var activeRun: ProcessRunId = ProcessRunId("run-1")
) : TransactionalEventStore {
    private var events: List<RecordedEvent> = emptyList()
    private var receipts: Map<CommandId, CommandReceipt> = emptyMap()
    private var hashes: Map<CommandId, CanonicalRequestHash> = emptyMap()
    private var eventIds: Set<EventId> = emptySet()

    var loseNextCommitAcknowledgement: Boolean = false
    var failNextAt: InMemoryStoreFailurePoint? = null

    @Synchronized
    override fun execute(request: CommandRequest, events: List<PendingEvent>): CommandExecutionResult {
        val existing = receipts[request.commandId]
        if (existing != null) {
            return if (hashes[request.commandId] == request.requestHash) {
                CommandExecutionResult.Committed(existing)
            } else {
                CommandExecutionResult.Conflict("COMMAND_ID_HASH_MISMATCH")
            }
        }
        if (request.writerEpoch != currentEpoch || request.processRunId != activeRun) {
            return CommandExecutionResult.Rejected("STALE_WRITER")
        }
        if (request.expectedLastSequence != this.events.size.toLong()) {
            return CommandExecutionResult.Rejected("STALE_SEQUENCE")
        }
        if (events.isEmpty()) return CommandExecutionResult.Rejected("EMPTY_EVENT_BATCH")
        if (events.any { it.event.eventId in eventIds } ||
            events.map { it.event.eventId }.toSet().size != events.size
        ) {
            return CommandExecutionResult.Rejected("DUPLICATE_EVENT_ID")
        }

        val first = this.events.size.toLong() + 1L
        val recorded = events.mapIndexed { index, pending ->
            RecordedEvent(first + index, pending.event, pending.sourceKind, pending.sourceId)
        }
        val receipt = CommandReceipt(
            request.commandId,
            request.requestHash,
            first,
            first + recorded.size - 1L,
            request.writerEpoch,
            request.processRunId,
            "COMMITTED",
            EventBatchHasher.hashPending(events),
            request.canonicalizationVersion
        )

        // Transaction workspace: no observable state changes until the commit point.
        val stagedEvents = this.events + recorded
        if (failAt(InMemoryStoreFailurePoint.AFTER_EVENT_STAGING)) {
            return CommandExecutionResult.Rejected("INJECTED_PRE_COMMIT_FAILURE")
        }

        val stagedEventIds = eventIds + recorded.map { it.event.eventId }
        val stagedReceipts = receipts + (request.commandId to receipt)
        val stagedHashes = hashes + (request.commandId to request.requestHash)
        if (failAt(InMemoryStoreFailurePoint.AFTER_RECEIPT_STAGING)) {
            return CommandExecutionResult.Rejected("INJECTED_PRE_COMMIT_FAILURE")
        }

        // Atomic publication for this synchronized test oracle.
        this.events = stagedEvents
        this.eventIds = stagedEventIds
        this.receipts = stagedReceipts
        this.hashes = stagedHashes

        if (loseNextCommitAcknowledgement) {
            loseNextCommitAcknowledgement = false
            return CommandExecutionResult.CommitUnknown("commit-ack-lost:" + request.commandId.value)
        }
        return CommandExecutionResult.Committed(receipt)
    }

    @Synchronized
    override fun reconcile(
        commandId: CommandId,
        requestHash: CanonicalRequestHash
    ): CommandReconciliation {
        val receipt = receipts[commandId]
            ?: return CommandReconciliation.ConfirmedNotCommitted("test-oracle:no-receipt:" + commandId.value)
        if (hashes[commandId] != requestHash) {
            return CommandReconciliation.RemainsUnknown("test-oracle:hash-conflict:" + commandId.value)
        }
        return CommandReconciliation.ConfirmedCommitted(receipt)
    }

    @Synchronized
    override fun readEvents(afterSequence: Long, limit: Int): EventPage {
        require(afterSequence >= 0)
        require(limit > 0)
        val page = events.filter { it.sequence > afterSequence }.take(limit)
        return EventPage(page, page.lastOrNull()?.sequence ?: afterSequence)
    }

    @Synchronized
    fun snapshot(): Pair<List<RecordedEvent>, Map<CommandId, CommandReceipt>> =
        events.toList() to receipts.toMap()

    private fun failAt(point: InMemoryStoreFailurePoint): Boolean {
        if (failNextAt != point) return false
        failNextAt = null
        return true
    }
}
