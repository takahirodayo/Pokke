package jp.pokke.runtime

/**
 * Observer Delivery dispatcher. Owns delivery serialization only; protocol
 * decisions belong to the Reducer/Admission.
 *
 * Locking: queue/delivering state is guarded by a private lock, but observer
 * and acknowledgement/failure callbacks are always invoked OUTSIDE that lock.
 * A callback may therefore re-enter [dispatch] (same thread: queued and
 * serialized in order) or dispatch from another thread and join it, without
 * deadlocking on the dispatcher monitor. Observer/ack failure is reported
 * once via [onDeliveryFailed]; queued tickets are dropped and the failed
 * ticket is never redelivered.
 */
class DeliveryDispatcher(
    private val observer: (GenerationEvent) -> Unit,
    private val onAcknowledged: (DeliveryTicket) -> Unit,
    private val onDeliveryFailed: (DeliveryTicket, RuntimeFailure) -> Unit,
) {
    private val lock = Any()
    private val queue = ArrayDeque<DeliveryTicket>()
    private var delivering = false

    fun dispatch(ticket: DeliveryTicket) {
        synchronized(lock) {
            queue.addLast(ticket)
            if (delivering) return
            delivering = true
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
                synchronized(lock) { queue.clear() }
                try {
                    onDeliveryFailed(
                        next,
                        RuntimeFailure(RuntimeErrorCode.PROTOCOL_VIOLATION),
                    )
                } catch (callbackFailure: Throwable) {
                    synchronized(lock) { delivering = false }
                    throw callbackFailure
                }
            }
        }
    }
}
