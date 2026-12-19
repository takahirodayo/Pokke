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
 */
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
                    queue.removeFirst()
                }
            } ?: return
            try {
                observer(next.event)
                onAcknowledged(next)
            } catch (failure: Throwable) {
                // Drain queued tickets for explicit discard; never clear silently.
                val queued = synchronized(lock) {
                    failed = true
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
