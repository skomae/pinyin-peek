package com.pinyinpeek.ocr

import android.graphics.RectF
import kotlin.math.max
import kotlin.math.min

/**
 * Menu mode's reading: the sentence splitter's output, pruned to the menu board.
 *
 * A menu photo is a board among other things — a stall sign, a QR code, the
 * street behind it — and the recogniser reads all of it, so a whole-image read
 * of a stall turns the sign into sentences. The board is where the prices are:
 * the union of the price-carrying lines, padded by one line height, is the
 * menu, and a sentence that lives outside it is the stall, not the menu. Fewer
 * than three price lines and there is no board to speak of: the reading comes
 * back unpruned, and the button then behaves like whole image.
 *
 * Field arithmetic on [RectF] and string work only, so it asserts on a JVM
 * against the stub android.jar, like [SentenceSplitter].
 */
object MenuReader {

    /**
     * The section headings of a menu, translated natively. The engine reads 包点
     * as "packet point", and a menu's section names are a small closed set that
     * does not need an engine at all. Anything not here goes to the engine.
     */
    private val HEADINGS = mapOf(
        "包点" to "buns & dim sum",
        "点心" to "dim sum",
        "饮品" to "drinks",
        "饮料" to "drinks",
        "酒水" to "drinks",
        "特色" to "specialties",
        "招牌" to "signature dishes",
        "凉菜" to "cold dishes",
        "热菜" to "hot dishes",
        "主食" to "staples",
        "小吃" to "snacks",
        "小食" to "snacks",
        "汤类" to "soups",
        "汤" to "soup",
        "甜品" to "desserts",
        "早餐" to "breakfast",
        "午餐" to "lunch",
        "晚餐" to "dinner",
        "菜单" to "menu",
        "价目表" to "price list",
    )

    /** The dictionary translation of [text] as a menu section heading, or null. */
    fun headingTranslation(text: String): String? = HEADINGS[text.trim()]

    /**
     * The sentences of a menu-mode reading: [SentenceSplitter.split]'s output —
     * so a menu row is already cut at its prices — pruned to the board. The
     * region is the union of the price-carrying lines padded by the tallest
     * one's height; a sentence lives inside it when its centre does.
     */
    fun read(lines: List<OcrLine>): List<Sentence> {
        val all = SentenceSplitter.split(lines)
        val priceLines = lines.filter { SentenceSplitter.hasPrice(it.text) }
        if (priceLines.size < 3) {
            android.util.Log.d("PinyinPeek", "menu: ${priceLines.size} price lines — no board, unpruned")
            return all
        }
        var left = Float.MAX_VALUE; var top = Float.MAX_VALUE
        var right = -Float.MAX_VALUE; var bottom = -Float.MAX_VALUE
        var pad = 0f
        for (line in priceLines) {
            val box = lineBox(line) ?: continue
            left = min(left, box.left); top = min(top, box.top)
            right = max(right, box.right); bottom = max(bottom, box.bottom)
            pad = max(pad, box.bottom - box.top)
        }
        left -= pad; top -= pad; right += pad; bottom += pad
        // Every decision on the log: a menu that keeps the stall's sign is a
        // region this verbose can explain in one read of logcat.
        val out = mutableListOf<Sentence>()
        for (s in all) {
            val cx = (s.box.left + s.box.right) / 2f
            val cy = (s.box.top + s.box.bottom) / 2f
            val inside = cx >= left && cx <= right && cy >= top && cy <= bottom
            android.util.Log.d("PinyinPeek", "menu: ${if (inside) "keep" else "PRUNE"} '${s.text}' " +
                "center=($cx,$cy) region=($left,$top)-($right,$bottom) pad=$pad rows=${priceLines.size}")
            if (inside) out += s
        }
        return out
    }

    /** The union of a line's character boxes, by fields only. */
    private fun lineBox(line: OcrLine): RectF? {
        if (line.chars.isEmpty()) return null
        var l = line.chars[0].box.left; var t = line.chars[0].box.top
        var r = line.chars[0].box.right; var b = line.chars[0].box.bottom
        for (ch in line.chars.drop(1)) {
            l = min(l, ch.box.left); t = min(t, ch.box.top)
            r = max(r, ch.box.right); b = max(b, ch.box.bottom)
        }
        return RectF().apply { left = l; top = t; right = r; bottom = b }
    }
}