package frb.axeron.server

import android.os.Bundle
import android.os.FileObserver
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.ParcelFileDescriptor
import frb.axeron.shared.AxeronApiConstant
import frb.axeron.shared.PathHelper
import java.io.File
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

// Optional manager extension. No new transaction on the public client API.
const val PLUGIN_UI_TRANSACTION = 0x465855

private object PluginPipe {
    private external fun transfer(input: Int, output: Int): Boolean
    private val loaded by lazy {
        runCatching {
            val dir = checkNotNull(System.getProperty("axeron.library.path"))
            System.load(File(dir, "libaxpipe.so").absolutePath)
        }.isSuccess
    }

    fun copy(file: File, writer: ParcelFileDescriptor) {
        ParcelFileDescriptor.AutoCloseOutputStream(writer).use { out ->
            val reader = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            ParcelFileDescriptor.AutoCloseInputStream(reader).use { input ->
                val sent = loaded && reader.statSize >= 32768L &&
                    try { transfer(reader.fd, writer.fd) } catch (_: LinkageError) { false }
                if (!sent) input.copyTo(out, 65536)
            }
        }
    }
}

internal class PluginUiService(root: Boolean, private val authorize: () -> Unit) : IPluginUi.Stub() {
    private val assets = PluginAssets(PathHelper.getWorkingPath(root, AxeronApiConstant.folder.PARENT_PLUGIN))
    private val base = assets.base
    private val pool = ThreadPoolExecutor(3, 3, 20, TimeUnit.SECONDS, ArrayBlockingQueue(32)).apply {
        allowCoreThreadTimeOut(true)
    }

    override fun webInfo(id: String): Bundle? {
        authorize()
        val header = assets.header(id) ?: return null
        return Bundle().apply {
            putString("name", header.name)
            putBoolean("enabled", header.enabled)
            putBoolean("remove", header.remove)
            putBoolean("web", header.web)
        }
    }

    override fun openAsset(path: String, writer: ParcelFileDescriptor): Boolean {
        var accepted = false
        try {
            authorize()
            val file = assets.checked(path)?.takeIf { it.isFile && it.parentFile != base } ?: return false
            pool.execute {
                try {
                    // Resolve again after queueing in case the plugin was replaced.
                    if (assets.checked(path)?.isFile == true) PluginPipe.copy(file, writer)
                } catch (_: IOException) {
                    // A WebView can cancel a read by closing its pipe.
                } finally {
                    runCatching { writer.close() }
                }
            }
            accepted = true
            return true
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            return false
        } finally {
            if (!accepted) writer.close()
        }
    }

    // One active manager plugin screen. All registration, death and file events
    // are serialized here. Never block the system FileObserver thread on Binder.
    private val events by lazy {
        Handler(HandlerThread("PluginBannerEvents").apply { start() }.looper)
    }
    private var active: Registration? = null

    override fun watch(paths: Array<String>, listener: IPluginChange) {
        authorize()
        events.post {
            val files = paths.take(256).mapNotNull { assets.checked(it) }
                .filter { it.parentFile != base && it.path.count { ch -> ch == '/' } < 40 }
            active?.stop()
            if (files.isNotEmpty()) Registration(files, listener).start()
        }
    }

    override fun unwatch(listener: IPluginChange) {
        authorize()
        events.post {
            active?.takeIf { it.client.asBinder() == listener.asBinder() }?.stop()
        }
    }

    private inner class Registration(val files: List<File>, val client: IPluginChange) : IBinder.DeathRecipient {
        private val observers = mutableListOf<FileObserver>()
        private val pending = mutableSetOf<String>()
        private val flush = Runnable {
            if (active === this) {
                try {
                    pending.forEach { client.changed(it) }
                } catch (_: android.os.RemoteException) {
                    stop()
                }
                pending.clear()
            }
        }

        fun start() {
            try { client.asBinder().linkToDeath(this, 0) } catch (_: android.os.RemoteException) { return }
            active = this
            install()
        }

        override fun binderDied() { events.post { if (active === this) stop() } }

        fun stop() {
            events.removeCallbacks(flush)
            events.removeCallbacks(rearm)
            observers.forEach { it.stopWatching() }
            observers.clear()
            runCatching { client.asBinder().unlinkToDeath(this, 0) }
            active = null
        }

        private val rearm = Runnable { if (active === this) install() }

        @Suppress("DEPRECATION")
        private fun install() {
            observers.forEach { it.stopWatching() }
            observers.clear()
            // Watch ancestor entries too, so an atomic replacement of a plugin
            // directory or a nested asset folder re-arms the child watch.
            val byParent = mutableMapOf<File, MutableMap<String, String>>()
            files.forEach { file ->
                val id = file.path.removePrefix(base.path + "/").substringBefore('/')
                var child = file
                while (child != base) {
                    val dir = child.parentFile ?: break
                    byParent.getOrPut(dir) { mutableMapOf() }[child.name] = id
                    child = dir
                }
            }
            val mask = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.CREATE or
                FileObserver.DELETE_SELF or FileObserver.MOVE_SELF
            for ((dir, names) in byParent) {
                if (observers.size >= 512 || !dir.isDirectory || (dir != base && assets.checked(dir.path) == null)) continue
                val observer = object : FileObserver(dir.path, mask) {
                    override fun onEvent(event: Int, path: String?) {
                        val id = path?.let { names[it] }
                        if (path != null && id == null) return
                        // CREATE alone can expose a half-written image. For regular
                        // files wait for CLOSE_WRITE or an atomic rename.
                        val directory = path != null && byParent.containsKey(File(dir, path))
                        if (!directory && event and FileObserver.CREATE != 0) return
                        events.post {
                            if (active !== this@Registration) return@post
                            if (id == null) pending.addAll(names.values) else pending.add(id)
                            if (path == null || directory) {
                                events.removeCallbacks(rearm)
                                events.postDelayed(rearm, 70)
                            }
                            events.removeCallbacks(flush)
                            events.postDelayed(flush, 140)
                        }
                    }
                }
                observer.startWatching()
                observers.add(observer)
            }
        }
    }
}
