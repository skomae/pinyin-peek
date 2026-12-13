package com.pinyinpeek.floating

import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Finds out how far a page scrolled, so labels can go where their text went without reading it again. */
internal class Scroll(val before: Picture) {
    private val marks = marks(before)
    /** Rows with something on them. An empty row would match anywhere. */
    private val rows = busy(BooleanArray(marks.size))

    private fun busy(covered: BooleanArray): IntArray {
        val busy = (GAP until before.height).filter { y ->
            (0 until BANDS).sumOf { val i = y * BANDS + it; if (covered[i] || covered[i - GAP * BANDS]) 0 else abs(marks[i] - marks[i - GAP * BANDS]) } > TEXTURE
        }
        return if (busy.size <= MAX_ROWS) busy.toIntArray() else IntArray(MAX_ROWS) { busy[(it.toLong() * busy.size / MAX_ROWS).toInt()] }
    }

    /**
     * How far down (or, when negative, up) most of the page went; null when that can't be told.
     * What is under our own [labels] says nothing about the page and is left out.
     */
    fun distance(now: Picture, labels: List<RectF> = emptyList()): Int? {
        if (now.width != before.width || now.height != before.height) return null
        val covered = BooleanArray(marks.size)
        for (l in labels) for (y in max(0, l.top.toInt())..min(now.height - 1, l.bottom.toInt())) for (b in 0 until BANDS)
            if (l.right >= now.width * b / BANDS && l.left <= now.width * (b + 1) / BANDS) covered[y * BANDS + b] = true
        val rows = if (labels.isEmpty()) rows else busy(covered)
        if (rows.size < MIN_ROWS) return null
        val marks = marks(now)
        val reach = before.height * 4 / 5
        var best = MIN_ROWS - 1; var at: Int? = null
        for (step in -1..reach * 2) {
            // Where it was first: bars that don't scroll along match there too, so it takes most of the page.
            val dy = if (step < 0) 0 else step - reach
            if (dy == 0 && step >= 0) continue
            var hits = 0
            for (i in rows.indices) {
                // No chance left of beating the best.
                if (hits + rows.size - i <= best) break
                val from = rows[i] * BANDS; val to = from + dy * BANDS
                if (to < 0 || to >= marks.size) continue
                // Something else may be moving in part of the row.
                var other = 0; var seen = 0; var b = 0
                while (b < BANDS && other <= 2) {
                    if (!covered[from + b] && !covered[to + b]) { seen++; if (abs(marks[to + b] - this.marks[from + b]) > CLOSE) other++ }
                    b++
                }
                if (seen >= MIN_BANDS && other * 4 <= seen) hits++
            }
            if (dy == 0) { if (hits >= rows.size * STAYED) return 0 else continue }
            if (hits > best) { best = hits; at = dy }
        }
        return at
    }

    /** Whether [rect] of [now] shows exactly what was [dy] higher up before. */
    fun shows(now: Picture, rect: RectF, dy: Int, tile: Int = 48, step: Int = 3): Boolean {
        val x0 = max(0, rect.left.toInt()); val x1 = min(now.width, rect.right.toInt())
        val y0 = max(0, rect.top.toInt()); val y1 = min(now.height, rect.bottom.toInt())
        if (x1 <= x0 || y1 <= y0 || y0 - dy < 0 || y1 - dy > before.height) return false
        for (ty in y0 until y1 step tile) for (tx in x0 until x1 step tile) {
            var sum = 0; var n = 0
            for (y in ty until min(ty + tile, y1) step step) for (x in tx until min(tx + tile, x1) step step) { sum += abs(now.at(x, y) - before.at(x, y - dy)); n++ }
            if (sum > n * SAME) return false
        }
        return true
    }

    private companion object {
        const val BANDS = 8
        const val MIN_BANDS = 3
        const val GAP = 2
        const val ACROSS = 5
        const val TEXTURE = 40
        const val MAX_ROWS = 300
        const val MIN_ROWS = 24
        const val CLOSE = 3
        const val STAYED = 0.5f
        const val SAME = 3

        /** Average brightness of every row, in [BANDS] pieces. */
        fun marks(p: Picture): IntArray {
            val out = IntArray(p.height * BANDS)
            for (y in 0 until p.height) for (b in 0 until BANDS) {
                var sum = 0; var n = 0
                var x = p.left + p.width * b / BANDS; val end = p.left + p.width * (b + 1) / BANDS
                while (x < end) { sum += p.at(x, p.top + y); n++; x += ACROSS }
                out[y * BANDS + b] = if (n == 0) 0 else sum / n
            }
            return out
        }
    }
}
