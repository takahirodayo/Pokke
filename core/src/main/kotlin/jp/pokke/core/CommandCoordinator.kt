package jp.pokke.core

import java.util.Collections
import java.util.LinkedHashSet

/**
 * Coordinates the storage-neutral command boundary.
 *
 * This is a storage transaction/Receipt/Event verifier, not an Application-level
 * command owner or ActiveSnapshot publisher. WorkspaceApplicationService remains
 * the sole Application-level owner.
 *
 * WriterAuthority is a fast preflight only. TransactionalEventStore MUST re-check
 * WorkspaceId, ProcessRunId and WriterEpoch inside the same transaction that
 * appends Events and the Receipt; this class does not claim to provide fencing.
 *
 * The expectation proves that reconciliation is bound to the exact batch snapshot
 * submitted in this execute invocation and the complete stable CommandRequest
 * identity. It does not independently prove that an upstream caller derived request
 * and events from the
 * same business intent; the Application Owner must provide that binding.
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
        // Snapshot caller-owned input before any external authority call. A caller
        // must not be able to replace the batch between validation and dispatch.
        val batch = try {
            snapshotEvents(events)
        } catch (_: Exception) {
            return CoordinatedCommandResult.Rejected("INVALID_EVENT_BATCH_SNAPSHOT")
        }
        if (batch.isEmpty()) return CoordinatedCommandResult.Rejected("EMPTY_EVENT_BATCH")
        // FI-EVENT-03: duplicate EventIds in the submitted batch are rejected
        // before Writer/Store calls; provider UNIQUE constraints are not a
        // substitute for validating untrusted caller input at this boundary.
        if (batch.map { it.event.eventId }.toSet().size != batch.size) {
            return CoordinatedCommandResult.Rejected("DUPLICATE_EVENT_ID_IN_BATCH")
        }

        try {
            writerAuthority.assertCurrent(claim)
        } catch (_: IllegalStateException) {
            return CoordinatedCommandResult.Rejected("STALE_WRITER")
        } catch (_: Exception) {
            return CoordinatedCommandResult.Rejected("WRITER_AUTHORITY_UNAVAILABLE")
        }

        val expectation = try {
            CommandBatchExpectation.fromCoordinatorSnapshot(request, batch)
        } catch (_: Exception) {
            return CoordinatedCommandResult.Rejected("INVALID_EVENT_ENVELOPE")
        }
        val result = try {
            eventStore.execute(request, batch)
        } catch (_: Exception) {
            // The provider may have committed before its acknowledgement failed.
            // Never infer NotCommitted from an exception and never retry here.
            return CoordinatedCommandResult.CommitUnknown("store-exception:${request.commandId.value}", expectation)
        }

        return when (result) {
            is CommandExecutionResult.Committed ->
                if (result.receipt.writerEpoch != request.writerEpoch ||
                    result.receipt.processRunId != request.processRunId
                ) {
                    CoordinatedCommandResult.RecoveryRequired("RECEIPT_WRITER_BINDING_MISMATCH")
                } else if (!receiptMatches(request, result.receipt, expectation.eventCount, expectation.eventBatchHash)) {
                    CoordinatedCommandResult.RecoveryRequired("RECEIPT_MISMATCH")
                } else when (verifyEventRange(result.receipt, expectation.eventBatchHash)) {
                    EventRangeVerification.VERIFIED -> CoordinatedCommandResult.Committed(result.receipt)
                    EventRangeVerification.MISMATCH -> CoordinatedCommandResult.RecoveryRequired("EVENT_RANGE_MISMATCH")
                    EventRangeVerification.UNAVAILABLE -> CoordinatedCommandResult.CommitUnknown(
                        "event-range-unavailable:${request.commandId.value}",
                        expectation
                    )
                }
            is CommandExecutionResult.Rejected ->
                CoordinatedCommandResult.Rejected(result.reasonCode)
            is CommandExecutionResult.Conflict ->
                CoordinatedCommandResult.Conflict(result.reasonCode)
            is CommandExecutionResult.CommitUnknown ->
                CoordinatedCommandResult.CommitUnknown(result.incidentRef, expectation)
        }
    }

    /**
     * Read-only reconciliation. It never dispatches or retries the command.
     * The expectation must be the opaque value returned with CommitUnknown from
     * the original execute invocation. It cannot be rebuilt from Store evidence.
     */
    fun reconcile(
        request: CommandRequest,
        expectation: CommandBatchExpectation
    ): CoordinatedReconciliationResult {
        if (!expectation.isBoundTo(request)) {
            return CoordinatedReconciliationResult.RecoveryRequired("EXPECTATION_COMMAND_BINDING_MISMATCH")
        }
        val result = try {
            eventStore.reconcile(request.commandId, request.requestHash)
        } catch (_: Exception) {
            return CoordinatedReconciliationResult.Unknown("reconcile-exception:${request.commandId.value}")
        }

        return when (result) {
            is CommandReconciliation.ReceiptCandidate ->
                if (!receiptMatches(request, result.receipt, expectation.eventCount, expectation.eventBatchHash)) {
                    CoordinatedReconciliationResult.RecoveryRequired("RECONCILED_RECEIPT_MISMATCH")
                } else when (verifyEventRange(result.receipt, expectation.eventBatchHash)) {
                    EventRangeVerification.VERIFIED -> CoordinatedReconciliationResult.ConfirmedCommitted(result.receipt)
                    EventRangeVerification.MISMATCH -> CoordinatedReconciliationResult.RecoveryRequired("RECONCILED_EVENT_RANGE_MISMATCH")
                    EventRangeVerification.UNAVAILABLE -> CoordinatedReconciliationResult.Unknown("event-range-unavailable:" + request.commandId.value)
                }
            CommandReconciliation.NoReceiptCandidate ->
                CoordinatedReconciliationResult.Unknown("no-receipt-candidate:" + request.commandId.value)
            CommandReconciliation.CommandHashConflict ->
                CoordinatedReconciliationResult.Conflict("COMMAND_ID_HASH_MISMATCH")
            is CommandReconciliation.RemainsUnknown ->
                CoordinatedReconciliationResult.Unknown(result.incidentRef)
        }
    }

    /**
     * Restart-safe fallback when the original Intent-bound expectation is absent.
     * No Store lookup is performed because Receipt/Event self-consistency alone
     * cannot establish the original command batch.
     */
    fun reconcile(request: CommandRequest): CoordinatedReconciliationResult =
        CoordinatedReconciliationResult.Unknown("original-intent-expectation-unavailable:" + request.commandId.value)

    private fun receiptMatches(
        request: CommandRequest,
        receipt: CommandReceipt,
        expectedEventCount: Int,
        expectedEventBatchHash: CanonicalRequestHash
    ): Boolean {
        if (request.expectedLastSequence == Long.MAX_VALUE ||
            receipt.firstSequence != request.expectedLastSequence + 1L ||
            receipt.resultCode != "COMMITTED" ||
            receipt.commandId != request.commandId ||
            receipt.requestHash != request.requestHash ||
            receipt.canonicalizationVersion != request.canonicalizationVersion ||
            receipt.eventBatchHash != expectedEventBatchHash
        ) return false

        val committedCount = receipt.lastSequence - receipt.firstSequence + 1L
        if (committedCount != expectedEventCount.toLong()) return false
        return true
    }

    private fun verifyEventRange(
        receipt: CommandReceipt,
        expectedEventBatchHash: CanonicalRequestHash
    ): EventRangeVerification {
        val count = receipt.lastSequence - receipt.firstSequence + 1L
        if (count <= 0L || count > Int.MAX_VALUE) return EventRangeVerification.MISMATCH
        val rawPage = try {
            eventStore.readEvents(receipt.firstSequence - 1L, count.toInt())
        } catch (_: Exception) {
            return EventRangeVerification.UNAVAILABLE
        }
        // Snapshot provider-owned transport collections before validating them.
        // A mutable backing List (or nested reviewer Set) must not change between
        // sequence, EventId and hash checks.
        val page = try {
            snapshotEventPage(rawPage)
        } catch (_: Exception) {
            return EventRangeVerification.MISMATCH
        }
        if (page.events.size != count.toInt() ||
            page.events.firstOrNull()?.sequence != receipt.firstSequence ||
            page.lastSequence != receipt.lastSequence ||
            page.events.withIndex().any { (index, event) ->
                event.sequence != receipt.firstSequence + index.toLong()
            } ||
            // FI-EVENT-03: a returned page with duplicate EventIds is
            // contradictory transport data even if sequences/hash agree.
            page.events.map { it.event.eventId }.toSet().size != page.events.size
        ) return EventRangeVerification.MISMATCH
        val actualHash = try {
            EventBatchHasher.hashRecorded(page.events)
        } catch (_: Exception) {
            return EventRangeVerification.MISMATCH
        }
        return if (actualHash == receipt.eventBatchHash &&
            actualHash == expectedEventBatchHash
        ) EventRangeVerification.VERIFIED else EventRangeVerification.MISMATCH
    }

    private enum class EventRangeVerification { VERIFIED, MISMATCH, UNAVAILABLE }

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

    private fun snapshotEventPage(page: EventPage): EventPage {
        val snapshot = page.events.map { recorded ->
            val immutableEvent = when (val event = recorded.event) {
                is RoundOpened -> event.copy(
                    requiredReviewers = Collections.unmodifiableSet(LinkedHashSet(event.requiredReviewers))
                )
                else -> event
            }
            recorded.copy(event = immutableEvent)
        }
        return page.copy(events = Collections.unmodifiableList(snapshot))
    }
}

sealed interface CoordinatedCommandResult {
    data class Committed(val receipt: CommandReceipt) : CoordinatedCommandResult
    data class Rejected(val reasonCode: String) : CoordinatedCommandResult
    data class Conflict(val reasonCode: String) : CoordinatedCommandResult
    /** No automatic retry is permitted; reference may be a provider incident or diagnostic reference. */
    data class CommitUnknown(
        val reference: String,
        val expectation: CommandBatchExpectation
    ) : CoordinatedCommandResult {
        init { require(reference.isNotBlank()) }
    }
    /** Returned evidence contradicts the request; stop and require human recovery. */
    data class RecoveryRequired(val reasonCode: String) : CoordinatedCommandResult
}

sealed interface CoordinatedReconciliationResult {
    data class ConfirmedCommitted(val receipt: CommandReceipt) : CoordinatedReconciliationResult
    data class Conflict(val reasonCode: String) : CoordinatedReconciliationResult
    /** reference may be a provider incident or diagnostic reference. */
    data class Unknown(val reference: String) : CoordinatedReconciliationResult {
        init { require(reference.isNotBlank()) }
    }
    data class RecoveryRequired(val reasonCode: String) : CoordinatedReconciliationResult
}
