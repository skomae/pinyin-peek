package com.pinyinpeek.floating

import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Finds out how far a page scrolled, so labels can go where their text went without reading it again. */
internal class Scroll(val before: Picture) {
    private val marks = marks(before)
    /** Rows with something on them. An empty row would match anywhere. */
    private val rows: IntArray

    init {
        val busy = (GAP until before.height).filter { y -> (0 until BANDS).sumOf { abs(marks[y * BANDS + it] - marks[(y - GAP) * BANDS + it]) } > TEXTURE }
        rows = if (busy.size <= MAX_ROWS) busy.toIntArray() else IntArray(MAX_ROWS) { busy[(it.toLong() * busy.size / MAX_ROWS).toInt()] }
    }

    /** How far down (or, when negative, up) most of the page went; 0 when that can't be told. */
    fun distance(now: Picture): Int {
        if (now.width != before.width || now.height != before.height || rows.size < MIN_ROWS) return 0
        val marks = marks(now)
        val reach = before.height * 4 / 5
        var best = MIN_ROWS - 1; var at = 0
        for (dy in -reach..reach) {
            if (dy == 0) continue
            var hits = 0
            for (i in rows.indices) {
                // No chance left of beating the best.
                if (hits + rows.size - i <= best) break
                val y = rows[i] + dy
                if (y < 0 || y >= now.height) continue
                // Something else may be moving in part of the row.
                var other = 0; var b = 0
                while (b < BANDS && other <= 2) { if (abs(marks[y * BANDS + b] - this.marks[rows[i] * BANDS + b]) > CLOSE) other++; b++ }
                if (other <= 2) hits++
            }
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
        const val GAP = 2
        const val ACROSS = 5
        const val TEXTURE = 40
        const val MAX_ROWS = 300
        const val MIN_ROWS = 24
        const val CLOSE = 3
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
