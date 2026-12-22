package com.pinyinpeek.ocr

import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** One sentence of a reading: its text, and the box covering its characters. */
data class Sentence(val text: String, val box: RectF)

/**
 * Finds the sentences in an OCR reading, so each can be translated on its own.
 *
 * Chinese has no spaces, and the recogniser breaks a paragraph wherever the photo
 * runs out, so line boundaries are not sentence boundaries: a sentence usually spans
 * several lines, and a page holds several sentences. Handing the engine the whole
 * reading glued together gives it a wall of text and a run-on translation; giving it
 * one sentence at a time gives it something it can actually translate. The boundaries
 * are found natively: by punctuation where the text carries any, and by layout where
 * it does not — lines of similar height, close together and aligned left read on from
 * each other, the same rule the floating mode's grouping uses
 * ([com.pinyinpeek.floating.ScreenText]).
 *
 * Layout rules and geometry are field arithmetic on [RectF] and nothing else, so the
 * splitting can be asserted on a JVM, where RectF's methods are stubs.
 */
object SentenceSplitter {

    /** Full stop, question mark, exclamation mark, ellipsis and semicolon end a sentence. */
    private const val TERMINATORS = "\u3002\uFF01\uFF1F\u2026\uFF1B"

    /** Closing quotes and brackets belong to the sentence they close. */
    private const val CLOSERS = "\u300D\u300F\uFF09)\u3011\u300B\u3009\u201D\u2019\u00BB"

    /**
     * The sentences of [lines], in reading order. Vertical columns are read one at a
     * time and each is its own flow; horizontal lines group into paragraphs by layout
     * first. Vertical flows come first, matching the order the floating mode draws them.
     */
    fun split(lines: List<OcrLine>): List<Sentence> {
        val out = mutableListOf<Sentence>()
        for (line in lines.filter { isVertical(it) }) out += splitChars(line.chars)
        val horizontal = lines.filterNot { isVertical(it) }.sortedBy { it.box().top }
        for (block in groupBlocks(horizontal)) out += splitChars(block.chars)
        // Punctuation alone is not worth translating, and neither is a bare price:
        // everyone knows what "2元" says. A sentence is kept when it carries Han or
        // ASCII letters or digits and is not nothing but a price or a quantity.
        return out.filter { s ->
            !isPriceOnly(s.text) && s.text.any { c -> isHan(c) || (c.isLetterOrDigit() && c.code < 128) }
        }
    }

    /** Units and counters a price line is allowed to be made of. */
    private val PRICE_UNITS =
        setOf('元', '块', '钱', '角', '分', '个', '份', '只', '杯', '碗', '瓶', '盒', '包', '斤', '两', '克', '毫', '升',
            '串', '支', '张', '件', '千', '百', '万')

    /** Separators a price line is allowed to be made of. */
    private val PRICE_MARKS = setOf('.', ',', '/', '／', '-', '~', '～', '¥', '￥', '$', '€')

    /**
     * Whether [text] is nothing but a price or a quantity — "2元", "5元/3个", "¥12" —
     * which no one needs translated. A real line carries a word somewhere: "糯米鸡4元"
     * is an item with its price on it, and stays.
     */
    private fun isPriceOnly(text: String): Boolean {
        var hasDigit = false
        for (c in text) {
            when {
                c.isDigit() -> hasDigit = true
                c in PRICE_UNITS || c in PRICE_MARKS || c.isWhitespace() -> {}
                else -> return false
            }
        }
        return hasDigit
    }

    /** Whether [line] runs top to bottom. Field arithmetic, so a JVM test can judge it. */
    private fun isVertical(line: OcrLine): Boolean {
        if (line.chars.size < 2) return false
        val a = line.chars.first().box; val b = line.chars.last().box
        val dy = abs((b.top + b.bottom) - (a.top + a.bottom)) / 2f
        val dx = abs((b.left + b.right) - (a.left + a.right)) / 2f
        return dy > dx
    }

    private fun isHan(c: Char): Boolean =
        c in '\u4E00'..'\u9FFF' || c in '\u3400'..'\u4DBF' || c in '\uF900'..'\uFAFF'

    /** The union of a line's character boxes. */
    private fun OcrLine.box(): RectF =
        if (chars.isEmpty()) RectF() else chars.map { it.box }.reduce { acc, b -> union(acc, b) }

    /** Grows [a] to cover [b], by fields only. */
    private fun union(a: RectF, b: RectF): RectF = RectF().apply {
        left = min(a.left, b.left); top = min(a.top, b.top)
        right = max(a.right, b.right); bottom = max(a.bottom, b.bottom)
    }

    /** One paragraph: the characters of its lines, in reading order, and its extent. */
    private class Block(val lineHeight: Float, var box: RectF, val chars: MutableList<OcrChar>)

    /**
     * Groups [lines] — already in top order — into paragraphs. A line joins the last
     * block whose characters are of comparable height, whose gap from it is one line
     * or less, and whose left edge it shares: the layout rule the floating mode's
     * [com.pinyinpeek.floating.ScreenText] grouping uses, so a wrapped paragraph is
     * one block and two paragraphs never merge.
     */
    private fun groupBlocks(lines: List<OcrLine>): List<Block> {
        val blocks = mutableListOf<Block>()
        for (l in lines) {
            val box = l.box(); val h = box.bottom - box.top
            val at = blocks.indexOfLast { b ->
                val ratio = max(b.lineHeight, h) / min(b.lineHeight, h)
                ratio < 1.35f &&
                    box.top - b.box.bottom in -0.5f * h..0.8f * h &&
                    abs(box.left - b.box.left) < 2.5f * h
            }
            if (at < 0) blocks += Block(h, box, l.chars.toMutableList())
            else blocks[at].let { b -> b.box = union(b.box, box); b.chars += l.chars }
        }
        return blocks
    }

    /**
     * Splits one flow's characters into sentences. A sentence ends at a terminator
     * plus any run of further terminators and closing quotes or brackets after it; a
     * flow that ends without one still yields its remainder, because a photo can cut
     * a sentence off mid-air.
     */
    private fun splitChars(chars: List<OcrChar>): List<Sentence> {
        if (chars.isEmpty()) return emptyList()
        val text = chars.joinToString("") { it.char.toString() }
        val out = mutableListOf<Sentence>()
        var start = 0
        var i = 0
        while (i < text.length) {
            if (text[i] !in TERMINATORS) { i++; continue }
            var end = i
            while (end + 1 < text.length && (text[end + 1] in TERMINATORS || text[end + 1] in CLOSERS)) end++
            out += sentence(chars, start, end + 1)
            start = end + 1
            // Skip the whole run just consumed; a terminator inside it ended this sentence, not the next one.
            i = end + 1
        }
        if (start < text.length) out += sentence(chars, start, text.length)
        return out
    }

    /** The sentence covering characters [from] until [to], with the union of their boxes. */
    private fun sentence(chars: List<OcrChar>, from: Int, to: Int): Sentence {
        val part = chars.subList(from, to)
        val box = part.map { it.box }.reduce { acc, b -> union(acc, b) }
        return Sentence(part.joinToString("") { it.char.toString() }, box)
    }
}