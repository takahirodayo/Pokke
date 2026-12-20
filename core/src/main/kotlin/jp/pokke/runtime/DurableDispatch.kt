package jp.pokke.runtime

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Storage-neutral durable Trace/EventStore port. Trace/EventStore is the sole
 * authoritative history for dispatch; there is no second Dispatcher journal.
 * The in-memory [PipelineState.dispatchLedger] is only a projection that must
 * be reconstructible by replaying this history (see [DispatchLedgerReplay]).
 *
 * Boundary, stated explicitly so durability is never faked:
 * - [RuntimeAdmission.admit] does NOT append to this port. Admission state
 *   transitions themselves are not durably recorded by this slice.
 * - The supported execution boundary is [RuntimeEffectExecutor]: it admits,
 *   then executes each emitted Effect only through [DurableDispatchGate]
 *   after a COMMITTED DispatchStarted append, records the Outcome, and
 *   reports it back to Admission. Executing an Effect description by hand
 *   outside this composition is unsupported and makes no durability claim.
 * - EventType/schema/upcast, ArtifactStore, bounded ingress/Outcome
 *   reservation, and real Provider durability (crash/power-loss) are
 *   undecided/separately gated and are not fixed here. A Fake/in-memory port
 *   proves JVM contract behaviour only.
 */
interface RuntimeTracePort {
    fun appendDispatchStarted(record: DispatchStartedRecord): TraceAppendResult
    fun appendDispatchOutcome(record: DispatchOutcomeRecord): TraceAppendResult
    fun appendDispatchResolution(record: DispatchResolutionRecord): TraceAppendResult
    fun appendRiskAcceptance(record: RiskAcceptanceRecord): TraceAppendResult

    /** True only if this exact record exists in the authoritative history. */
    fun verifyRiskAcceptance(record: RiskAcceptanceRecord): Boolean

    /** Full dispatch history in authoritative append order, for restart replay. */
    fun loadDispatchHistory(): DispatchHistory
}

enum class TraceAppendResult {
    /** Durably committed; the gated action may proceed. */
    COMMITTED,
    /** Provider proves the record was NOT committed; gated action must not proceed. */
    NOT_COMMITTED,
    /** Commit may or may not have happened; gated action must not proceed, no blind retry. */
    UNKNOWN,
}

/**
 * DispatchStarted fact. [target] binds Run/Epoch/EffectId/EffectSequence;
 * [kind] is the Effect kind. EffectSequence is minted only by the Reducer
 * when it appends the ledger projection, in instruction order; the
 * Executor/Gate read it from there and never mint sequences themselves.
 */
data class DispatchStartedRecord(
    val target: DispatchTarget,
    val kind: String,
) {
    init { require(kind.isNotBlank()) }
    val effectSequence: Long get() = target.effectSequence
    val runId: RuntimeRunId get() = target.runId
}

data class DispatchOutcomeRecord(
    val target: DispatchTarget,
    val outcome: DispatchOutcome,
) {
    val effectSequence: Long get() = target.effectSequence
    val runId: RuntimeRunId get() = target.runId
}

/** One entry of the authoritative history, in append order. */
sealed interface DispatchHistoryEntry {
    data class Started(val record: DispatchStartedRecord) : DispatchHistoryEntry
    data class Outcome(val record: DispatchOutcomeRecord) : DispatchHistoryEntry
    data class Resolution(val record: DispatchResolutionRecord) : DispatchHistoryEntry
    data class RiskAcceptance(val record: RiskAcceptanceRecord) : DispatchHistoryEntry
}

/**
 * Authoritative dispatch history as a single append-ordered entry list.
 * Interleaving is preserved; replay validates this order itself and never
 * re-sorts it into looking consistent.
 */
data class DispatchHistory(
    val entries: List<DispatchHistoryEntry> = emptyList(),
) {
    /** Started records with no Outcome, or an UNKNOWN Outcome and no confirmed Resolution. */
    fun unresolvedStarted(): List<DispatchStartedRecord> {
        val started = entries.filterIsInstance<DispatchHistoryEntry.Started>().map { it.record }
        val outcomeBySeq = entries.filterIsInstance<DispatchHistoryEntry.Outcome>()
            .associate { it.record.effectSequence to it.record }
        val confirmedResolved = entries.filterIsInstance<DispatchHistoryEntry.Resolution>()
            .filter { it.record.classification != ResolutionClassification.STILL_UNKNOWN }
            .map { it.record.target.effectSequence }.toSet()
        return started.filter { record ->
            val outcome = outcomeBySeq[record.effectSequence]
            outcome == null ||
                (outcome.outcome == DispatchOutcome.UNKNOWN &&
                    record.effectSequence !in confirmedResolved)
        }
    }
}

data class ReplayedDispatchLedger(
    val dispatchLedger: List<DispatchRecord>,
    val dispatchWatermark: Long,
    val nextEffectSequence: Long,
    val dispatchResolutions: List<DispatchResolutionRecord> = emptyList(),
    /**
     * Approval ids of every RiskAcceptance in the history. Admission
     * transitions are not in this history, so replay cannot prove an
     * approval was not already consumed before a crash; restored state
     * therefore treats every recorded approval as consumed/reserved
     * (fail-closed one-shot, never reusable after restart).
     */
    val consumedRiskApprovalIds: Set<String> = emptySet(),
    /** Every Run identity appearing in the history (for restart Run renewal). */
    val historyRunIds: Set<RuntimeRunId> = emptySet(),
)

/**
 * Deterministic replay of the authoritative dispatch history into the
 * in-memory ledger projection. The append order itself is validated (never
 * sorted): Started EffectSequences must arrive exactly 1,2,3,...; Outcome /
 * Resolution must follow their Started entry and match its exact target
 * (Run/Epoch/EffectId/EffectSequence); duplicates, gaps, Run/Epoch/target
 * mismatches, a second Outcome, a second confirmed Resolution, conflicting
 * ResolutionId reuse, and Resolution without a prior UNKNOWN Outcome all
 * fail closed. Exact ResolutionId re-delivery is idempotent. Outcome
 * DISPATCHED vs FAILED and Resolution classification are preserved in the
 * projection. Started-without-Outcome restores as UNKNOWN_UNRESOLVED and is
 * never automatically redispatched.
 *
 * EffectSequence scope (P1-5): the sequence is global and monotonic over
 * the whole authoritative Trace history -- across Epochs and across Runs
 * (process restarts). It is never per-Run and never resets to 1 while
 * history exists; a fresh PipelineState starting at 1 is valid only for an
 * empty history. Restart must go through the recovery factory
 * ([RuntimeEffectExecutor.restore]), which injects this projection
 * (ledger, watermark, nextEffectSequence, resolutions, consumed approvals)
 * into the new Admission. Started records of one Run must form a single
 * contiguous segment: once a newer Run's Started appears, a Started from
 * an earlier Run fails closed (split-brain old executor). Outcome /
 * Resolution entries for an earlier Run may still follow (reconciliation
 * of old-Run unresolved records) when their exact target matches.
 */
object DispatchLedgerReplay {
    fun replay(history: DispatchHistory): ReplayedDispatchLedger {
        val ledger = mutableListOf<DispatchRecord>()
        val bySequence = mutableMapOf<Long, Int>()
        val seenEffectIdentities = mutableSetOf<DispatchTarget>()
        val resolutions = mutableListOf<DispatchResolutionRecord>()
        val riskApprovals = mutableMapOf<String, RiskAcceptanceRecord>()
        val historyRunIds = mutableSetOf<RuntimeRunId>()
        val startedRunSegments = mutableSetOf<RuntimeRunId>()
        var currentStartedRunId: RuntimeRunId? = null
        var nextSequence = 1L

        for (entry in history.entries) {
            when (entry) {
                is DispatchHistoryEntry.Started -> {
                    val record = entry.record
                    require(record.effectSequence == nextSequence) {
                        "Dispatch history append order broken: expected Started " +
                            "EffectSequence $nextSequence, got ${record.effectSequence}."
                    }
                    require(seenEffectIdentities.add(record.target)) {
                        "Duplicate Effect identity ${record.target}."
                    }
                    if (record.target.runId != currentStartedRunId) {
                        require(startedRunSegments.add(record.target.runId)) {
                            "DispatchStarted from earlier Run ${record.target.runId} " +
                                "after a newer Run started; split-brain history."
                        }
                        currentStartedRunId = record.target.runId
                    }
                    historyRunIds += record.target.runId
                    bySequence[record.effectSequence] = ledger.size
                    ledger += DispatchRecord(
                        record.effectSequence, record.kind,
                        admissionOrdinal = record.target.effectOrdinal,
                        effectIndex = record.target.effectIndex,
                        runId = record.target.runId,
                        epoch = record.target.epoch,
                    )
                    nextSequence++
                }
                is DispatchHistoryEntry.Outcome -> {
                    val record = entry.record
                    val index = bySequence[record.effectSequence]
                        ?: throw IllegalArgumentException(
                            "Outcome before Started for EffectSequence ${record.effectSequence}."
                        )
                    val current = ledger[index]
                    require(current.target == record.target) {
                        "Outcome target mismatch for EffectSequence ${record.effectSequence}."
                    }
                    require(current.status == DispatchRecordStatus.PENDING_REPORT) {
                        "Duplicate Outcome for EffectSequence ${record.effectSequence}."
                    }
                    ledger[index] = current.copy(
                        status = when (record.outcome) {
                            DispatchOutcome.DISPATCHED -> DispatchRecordStatus.DISPATCHED
                            DispatchOutcome.FAILED -> DispatchRecordStatus.FAILED
                            DispatchOutcome.UNKNOWN -> DispatchRecordStatus.UNKNOWN_UNRESOLVED
                        },
                        outcome = record.outcome,
                    )
                }
                is DispatchHistoryEntry.Resolution -> {
                    val record = entry.record
                    val prior = resolutions.firstOrNull { it.resolutionId == record.resolutionId }
                    if (prior != null) {
                        require(prior == record) {
                            "Conflicting ResolutionId reuse ${record.resolutionId}."
                        }
                        continue
                    }
                    val index = bySequence[record.target.effectSequence]
                        ?: throw IllegalArgumentException(
                            "Resolution before Started for ${record.target.effectSequence}."
                        )
                    val current = ledger[index]
                    require(current.target == record.target) {
                        "Resolution target mismatch for ${record.target.effectSequence}."
                    }
                    require(current.status == DispatchRecordStatus.UNKNOWN_UNRESOLVED) {
                        "Resolution without UNKNOWN Outcome for ${record.target.effectSequence}."
                    }
                    historyRunIds += record.target.runId
                    resolutions += record
                    ledger[index] = current.copy(
                        status = when (record.classification) {
                            ResolutionClassification.CONFIRMED_DISPATCHED ->
                                DispatchRecordStatus.RESOLVED_CONFIRMED_DISPATCHED
                            ResolutionClassification.CONFIRMED_NOT_DISPATCHED ->
                                DispatchRecordStatus.RESOLVED_CONFIRMED_NOT_DISPATCHED
                            ResolutionClassification.STILL_UNKNOWN ->
                                DispatchRecordStatus.UNKNOWN_UNRESOLVED
                        },
                        resolutionClassification = record.classification,
                        resolutionId = record.resolutionId,
                    )
                }
                is DispatchHistoryEntry.RiskAcceptance -> {
                    val record = entry.record
                    val prior = riskApprovals[record.approvalId]
                    require(prior == null || prior == record) {
                        "Conflicting RiskAcceptance ApprovalId reuse ${record.approvalId}."
                    }
                    riskApprovals[record.approvalId] = record
                    historyRunIds += record.targetEpoch.runId
                    historyRunIds += record.closeOperationId.runId
                }
            }
        }
        var watermark = 0L
        while (ledger.any {
                it.effectSequence == watermark + 1 &&
                    it.status != DispatchRecordStatus.PENDING_REPORT
            }
        ) {
            watermark++
        }
        // Started-without-Outcome restores as DispatchUnknown. Convert after
        // watermark computation so an unreported sequence never advances it.
        val restored = ledger.map {
            if (it.status == DispatchRecordStatus.PENDING_REPORT) {
                it.copy(status = DispatchRecordStatus.UNKNOWN_UNRESOLVED)
            } else {
                it
            }
        }
        return ReplayedDispatchLedger(
            dispatchLedger = restored,
            dispatchWatermark = watermark,
            nextEffectSequence = nextSequence,
            dispatchResolutions = resolutions,
            consumedRiskApprovalIds = riskApprovals.keys.toSet(),
            historyRunIds = historyRunIds,
        )
    }
}

sealed interface DurableDispatchResult {
    data class Executed(val observation: RuntimeIngress?) : DurableDispatchResult
    /** DispatchStarted was not durably committed; the Effect was NOT executed. */
    data object NotCommitted : DurableDispatchResult
    /** Commit outcome unknown; the Effect was NOT executed. No blind retry. */
    data object CommitUnknown : DurableDispatchResult
    /** Record/effect identity mismatch; nothing appended, host NOT called. */
    data object BindingMismatch : DurableDispatchResult
    /**
     * Host threw an ordinary exception after COMMITTED DispatchStarted:
     * dispatch outcome is UNKNOWN (it may have dispatched), never FAILED.
     */
    data class HostFailedUnknown(val failureType: String) : DurableDispatchResult
    /**
     * The Executor/Gate refused to (re-)dispatch this Effect because an
     * earlier uncertain dispatch boundary for the same target is still
     * unresolved, or the target was already claimed by an earlier dispatch
     * attempt (see RuntimeEffectExecutor reconciliation state). Host NOT
     * called, nothing appended; no automatic re-dispatch ever.
     */
    data class BlockedUnresolved(val target: DispatchTarget) : DurableDispatchResult
    /**
     * The Executor refused to dispatch this Effect because its
     * EffectSequence is not the next DispatchStarted sequence for the
     * authoritative history (an earlier Effect has not been dispatched
     * yet, this Effect was already started, or an earlier Started commit
     * outcome is ambiguous after an Error/CommitUnknown), or because a
     * dispatch boundary is already in progress on this thread
     * (re-entrant callback). Host NOT called, nothing appended. The
     * caller may retry after the earlier sequence is dispatched /
     * reconciled; Started records are therefore never appended out of
     * EffectSequence order, which restart Replay requires.
     */
    data class BlockedOutOfOrder(
        val target: DispatchTarget,
        val expectedEffectSequence: Long,
    ) : DurableDispatchResult
}

/**
 * Gate enforcing: no external Effect execution before its DispatchStarted
 * record is durably committed to Trace/EventStore, and the record must be
 * the exact identity of the Effect (Run/Epoch/EffectId/EffectSequence/kind).
 * Ordinary port exceptions are CommitUnknown (fail closed); JVM Error
 * propagates unchanged. Outcome recording is explicit via [recordOutcome];
 * the gate never fabricates one. The mandatory [expectedRunId] binds every
 * record to one Run even on the direct Gate path (P1-4).
 *
 * Irreversible-boundary protection (concurrency/Error audit 2026-12-20):
 * every Gate operation is serialized on one fair lock, so the
 * Started-append -> Host -> (caller) Outcome-append sequence for one
 * Effect can never interleave with another Gate dispatch on another
 * thread. Each DispatchTarget is claimed before its Started append and
 * each Outcome target before its Outcome append; a claim is released
 * ONLY on proven NOT_COMMITTED (record proven absent, Host provably not
 * called / Outcome proven absent), which is the one safe retry. On
 * COMMITTED, UNKNOWN, ordinary exception, or JVM Error the claim is kept
 * for the life of this Gate, so the same Effect/Outcome can never be
 * dispatched/appended twice through this Gate even after an Error
 * propagates. A re-entrant Gate call from a Host/Trace callback while a
 * boundary is in progress is refused the same way. Callbacks must not
 * block waiting for another thread to enter this Gate/Executor; that
 * would deadlock against the serialization lock. Return the observation
 * (or admit it after returning) instead.
 */
class DurableDispatchGate(
    private val trace: RuntimeTracePort,
    private val host: RuntimeHostBoundary,
    /**
     * Mandatory expected Run identity (P1-4). Every DispatchStarted record
     * must belong to this Run, so even a direct Gate caller cannot pair an
     * Effect from another Run with a record from this Run (Epoch IDs
     * always carry their Run identity). RuntimeEffectExecutor additionally requires
     * this to equal its Admission's Run.
     */
    val expectedRunId: RuntimeRunId,
) {
    private val lock = ReentrantLock(true)
    /** Targets claimed by a dispatch attempt; guarded by [lock]. */
    private val claimedDispatchTargets = mutableSetOf<DispatchTarget>()
    /** Targets claimed by an Outcome append; guarded by [lock]. */
    private val claimedOutcomeTargets = mutableSetOf<DispatchTarget>()
    /** True while a Started/Host/Outcome boundary runs; guarded by [lock]. */
    private var boundaryInProgress = false

    fun dispatch(
        record: DispatchStartedRecord,
        effect: RuntimeEffect,
    ): DurableDispatchResult = lock.withLock {
        if (!matches(record, effect)) return DurableDispatchResult.BindingMismatch
        if (boundaryInProgress || record.target in claimedDispatchTargets) {
            return DurableDispatchResult.BlockedUnresolved(record.target)
        }
        // Claim BEFORE the irreversible append/Host boundary. Only a
        // proven NOT_COMMITTED below releases it; an Error escaping the
        // append or the Host keeps the claim, so no later call through
        // this Gate can dispatch the same Effect again.
        claimedDispatchTargets += record.target
        boundaryInProgress = true
        try {
            val result = try {
                trace.appendDispatchStarted(record)
            } catch (failure: Exception) {
                return DurableDispatchResult.CommitUnknown
            }
            when (result) {
                TraceAppendResult.COMMITTED -> try {
                    DurableDispatchResult.Executed(host.execute(effect))
                } catch (failure: Exception) {
                    DurableDispatchResult.HostFailedUnknown(
                        failure::class.simpleName ?: "Exception"
                    )
                }
                TraceAppendResult.NOT_COMMITTED -> {
                    claimedDispatchTargets -= record.target
                    DurableDispatchResult.NotCommitted
                }
                TraceAppendResult.UNKNOWN -> DurableDispatchResult.CommitUnknown
            }
        } finally {
            boundaryInProgress = false
        }
    }

    /** Exact record/effect identity check; a wrong record can never run another Effect. */
    private fun matches(record: DispatchStartedRecord, effect: RuntimeEffect): Boolean {
        val effectId: EffectId
        val epoch: RuntimeEpochId
        val kind: String
        when (effect) {
            is RuntimeEffect.Open -> { effectId = effect.effectId; epoch = effect.epoch; kind = "Open" }
            is RuntimeEffect.Generate -> { effectId = effect.effectId; epoch = effect.epoch; kind = "Generate" }
            is RuntimeEffect.Cancel -> { effectId = effect.effectId; epoch = effect.epoch; kind = "Cancel" }
            is RuntimeEffect.RecreateConversation -> {
                effectId = effect.effectId; epoch = effect.invalidatedEpoch; kind = "RecreateConversation"
            }
            is RuntimeEffect.Close -> { effectId = effect.effectId; epoch = effect.invalidatedEpoch; kind = "Close" }
        }
        return record.kind == kind &&
            record.target.effectId == effectId &&
            record.target.epoch == epoch &&
            record.target.runId == expectedRunId &&
            epoch.runId == expectedRunId
    }

    /**
     * Append one Outcome, claimed per target exactly like dispatch: only
     * proven NOT_COMMITTED releases the claim (the one safe retry, used by
     * RuntimeEffectExecutor.retryOutcomeAppend). A duplicate, re-entrant,
     * COMMITTED, UNKNOWN, or Error-escaping append is never repeated
     * through this Gate; duplicates/re-entry report UNKNOWN fail-closed
     * and append nothing.
     */
    fun recordOutcome(record: DispatchOutcomeRecord): TraceAppendResult =
        lock.withLock {
            if (boundaryInProgress || record.target in claimedOutcomeTargets) {
                return TraceAppendResult.UNKNOWN
            }
            claimedOutcomeTargets += record.target
            boundaryInProgress = true
            try {
                val result = try {
                    trace.appendDispatchOutcome(record)
                } catch (failure: Exception) {
                    TraceAppendResult.UNKNOWN
                }
                if (result == TraceAppendResult.NOT_COMMITTED) {
                    claimedOutcomeTargets -= record.target
                }
                result
            } finally {
                boundaryInProgress = false
            }
        }

    fun recordResolution(record: DispatchResolutionRecord): TraceAppendResult =
        lock.withLock {
            if (boundaryInProgress) return TraceAppendResult.UNKNOWN
            try {
                trace.appendDispatchResolution(record)
            } catch (failure: Exception) {
                TraceAppendResult.UNKNOWN
            }
        }

    /**
     * Records a RiskAcceptance fact. Authority path: an authorised human
     * acceptance flow creates the typed record and appends it here (or via
     * the Trace port) BEFORE EmergencyClose; [verifyRiskAcceptance] then
     * confirms this exact record exists. A self-asserted, unrecorded record
     * never verifies.
     *
     * Trust boundary: appending proves only that this exact record was
     * recorded. It does not check that the deadline contains the current
     * monotonic instant, that issuance was sampled from this ProcessRun's
     * monotonic clock at actual Human acceptance, or that issuance was
     * not future-dated; those are the trusted Approval issuer's duties
     * (see [RiskAcceptanceDeadline]). Consumption-time window/Run checks
     * in Admission and the verifier are the Runtime-side enforcement.
     */
    fun recordRiskAcceptance(record: RiskAcceptanceRecord): TraceAppendResult =
        lock.withLock {
            if (boundaryInProgress) return TraceAppendResult.UNKNOWN
            try {
                trace.appendRiskAcceptance(record)
            } catch (failure: Exception) {
                TraceAppendResult.UNKNOWN
            }
        }

    /** Independent verification for EmergencyClose; exceptions fail closed. */
    fun verifyRiskAcceptance(record: RiskAcceptanceRecord): Boolean =
        lock.withLock {
            if (boundaryInProgress) return false
            try {
                trace.verifyRiskAcceptance(record)
            } catch (failure: Exception) {
                false
            }
        }

    /** Verifier adapter binding the exact record + context for RuntimeAdmission. */
    fun riskAcceptanceVerifier(): RiskAcceptanceVerifier =
        RiskAcceptanceVerifier { record, context ->
            val ok = verifyRiskAcceptance(record) &&
                record.targetEpoch == context.targetEpoch &&
                record.closeOperationId == context.closeOperationId &&
                record.unresolvedEffectSequences == context.unresolvedEffectSequences &&
                record.deadline.runId == expectedRunId && context.monotonicMillis in record.deadline
            RiskAcceptanceVerification(
                verified = ok,
                approvalId = record.approvalId,
                canonicalHash = record.canonicalHash,
                actorId = record.actorId,
            )
        }

    /** Restart restore of the ledger projection. No re-dispatch. */
    fun restoreLedger(): ReplayedDispatchLedger = lock.withLock {
        check(!boundaryInProgress) {
            "Cannot replay Trace history while a dispatch boundary is in progress."
        }
        DispatchLedgerReplay.replay(trace.loadDispatchHistory())
    }

    fun restoreUnresolved(): List<DispatchRecord> =
        restoreLedger().dispatchLedger.filter {
            it.status == DispatchRecordStatus.UNKNOWN_UNRESOLVED
        }
}

/** Why an Effect is held in the Executor's unresolved reconciliation state. */
enum class UnresolvedDispatchKind {
    /** DispatchStarted commit outcome unknown; Host was NOT called. */
    STARTED_COMMIT_UNKNOWN,
    /** Record/Effect identity mismatch; nothing appended, Host NOT called. */
    BINDING_MISMATCH,
    /**
     * Host already executed (or threw) and the Outcome append was proven
     * NOT_COMMITTED. The Outcome is known locally, so only the Outcome
     * append may be retried ([RuntimeEffectExecutor.retryOutcomeAppend]);
     * the Effect itself must never be re-dispatched.
     */
    OUTCOME_APPEND_NOT_COMMITTED,
    /**
     * Host already executed (or threw) and the Outcome append outcome is
     * UNKNOWN: it may already be in the authoritative history, so neither
     * re-dispatch nor a blind Outcome re-append is allowed. Restart replay
     * (Started without Outcome) or Resolution reconciles it.
     */
    OUTCOME_APPEND_UNKNOWN,
    /** Host threw; Outcome UNKNOWN was durably recorded and reported. */
    HOST_OUTCOME_UNKNOWN,
    /**
     * A JVM Error (or other Throwable escaping the Gate/Outcome/Admission
     * report boundary) propagated to the caller unchanged. Whether the
     * DispatchStarted append landed and/or the Host dispatched is not
     * proven at this boundary, so the Effect is claimed permanently for
     * this Executor/Gate instance: no re-dispatch, no blind Outcome
     * append. Restart Replay (Started-without-Outcome as
     * UNKNOWN_UNRESOLVED, or Started absent) or Resolution reconciles it.
     */
    EXECUTION_ERROR_UNKNOWN,
}

/**
 * One Effect held unresolved after an uncertain dispatch boundary. Retained
 * by the Executor so the same Effect is never re-dispatched and Close stays
 * barred (the Admission ledger record remains PENDING_REPORT /
 * UNKNOWN_UNRESOLVED) until Resolution, RiskAcceptance, or a proven-safe
 * Outcome-append retry reconciles it.
 */
data class UnresolvedDispatch(
    val target: DispatchTarget,
    val kind: UnresolvedDispatchKind,
    /** Locally known Outcome, when the Host already ran. */
    val outcome: DispatchOutcome? = null,
)

data class RuntimeExecutionResult(
    val admissionResult: RuntimeAdmissionResult,
    val dispatchResults: List<DurableDispatchResult> = emptyList(),
    /** Outcome append result per executed/unknown dispatch, same order. */
    val outcomeAppendResults: List<TraceAppendResult> = emptyList(),
    /** Results of recursively admitting host observations. */
    val observationResults: List<RuntimeExecutionResult> = emptyList(),
    /**
     * True when execution stopped at an uncertain dispatch boundary
     * (P0-1): no later Effect in this batch was dispatched and no Host
     * observation was re-admitted past the boundary.
     */
    val halted: Boolean = false,
    /** Unresolved reconciliation entries created by this call. */
    val unresolvedDispatches: List<UnresolvedDispatch> = emptyList(),
    /**
     * Host observation that was NOT re-admitted because its Outcome append
     * was not COMMITTED. The caller may re-admit it only after the Outcome
     * is reconciled (e.g. [RuntimeEffectExecutor.retryOutcomeAppend]);
     * it is never silently dropped or admitted past the boundary.
     */
    val pendingObservation: RuntimeIngress? = null,
)

/**
 * Classification of an Outcome report to Admission: reconciled only when
 * the ledger provably matches the committed Trace Outcome exactly
 * ([exactMatch]) AND the Admission decision is either Accepted (this
 * report transitioned the ledger) or Rejected with
 * [AdmissionRejection.INVALID_STATE] (the duplicate-report decision: an
 * exact-match report already landed out of band).
 *
 * ProtocolViolation, Absorbed, StaleEpoch, and StaleRun are never
 * reconciled by an exact ledger match, and neither is a Rejected report
 * with any other reason: those states are not proven already-reported,
 * so the Executor must keep its unresolved hold and halt (fail-closed).
 * Internal (not private) so the exhaustive variant classification can be
 * unit-tested directly: Absorbed/ProtocolViolation are unreachable from
 * an EffectDispatchReported ingress with the current Reducer, so no
 * public-API scenario can exercise them here.
 */
internal fun isOutcomeReportReconciled(
    admission: PipelineAdmission,
    exactMatch: Boolean,
): Boolean = when (admission) {
    is PipelineAdmission.Accepted -> exactMatch
    is PipelineAdmission.Rejected ->
        exactMatch && admission.reason == AdmissionRejection.INVALID_STATE
    is PipelineAdmission.ProtocolViolation,
    is PipelineAdmission.Absorbed,
    is PipelineAdmission.StaleEpoch,
    is PipelineAdmission.StaleRun -> false
}

/**
 * The supported Admission -> Gate execution boundary (composition root for
 * this Unit): every Effect emitted by Admission is executed only through
 * [DurableDispatchGate] with the DispatchStarted record derived from the
 * Admission ledger projection (exact target + kind), its Outcome is appended
 * and reported back to Admission, and host observations are re-admitted
 * through the same path. There is no supported path that executes an
 * admitted Effect without the gate. Admission-transition durability,
 * bounded ingress/Outcome reservation, Artifact descriptor storage, and
 * Provider durability remain separately gated and are not claimed here.
 *
 * Fail-closed halt (P0-1): Gate NotCommitted / CommitUnknown /
 * BindingMismatch, an Outcome append that is not COMMITTED, and a Host
 * exception (Outcome UNKNOWN) all stop the batch -- no later Effect is
 * dispatched and no Host observation is re-admitted past the uncertain
 * boundary. Except for proven NotCommitted (DispatchStarted proven absent,
 * Host provably not called, so an explicit retry of the same Effect is
 * safe), the Effect is retained in [unresolvedDispatches] and any later
 * attempt to execute it through this Executor is refused as
 * [DurableDispatchResult.BlockedUnresolved] without calling the Host or
 * appending anything: no automatic or manual re-dispatch, no expiry, no
 * FAULTED recovery. If the Host already executed and only the Outcome
 * append was proven NOT_COMMITTED, [retryOutcomeAppend] retries that
 * append alone.
 *
 * Concurrency / order / Error contract (audit 2026-12-20, HEAD 3c6ce148):
 * [admitAndExecute], [executeAdmitted], and [retryOutcomeAppend] are
 * serialized on one fair execution lock, and [admitAndExecute] holds it
 * across Admission + Dispatch + Outcome append + Admission report +
 * Observation re-admission, so two threads can never interleave those
 * steps or execute the same AdmissionResult twice. Inside the lock each
 * target is claimed before the irreversible Gate boundary; only proven
 * NotCommitted releases the claim. DispatchStarted records are appended
 * strictly in EffectSequence order: an Effect whose sequence is not the
 * next expected Started sequence (initialised from Replay of the
 * authoritative history, advanced only when a Started append is proven
 * COMMITTED) is refused as [DurableDispatchResult.BlockedOutOfOrder]
 * with no Host call and no append, and the caller retries it after the
 * earlier Effect. A JVM Error (or any Throwable) escaping the Gate,
 * Outcome append, or Admission report propagates unchanged, but the
 * claim and an unresolved entry are retained first, so the Effect can
 * never be re-dispatched through this Executor afterwards; an Error at
 * the Gate boundary also makes the Started order ambiguous, so later
 * sequences are refused until restart Replay / Resolution reconciles
 * it. Re-entrant calls from Host/Trace/listener callbacks while a
 * boundary is in progress are refused the same fail-closed way.
 * Callbacks must not block waiting for another thread to enter this
 * Executor/Gate (deadlock against the serialization lock); return the
 * observation, or admit it after returning, instead.
 *
 * Recovery barrier (P1-5): constructing an Executor over a Trace history
 * that contains records the Admission ledger does not already contain
 * (with nextEffectSequence covering them) fails closed -- a fresh
 * Admission starting EffectSequence at 1 must never be paired with
 * existing history. Restart uses [restore], which replays the history and
 * injects the projection into a new Admission under a renewed RunId.
 */
class RuntimeEffectExecutor(
    val admission: RuntimeAdmission,
    val gate: DurableDispatchGate,
) {
    private val unresolved = linkedMapOf<DispatchTarget, UnresolvedDispatch>()
    private val executionLock = ReentrantLock(true)
    /** Targets claimed by a dispatch attempt; guarded by [executionLock]. */
    private val claimedTargets = mutableSetOf<DispatchTarget>()
    /** Next EffectSequence allowed to append DispatchStarted. */
    private var nextStartedSequence = 1L
    /** True after a Gate-boundary Error/CommitUnknown: order unproven. */
    private var startedOrderAmbiguous = false
    /** True while one Effect's Gate/Outcome/report boundary runs. */
    private var boundaryInProgress = false

    /**
     * Current unresolved reconciliation state, in the order it arose.
     * Read under the execution lock, so an observer on another thread
     * never sees a hold released before its Admission report has
     * completed: hold release and report are atomic to outside readers.
     */
    val unresolvedDispatches: List<UnresolvedDispatch>
        get() = executionLock.withLock {
            synchronized(unresolved) { unresolved.values.toList() }
        }

    init {
        require(gate.expectedRunId == admission.runId) {
            "DurableDispatchGate expectedRunId ${gate.expectedRunId} does not " +
                "match Admission Run ${admission.runId}."
        }
        val replayed = try {
            gate.restoreLedger()
        } catch (failure: Exception) {
            throw IllegalStateException(
                "Cannot verify Trace history for Executor recovery barrier; " +
                    "refusing to execute Effects.", failure,
            )
        }
        // Started order continues from the authoritative history, never
        // from the Admission ledger alone: a pending Effect at or below
        // this sequence was already started (or its history is missing)
        // and must not be dispatched (again) through this Executor.
        nextStartedSequence = replayed.nextEffectSequence
        if (replayed.dispatchLedger.isNotEmpty() ||
            replayed.consumedRiskApprovalIds.isNotEmpty()
        ) {
            val state = admission.snapshot()
            val knownTargets = state.dispatchLedger.mapNotNull { it.target }.toSet()
            val missing = replayed.dispatchLedger.mapNotNull { it.target }
                .filter { it !in knownTargets }
            require(
                missing.isEmpty() &&
                    state.nextEffectSequence >= replayed.nextEffectSequence &&
                    state.consumedRiskApprovalIds.containsAll(
                        replayed.consumedRiskApprovalIds,
                    ),
            ) {
                "Trace history contains dispatch records the Admission ledger " +
                    "does not contain (missing=$missing, admission " +
                    "nextEffectSequence=${state.nextEffectSequence}, history " +
                    "nextEffectSequence=${replayed.nextEffectSequence}). " +
                    "Restart must use RuntimeEffectExecutor.restore so the " +
                    "Replay projection is injected; a fresh Admission must " +
                    "not restart EffectSequence at 1 over existing history."
            }
        }
    }

    fun admitAndExecute(ingress: RuntimeIngress): RuntimeExecutionResult =
        executionLock.withLock {
            // Admission and execution are one serialized unit: a second
            // thread cannot admit the next sequence and append its
            // DispatchStarted before this thread's Effect.
            executeAdmittedLocked(admission.admit(ingress))
        }

    fun executeAdmitted(result: RuntimeAdmissionResult): RuntimeExecutionResult =
        executionLock.withLock { executeAdmittedLocked(result) }

    /** Which irreversible step is running, for Error reconciliation. */
    private enum class BoundaryPhase { GATE, OUTCOME_APPEND, OUTCOME_REPORT }

    private fun executeAdmittedLocked(
        result: RuntimeAdmissionResult,
    ): RuntimeExecutionResult {
        val dispatchResults = mutableListOf<DurableDispatchResult>()
        val outcomeAppends = mutableListOf<TraceAppendResult>()
        val observations = mutableListOf<RuntimeExecutionResult>()
        val newUnresolved = mutableListOf<UnresolvedDispatch>()
        var halted = false
        var pendingObservation: RuntimeIngress? = null

        for (effect in result.effects) {
            // Ledger lookup is bound to this Run and to a still-pending
            // record: an old-Run record with the same AdmissionOrdinal, or
            // an already-reported record, can never be (re-)dispatched.
            val effectId = effectIdOf(effect)
            val ledgerRecord = admission.snapshot().dispatchLedger.firstOrNull {
                it.runId == admission.runId &&
                    it.admissionOrdinal == effectId.ordinal.value &&
                    it.effectIndex == effectId.index &&
                    it.status == DispatchRecordStatus.PENDING_REPORT
            }
            val target = ledgerRecord?.target
            if (ledgerRecord == null || target == null) {
                dispatchResults += DurableDispatchResult.BindingMismatch
                halted = true
                break
            }
            val held = synchronized(unresolved) { unresolved[target] }
            if (held != null) {
                dispatchResults += DurableDispatchResult.BlockedUnresolved(target)
                newUnresolved += held
                halted = true
                break
            }
            if (boundaryInProgress) {
                // Same-thread re-entry while this (or another) Effect's
                // boundary is still running: the outer boundary owns any
                // in-flight claim and will record/report the real
                // outcome, so refuse without Host call, append, or a new
                // unresolved hold. Converting the in-flight claim to
                // EXECUTION_ERROR_UNKNOWN here would leave a hold behind
                // even after the outer boundary completes normally.
                dispatchResults += DurableDispatchResult.BlockedOutOfOrder(
                    target, nextStartedSequence,
                )
                halted = true
                break
            }
            if (target in claimedTargets) {
                // Claimed by an earlier attempt whose boundary outcome was
                // never proven safe to retry (e.g. an Error escaped after
                // the claim) and no boundary is currently running.
                // Never dispatch it again.
                val entry = UnresolvedDispatch(
                    target, UnresolvedDispatchKind.EXECUTION_ERROR_UNKNOWN,
                )
                hold(entry)
                newUnresolved += entry
                dispatchResults += DurableDispatchResult.BlockedUnresolved(target)
                halted = true
                break
            }
            if (startedOrderAmbiguous ||
                target.effectSequence != nextStartedSequence
            ) {
                // Ambiguous Started order, or an earlier Effect has not
                // been dispatched yet: refuse without Host call or append
                // so Started records can never land out of EffectSequence
                // order.
                dispatchResults += DurableDispatchResult.BlockedOutOfOrder(
                    target, nextStartedSequence,
                )
                halted = true
                break
            }

            // Claim before the irreversible boundary; only proven
            // NotCommitted releases it (see Gate claim contract).
            claimedTargets += target
            var phase = BoundaryPhase.GATE
            var knownOutcome: DispatchOutcome? = null
            var observationToRun: RuntimeIngress? = null
            var stopBatch = false
            boundaryInProgress = true
            try {
                val dispatchResult = gate.dispatch(
                    DispatchStartedRecord(target, ledgerRecord.kind), effect,
                )
                dispatchResults += dispatchResult
                when (dispatchResult) {
                    is DurableDispatchResult.NotCommitted -> {
                        // Proven: DispatchStarted absent, Host not called.
                        // Halt this batch; an explicit later retry of this
                        // same Effect remains safe and is not held.
                        claimedTargets -= target
                        stopBatch = true
                    }
                    is DurableDispatchResult.CommitUnknown,
                    is DurableDispatchResult.BindingMismatch,
                    is DurableDispatchResult.BlockedUnresolved,
                    is DurableDispatchResult.BlockedOutOfOrder -> {
                        if (dispatchResult is DurableDispatchResult.CommitUnknown) {
                            // Started may already be in the history: later
                            // sequences cannot be proven in order.
                            startedOrderAmbiguous = true
                        }
                        val entry = UnresolvedDispatch(
                            target,
                            when (dispatchResult) {
                                is DurableDispatchResult.CommitUnknown ->
                                    UnresolvedDispatchKind.STARTED_COMMIT_UNKNOWN
                                is DurableDispatchResult.BlockedOutOfOrder ->
                                    UnresolvedDispatchKind.EXECUTION_ERROR_UNKNOWN
                                else -> UnresolvedDispatchKind.BINDING_MISMATCH
                            },
                        )
                        hold(entry)
                        newUnresolved += entry
                        stopBatch = true
                    }
                    is DurableDispatchResult.Executed,
                    is DurableDispatchResult.HostFailedUnknown -> {
                        // DispatchStarted is proven COMMITTED: the next
                        // sequence may start only after this boundary.
                        nextStartedSequence = target.effectSequence + 1
                        val outcome =
                            if (dispatchResult is DurableDispatchResult.Executed) {
                                DispatchOutcome.DISPATCHED
                            } else {
                                DispatchOutcome.UNKNOWN
                            }
                        knownOutcome = outcome
                        phase = BoundaryPhase.OUTCOME_APPEND
                        val append = gate.recordOutcome(
                            DispatchOutcomeRecord(target, outcome),
                        )
                        outcomeAppends += append
                        if (append != TraceAppendResult.COMMITTED) {
                            // Host already ran; never re-dispatch, never
                            // admit the observation or later Effects.
                            val entry = UnresolvedDispatch(
                                target,
                                if (append == TraceAppendResult.NOT_COMMITTED) {
                                    UnresolvedDispatchKind.OUTCOME_APPEND_NOT_COMMITTED
                                } else {
                                    UnresolvedDispatchKind.OUTCOME_APPEND_UNKNOWN
                                },
                                outcome,
                            )
                            hold(entry)
                            newUnresolved += entry
                            if (dispatchResult is DurableDispatchResult.Executed) {
                                pendingObservation = dispatchResult.observation
                            }
                            stopBatch = true
                        } else {
                            phase = BoundaryPhase.OUTCOME_REPORT
                            if (!reportOutcome(target, outcome)) {
                                // Outcome is durably committed but the
                                // Admission report was not accepted: hold
                                // unresolved and never admit the
                                // observation past this boundary.
                                val entry = UnresolvedDispatch(
                                    target,
                                    UnresolvedDispatchKind.EXECUTION_ERROR_UNKNOWN,
                                    outcome,
                                )
                                hold(entry)
                                newUnresolved += entry
                                if (dispatchResult is DurableDispatchResult.Executed) {
                                    pendingObservation = dispatchResult.observation
                                }
                                stopBatch = true
                            } else if (
                                dispatchResult is DurableDispatchResult.HostFailedUnknown
                            ) {
                                val entry = UnresolvedDispatch(
                                    target,
                                    UnresolvedDispatchKind.HOST_OUTCOME_UNKNOWN,
                                    outcome,
                                )
                                hold(entry)
                                newUnresolved += entry
                                stopBatch = true
                            } else {
                                observationToRun =
                                    (dispatchResult as DurableDispatchResult.Executed)
                                        .observation
                            }
                        }
                    }
                }
            } catch (thrown: Throwable) {
                // JVM Error (or any escaping Throwable) propagates
                // unchanged, but only after the claim is backed by an
                // unresolved entry: this Effect can never be dispatched
                // again through this Executor, and a Gate-boundary Error
                // also poisons Started order for later sequences until
                // restart Replay / Resolution reconciles it.
                if (phase == BoundaryPhase.GATE) startedOrderAmbiguous = true
                hold(
                    UnresolvedDispatch(
                        target,
                        if (phase == BoundaryPhase.OUTCOME_APPEND) {
                            UnresolvedDispatchKind.OUTCOME_APPEND_UNKNOWN
                        } else {
                            UnresolvedDispatchKind.EXECUTION_ERROR_UNKNOWN
                        },
                        knownOutcome,
                    ),
                )
                throw thrown
            } finally {
                boundaryInProgress = false
            }

            if (observationToRun != null) {
                val observationResult = admitAndExecute(observationToRun)
                observations += observationResult
                if (observationResult.halted) {
                    // Uncertainty inside the observation's own Effects
                    // also stops this batch.
                    newUnresolved += observationResult.unresolvedDispatches
                    stopBatch = true
                }
            }
            if (stopBatch) {
                halted = true
                break
            }
        }
        return RuntimeExecutionResult(
            result, dispatchResults, outcomeAppends, observations,
            halted, newUnresolved, pendingObservation,
        )
    }

    /**
     * Retries only the Outcome append for an Effect whose Host execution is
     * already done and whose Outcome append was proven NOT_COMMITTED.
     * Returns null when [target] is not held in that state (in particular
     * an UNKNOWN append is never blindly re-appended, because the first
     * append may already be in the authoritative history). On COMMITTED
     * the Outcome is reported to Admission and the hold is cleared; the
     * caller may then re-admit the retained pendingObservation. The Effect
     * itself is never re-dispatched here.
     *
     * Serialized with execution on the same lock, so concurrent retries
     * (or a retry racing normal execution) append the Outcome at most
     * once: the loser finds nothing held and returns null. A JVM Error
     * escaping the append/report propagates unchanged after converting
     * the hold to an unknown kind, so no second retry can append again.
     */
    fun retryOutcomeAppend(target: DispatchTarget): TraceAppendResult? =
        executionLock.withLock {
            if (boundaryInProgress) return null
            val held = synchronized(unresolved) { unresolved[target] }
                ?: return null
            if (held.kind != UnresolvedDispatchKind.OUTCOME_APPEND_NOT_COMMITTED ||
                held.outcome == null
            ) {
                return null
            }
            var reporting = false
            boundaryInProgress = true
            try {
                val append = gate.recordOutcome(
                    DispatchOutcomeRecord(target, held.outcome),
                )
                when (append) {
                    TraceAppendResult.COMMITTED -> {
                        reporting = true
                        // Atomicity: the hold is released ONLY after the
                        // Admission report completes and is accepted, all
                        // under the execution lock. Until then concurrent
                        // retry/execute calls block, outside readers of
                        // unresolvedDispatches still see the hold, and a
                        // report failure/Error keeps an unknown hold so
                        // the Outcome is never appended twice.
                        if (reportOutcome(target, held.outcome)) {
                            synchronized(unresolved) { unresolved.remove(target) }
                        } else {
                            hold(
                                held.copy(
                                    kind = UnresolvedDispatchKind
                                        .EXECUTION_ERROR_UNKNOWN,
                                ),
                            )
                        }
                    }
                    TraceAppendResult.UNKNOWN -> hold(
                        held.copy(kind = UnresolvedDispatchKind.OUTCOME_APPEND_UNKNOWN),
                    )
                    TraceAppendResult.NOT_COMMITTED -> Unit // Still proven absent; may retry again.
                }
                append
            } catch (thrown: Throwable) {
                // The append/report outcome is now unknown: keep the hold
                // in an unknown kind so neither a second retry nor a
                // re-dispatch can repeat the irreversible step.
                hold(
                    held.copy(
                        kind = if (reporting) {
                            UnresolvedDispatchKind.EXECUTION_ERROR_UNKNOWN
                        } else {
                            UnresolvedDispatchKind.OUTCOME_APPEND_UNKNOWN
                        },
                    ),
                )
                throw thrown
            } finally {
                boundaryInProgress = false
            }
        }

    /**
     * Report a durably committed Outcome to Admission and confirm the
     * ledger actually transitioned.
     *
     * Exact-match reconcile, Rejected only: if the report is Rejected
     * ([AdmissionRejection.INVALID_STATE], the Reducer's duplicate-report
     * decision) only because an out-of-band report already landed and the
     * ledger record matches the committed Trace Outcome exactly (same
     * target, expected status, same outcome), the Outcome is already
     * reconciled and this returns true -- no permanent hold for a state
     * that provably agrees with the authoritative history.
     *
     * Every other outcome is a failed report, even when a ledger row
     * happens to match exactly: a Rejected report with any other reason,
     * and ProtocolViolation / Absorbed / StaleEpoch / StaleRun, never
     * reconcile here. The caller keeps an unresolved hold and halts,
     * never treating the Outcome as reconciled. (With the current
     * Reducer an EffectDispatchReported ingress can only be Accepted,
     * Rejected, StaleEpoch, or StaleRun, and the Stale* decisions cannot
     * coincide with an exact ledger match; the classification in
     * [isOutcomeReportReconciled] is nevertheless exhaustive and fail-closed so a future Reducer change
     * cannot silently widen this reconcile path.)
     */
    private fun reportOutcome(
        target: DispatchTarget,
        outcome: DispatchOutcome,
    ): Boolean {
        val result = admission.admit(
            RuntimeIngress.EffectDispatchReported(target, outcome),
        )
        val expectedStatus = when (outcome) {
            DispatchOutcome.DISPATCHED -> DispatchRecordStatus.DISPATCHED
            DispatchOutcome.FAILED -> DispatchRecordStatus.FAILED
            DispatchOutcome.UNKNOWN -> DispatchRecordStatus.UNKNOWN_UNRESOLVED
        }
        val exactMatch = admission.snapshot().dispatchLedger.any {
            it.target == target && it.status == expectedStatus &&
                it.outcome == outcome
        }
        return isOutcomeReportReconciled(result.admission, exactMatch)
    }

    private fun hold(entry: UnresolvedDispatch) {
        synchronized(unresolved) { unresolved[entry.target] = entry }
    }

    private fun effectIdOf(effect: RuntimeEffect): EffectId = when (effect) {
        is RuntimeEffect.Open -> effect.effectId
        is RuntimeEffect.Generate -> effect.effectId
        is RuntimeEffect.Cancel -> effect.effectId
        is RuntimeEffect.RecreateConversation -> effect.effectId
        is RuntimeEffect.Close -> effect.effectId
    }

    companion object {
        /**
         * Restart recovery factory (P1-5): replays the authoritative Trace
         * history and injects the projection -- ledger (old-Run unresolved
         * records included, Started-without-Outcome as UNKNOWN_UNRESOLVED),
         * watermark, global nextEffectSequence, Resolutions, and recorded
         * RiskAcceptance approvals as consumed -- into a new Admission
         * under [newRunId], which must differ from every Run in the
         * history. The restored Admission starts CLOSED with no epoch; old
         * unresolved records bar normal Close and must be reconciled by
         * exact-target Resolution or a RiskAcceptance bound to the complete
         * unresolved-for-close set. Nothing is re-dispatched. An empty
         * history restores a fresh Admission whose EffectSequence starts
         * at 1, which is the only case where 1 is valid.
         */
        fun restore(
            trace: RuntimeTracePort,
            host: RuntimeHostBoundary,
            newRunId: RuntimeRunId = RuntimeRunId.generate(),
            monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000L },
        ): RuntimeEffectExecutor {
            val gate = DurableDispatchGate(trace, host, newRunId)
            val replayed = gate.restoreLedger()
            require(newRunId !in replayed.historyRunIds) {
                "Restart RunId $newRunId already appears in Trace history; " +
                    "a renewed Run identity is required."
            }
            val admission = RuntimeAdmission(
                PipelineState(
                    runId = newRunId,
                    dispatchLedger = replayed.dispatchLedger,
                    nextEffectSequence = replayed.nextEffectSequence,
                    dispatchWatermark = replayed.dispatchWatermark,
                    dispatchResolutions = replayed.dispatchResolutions,
                    consumedRiskApprovalIds = replayed.consumedRiskApprovalIds,
                ),
                riskAcceptanceVerifier = gate.riskAcceptanceVerifier(),
                monotonicMillis = monotonicMillis,
            )
            return RuntimeEffectExecutor(admission, gate)
        }
    }
}
