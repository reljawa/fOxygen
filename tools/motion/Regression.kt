package motion

import android.os.Handler
import android.os.Looper
import frb.axeron.manager.ui.navigation.LatestChoice
import frb.axeron.manager.ui.util.TerminalBuffer
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.nio.file.Files
import kotlin.random.Random

// Actual queue, synthetic frame clock. A transition occupies 1..24 frames.
// Never emit intermediate choices from an unfinished transition.
private suspend fun navigation() = coroutineScope {
    val random = Random(15001)
    val frames = Channel<Unit>()
    val choices = LatestChoice<Int>()
    var ready = false
    val delivered = mutableListOf<Int>()
    val receiver = launch {
        choices.consume({ frames.receive() }, { ready }) { delivered.add(it) }
    }
    repeat(1000) { burst ->
        var expected = -1
        val count = random.nextInt(1, 25)
        repeat(count) { index ->
            ready = index == count - 1
            repeat(if (index == 0) 100 else random.nextInt(0, 7)) {
                expected = random.nextInt(8)
                choices.offer(expected)
            }
            frames.send(Unit)
            yield()
            check(delivered.size == burst + if (ready) 1 else 0)
        }
        check(delivered.last() == expected)
    }
    receiver.cancelAndJoin()
    println("PASS 1000 randomized bursts, >=100000 inputs, one final choice per burst")
}

private suspend fun TerminalBuffer<String>.flush() = coroutineScope {
    val barrier = async(start = CoroutineStart.UNDISPATCHED) { awaitIdle() }
    while (!barrier.isCompleted) {
        Handler.tick()
        yield()
    }
    barrier.await()
    while (Handler.delayed.isNotEmpty()) Handler.tick()
}

private fun permissions() {
    val ids = (10000..11024).toList()
    var calls = 0
    val map = frb.axeron.manager.ui.util.uidFlags(ids + ids.reversed(), 2) { chunk ->
        calls++
        IntArray(chunk.size) { if (chunk[it] % 2 == 0) 6 else 1 }
    }
    check(calls == 3 && map.keys.toList() == ids)
    check(map.all { (id, allowed) -> allowed == (id % 2 == 0) })
    check(runCatching { frb.axeron.manager.ui.util.uidFlags(ids, 2) { IntArray(1) } }.isFailure)
    println("PASS 2050 rows, 1025 UIDs in 3 calls, shared IDs and truncated reply")
}

private fun webAssets() {
    val root = Files.createTempDirectory(java.io.File(".").toPath(), "assets-").toFile()
    val relative = java.io.File(root.name, "plugins")
    try {
        val assets = frb.axeron.server.PluginAssets(relative)
        val plugin = relative.resolve("demo")
        val web = plugin.resolve("webroot").apply { mkdirs() }
        val meta = plugin.resolve("module.prop")
        meta.writeText("id=demo\nname=A = B\r\n")
        val file = web.resolve("index.html").apply { writeText("ok") }
        check(assets.checked(file.absolutePath) == file.absoluteFile)
        val hdr = checkNotNull(assets.header("demo"))
        check(hdr.web && hdr.name == "A = B" && hdr.enabled && !hdr.remove)
        plugin.resolve("disable").createNewFile()
        plugin.resolve("remove").createNewFile()
        check(assets.header("demo") == hdr.copy(enabled = false, remove = true))
        check(assets.header("../demo") == null)
        check(assets.checked(web.resolve("../../other").absolutePath) == null)
        file.delete()
        check(assets.header("demo")?.web == false)
        Files.createSymbolicLink(file.toPath(), meta.toPath().toAbsolutePath())
        check(assets.checked(file.absolutePath) == null && assets.header("demo")?.web == false)
        meta.writeText("id=other")
        check(assets.header("demo") == null)
        println("PASS relative server root, absolute request, WebUI flags, missing index, wrong id and symlink")
    } finally {
        root.deleteRecursively()
    }
}

private suspend fun terminal() {
    val folder = Files.createTempDirectory("terminal-check").toFile()
    val b = TerminalBuffer<String>(20000, folder)
    try {
        b.write("out", "10%\r")
        b.write("out", "20%\n\u001b[3")
        b.write("err", "error\n")
        b.write("out", "1mred\u001b[0m\r\n")
        b.endStreams()
        b.flush()
        check(b.text() == "20%\nerror\nred") { b.toList() }
        b.markScreenStart()
        b.write("out", "old\n\u001b[2Jnew\n")
        b.flush()
        check(b.text() == "20%\nerror\nred\nnew")
        b.clear()
        val chunk = buildString { repeat(100000) { append("line ").append(it).append('\n') } }
        for (part in chunk.chunked(8192)) b.write("out", part)
        b.endStreams()
        b.flush()
        check(b.snapshot.size == 20000 && b.snapshot.head == 80000L)
        check(b.toList().withIndex().all { (i, row) -> row.text == "line " + (80000 + i) })
        b.setUnlimited(true)
        b.flush()
        check(b.snapshot.unlimited && b.lineAt(99999L)?.text == "line 99999")
        repeat(30) { i ->
            repeat(50) { b.write("out", "obsolete\n".repeat(100)) }
            b.clear()
            b.write("err", "new-$i\n")
            b.flush()
            check(b.snapshot.size == 1 && b.text() == "new-$i") { b.snapshot }
        }
        b.setUnlimited(false)
        b.appendLine("err", "last")
        b.flush()
        check(!b.snapshot.unlimited && b.text() == "new-29\nlast")
        println("PASS 100000 lines, 20000 retained, ANSI, CR, interleaving, spool and 30 Clear races")
    } finally {
        b.close()
        folder.deleteRecursively()
    }
    b.write("late", "closed")
    b.flush()
    check(b.lineAt(0) == null)
}

fun main() = runBlocking {
    Looper.getMainLooper()
    withTimeout(60000L) {
        navigation()
        webAssets()
        permissions()
        terminal()
    }
}
