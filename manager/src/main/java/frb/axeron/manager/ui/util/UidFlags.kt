package frb.axeron.manager.ui.util

/** Do not publish a partial batch if a daemon dies or returns a short reply. */
internal fun uidFlags(uids: List<Int>, allowed: Int, read: (IntArray) -> IntArray): Map<Int, Boolean> =
    buildMap {
        uids.distinct().chunked(512).forEach { chunk ->
            val flags = read(chunk.toIntArray())
            check(flags.size == chunk.size)
            chunk.forEachIndexed { index, uid -> put(uid, flags[index] and allowed == allowed) }
        }
    }
