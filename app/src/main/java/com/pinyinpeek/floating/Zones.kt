package com.pinyinpeek.floating

import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/*
 * Zone-based stabilisation of the floating overlay. §4 of
 * carts/efforts/pinyin-peek-zones.md, steps 2 and 3 of §11.
 *
 * Everything here is pure: no Android clock, no coroutines, no Compose, no capture.
 * `now` is always a parameter (milliseconds), the only image input is [Luma] — the
 * sparse luminance lattice `Print` already samples — and the only geometry type is
 * android.graphics.RectF, which is a four-float value type and is stubbed for the
 * off-device checks in scripts/jvm-checks.
 *
 * The one thing this file deliberately does NOT know about is ScreenCapture: there
 * is no `Frame` type here, so the caller passes `seq` (the capture's frame identity)
 * explicitly to [ZoneTracker.observe] and [ZoneTracker.read]. That is what keeps this
 * compilable on a JVM against stubs, and what keeps a frame from ever being read
 * against pixels other than the ones a decision was made on.
 */

// ---------------------------------------------------------------------------
// Input: the lattice
// ---------------------------------------------------------------------------

/**
 * One capture as a rectangle of [Zones.CELL]-sized cells, one unsigned byte of
 * luminance per cell (0..255, stored in a [ByteArray]; read it with [at], never
 * directly, or a value above 127 comes back negative).
 *
 * On 1080×2400 at CELL = 16 this is 68 × 150 = 10,200 bytes: the same lattice
 * `Print` already produces, shared, not copied.
 */
class Luma(val columns: Int, val rows: Int, val samples: ByteArray) {

    init {
        require(columns > 0 && rows > 0) { "empty lattice: $columns x $rows" }
        require(samples.size == columns * rows) {
            "samples ${samples.size} do not fill $columns x $rows"
        }
    }

    /** Luminance of one cell, 0..255. */
    fun at(column: Int, row: Int): Int = samples[row * columns + column].toInt() and 0xFF

    fun sameShapeAs(other: Luma): Boolean = columns == other.columns && rows == other.rows

    companion object {
        /** A flat lattice, for tests and for a screen filled with one colour. */
        fun flat(columns: Int, rows: Int, luma: Int = 235): Luma =
            Luma(columns, rows, ByteArray(columns * rows) { luma.toByte() })
    }
}

/** Which cells are hot this frame, and how many. Built by [Zones.hotGrid]. */
class HotGrid(val columns: Int, val rows: Int, val cells: BooleanArray, val count: Int) {
    init {
        require(cells.size == columns * rows) { "hot cells ${cells.size} != $columns x $rows" }
    }
    operator fun get(column: Int, row: Int): Boolean = cells[row * columns + column]
    val total: Int get() = columns * rows
}

// ---------------------------------------------------------------------------
// The spec's §3 constants, verbatim
// ---------------------------------------------------------------------------

/**
 * Every tunable in the design, in screen pixels unless the name says otherwise,
 * declared with the spec's exact names and values (§3 of
 * carts/efforts/pinyin-peek-zones.md). §9 of that doc is allowed to tune exactly
 * four of them — [MOTION_MS], [SETTLE_MS], [DRIFT_ON], [HIDE_SHARE] — and nothing
 * else, and only with device logs in hand.
 *
 * Two constants carry an extra atom the spec folds into prose rather than a name:
 * [SCROLL_CLEAR_FACTOR] (the "2.5 × screen height" of [SCROLL_CLEAR_PX]) and
 * [REF_RING] (the "ring of the last 8 lattices" of §4.5).
 */
object Zones {

    /** Already sampled by `Print.STEP`. 68 × 150 cells on 1080×2400. */
    const val CELL = 16

    /** Per-cell change threshold, in luma. The same number `Print.differsFrom` uses. */
    const val HOT_ON = 24

    /** Per-cell sticky hysteresis: a cell already hot stays hot until it cools this far. */
    const val HOT_OFF = 12

    /** Dilation radius in cells (3×3 max). Bridges antialiasing and one-cell misregistration. */
    const val DILATE_CELLS = 1

    /** A zone narrower or shorter than this is decoration: a caret, a seam, one pixel. */
    const val MIN_ZONE_SIDE = 24f

    /** The same idea in area. Below four hot cells it is noise, not content. */
    const val MIN_ZONE_CELLS = 4

    /** Gap under which two boxes may merge — and only when they overlap on one axis. */
    const val MERGE_GAP = 32f

    /** Worst-case OCR work per frame. More independently changing regions is a page turn. */
    const val MAX_ZONES = 8

    /** One OCR at a time; ML Kit serialises `process()` anyway. */
    const val MAX_READS_PER_TICK = 1

    /** 16 px plus one line height: room for the pill drawn above the first line. */
    const val SNAP_PAD = 16f

    /** Unioning to block boxes can pull in a neighbour block; one extra pass settles it. */
    const val SNAP_PASSES = 2

    /** The crop handed to OCR is the rect grown by this. */
    const val CROP_PAD = 16f

    /** Mean |Δ| over a zone against the frame it was read from: the "changed since" test. */
    const val DRIFT_ON = 6f

    /** How long a zone must have been still before it is read. */
    const val SETTLE_MS = 250L

    /** Continuous motion this long hides a zone even when its per-frame share is small. */
    const val MOTION_MS = 400L

    /** Share of a zone hot in one frame that hides it immediately — two frames in a row. */
    const val HIDE_SHARE = 0.5f

    /** Share of the whole screen hot that means navigation (or a full-screen video). */
    const val NAV_SHARE = 0.35f

    /** Loop period; a tick exists so a settle still fires when no new frames arrive. */
    const val TICK_MS = 80L

    /** Per-zone cooldown between reads. */
    const val MIN_ZONE_READ_MS = 400L

    /** Reads in a row that changed nothing, before a zone goes quiet. */
    const val FRUITLESS_LIMIT = 3

    /** First quiet period, doubling per further fruitless read. */
    const val QUIET_BASE_MS = 1500L

    /** Ceiling on the quiet period. */
    const val QUIET_MAX_MS = 8000L

    /** Grow each drawn pill by this when masking it out of the diff. */
    const val MASK_PAD = 4f

    /** Vertical shift search range, in cells (96 px = 1200 px/s at an 80 ms tick). */
    const val SEARCH_Y = 6

    /** Horizontal range: only ever used to decide *not vertical*, never to track. */
    const val SEARCH_X = 3

    /** A shift is believed only when its SAD is under this share of the SAD at zero. */
    const val MATCH_GAIN = 0.6f

    /** Dead zone, in cells. Below one cell the per-zone rules are the right answer. */
    const val MIN_MOTION_CELLS = 1

    /** Vertical when |dy| ≥ 1.5 × |dx|: ~34° off the vertical axis still counts. */
    const val VERTICAL_DOMINANCE_RATIO = 1.5f

    /** Frames in a row with the same-signed vertical verdict before scroll mode is entered. */
    const val SCROLL_CONFIRM_FRAMES = 2

    /** [SCROLL_CLEAR_PX] as the spec states it, before a screen height is known. */
    const val SCROLL_CLEAR_PX = 6000f

    /** The "2.5 × screen height" in [SCROLL_CLEAR_PX]'s description. */
    const val SCROLL_CLEAR_FACTOR = 2.5f

    /** A lattice row/column is usable for motion only if this much of it is unmasked. */
    const val PROFILE_MIN_COVERAGE = 0.4f

    /** Usable rows (or columns) needed before a motion verdict is given at all. */
    const val PROFILE_MIN_ROWS = 30

    /** Lattices kept so a zone can compare against the frame it was read from (§4.5). */
    const val REF_RING = 8

    // -----------------------------------------------------------------------
    // §4.2 Hot grid
    // -----------------------------------------------------------------------

    /**
     * `hot[i] = !masked(i) && |cur[i] - prev[i]| > (if (hot[i] last frame) HOT_OFF else HOT_ON)`
     *
     * [sticky] is the previous frame's hot cells (null on the first diff): the hysteresis
     * is what stops a slow fade from shredding one zone into slivers between frames.
     * Masked cells — our own pills, our own button (§6) — are skipped and never hot.
     */
    fun hotGrid(prev: Luma, cur: Luma, mask: List<RectF>? = null, sticky: BooleanArray? = null): HotGrid =
        hotGrid(prev, cur, maskedCells(mask, cur.columns, cur.rows), sticky)

    /** As above, against a mask already turned into a cell grid. */
    fun hotGrid(prev: Luma, cur: Luma, masked: BooleanArray?, sticky: BooleanArray?): HotGrid {
        require(prev.sameShapeAs(cur)) { "lattices differ: ${prev.columns}x${prev.rows} vs ${cur.columns}x${cur.rows}" }
        val n = cur.columns * cur.rows
        val cells = BooleanArray(n)
        var count = 0
        for (i in 0 until n) {
            if (masked != null && masked[i]) continue
            val delta = abs((cur.samples[i].toInt() and 0xFF) - (prev.samples[i].toInt() and 0xFF))
            val threshold = if (sticky != null && sticky[i]) HOT_OFF else HOT_ON
            if (delta > threshold) { cells[i] = true; count++ }
        }
        return HotGrid(cur.columns, cur.rows, cells, count)
    }

    /**
     * The mask as a cell grid, sampled at each cell's centre. The caller has already
     * grown the rects by MASK_PAD, so centre sampling only has to be half a cell fair.
     */
    fun maskedCells(mask: List<RectF>?, columns: Int, rows: Int): BooleanArray? {
        if (mask.isNullOrEmpty()) return null
        val out = BooleanArray(columns * rows)
        for (r in 0 until rows) {
            val y = r * CELL + CELL / 2f
            for (c in 0 until columns) {
                val x = c * CELL + CELL / 2f
                for (m in mask) {
                    if (x >= m.left && x < m.right && y >= m.top && y < m.bottom) { out[r * columns + c] = true; break }
                }
            }
        }
        return out
    }

    /** Share of the whole screen that is hot; §4.3's latch tests this against [NAV_SHARE]. */
    fun navigationShare(hot: HotGrid): Float =
        if (hot.total == 0) 0f else hot.count.toFloat() / hot.total

    fun isNavigation(hot: HotGrid): Boolean = navigationShare(hot) > NAV_SHARE

    // -----------------------------------------------------------------------
    // §4.4 Rects from the hot grid
    // -----------------------------------------------------------------------

    /**
     * A connected component of the hot grid.
     *
     * [rect] is the component's bounding box **after** dilation — that is what becomes
     * a zone. [core] is the bounding box of the raw hot cells and [cells] their count;
     * the filter uses those two, because dilation would otherwise make [MIN_ZONE_SIDE]
     * unreachable (a one-cell caret dilates to a 48 px box that would pass).
     */
    class ZoneBlob(val rect: RectF, val core: RectF, val cells: Int) {
        override fun toString(): String = "ZoneBlob($rect, cells=$cells)"
    }

    /** 3×3 max over the hot grid. */
    fun dilate(hot: HotGrid, radius: Int = DILATE_CELLS): HotGrid {
        if (radius <= 0) return hot
        val c = hot.columns
        val r = hot.rows
        val out = BooleanArray(c * r)
        var count = 0
        for (row in 0 until r) {
            for (col in 0 until c) {
                if (!hot.cells[row * c + col]) continue
                for (dr in -radius..radius) {
                    val rr = row + dr
                    if (rr < 0 || rr >= r) continue
                    for (dc in -radius..radius) {
                        val cc = col + dc
                        if (cc < 0 || cc >= c) continue
                        out[rr * c + cc] = true
                    }
                }
            }
        }
        for (v in out) if (v) count++
        return HotGrid(c, r, out, count)
    }

    /**
     * 4-connected components over the dilated hot grid, with an explicit `IntArray`
     * stack (no recursion: 10 k cells deep is a real risk on a torn frame).
     */
    fun connected(hot: HotGrid): List<ZoneBlob> {
        val grid = if (DILATE_CELLS > 0) dilate(hot) else hot
        val c = grid.columns
        val r = grid.rows
        val seen = BooleanArray(c * r)
        val stack = IntArray(c * r)
        val out = ArrayList<ZoneBlob>()

        for (start in 0 until c * r) {
            if (!grid.cells[start] || seen[start]) continue
            var top = 0
            stack[top++] = start
            seen[start] = true
            var c0 = c; var c1 = -1; var r0 = r; var r1 = -1
            while (top > 0) {
                val i = stack[--top]
                val col = i % c
                val row = i / c
                if (col < c0) c0 = col
                if (col > c1) c1 = col
                if (row < r0) r0 = row
                if (row > r1) r1 = row
                if (col > 0 && grid.cells[i - 1] && !seen[i - 1]) { seen[i - 1] = true; stack[top++] = i - 1 }
                if (col < c - 1 && grid.cells[i + 1] && !seen[i + 1]) { seen[i + 1] = true; stack[top++] = i + 1 }
                if (row > 0 && grid.cells[i - c] && !seen[i - c]) { seen[i - c] = true; stack[top++] = i - c }
                if (row < r - 1 && grid.cells[i + c] && !seen[i + c]) { seen[i + c] = true; stack[top++] = i + c }
            }
            val rect = RectF(
                (c0 * CELL).toFloat(), (r0 * CELL).toFloat(),
                ((c1 + 1) * CELL).toFloat(), ((r1 + 1) * CELL).toFloat(),
            )
            // The core: raw hot cells inside this component's box. Measured after the
            // walk so a dilate-bridged pair still reports only what actually changed.
            var cr0 = r; var cr1 = -1; var cc0 = c; var cc1 = -1; var cells = 0
            for (row in r0..r1) for (col in c0..c1) {
                if (!hot.cells[row * c + col]) continue
                cells++
                if (row < cr0) cr0 = row
                if (row > cr1) cr1 = row
                if (col < cc0) cc0 = col
                if (col > cc1) cc1 = col
            }
            if (cells == 0) continue
            val core = RectF(
                (cc0 * CELL).toFloat(), (cr0 * CELL).toFloat(),
                ((cc1 + 1) * CELL).toFloat(), ((cr1 + 1) * CELL).toFloat(),
            )
            out.add(ZoneBlob(rect, core, cells))
        }
        return out
    }

    /** Drops decoration: a caret, a seam, a single changed pixel (§4.4 step 3). */
    fun filter(blobs: List<ZoneBlob>): List<ZoneBlob> = blobs.filter {
        it.core.width() >= MIN_ZONE_SIDE && it.core.height() >= MIN_ZONE_SIDE && it.cells >= MIN_ZONE_CELLS
    }

    /**
     * As above, for plain rects: the side test only, since a rect carries no cell count.
     * (Named differently from [filter] because Kotlin erases both `List<RectF>` and
     * `List<ZoneBlob>` to the same JVM signature.)
     */
    fun filterRects(rects: List<RectF>): List<RectF> = rects.filter {
        it.width() >= MIN_ZONE_SIDE && it.height() >= MIN_ZONE_SIDE
    }

    /**
     * Merges two boxes when their gap ≤ [MERGE_GAP] **and** they overlap ≥ 50 % on x
     * (stacked lines of one paragraph) or ≥ 50 % on y (one line split by a space).
     * Never on proximity alone: that is how a spinner beside a paragraph ends up in
     * the same zone and hides the paragraph with it (§4.4 step 4).
     */
    fun merge(blobs: List<ZoneBlob>): List<ZoneBlob> {
        val work = ArrayList(blobs)
        var merged = true
        while (merged) {
            merged = false
            var bestA = -1
            var bestB = -1
            var bestGap = Float.MAX_VALUE
            for (i in work.indices) for (j in i + 1 until work.size) {
                val a = work[i]
                val b = work[j]
                if (!mayMerge(a.rect, b.rect)) continue
                val g = gap(a.rect, b.rect)
                if (g < bestGap) { bestGap = g; bestA = i; bestB = j }
            }
            if (bestA >= 0) {
                val a = work[bestA]
                val b = work[bestB]
                work[bestA] = ZoneBlob(unionRect(a.rect, b.rect), unionRect(a.core, b.core), a.cells + b.cells)
                work.removeAt(bestB)
                merged = true
            }
        }
        return work
    }

    /** Whether two boxes may merge at all: the gap test plus one axis of ≥ 50 % overlap. */
    fun mayMerge(a: RectF, b: RectF): Boolean =
        gap(a, b) <= MERGE_GAP && (overlapShare(a, b, horizontal = true) >= 0.5f ||
            overlapShare(a, b, horizontal = false) >= 0.5f)

    /**
     * The distance between two boxes: zero on the axis they overlap on, hypot when they
     * are separated on both. This is the "gap" every merge rule is written against.
     */
    fun gap(a: RectF, b: RectF): Float {
        val dx = max(0f, max(a.left - b.right, b.left - a.right))
        val dy = max(0f, max(a.top - b.bottom, b.top - a.bottom))
        return if (dx == 0f) dy else if (dy == 0f) dx else kotlin.math.hypot(dx, dy)
    }

    /** Overlap along x (or y) as a share of the *smaller* box, 0 when they miss entirely. */
    fun overlapShare(a: RectF, b: RectF, horizontal: Boolean): Float {
        val a0 = if (horizontal) a.left else a.top
        val a1 = if (horizontal) a.right else a.bottom
        val b0 = if (horizontal) b.left else b.top
        val b1 = if (horizontal) b.right else b.bottom
        val overlap = min(a1, b1) - max(a0, b0)
        if (overlap <= 0f) return 0f
        val smaller = min(a1 - a0, b1 - b0)
        return if (smaller <= 0f) 0f else overlap / smaller
    }

    /**
     * Snaps one rect outward to the whole text blocks it touches (§4.4 step 5), then to
     * the cell grid. A block is caught if the rect intersects it grown by its pad, where
     * `pads[i]` = `SNAP_PAD` + one line height for block `i`; a zone therefore always
     * contains whole blocks, never half a word.
     */
    fun snapToBlocks(rect: RectF, blocks: List<RectF>, pads: List<Float> = emptyList()): RectF {
        if (blocks.isEmpty()) return snapOut(rect)
        var out = RectF(rect)
        repeat(SNAP_PASSES) {
            var grew = false
            for (i in blocks.indices) {
                val pad = (if (i < pads.size) pads[i] else SNAP_PAD).coerceAtLeast(0f)
                val grown = RectF(blocks[i])
                grown.inset(-pad, -pad)
                if (intersects(out, grown)) {
                    out.union(blocks[i])
                    grew = true
                }
            }
            if (!grew) return@repeat
        }
        return snapOut(out)
    }

    /** The rect grown outward to whole [CELL] boundaries. */
    fun snapOut(rect: RectF): RectF = RectF(
        floor(rect.left / CELL) * CELL,
        floor(rect.top / CELL) * CELL,
        ceil(rect.right / CELL) * CELL,
        ceil(rect.bottom / CELL) * CELL,
    )

    /**
     * §4.6 Bootstrap clustering: one zone per paragraph, not one per block.
     *
     * Blocks join when they stack within `1.0 × lineHeight` and overlap ≥ 50 % on x
     * (the lines of a paragraph) or sit on one line within `2.5 × lineHeight` on x
     * (a line the recogniser split). Each cluster becomes a rect: union, padded by
     * SNAP_PAD, snapped to the grid. Over [MAX_ZONES] clusters merge nearest-first.
     */
    fun bootstrap(blocks: List<RectF>, lineHeights: List<Float>): List<RectF> {
        if (blocks.isEmpty()) return emptyList()
        val parent = IntArray(blocks.size) { it }

        fun find(start: Int): Int {
            var x = start
            while (parent[x] != x) { parent[x] = parent[parent[x]]; x = parent[x] }
            return x
        }
        fun join(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[max(ra, rb)] = min(ra, rb)
        }
        fun lineHeight(i: Int): Float =
            if (i < lineHeights.size && lineHeights[i] > 0f) lineHeights[i] else blocks[i].height()

        for (i in blocks.indices) for (j in i + 1 until blocks.size) {
            val a = blocks[i]
            val b = blocks[j]
            val lh = max(lineHeight(i), lineHeight(j))
            if (lh <= 0f) continue
            val stackGap = max(0f, max(a.top - b.bottom, b.top - a.bottom))
            val sideGap = max(0f, max(a.left - b.right, b.left - a.right))
            val stacked = stackGap <= 1.0f * lh && overlapShare(a, b, horizontal = true) >= 0.5f
            val oneLine = overlapShare(a, b, horizontal = false) >= 0.5f && sideGap <= 2.5f * lh
            if (stacked || oneLine) join(i, j)
        }

        val groups = LinkedHashMap<Int, MutableList<Int>>()
        for (i in blocks.indices) groups.getOrPut(find(i)) { ArrayList() }.add(i)

        val rects = ArrayList<RectF>()
        for (members in groups.values) {
            val r = RectF(blocks[members[0]])
            var pad = SNAP_PAD
            for (k in members) {
                r.union(blocks[k])
                pad = max(pad, SNAP_PAD + lineHeight(k))
            }
            r.inset(-pad, -pad)
            rects.add(snapOut(r))
        }

        while (rects.size > MAX_ZONES) {
            var bestA = 0
            var bestB = 1
            var bestGap = Float.MAX_VALUE
            for (i in rects.indices) for (j in i + 1 until rects.size) {
                val g = gap(rects[i], rects[j])
                if (g < bestGap) { bestGap = g; bestA = i; bestB = j }
            }
            rects[bestA] = unionRect(rects[bestA], rects[bestB])
            rects.removeAt(bestB)
        }
        return rects
    }

    /**
     * The whole §4.4 chain for one frame: dilate → components → filter → merge → snap
     * → cap at [MAX_ZONES]. [blocks]/[pads] come from the last good read; empty is fine
     * (a zone created over an area with no known text).
     */
    fun rects(hot: HotGrid, blocks: List<RectF> = emptyList(), pads: List<Float> = emptyList()): List<RectF> {
        var blobs = filter(connected(hot))
        if (blobs.isEmpty()) return emptyList()
        blobs = merge(blobs)
        val out = ArrayList<RectF>(blobs.size)
        for (b in blobs) out.add(snapToBlocks(b.rect, blocks, pads))
        return cap(out)
    }

    /** Re-merge and cap at [MAX_ZONES], nearest pair first, ignoring the overlap test. */
    fun cap(rects: List<RectF>): List<RectF> {
        val work = ArrayList(rects)
        while (work.size > MAX_ZONES) {
            var bestA = 0
            var bestB = 1
            var bestGap = Float.MAX_VALUE
            for (i in work.indices) for (j in i + 1 until work.size) {
                val g = gap(work[i], work[j])
                if (g < bestGap) { bestGap = g; bestA = i; bestB = j }
            }
            work[bestA] = unionRect(work[bestA], work[bestB])
            work.removeAt(bestB)
        }
        return work
    }

    fun unionRect(a: RectF, b: RectF): RectF {
        val r = RectF(a)
        r.union(b)
        return r
    }

    fun intersects(a: RectF, b: RectF): Boolean =
        a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom

    /** Intersection over union, 0 when the boxes do not touch. */
    fun iou(a: RectF, b: RectF): Float {
        val w = min(a.right, b.right) - max(a.left, b.left)
        val h = min(a.bottom, b.bottom) - max(a.top, b.top)
        if (w <= 0f || h <= 0f) return 0f
        val inter = w * h
        val union = a.width() * a.height() + b.width() * b.height() - inter
        return if (union <= 0f) 0f else inter / union
    }

    fun contains(rect: RectF, x: Float, y: Float): Boolean =
        x >= rect.left && x < rect.right && y >= rect.top && y < rect.bottom

    // -----------------------------------------------------------------------
    // §4.7 The motion vector
    // -----------------------------------------------------------------------

    /**
     * Per-row and per-column mean luminance. A row (column) is usable only if at least
     * [PROFILE_MIN_COVERAGE] of its cells are unmasked: our own pills are screen-fixed
     * and would otherwise bias the estimate toward zero.
     */
    class Profiles(val rows: FloatArray, val rowOk: BooleanArray, val cols: FloatArray, val colOk: BooleanArray) {
        val usableRows: Int get() = rowOk.count { it }
        val usableCols: Int get() = colOk.count { it }
    }

    fun profiles(luma: Luma, masked: BooleanArray?): Profiles {
        val rowSum = FloatArray(luma.rows)
        val rowN = IntArray(luma.rows)
        val colSum = FloatArray(luma.columns)
        val colN = IntArray(luma.columns)
        for (r in 0 until luma.rows) {
            val base = r * luma.columns
            for (c in 0 until luma.columns) {
                val i = base + c
                if (masked != null && masked[i]) continue
                val v = (luma.samples[i].toInt() and 0xFF).toFloat()
                rowSum[r] += v
                rowN[r]++
                colSum[c] += v
                colN[c]++
            }
        }
        val rowOk = BooleanArray(luma.rows)
        val rows = FloatArray(luma.rows)
        for (r in 0 until luma.rows) {
            rowOk[r] = rowN[r] >= PROFILE_MIN_COVERAGE * luma.columns
            rows[r] = if (rowN[r] == 0) 0f else rowSum[r] / rowN[r]
        }
        val colOk = BooleanArray(luma.columns)
        val cols = FloatArray(luma.columns)
        for (c in 0 until luma.columns) {
            colOk[c] = colN[c] >= PROFILE_MIN_COVERAGE * luma.rows
            cols[c] = if (colN[c] == 0) 0f else colSum[c] / colN[c]
        }
        return Profiles(rows, rowOk, cols, colOk)
    }

    enum class Motion { NONE, VERTICAL, HORIZONTAL, DIAGONAL }

    /**
     * The one global motion vector between two frames.
     *
     * [dy] and [dx] are in cells and carry the direction the **content** moved: `dy > 0`
     * means the content moved down the screen (a finger dragging down, a list scrolling
     * back toward its start), because `cur[r] ≈ prev[r - dy]`. [fling] is set when the
     * winning shift sits on the search boundary, i.e. the real shift is bigger than the
     * search and the gesture is too fast to track.
     */
    class MotionEstimate(
        val verdict: Motion,
        val dy: Int,
        val dx: Int,
        val fling: Boolean,
        val sad: Float,
        val sadZero: Float,
        val sadX: Float,
        val sadZeroX: Float,
    ) {
        override fun toString(): String =
            "$verdict dy=$dy dx=$dx fling=$fling sad=$sad/$sadZero"
    }

    /** `argmin over dy of mean |rowProfile.cur[r] - rowProfile.prev[r-dy]|`, then the classifier. */
    fun estimate(prev: Profiles?, cur: Profiles): MotionEstimate {
        if (prev == null) return MotionEstimate(Motion.NONE, 0, 0, false, Float.MAX_VALUE, Float.MAX_VALUE, 0f, 0f)

        val y = search(prev.rows, prev.rowOk, cur.rows, cur.rowOk, SEARCH_Y)
        val x = search(prev.cols, prev.colOk, cur.cols, cur.colOk, SEARCH_X)

        val dy = if (believe(y)) y.shift else 0
        val dx = if (believe(x)) x.shift else 0

        val verdict = when {
            abs(dy) < MIN_MOTION_CELLS && abs(dx) < MIN_MOTION_CELLS -> Motion.NONE
            abs(dy) >= VERTICAL_DOMINANCE_RATIO * abs(dx) -> Motion.VERTICAL
            abs(dx) >= VERTICAL_DOMINANCE_RATIO * abs(dy) -> Motion.HORIZONTAL
            else -> Motion.DIAGONAL
        }
        val fling = verdict == Motion.VERTICAL && abs(dy) >= SEARCH_Y
        return MotionEstimate(verdict, dy, dx, fling, y.sad, y.zero, x.sad, x.zero)
    }

    private class Shift(val shift: Int, val sad: Float, val zero: Float, val ok: Boolean)

    private fun believe(s: Shift): Boolean = s.ok && s.zero > 0f && s.sad < MATCH_GAIN * s.zero

    /**
     * Scans shifts in order of increasing |d| (so a tie is reported as the smallest
     * shift, deterministically), over the overlap only, and only where both frames'
     * rows are usable.
     */
    private fun search(
        prev: FloatArray, prevOk: BooleanArray,
        cur: FloatArray, curOk: BooleanArray,
        range: Int,
    ): Shift {
        val n = min(prev.size, cur.size)
        fun sadAt(d: Int): Float {
            var sum = 0f
            var pairs = 0
            val from = max(0, d)
            val to = min(n, n + d)
            for (r in from until to) {
                if (!curOk[r] || !prevOk[r - d]) continue
                sum += abs(cur[r] - prev[r - d])
                pairs++
            }
            return if (pairs >= PROFILE_MIN_ROWS) sum / pairs else Float.MAX_VALUE
        }

        val zero = sadAt(0)
        var bestD = 0
        var bestSad = zero
        for (d in 1..range) {
            for (candidate in intArrayOf(-d, d)) {
                val s = sadAt(candidate)
                if (s < bestSad) { bestSad = s; bestD = candidate }
            }
        }
        return Shift(bestD, bestSad, zero, bestSad != Float.MAX_VALUE && zero != Float.MAX_VALUE)
    }

    // -----------------------------------------------------------------------
    // §4.5 drift: the "changed since we last read this zone" test
    // -----------------------------------------------------------------------

    /**
     * Mean |Δ| over the zone's unmasked cells between [cur] and [ref] (the frame the
     * zone's current text was read from), compared against [DRIFT_ON]. A full-frame
     * fade moves this by tens; a spinner inside an otherwise static zone by ~0.2.
     */
    fun drift(rect: RectF, cur: Luma, ref: Luma, masked: BooleanArray?): Float {
        if (!ref.sameShapeAs(cur)) return Float.MAX_VALUE
        val c0 = max(0, floor(rect.left / CELL).toInt())
        val c1 = min(cur.columns, ceil(rect.right / CELL).toInt())
        val r0 = max(0, floor(rect.top / CELL).toInt())
        val r1 = min(cur.rows, ceil(rect.bottom / CELL).toInt())
        var sum = 0L
        var n = 0
        for (r in r0 until r1) {
            val base = r * cur.columns
            for (c in c0 until c1) {
                val i = base + c
                if (masked != null && masked[i]) continue
                sum += abs((cur.samples[i].toInt() and 0xFF) - (ref.samples[i].toInt() and 0xFF))
                n++
            }
        }
        return if (n == 0) 0f else sum.toFloat() / n
    }
}

// ---------------------------------------------------------------------------
// §4.5 / §4.4 The per-zone state machine
// ---------------------------------------------------------------------------

/**
 * What the tracker asks the overlay to do. [Keep] is the degenerate decision — it is
 * what "nothing to do" *is*, and it is never emitted: an empty action list is the keep.
 * Nothing but [Hide] and [Reset] ever blanks a zone (§10.6).
 */
sealed class Action {
    object Keep : Action()

    /** Hide this zone now. Its words are kept, stashed, invisible. */
    data class Hide(val zone: Zone) : Action()

    /** Read this zone (at most one per tick). */
    data class Read(val zone: Zone) : Action()

    /**
     * The Reset path (§4.3, §4.7 "clear instead of track"): hide everything in one
     * frame, drop per-zone state, latch until the screen is still.
     *
     * [rebuild] distinguishes the two moments the spec describes with one word: false
     * is the moment of the event (labels go, zones are dropped, nothing is read while
     * it animates); true is the tick the screen has been still for SETTLE_MS, and means
     * "do the one full-screen read now and rebuild the zones from its blocks". §4.3
     * names the second step but not the verb, and the action vocabulary has no other
     * member for it.
     */
    data class Reset(val rebuild: Boolean = false) : Action()
}

/**
 * One zone: a rectangle of the screen, the text that was read from it, and its history.
 *
 * `sinceSeq` is the frame the shown text was read from; `dirty` is measured against
 * that frame, so a zone that was never read is dirty by definition (§4.5).
 */
class Zone internal constructor(
    val id: Long,
    rect: RectF,
    sinceSeq: Long,
) {
    var rect: RectF = rect
        internal set
    var sinceSeq: Long = sinceSeq
        internal set

    var hotSince: Long = 0L
        internal set
    var stillSince: Long = 0L
        internal set
    var hidden: Boolean = false
        internal set
    var fruitless: Int = 0
        internal set
    var quietUntil: Long = 0L
        internal set
    var lastReadAt: Long = 0L
        internal set
    var lastProbeAt: Long = 0L
        internal set

    /** Working state of the last tick, for logs and for the checks. */
    var hot: Boolean = false
        internal set
    var moving: Boolean = false
        internal set
    var dirty: Boolean = false
        internal set
    var share: Float = 0f
        internal set
    var hotStreak: Int = 0
        internal set
    var everRead: Boolean = false
        internal set

    override fun toString(): String =
        "Zone($id $rect hot=$hot share=$share hidden=$hidden fruitless=$fruitless quietUntil=$quietUntil)"
}

/**
 * The zone tracker: §4.2 hot grid → §4.4 rects → §4.5 per-zone state machine, gated by
 * §4.7 scroll mode. Deterministic — `now` is a parameter everywhere, so the whole thing
 * is asserted on a JVM (`scripts/jvm-checks/run.sh`) without a phone.
 *
 * The caller's loop (§4.1):
 *
 * ```
 * val frame = capture.frame()
 * if (frame != null && frame.seq != lastSeq) { lastSeq = frame.seq; tracker.observe(frame.seq, frame.luma, now) }
 * tracker.age(now)
 * ```
 *
 * A [Luma] handed to [observe] is kept as a reference frame for [Zones.REF_RING] ticks;
 * the capture's own byte array is shared, not copied.
 */
class ZoneTracker(screenHeightPx: Float = 2400f) {

    /** Rectangles the overlay itself painted, grown by [Zones.MASK_PAD]. Union of maskPrev ∪ maskNow. */
    var mask: List<RectF> = emptyList()

    /** §4.7 "clear instead of track": past this much scroll, Reset rather than follow. */
    var clearPx: Float = Zones.SCROLL_CLEAR_FACTOR * screenHeightPx

    /** Text blocks from the last good read, in screen pixels: what rects snap outward to. */
    var snapBlocks: List<RectF> = emptyList()
    var snapPads: List<Float> = emptyList()

    private val zoneList = ArrayList<Zone>()
    val zones: List<Zone> get() = zoneList

    private var nextId = 1L
    private var columns = 0
    private var rows = 0

    private var prev: Luma? = null
    private var prevProfiles: Zones.Profiles? = null
    private var lastHot: HotGrid? = null
    private var maskGrid: BooleanArray? = null

    private var lastFrameAt = 0L
    private var lastDecisionAt = Long.MIN_VALUE

    private var ring: Array<Luma?> = arrayOfNulls(Zones.REF_RING)
    private var ringSeq = LongArray(Zones.REF_RING) { -1L }

    private var awaitingStill = false
    private var stillSinceAt = 0L

    private var scrollActive = false
    private var scrollSign = 0
    private var scrollStreak = 0
    private var scrollLastAt = 0L
    private var scrollTravelPx = 0f

    /** True while a navigation Reset is latched and nothing is segmented or read (§4.3). */
    val latched: Boolean get() = awaitingStill

    /** True while scroll mode gates the per-zone rules (§4.7). */
    val scrolling: Boolean get() = scrollActive

    fun zoneOf(id: Long): Zone? = zoneList.firstOrNull { it.id == id }

    // -----------------------------------------------------------------------
    // Frame ingest
    // -----------------------------------------------------------------------

    /**
     * Ingests one capture and returns what to do about it.
     *
     * [seq] is the capture's frame identity (§4.1) — it is passed explicitly rather than
     * carried in a `Frame` type so that this file never depends on ScreenCapture, and so
     * that `read()` can store the exact frame a zone's text will be cropped from.
     */
    fun observe(seq: Long, luma: Luma, now: Long): List<Action> {
        if (columns != luma.columns || rows != luma.rows) adopt(luma)
        lastDecisionAt = now
        lastFrameAt = now
        remember(seq, luma)
        val previous = prev
        prev = luma
        if (previous == null) {
            // Nothing to diff against yet. The first frame is only the reference.
            lastHot = null
            maskGrid = Zones.maskedCells(mask, luma.columns, luma.rows)
            prevProfiles = Zones.profiles(luma, maskGrid)
            return emptyList()
        }

        val masked = Zones.maskedCells(mask, luma.columns, luma.rows)
        maskGrid = masked
        val hot = Zones.hotGrid(previous, luma, masked, lastHot?.cells)
        lastHot = hot

        // §4.3 Navigation latch. While it is latched the tracker does no segmentation and
        // no per-zone reads, and watches *only* for the whole screen to be still — so the
        // latch branch comes before the navigation test. A second full-screen change while
        // a page is still animating must not restart the latch or emit a second Reset.
        if (awaitingStill) {
            stillSinceAt = if (hot.count == 0) (if (stillSinceAt == 0L) now else stillSinceAt) else 0L
            prevProfiles = Zones.profiles(luma, masked)
            if (stillSinceAt != 0L && now - stillSinceAt >= Zones.SETTLE_MS) {
                awaitingStill = false
                return listOf(Action.Reset(rebuild = true))
            }
            return emptyList()
        }
        if (Zones.isNavigation(hot)) {
            dropZones()
            awaitingStill = true
            stillSinceAt = 0L
            prevProfiles = Zones.profiles(luma, masked)
            return listOf(Action.Reset(rebuild = false))
        }

        val curProfiles = Zones.profiles(luma, masked)
        val estimate = Zones.estimate(prevProfiles, curProfiles)
        prevProfiles = curProfiles

        val out = ArrayList<Action>(4)
        val cleared = motionStep(estimate, now)
        if (cleared) {
            out.add(Action.Reset(rebuild = false))
            return out
        }

        if (!scrollActive) segmentAndMatch(hot, seq)
        out.addAll(zonePass(hot, luma, masked, now, fresh = true, scrolling = scrollActive))
        return out
    }

    /**
     * Advances the time-driven transitions with no new frame: settle, hide-timer expiry,
     * quiet expiry, the navigation latch, and the end of scroll mode. A still screen
     * produces no captures at all, so without this a zone that stopped moving would
     * never be read and a latched screen would never come back.
     *
     * Idempotent within a millisecond: a call at the same `now` as the last observation
     * (or the last age) does nothing, so a loop that calls both per tick cannot read a
     * zone twice or hide it twice.
     */
    fun age(now: Long): List<Action> {
        if (now <= lastDecisionAt) return emptyList()
        lastDecisionAt = now
        val out = ArrayList<Action>(2)

        if (awaitingStill) {
            if (stillSinceAt == 0L) stillSinceAt = lastFrameAt
            if (now - stillSinceAt >= Zones.SETTLE_MS) {
                awaitingStill = false
                out.add(Action.Reset(rebuild = true))
            }
            return out
        }

        if (scrollActive && now - scrollLastAt >= Zones.SETTLE_MS) endScroll()
        val hot = lastHot ?: return out
        val cur = prev ?: return out
        out.addAll(zonePass(hot, cur, maskGrid, now, fresh = false, scrolling = scrollActive))
        return out
    }

    /**
     * Called by the service after a zone read. [changed] is the stabilizer's verdict: a
     * new word list, or the same instance back.
     *
     * A read that changes nothing is not a failure — the labels stay exactly as they are
     * (§4.5) — but three in a row send the zone quiet for [Zones.QUIET_BASE_MS], doubling
     * per further one up to [Zones.QUIET_MAX_MS]. Nothing here ever blanks a zone.
     */
    fun read(id: Long, changed: Boolean, seq: Long, now: Long) {
        val zone = zoneOf(id) ?: return
        zone.sinceSeq = seq
        zone.lastReadAt = now
        zone.lastProbeAt = now
        zone.everRead = true
        // §4.5 says "hidden = false" only on changed = true. That would strand a paused
        // video's labels invisible forever (its text re-reads identical), which §9
        // explicitly says must come back within ~350 ms. A completed read is the end of
        // the motion that hid the zone, so the zone is shown again either way.
        zone.hidden = false
        if (changed) {
            zone.fruitless = 0
            zone.quietUntil = 0L
        } else {
            zone.fruitless++
            if (zone.fruitless >= Zones.FRUITLESS_LIMIT) {
                val shift = (zone.fruitless - Zones.FRUITLESS_LIMIT).coerceIn(0, 6)
                zone.quietUntil = now + min(Zones.QUIET_BASE_MS shl shift, Zones.QUIET_MAX_MS)
            }
        }
    }

    /**
     * §4.6: zones rebuilt from a full-screen read's text blocks — at the start of live
     * and after every Reset. One zone per paragraph; screen area with no text is
     * nobody's zone.
     */
    fun bootstrap(blocks: List<RectF>, lineHeights: List<Float>, seq: Long, now: Long) {
        dropZones()
        awaitingStill = false
        stillSinceAt = 0L
        endScroll()
        val rects = Zones.bootstrap(blocks, lineHeights)
        for (r in rects) {
            val zone = Zone(nextId++, r, seq)
            zone.everRead = true
            zone.lastReadAt = now
            zone.lastProbeAt = now
            zoneList.add(zone)
        }
        snapBlocks = blocks
        snapPads = lineHeights.map { Zones.SNAP_PAD + max(it, 0f) }
    }

    /** Drops every zone and every reference frame. The service calls this when live stops. */
    fun reset() {
        dropZones()
        awaitingStill = false
        stillSinceAt = 0L
        endScroll()
        prev = null
        prevProfiles = null
        lastHot = null
        maskGrid = null
        ring = arrayOfNulls(Zones.REF_RING)
        ringSeq = LongArray(Zones.REF_RING) { -1L }
        snapBlocks = emptyList()
        snapPads = emptyList()
    }

    // -----------------------------------------------------------------------
    // §4.7 motion, and its gate over §4.5
    // -----------------------------------------------------------------------

    /** Returns true when the gesture was too big to track and a Reset was taken instead. */
    private fun motionStep(estimate: Zones.MotionEstimate, now: Long): Boolean {
        if (estimate.verdict == Zones.Motion.VERTICAL) {
            val sign = if (estimate.dy > 0) 1 else -1
            if (sign == scrollSign) scrollStreak++ else { scrollSign = sign; scrollStreak = 1 }
            scrollLastAt = now
            if (scrollActive) scrollTravelPx += (estimate.dy * Zones.CELL).toFloat()
            // Flung past the search, or scrolled further than "where the content landed"
            // can mean the same page: clear rather than track (§4.7).
            if (estimate.fling || abs(scrollTravelPx) >= clearPx) {
                dropZones()
                awaitingStill = true
                stillSinceAt = 0L
                endScroll()
                return true
            }
            if (!scrollActive && scrollStreak >= Zones.SCROLL_CONFIRM_FRAMES) {
                scrollActive = true
                scrollTravelPx = (estimate.dy * Zones.CELL).toFloat()
            }
        } else {
            // A horizontal verdict is deliberately not a scroll: a pager or a drawer moves
            // content that is not a list, and per-zone handling is already right for it.
            scrollSign = 0
            scrollStreak = 0
            if (scrollActive && now - scrollLastAt >= Zones.SETTLE_MS) endScroll()
        }
        return false
    }

    /**
     * Leaves scroll mode. Every zone's settle clock is set to the moment motion stopped,
     * not to now, so the settle that follows costs nothing extra: the normal path resumes
     * with the dirty zones already settled and they are read oldest-first this tick.
     */
    private fun endScroll() {
        scrollActive = false
        for (zone in zoneList) {
            zone.hotSince = 0L
            zone.hotStreak = 0
            zone.stillSince = if (scrollLastAt == 0L) zone.stillSince else scrollLastAt
        }
        scrollSign = 0
        scrollStreak = 0
        scrollTravelPx = 0f
    }

    // -----------------------------------------------------------------------
    // §4.4 Matching and §4.5 decisions
    // -----------------------------------------------------------------------

    /**
     * Matches this frame's rects to existing zones by IoU ≥ 0.4, else by centre
     * containment, and creates a zone for anything unmatched. Zones not matched are
     * **not** deleted: they keep their rect, words and visibility and are simply not hot
     * — that is the invariant that makes an untouched zone stay untouched.
     */
    private fun segmentAndMatch(hot: HotGrid, seq: Long) {
        val fresh = Zones.rects(hot, snapBlocks, snapPads)
        if (fresh.isEmpty()) return
        val used = BooleanArray(zoneList.size)
        for (rect in fresh) {
            var match = -1
            var bestIou = 0.4f
            for (i in zoneList.indices) {
                if (used[i]) continue
                val score = Zones.iou(zoneList[i].rect, rect)
                if (score >= bestIou) { match = i; bestIou = score }
            }
            if (match < 0) {
                for (i in zoneList.indices) {
                    if (used[i]) continue
                    val zone = zoneList[i]
                    if (Zones.contains(zone.rect, rect.centerX(), rect.centerY()) ||
                        Zones.contains(rect, zone.rect.centerX(), zone.rect.centerY())
                    ) { match = i; break }
                }
            }
            if (match >= 0) {
                used[match] = true
                zoneList[match].rect = rect
            } else if (zoneList.size < Zones.MAX_ZONES) {
                zoneList.add(Zone(nextId++, rect, seq))
            }
        }
    }

    /**
     * §4.5, one zone at a time, in the spec's order. While scroll mode is active the
     * motion path is replaced outright — no HIDE_SHARE, no MOTION_MS, no reads — so the
     * two can never double-fire (§4.7 "Double-firing").
     */
    private fun zonePass(
        hot: HotGrid,
        cur: Luma,
        masked: BooleanArray?,
        now: Long,
        fresh: Boolean,
        scrolling: Boolean,
    ): List<Action> {
        val out = ArrayList<Action>(4)
        val reads = ArrayList<Zone>(2)

        for (zone in zoneList) {
            val cells = zoneCellCount(zone, hot, masked)
            val hotCells = zoneHotCount(zone, hot, masked)
            zone.share = if (cells > 0) hotCells.toFloat() / cells else 0f
            zone.hot = hotCells > 0

            if (scrolling) {
                // Scroll mode owns the motion: hide what moves, keep what does not, read
                // nothing at all while the content is going by.
                zone.hotSince = 0L
                zone.stillSince = 0L
                zone.hotStreak = 0
                zone.moving = false
                if (zone.hot && !zone.hidden) { zone.hidden = true; out.add(Action.Hide(zone)) }
                continue
            }

            val moving = fresh && zone.hot
            zone.moving = moving

            if (moving) {
                if (zone.hotSince == 0L) zone.hotSince = now
                zone.stillSince = 0L
                if (zone.share >= Zones.HIDE_SHARE) zone.hotStreak++ else zone.hotStreak = 0
                if (!zone.hidden && (zone.hotStreak >= 2 || now - zone.hotSince >= Zones.MOTION_MS)) {
                    zone.hidden = true
                    out.add(Action.Hide(zone))
                }
                continue
            }

            // Not moving. Start (or keep) the settle clock from the moment motion stopped.
            if (zone.hotSince != 0L) {
                zone.stillSince = if (fresh) now else lastFrameAt
                zone.hotSince = 0L
            }
            zone.hotStreak = 0
            if (zone.stillSince == 0L) zone.stillSince = if (fresh) now else lastFrameAt

            val dirty = if (!zone.everRead) true else {
                val ref = refFor(zone.sinceSeq)
                when {
                    ref == null -> true          // the ring overwrote it: one read, harmless
                    else -> Zones.drift(zone.rect, cur, ref, masked) > Zones.DRIFT_ON
                }
            }
            zone.dirty = dirty
            if (!dirty) continue
            if (now - zone.stillSince < Zones.SETTLE_MS) continue
            if (zone.everRead && now - zone.lastReadAt < Zones.MIN_ZONE_READ_MS) continue
            // A quiet zone that goes still still gets a probe every QUIET_BASE_MS: that is
            // how a paused video recovers. A hidden zone is never suppressed.
            if (!zone.hidden && zone.quietUntil > now && now - zone.lastProbeAt < Zones.QUIET_BASE_MS) continue
            reads.add(zone)
        }

        if (reads.isEmpty()) return out
        reads.sortWith(compareBy({ it.lastReadAt }, { it.id }))
        val allowed = min(reads.size, Zones.MAX_READS_PER_TICK)
        for (i in 0 until allowed) out.add(Action.Read(reads[i]))
        return out
    }

    // -----------------------------------------------------------------------
    // Plumbing
    // -----------------------------------------------------------------------

    private fun adopt(luma: Luma) {
        columns = luma.columns
        rows = luma.rows
        zoneList.clear()
        prev = null
        prevProfiles = null
        lastHot = null
        maskGrid = null
        ring = arrayOfNulls(Zones.REF_RING)
        ringSeq = LongArray(Zones.REF_RING) { -1L }
        awaitingStill = false
        stillSinceAt = 0L
        scrollActive = false
        scrollSign = 0
        scrollStreak = 0
        scrollLastAt = 0L
        scrollTravelPx = 0f
    }

    private fun dropZones() {
        zoneList.clear()
    }

    private fun remember(seq: Long, luma: Luma) {
        val index = (((seq % Zones.REF_RING) + Zones.REF_RING) % Zones.REF_RING).toInt()
        ring[index] = luma
        ringSeq[index] = seq
    }

    private fun refFor(seq: Long): Luma? {
        val index = (((seq % Zones.REF_RING) + Zones.REF_RING) % Zones.REF_RING).toInt()
        return if (ringSeq[index] == seq) ring[index] else null
    }

    private fun cellRange(rect: RectF): IntArray {
        val c0 = max(0, floor(rect.left / Zones.CELL).toInt())
        val c1 = min(columns, ceil(rect.right / Zones.CELL).toInt())
        val r0 = max(0, floor(rect.top / Zones.CELL).toInt())
        val r1 = min(rows, ceil(rect.bottom / Zones.CELL).toInt())
        return intArrayOf(c0, r0, c1, r1)
    }

    private fun zoneCellCount(zone: Zone, hot: HotGrid, masked: BooleanArray?): Int {
        val bounds = cellRange(zone.rect)
        var n = 0
        for (r in bounds[1] until bounds[3]) {
            val base = r * hot.columns
            for (c in bounds[0] until bounds[2]) if (masked == null || !masked[base + c]) n++
        }
        return n
    }

    private fun zoneHotCount(zone: Zone, hot: HotGrid, masked: BooleanArray?): Int {
        val bounds = cellRange(zone.rect)
        var n = 0
        for (r in bounds[1] until bounds[3]) {
            val base = r * hot.columns
            for (c in bounds[0] until bounds[2]) {
                val i = base + c
                if (masked != null && masked[i]) continue
                if (hot.cells[i]) n++
            }
        }
        return n
    }
}
