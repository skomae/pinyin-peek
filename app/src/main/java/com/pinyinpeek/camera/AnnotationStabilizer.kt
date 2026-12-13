package com.pinyinpeek.camera

import android.graphics.RectF
import com.pinyinpeek.translation.AnnotatedChar
import com.pinyinpeek.translation.AnnotatedWord
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Keeps the pinyin labels stuck to the page between readings.
 *
 * Every reading of a selection comes back with slightly different boxes — another
 * look, another pass of the recogniser — and now and then with nothing usable at
 * all. Drawn straight from a reading, the labels twitch, drift a pixel or two and
 * blink out. This holds the last good set, matches each new word onto the word it
 * replaces, damps the movement, and keeps the reading that is already on screen
 * while the new one says the same thing.
 *
 * Nothing is ever blanked: a reading with no text changes nothing. Words only
 * leave the screen once they have been missing from several readings in a row, or
 * at once when the app has settled on a reading and they are absent from it.
 *
 * One instance per selection; call [clear] when the user picks a new area.
 */
class AnnotationStabilizer(
    /** How far a matched box moves toward the new one per reading: 0 never, 1 at once. */
    private val smoothing: Float = 0.35f,
    /** Readings in a row a word may be missing from before it is dropped. */
    private val missLimit: Int = 3,
) {

    private class Held(var word: AnnotatedWord, var misses: Int = 0)

    private var held = mutableListOf<Held>()
    private var shown: List<AnnotatedWord> = emptyList()

    /** What to draw now: the last good set, at its damped positions. */
    val words: List<AnnotatedWord> get() = shown

    fun clear() {
        held = mutableListOf()
        shown = emptyList()
    }

    /**
     * Takes one reading and returns what to draw. The same list instance comes back
     * whenever nothing on screen changed, so Compose lays nothing out again.
     *
     * [final] marks the reading the app settled on after comparing several: words
     * missing from it are really gone, so they go at once rather than lingering.
     */
    fun accept(raw: List<AnnotatedWord>, final: Boolean = false): List<AnnotatedWord> {
        val fresh = raw.filter { it.chars.isNotEmpty() }
        if (fresh.isEmpty()) return shown

        val (claim, used) = match(fresh)
        val next = ArrayList<Held>(held.size + 4)
        var changed = false
        held.forEachIndexed { i, h ->
            val seen = claim[i]
            if (seen != null) {
                h.misses = 0
                val merged = merge(h.word, seen, final)
                if (merged !== h.word) { h.word = merged; changed = true }
                next += h
            } else {
                h.misses++
                if (final || h.misses >= missLimit) changed = true else next += h
            }
        }
        var appeared = false
        fresh.forEachIndexed { j, w -> if (!used[j]) { next += Held(w); appeared = true } }
        if (!changed && !appeared) return shown

        held = next
        shown = next.map { it.word }
        return shown
    }

    /** Pairs each held word with the new word that replaces it, if there is one. */
    private fun match(fresh: List<AnnotatedWord>): Pair<Array<AnnotatedWord?>, BooleanArray> {
        val claim = arrayOfNulls<AnnotatedWord>(held.size)
        val used = BooleanArray(fresh.size)

        // Same place: the word is still where it was, give or take a pixel.
        val pairs = ArrayList<Triple<Int, Int, Float>>()
        for (i in held.indices) for (j in fresh.indices) {
            val iou = overlap(held[i].word.box, fresh[j].box)
            if (iou > 0.1f) pairs += Triple(i, j, iou)
        }
        pairs.sortByDescending { it.third }
        for ((i, j, _) in pairs) {
            if (claim[i] != null || used[j]) continue
            claim[i] = fresh[j]; used[j] = true
        }

        // A look that pads or scales the selection moves boxes further than their
        // own size; the nearest one is still the same word.
        for (i in held.indices) {
            if (claim[i] != null) continue
            val old = held[i].word.box
            val limit = max(old.width(), old.height()) * 1.2f + 2f
            var best = -1; var bestDistance = limit
            for (j in fresh.indices) {
                if (used[j]) continue
                val d = distance(old, fresh[j].box)
                if (d < bestDistance) { bestDistance = d; best = j }
            }
            if (best >= 0) { claim[i] = fresh[best]; used[best] = true }
        }
        return claim to used
    }

    /**
     * The old word with its boxes eased toward the new reading's, or the new word
     * when it says something else. Only jitter is eased; see [ease].
     */
    private fun merge(old: AnnotatedWord, fresh: AnnotatedWord, final: Boolean): AnnotatedWord {
        val same = !final && saysTheSame(old.text, fresh.text)
        if (same && old.chars.size != fresh.chars.size) {
            // One character too many or too few — a loose look catching an edge of the
            // next word. Not worth rewriting a label that is already right.
            return old
        }
        if (same) {
            var moved = false
            val eased = old.chars.mapIndexed { i, c ->
                val box = ease(c.box, fresh.chars[i].box)
                if (box === c.box) c else { moved = true; AnnotatedChar(c.char, c.pinyin, box) }
            }
            return if (moved) old.copy(chars = eased) else old
        }
        // A different reading is shown at once. Its characters need not line up with the
        // old word's (天气 may replace 气), so only a box already in place is eased.
        val eased = fresh.chars.mapIndexed { i, c ->
            val from = old.chars.getOrNull(i)?.box
            AnnotatedChar(c.char, c.pinyin, if (from == null) c.box else ease(from, c.box))
        }
        return fresh.copy(chars = eased)
    }

    /**
     * Moves [from] a little toward [to]; returns [from] itself when it barely moved.
     *
     * A shift of more than [JITTER] of a character is not noise: the box belongs to
     * another character, or was wrong before. It snaps, because there may be no later
     * reading to finish the move, and a label left halfway sits over the wrong character.
     */
    private fun ease(from: RectF, to: RectF): RectF {
        val dx = to.left - from.left; val dy = to.top - from.top
        val dr = to.right - from.right; val db = to.bottom - from.bottom
        val jump = max(max(abs(dx), abs(dy)), max(abs(dr), abs(db)))
        if (jump < 0.5f) return from
        if (jump > min(to.width(), to.height()) * JITTER) return to
        return RectF(
            from.left + dx * smoothing, from.top + dy * smoothing,
            from.right + dr * smoothing, from.bottom + db * smoothing,
        )
    }

    /** Whether [b] reads close enough to [a] to be the same text seen again. */
    private fun saysTheSame(a: String, b: String): Boolean {
        if (a == b) return true
        val tolerance = if (max(a.length, b.length) <= 3) 1 else 2
        return editDistance(a, b) <= tolerance
    }

    private fun editDistance(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val row = IntArray(b.length + 1); row[0] = i
            for (j in 1..b.length) {
                row[j] = minOf(prev[j] + 1, row[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            prev = row
        }
        return prev[b.length]
    }

    private fun overlap(a: RectF, b: RectF): Float {
        val w = min(a.right, b.right) - max(a.left, b.left)
        val h = min(a.bottom, b.bottom) - max(a.top, b.top)
        if (w <= 0f || h <= 0f) return 0f
        val shared = w * h
        val total = a.width() * a.height() + b.width() * b.height() - shared
        return if (total <= 0f) 0f else shared / total
    }

    private fun distance(a: RectF, b: RectF): Float =
        kotlin.math.hypot(a.centerX() - b.centerX(), a.centerY() - b.centerY())

    private companion object {
        /** The largest shift that counts as noise, as a share of a character. */
        const val JITTER = 0.25f
    }
}
