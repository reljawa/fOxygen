package motion

import android.os.Handler
import android.os.Looper
import frb.axeron.manager.ui.navigation.PillMotion
import frb.axeron.manager.ui.navigation.TabAction
import frb.axeron.manager.ui.navigation.TransitionTiming
import frb.axeron.manager.ui.util.TerminalBuffer
import kotlinx.coroutines.*
import java.nio.file.Files
import kotlin.random.Random

// Drive the production tap decisions without a frame between requests. A
// test that checks only the very last destination would miss lost input.
private fun navigation() {
    val tabs = listOf("Home", "Privilege", "Plugin", "Settings")
    val random = Random(15001)
    val motion = PillMotion(tabs.size)
    val timing = TransitionTiming()
    var route = tabs[0]
    val seen = IntArray(3)
    var now = 0L
    val before = FloatArray(tabs.size)
    repeat(1000) {
        repeat(100) {
            val index = random.nextInt(tabs.size)
            if (route == "Settings" && random.nextBoolean()) route = "Appearance"
            val parent = if (route == "Appearance") "Settings" else null
            val expected = when (tabs[index]) {
                route -> TabAction.Reselect
                parent -> TabAction.ReturnToTab
                else -> TabAction.SwitchTab
            }
            for (i in tabs.indices) before[i] = motion.weight(i)
            val action = motion.tap(index, tabs[index], route, parent)
            check(action == expected)
            seen[action.ordinal]++
            check(motion.target == index && motion.press(index) == 1f)
            for (i in tabs.indices) check(before[i] == motion.weight(i))
            if (action != TabAction.Reselect) timing.started(now)
            route = tabs[index]
            if (random.nextBoolean()) {
                val elapsed = random.nextInt(1, 26)
                now += elapsed
                motion.advance(elapsed * 0.001f, 1f)
            }
            var sum = 0f
            for (i in tabs.indices) {
                val weight = motion.weight(i)
                check(weight in 0f..1f)
                sum += weight
            }
            check(kotlin.math.abs(sum - 1f) < 0.0001f)
        }
        repeat(100) { motion.advance(1f / 120f, 1f) }
        check(!motion.running && motion.weight(tabs.indexOf(route)) == 1f)
        now += 1000L
    }
    check(seen.all { it > 0 } && seen.sum() == 100000)
    val burst = TransitionTiming()
    burst.started(0)
    check(!burst.quick(0))
    burst.started(35)
    check(burst.quick(36) && !burst.quick(500))
    burst.started(600)
    check(!burst.quick(600))

    // A -> D -> A before D settles. Geometry and velocity are continuous,
    // and no intermediate tab label should appear.
    for (hz in listOf(60, 90, 120, 144)) {
        val frame = 1f / hz
        motion.place(0f, 0)
        motion.tap(3, tabs[3], tabs[0], null)
        repeat(hz / 20) { motion.advance(frame, 1f) }
        val atTurn = motion.weight(3)
        check(atTurn in 0.1f..0.9f)
        motion.tap(0, tabs[0], tabs[3], null)
        check(motion.weight(3) == atTurn)
        motion.advance(0.0001f, 1f)
        check(motion.weight(3) > atTurn)
        repeat(hz / 2) {
            motion.advance(frame, 1f)
            check(motion.weight(1) == 0f && motion.weight(2) == 0f)
        }
        check(!motion.running && motion.weight(0) == 1f)
    }
    motion.place(1.25f, 1)
    check(motion.weight(1) == 0.75f && motion.weight(2) == 0.25f)
    motion.advance(0.01f, 0f)
    check(!motion.running && motion.weight(1) == 1f)
    println("PASS 100000 synchronous decisions, reselect/return/switch " + seen.joinToString("/"))
    println("PASS reversal at 60/90/120/144 Hz (synthetic), swipe release, animation scale zero")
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
        bannerRegression()
        webAssets()
        permissions()
        terminal()
    }
}
