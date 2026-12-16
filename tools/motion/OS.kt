// Host-only stand-in. The test drives the message queue from one thread.
package android.os

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

object Looper {
    private val owner = Thread.currentThread()
    fun getMainLooper() = this
    fun myLooper() = if (owner === Thread.currentThread()) this else null
}

class Handler(looper: Looper) {
    companion object {
        val queue = LinkedBlockingQueue<Runnable>()
        val delayed = LinkedBlockingQueue<Runnable>()
        fun tick() {
            queue.poll(1L, TimeUnit.MILLISECONDS)?.run()
            delayed.poll()?.run()
        }
    }
    fun post(t: Runnable) = queue.offer(t)
    fun postDelayed(t: Runnable, delay: Long) = delayed.offer(t)
}
