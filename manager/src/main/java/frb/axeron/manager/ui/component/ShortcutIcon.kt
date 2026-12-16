package frb.axeron.manager.ui.component

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect

const val SHORTCUT_ICON_SIZE_PX = 288
private const val ADAPTIVE_CANVAS_PX = 432
private const val BACKDROP_BLUR_PX = 16
private const val SHORTCUT_IMAGE_MAX_BYTES = 16 * 1024 * 1024

fun squareBitmap(source: Bitmap, size: Int = SHORTCUT_ICON_SIZE_PX): Bitmap {
    val side = minOf(source.width, source.height)
    val left = (source.width - side) / 2
    val top = (source.height - side) / 2
    val cropped = Bitmap.createBitmap(source, left, top, side, side)
    if (side == size) return cropped
    val scaled = Bitmap.createScaledBitmap(cropped, size, size, true)
    if (scaled !== cropped && cropped !== source) cropped.recycle()
    return scaled
}

fun adaptiveShortcutBitmap(source: Bitmap): Bitmap {
    val canvasSize = ADAPTIVE_CANVAS_PX
    val windowSize = canvasSize * 2 / 3
    val inset = (canvasSize - windowSize) / 2
    val result = Bitmap.createBitmap(canvasSize, canvasSize, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(result)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    canvas.drawColor(Color.WHITE)
    val backdrop = Bitmap.createScaledBitmap(source, BACKDROP_BLUR_PX, BACKDROP_BLUR_PX, true)
    canvas.drawBitmap(backdrop, null, Rect(0, 0, canvasSize, canvasSize), paint)
    if (backdrop !== source) backdrop.recycle()
    canvas.drawBitmap(source, null, Rect(inset, inset, inset + windowSize, inset + windowSize), paint)
    return result
}

internal fun InputStream.readLimited(limit: Int): ByteArray? {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(32 * 1024)
    var total = 0
    while (true) {
        val read = read(buffer)
        if (read < 0) break
        total += read
        if (total > limit) return null
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

private fun decodeSampled(bytes: ByteArray): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    val shortSide = minOf(bounds.outWidth, bounds.outHeight)
    while (shortSide / (sample * 2) >= SHORTCUT_ICON_SIZE_PX) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}

fun decodeShortcutBitmap(bytes: ByteArray): Bitmap? {
    val decoded = decodeSampled(bytes) ?: return null
    val square = squareBitmap(decoded)
    if (square !== decoded) decoded.recycle()
    return square
}

suspend fun readShortcutBitmap(context: Context, uri: Uri): Bitmap? = withContext(Dispatchers.IO) {
    try {
        val bytes = context.contentResolver.openInputStream(uri)?.use {
            it.readLimited(SHORTCUT_IMAGE_MAX_BYTES)
        } ?: return@withContext null
        decodeShortcutBitmap(bytes)
    } catch (e: Exception) {
        null
    }
}

internal suspend fun loadPluginBannerBitmap(source: PluginBannerSource): Bitmap? {
    val data = source.load() ?: return null
    return withContext(Dispatchers.Default) { decodeShortcutBitmap(data.bytes) }
}
