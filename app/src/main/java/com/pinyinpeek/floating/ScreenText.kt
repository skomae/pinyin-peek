package com.pinyinpeek.floating

import android.graphics.Bitmap
import android.graphics.RectF
import android.util.Log
import android.util.LruCache
import com.pinyinpeek.ocr.OcrEngine
import com.pinyinpeek.ocr.OcrLine
import com.pinyinpeek.translation.AnnotatedWord
import com.pinyinpeek.translation.EnglishAvailability
import com.pinyinpeek.translation.Models
import com.pinyinpeek.translation.WordAnnotator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlin.math.abs

/**
 * Lines that read on from each other, so they are translated together.
 *
 * [english] is the translation. When there isn't one, [fallback] is what gets drawn instead:
 * the dictionary glosses of the words in the block, or their pinyin when the dictionary has
 * nothing ([pinyinOnly]). A block is never left with nothing to draw.
 */
data class TextBlock(
    val chinese: String, val box: RectF, val lineHeight: Float,
    val english: String = "", val fallback: String = "", val pinyinOnly: Boolean = false,
)

/** All the Chinese on a screen. Boxes are in screen pixels. */
data class ScreenText(val words: List<AnnotatedWord>, val blocks: List<TextBlock>) {
    val isEmpty get() = blocks.isEmpty()
}

private fun Char.isHan() = Character.UnicodeScript.of(code) == Character.UnicodeScript.HAN

private val OcrLine.box get() = RectF(chars.first().box).also { b -> chars.forEach { b.union(it.box) } }

/** Characters that a thumbs-up, a speech bubble and other icons get read as. */
private const val LOOK_LIKE_ICONS = "凸凹日曰白口回囗田目甲由自企"
private val ICON_AND_COUNT = Regex("[$LOOK_LIKE_ICONS][\\s\\d.,]*\\d[\\d.,]*\\s*[kKwWmM万]?\\+?")

/** Whether a line has Chinese to read, and not just an icon with a number beside it. */
private fun OcrLine.isChinese() = text.any { it.isHan() } && !ICON_AND_COUNT.matches(text.trim())

/** Reads every line that has Chinese in it. One look only: speed matters more here. */
suspend fun readScreen(screen: Bitmap, annotator: WordAnnotator): ScreenText {
    val lines = OcrEngine.recognizeScreen(screen).lines.filter { it.isChinese() }
    val words = annotator.annotate(lines).filter { w -> w.text.any { it.isHan() } }
    return ScreenText(words, groupLines(lines))
}

/**
 * Reads [part], the piece of the screen that starts [top] pixels down, and keeps the lines
 * that [wants] accepts. Every block comes back on its own, with the words in it.
 */
suspend fun readPart(part: Bitmap, top: Float, annotator: WordAnnotator, wants: (RectF) -> Boolean): List<ScreenText> {
    val lines = OcrEngine.recognizeScreen(part).lines.filter { it.isChinese() }
        .map { l -> if (top == 0f) l else OcrLine(l.chars.map { c -> c.copy(box = RectF(c.box).apply { offset(0f, top) }) }) }
        .filter { wants(it.box) }
    val words = annotator.annotate(lines).filter { w -> w.text.any { it.isHan() } }
    val blocks = groupLines(lines)
    val owner = words.groupBy { w ->
        blocks.indexOfFirst { it.box.contains(w.box.centerX(), w.box.centerY()) }
    }
    return blocks.mapIndexed { i, b -> ScreenText(owner[i].orEmpty(), listOf(b)) }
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

/** The longest one line of English is given before it counts as no answer at all. */
private const val TRANSLATE_MS = 12_000L

/** English for [chinese], or "" if it can't be translated now. */
suspend fun translated(chinese: String): String {
    translations.get(chinese)?.let { return it }
    // An engine that is known not to answer isn't asked again until its retry is due:
    // a read must not spend itself on calls that come back empty.
    if (!EnglishAvailability.canAsk()) return ""
    val english = try {
        withTimeout(TRANSLATE_MS) { Models.translate(chinese) }
    } catch (e: TimeoutCancellationException) { "" }
        catch (e: CancellationException) { throw e } catch (e: Exception) { "" }
    if (english.isNotEmpty()) translations.put(chinese, english)
    return english
}

/**
 * The English layer's text for every block. The translation first; the dictionary glosses
 * when the engine has nothing; the block's pinyin when even the dictionary has nothing.
 * No block is dropped, so the layer can never come out blank.
 */
suspend fun ScreenText.inEnglish(): ScreenText = copy(blocks = inEnglish(listOf(this)).single().blocks)

/** The same for several pieces read together, so a failing engine is judged on all of them. */
suspend fun inEnglish(texts: List<ScreenText>): List<ScreenText> {
    val done = texts.map { t -> t.copy(blocks = t.blocks.map { t.withEnglish(it) }) }
    val out = done.flatMap { it.blocks }
    val translated = out.count { it.english.isNotEmpty() }
    val glossed = out.count { it.english.isEmpty() && !it.pinyinOnly && it.fallback.isNotEmpty() }
    val pinyin = out.count { it.english.isEmpty() && it.pinyinOnly && it.fallback.isNotEmpty() }
    // Nothing translated for a whole screen is the engine not answering, not one odd line.
    if (out.isNotEmpty() && translated == 0 && EnglishAvailability.canAsk()) EnglishAvailability.noteFailure()
    else if (translated > 0) EnglishAvailability.noteSuccess()
    Log.d("PinyinPeek", "floating: english $translated/${out.size} blocks, $glossed glossed, $pinyin pinyin" +
        " (${EnglishAvailability.line()})")
    return done
}

/** The words whose boxes sit in [b], so a block can say what its words mean. */
private fun ScreenText.wordsIn(b: TextBlock): List<AnnotatedWord> {
    val inside = words.filter { b.box.contains(it.box.centerX(), it.box.centerY()) }
    if (inside.isNotEmpty()) return inside
    // A box rounded a pixel off the characters still deserves its gloss.
    return words.filter { w -> RectF.intersects(b.box, w.box) }
}

private suspend fun ScreenText.withEnglish(b: TextBlock): TextBlock {
    val english = translated(b.chinese)
    if (english.isNotEmpty()) return b.copy(english = english)
    val inside = wordsIn(b)
    // Words the dictionary lacks keep their pinyin, so the line still covers the block.
    val line = inside.joinToString(" ") { it.gloss.ifEmpty { it.pinyin } }.trim()
    return b.copy(fallback = line, pinyinOnly = inside.none { it.gloss.isNotEmpty() })
}
