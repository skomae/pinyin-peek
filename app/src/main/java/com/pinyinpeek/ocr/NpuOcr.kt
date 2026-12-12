package com.pinyinpeek.ocr

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.system.Os
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Reads level Chinese text on a Snapdragon's NPU with PP-OCRv5 mobile: one model finds the
 * lines, another reads them. Whatever goes wrong, [recognize] returns null and ML Kit reads.
 *
 * The models come from `scripts/npu-models/make.sh` and may be missing from a build.
 */
internal object NpuOcr {

    private const val TAG = "NpuOcr"
    private const val PREFS = "pinyin_peek_settings"
    private const val KEY_ON = "npu_reading"
    private const val KEY_STRIKES = "npu_strikes"
    /** Change when the models or the library do, so the old compiled ones are thrown away. */
    private const val MODELS = "ppocr-v5-b-ort1.29.0"
    private const val ASSETS = "ppocr"

    /** Snapdragons this was tested on. Each needs its NPU generation's library in the APK. */
    private val CHIPS = setOf("SM8850")
    private val READ_WIDTHS = intArrayOf(320, 640, 960, 1280)
    private const val FIND_HEIGHT = 1280
    private const val READ_HEIGHT = 48
    /** Between lines sharing a strip. Less, and characters at the ends get lost. */
    private const val GAP = 32

    private const val TEXT = 0.3f
    private const val SURE_LINE = 0.5f
    private const val SURE_READ = 0.5f
    /** Character size in a line's box, when the line is too short to measure it. */
    private const val EM = 0.775f

    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Mutex()
    private val status_ = MutableStateFlow("")
    val statusFlow: StateFlow<String> get() = status_
    val status: String get() = status_.value

    /** Whether to offer the NPU at all. */
    var supported = false; private set
    /** The user's choice. */
    @Volatile var on = false; private set
    @Volatile private var ready = false
    /** It went wrong since the app started. Not tried again until the user turns it on again. */
    @Volatile private var failed = false

    private val sessions = HashMap<String, OrtSession>()
    private var chars = emptyList<String>()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    /** There while the NPU is at work. Still there at the next start: the app died during it. */
    private val working by lazy { File(app.noBackupFilesDir, "npu-working") }

    private fun prefs() = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun init(context: Context) {
        app = context
        val chip = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL.uppercase().substringBefore('-') else ""
        supported = chip in CHIPS && app.assets.list(ASSETS)?.contains("chars.txt") == true
        on = supported && prefs().getBoolean(KEY_ON, false)
        var strikes = prefs().getInt(KEY_STRIKES, 0)
        if (working.exists()) {
            working.delete()
            prefs().edit().putInt(KEY_STRIKES, ++strikes).commit()
            Log.w(TAG, "the app closed during NPU work, $strikes time(s) running")
        }
        // Once may be Android clearing memory. Twice running isn't a coincidence.
        if (strikes >= 2) fail("Off until you turn it on again: the app closed twice while using it.")
        Log.i(TAG, "chip=$chip supported=$supported on=$on")
        if (on && !failed) scope.launch { prepare() }
    }

    fun turn(context: Context, to: Boolean) {
        on = to && supported
        prefs().edit().putBoolean(KEY_ON, on).putInt(KEY_STRIKES, 0).apply()
        failed = false
        Log.i(TAG, "turned ${if (on) "on" else "off"}")
        scope.launch { if (on) prepare() else lock.withLock { if (!on) release() } }
    }

    private fun release() {
        ready = false
        sessions.values.forEach { runCatching { it.close() } }
        sessions.clear()
    }

    private fun fail(why: String) { failed = true; ready = false; status_.value = why }

    /** Loads the models. The first time the NPU has to compile them, so ML Kit reads meanwhile. */
    suspend fun prepare() = withContext(Dispatchers.Default) {
        lock.withLock {
            if (!on || ready || failed) return@withLock
            status_.value = "Getting ready…"
            val t0 = SystemClock.elapsedRealtime()
            try {
                atWork {
                    val dir = File(app.noBackupFilesDir, MODELS)
                    unpack(dir)
                    chars = listOf("") + File(dir, "chars.txt").readText().split("\n") + " "
                    // Where the NPU looks for its half of the library.
                    Os.setenv("ADSP_LIBRARY_PATH", app.applicationInfo.nativeLibraryDir, true)
                    for (name in listOf("find_576", "find_1184") + READ_WIDTHS.map { "read_$it" }) sessions[name] = load(dir, name)
                }
                ready = true
                status_.value = "Ready."
                Log.i(TAG, "ready after ${SystemClock.elapsedRealtime() - t0}ms")
            } catch (e: Throwable) {
                // Throwable: a missing native library is an Error.
                Log.w(TAG, "can't use the NPU", e)
                release(); fail("Couldn't start on this phone, so the engine above is reading.")
            }
        }
    }

    private fun unpack(dir: File) {
        val done = File(dir, "unpacked")
        if (done.exists()) return
        app.noBackupFilesDir.listFiles()?.filter { it.name.startsWith("ppocr-") }?.forEach { it.deleteRecursively() }
        dir.mkdirs()
        for (f in app.assets.list(ASSETS).orEmpty()) app.assets.open("$ASSETS/$f").use { i -> File(dir, f).outputStream().use { i.copyTo(it) } }
        done.createNewFile()
    }

    private fun load(dir: File, name: String): OrtSession {
        val compiled = File(dir, "$name.npu.onnx")
        fun open(): OrtSession = OrtSession.SessionOptions().use { o ->
            // All of it on the NPU or none: half on the CPU would be slower than ML Kit.
            o.addConfigEntry("session.disable_cpu_ep_fallback", "1")
            if (!compiled.exists()) {
                o.addConfigEntry("ep.context_enable", "1")
                o.addConfigEntry("ep.context_embed_mode", "1")
                o.addConfigEntry("ep.context_file_path", compiled.path)
            }
            o.addQnn(mapOf("backend_path" to "libQnnHtp.so", "htp_performance_mode" to "burst",
                "htp_graph_finalization_optimization_mode" to "3", "enable_htp_fp16_precision" to "1"))
            OrtEnvironment.getEnvironment().createSession((if (compiled.exists()) compiled else File(dir, "$name.onnx")).path, o)
        }
        if (!compiled.exists()) return open()
        // A phone update can make the compiled one unusable; then compile it again.
        return try { open() } catch (e: Exception) { Log.w(TAG, "compiling $name again", e); compiled.delete(); open() }
    }

    private inline fun <T> atWork(block: () -> T): T {
        working.createNewFile()
        try { return block() } finally { working.delete() }
    }

    /** The lines on [screen], or null when the NPU can't say. */
    suspend fun recognize(screen: Bitmap): OcrResult? = withContext(Dispatchers.Default) {
        if (!ready) return@withContext null
        lock.withLock {
            if (!ready) return@withLock null
            try {
                val t0 = SystemClock.elapsedRealtime()
                val lines = atWork { readLines(screen, findLines(screen)) }
                if (prefs().getInt(KEY_STRIKES, 0) > 0) prefs().edit().putInt(KEY_STRIKES, 0).apply()
                Log.i(TAG, "read ${lines.size} line(s) in ${SystemClock.elapsedRealtime() - t0}ms")
                OcrResult(lines.map { it.first }, if (lines.isEmpty()) 0f else lines.map { it.second }.average().toFloat())
            } catch (e: CancellationException) {
                // Live gave up on this picture. Nothing is wrong with the NPU.
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "reading failed", e)
                release(); fail("Stopped working, so the engine above is reading.")
                null
            }
        }
    }

    private fun bytesOf(b: Bitmap): ByteBuffer =
        ByteBuffer.allocateDirect(b.byteCount).order(ByteOrder.nativeOrder()).also { b.copyPixelsToBuffer(it); it.rewind() }

    private fun run(name: String, pixels: ByteBuffer, w: Int, h: Int, take: (OrtSession.Result) -> Unit) {
        OnnxTensor.createTensor(OrtEnvironment.getEnvironment(), pixels, longArrayOf(1, h.toLong(), w.toLong(), 4), OnnxJavaType.UINT8).use { t ->
            sessions.getValue(name).run(mapOf("px" to t)).use(take)
        }
    }

    private fun findLines(screen: Bitmap): List<Rect> {
        val h = FIND_HEIGHT; val w = if (screen.width > 1300) 1184 else 576
        val scale = minOf(h / screen.height.toFloat(), w / screen.width.toFloat(), 1f)
        val small = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(small).drawBitmap(screen, null, Rect(0, 0, (screen.width * scale).roundToInt(), (screen.height * scale).roundToInt()), paint)
        val map = FloatArray(w * h)
        run("find_$w", bytesOf(small), w, h) { (it.get(0) as OnnxTensor).floatBuffer.get(map) }
        small.recycle()
        return linesIn(map, w, h).mapNotNull { b ->
            Rect((b[0] / scale).roundToInt().coerceAtLeast(0), (b[1] / scale).roundToInt().coerceAtLeast(0),
                (b[2] / scale).roundToInt().coerceAtMost(screen.width), (b[3] / scale).roundToInt().coerceAtMost(screen.height))
                .takeIf { it.width() > 0 && it.height() > 0 }
        }
    }

    /** Every patch of text in [map] is a line. The model marks them thinner than they are. */
    internal fun linesIn(map: FloatArray, w: Int, h: Int): List<FloatArray> {
        val seen = BooleanArray(w * h); val todo = IntArray(w * h); val out = ArrayList<FloatArray>()
        for (start in map.indices) {
            if (seen[start] || map[start] <= TEXT) continue
            var n = 0; var at = 0; todo[n++] = start; seen[start] = true
            var x0 = w; var y0 = h; var x1 = 0; var y1 = 0
            while (at < n) {
                val p = todo[at++]; val x = p % w; val y = p / w
                if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
                for (ny in maxOf(0, y - 1)..minOf(h - 1, y + 1)) for (nx in maxOf(0, x - 1)..minOf(w - 1, x + 1)) {
                    val q = ny * w + nx
                    if (!seen[q] && map[q] > TEXT) { seen[q] = true; todo[n++] = q }
                }
            }
            val bw = x1 - x0 + 1; val bh = y1 - y0 + 1
            if (bw < 4 || bh < 4) continue
            var sum = 0f
            for (y in y0..y1) for (x in x0..x1) sum += map[y * w + x]
            if (sum / (bw * bh) < SURE_LINE) continue
            val grow = bw * bh * 1.5f / (2 * (bw + bh))
            out += floatArrayOf(x0 - grow, y0 - grow, x0 + bw + grow, y0 + bh + grow)
        }
        return out
    }

    /** Line number [line] starts at [x] on its strip and takes [width]. */
    internal class Placed(val line: Int, val x: Int, val width: Int)
    internal class Strip { var used = -GAP; val lines = ArrayList<Placed>() }

    /** Puts short lines side by side: one full strip costs the NPU far less than several short ones. */
    internal fun pack(widths: List<Int>): List<Strip> {
        val most = READ_WIDTHS.last(); val out = ArrayList<Strip>()
        for (i in widths.indices.sortedByDescending { widths[it] }) {
            val w = widths[i].coerceIn(1, most)
            val s = out.firstOrNull { it.used + GAP + w <= most } ?: Strip().also { out += it }
            s.lines += Placed(i, s.used + GAP, w); s.used += GAP + w
        }
        return out
    }

    private suspend fun readLines(screen: Bitmap, lines: List<Rect>): List<Pair<OcrLine, Float>> = coroutineScope {
        val strips = pack(lines.map { (it.width() * READ_HEIGHT / it.height().toFloat()).roundToInt() })
        val read = arrayOfNulls<Pair<OcrLine, Float>>(lines.size)
        // The next strips are drawn while the NPU reads this one.
        for ((strip, pixels) in strips.map { it to async { draw(screen, lines, it) } }) {
            val w = widthFor(strip); val best = IntArray(w / 8); val sure = FloatArray(w / 8)
            run("read_$w", pixels.await(), w, READ_HEIGHT) { r ->
                (r.get(0) as OnnxTensor).intBuffer.get(best); (r.get(1) as OnnxTensor).floatBuffer.get(sure)
            }
            for (p in strip.lines) read[p.line] = lineFrom(best, sure, p, lines[p.line])
        }
        read.filterNotNull()
    }

    private fun widthFor(s: Strip) = READ_WIDTHS.first { s.used <= it }

    private fun draw(screen: Bitmap, lines: List<Rect>, s: Strip): ByteBuffer {
        val strip = Bitmap.createBitmap(widthFor(s), READ_HEIGHT, Bitmap.Config.ARGB_8888)
        strip.eraseColor(Color.rgb(127, 127, 127))
        val canvas = Canvas(strip); val paint = Paint(paint)
        for (p in s.lines) canvas.drawBitmap(screen, lines[p.line], Rect(p.x, 0, p.x + p.width, READ_HEIGHT), paint)
        return bytesOf(strip).also { strip.recycle() }
    }

    /** The model answers every 8 pixels of the strip; these are the answers within [p]. */
    private fun lineFrom(best: IntArray, sure: FloatArray, p: Placed, line: Rect): Pair<OcrLine, Float>? {
        // The same answer several steps running is one character, in the middle of them.
        val text = ArrayList<Char>(); val xs = ArrayList<Float>(); var trust = 0f
        var i = 0
        while (i < best.size) {
            var j = i; var s = sure[i]
            while (j + 1 < best.size && best[j + 1] == best[i]) { j++; s = maxOf(s, sure[j]) }
            val c = chars[best[i]]; val x = (i + j + 1) * 4f - p.x
            if (c.length == 1 && c != " " && x >= -4 && x <= p.width + 4) {
                text += c[0]; xs += line.left + x * line.width() / p.width; trust += s
            }
            i = j + 1
        }
        if (text.isEmpty() || trust / text.size < SURE_READ) return null
        val boxes = boxesFor(text, xs, line.top.toFloat(), line.bottom.toFloat())
        return OcrLine(text.mapIndexed { k, c -> OcrChar(c, boxes[k]) }) to trust / text.size
    }

    /** Where each character is, from the middles the model gives: Chinese is as wide as it is high. */
    internal fun boxesFor(text: List<Char>, xs: List<Float>, top: Float, bottom: Float): List<RectF> {
        fun wide(c: Char) = c.code >= 0x2E80
        val gaps = (1 until xs.size).filter { wide(text[it]) && wide(text[it - 1]) }.map { xs[it] - xs[it - 1] }.sorted()
        val em = if (gaps.isEmpty()) (bottom - top) * EM else gaps[gaps.size / 2].coerceIn((bottom - top) * 0.5f, bottom - top)
        val y = (top + bottom) / 2
        return xs.mapIndexed { i, x ->
            val half = em * if (wide(text[i])) 0.5f else 0.28f
            RectF(x - half, y - em / 2, x + half, y + em / 2)
        }
    }
}
