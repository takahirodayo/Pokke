package jp.pokke.runtime

/**
 * Observer Delivery dispatcher. Owns delivery serialization only; protocol
 * decisions belong to the Reducer/Admission. Reentrant delivery attempts are
 * queued and serialized instead of corrupting order. Observer failure is
 * reported once via [onDeliveryFailed]; the ticket is never redelivered.
 */
class DeliveryDispatcher(
    private val observer: (GenerationEvent) -> Unit,
    private val onAcknowledged: (DeliveryTicket) -> Unit,
    private val onDeliveryFailed: (DeliveryTicket, RuntimeFailure) -> Unit,
) {
    private val queue = ArrayDeque<DeliveryTicket>()
    private var delivering = false

    @Synchronized
    fun dispatch(ticket: DeliveryTicket) {
        queue.addLast(ticket)
        if (delivering) return
        delivering = true
        try {
            while (queue.isNotEmpty()) {
                val next = queue.removeFirst()
                try {
                    observer(next.event)
                    onAcknowledged(next)
                } catch (failure: Throwable) {
                    queue.clear()
                    onDeliveryFailed(
                        next,
                        RuntimeFailure(RuntimeErrorCode.PROTOCOL_VIOLATION),
                    )
                }
            }
        } finally {
            delivering = false
        }
    }
}
