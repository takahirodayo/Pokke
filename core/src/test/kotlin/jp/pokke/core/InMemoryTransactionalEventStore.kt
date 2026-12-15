package jp.pokke.core

/**
 * Test oracle only. Not a production persistence provider.
 * Models observable command semantics without claiming SQLite durability.
 */
internal class InMemoryTransactionalEventStore(
    private var currentEpoch: WriterEpoch = WriterEpoch(1L),
    private var activeRun: ProcessRunId = ProcessRunId("run-1")
) : TransactionalEventStore {
    private val events = mutableListOf<RecordedEvent>()
    private val receipts = linkedMapOf<CommandId, CommandReceipt>()
    private val hashes = linkedMapOf<CommandId, CanonicalRequestHash>()
    private val eventIds = mutableSetOf<EventId>()
    var loseNextCommitAcknowledgement: Boolean = false

    @Synchronized
    override fun execute(request: CommandRequest, events: List<PendingEvent>): CommandExecutionResult {
        val existing = receipts[request.commandId]
        if (existing != null) {
            return if (hashes[request.commandId] == request.requestHash) CommandExecutionResult.Committed(existing)
            else CommandExecutionResult.Conflict("COMMAND_ID_HASH_MISMATCH")
        }
        if (request.writerEpoch != currentEpoch || request.processRunId != activeRun) return CommandExecutionResult.Rejected("STALE_WRITER")
        if (request.expectedLastSequence != this.events.size.toLong()) return CommandExecutionResult.Rejected("STALE_SEQUENCE")
        if (events.isEmpty()) return CommandExecutionResult.Rejected("EMPTY_EVENT_BATCH")
        if (events.any { it.event.eventId in eventIds } || events.map { it.event.eventId }.toSet().size != events.size) {
            return CommandExecutionResult.Rejected("DUPLICATE_EVENT_ID")
        }

        val first = this.events.size.toLong() + 1L
        val recorded = events.mapIndexed { index, pending ->
            RecordedEvent(first + index, pending.event, pending.sourceKind, pending.sourceId)
        }
        val receipt = CommandReceipt(request.commandId, request.requestHash, first, first + recorded.size - 1L,
            request.writerEpoch, request.processRunId, "COMMITTED")

        this.events.addAll(recorded)
        eventIds.addAll(recorded.map { it.event.eventId })
        receipts[request.commandId] = receipt
        hashes[request.commandId] = request.requestHash

        if (loseNextCommitAcknowledgement) {
            loseNextCommitAcknowledgement = false
            return CommandExecutionResult.CommitUnknown("commit-ack-lost:" + request.commandId.value)
        }
        return CommandExecutionResult.Committed(receipt)
    }

    @Synchronized
    override fun reconcile(commandId: CommandId, requestHash: CanonicalRequestHash): CommandReconciliation {
        val receipt = receipts[commandId] ?: return CommandReconciliation.ConfirmedNotCommitted("test-oracle:no-receipt:" + commandId.value)
        if (hashes[commandId] != requestHash) return CommandReconciliation.RemainsUnknown("test-oracle:hash-conflict:" + commandId.value)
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
    fun snapshot(): Pair<List<RecordedEvent>, Map<CommandId, CommandReceipt>> = events.toList() to receipts.toMap()
}