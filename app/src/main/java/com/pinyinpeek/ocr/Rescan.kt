package com.pinyinpeek.ocr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.min

/** What is done to the pixels before reading. */
internal enum class Filter { NONE, CONTRAST, INVERT, SHARPEN, THRESHOLD }

/** One way of looking at the selection. */
internal class Look(val pad: Float, val scale: Float = 1f, val degrees: Float = 0f, val filter: Filter = Filter.NONE)

/** Just the selection, as selected. */
private val PLAIN = Look(pad = 0f)

// Text recognition is sensitive to framing, size, angle and contrast, so a character
// that is misread in one look is often read correctly in another.
internal val LOOKS = listOf(
    Look(pad = 0.05f),
    Look(pad = 0.12f, scale = 0.7f),
    Look(pad = 0.05f, scale = 1.5f),
    Look(pad = 0.05f, degrees = 2.5f),
    Look(pad = 0.05f, degrees = -2.5f),
    Look(pad = 0.10f, filter = Filter.CONTRAST),
    Look(pad = 0.05f, filter = Filter.INVERT),
    Look(pad = 0.05f, filter = Filter.SHARPEN),
    Look(pad = 0.08f, filter = Filter.THRESHOLD),
)

private const val MAX_SIDE = 3000f

/*
 * [area] is in the photo's pixels after turning the photo [degrees] clockwise about its
 * top-left corner, so that the text the user levelled on screen is level for the recogniser
 * too. Boxes come back relative to [area]'s corner.
 */

/**
 * How sure a block has to be to be drawn from an interim look.
 *
 * Most per-pass flicker is a box that cleared this in one look and not the next.
 * The look the user first sees is filtered with it; the looks that decide the final
 * reading are not, so nothing legitimate is lost.
 */
const val INTERIM_MIN_CONFIDENCE = 0.45f

/** Reads [area] once, as it is. */
suspend fun OcrEngine.recognizeArea(
    image: Bitmap, area: Rect, degrees: Float, minConfidence: Float = 0f,
): OcrResult = recognize(image, area, degrees, PLAIN, minConfidence)

/**
 * When [AGREED] looks read the same and no more than [DIFFERED] read something else, the rest
 * rarely change which reading is best: on 300 made-up selections 4 times, twice for the worse.
 */
private const val AGREED = 3
private const val DIFFERED = 2

/** Reads [area] once per look, until enough of them agree. */
suspend fun OcrEngine.recognizeManyWays(image: Bitmap, area: Rect, degrees: Float): List<OcrResult> {
    val results = ArrayList<OcrResult>(LOOKS.size)
    for (look in LOOKS) {
        results += recognize(image, area, degrees, look)
        val same = results.filter { it.text.isNotEmpty() }.groupingBy { it.text }.eachCount().values.maxOrNull() ?: 0
        if (same >= AGREED && results.size - same <= DIFFERED) break
    }
    return results.filter { it.lines.isNotEmpty() }
}

internal suspend fun OcrEngine.recognize(
    image: Bitmap, area: Rect, degrees: Float, look: Look, minConfidence: Float = 0f,
): OcrResult {
    val pad = look.pad * min(area.width(), area.height())
    val w = area.width() + 2 * pad; val h = area.height() + 2 * pad
    val scale = min(look.scale, MAX_SIDE / maxOf(w, h))
    val toLook = Matrix().apply {
        postTranslate(-area.exactCenterX(), -area.exactCenterY())
        postRotate(look.degrees)
        postScale(scale, scale)
        postTranslate(w * scale / 2, h * scale / 2)
    }
    val draw = Matrix().apply { postRotate(degrees); postConcat(toLook) }
    val view = Bitmap.createBitmap((w * scale).toInt().coerceAtLeast(32), (h * scale).toInt().coerceAtLeast(32), Bitmap.Config.ARGB_8888)
    Canvas(view).drawBitmap(image, draw, Paint(Paint.FILTER_BITMAP_FLAG))
    if (look.filter != Filter.NONE) applyFilter(view, look.filter)

    val result = recognize(view, minConfidence)
    view.recycle()
    val back = Matrix().also { toLook.invert(it) }
    val lines = result.lines.mapNotNull { line ->
        val chars = line.chars.mapNotNull { c ->
            val p = floatArrayOf(c.box.centerX(), c.box.centerY()).also(back::mapPoints)
            val x = p[0] - area.left; val y = p[1] - area.top
            // The padding can take in neighbouring text that wasn't selected.
            if (x < 0 || y < 0 || x > area.width() || y > area.height()) return@mapNotNull null
            val hw = c.box.width() / scale / 2; val hh = c.box.height() / scale / 2
            OcrChar(c.char, RectF(x - hw, y - hh, x + hw, y + hh))
        }
        if (chars.isEmpty()) null else OcrLine(chars)
    }
    return OcrResult(lines, result.confidence)
}

/** Turns [bitmap] to grey and filters it in place. */
private fun applyFilter(bitmap: Bitmap, filter: Filter) {
    val w = bitmap.width; val h = bitmap.height
    val px = IntArray(w * h)
    bitmap.getPixels(px, 0, w, 0, 0, w, h)
    val grey = IntArray(px.size) { i ->
        val p = px[i]
        ((p shr 16 and 255) * 77 + (p shr 8 and 255) * 150 + (p and 255) * 29) shr 8
    }
    // Stretch so that all but the darkest and lightest 2% use the full range.
    val histogram = IntArray(256); grey.forEach { histogram[it]++ }
    var low = 0; var high = 255; var n = 0
    while (low < 254 && n + histogram[low] < px.size / 50) n += histogram[low++]
    n = 0
    while (high > low + 1 && n + histogram[high] < px.size / 50) n += histogram[high--]
    val level = IntArray(256) { ((it - low) * 255 / (high - low)).coerceIn(0, 255) }
    for (i in grey.indices) grey[i] = level[grey[i]]

    val out = when (filter) {
        Filter.NONE, Filter.CONTRAST -> grey
        Filter.INVERT -> IntArray(grey.size) { 255 - grey[it] }
        Filter.SHARPEN -> {
            val blur = boxBlur(grey, w, h, 2)
            IntArray(grey.size) { (grey[it] + (grey[it] - blur[it]) * 3 / 2).coerceIn(0, 255) }
        }
        // Compares each pixel with its surroundings, which removes shadows and glare.
        Filter.THRESHOLD -> {
            val around = boxBlur(grey, w, h, (min(w, h) / 12).coerceAtLeast(8))
            IntArray(grey.size) { (128 + (grey[it] - around[it]) * 4).coerceIn(0, 255) }
        }
    }
    for (i in px.indices) px[i] = (255 shl 24) or (out[i] * 0x010101)
    bitmap.setPixels(px, 0, w, 0, 0, w, h)
}

/** Average over a (2r+1) square, using a summed-area table so the radius doesn't affect speed. */
private fun boxBlur(src: IntArray, w: Int, h: Int, r: Int): IntArray {
    val sum = LongArray((w + 1) * (h + 1))
    for (y in 0 until h) {
        var row = 0L
        for (x in 0 until w) {
            row += src[y * w + x]
            sum[(y + 1) * (w + 1) + x + 1] = sum[y * (w + 1) + x + 1] + row
        }
    }
    return IntArray(w * h) { i ->
        val x = i % w; val y = i / w
        val x0 = maxOf(x - r, 0); val x1 = minOf(x + r + 1, w); val y0 = maxOf(y - r, 0); val y1 = minOf(y + r + 1, h)
        val total = sum[y1 * (w + 1) + x1] - sum[y0 * (w + 1) + x1] - sum[y1 * (w + 1) + x0] + sum[y0 * (w + 1) + x0]
        (total / ((x1 - x0) * (y1 - y0))).toInt()
    }
}

/**
 * The distinct readings in [results], most believable first: those that agree with
 * the other looks, that the recogniser was sure of, and that form real words.
 */
fun rankReadings(results: List<OcrResult>, wordShare: (String) -> Float): List<OcrResult> =
    results.groupBy { it.text }.values
        .map { same ->
            val best = same.maxBy { it.confidence }
            val agreement = results.map { similarity(it.text, best.text) }.average().toFloat()
            best to agreement + 0.5f * best.confidence + 0.5f * wordShare(best.text)
        }
        .sortedByDescending { it.second }.map { it.first }

/** 1 for identical strings, 0 for nothing in common (edit distance). */
private fun similarity(a: String, b: String): Float {
    if (a == b) return 1f
    var prev = IntArray(b.length + 1) { it }
    for (i in 1..a.length) {
        val row = IntArray(b.length + 1); row[0] = i
        for (j in 1..b.length) {
            row[j] = minOf(prev[j] + 1, row[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        }
        prev = row
    }
    return 1f - prev[b.length].toFloat() / maxOf(a.length, b.length)
}
