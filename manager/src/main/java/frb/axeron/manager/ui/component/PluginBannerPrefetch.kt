package frb.axeron.manager.ui.component

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import frb.axeron.manager.ui.util.PluginFiles
import frb.axeron.server.ModuleProp
import frb.axeron.manager.AxeronApplication.Companion.axeronApp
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
private const val MIB = 1024 * 1024

internal fun bannerBudget(maxMiB: Int): Int {
    val heap = Runtime.getRuntime().maxMemory()
    return (heap / 256 * maxMiB).coerceIn(maxMiB * MIB / 4L, maxMiB * MIB.toLong()).toInt()
}

/** One source per plugin per list refresh. The slot survives a rename or reinstall,
 * but only the digest of the actual bytes identifies a decoded image. */
internal class PluginBannerSource(prop: ModuleProp, root: Boolean) {
    // The cache keeps an opaque token, never a plugin or its metadata.
    var revision by mutableStateOf(Any())
        private set
    private var requested = false

    fun invalidate() = synchronized(reads) {
        if (requested) {
            bytes.remove(revision)
            revision = Any()
            requested = false
        }
    }

    val slot = "plugin.v2:${if (root) "root" else "adb"}:${prop.id}"
    private val path = prop.banner
    private val remote = path.startsWith("https://", true) || path.startsWith("http://", true)
    val localPath = if (remote || path.startsWith('/') || ".." in path.split('/')) null else {
        val dir = File(PathHelper.getWorkingPath(root, AxeronApiConstant.folder.PARENT_PLUGIN), prop.id)
        File(dir, path.split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")).absolutePath
    }

    // A scroll back into view reuses the result. A fresh plugin listing checks
    // the content again even if a ZIP preserved timestamps, version and length.
    fun cached(): BannerData? = bytes.get(revision)

    suspend fun load(key: Any = revision, prior: BannerData? = null): BannerData? {
        val task = synchronized(reads) {
            if (key !== revision) return null
            requested = true
            bytes.get(key)?.let { return it }
            reads.getOrPut(key) {
                scope.async(start = CoroutineStart.LAZY) {
                    try {
                        gate.withPermit {
                            if (revision !== key) return@withPermit null
                            val fresh = read() ?: return@withPermit null
                            // Reuse the painter's existing bytes after an unchanged refresh.
                            val result = if (prior != null && prior.digest == fresh.digest) prior else fresh
                            synchronized(reads) {
                                if (revision !== key) null else {
                                    // LruCache.put of an oversized item evicts the whole cache.
                                    if (result.bytes.size <= bytes.maxSize()) bytes.put(key, result)
                                    result
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    } finally {
                        synchronized(reads) { reads.remove(key) }
                    }
                }
            }
        }
        return task.await()?.takeIf { key === revision }
    }

    private fun read(): BannerData? {
        val raw = if (remote) {
            // Revalidate the same URL using OkHttp's shared ETag/Last-Modified cache.
            // Coil receives bytes, so an obsolete URL disk entry cannot win.
            val request = Request.Builder().url(path).header("Cache-Control", "max-age=0").build()
            axeronApp.okhttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body ?: return null
                body.byteStream().use { it.readBannerBytes(MAX_BANNER_BYTES, body.contentLength()) }
            }
        } else {
            PluginFiles.open(localPath ?: return null)
                ?.use { it.readBannerBytes(MAX_BANNER_BYTES) }
        } ?: return null
        if (raw.isEmpty()) return null
        return BannerData(raw, bannerDigest(raw))
    }

    companion object {
        private val gate = Semaphore(2)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val reads = HashMap<Any, Deferred<BannerData?>>()
        private val bytes = object : LruCache<Any, BannerData>(bannerBudget(8)) {
            override fun sizeOf(key: Any, value: BannerData) = value.bytes.size
        }

        fun trimMemory() = bytes.evictAll()
    }
}

internal class BannerData(val bytes: ByteArray, val digest: String)

internal fun bannerDigest(data: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(data).toHexString()

// Prepare just the next local card after scrolling stops. Never replace a
// validated frame, and never launch a speculative HTTP request.
internal suspend fun PluginBannerSource.prefetchStill(edge: Int) {
    if (localPath == null || hasBannerFrame(slot)) return
    val key = revision
    withContext(Dispatchers.IO) {
        val data = load(key) ?: return@withContext
        ensureActive()
        if (hasBannerFrame(slot)) return@withContext
        val frame = decodeBannerStill(data.bytes, edge) ?: return@withContext
        ensureActive()
        if (revision === key) BannerFrameCache.putFrame(slot, frame, contentId = data.digest)
    }
}

internal fun decodeBannerStill(bytes: ByteArray, targetEdge: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val options = BitmapFactory.Options().apply {
        inSampleSize = stillSampleSize(bounds.outWidth, bounds.outHeight, targetEdge)
    }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}
