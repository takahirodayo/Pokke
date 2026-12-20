package jp.pokke.runtime

/**
 * External work requested by an admitted state transition. Descriptions only;
 * the host executes them after [RuntimeAdmission.admit] returns, outside the
 * admission monitor, and reports observations back as [RuntimeIngress].
 * RuntimeOptions/GenerationRequest travel Ingress -> Effect -> Host and are
 * never copied into PipelineState. The host drops its reference once the SDK
 * no longer needs the input (initialisation / inference / cancel / error
 * determination); SDK-internal retention is outside this contract's control.
 */
sealed interface RuntimeEffect {
    data class Open(
        val effectId: EffectId,
        val epoch: RuntimeEpochId,
        val operationId: OperationId,
        val model: ModelRef,
        val options: RuntimeOptions,
    ) : RuntimeEffect

    data class Generate(
        val effectId: EffectId,
        val epoch: RuntimeEpochId,
        val generationId: GenerationId,
        val request: GenerationRequest,
    ) : RuntimeEffect

    data class Cancel(
        val effectId: EffectId,
        val epoch: RuntimeEpochId,
        val generationId: GenerationId,
    ) : RuntimeEffect

    data class RecreateConversation(
        val effectId: EffectId,
        val invalidatedEpoch: RuntimeEpochId,
        val generationId: GenerationId,
    ) : RuntimeEffect

    data class Close(
        val effectId: EffectId,
        val invalidatedEpoch: RuntimeEpochId,
        val operationId: OperationId,
    ) : RuntimeEffect
}

/**
 * Wake-up notifications only. Operation terminal state in PipelineState is
 * authoritative; waiters must re-query after notification. Notification loss,
 * duplication, or waiter disconnect never changes the Operation state.
 */
sealed interface RuntimeOperationNotification {
    data class Opened(val operationId: OperationId, val model: ModelRef) : RuntimeOperationNotification
    data class OpenFailed(val operationId: OperationId, val failure: RuntimeFailure) : RuntimeOperationNotification
    data class Closed(val operationId: OperationId) : RuntimeOperationNotification
    data class CloseFailed(val operationId: OperationId, val failure: RuntimeFailure) : RuntimeOperationNotification
}

/**
 * Stateless Host boundary replacing the old RuntimePort interface. The host
 * executes Effects and returns observed facts as Ingress; it owns no Runtime
 * state. Returning null means the observation arrives later via admit().
 *
 * Callback / lock contract (mandatory for every Host implementation):
 * [RuntimeEffectExecutor] and [DurableDispatchGate] hold their
 * serialization locks while calling [execute] (and while calling Trace
 * ports), because Admission -> DispatchStarted -> Host -> Outcome append ->
 * Admission report must stay one ordered, non-interleaving unit. Therefore
 * an implementation of [execute] -- and any SDK callback it triggers --
 * must never synchronously wait for another thread to enter the Executor or
 * Gate (admitAndExecute / executeAdmitted / retryOutcomeAppend / dispatch /
 * recordOutcome) and complete: that other thread blocks on the lock the
 * current call already holds, so waiting deadlocks. Re-entrant calls from
 * the callback thread itself are refused fail-closed. Return the
 * observation (or null) and admit later observations after returning.
 *
 * Real-SDK gate: the JVM Fake-port tests prove this contract only for
 * fakes. Before connecting a real SDK (e.g. LiteRT-LM), its callback
 * threading must be checked against this contract -- which threads invoke
 * callbacks, whether a callback can block, and whether completion is
 * delivered on a thread that would need Executor/Gate entry -- and that
 * check is a required gate item for SDK integration, not assumed here.
 */
fun interface RuntimeHostBoundary {
    fun execute(effect: RuntimeEffect): RuntimeIngress?
}

data class RuntimeAdmissionResult(
    val admission: PipelineAdmission,
    val effects: List<RuntimeEffect> = emptyList(),
    val deliveries: List<DeliveryTicket> = emptyList(),
    val notifications: List<RuntimeOperationNotification> = emptyList(),
)

/** Context a RiskAcceptance verifier must bind its check to. */
data class RiskAcceptanceVerificationContext(
    val targetEpoch: RuntimeEpochId,
    val closeOperationId: OperationId,
    val unresolvedEffectSequences: Set<Long>,
    val nowMillis: Long,
)

/**
 * Independent verifier result. Admission accepts only when [verified] is
 * true AND approvalId/canonicalHash/actorId exactly match the presented
 * record, so a verifier confirming a different fact cannot authorise it.
 */
data class RiskAcceptanceVerification(
    val verified: Boolean,
    val approvalId: String,
    val canonicalHash: String,
    val actorId: String,
)

/**
 * Independent RiskAcceptance verifier contract (DR-03/DR-02/DR-01): given the
 * exact record and binding context, confirm from the authoritative
 * Trace/EventStore that this exact fact was recorded by an authorised human
 * actor, that its one-shot Approval is still valid/unconsumed, and that the
 * fresh-reauthentication binding holds. Authentication/authority itself is
 * the verifier/provider responsibility; Admission checks TTL window, exact
 * result binding, and one-shot consumption in state.
 */
fun interface RiskAcceptanceVerifier {
    fun verify(
        record: RiskAcceptanceRecord,
        context: RiskAcceptanceVerificationContext,
    ): RiskAcceptanceVerification
}

/**
 * Sole mutable owner of PipelineState. Admission only serializes calls, lets
 * the Reducer decide transitions and EffectInstructions, mints EffectIds from
 * the consumed AdmissionOrdinal, and returns results. No SDK, observer,
 * dispatcher, or user callback is invoked under the admission lock;
 * notification listeners are invoked after the lock is released.
 *
 * EmergencyClose additionally requires [riskAcceptanceVerifier] to confirm
 * the RiskAcceptanceRecord exists in the authoritative Trace/EventStore
 * (e.g. DurableDispatchGate.verifyRiskAcceptance). With no verifier, or a
 * false/throwing verifier, EmergencyClose is rejected fail-closed; a
 * self-asserted record alone is never sufficient at this boundary. The
 * RiskAcceptance TTL window [deadline.issuedAtEpochMillis, deadline.expiresAtEpochMillis) is checked
 * before verification and re-checked after the verifier returns, under
 * the admission lock atomically with the transition, so a verification
 * that straddles the expiry cannot authorise the close. The post-verifier
 * re-check uses both clocks: the wall clock must still be inside the
 * epoch-millis window, and monotonic elapsed time since the pre-check
 * must be below the TTL remaining at the pre-check -- so a wall-clock
 * rollback during verification cannot extend the Approval, and a
 * wall-clock jump forward still expires it.
 */
class RuntimeAdmission(
    initialState: PipelineState = PipelineState(runId = RuntimeRunId.generate()),
    private val riskAcceptanceVerifier: RiskAcceptanceVerifier? = null,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private var currentState: PipelineState = initialState
    private val listeners = mutableSetOf<(RuntimeOperationNotification) -> Unit>()

    val runId: RuntimeRunId get() = synchronized(this) { currentState.runId }

    @Synchronized
    fun snapshot(): PipelineState = currentState

    /** Authoritative Operation state query for waiter re-checks. */
    @Synchronized
    fun operationState(operationId: OperationId): OperationState? =
        currentState.operationStates[operationId]

    /**
     * Subscribe to wake-up notifications. Returns an unsubscribe function.
     * Notifications are hints only; subscribers must re-query authoritative
     * state. Listener exceptions are isolated and never affect Admission.
     */
    fun subscribe(listener: (RuntimeOperationNotification) -> Unit): () -> Unit {
        synchronized(this) { listeners += listener }
        return { synchronized(this) { listeners -= listener } }
    }

    fun admit(ingress: RuntimeIngress): RuntimeAdmissionResult {
        if (ingress is RuntimeIngress.EmergencyCloseRequested) {
            val record = ingress.riskAcceptance
            val now = nowMillis()
            val monotonicStart = monotonicMillis()
            val context = RiskAcceptanceVerificationContext(
                targetEpoch = ingress.epoch,
                closeOperationId = ingress.operationId,
                // P0-3: verifier context binds the same complete
                // unresolved-for-close set the Reducer checks
                // (PENDING_REPORT + UNKNOWN_UNRESOLVED).
                unresolvedEffectSequences = snapshot().unresolvedForCloseEffectSequences,
                nowMillis = now,
            )
            val verified = try {
                // TTL window [deadline.issuedAtEpochMillis, deadline.expiresAtEpochMillis) is checked
                // here before verification; one-shot consumption in the
                // Reducer state; recording/authority/reauth by the verifier.
                // This pre-check alone is not sufficient: verification can
                // straddle the expiry, so the TTL is re-checked after the
                // verifier returns, under the admission lock below.
                now in record.deadline &&
                    riskAcceptanceVerifier?.verify(record, context)?.let { result ->
                        result.verified &&
                            result.approvalId == record.approvalId &&
                            result.canonicalHash == record.canonicalHash &&
                            result.actorId == record.actorId
                    } == true
            } catch (failure: Exception) {
                false
            }
            if (!verified) {
                return RuntimeAdmissionResult(
                    PipelineAdmission.Rejected(
                        snapshot(), AdmissionRejection.RISK_ACCEPTANCE_INVALID,
                    )
                )
            }
            // Post-verifier TTL re-check, atomic with the state
            // transition under the admission lock: if either clock reached
            // expiry while the verifier was confirming the record (exactly
            // at expiry is already expired), the RiskAcceptance is expired
            // and EmergencyClose must not execute or consume the one-shot
            // Approval. Monotonic elapsed is compared with the TTL that
            // remained at the pre-check, so wall-clock rollback during
            // verification cannot extend validity.
            val result = synchronized(this) {
                val remainingAtStart = record.deadline.expiresAtEpochMillis - now
                val monotonicElapsed = monotonicMillis() - monotonicStart
                if (nowMillis() !in
                    record.deadline.issuedAtEpochMillis until record.deadline.expiresAtEpochMillis ||
                    monotonicElapsed < 0 || monotonicElapsed >= remainingAtStart
                ) {
                    return RuntimeAdmissionResult(
                        PipelineAdmission.Rejected(
                            currentState,
                            AdmissionRejection.RISK_ACCEPTANCE_INVALID,
                        ),
                    )
                }
                admitLocked(ingress)
            }
            notifyListeners(result)
            return result
        }
        val result = synchronized(this) { admitLocked(ingress) }
        notifyListeners(result)
        return result
    }

    /** Wake-up hints only, invoked after the admission lock is released. */
    private fun notifyListeners(result: RuntimeAdmissionResult) {
        if (result.notifications.isEmpty()) return
        val targets = synchronized(this) { listeners.toList() }
        for (notification in result.notifications) {
            for (listener in targets) {
                try {
                    listener(notification)
                } catch (failure: Exception) {
                    // Wake-up delivery is best-effort; state is authoritative.
                }
            }
        }
    }

    private fun admitLocked(ingress: RuntimeIngress): RuntimeAdmissionResult {
        val decision = RuntimePipelineReducer.reduce(currentState, ingress)
        when (decision) {
            is PipelineAdmission.Accepted -> {
                currentState = decision.state
                val effects = decision.effectInstructions.mapIndexed { index, instruction ->
                    val effectId = EffectId(decision.admissionOrdinal, index)
                    when (instruction) {
                        is EffectInstruction.Open -> RuntimeEffect.Open(
                            effectId, instruction.epoch, instruction.operationId,
                            instruction.model, instruction.options,
                        )
                        is EffectInstruction.Generate -> RuntimeEffect.Generate(
                            effectId, instruction.epoch, instruction.generationId, instruction.request,
                        )
                        is EffectInstruction.Cancel -> RuntimeEffect.Cancel(
                            effectId, instruction.epoch, instruction.generationId,
                        )
                        is EffectInstruction.RecreateConversation -> RuntimeEffect.RecreateConversation(
                            effectId, instruction.invalidatedEpoch, instruction.generationId,
                        )
                        is EffectInstruction.Close -> RuntimeEffect.Close(
                            effectId, instruction.invalidatedEpoch, instruction.operationId,
                        )
                    }
                }
                return RuntimeAdmissionResult(
                    decision,
                    effects,
                    decision.delivery?.let(::listOf) ?: emptyList(),
                    decision.notifications,
                )
            }
            is PipelineAdmission.ProtocolViolation,
            is PipelineAdmission.Absorbed -> {
                currentState = decision.state
                return RuntimeAdmissionResult(decision)
            }
            is PipelineAdmission.Rejected,
            is PipelineAdmission.StaleEpoch,
            is PipelineAdmission.StaleRun -> return RuntimeAdmissionResult(decision)
        }
    }
}

/**
 * Waiter contract (subscribe + recheck, polling fallback): query before
 * subscribing, subscribe, re-query after subscribing, re-query on every
 * notification and at a finite poll interval, and finally at timeout.
 * Terminal determination is by re-query of authoritative Operation state
 * only; notifications are wake-up hints and may be lost/duplicated without
 * affecting correctness because polling remains as fallback. Ending a wait
 * while Pending never changes the Operation to Failed. Interval/timeout
 * values are injected; no concrete values are fixed here.
 *
 * Time source (P2-1): elapsed time is measured with a monotonic ticker
 * ([tickerNanos], default [System.nanoTime]), never the wall clock, so
 * clock adjustments cannot shorten or extend a wait. No deadline instant
 * is computed by addition; elapsed time is a signed ticker difference
 * (overflow-safe for any wait far below 2^63 ns) compared against a
 * saturated timeout, so huge [maxWaitMillis] values cannot wrap into an
 * already-expired deadline.
 */
class OperationWaiter(
    private val admission: RuntimeAdmission,
    private val pollIntervalMillis: Long,
    private val maxWaitMillis: Long,
    private val sleep: ((Long) -> Unit)? = null,
    private val tickerNanos: () -> Long = System::nanoTime,
) {
    init {
        require(pollIntervalMillis > 0)
        require(maxWaitMillis >= 0)
    }

    /** Returns the terminal state, or Pending/null if the wait timed out. */
    fun await(operationId: OperationId): OperationState? {
        // Query before subscribing.
        admission.operationState(operationId)?.let {
            if (it != OperationState.PENDING) return it
        }
        val wake = WakeSignal()
        val unsubscribe = admission.subscribe { notification ->
            val notifiedId = when (notification) {
                is RuntimeOperationNotification.Opened -> notification.operationId
                is RuntimeOperationNotification.OpenFailed -> notification.operationId
                is RuntimeOperationNotification.Closed -> notification.operationId
                is RuntimeOperationNotification.CloseFailed -> notification.operationId
            }
            if (notifiedId == operationId) wake.signal()
        }
        try {
            val startNanos = tickerNanos()
            // Saturate instead of overflowing: a timeout beyond the
            // representable nanosecond range simply never expires here.
            val timeoutNanos =
                if (maxWaitMillis > Long.MAX_VALUE / NANOS_PER_MILLI) Long.MAX_VALUE
                else maxWaitMillis * NANOS_PER_MILLI
            while (true) {
                // Re-query after subscribing, on notification, and each poll.
                val state = admission.operationState(operationId)
                if (state != null && state != OperationState.PENDING) return state
                val elapsedNanos = tickerNanos() - startNanos
                if (elapsedNanos >= timeoutNanos) {
                    // Final query at timeout; Pending stays Pending.
                    return admission.operationState(operationId)
                }
                val remainingNanos = timeoutNanos - elapsedNanos
                val remainingMillis =
                    (remainingNanos + NANOS_PER_MILLI - 1) / NANOS_PER_MILLI
                val waitMillis = minOf(pollIntervalMillis, maxOf(1L, remainingMillis))
                if (sleep != null) wake.awaitClearing(waitMillis, sleep) else wake.await(waitMillis)
            }
        } finally {
            unsubscribe()
        }
    }

    /**
     * Notification wake-up: with no injected sleep, [await] blocks on a
     * monitor and a notification wakes it immediately for re-query; the poll
     * interval bounds the wait if a notification is lost. An injected sleep
     * (tests/fake ticker) is used instead and notifications are re-checked
     * on the next loop iteration. Either way the signal never substitutes
     * for re-querying authoritative state.
     */
    private class WakeSignal {
        private var signalled = false
        fun signal() {
            synchronized(this) {
                signalled = true
                (this as Object).notifyAll()
            }
        }
        fun await(millis: Long) {
            synchronized(this) {
                if (!signalled) (this as Object).wait(millis)
                signalled = false
            }
        }
        fun awaitClearing(millis: Long, sleep: (Long) -> Unit) {
            val already = synchronized(this) { signalled.also { signalled = false } }
            if (!already) sleep(millis)
            synchronized(this) { signalled = false }
        }
    }

    private companion object {
        const val NANOS_PER_MILLI: Long = 1_000_000L
    }
}
