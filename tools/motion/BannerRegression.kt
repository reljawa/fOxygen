package motion

import frb.axeron.manager.ui.component.BannerWatch
import frb.axeron.manager.ui.component.readBannerBytes
import frb.axeron.manager.ui.component.stillSampleSize
import java.io.ByteArrayInputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

internal suspend fun bannerRegression() = coroutineScope {
    val cap = 128 * 1024
    for (n in listOf(0, 1, 32767, 32768, 32769, cap - 1, cap, cap + 1)) {
        val bytes = ByteArray(n) { (it * 31).toByte() }
        for (length in listOf(-1L, n.toLong(), n.toLong() + 1, n.toLong() - 1)) {
            val input = object : ByteArrayInputStream(bytes) {
                override fun read(b: ByteArray, off: Int, len: Int) =
                    super.read(b, off, minOf(len, 137))
            }
            val result = input.readBannerBytes(cap, length)
            if (n in 1..cap && (length == -1L || length == n.toLong())) {
                check(bytes.contentEquals(result))
            } else check(result == null)
        }
    }
    check(stillSampleSize(2880, 1280, 1080) == 4)
    check(stillSampleSize(640, 1280, 320) == 4)
    check(stillSampleSize(180, 90, 1080) == 1)

    val starts = mutableListOf<Pair<List<String>, Boolean>>()
    val updates = Channel<String>(Channel.UNLIMITED)
    val closed = Channel<Unit>(Channel.UNLIMITED)
    val received = Channel<String>(Channel.UNLIMITED)
    val watch = BannerWatch(this, graceMs = 100) { paths, gap ->
        starts += paths to gap
        try {
            for (id in updates) received.send(id)
        } finally {
            closed.trySend(Unit)
        }
    }
    fun visit(path: String) = launch(start = CoroutineStart.UNDISPATCHED) {
        watch.observe(listOf(path))
    }
    val first = visit("a")
    yield()
    first.cancelAndJoin()
    updates.send("while-away")
    check(received.receive() == "while-away")
    val second = visit("a")
    val overlap = visit("a")
    second.cancelAndJoin()
    yield()
    check(starts == listOf(listOf("a") to false))
    val switched = visit("b")
    overlap.cancelAndJoin()
    closed.receive()
    yield()
    check(starts.last() == (listOf("b") to true))
    switched.cancelAndJoin()
    closed.receive()
    val afterGap = visit("b")
    yield()
    check(starts.size == 3 && starts.last() == (listOf("b") to true))
    afterGap.cancelAndJoin()
    closed.receive()
    println("PASS bounded/short banner reads, sampling, rapid returns, overlapping owners and watch gaps")
}
