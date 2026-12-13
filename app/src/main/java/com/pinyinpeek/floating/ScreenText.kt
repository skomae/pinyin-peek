package com.pinyinpeek.floating

import android.graphics.Bitmap
import android.graphics.RectF
import android.util.LruCache
import com.pinyinpeek.ocr.OcrEngine
import com.pinyinpeek.ocr.OcrLine
import com.pinyinpeek.translation.AnnotatedWord
import com.pinyinpeek.translation.Models
import com.pinyinpeek.translation.WordAnnotator
import kotlin.math.abs

/** Lines that read on from each other, so they are translated together. */
data class TextBlock(val chinese: String, val box: RectF, val lineHeight: Float, val english: String = "")

/** All the Chinese on a screen. Boxes are in screen pixels. */
data class ScreenText(val words: List<AnnotatedWord>, val blocks: List<TextBlock>) {
    val isEmpty get() = blocks.isEmpty()
}

private fun Char.isHan() = Character.UnicodeScript.of(code) == Character.UnicodeScript.HAN

private val OcrLine.box get() = RectF(chars.first().box).also { b -> chars.forEach { b.union(it.box) } }

/** Reads every line that has Chinese in it. One look only: speed matters more here. */
suspend fun readScreen(screen: Bitmap, annotator: WordAnnotator): ScreenText {
    val lines = OcrEngine.recognize(screen).lines.filter { l -> l.text.any { it.isHan() } }
    val words = annotator.annotate(lines).filter { w -> w.text.any { it.isHan() } }
    return ScreenText(words, groupLines(lines))
}

internal fun groupLines(lines: List<OcrLine>): List<TextBlock> {
    val blocks = mutableListOf<TextBlock>()
    val vertical = lines.filter { it.vertical == true }
    for (l in vertical) blocks += TextBlock(l.text, l.box, l.box.width())
    for (l in (lines - vertical.toSet()).sortedBy { it.box.top }) {
        val box = l.box; val h = box.height()
        val at = blocks.indexOfLast { b ->
            b.lineHeight.let { maxOf(it, h) / minOf(it, h) < 1.35f } &&
                box.top - b.box.bottom in -0.5f * h..0.8f * h && abs(box.left - b.box.left) < 2.5f * h
        }
        if (at < 0) blocks += TextBlock(l.text, box, h)
        else blocks[at] = blocks[at].let { it.copy(chinese = it.chinese + l.text, box = RectF(it.box).apply { union(box) }) }
    }
    return blocks
}

private val translations = LruCache<String, String>(500)

/** English for [chinese], or "" if it can't be translated now. */
suspend fun translated(chinese: String): String {
    translations.get(chinese)?.let { return it }
    if (Models.status.value != Models.Status.READY) return ""
    val english = try { Models.translate(chinese) } catch (e: kotlinx.coroutines.TimeoutCancellationException) { "" }
        catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { "" }
    if (english.isNotEmpty()) translations.put(chinese, english)
    return english
}

suspend fun ScreenText.inEnglish() = copy(blocks = blocks.map { it.copy(english = translated(it.chinese)) })
