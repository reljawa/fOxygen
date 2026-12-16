package frb.axeron.manager.ui.navigation

import kotlinx.coroutines.channels.Channel

/** One consumer, one replaceable request. Idle when there is no input. */
internal class LatestChoice<T : Any> {
    private val choices = Channel<T>(Channel.CONFLATED)
    fun offer(value: T) { choices.trySend(value) }

    // One read at the frame boundary, including events received during the
    // preceding transition. Never replay an obsolete FIFO of tab animations.
    suspend fun consume(frame: suspend () -> Unit, ready: (T) -> Boolean, commit: (T) -> Unit) {
        while (true) {
            var value = choices.receive()
            do {
                frame()
                value = choices.tryReceive().getOrNull() ?: value
            } while (!ready(value))
            commit(value)
        }
    }
}
