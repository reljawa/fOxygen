package frb.axeron.manager.ui.component

import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Used from the ViewModel's main thread. Keep collecting file events through a
// short tab switch, even with no card composed. A real gap requires validation.
internal class BannerWatch(
    private val scope: CoroutineScope,
    private val graceMs: Long = 1500L,
    private val collectChanges: suspend (List<String>, Boolean) -> Unit
) {
    private var paths: List<String>? = null
    private var collector: Job? = null
    private var stop: Job? = null
    private var owner: Any? = null

    suspend fun observe(next: List<String>): Nothing {
        val ticket = Any()
        owner = ticket
        stop?.cancel()
        if (next != paths || collector?.isActive != true) {
            val gap = paths != null
            paths = next
            collector?.cancel()
            collector = scope.launch { collectChanges(next, gap) }
        }
        try {
            awaitCancellation()
        } finally {
            // A departing composition must not stop a newer screen's observer.
            if (owner === ticket) {
                owner = null
                stop = scope.launch {
                    delay(graceMs)
                    collector?.cancel()
                    collector = null
                }
            }
        }
    }
}

// Fewer temporary arrays than growing a ByteArrayOutputStream. A declared
// HTTP length can use a single allocation. Pipes can deliver short reads.
internal fun InputStream.readBannerBytes(limit: Int, length: Long = -1): ByteArray? {
    if (length > limit || length == 0L) return null
    val blocks = ArrayList<ByteArray>()
    var total = 0
    while (total < limit) {
        val size = if (length > 0) length.toInt() else minOf(32768, limit - total)
        val block = ByteArray(size)
        var used = 0
        while (used < size) {
            val n = read(block, used, size - used)
            if (n < 0) {
                if (length > 0 || total + used == 0) return null
                if (blocks.isEmpty()) return block.copyOf(used)
                return joinBlocks(blocks, total, block, used)
            }
            if (n == 0) return null
            used += n
        }
        if (length > 0) return if (read() == -1) block else null
        blocks.add(block)
        total += used
    }
    if (total == 0 || read() != -1) return null
    return joinBlocks(blocks, total, null, 0)
}

private fun joinBlocks(blocks: List<ByteArray>, total: Int, tail: ByteArray?, used: Int): ByteArray {
    if (blocks.size == 1 && used == 0) return blocks.first()
    val result = ByteArray(total + used)
    var offset = 0
    for (block in blocks) {
        block.copyInto(result, offset)
        offset += block.size
    }
    tail?.copyInto(result, offset, 0, used)
    return result
}

internal fun stillSampleSize(width: Int, height: Int, targetEdge: Int): Int {
    val edge = maxOf(width, height)
    val bound = if (targetEdge > 0) targetEdge.coerceIn(320, 720) else 720
    var sample = 1
    while (edge / sample > bound) sample *= 2
    return sample
}
