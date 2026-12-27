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
     * first. A line that is plainly a menu row — two or more item prices on it — is
     * split at its prices instead, so every item is translated on its own rather than
     * the row becoming one run-on sentence. Vertical flows come first, matching the
     * order the floating mode draws them.
     */
    fun split(lines: List<OcrLine>): List<Sentence> {
        val out = mutableListOf<Sentence>()
        for (line in lines.filter { isVertical(it) }) out += splitChars(line.chars)
        val horizontal = lines.filterNot { isVertical(it) }.sortedBy { it.box().top }
        val pending = mutableListOf<OcrLine>()
        for (line in horizontal) {
            val text = line.chars.joinToString("") { it.char.toString() }
            val ends = menuSplitEnds(text)
            if (ends == null) {
                pending += line
                continue
            }
            // A menu row stands apart: flush the prose around it, then cut at the prices.
            for (block in groupBlocks(pending)) out += splitChars(block.chars)
            pending.clear()
            out += menuSentences(line.chars, ends)
        }
        for (block in groupBlocks(pending)) out += splitChars(block.chars)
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

    private fun isPriceDigit(c: Char): Boolean = c in '0'..'9' || c in '\uFF10'..'\uFF19'

    /**
     * The price tokens in [text] as (start, end) pairs — "3元", "1.5元",
     * "5元/3个". Internal: [MenuReader] asks whether a line carries any price to
     * find the board, and this is the one scanner both of them use.
     */
    internal fun priceTokens(text: String): List<Pair<Int, Int>> {
        val tokens = mutableListOf<Pair<Int, Int>>()
        var i = 0
        while (i < text.length) {
            if (!isPriceDigit(text[i])) { i++; continue }
            val start = i
            var j = i
            while (j < text.length && isPriceDigit(text[j])) j++
            if (j + 1 < text.length && (text[j] == '.' || text[j] == '．') && isPriceDigit(text[j + 1])) {
                j += 2
                while (j < text.length && isPriceDigit(text[j])) j++
            }
            if (j >= text.length || text[j] !in PRICE_UNITS) { i = j; continue }
            j++ // the unit
            // One trailing quantity — "5元/3个", "10元3份": a mark, digits, a unit.
            var q = j
            if (q < text.length && text[q] in PRICE_MARKS) q++
            val digits = q
            while (q < text.length && isPriceDigit(text[q])) q++
            if (q > digits && q < text.length && text[q] in PRICE_UNITS) q++
            j = q
            tokens += start to j
            i = j
        }
        return tokens
    }

    /** Whether [text] carries at least one price token. */
    internal fun hasPrice(text: String): Boolean = priceTokens(text).isNotEmpty()

    /**
     * The end offsets of every price token in [text], or null when the line is not
     * a menu row: fewer than two tokens, or an item slot without two letters of
     * its own. "从3元涨到5元" is prose carrying two prices and stays whole;
     * "3元 5元" is a price pair the bare-price filter drops.
     */
    private fun menuSplitEnds(text: String): IntArray? {
        val tokens = priceTokens(text)
        if (tokens.size < 2) return null
        // Every item slot must carry a word of its own: the text before each token,
        // two or more Han or ASCII letters. A slot of only digits or units means the
        // tokens are not item prices.
        var prevEnd = 0
        for ((idx, token) in tokens.withIndex()) {
            val slot = text.substring(prevEnd, token.first)
            val words = slot.count { isHan(it) || (it.isLetter() && it.code < 128) }
            if (words < 2) {
                // The first slot may be empty: the recogniser sometimes drops the
                // first item's name and the row starts with its price ("3元 粉条
                // 鲜肉包 2元 …"). Any other short slot means the tokens are not
                // item prices — "从3元涨到5元" carries one letter before its first.
                if (idx == 0 && words == 0) { prevEnd = token.second; continue }
                return null
            }
            prevEnd = token.second
        }
        return tokens.map { it.second }.toIntArray()
    }

    /** The sentences of one menu row, cut at its price tokens; the tail after the last is one too. */
    private fun menuSentences(chars: List<OcrChar>, ends: IntArray): List<Sentence> {
        val out = mutableListOf<Sentence>()
        var start = 0
        for (end in ends) {
            if (start < end) {
                val s = sentence(chars, start, end)
                out += s.copy(text = s.text.trim())
            }
            start = end
        }
        if (start < chars.size) {
            val s = sentence(chars, start, chars.size)
            out += s.copy(text = s.text.trim())
        }
        return out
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