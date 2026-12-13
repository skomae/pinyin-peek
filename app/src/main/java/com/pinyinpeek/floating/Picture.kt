package com.pinyinpeek.floating

import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Brightness of every pixel in a part of the screen, starting at ([left], [top]).
 *
 * [Luma] notices that something changed; it takes one pixel per cell, so text that slides
 * by a single pixel looks as changed as text that was replaced. Screens do slide like that,
 * to spare an OLED panel for one. This tells the two apart.
 */
class Picture(
    val left: Int, val top: Int, val width: Int, val height: Int,
    /** One byte of brightness per pixel, or the four of its colour when [colour]. */
    val pixels: ByteArray, internal val colour: Boolean = false,
) {

    /**
     * Copying colours is quick and working out brightness isn't, not for millions of pixels.
     * A picture that is only glanced at stays in colour and works out the few it is asked for.
     */
    fun at(x: Int, y: Int): Int {
        val i = (y - top) * width + x - left
        return if (colour) brightness(pixels, i * 4) else pixels[i].toInt() and 0xFF
    }

    /** With every brightness worked out, for a picture that is kept and compared with often. */
    fun gray(): Picture {
        if (!colour) return this
        val from = pixels; val out = ByteArray(width * height)
        for (i in out.indices) out[i] = brightness(from, i * 4).toByte()
        return Picture(left, top, width, height, out)
    }

    /** Copies the pixels of cell ([column], [row]) from [from], where both have them. */
    fun copyCell(from: Picture, column: Int, row: Int) {
        val x0 = max(column * Zones.CELL, max(left, from.left))
        val x1 = min((column + 1) * Zones.CELL, min(left + width, from.left + from.width))
        if (x0 >= x1) return
        if (from.colour) {
            for (y in max(row * Zones.CELL, max(top, from.top)) until min((row + 1) * Zones.CELL, min(top + height, from.top + from.height)))
                for (x in x0 until x1) pixels[(y - top) * width + x - left] = from.at(x, y).toByte()
            return
        }
        for (y in max(row * Zones.CELL, max(top, from.top)) until min((row + 1) * Zones.CELL, min(top + height, from.top + from.height))) {
            from.pixels.copyInto(pixels, (y - top) * width + x0 - left, (y - from.top) * from.width + x0 - from.left, (y - from.top) * from.width + x1 - from.left)
        }
    }

    /** Only for a picture that isn't in colour. */
    fun copy() = Picture(left, top, width, height, pixels.copyOf())

    companion object {
        private fun brightness(p: ByteArray, i: Int) =
            ((p[i].toInt() and 0xFF) * 3 + (p[i + 1].toInt() and 0xFF) * 6 + (p[i + 2].toInt() and 0xFF)) / 10

        /** How far a slide may go before the labels are visibly off. */
        const val REACH = 4
        private const val POINTS = 1500
        private const val STEP = 3
        /** How far apart to look for changes. Primes, so that no regular pattern keeps in step. */
        private val APART = intArrayOf(61, 31, 17, 11, 7, 3)
        /** Changed pixels that are enough to tell one slide from another. */
        private const val ENOUGH = 150
        private const val LARGE = 1_000_000L
        private const val LARGE_STEP = 8
        private const val TILE = 48
        /** Average brightness left unexplained in a tile. A slide leaves rounding, a changed character more. */
        private const val SAME = 3
        /** How much of the screen our labels let through. */
        private const val THROUGH = 0.2f

        /**
         * How much of [rect], from 0 to 1, changed in a way that the screen sliding by at most
         * [REACH] pixels doesn't explain. [before] is how it looked, with our labels on it, and
         * [bare] without: the labels stay where they are and only what is under them slides.
         *
         * Judged tile by tile, so one changed character can't hide in a long line that slid.
         */
        fun unexplained(before: Picture, bare: Picture, now: Picture, rect: RectF): Float {
            val x0 = max(rect.left.toInt(), max(max(before.left, bare.left + REACH), now.left))
            val y0 = max(rect.top.toInt(), max(max(before.top, bare.top + REACH), now.top))
            val x1 = min(rect.right.toInt(), min(min(before.left + before.width, bare.left + bare.width - REACH), now.left + now.width))
            val y1 = min(rect.bottom.toInt(), min(min(before.top + before.height, bare.top + bare.height - REACH), now.top + now.height))
            if (x1 - x0 < 8 || y1 - y0 < 8) return 1f
            // Only what changed has to be explained, so gather that once and try every slide on it.
            val under = bare.gray().pixels; val w = bare.width
            val large = (x1 - x0).toLong() * (y1 - y0) > LARGE
            val rough = sqrt((x1 - x0).toFloat() * (y1 - y0) / POINTS).toInt()
            var change = IntArray(0); var spot = change; var count = 0
            // Thin strokes are easily missed, so look closer until there is enough to go by.
            for (apart in APART) {
                if (apart > rough && apart != APART.last()) continue
                if (large && apart < LARGE_STEP) break
                val most = ((y1 - y0) / apart + 1) * ((x1 - x0) / apart + 1)
                change = IntArray(most); spot = IntArray(most); count = 0
                // Staggered: an even grid can fall in step with the strokes and see no difference.
                for ((r, y) in (y0 until y1 step apart).withIndex()) for ((c, x) in (x0 until x1 step apart).withIndex()) {
                    val sx = x + r * 7 % apart; val sy = y + c * 5 % apart
                    if (sx >= x1 || sy >= y1) continue
                    val by = now.at(sx, sy) - before.at(sx, sy)
                    if (by != 0) { change[count] = by; spot[count++] = (sy - bare.top) * w + sx - bare.left }
                }
                if (count >= ENOUGH) break
            }
            // Staying put unless a slide explains it better.
            var shift = 0; var best = leftOver(change, spot, count, under, 0, Int.MAX_VALUE)
            for (dy in -REACH..REACH) for (dx in -REACH..REACH) {
                val sum = leftOver(change, spot, count, under, dy * w + dx, best)
                if (sum < best) { best = sum; shift = dy * w + dx }
            }
            // For most of a screen a rough count of the tiles will do.
            val step = if (large) LARGE_STEP else STEP
            var tiles = 0; var changed = 0
            for (ty in y0 until y1 step TILE) for (tx in x0 until x1 step TILE) {
                var sum = 0; var n = 0
                var y = ty; val yEnd = min(ty + TILE, y1); val xEnd = min(tx + TILE, x1)
                while (y < yEnd) {
                    var x = tx
                    while (x < xEnd) {
                        val by = now.at(x, y) - before.at(x, y)
                        if (by != 0) sum += leftOver(by, (y - bare.top) * w + x - bare.left, under, shift)
                        n++; x += step
                    }
                    y += step
                }
                tiles++
                if (sum > n * SAME * 5) changed++
            }
            return changed.toFloat() / tiles
        }

        /** What a slide leaves of change [by], in fifths, as labels let a fifth through. */
        private fun leftOver(by: Int, at: Int, under: ByteArray, shift: Int): Int {
            val slide = (under[at - shift].toInt() and 0xFF) - (under[at].toInt() and 0xFF)
            return min(abs(by) * 5, min(abs(by - slide) * 5, abs(by * 5 - slide)))
        }

        /** The same for many, giving up once it is [enough]. */
        private fun leftOver(by: IntArray, at: IntArray, count: Int, under: ByteArray, shift: Int, enough: Int): Int {
            var sum = 0
            for (i in 0 until count) { sum += leftOver(by[i], at[i], under, shift); if (sum >= enough) break }
            return sum
        }
    }
}
