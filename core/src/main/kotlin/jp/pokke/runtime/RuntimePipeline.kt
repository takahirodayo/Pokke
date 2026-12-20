package jp.pokke.runtime

/**
 * Immutable JVM-side state model for the v0.5 Runtime pipeline.
 *
 * This reducer owns protocol/state decisions only. Admission serialization and bounded
 * ingress/delivery dispatchers are separate orchestration concerns and must not be
 * implemented by calling SDK APIs or observers from this reducer.
 */
/**
 * Structural Epoch ID: exactly `(runId, localSequence)`; see
 * [RuntimeIdAllocator]. Internal constructor: outside this module only the
 * allocator can mint one.
 */
class RuntimeEpochId internal constructor(val runId: RuntimeRunId, val localSequence: Long) {
    init { require(localSequence > 0) { "localSequence must be positive." } }
    override fun equals(other: Any?): Boolean =
        other is RuntimeEpochId && runId == other.runId && localSequence == other.localSequence
    override fun hashCode(): Int = 31 * runId.hashCode() + localSequence.hashCode()
    override fun toString(): String = "RuntimeEpochId(runId=$runId, localSequence=$localSequence)"
}

/**
 * Monotonic identity of one state-committing Admission decision.
 *
 * Only the reducer mints ordinals. The internal constructor keeps callers from
 * forging an ordinal (and therefore a DeliveryId or EffectId) in another module;
 * callers may still read and compare ordinals returned to them.
 */
@JvmInline
value class AdmissionOrdinal internal constructor(val value: Long) {
    init { require(value > 0) }
}

/**
 * Correlation identity of one Effect emitted by an Admission transition.
 *
 * The ordinal identifies the emitting transition and [index] distinguishes
 * multiple Effects from that same transition, so uniqueness is structural and
 * needs no unbounded seen-ID set.
 */
class EffectId internal constructor(
    val ordinal: AdmissionOrdinal,
    val index: Int,
) {
    init { require(index >= 0) }
    override fun equals(other: Any?): Boolean =
        other is EffectId && ordinal == other.ordinal && index == other.index
    override fun hashCode(): Int = 31 * ordinal.hashCode() + index
    override fun toString(): String = "EffectId(ordinal=${ordinal.value}, index=$index)"
}

/**
 * Identity of one observer delivery, derived from the AdmissionOrdinal of the
 * SdkEventObserved transition that created it. Callers never supply it.
 */
class DeliveryId internal constructor(val ordinal: AdmissionOrdinal) {
    override fun equals(other: Any?): Boolean =
        other is DeliveryId && ordinal == other.ordinal
    override fun hashCode(): Int = ordinal.hashCode()
    override fun toString(): String = "DeliveryId(ordinal=${ordinal.value})"
}

enum class PipelinePhase {
    CLOSED,
    INITIALIZING,
    READY,
    GENERATING,
    CANCELLING,
    TERMINAL_DELIVERY_PENDING,
    RESET_REQUIRED,
    CLOSING,
    FAULTED,
}

/** Resource axis: Engine/Conversation resource lifecycle. */
enum class ResourcePhase { CLOSED, INITIALIZING, OPEN, CLOSING, FAULTED }

/** Generation axis, orthogonal to [ResourcePhase]. */
enum class GenerationPhase { READY, GENERATING, CANCELLING, TERMINAL_DELIVERY_PENDING, RESET_REQUIRED, NONE }

enum class DispatchOutcome { DISPATCHED, FAILED, UNKNOWN }
enum class DispatchRecordStatus {
    PENDING_REPORT,
    /** Outcome DISPATCHED reported; preserved distinctly from FAILED. */
    DISPATCHED,
    /** Outcome FAILED (confirmed not dispatched) reported. */
    FAILED,
    UNKNOWN_UNRESOLVED,
    RESOLVED_CONFIRMED_DISPATCHED,
    RESOLVED_CONFIRMED_NOT_DISPATCHED,
}

enum class ResolutionClassification {
    CONFIRMED_DISPATCHED,
    CONFIRMED_NOT_DISPATCHED,
    /** Evidence insufficient: stays UNKNOWN_UNRESOLVED, no capacity release. */
    STILL_UNKNOWN,
}

/**
 * Full target binding of one dispatched Effect: Run + Epoch + EffectId
 * (AdmissionOrdinal/index) + EffectSequence. Callbacks (Outcome/Resolution)
 * must present the exact target; sequence alone never identifies an Effect
 * across Runs/Epochs.
 */
data class DispatchTarget(
    val runId: RuntimeRunId,
    val epoch: RuntimeEpochId,
    val effectOrdinal: Long,
    val effectIndex: Int,
    val effectSequence: Long,
) {
    init {
        require(effectOrdinal > 0)
        require(effectIndex >= 0)
        require(effectSequence > 0)
        require(epoch.runId == runId) {
            "DispatchTarget epoch Run does not match target Run."
        }
    }
    val effectId: EffectId get() = EffectId(AdmissionOrdinal(effectOrdinal), effectIndex)
}

internal fun canonicalSha256Hex(canonical: String): String =
    java.security.MessageDigest.getInstance("SHA-256")
        .digest(canonical.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

/**
 * Durable Resolution fact for a DispatchUnknown (DR-03/DR-01): classification
 * (including STILL_UNKNOWN), ResolutionId, actor/Acceptance identity, exact
 * target tuple, reason, EvidenceRefs, and a canonical content hash that is
 * verified at construction, so a tampered copy cannot be built. A confirmed
 * resolution never auto re-dispatches, including CONFIRMED_NOT_DISPATCHED.
 */
data class DispatchResolutionRecord(
    val resolutionId: String,
    val target: DispatchTarget,
    val classification: ResolutionClassification,
    val actorId: String,
    val acceptanceId: String,
    val reason: String,
    val evidenceRefs: List<String>,
    val canonicalHash: String,
) {
    init {
        require(resolutionId.isNotBlank())
        require(actorId.isNotBlank())
        require(acceptanceId.isNotBlank())
        require(reason.isNotBlank())
        require(evidenceRefs.isNotEmpty() && evidenceRefs.all { it.isNotBlank() })
        require(canonicalHash == computeCanonicalHash(
            resolutionId, target, classification, actorId, acceptanceId, reason, evidenceRefs,
        )) { "Resolution canonicalHash does not match its content." }
    }

    companion object {
        fun create(
            resolutionId: String,
            target: DispatchTarget,
            classification: ResolutionClassification,
            actorId: String,
            acceptanceId: String,
            reason: String,
            evidenceRefs: List<String>,
        ): DispatchResolutionRecord = DispatchResolutionRecord(
            resolutionId, target, classification, actorId, acceptanceId, reason, evidenceRefs,
            computeCanonicalHash(
                resolutionId, target, classification, actorId, acceptanceId, reason, evidenceRefs,
            ),
        )

        fun computeCanonicalHash(
            resolutionId: String,
            target: DispatchTarget,
            classification: ResolutionClassification,
            actorId: String,
            acceptanceId: String,
            reason: String,
            evidenceRefs: List<String>,
        ): String = canonicalSha256Hex(
            listOf(
                "resolution-v1", resolutionId, target.runId.value,
                target.epoch.runId.value, target.epoch.localSequence.toString(),
                target.effectOrdinal.toString(), target.effectIndex.toString(),
                target.effectSequence.toString(), classification.name,
                actorId, acceptanceId, reason, evidenceRefs.joinToString(","),
            ).joinToString("|")
        )
    }
}

/**
 * One Effect/Dispatch ledger entry. This ledger is separate from the Observer
 * Delivery ledger ([PipelineState.pendingDeliveries]); the two are never mixed.
 */
data class DispatchRecord(
    val effectSequence: Long,
    val kind: String,
    val status: DispatchRecordStatus = DispatchRecordStatus.PENDING_REPORT,
    /** AdmissionOrdinal of the emitting transition; null only for replayed legacy records. */
    val admissionOrdinal: Long? = null,
    val effectIndex: Int? = null,
    /** Run/Epoch binding of the Effect; null only for replayed legacy records. */
    val runId: RuntimeRunId? = null,
    val epoch: RuntimeEpochId? = null,
    /** Reported Outcome, preserved (DISPATCHED vs FAILED vs UNKNOWN). */
    val outcome: DispatchOutcome? = null,
    val resolutionClassification: ResolutionClassification? = null,
    val resolutionId: String? = null,
) {
    /** Exact callback target, or null for a legacy record without binding. */
    val target: DispatchTarget?
        get() = if (runId != null && epoch != null && admissionOrdinal != null && effectIndex != null) {
            DispatchTarget(runId, epoch, admissionOrdinal, effectIndex, effectSequence)
        } else {
            null
        }
}

/**
 * Typed one-shot Approval deadline (DR-01): validity is fixed at exactly
 * five minutes of ProcessRun-monotonic time from issuance, bound to the
 * issuing Run. Callers supply only the Run and the monotonic issuance
 * instant; expiry is derived, so no caller can mint a longer (or shorter)
 * TTL, and wall-clock changes cannot extend or shorten validity. A
 * deadline from a previous Run is never valid in a new Run (monotonic
 * readings are not comparable across processes). The window is
 * [issuedMonotonicMillis, expiresMonotonicMillis); exactly at expiry is
 * expired.
 *
 * Issuance trust boundary: this constructor is public and
 * [issuedMonotonicMillis] is caller-supplied. The Runtime slice proves
 * only the five-minute width, the Run binding, and that consumption
 * happens inside the window; it cannot prove the issuance instant is
 * the moment of actual Human acceptance, and it does not reject a
 * future-dated issuance at construction or record time (such a deadline
 * simply is not yet valid, and becomes valid when monotonic time reaches
 * it). A trusted Approval issuer -- a separate authentication/issuance
 * boundary, not this slice -- must sample the same ProcessRun monotonic
 * clock at the moment of Human acceptance, bind that RunId and instant
 * into the deadline, never future-date it, and record the acceptance
 * immediately. Until that issuer exists and is verified, "the five
 * minutes start at actual acceptance" is an unverified integration
 * gate, not a Runtime guarantee.
 */
data class RiskAcceptanceDeadline(
    val runId: RuntimeRunId,
    val issuedMonotonicMillis: Long,
) {
    init {
        require(issuedMonotonicMillis <= Long.MAX_VALUE - TTL_MILLIS) {
            "RiskAcceptance issuance is too large to add the fixed TTL."
        }
    }

    val expiresMonotonicMillis: Long get() = issuedMonotonicMillis + TTL_MILLIS

    operator fun contains(monotonicMillis: Long): Boolean =
        monotonicMillis >= issuedMonotonicMillis &&
            monotonicMillis < expiresMonotonicMillis

    companion object {
        /** Fixed RiskAcceptance TTL: five minutes, not caller-configurable. */
        const val TTL_MILLIS: Long = 5L * 60L * 1_000L
    }
}

/**
 * Independent human RiskAcceptance fact for EmergencyClose. This is not a
 * free-form approval string: it binds the authenticated actor, the exact
 * target epoch/close operation, and the exact set of unresolved
 * EffectSequences being accepted, with reason and evidence references.
 * [RuntimeAdmission] additionally requires an independent verifier to confirm
 * this record exists in the authoritative Trace/EventStore before the
 * Reducer binding check is allowed to accept the close. The Reducer alone
 * validates binding only; it cannot prove the record was ever recorded.
 */
data class RiskAcceptanceRecord(
    val approvalId: String,
    /** Human Acceptance identity (DR-01), distinct from the Approval id. */
    val acceptanceId: String,
    /** Resolution/decision this acceptance belongs to. */
    val resolutionId: String,
    val actorId: String,
    val targetEpoch: RuntimeEpochId,
    val closeOperationId: OperationId,
    val unresolvedEffectSequences: Set<Long>,
    val reason: String,
    val evidenceRefs: List<String>,
    /** Fixed five-minute one-shot Approval deadline (DR-01 TTL). */
    val deadline: RiskAcceptanceDeadline,
    /** Fresh reauthentication binding reference (DR-02), verified by the verifier. */
    val reauthenticationRef: String,
    val canonicalHash: String,
) {
    init {
        require(approvalId.isNotBlank())
        require(acceptanceId.isNotBlank())
        require(resolutionId.isNotBlank())
        require(actorId.isNotBlank())
        require(unresolvedEffectSequences.isNotEmpty())
        require(unresolvedEffectSequences.all { it > 0 })
        require(reason.isNotBlank())
        require(evidenceRefs.isNotEmpty() && evidenceRefs.all { it.isNotBlank() })
        require(reauthenticationRef.isNotBlank())
        require(canonicalHash == computeCanonicalHash(
            approvalId, acceptanceId, resolutionId, actorId, targetEpoch, closeOperationId,
            unresolvedEffectSequences, reason, evidenceRefs,
            deadline, reauthenticationRef,
        )) { "RiskAcceptance canonicalHash does not match its content." }
    }

    companion object {
        fun create(
            approvalId: String,
            acceptanceId: String,
            resolutionId: String,
            actorId: String,
            targetEpoch: RuntimeEpochId,
            closeOperationId: OperationId,
            unresolvedEffectSequences: Set<Long>,
            reason: String,
            evidenceRefs: List<String>,
            deadline: RiskAcceptanceDeadline,
            reauthenticationRef: String,
        ): RiskAcceptanceRecord = RiskAcceptanceRecord(
            approvalId, acceptanceId, resolutionId, actorId, targetEpoch, closeOperationId,
            unresolvedEffectSequences, reason, evidenceRefs,
            deadline, reauthenticationRef,
            computeCanonicalHash(
                approvalId, acceptanceId, resolutionId, actorId, targetEpoch, closeOperationId,
                unresolvedEffectSequences, reason, evidenceRefs,
                deadline, reauthenticationRef,
            ),
        )

        fun computeCanonicalHash(
            approvalId: String,
            acceptanceId: String,
            resolutionId: String,
            actorId: String,
            targetEpoch: RuntimeEpochId,
            closeOperationId: OperationId,
            unresolvedEffectSequences: Set<Long>,
            reason: String,
            evidenceRefs: List<String>,
            deadline: RiskAcceptanceDeadline,
            reauthenticationRef: String,
        ): String = canonicalSha256Hex(
            listOf(
                "risk-acceptance-v1", approvalId, acceptanceId, resolutionId, actorId,
                targetEpoch.runId.value, targetEpoch.localSequence.toString(),
                closeOperationId.runId.value, closeOperationId.localSequence.toString(),
                unresolvedEffectSequences.sorted().joinToString(","),
                reason, evidenceRefs.joinToString(","),
                deadline.runId.value, deadline.issuedMonotonicMillis.toString(),
                deadline.expiresMonotonicMillis.toString(),
                RiskAcceptanceDeadline.TTL_MILLIS.toString(), reauthenticationRef,
            ).joinToString("|")
        )
    }
}

enum class OperationState { PENDING, SUCCEEDED, FAILED }

data class DeliveryTicket(
    val id: DeliveryId,
    val epoch: RuntimeEpochId,
    val generationId: GenerationId,
    val event: GenerationEvent,
)

data class PipelineState(
    val phase: PipelinePhase = PipelinePhase.CLOSED,
    val epoch: RuntimeEpochId? = null,
    /** The most recently invalidated epoch is retained to prevent accidental reuse. */
    val invalidatedEpoch: RuntimeEpochId? = null,
    val model: ModelRef? = null,
    val openingOperationId: OperationId? = null,
    val closingOperationId: OperationId? = null,
    val activeGenerationId: GenerationId? = null,
    val startedObserved: Boolean = false,
    /** SDK observation is retained independently from observer delivery outcome. */
    val terminalObservation: GenerationEvent? = null,
    val pendingDeliveries: List<DeliveryTicket> = emptyList(),
    val invalidatedGenerationId: GenerationId? = null,
    val failure: RuntimeFailure? = null,
    /** IDs remain reserved for the full Runtime lifecycle, including after close/reopen. */
    val seenEpochIds: Set<RuntimeEpochId> = emptySet(),
    val seenOperationIds: Set<OperationId> = emptySet(),
    val seenGenerationIds: Set<GenerationId> = emptySet(),
    /**
     * Next ordinal to mint. Retained across close/reopen for the whole Admission
     * instance lifetime so IDs are never reused after an epoch ends.
     */
    val nextAdmissionOrdinal: AdmissionOrdinal = AdmissionOrdinal(1),
    /** Set once Long.MAX_VALUE has been minted; further consumption fails closed. */
    val admissionOrdinalExhausted: Boolean = false,
    /** Run identity for structural IDs; renewed only on process restart. */
    val runId: RuntimeRunId = RuntimeRunId("run-local"),
    /** First fault wins; never overwritten by later faults. */
    val primaryFault: RuntimeFailure? = null,
    /** Best-effort diagnostic absorption count, saturating. Not guaranteed to
     * survive restart; unpersisted diagnostics are never treated as persisted. */
    val diagnosticAbsorbedCount: Int = 0,
    /**
     * Effect/Dispatch ledger, separate from Observer pendingDeliveries.
     * This is an in-memory projection only, NOT the authoritative history:
     * Trace/EventStore (via RuntimeTracePort) is the sole source of truth.
     * RuntimeAdmission.admit() does not durably append transitions; an Effect
     * must not be executed until its DispatchStarted record is durably
     * committed through DurableDispatchGate. Without that gate, no durability
     * or restart-recovery claim is made for this ledger.
     */
    val dispatchLedger: List<DispatchRecord> = emptyList(),
    val nextEffectSequence: Long = 1,
    /**
     * Watermark: the largest EffectSequence such that every sequence up to it has
     * had its Dispatch result report accepted. DispatchUnknown also advances it
     * (it is reported), but stays pending until Resolution. Watermark advance
     * does not mean execution success, resolution, or pending disappearance.
     */
    val dispatchWatermark: Long = 0,
    /** Operation terminal states are authoritative; notifications only wake waiters. */
    val operationStates: Map<OperationId, OperationState> = emptyMap(),
    /** One-shot RiskAcceptance Approval ids already consumed by EmergencyClose. */
    val consumedRiskApprovalIds: Set<String> = emptySet(),
    /** Accepted Resolution facts, for ResolutionId/hash idempotency checks. */
    val dispatchResolutions: List<DispatchResolutionRecord> = emptyList(),
) {
    val resourcePhase: ResourcePhase
        get() = when (phase) {
            PipelinePhase.CLOSED -> ResourcePhase.CLOSED
            PipelinePhase.INITIALIZING -> ResourcePhase.INITIALIZING
            PipelinePhase.CLOSING -> ResourcePhase.CLOSING
            PipelinePhase.FAULTED -> ResourcePhase.FAULTED
            else -> ResourcePhase.OPEN
        }
    val generationPhase: GenerationPhase
        get() = when (phase) {
            PipelinePhase.READY -> GenerationPhase.READY
            PipelinePhase.GENERATING -> GenerationPhase.GENERATING
            PipelinePhase.CANCELLING -> GenerationPhase.CANCELLING
            PipelinePhase.TERMINAL_DELIVERY_PENDING -> GenerationPhase.TERMINAL_DELIVERY_PENDING
            PipelinePhase.RESET_REQUIRED -> GenerationPhase.RESET_REQUIRED
            else -> GenerationPhase.NONE
        }
    val hasUnresolvedDispatchUnknown: Boolean
        get() = dispatchLedger.any { it.status == DispatchRecordStatus.UNKNOWN_UNRESOLVED }

    /**
     * The single shared unresolved-for-close set (P0-2/P0-3): every Effect
     * whose dispatch result is not yet durably reported and accepted --
     * PENDING_REPORT (emitted, Outcome not reported; the Host may or may
     * not have executed it) and UNKNOWN_UNRESOLVED (reported UNKNOWN, not
     * yet Resolved). Normal Close is barred while this set is non-empty,
     * and EmergencyClose RiskAcceptance must bind exactly this set; no
     * path may look at UNKNOWN_UNRESOLVED alone. Records restored from a
     * previous Run's history are included: an old-Run unresolved record
     * blocks Close in the new Run until Resolution or RiskAcceptance.
     */
    val unresolvedForCloseEffectSequences: Set<Long>
        get() = dispatchLedger
            .filter {
                it.status == DispatchRecordStatus.PENDING_REPORT ||
                    it.status == DispatchRecordStatus.UNKNOWN_UNRESOLVED
            }
            .map { it.effectSequence }
            .toSet()

    val hasUnresolvedForClose: Boolean
        get() = unresolvedForCloseEffectSequences.isNotEmpty()
}

sealed interface RuntimeIngress {
    data class OpenRequested(
        val newEpoch: RuntimeEpochId,
        val operationId: OperationId,
        val model: ModelRef,
        val options: RuntimeOptions = RuntimeOptions(),
    ) : RuntimeIngress

    data class OpenSucceeded(
        val epoch: RuntimeEpochId,
        val operationId: OperationId,
    ) : RuntimeIngress

    data class OpenFailed(
        val epoch: RuntimeEpochId,
        val operationId: OperationId,
        val failure: RuntimeFailure,
    ) : RuntimeIngress

    data class GenerationRequested(
        val epoch: RuntimeEpochId,
        val generationId: GenerationId,
        val request: GenerationRequest,
    ) : RuntimeIngress

    data class CancelRequested(
        val epoch: RuntimeEpochId,
        val generationId: GenerationId,
    ) : RuntimeIngress

    data class SdkEventObserved(
        val epoch: RuntimeEpochId,
        val event: GenerationEvent,
    ) : RuntimeIngress

    data class DeliveryAcknowledged(
        val epoch: RuntimeEpochId,
        val deliveryId: DeliveryId,
    ) : RuntimeIngress

    data class DeliveryFailed(
        val epoch: RuntimeEpochId,
        val deliveryId: DeliveryId,
        val failure: RuntimeFailure,
    ) : RuntimeIngress

    data class ConversationResetSucceeded(
        val epoch: RuntimeEpochId,
        val generationId: GenerationId,
        val newEpoch: RuntimeEpochId,
    ) : RuntimeIngress

    data class ConversationResetFailed(
        val epoch: RuntimeEpochId,
        val generationId: GenerationId,
        val failure: RuntimeFailure,
    ) : RuntimeIngress

    data class CloseRequested(
        val epoch: RuntimeEpochId,
        val operationId: OperationId,
    ) : RuntimeIngress

    /**
     * Host reports an Effect dispatch result against the exact target tuple
     * (Run/Epoch/EffectId/EffectSequence). UNKNOWN keeps the record pending.
     * A previous-Run target is StaleRun; a wrong-Epoch target is StaleEpoch.
     */
    data class EffectDispatchReported(
        val target: DispatchTarget,
        val outcome: DispatchOutcome,
    ) : RuntimeIngress

    /**
     * Human-accepted Resolution fact of a DispatchUnknown. Never auto
     * re-dispatches, including CONFIRMED_NOT_DISPATCHED. STILL_UNKNOWN keeps
     * the record UNKNOWN_UNRESOLVED with no capacity release.
     */
    data class DispatchResolved(val resolution: DispatchResolutionRecord) : RuntimeIngress

    /** Emergency close: only with a bound, independently verified RiskAcceptanceRecord. */
    data class EmergencyCloseRequested(
        val epoch: RuntimeEpochId,
        val operationId: OperationId,
        val riskAcceptance: RiskAcceptanceRecord,
    ) : RuntimeIngress

    /** Terminal observation missing; detected without fabricating an SDK event. */
    data class TerminalObservationMissing(
        val epoch: RuntimeEpochId,
        val generationId: GenerationId,
    ) : RuntimeIngress

    data class CloseSucceeded(val operationId: OperationId) : RuntimeIngress
    data class CloseFailed(
        val operationId: OperationId,
        val failure: RuntimeFailure,
    ) : RuntimeIngress
}

enum class AdmissionRejection {
    INVALID_STATE,
    NO_MATCHING_GENERATION,
    ALREADY_REQUESTED,
    DELIVERY_NOT_PENDING,
    DELIVERY_OUT_OF_ORDER,
    IDENTIFIER_REUSED,
    ORDINAL_EXHAUSTED,
    DISPATCH_UNKNOWN_PENDING,
    RISK_ACCEPTANCE_INVALID,
}

/**
 * Effect instructions issued by the Reducer as part of a transition. The Reducer
 * is the sole issuer; Admission only mints EffectIds and returns them.
 * RuntimeOptions/GenerationRequest travel Ingress -> instruction -> Effect -> Host
 * and are never copied into PipelineState.
 */
sealed interface EffectInstruction {
    data class Open(val epoch: RuntimeEpochId, val operationId: OperationId, val model: ModelRef, val options: RuntimeOptions) : EffectInstruction
    data class Generate(val epoch: RuntimeEpochId, val generationId: GenerationId, val request: GenerationRequest) : EffectInstruction
    data class Cancel(val epoch: RuntimeEpochId, val generationId: GenerationId) : EffectInstruction
    data class RecreateConversation(val invalidatedEpoch: RuntimeEpochId, val generationId: GenerationId) : EffectInstruction
    data class Close(val invalidatedEpoch: RuntimeEpochId, val operationId: OperationId) : EffectInstruction
}

sealed interface PipelineAdmission {
    val state: PipelineState
    /** Ordinal consumed by this decision, or null when none was consumed. */
    val admissionOrdinal: AdmissionOrdinal?

    data class Accepted(
        override val state: PipelineState,
        val delivery: DeliveryTicket? = null,
        override val admissionOrdinal: AdmissionOrdinal = AdmissionOrdinal(1),
        val effectInstructions: List<EffectInstruction> = emptyList(),
        val notifications: List<RuntimeOperationNotification> = emptyList(),
    ) : PipelineAdmission

    data class Rejected(
        override val state: PipelineState,
        val reason: AdmissionRejection,
    ) : PipelineAdmission {
        override val admissionOrdinal: AdmissionOrdinal? = null
    }

    /** Late callbacks from an invalidated or superseded epoch are state-neutral. */
    data class StaleEpoch(override val state: PipelineState) : PipelineAdmission {
        override val admissionOrdinal: AdmissionOrdinal? = null
    }

    /** Callback from a previous Runtime run; state-neutral. */
    data class StaleRun(override val state: PipelineState) : PipelineAdmission {
        override val admissionOrdinal: AdmissionOrdinal? = null
    }

    /**
     * FAULTED-state absorption of a same-generation late event: state transition
     * fields, PrimaryFault, ordinal, EffectSequence, pending and watermark are
     * unchanged; only the saturating diagnostic counter may increase.
     */
    data class Absorbed(override val state: PipelineState) : PipelineAdmission {
        override val admissionOrdinal: AdmissionOrdinal? = null
    }

    /** A malformed event within the current epoch fails the pipeline closed. */
    data class ProtocolViolation(
        override val state: PipelineState,
        val failure: RuntimeFailure = RuntimeFailure(RuntimeErrorCode.PROTOCOL_VIOLATION),
        override val admissionOrdinal: AdmissionOrdinal = AdmissionOrdinal(1),
    ) : PipelineAdmission
}

/**
 * Pure transition function. The caller (single Admission processor) assigns ordering and
 * serializes calls. This class has no mutable state, locks, executors, SDK references or
 * observer callbacks.
 */
object RuntimePipelineReducer {
    /**
     * Applies one transition and accounts for its AdmissionOrdinal.
     *
     * Accepted and state-committing ProtocolViolation decisions consume the
     * current ordinal exactly once; Rejected and StaleEpoch decisions consume
     * none and return the input state unchanged. Overflow never wraps or
     * reuses an ordinal: once exhausted, consuming transitions fail closed.
     */
    fun reduce(state: PipelineState, ingress: RuntimeIngress): PipelineAdmission {
        val ordinal = state.nextAdmissionOrdinal
        val decision = reduceTransition(state, ingress, ordinal)
        return when (decision) {
            is PipelineAdmission.Accepted -> {
                if (state.admissionOrdinalExhausted) {
                    PipelineAdmission.Rejected(state, AdmissionRejection.ORDINAL_EXHAUSTED)
                } else {
                    decision.copy(
                        state = appendDispatchLedger(decision, ordinal).copy(
                            nextAdmissionOrdinal = nextOrdinal(ordinal),
                            admissionOrdinalExhausted = ordinal.value == Long.MAX_VALUE,
                        ),
                        admissionOrdinal = ordinal,
                    )
                }
            }
            is PipelineAdmission.ProtocolViolation -> {
                if (state.admissionOrdinalExhausted) {
                    PipelineAdmission.Rejected(state, AdmissionRejection.ORDINAL_EXHAUSTED)
                } else {
                    // ProtocolViolation emits no EffectInstructions, so no
                    // dispatch-ledger records are appended for it.
                    decision.copy(
                        state = decision.state.copy(
                            nextAdmissionOrdinal = nextOrdinal(ordinal),
                            admissionOrdinalExhausted = ordinal.value == Long.MAX_VALUE,
                        ),
                        admissionOrdinal = ordinal,
                    )
                }
            }
            is PipelineAdmission.Rejected,
            is PipelineAdmission.StaleEpoch,
            is PipelineAdmission.StaleRun,
            is PipelineAdmission.Absorbed -> decision
        }
    }

    private fun nextOrdinal(ordinal: AdmissionOrdinal): AdmissionOrdinal =
        if (ordinal.value == Long.MAX_VALUE) ordinal
        else AdmissionOrdinal(ordinal.value + 1)

    private fun appendDispatchLedger(
        decision: PipelineAdmission.Accepted,
        ordinal: AdmissionOrdinal,
    ): PipelineState {
        if (decision.effectInstructions.isEmpty()) return decision.state
        var seq = decision.state.nextEffectSequence
        val records = decision.effectInstructions.mapIndexed { index, instruction ->
            // EffectSequence is minted here, in instruction order, by the
            // Reducer (sole issuer); the Executor/Gate never mint sequences,
            // they read this ledger projection to build DispatchStarted.
            val epoch = when (instruction) {
                is EffectInstruction.Open -> instruction.epoch
                is EffectInstruction.Generate -> instruction.epoch
                is EffectInstruction.Cancel -> instruction.epoch
                is EffectInstruction.RecreateConversation -> instruction.invalidatedEpoch
                is EffectInstruction.Close -> instruction.invalidatedEpoch
            }
            DispatchRecord(
                seq++, instruction::class.simpleName ?: "Effect",
                admissionOrdinal = ordinal.value, effectIndex = index,
                runId = decision.state.runId, epoch = epoch,
            )
        }
        return decision.state.copy(
            dispatchLedger = decision.state.dispatchLedger + records,
            nextEffectSequence = seq,
        )
    }

    private fun ingressRunIds(ingress: RuntimeIngress): List<RuntimeRunId> = when (ingress) {
        is RuntimeIngress.OpenRequested -> listOf(ingress.newEpoch.runId, ingress.operationId.runId)
        is RuntimeIngress.OpenSucceeded -> listOf(ingress.epoch.runId, ingress.operationId.runId)
        is RuntimeIngress.OpenFailed -> listOf(ingress.epoch.runId, ingress.operationId.runId)
        is RuntimeIngress.GenerationRequested -> listOf(ingress.epoch.runId, ingress.generationId.runId)
        is RuntimeIngress.CancelRequested -> listOf(ingress.epoch.runId, ingress.generationId.runId)
        is RuntimeIngress.SdkEventObserved -> listOf(ingress.epoch.runId, ingress.event.generationId.runId)
        is RuntimeIngress.DeliveryAcknowledged -> listOf(ingress.epoch.runId)
        is RuntimeIngress.DeliveryFailed -> listOf(ingress.epoch.runId)
        is RuntimeIngress.ConversationResetSucceeded -> listOf(ingress.epoch.runId, ingress.generationId.runId, ingress.newEpoch.runId)
        is RuntimeIngress.ConversationResetFailed -> listOf(ingress.epoch.runId, ingress.generationId.runId)
        is RuntimeIngress.CloseRequested -> listOf(ingress.epoch.runId, ingress.operationId.runId)
        is RuntimeIngress.EmergencyCloseRequested -> listOf(ingress.epoch.runId, ingress.operationId.runId)
        is RuntimeIngress.TerminalObservationMissing -> listOf(ingress.epoch.runId, ingress.generationId.runId)
        is RuntimeIngress.CloseSucceeded -> listOf(ingress.operationId.runId)
        is RuntimeIngress.CloseFailed -> listOf(ingress.operationId.runId)
        is RuntimeIngress.EffectDispatchReported ->
            listOf(ingress.target.runId, ingress.target.epoch.runId)
        is RuntimeIngress.DispatchResolved ->
            listOf(ingress.resolution.target.runId, ingress.resolution.target.epoch.runId)
    }

    private fun reduceTransition(
        state: PipelineState,
        ingress: RuntimeIngress,
        ordinal: AdmissionOrdinal,
    ): PipelineAdmission {
        if (ingressRunIds(ingress).any { it != state.runId }) {
            // Restart recovery exception (P1-5): an Outcome/Resolution
            // callback whose exact target is a record restored from a
            // previous Run's authoritative history is not stale -- it is
            // the reconciliation path for that old-Run unresolved record.
            // Anything else from a previous Run remains StaleRun, and the
            // exact-target/status checks below still apply.
            val restoredTarget = when (ingress) {
                is RuntimeIngress.EffectDispatchReported -> ingress.target
                is RuntimeIngress.DispatchResolved -> ingress.resolution.target
                else -> null
            }
            val isRestoredRecord = restoredTarget != null &&
                state.dispatchLedger.any { it.target == restoredTarget }
            if (!isRestoredRecord) {
                return PipelineAdmission.StaleRun(state)
            }
        }
        return when (ingress) {
            is RuntimeIngress.OpenRequested -> openRequested(state, ingress)
            is RuntimeIngress.OpenSucceeded -> withEpoch(state, ingress.epoch) {
                if (state.phase != PipelinePhase.INITIALIZING ||
                    state.openingOperationId != ingress.operationId
                ) return@withEpoch protocolFault(state)
                PipelineAdmission.Accepted(
                    state.copy(
                        phase = PipelinePhase.READY,
                        openingOperationId = null,
                        failure = null,
                        operationStates = state.operationStates +
                            (ingress.operationId to OperationState.SUCCEEDED),
                    ),
                    notifications = listOf(
                        RuntimeOperationNotification.Opened(
                            ingress.operationId,
                            state.model ?: error("Accepted OpenSucceeded must retain model."),
                        )
                    ),
                )
            }
            is RuntimeIngress.OpenFailed -> withEpoch(state, ingress.epoch) {
                if (state.phase != PipelinePhase.INITIALIZING ||
                    state.openingOperationId != ingress.operationId
                ) return@withEpoch protocolFault(state)
                PipelineAdmission.Accepted(
                    state.copy(
                        phase = PipelinePhase.FAULTED,
                        openingOperationId = null,
                        failure = state.primaryFault ?: ingress.failure,
                        primaryFault = state.primaryFault ?: ingress.failure,
                        operationStates = state.operationStates +
                            (ingress.operationId to OperationState.FAILED),
                    ),
                    notifications = listOf(
                        RuntimeOperationNotification.OpenFailed(ingress.operationId, ingress.failure)
                    ),
                )
            }
            is RuntimeIngress.GenerationRequested -> withEpoch(state, ingress.epoch) {
                if (state.phase != PipelinePhase.READY || state.activeGenerationId != null) {
                    return@withEpoch PipelineAdmission.Rejected(
                        state,
                        AdmissionRejection.INVALID_STATE,
                    )
                }
                if (ingress.generationId in state.seenGenerationIds) {
                    return@withEpoch PipelineAdmission.Rejected(
                        state,
                        AdmissionRejection.IDENTIFIER_REUSED,
                    )
                }
                PipelineAdmission.Accepted(
                    state.copy(
                        phase = PipelinePhase.GENERATING,
                        activeGenerationId = ingress.generationId,
                        startedObserved = false,
                        terminalObservation = null,
                        pendingDeliveries = emptyList(),
                        invalidatedGenerationId = null,
                        failure = null,
                        seenGenerationIds = state.seenGenerationIds + ingress.generationId,
                    ),
                    effectInstructions = listOf(
                        EffectInstruction.Generate(ingress.epoch, ingress.generationId, ingress.request)
                    ),
                )
            }
            is RuntimeIngress.CancelRequested -> withEpoch(state, ingress.epoch) {
                if (state.activeGenerationId != ingress.generationId) {
                    return@withEpoch PipelineAdmission.Rejected(
                        state,
                        AdmissionRejection.NO_MATCHING_GENERATION,
                    )
                }
                when (state.phase) {
                    PipelinePhase.GENERATING -> PipelineAdmission.Accepted(
                        state.copy(phase = PipelinePhase.CANCELLING),
                        effectInstructions = listOf(
                            EffectInstruction.Cancel(ingress.epoch, ingress.generationId)
                        ),
                    )
                    PipelinePhase.CANCELLING -> PipelineAdmission.Rejected(
                        state,
                        AdmissionRejection.ALREADY_REQUESTED,
                    )
                    else -> PipelineAdmission.Rejected(
                        state,
                        AdmissionRejection.INVALID_STATE,
                    )
                }
            }
            is RuntimeIngress.SdkEventObserved -> sdkEventObserved(state, ingress, ordinal)
            is RuntimeIngress.DeliveryAcknowledged -> deliveryAcknowledged(state, ingress)
            is RuntimeIngress.DeliveryFailed -> deliveryFailed(state, ingress)
            is RuntimeIngress.ConversationResetSucceeded -> withEpoch(state, ingress.epoch) {
                if (state.phase != PipelinePhase.RESET_REQUIRED ||
                    state.invalidatedGenerationId != ingress.generationId ||
                    ingress.newEpoch in state.seenEpochIds
                ) return@withEpoch protocolFault(state)
                PipelineAdmission.Accepted(
                    state.copy(
                        phase = PipelinePhase.READY,
                        epoch = ingress.newEpoch,
                        invalidatedEpoch = ingress.epoch,
                        seenEpochIds = state.seenEpochIds + ingress.newEpoch,
                        activeGenerationId = null,
                        startedObserved = false,
                        terminalObservation = null,
                        pendingDeliveries = emptyList(),
                        invalidatedGenerationId = null,
                        failure = null,
                    )
                )
            }
            is RuntimeIngress.ConversationResetFailed -> withEpoch(state, ingress.epoch) {
                if (state.phase != PipelinePhase.RESET_REQUIRED ||
                    state.invalidatedGenerationId != ingress.generationId
                ) return@withEpoch protocolFault(state)
                PipelineAdmission.Accepted(
                    state.copy(
                        phase = PipelinePhase.FAULTED,
                        failure = state.primaryFault ?: ingress.failure,
                        primaryFault = state.primaryFault ?: ingress.failure,
                    )
                )
            }
            is RuntimeIngress.CloseRequested -> closeRequested(state, ingress)
            is RuntimeIngress.EffectDispatchReported -> effectDispatchReported(state, ingress)
            is RuntimeIngress.DispatchResolved -> dispatchResolved(state, ingress)
            is RuntimeIngress.EmergencyCloseRequested -> emergencyCloseRequested(state, ingress)
            is RuntimeIngress.TerminalObservationMissing -> withEpoch(state, ingress.epoch) {
                if (state.activeGenerationId != ingress.generationId ||
                    state.phase !in setOf(PipelinePhase.GENERATING, PipelinePhase.CANCELLING)
                ) return@withEpoch PipelineAdmission.Rejected(state, AdmissionRejection.INVALID_STATE)
                val failure = RuntimeFailure(RuntimeErrorCode.TERMINAL_EVENT_MISSING)
                PipelineAdmission.Accepted(
                    state.copy(
                        phase = PipelinePhase.FAULTED,
                        failure = state.primaryFault ?: failure,
                        primaryFault = state.primaryFault ?: failure,
                    )
                )
            }
            is RuntimeIngress.CloseSucceeded -> {
                if (state.phase != PipelinePhase.CLOSING ||
                    state.closingOperationId != ingress.operationId
                ) {
                    PipelineAdmission.Rejected(state, AdmissionRejection.INVALID_STATE)
                } else {
                    PipelineAdmission.Accepted(
                        state.copy(
                            phase = PipelinePhase.CLOSED,
                            epoch = null,
                            model = null,
                            openingOperationId = null,
                            closingOperationId = null,
                            activeGenerationId = null,
                            startedObserved = false,
                            terminalObservation = null,
                            pendingDeliveries = emptyList(),
                            invalidatedGenerationId = null,
                            failure = null,
                            primaryFault = null,
                            operationStates = state.operationStates +
                                (ingress.operationId to OperationState.SUCCEEDED),
                        ),
                        notifications = listOf(
                            RuntimeOperationNotification.Closed(ingress.operationId)
                        ),
                    )
                }
            }
            is RuntimeIngress.CloseFailed -> {
                if (state.phase != PipelinePhase.CLOSING ||
                    state.closingOperationId != ingress.operationId
                ) {
                    PipelineAdmission.Rejected(state, AdmissionRejection.INVALID_STATE)
                } else {
                    PipelineAdmission.Accepted(
                        state.copy(
                            phase = PipelinePhase.FAULTED,
                            closingOperationId = null,
                            failure = state.primaryFault ?: ingress.failure,
                            primaryFault = state.primaryFault ?: ingress.failure,
                            operationStates = state.operationStates +
                                (ingress.operationId to OperationState.FAILED),
                        ),
                        notifications = listOf(
                            RuntimeOperationNotification.CloseFailed(ingress.operationId, ingress.failure)
                        ),
                    )
                }
            }
        }
    }

    /** Exact target match, or the state-neutral/rejection decision for a mismatch. */
    private fun targetMismatch(
        state: PipelineState,
        record: DispatchRecord,
        target: DispatchTarget,
    ): PipelineAdmission? {
        if (record.target == target) return null
        // Wrong Epoch (same Run; wrong Run already returned StaleRun):
        // state-neutral, the current ledger is never mutated by it.
        if (record.epoch != null && target.epoch != record.epoch) {
            return PipelineAdmission.StaleEpoch(state)
        }
        return PipelineAdmission.Rejected(state, AdmissionRejection.INVALID_STATE)
    }

    private fun effectDispatchReported(
        state: PipelineState,
        ingress: RuntimeIngress.EffectDispatchReported,
    ): PipelineAdmission {
        val record = state.dispatchLedger.firstOrNull {
            it.effectSequence == ingress.target.effectSequence
        } ?: return PipelineAdmission.Rejected(state, AdmissionRejection.INVALID_STATE)
        targetMismatch(state, record, ingress.target)?.let { return it }
        if (record.status != DispatchRecordStatus.PENDING_REPORT) {
            return PipelineAdmission.Rejected(state, AdmissionRejection.INVALID_STATE)
        }
        val status = when (ingress.outcome) {
            DispatchOutcome.DISPATCHED -> DispatchRecordStatus.DISPATCHED
            DispatchOutcome.FAILED -> DispatchRecordStatus.FAILED
            DispatchOutcome.UNKNOWN -> DispatchRecordStatus.UNKNOWN_UNRESOLVED
        }
        val ledger = state.dispatchLedger.map {
            if (it.effectSequence == ingress.target.effectSequence) {
                it.copy(status = status, outcome = ingress.outcome)
            } else it
        }
        var watermark = state.dispatchWatermark
        while (ledger.any { it.effectSequence == watermark + 1 && it.status != DispatchRecordStatus.PENDING_REPORT }) {
            watermark++
        }
        return PipelineAdmission.Accepted(
            state.copy(dispatchLedger = ledger, dispatchWatermark = watermark)
        )
    }

    private fun dispatchResolved(
        state: PipelineState,
        ingress: RuntimeIngress.DispatchResolved,
    ): PipelineAdmission {
        val resolution = ingress.resolution
        // ResolutionId/hash idempotency: exact re-delivery is a no-op;
        // the same id with different content is rejected.
        val prior = state.dispatchResolutions.firstOrNull {
            it.resolutionId == resolution.resolutionId
        }
        if (prior != null) {
            return if (prior == resolution) {
                PipelineAdmission.Accepted(state)
            } else {
                PipelineAdmission.Rejected(state, AdmissionRejection.IDENTIFIER_REUSED)
            }
        }
        val record = state.dispatchLedger.firstOrNull {
            it.effectSequence == resolution.target.effectSequence
        } ?: return PipelineAdmission.Rejected(state, AdmissionRejection.INVALID_STATE)
        targetMismatch(state, record, resolution.target)?.let { return it }
        if (record.status != DispatchRecordStatus.UNKNOWN_UNRESOLVED) {
            return PipelineAdmission.Rejected(state, AdmissionRejection.INVALID_STATE)
        }
        val status = when (resolution.classification) {
            ResolutionClassification.CONFIRMED_DISPATCHED ->
                DispatchRecordStatus.RESOLVED_CONFIRMED_DISPATCHED
            ResolutionClassification.CONFIRMED_NOT_DISPATCHED ->
                DispatchRecordStatus.RESOLVED_CONFIRMED_NOT_DISPATCHED
            // Insufficient evidence: remains UNKNOWN, no release, no re-dispatch.
            ResolutionClassification.STILL_UNKNOWN ->
                DispatchRecordStatus.UNKNOWN_UNRESOLVED
        }
        // Resolution never emits an Effect: no automatic re-dispatch.
        return PipelineAdmission.Accepted(
            state.copy(
                dispatchLedger = state.dispatchLedger.map {
                    if (it.effectSequence == resolution.target.effectSequence) {
                        it.copy(
                            status = status,
                            resolutionClassification = resolution.classification,
                            resolutionId = resolution.resolutionId,
                        )
                    } else it
                },
                dispatchResolutions = state.dispatchResolutions + resolution,
            )
        )
    }

    private fun emergencyCloseRequested(
        state: PipelineState,
        ingress: RuntimeIngress.EmergencyCloseRequested,
    ): PipelineAdmission {
        val acceptance = ingress.riskAcceptance
        // P0-3: bind the complete unresolved-for-close set, including
        // PENDING_REPORT. An acceptance covering only UNKNOWN records (or
        // an empty set, which RiskAcceptanceRecord cannot even construct)
        // never authorises EmergencyClose over a pending report.
        val unresolved = state.unresolvedForCloseEffectSequences
        if (acceptance.targetEpoch != ingress.epoch ||
            acceptance.closeOperationId != ingress.operationId ||
            acceptance.unresolvedEffectSequences != unresolved ||
            acceptance.approvalId in state.consumedRiskApprovalIds
        ) {
            return PipelineAdmission.Rejected(state, AdmissionRejection.RISK_ACCEPTANCE_INVALID)
        }
        val decision = closeRequested(
            state,
            RuntimeIngress.CloseRequested(ingress.epoch, ingress.operationId),
            emergency = true,
        )
        // One-shot: a consumed Approval id can never authorise another close.
        return if (decision is PipelineAdmission.Accepted) {
            decision.copy(
                state = decision.state.copy(
                    consumedRiskApprovalIds =
                        decision.state.consumedRiskApprovalIds + acceptance.approvalId,
                )
            )
        } else {
            decision
        }
    }

    private fun openRequested(
        state: PipelineState,
        ingress: RuntimeIngress.OpenRequested,
    ): PipelineAdmission {
        if (state.phase != PipelinePhase.CLOSED || state.epoch != null) {
            return PipelineAdmission.Rejected(state, AdmissionRejection.INVALID_STATE)
        }
        if (ingress.newEpoch in state.seenEpochIds ||
            ingress.operationId in state.seenOperationIds
        ) return PipelineAdmission.Rejected(state, AdmissionRejection.IDENTIFIER_REUSED)
        return PipelineAdmission.Accepted(
            state.copy(
                phase = PipelinePhase.INITIALIZING,
                epoch = ingress.newEpoch,
                model = ingress.model,
                openingOperationId = ingress.operationId,
                closingOperationId = null,
                activeGenerationId = null,
                startedObserved = false,
                terminalObservation = null,
                pendingDeliveries = emptyList(),
                invalidatedGenerationId = null,
                failure = null,
                seenEpochIds = state.seenEpochIds + ingress.newEpoch,
                seenOperationIds = state.seenOperationIds + ingress.operationId,
                primaryFault = null,
                operationStates = state.operationStates +
                    (ingress.operationId to OperationState.PENDING),
            ),
            effectInstructions = listOf(
                EffectInstruction.Open(ingress.newEpoch, ingress.operationId, ingress.model, ingress.options)
            ),
        )
    }

    private fun sdkEventObserved(
        state: PipelineState,
        ingress: RuntimeIngress.SdkEventObserved,
        ordinal: AdmissionOrdinal,
    ): PipelineAdmission {
        if (state.phase == PipelinePhase.FAULTED && state.epoch == ingress.epoch &&
            ingress.event.generationId in setOfNotNull(
                state.activeGenerationId,
                state.invalidatedGenerationId,
                state.terminalObservation?.generationId,
            )
        ) {
            return PipelineAdmission.Absorbed(
                state.copy(
                    diagnosticAbsorbedCount = minOf(state.diagnosticAbsorbedCount + 1, 1_000_000)
                )
            )
        }
        return withEpoch(state, ingress.epoch) {
        if (state.activeGenerationId != ingress.event.generationId) {
            return@withEpoch protocolFault(state)
        }
        if (state.phase !in setOf(
                PipelinePhase.GENERATING,
                PipelinePhase.CANCELLING,
            )
        ) return@withEpoch protocolFault(state)

        val started = state.startedObserved
        val terminal = state.terminalObservation != null
        when (val event = ingress.event) {
            is GenerationEvent.Started -> {
                if (started || terminal) return@withEpoch protocolFault(state)
                enqueueDelivery(
                    state.copy(startedObserved = true),
                    ingress,
                    ordinal,
                )
            }
            is GenerationEvent.TokenDelta -> {
                if (!started || terminal) return@withEpoch protocolFault(state)
                enqueueDelivery(state, ingress, ordinal)
            }
            is GenerationEvent.Completed,
            is GenerationEvent.Cancelled,
            is GenerationEvent.Failed,
            is GenerationEvent.TerminalUnknown -> {
                if (!started || terminal) return@withEpoch protocolFault(state)
                val nextPhase = when (event) {
                    is GenerationEvent.Completed,
                    is GenerationEvent.Cancelled -> PipelinePhase.TERMINAL_DELIVERY_PENDING
                    is GenerationEvent.Failed,
                    is GenerationEvent.TerminalUnknown -> PipelinePhase.FAULTED
                    else -> error("Unreachable terminal event.")
                }
                val failure = when (event) {
                    is GenerationEvent.Failed -> event.failure
                    is GenerationEvent.TerminalUnknown -> event.failure
                    else -> state.failure
                }
                enqueueDelivery(
                    state.copy(
                        phase = nextPhase,
                        terminalObservation = event,
                        failure = state.primaryFault ?: failure,
                        primaryFault = state.primaryFault ?: failure,
                    ),
                    ingress,
                    ordinal,
                )
            }
        }
        }
    }

    private fun enqueueDelivery(
        state: PipelineState,
        ingress: RuntimeIngress.SdkEventObserved,
        ordinal: AdmissionOrdinal,
    ): PipelineAdmission {
        // The DeliveryId is minted here from this transition's ordinal. Because
        // ordinals are never reused, delivery IDs cannot collide or be supplied
        // by the caller, and no seen-ID set is needed.
        val ticket = DeliveryTicket(
            id = DeliveryId(ordinal),
            epoch = ingress.epoch,
            generationId = ingress.event.generationId,
            event = ingress.event,
        )
        return PipelineAdmission.Accepted(
            state.copy(pendingDeliveries = state.pendingDeliveries + ticket),
            delivery = ticket,
        )
    }

    private fun deliveryAcknowledged(
        state: PipelineState,
        ingress: RuntimeIngress.DeliveryAcknowledged,
    ): PipelineAdmission = withEpoch(state, ingress.epoch) {
        val first = state.pendingDeliveries.firstOrNull()
            ?: return@withEpoch PipelineAdmission.Rejected(
                state,
                AdmissionRejection.DELIVERY_NOT_PENDING,
            )
        if (first.id != ingress.deliveryId) {
            val reason = if (state.pendingDeliveries.any { it.id == ingress.deliveryId }) {
                AdmissionRejection.DELIVERY_OUT_OF_ORDER
            } else {
                AdmissionRejection.DELIVERY_NOT_PENDING
            }
            return@withEpoch PipelineAdmission.Rejected(state, reason)
        }
        val remaining = state.pendingDeliveries.drop(1)
        val terminal = first.event
        if (terminal is GenerationEvent.Completed || terminal is GenerationEvent.Cancelled) {
            if (remaining.isNotEmpty()) return@withEpoch protocolFault(state)
            val next = if (terminal is GenerationEvent.Completed) {
                PipelinePhase.READY
            } else {
                PipelinePhase.RESET_REQUIRED
            }
            return@withEpoch PipelineAdmission.Accepted(
                state.copy(
                    phase = next,
                    activeGenerationId = null,
                    invalidatedGenerationId = if (terminal is GenerationEvent.Cancelled) {
                        first.generationId
                    } else {
                        null
                    },
                    pendingDeliveries = remaining,
                ),
                effectInstructions = if (terminal is GenerationEvent.Cancelled) {
                    listOf(EffectInstruction.RecreateConversation(ingress.epoch, first.generationId))
                } else {
                    emptyList()
                },
            )
        }
        PipelineAdmission.Accepted(state.copy(pendingDeliveries = remaining))
    }

    private fun deliveryFailed(
        state: PipelineState,
        ingress: RuntimeIngress.DeliveryFailed,
    ): PipelineAdmission = withEpoch(state, ingress.epoch) {
        val first = state.pendingDeliveries.firstOrNull()
            ?: return@withEpoch PipelineAdmission.Rejected(
                state,
                AdmissionRejection.DELIVERY_NOT_PENDING,
            )
        if (first.id != ingress.deliveryId) {
            val reason = if (state.pendingDeliveries.any { it.id == ingress.deliveryId }) {
                AdmissionRejection.DELIVERY_OUT_OF_ORDER
            } else {
                AdmissionRejection.DELIVERY_NOT_PENDING
            }
            return@withEpoch PipelineAdmission.Rejected(state, reason)
        }
        PipelineAdmission.Accepted(
            state.copy(
                phase = PipelinePhase.FAULTED,
                pendingDeliveries = emptyList(),
                failure = state.primaryFault ?: ingress.failure,
                primaryFault = state.primaryFault ?: ingress.failure,
                // Keep the SDK terminal observation independently from delivery outcome.
                terminalObservation = state.terminalObservation,
            )
        )
    }

    /**
     * Close retries are permitted after CloseFailed, but only against the already-invalidated
     * epoch. The old epoch is never restored as active and callbacks from it remain stale.
     */
    private fun closeRequested(
        state: PipelineState,
        ingress: RuntimeIngress.CloseRequested,
        emergency: Boolean = false,
    ): PipelineAdmission {
        val retryingFailedClose =
            state.phase == PipelinePhase.FAULTED &&
                state.epoch == null &&
                state.invalidatedEpoch == ingress.epoch
        if (state.epoch != ingress.epoch && !retryingFailedClose) {
            return PipelineAdmission.StaleEpoch(state)
        }
        if (state.phase !in setOf(
                PipelinePhase.READY,
                PipelinePhase.RESET_REQUIRED,
                PipelinePhase.FAULTED,
            )
        ) return PipelineAdmission.Rejected(state, AdmissionRejection.INVALID_STATE)
        if (ingress.operationId in state.seenOperationIds) {
            return PipelineAdmission.Rejected(state, AdmissionRejection.IDENTIFIER_REUSED)
        }
        // P0-2: normal Close barrier over the complete unresolved-for-close
        // set (PENDING_REPORT + UNKNOWN_UNRESOLVED, including records
        // restored from a previous Run). Checked after epoch/phase/ID
        // classification so a stale or malformed Close keeps its own
        // decision instead of being masked by the barrier. EmergencyClose
        // reaches here only with a RiskAcceptance bound to exactly this
        // set (see emergencyCloseRequested).
        if (!emergency && state.hasUnresolvedForClose) {
            return PipelineAdmission.Rejected(state, AdmissionRejection.DISPATCH_UNKNOWN_PENDING)
        }
        return PipelineAdmission.Accepted(
            state.copy(
                phase = PipelinePhase.CLOSING,
                epoch = null,
                invalidatedEpoch = ingress.epoch,
                closingOperationId = ingress.operationId,
                activeGenerationId = null,
                pendingDeliveries = emptyList(),
                seenOperationIds = state.seenOperationIds + ingress.operationId,
                operationStates = state.operationStates +
                    (ingress.operationId to OperationState.PENDING),
            ),
            effectInstructions = listOf(
                EffectInstruction.Close(ingress.epoch, ingress.operationId)
            ),
        )
    }

    private inline fun withEpoch(
        state: PipelineState,
        epoch: RuntimeEpochId,
        transition: () -> PipelineAdmission,
    ): PipelineAdmission {
        if (state.epoch != epoch) return PipelineAdmission.StaleEpoch(state)
        return transition()
    }

    private fun protocolFault(state: PipelineState): PipelineAdmission {
        if (state.phase == PipelinePhase.FAULTED) {
            return PipelineAdmission.Absorbed(
                state.copy(
                    diagnosticAbsorbedCount = minOf(state.diagnosticAbsorbedCount + 1, 1_000_000)
                )
            )
        }
        val failure = RuntimeFailure(RuntimeErrorCode.PROTOCOL_VIOLATION)
        return PipelineAdmission.ProtocolViolation(
            state.copy(
                phase = PipelinePhase.FAULTED,
                pendingDeliveries = emptyList(),
                failure = state.primaryFault ?: failure,
                primaryFault = state.primaryFault ?: failure,
            )
        )
    }
}
