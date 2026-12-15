package jp.pokke.core

import java.util.Collections
import java.util.LinkedHashSet

/**
 * Coordinates the storage-neutral command boundary.
 *
 * WriterAuthority is a fast preflight only. TransactionalEventStore MUST re-check
 * WorkspaceId, ProcessRunId and WriterEpoch inside the same transaction that
 * appends Events and the Receipt; this class does not claim to provide fencing.
 */
class CommandCoordinator(
    private val writerAuthority: WriterAuthority,
    private val eventStore: TransactionalEventStore
) {
    fun execute(
        request: CommandRequest,
        claim: WriterClaim,
        events: List<PendingEvent>
    ): CoordinatedCommandResult {
        if (claim.workspaceId != request.workspaceId ||
            claim.processRunId != request.processRunId ||
            claim.epoch != request.writerEpoch
        ) {
            return CoordinatedCommandResult.Rejected("WRITER_CLAIM_MISMATCH")
        }
        if (events.isEmpty()) return CoordinatedCommandResult.Rejected("EMPTY_EVENT_BATCH")

        try {
            writerAuthority.assertCurrent(claim)
        } catch (_: IllegalStateException) {
            return CoordinatedCommandResult.Rejected("STALE_WRITER")
        } catch (_: Exception) {
            return CoordinatedCommandResult.Rejected("WRITER_AUTHORITY_UNAVAILABLE")
        }

        val batch = snapshotEvents(events)
        val result = try {
            eventStore.execute(request, batch)
        } catch (_: Exception) {
            // The provider may have committed before its acknowledgement failed.
            // Never infer NotCommitted from an exception and never retry here.
            return CoordinatedCommandResult.CommitUnknown("store-exception:${request.commandId.value}")
        }

        return when (result) {
            is CommandExecutionResult.Committed ->
                if (receiptMatches(request, result.receipt, batch.size)) {
                    CoordinatedCommandResult.Committed(result.receipt)
                } else {
                    CoordinatedCommandResult.RecoveryRequired("RECEIPT_MISMATCH")
                }
            is CommandExecutionResult.Rejected ->
                CoordinatedCommandResult.Rejected(result.reasonCode)
            is CommandExecutionResult.Conflict ->
                CoordinatedCommandResult.Conflict(result.reasonCode)
            is CommandExecutionResult.CommitUnknown ->
                CoordinatedCommandResult.CommitUnknown(result.incidentRef)
        }
    }

    /**
     * Read-only reconciliation. It never dispatches or retries the command.
     * expectedEventCount should be supplied when the original batch is available.
     */
    fun reconcile(
        request: CommandRequest,
        expectedEventCount: Int? = null
    ): CoordinatedReconciliationResult {
        if (expectedEventCount != null && expectedEventCount <= 0) {
            return CoordinatedReconciliationResult.RecoveryRequired("INVALID_EXPECTED_EVENT_COUNT")
        }
        val result = try {
            eventStore.reconcile(request.commandId, request.requestHash)
        } catch (_: Exception) {
            return CoordinatedReconciliationResult.Unknown("reconcile-exception:${request.commandId.value}")
        }

        return when (result) {
            is CommandReconciliation.ConfirmedCommitted ->
                if (receiptMatches(request, result.receipt, expectedEventCount)) {
                    CoordinatedReconciliationResult.ConfirmedCommitted(result.receipt)
                } else {
                    CoordinatedReconciliationResult.RecoveryRequired("RECONCILED_RECEIPT_MISMATCH")
                }
            is CommandReconciliation.ConfirmedNotCommitted ->
                CoordinatedReconciliationResult.ConfirmedNotCommitted(result.evidenceRef)
            is CommandReconciliation.RemainsUnknown ->
                CoordinatedReconciliationResult.Unknown(result.incidentRef)
        }
    }

    private fun receiptMatches(
        request: CommandRequest,
        receipt: CommandReceipt,
        expectedEventCount: Int?
    ): Boolean {
        if (receipt.commandId != request.commandId ||
            receipt.requestHash != request.requestHash ||
            receipt.canonicalizationVersion != request.canonicalizationVersion ||
            receipt.writerEpoch.value > request.writerEpoch.value
        ) return false

        if (expectedEventCount != null) {
            val committedCount = receipt.lastSequence - receipt.firstSequence + 1L
            if (committedCount != expectedEventCount.toLong()) return false
        }
        return true
    }

    private fun snapshotEvents(events: List<PendingEvent>): List<PendingEvent> {
        val snapshot = events.map { pending ->
            val immutableEvent = when (val event = pending.event) {
                is RoundOpened -> event.copy(
                    requiredReviewers = Collections.unmodifiableSet(LinkedHashSet(event.requiredReviewers))
                )
                else -> event
            }
            pending.copy(event = immutableEvent)
        }
        return Collections.unmodifiableList(snapshot)
    }
}

sealed interface CoordinatedCommandResult {
    data class Committed(val receipt: CommandReceipt) : CoordinatedCommandResult
    data class Rejected(val reasonCode: String) : CoordinatedCommandResult
    data class Conflict(val reasonCode: String) : CoordinatedCommandResult
    /** No automatic retry is permitted until reconciliation resolves this state. */
    data class CommitUnknown(val incidentRef: String) : CoordinatedCommandResult
    /** Returned evidence contradicts the request; stop and require human recovery. */
    data class RecoveryRequired(val reasonCode: String) : CoordinatedCommandResult
}

sealed interface CoordinatedReconciliationResult {
    data class ConfirmedCommitted(val receipt: CommandReceipt) : CoordinatedReconciliationResult
    data class ConfirmedNotCommitted(val evidenceRef: String) : CoordinatedReconciliationResult
    data class Unknown(val incidentRef: String) : CoordinatedReconciliationResult
    data class RecoveryRequired(val reasonCode: String) : CoordinatedReconciliationResult
}
