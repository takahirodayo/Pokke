package jp.pokke.runtime

/**
 * Observer Delivery dispatcher. Owns delivery serialization only; protocol
 * decisions belong to the Reducer/Admission.
 *
 * Locking: queue/delivering/failed state is guarded by a private lock, but
 * observer and acknowledgement/failure/discard callbacks are always invoked
 * OUTSIDE that lock. A callback may re-enter [dispatch] (queued, serialized)
 * or dispatch from another thread and join it, without deadlock.
 *
 * Failure contract (explicit discard, never silent drop): on observer/ack
 * failure the failed ticket is reported once via [onDeliveryFailed], every
 * queued ticket is drained and reported exactly once via
 * [onDeliveryDiscarded] with the failure (an explicit discard fact for the
 * caller to record), and the dispatcher enters a failed state in which any
 * later ticket is immediately discarded the same way. No ticket is silently
 * cleared and none is redelivered. Ordinary exceptions are reported this
 * way; JVM Error still drains/discards queued tickets explicitly and then
 * propagates to the caller.
 *
 * JVM Error current-ticket contract (P1-2): the ticket being delivered when
 * an Error escapes the observer/ack callback is neither acknowledged nor
 * reported failed/discarded -- invoking another callback while handling a
 * JVM Error (e.g. OutOfMemoryError) is not safe, and whether the observer
 * actually consumed the event is unknown. That ticket is therefore kept
 * explicitly as [unresolvedTicket] (fail-closed pending, never silently
 * dropped, never redelivered) for the caller/reconciliation to resolve
 * after catching the Error. Queued and later tickets are still discarded
 * explicitly as above, and [unresolvedTicket] is retained for the
 * dispatcher's lifetime.
 */
/** Re-queryable delivery state; see [DeliveryDispatcher.ticketState]. */
enum class DeliveryTicketState {
    /** Waiting in the dispatcher queue. */
    QUEUED,
    /** Observer/ack callback is currently running for this ticket. */
    DELIVERING,
    /**
     * A JVM Error escaped while this ticket was current; consumption is
     * unknown and the ticket is retained fail-closed for reconciliation.
     */
    UNRESOLVED_ERROR,
    /**
     * Not queued, delivering, or unresolved: already acknowledged, failed,
     * discarded, or never submitted. Terminal history is not retained, so
     * these cases are deliberately indistinguishable here; the Ack/Failed/
     * Discarded callbacks are the terminal facts.
     */
    NOT_QUEUED,
}

class DeliveryDispatcher(
    private val observer: (GenerationEvent) -> Unit,
    private val onAcknowledged: (DeliveryTicket) -> Unit,
    private val onDeliveryFailed: (DeliveryTicket, RuntimeFailure) -> Unit,
    private val onDeliveryDiscarded: (DeliveryTicket, RuntimeFailure) -> Unit,
) {
    private val lock = Any()
    private val queue = ArrayDeque<DeliveryTicket>()
    private var delivering = false
    private var failed = false
    private var unresolved: DeliveryTicket? = null
    private var current: DeliveryTicket? = null

    /**
     * Ticket whose delivery outcome is unknown because a JVM Error escaped
     * while it was current; see the class contract. Null unless that
     * happened. It receives no Ack/Failed/Discarded callback.
     */
    val unresolvedTicket: DeliveryTicket?
        get() = synchronized(lock) { unresolved }

    /** True once a delivery failure/Error has put this dispatcher in failed state. */
    val isFailed: Boolean
        get() = synchronized(lock) { failed }

    /**
     * Re-query one ticket's current state at any time (including after
     * catching a JVM Error from [dispatch], when the current ticket is
     * [DeliveryTicketState.UNRESOLVED_ERROR] and also exposed via
     * [unresolvedTicket]). This is a snapshot only; it never redelivers,
     * acknowledges, or discards the ticket.
     */
    fun ticketState(ticket: DeliveryTicket): DeliveryTicketState =
        synchronized(lock) {
            when {
                unresolved == ticket -> DeliveryTicketState.UNRESOLVED_ERROR
                current == ticket -> DeliveryTicketState.DELIVERING
                ticket in queue -> DeliveryTicketState.QUEUED
                else -> DeliveryTicketState.NOT_QUEUED
            }
        }

    fun dispatch(ticket: DeliveryTicket) {
        val discardImmediately = synchronized(lock) {
            if (failed) {
                true
            } else {
                queue.addLast(ticket)
                if (delivering) return
                delivering = true
                false
            }
        }
        if (discardImmediately) {
            onDeliveryDiscarded(ticket, RuntimeFailure(RuntimeErrorCode.PROTOCOL_VIOLATION))
            return
        }
        while (true) {
            val next = synchronized(lock) {
                if (queue.isEmpty()) {
                    delivering = false
                    null
                } else {
                    queue.removeFirst().also { current = it }
                }
            } ?: return
            try {
                observer(next.event)
                onAcknowledged(next)
                synchronized(lock) { if (current == next) current = null }
            } catch (failure: Throwable) {
                // Drain queued tickets for explicit discard; never clear silently.
                val queued = synchronized(lock) {
                    failed = true
                    if (current == next) current = null
                    // Error path: current ticket stays explicitly unresolved
                    // (no Ack/Failed/Discarded callback; see class contract).
                    if (failure is Error && unresolved == null) unresolved = next
                    val drained = queue.toList()
                    queue.clear()
                    drained
                }
                val runtimeFailure = RuntimeFailure(RuntimeErrorCode.PROTOCOL_VIOLATION)
                var callbackFailure: Throwable? = null
                if (failure !is Error) {
                    try {
                        onDeliveryFailed(next, runtimeFailure)
                    } catch (thrown: Throwable) {
                        callbackFailure = thrown
                    }
                }
                for (discarded in queued) {
                    try {
                        onDeliveryDiscarded(discarded, runtimeFailure)
                    } catch (thrown: Throwable) {
                        if (callbackFailure == null) callbackFailure = thrown
                    }
                }
                synchronized(lock) { delivering = false }
                // Tickets queued by failure/discard callbacks after the drain
                // are discarded explicitly too (dispatcher is failed).
                val late = synchronized(lock) {
                    val drained = queue.toList()
                    queue.clear()
                    drained
                }
                for (discarded in late) {
                    try {
                        onDeliveryDiscarded(discarded, runtimeFailure)
                    } catch (thrown: Throwable) {
                        if (callbackFailure == null) callbackFailure = thrown
                    }
                }
                if (failure is Error) throw failure
                callbackFailure?.let { throw it }
                return
            }
        }
    }
}
