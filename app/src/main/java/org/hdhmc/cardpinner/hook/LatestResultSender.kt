package org.hdhmc.cardpinner.hook

/**
 * Sends results one at a time, in order, skipping a result equal to the last one actually
 * sent. The comparison runs inside the serial task, right before the result goes out, so a
 * result queued behind a different one is never dropped because of an earlier send.
 */
internal class LatestResultSender<T : Any> {
    @Volatile private var lastSent: T? = null

    /**
     * Queues [result] through [submit], which must run tasks one at a time in order. [send]
     * returns true once the receiver accepted the result; a refused send is not remembered,
     * so the same result goes out again next time. [onDelivered] runs in the same task once
     * the receiver has the result, whether it went out now or was the last one sent.
     */
    fun offer(submit: (() -> Unit) -> Unit, result: T, send: (T) -> Boolean, onDelivered: (T) -> Unit = {}) {
        submit {
            if (lastSent == result || send(result)) {
                lastSent = result
                onDelivered(result)
            }
        }
    }
}
