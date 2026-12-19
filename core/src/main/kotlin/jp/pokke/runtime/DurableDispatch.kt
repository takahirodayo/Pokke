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
 */
object DispatchLedgerReplay {
    fun replay(history: DispatchHistory): ReplayedDispatchLedger {
        val ledger = mutableListOf<DispatchRecord>()
        val bySequence = mutableMapOf<Long, Int>()
        val seenEffectIdentities = mutableSetOf<DispatchTarget>()
        val resolutions = mutableListOf<DispatchResolutionRecord>()
        val riskApprovals = mutableMapOf<String, RiskAcceptanceRecord>()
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
}

/**
 * Gate enforcing: no external Effect execution before its DispatchStarted
 * record is durably committed to Trace/EventStore, and the record must be
 * the exact identity of the Effect (Run/Epoch/EffectId/EffectSequence/kind).
 * Ordinary port exceptions are CommitUnknown (fail closed); JVM Error
 * propagates. Outcome recording is explicit via [recordOutcome]; the gate
 * never fabricates one.
 */
class DurableDispatchGate(
    private val trace: RuntimeTracePort,
    private val host: RuntimeHostBoundary,
) {
    fun dispatch(
        record: DispatchStartedRecord,
        effect: RuntimeEffect,
    ): DurableDispatchResult {
        if (!matches(record, effect)) return DurableDispatchResult.BindingMismatch
        val result = try {
            trace.appendDispatchStarted(record)
        } catch (failure: Exception) {
            return DurableDispatchResult.CommitUnknown
        }
        return when (result) {
            TraceAppendResult.COMMITTED -> try {
                DurableDispatchResult.Executed(host.execute(effect))
            } catch (failure: Exception) {
                DurableDispatchResult.HostFailedUnknown(
                    failure::class.simpleName ?: "Exception"
                )
            }
            TraceAppendResult.NOT_COMMITTED -> DurableDispatchResult.NotCommitted
            TraceAppendResult.UNKNOWN -> DurableDispatchResult.CommitUnknown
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
            (epoch.runId == null || epoch.runId == record.target.runId)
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

    /**
     * Records a RiskAcceptance fact. Authority path: an authorised human
     * acceptance flow creates the typed record and appends it here (or via
     * the Trace port) BEFORE EmergencyClose; [verifyRiskAcceptance] then
     * confirms this exact record exists. A self-asserted, unrecorded record
     * never verifies.
     */
    fun recordRiskAcceptance(record: RiskAcceptanceRecord): TraceAppendResult =
        try {
            trace.appendRiskAcceptance(record)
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

    /** Verifier adapter binding the exact record + context for RuntimeAdmission. */
    fun riskAcceptanceVerifier(): RiskAcceptanceVerifier =
        RiskAcceptanceVerifier { record, context ->
            val ok = verifyRiskAcceptance(record) &&
                record.targetEpoch == context.targetEpoch &&
                record.closeOperationId == context.closeOperationId &&
                record.unresolvedEffectSequences == context.unresolvedEffectSequences &&
                context.nowMillis in record.issuedAtMillis until record.expiresAtMillis
            RiskAcceptanceVerification(
                verified = ok,
                approvalId = record.approvalId,
                canonicalHash = record.canonicalHash,
                actorId = record.actorId,
            )
        }

    /** Restart restore of the ledger projection. No re-dispatch. */
    fun restoreLedger(): ReplayedDispatchLedger =
        DispatchLedgerReplay.replay(trace.loadDispatchHistory())

    fun restoreUnresolved(): List<DispatchRecord> =
        restoreLedger().dispatchLedger.filter {
            it.status == DispatchRecordStatus.UNKNOWN_UNRESOLVED
        }
}

data class RuntimeExecutionResult(
    val admissionResult: RuntimeAdmissionResult,
    val dispatchResults: List<DurableDispatchResult> = emptyList(),
    /** Outcome append result per executed/unknown dispatch, same order. */
    val outcomeAppendResults: List<TraceAppendResult> = emptyList(),
    /** Results of recursively admitting host observations. */
    val observationResults: List<RuntimeExecutionResult> = emptyList(),
)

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
 */
class RuntimeEffectExecutor(
    private val admission: RuntimeAdmission,
    private val gate: DurableDispatchGate,
) {
    fun admitAndExecute(ingress: RuntimeIngress): RuntimeExecutionResult {
        val result = admission.admit(ingress)
        return executeAdmitted(result)
    }

    fun executeAdmitted(result: RuntimeAdmissionResult): RuntimeExecutionResult {
        val dispatchResults = mutableListOf<DurableDispatchResult>()
        val outcomeAppends = mutableListOf<TraceAppendResult>()
        val observations = mutableListOf<RuntimeExecutionResult>()
        for (effect in result.effects) {
            val ledgerRecord = admission.snapshot().dispatchLedger.firstOrNull {
                it.admissionOrdinal == effectIdOf(effect).ordinal.value &&
                    it.effectIndex == effectIdOf(effect).index
            }
            val target = ledgerRecord?.target
            if (ledgerRecord == null || target == null) {
                dispatchResults += DurableDispatchResult.BindingMismatch
                continue
            }
            val dispatchResult = gate.dispatch(
                DispatchStartedRecord(target, ledgerRecord.kind), effect,
            )
            dispatchResults += dispatchResult
            val outcome = when (dispatchResult) {
                is DurableDispatchResult.Executed -> DispatchOutcome.DISPATCHED
                is DurableDispatchResult.HostFailedUnknown -> DispatchOutcome.UNKNOWN
                else -> null
            }
            if (outcome != null) {
                val append = gate.recordOutcome(DispatchOutcomeRecord(target, outcome))
                outcomeAppends += append
                if (append == TraceAppendResult.COMMITTED) {
                    admission.admit(RuntimeIngress.EffectDispatchReported(target, outcome))
                }
                // NOT_COMMITTED/UNKNOWN outcome append: surfaced above; the
                // ledger stays pending and restart restores DispatchUnknown.
            }
            if (dispatchResult is DurableDispatchResult.Executed) {
                dispatchResult.observation?.let { observations += admitAndExecute(it) }
            }
        }
        return RuntimeExecutionResult(result, dispatchResults, outcomeAppends, observations)
    }

    private fun effectIdOf(effect: RuntimeEffect): EffectId = when (effect) {
        is RuntimeEffect.Open -> effect.effectId
        is RuntimeEffect.Generate -> effect.effectId
        is RuntimeEffect.Cancel -> effect.effectId
        is RuntimeEffect.RecreateConversation -> effect.effectId
        is RuntimeEffect.Close -> effect.effectId
    }
}
