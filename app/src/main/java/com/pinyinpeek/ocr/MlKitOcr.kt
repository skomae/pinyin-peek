package com.pinyinpeek.ocr

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * On-device Chinese text recognition via ML Kit.
 *
 * The Chinese model ships inside the APK (`text-recognition-chinese`), so this reads text
 * with no network and no Play Services involvement. It stays the default engine.
 */
internal object MlKitOcr {

    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    /**
     * Recognises Chinese text in [bitmap], with per-character boxes.
     *
     * [minConfidence] drops lines the recogniser was not sure of, for the quick looks
     * taken while the user waits.
     */
    suspend fun recognize(bitmap: Bitmap, minConfidence: Float = 0f): OcrResult = suspendCancellableCoroutine { cont ->
        val image = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                val found = visionText.textBlocks.flatMap { it.lines }
                val kept = if (minConfidence <= 0f) found else found.filter { it.sureEnough(minConfidence) }
                val lines = kept.mapNotNull(::toLine)
                val confidence = if (kept.isEmpty()) 0f else kept.map { it.confidence }.average().toFloat()
                cont.resume(OcrResult(inReadingOrder(lines), confidence))
            }
            .addOnFailureListener {
                cont.resume(OcrResult.EMPTY)
            }
    }

    /**
     * Whether this line is sure enough to be shown. A line the recogniser gives no
     * confidence for (0, or anything negative) is always kept: Chinese recognition
     * does not always report one, and dropping on a missing value would empty the
     * screen.
     */
    private fun Text.Line.sureEnough(floor: Float): Boolean = confidence <= 0f || confidence >= floor

    /** Vertical text reads in columns from right to left; ML Kit returns them left to right. */
    private fun inReadingOrder(lines: List<OcrLine>): List<OcrLine> {
        if (lines.count { it.vertical == true } <= lines.count { it.vertical == false }) return lines
        val widths = lines.flatMap { l -> l.chars.map { it.box.width() } }.sorted()
        val charWidth = widths[widths.size / 2]
        fun x(line: OcrLine) = line.chars.map { it.box.centerX() }.average().toFloat()

        // A column may come back in several pieces, so group by x before ordering by y.
        val columns = mutableListOf<MutableList<OcrLine>>()
        for (line in lines.sortedByDescending(::x)) {
            val column = columns.lastOrNull()
            if (column != null && x(column.last()) - x(line) < charWidth * 0.6f) column += line
            else columns += mutableListOf(line)
        }
        return columns.flatMap { c -> c.sortedBy { it.chars.first().box.top } }
    }

    private fun toLine(line: Text.Line): OcrLine? {
        val lineBox = line.boundingBox
        val chars = mutableListOf<OcrChar>()
        val elements = line.elements
        if (elements.isEmpty()) {
            if (lineBox != null) chars += splitEvenly(line.text, lineBox)
        } else {
            for (el in elements) {
                val elText = el.text.filterNot { it.isWhitespace() }
                if (elText.isEmpty()) continue
                val symbols = el.symbols.filter { it.boundingBox != null && it.text.isNotBlank() }
                val symText = symbols.joinToString("") { it.text.trim() }
                if (symbols.isNotEmpty() && symText == elText && symbols.all { it.text.trim().length == 1 }) {
                    symbols.forEach { s -> chars += OcrChar(s.text.trim()[0], RectF(s.boundingBox!!)) }
                } else {
                    val box = el.boundingBox ?: lineBox ?: continue
                    chars += splitEvenly(elText, box)
                }
            }
        }
        return if (chars.isEmpty()) null else OcrLine(chars)
    }

    /** Divides [box] into equal cells along its long axis, one per character. */
    private fun splitEvenly(text: String, box: Rect): List<OcrChar> {
        val cs = text.filterNot { it.isWhitespace() }
        if (cs.isEmpty()) return emptyList()
        val vertical = box.height() > box.width() * 1.5f && cs.length > 1
        return cs.mapIndexed { i, c ->
            if (vertical) {
                val step = box.height().toFloat() / cs.length
                OcrChar(c, RectF(box.left.toFloat(), box.top + i * step, box.right.toFloat(), box.top + (i + 1) * step))
            } else {
                val step = box.width().toFloat() / cs.length
                OcrChar(c, RectF(box.left + i * step, box.top.toFloat(), box.left + (i + 1) * step, box.bottom.toFloat()))
            }
        }
    }
}