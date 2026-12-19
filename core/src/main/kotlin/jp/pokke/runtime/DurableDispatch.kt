package jp.pokke.runtime

/**
 * Storage-neutral durable Trace/EventStore port. Trace/EventStore is the sole
 * authoritative history for dispatch; there is no second Dispatcher journal.
 * The in-memory [PipelineState.dispatchLedger] is only a projection that must
 * be reconstructible by replaying this history (see [DispatchLedgerReplay]).
 *
 * Boundary, stated explicitly so durability is never faked:
 * - [RuntimeAdmission.admit] does NOT append to this port. Admission state
 *   transitions themselves are not durably recorded by this slice.
 * - An Effect may be executed only through [DurableDispatchGate], which
 *   requires a COMMITTED DispatchStarted append first. Executing an Effect
 *   returned by admit() without the gate makes no durability claim.
 * - EventType/schema/upcast, ArtifactStore, and real Provider durability
 *   (crash/power-loss) are undecided/separately gated and are not fixed here.
 *   A Fake/in-memory port proves JVM contract behaviour only.
 */
interface RuntimeTracePort {
    fun appendDispatchStarted(record: DispatchStartedRecord): TraceAppendResult
    fun appendDispatchOutcome(record: DispatchOutcomeRecord): TraceAppendResult
    fun appendDispatchResolution(record: DispatchResolutionRecord): TraceAppendResult
    fun appendRiskAcceptance(record: RiskAcceptanceRecord): TraceAppendResult

    /** True only if this exact record exists in the authoritative history. */
    fun verifyRiskAcceptance(record: RiskAcceptanceRecord): Boolean

    /** Full dispatch history in append order, for restart replay. */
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

data class DispatchStartedRecord(
    val effectSequence: Long,
    val kind: String,
    val runId: RuntimeRunId,
    val admissionOrdinal: Long? = null,
    val effectIndex: Int? = null,
) {
    init {
        require(effectSequence > 0)
        require(kind.isNotBlank())
    }
}

data class DispatchOutcomeRecord(
    val effectSequence: Long,
    val outcome: DispatchOutcome,
    val runId: RuntimeRunId,
) {
    init { require(effectSequence > 0) }
}

data class DispatchResolutionRecord(
    val effectSequence: Long,
    val runId: RuntimeRunId,
) {
    init { require(effectSequence > 0) }
}

data class DispatchHistory(
    val started: List<DispatchStartedRecord> = emptyList(),
    val outcomes: List<DispatchOutcomeRecord> = emptyList(),
    val resolutions: List<DispatchResolutionRecord> = emptyList(),
    val riskAcceptances: List<RiskAcceptanceRecord> = emptyList(),
) {
    /** Started records with no Outcome, or an UNKNOWN Outcome and no Resolution. */
    fun unresolvedStarted(): List<DispatchStartedRecord> {
        val outcomeBySeq = outcomes.associateBy { it.effectSequence }
        val resolved = resolutions.map { it.effectSequence }.toSet()
        return started.filter { record ->
            val outcome = outcomeBySeq[record.effectSequence]
            outcome == null ||
                (outcome.outcome == DispatchOutcome.UNKNOWN &&
                    record.effectSequence !in resolved)
        }
    }
}

data class ReplayedDispatchLedger(
    val dispatchLedger: List<DispatchRecord>,
    val dispatchWatermark: Long,
    val nextEffectSequence: Long,
)

/**
 * Deterministic replay of the authoritative dispatch history into the
 * in-memory ledger projection. Fails closed (throws) on any inconsistency:
 * duplicate/gapped EffectSequence, Outcome/Resolution for an unstarted
 * sequence, duplicate Outcome/Resolution, or Resolution without a prior
 * UNKNOWN Outcome. A Started record without Outcome restores as
 * UNKNOWN_UNRESOLVED and is never automatically redispatched.
 */
object DispatchLedgerReplay {
    fun replay(history: DispatchHistory): ReplayedDispatchLedger {
        val started = history.started.sortedBy { it.effectSequence }
        started.forEachIndexed { index, record ->
            require(record.effectSequence == index + 1L) {
                "Dispatch history EffectSequence must be contiguous from 1; " +
                    "gap/duplicate at ${record.effectSequence}."
            }
        }
        val startedSeqs = started.map { it.effectSequence }.toSet()
        val outcomeBySeq = mutableMapOf<Long, DispatchOutcomeRecord>()
        for (outcome in history.outcomes) {
            require(outcome.effectSequence in startedSeqs) {
                "Outcome for unstarted EffectSequence ${outcome.effectSequence}."
            }
            require(outcomeBySeq.put(outcome.effectSequence, outcome) == null) {
                "Duplicate Outcome for EffectSequence ${outcome.effectSequence}."
            }
        }
        val resolvedSeqs = mutableSetOf<Long>()
        for (resolution in history.resolutions) {
            require(resolution.effectSequence in startedSeqs) {
                "Resolution for unstarted EffectSequence ${resolution.effectSequence}."
            }
            require(outcomeBySeq[resolution.effectSequence]?.outcome == DispatchOutcome.UNKNOWN) {
                "Resolution without UNKNOWN Outcome for ${resolution.effectSequence}."
            }
            require(resolvedSeqs.add(resolution.effectSequence)) {
                "Duplicate Resolution for EffectSequence ${resolution.effectSequence}."
            }
        }
        val ledger = started.map { record ->
            val status = when {
                record.effectSequence in resolvedSeqs -> DispatchRecordStatus.RESOLVED
                outcomeBySeq[record.effectSequence] == null ->
                    DispatchRecordStatus.UNKNOWN_UNRESOLVED
                outcomeBySeq[record.effectSequence]?.outcome == DispatchOutcome.UNKNOWN ->
                    DispatchRecordStatus.UNKNOWN_UNRESOLVED
                else -> DispatchRecordStatus.REPORTED
            }
            DispatchRecord(
                record.effectSequence, record.kind, status,
                admissionOrdinal = record.admissionOrdinal,
                effectIndex = record.effectIndex,
            )
        }
        var watermark = 0L
        while (ledger.any {
                it.effectSequence == watermark + 1 &&
                    it.effectSequence in outcomeBySeq
            }
        ) {
            watermark++
        }
        return ReplayedDispatchLedger(
            dispatchLedger = ledger,
            dispatchWatermark = watermark,
            nextEffectSequence = (started.lastOrNull()?.effectSequence ?: 0L) + 1,
        )
    }
}

sealed interface DurableDispatchResult {
    data class Executed(val observation: RuntimeIngress?) : DurableDispatchResult
    /** DispatchStarted was not durably committed; the Effect was NOT executed. */
    data object NotCommitted : DurableDispatchResult
    /** Commit outcome unknown; the Effect was NOT executed. No blind retry. */
    data object CommitUnknown : DurableDispatchResult
}

/**
 * Gate enforcing: no external Effect execution before its DispatchStarted
 * record is durably committed to Trace/EventStore. Ordinary exceptions from
 * the port are CommitUnknown (fail closed); JVM Error propagates. After
 * execution the caller must record the Outcome via [recordOutcome]; the gate
 * never fabricates an Outcome, and an unrecorded Outcome restores as
 * DispatchUnknown on restart.
 */
class DurableDispatchGate(
    private val trace: RuntimeTracePort,
    private val host: RuntimeHostBoundary,
) {
    fun dispatch(
        record: DispatchStartedRecord,
        effect: RuntimeEffect,
    ): DurableDispatchResult {
        val result = try {
            trace.appendDispatchStarted(record)
        } catch (failure: Exception) {
            return DurableDispatchResult.CommitUnknown
        }
        return when (result) {
            TraceAppendResult.COMMITTED ->
                DurableDispatchResult.Executed(host.execute(effect))
            TraceAppendResult.NOT_COMMITTED -> DurableDispatchResult.NotCommitted
            TraceAppendResult.UNKNOWN -> DurableDispatchResult.CommitUnknown
        }
    }

    fun recordOutcome(record: DispatchOutcomeRecord): TraceAppendResult =
        try {
            trace.appendDispatchOutcome(record)
        } catch (failure: Exception) {
            TraceAppendResult.UNKNOWN
        }

    fun recordResolution(record: DispatchResolutionRecord): TraceAppendResult =
        try {
            trace.appendDispatchResolution(record)
        } catch (failure: Exception) {
            TraceAppendResult.UNKNOWN
        }

    /** Independent verification for EmergencyClose; exceptions fail closed. */
    fun verifyRiskAcceptance(record: RiskAcceptanceRecord): Boolean =
        try {
            trace.verifyRiskAcceptance(record)
        } catch (failure: Exception) {
            false
        }

    /** Restart restore of the ledger projection. No re-dispatch. */
    fun restoreLedger(): ReplayedDispatchLedger =
        DispatchLedgerReplay.replay(trace.loadDispatchHistory())

    fun restoreUnresolved(): List<DispatchRecord> =
        restoreLedger().dispatchLedger.filter {
            it.status == DispatchRecordStatus.UNKNOWN_UNRESOLVED
        }
}
