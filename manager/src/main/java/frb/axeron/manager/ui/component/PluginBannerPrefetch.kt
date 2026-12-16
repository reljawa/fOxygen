package frb.axeron.manager.ui.component

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.IBinder
import android.util.LruCache
import frb.axeron.api.Axeron
import frb.axeron.api.AxeronFileService
import frb.axeron.manager.AxeronApplication.Companion.axeronApp
import frb.axeron.server.PluginInfo
import frb.axeron.shared.AxeronApiConstant
import frb.axeron.shared.PathHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

private const val MAX_BANNER_BYTES = 16 * 1024 * 1024
private const val MAX_FRAME_EDGE = 720

/** One source per plugin per list refresh. The slot survives a rename or reinstall,
 * but only the digest of the actual bytes identifies a decoded image. */
internal class PluginBannerSource(plugin: PluginInfo, root: Boolean) {
    private val prop = plugin.prop
    val slot = "plugin.v2:${if (root) "root" else "adb"}:${prop.id}"
    private val path = prop.banner
    private val remote = path.startsWith("https://", true) || path.startsWith("http://", true)
    private val dir = File(PathHelper.getWorkingPath(root, AxeronApiConstant.folder.PARENT_PLUGIN), prop.id)

    // A scroll back into view reuses the result. A fresh plugin listing checks
    // the content again even if a ZIP preserved timestamps, version and length.
    fun cached(): BannerData? = bytes.get(this)

    suspend fun load(): BannerData? {
        cached()?.let { return it }
        val task = synchronized(reads) {
            reads.getOrPut(this) {
                scope.async(start = CoroutineStart.LAZY) {
                    try {
                        gate.withPermit { cached() ?: read()?.also { bytes.put(this@PluginBannerSource, it) } }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    } finally {
                        synchronized(reads) { reads.remove(this@PluginBannerSource) }
                    }
                }
            }
        }
        return task.await()
    }

    private fun read(): BannerData? {
        val raw = if (remote) {
            // Revalidate the same URL using OkHttp's shared ETag/Last-Modified cache.
            // Coil receives bytes, so an obsolete URL disk entry cannot win.
            val request = Request.Builder().url(path).header("Cache-Control", "max-age=0").build()
            axeronApp.okhttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body ?: return null
                if (body.contentLength() > MAX_BANNER_BYTES) return null
                body.byteStream().use { it.readLimited(MAX_BANNER_BYTES) }
            }
        } else {
            if (path.startsWith('/') || ".." in path.split('/')) return null
            fileService()?.setFileInputStream(File(dir, path).absolutePath)
                ?.use { it.readLimited(MAX_BANNER_BYTES) }
        } ?: return null
        if (raw.isEmpty()) return null
        return BannerData(raw, bannerDigest(raw))
    }

    companion object {
        private val gate = Semaphore(2)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val reads = HashMap<PluginBannerSource, Deferred<BannerData?>>()
        private val bytes = object : LruCache<PluginBannerSource, BannerData>(8 * 1024 * 1024) {
            override fun sizeOf(key: PluginBannerSource, value: BannerData) = value.bytes.size
        }

        // AxeronFileService registers a death listener and is retained by the API.
        // Reuse one wrapper until the server binder changes.
        private var binder: IBinder? = null
        private var service: AxeronFileService? = null

        @Synchronized
        private fun fileService(): AxeronFileService? {
            val current = Axeron.getBinder() ?: return null
            if (binder !== current || service == null) {
                binder = current
                service = Axeron.newFileService()
            }
            return service
        }
    }
}

internal class BannerData(val bytes: ByteArray, val digest: String)

internal fun bannerDigest(data: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(data).toHexString()

// Limit speculative work to the first few cards. Other cards load on demand.
// Never publish a speculative still over an existing known-good image.
internal suspend fun prefetchPluginBanners(context: Context, banners: Collection<PluginBannerSource>) {
    if (!context.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("use_banner", true)) return
    withContext(Dispatchers.IO) {
        for (source in banners.take(6)) {
            ensureActive()
            if (hasBannerFrame(source.slot)) continue
            val data = source.load() ?: continue
            val frame = decodeBannerStill(data.bytes) ?: continue
            ensureActive()
            BannerFrameCache.putFrame(source.slot, frame, contentId = data.digest)
        }
    }
}

internal fun decodeBannerStill(bytes: ByteArray): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_FRAME_EDGE) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}
