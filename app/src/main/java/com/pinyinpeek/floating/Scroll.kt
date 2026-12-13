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
        // Where it was first: bars that don't scroll along match there too, so it takes most of the page.
        if (hits(marks, covered, rows, 0, MIN_ROWS - 1) >= rows.size * STAYED) return 0
        // A few rows say roughly where it went. Knowing how many match there, nearly every other
        // distance can be given up on early; the answer is the same as without.
        val few = IntArray((rows.size + FEW - 1) / FEW) { rows[it * FEW] }
        var guess = 0; var most = 0
        for (dy in -reach..reach) {
            if (dy == 0) continue
            val n = hits(marks, covered, few, dy, most)
            if (n > most) { most = n; guess = dy }
        }
        var best = MIN_ROWS - 1; var at: Int? = null
        // One less, so that the first of several equally good distances still wins.
        if (guess != 0) best = max(best, hits(marks, covered, rows, guess, best) - 1)
        for (dy in -reach..reach) {
            if (dy == 0) continue
            val n = hits(marks, covered, rows, dy, best)
            if (n > best) { best = n; at = dy }
        }
        return at
    }

    /** How many of [rows] are [dy] further down in [now], or too few when that can't be more than [best]. */
    private fun hits(now: IntArray, covered: BooleanArray, rows: IntArray, dy: Int, best: Int): Int {
        val was = marks
        var hits = 0
        for (i in rows.indices) {
            // No chance left of beating the best.
            if (hits + rows.size - i <= best) break
            val from = rows[i] * BANDS; val to = from + dy * BANDS
            if (to < 0 || to >= now.size) continue
            // Something else may be moving in part of the row.
            var other = 0; var seen = 0; var b = 0
            while (b < BANDS && other <= 2) {
                if (!covered[from + b] && !covered[to + b]) { seen++; if (abs(now[to + b] - was[from + b]) > CLOSE) other++ }
                b++
            }
            if (seen >= MIN_BANDS && other * 4 <= seen) hits++
        }
        return hits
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
        /** One row in this many is enough for a guess. */
        const val FEW = 8
        const val CLOSE = 3
        const val STAYED = 0.5f
        const val SAME = 3

        /** As in [Picture], which is slower at its own when it has to share it. */
        fun brightness(p: ByteArray, i: Int) =
            ((p[i].toInt() and 0xFF) * 3 + (p[i + 1].toInt() and 0xFF) * 6 + (p[i + 2].toInt() and 0xFF)) / 10

        /** Average brightness of every row, in [BANDS] pieces. */
        fun marks(p: Picture): IntArray {
            val out = IntArray(p.height * BANDS)
            // Straight from the bytes: this is done for a whole screen, many times a second.
            val pixels = p.pixels; val colour = p.colour; val size = if (colour) 4 else 1
            for (y in 0 until p.height) for (b in 0 until BANDS) {
                val first = p.width * b / BANDS
                var i = (y * p.width + first) * size; val end = (y * p.width + p.width * (b + 1) / BANDS) * size
                var sum = 0; var n = 0
                if (colour) while (i < end) { sum += brightness(pixels, i); n++; i += ACROSS * 4 }
                else while (i < end) { sum += pixels[i].toInt() and 0xFF; n++; i += ACROSS }
                if (n > 0) out[y * BANDS + b] = sum / n
            }
            return out
        }
    }
}
