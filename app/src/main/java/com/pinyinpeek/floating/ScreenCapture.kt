package com.pinyinpeek.floating

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import kotlinx.coroutines.delay
import kotlin.math.abs

/** The real size of the screen in pixels, system bars included. */
@Suppress("DEPRECATION")
fun screenSize(context: Context): Point {
    val wm = context.getSystemService(WindowManager::class.java)
    if (Build.VERSION.SDK_INT >= 30) return wm.maximumWindowMetrics.bounds.let { Point(it.width(), it.height()) }
    return Point().also { wm.defaultDisplay.getRealSize(it) }
}

/** A sparse grid of brightness samples, for telling whether the screen changed. */
class Print(val width: Int, private val samples: ByteArray) {

    /** True when more than a blinking cursor or the clock differs, not counting [ignored] areas. */
    fun differsFrom(other: Print, ignored: List<RectF> = emptyList()): Boolean {
        if (width != other.width || samples.size != other.samples.size) return true
        val columns = (width + STEP - 1) / STEP
        var changed = 0; var counted = 0
        for (i in samples.indices) {
            if (ignored.isNotEmpty()) {
                val x = (i % columns * STEP).toFloat(); val y = (i / columns * STEP).toFloat()
                if (ignored.any { it.contains(x, y) }) continue
            }
            counted++
            if (abs((samples[i].toInt() and 0xFF) - (other.samples[i].toInt() and 0xFF)) > 24) changed++
        }
        return changed > counted * 0.004f
    }

    /** The same samples, for [LiveAreas]. */
    val luma: Luma by lazy { ((width + STEP - 1) / STEP).let { Luma(it, samples.size / it, samples) } }

    companion object {
        const val STEP = 16

        fun of(image: Image): Print {
            val plane = image.planes[0]
            val columns = (image.width + STEP - 1) / STEP; val rows = (image.height + STEP - 1) / STEP
            val out = ByteArray(columns * rows)
            for (r in 0 until rows) for (c in 0 until columns) {
                val at = r * STEP * plane.rowStride + c * STEP * plane.pixelStride
                fun channel(i: Int) = plane.buffer.get(at + i).toInt() and 0xFF
                out[r * columns + c] = ((channel(0) * 3 + channel(1) * 6 + channel(2)) / 10).toByte()
            }
            return Print(image.width, out)
        }
    }
}

/**
 * Reads the screen after the user has allowed it. Pictures live in memory only: they
 * are never saved or sent anywhere.
 *
 * The permission covers one MediaProjection and one VirtualDisplay, so both are kept
 * for as long as reading is allowed, and drawing to them is paused in between.
 */
class ScreenCapture(
    private val context: Context, resultCode: Int, data: Intent,
    private val onEnded: () -> Unit,
) {
    private val thread = HandlerThread("screen-capture").apply { start() }
    private val handler = Handler(thread.looper)
    private val lock = Any()

    private val projection: MediaProjection =
        context.getSystemService(MediaProjectionManager::class.java).getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("no media projection")
    private var reader: ImageReader
    private val display: VirtualDisplay
    private var latest: Image? = null
    private var print: Print? = null
    private var active = false
    private var closed = false

    init {
        // Android requires the callback before the display.
        projection.registerCallback(object : MediaProjection.Callback() {
            // The user tapped Stop in the status bar, or locked the phone.
            override fun onStop() { if (!closed) { close(); onEnded() } }
        }, Handler(Looper.getMainLooper()))
        val size = screenSize(context)
        reader = newReader(size)
        display = projection.createVirtualDisplay("pinyin-peek", size.x, size.y, context.resources.configuration.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, null)
            ?: throw IllegalStateException("no virtual display")
    }

    private fun newReader(size: Point) = ImageReader.newInstance(size.x, size.y, PixelFormat.RGBA_8888, 3).apply {
        setOnImageAvailableListener({ r ->
            synchronized(lock) {
                if (closed || r !== reader) return@synchronized
                val image = try { r.acquireLatestImage() } catch (e: IllegalStateException) { null } ?: return@synchronized
                latest?.close()
                if (active) { latest = image; print = null } else { image.close(); latest = null }
            }
        }, handler)
    }

    /** Starts receiving the screen. Nothing received earlier is kept. */
    fun resume() {
        synchronized(lock) { if (closed) return; forget(); active = true }
        display.surface = reader.surface
    }

    fun pause() {
        synchronized(lock) { if (closed) return; active = false; forget() }
        display.surface = null
    }

    private fun forget() { latest?.close(); latest = null; print = null }

    /** For when the phone is turned, folded or unfolded. */
    fun resize() {
        val size = screenSize(context)
        synchronized(lock) {
            if (closed || (size.x == reader.width && size.y == reader.height)) return
            forget()
            val old = reader
            reader = newReader(size)
            display.resize(size.x, size.y, context.resources.configuration.densityDpi)
            display.surface = if (active) reader.surface else null
            old.close()
        }
    }

    /** What the screen looks like now, or null before the first picture arrives. */
    fun print(): Print? = synchronized(lock) { print ?: latest?.let { Print.of(it) }?.also { print = it } }

    /** A copy of the screen, with its print. Only the rows from [top] to [bottom], if given. */
    fun snapshot(top: Int = 0, bottom: Int = Int.MAX_VALUE): Pair<Bitmap, Print>? = synchronized(lock) {
        val image = latest ?: return null
        val plane = image.planes[0]
        val first = top.coerceIn(0, image.height - 1); val height = bottom.coerceIn(first + 1, image.height) - first
        // Rows can be padded, so copy the padding too and then cut it off.
        val padded = Bitmap.createBitmap(plane.rowStride / plane.pixelStride, height, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(plane.buffer.apply { rewind(); position(first * plane.rowStride) })
        val bitmap = if (padded.width == image.width) padded
            else Bitmap.createBitmap(padded, 0, 0, image.width, height).also { padded.recycle() }
        bitmap to print()!!
    }

    private var glance = ByteArray(0)

    /** Like [look], but only good until the next glance: a whole screen is too much to allocate many times a second. */
    fun glance(rect: RectF): Picture? = look(rect) { size -> if (glance.size < size) glance = ByteArray(size); glance }

    /** Every pixel in [rect], or null when there is no picture. */
    fun look(rect: RectF, room: (Int) -> ByteArray = ::ByteArray): Picture? = synchronized(lock) {
        val image = latest ?: return null
        val x0 = rect.left.toInt().coerceIn(0, image.width - 1); val x1 = rect.right.toInt().coerceIn(x0 + 1, image.width)
        val y0 = rect.top.toInt().coerceIn(0, image.height - 1); val y1 = rect.bottom.toInt().coerceIn(y0 + 1, image.height)
        val plane = image.planes[0]; val step = plane.pixelStride; val w = x1 - x0
        val buffer = plane.buffer.duplicate(); val out = room(w * step * (y1 - y0))
        for (y in y0 until y1) { buffer.position(y * plane.rowStride + x0 * step); buffer.get(out, (y - y0) * w * step, w * step) }
        Picture(x0, y0, w, y1 - y0, out, colour = true)
    }

    /** Runs [block] with the picture held still, so that everything it takes is of the same one. */
    fun <R> atOnce(block: () -> R): R = synchronized(lock) { block() }

    /** Waits until nothing has moved for [stillMs], but no longer than [maxMs]. */
    suspend fun awaitStill(stillMs: Long, maxMs: Long) {
        val start = SystemClock.elapsedRealtime()
        var last = print(); var since = start
        while (true) {
            delay(POLL_MS)
            val now = SystemClock.elapsedRealtime(); val p = print()
            if (p != null && (last == null || p.differsFrom(last))) { last = p; since = now }
            if ((last != null && now - since >= stillMs) || now - start >= maxMs) return
        }
    }

    fun close() {
        synchronized(lock) { if (closed) return; forget(); closed = true }
        display.release()
        projection.stop()
        reader.close()
        thread.quitSafely()
    }

    companion object { const val POLL_MS = 60L }
}
