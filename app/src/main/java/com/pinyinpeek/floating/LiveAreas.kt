package com.pinyinpeek.floating

import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Decides, for live labelling, which labels stay, which go and what to read again.
 *
 * Every block of text is an area of its own. An area's labels are only taken away when
 * the pixels of that block change, and only that part of the screen is then read again,
 * so something moving in one corner never disturbs the labels anywhere else.
 *
 * Everything is measured against [base], what each cell looked like when the labels were
 * last right, and not against the frame before. Nothing that changed can be missed that
 * way, however slowly or in however many steps it did.
 *
 * Our own labels are in the captured picture too. Putting some up or taking them down
 * changes pixels, so those cells are ignored until the change has reached the capture and
 * then measured from there ([Repaint]).
 *
 * The grid only says that something may have changed. Before labels go, and again before
 * anything is read, [Picture.unexplained] checks that it isn't the same thing a few pixels
 * over, which is how some apps spare an OLED panel. The picture compared with stays the
 * one from the read, so many small slides still add up to a real move.
 *
 * When the page scrolls every label goes, but what was read is kept ([Carry]). As soon as
 * the page rests, [Scroll] measures how far it went, the labels are put back there without
 * reading anything, and only what scrolled into view is read.
 *
 * Pure: `now` is a parameter and [Luma] the only picture, so scripts/jvm-checks can run
 * it. Not thread-safe; call it from one thread.
 */
class LiveAreas<T>(
    /** The screen as it is now, pixel by pixel. Only asked for when the grid has changed. */
    private val look: (RectF) -> Picture?,
) {

    /** One block of text found by a read. [label] is roughly where its labels are drawn. */
    class Found<T>(val text: String, val box: RectF, val label: RectF, val value: T)

    class Area<T> internal constructor(
        val id: Long, internal val found: Found<T>,
        /** How far it scrolled since it was read. [box] includes that, [value] doesn't. */
        val scrolled: Float = 0f,
    ) {
        val value get() = found.value
        val box get() = found.box
        var hidden = false
            internal set
        internal var hiddenAt = 0L
        /** When to read it even though it hasn't stopped moving. */
        internal var insistAt = 0L
        internal var insists = 0
        internal var strikes = 0
        internal var emptyReads = 0
        /** Reads in a row that found the same text: the movement isn't the text's. */
        internal var sameReads = 0
        internal var calmMs = 0L
        internal var calmUntil = 0L
    }

    /** A part of the screen to read now. */
    class Read internal constructor(
        /** What to cut out of the screen. May reach past its edges. */
        val crop: RectF,
        /** The whole screen, with no labels to keep. */
        val page: Boolean,
        internal val rects: List<RectF>, internal val ids: Set<Long>, internal val insisted: Set<Long>,
        /** Blocks whose labels are staying: text in them isn't ours to replace. */
        private val taken: List<RectF>,
        internal val at: Long,
        /** Our button, which isn't to be read either. */
        private val own: List<RectF> = emptyList(),
    ) {
        internal var luma: Luma? = null
        internal var picture: Picture? = null

        /** Whether a line at [line], in screen pixels, belongs to this read. */
        fun wants(line: RectF) = own.none { it.contains(line.centerX(), line.centerY()) } && (page ||
            taken.none { it.contains(line.centerX(), line.centerY()) } && rects.any { Zones.intersects(it, line) })
    }

    /** Cells our own drawing is changing, until [until]. [keep] had already changed before that. */
    private class Repaint(val rect: RectF, val until: Long, val keep: Set<Int>)

    /** What was known of the page before it started to scroll. */
    private class Carry<T>(val areas: List<Area<T>>, val scroll: Scroll, val known: BooleanArray)

    private var nextId = 1L
    private var list = listOf<Area<T>>()
    val areas: List<Area<T>> get() = list
    /** What to draw. The same list comes back until something changes. */
    var shown: List<Area<T>> = emptyList()
        private set

    private var columns = 0; private var rows = 0
    private var prev: Luma? = null
    /** Brightness per cell, or [UNKNOWN] for one that has to be read whatever it looks like. */
    private var base = IntArray(0)
    /** The same, in full. */
    private var basePicture: Picture? = null
    /** The screen as it was read, so without our labels. */
    private var barePicture: Picture? = null
    private var movedAt = LongArray(0)
    private var quietUntil = LongArray(0)
    private var duds = IntArray(0)
    private var own = emptyList<RectF>()
    private var repaints = listOf<Repaint>()
    private var reading: Read? = null
    private var lastReadAt = 0L
    private var waitingSince = 0L

    private var page = true
    private var pageSince = 0L
    private var pageTries = 0
    private var pageMaxMs = PAGE_MAX_MS
    private var pageTimedOut = false
    private var carry: Carry<T>? = null
    private var carryTries = 0
    /** The last screen the labels couldn't be put back on. Trying it again gives the same answer. */
    private var triedOn: Luma? = null
    /** How far the page had gone when last looked at. The same twice means that it rests. */
    private var lastWent: Int? = null
    private var carriedAt = 0L
    /** How far the last scroll that labels followed went, for the log. */
    var went = 0
        private set

    /** For when live mode starts, or the screen has another size. */
    fun reset() {
        list = emptyList(); shown = emptyList()
        prev = null; basePicture = null; barePicture = null; own = emptyList(); repaints = emptyList()
        reading = null; lastReadAt = 0L; waitingSince = 0L; carry = null; carriedAt = 0L
        pageTries = 0; pageMaxMs = PAGE_MAX_MS; pageTimedOut = false; page = true
    }

    /**
     * Takes the screen as it is at [now] and returns what to read, if anything. Call it
     * regularly, also when no new picture came. [own] is where our button is.
     */
    fun step(cur: Luma, own: List<RectF>, now: Long): Read? {
        val before = prev
        if (before == null || !before.sameShapeAs(cur)) {
            reset()
            columns = cur.columns; rows = cur.rows
            val n = columns * rows
            base = IntArray(n) { UNKNOWN }; movedAt = LongArray(n); quietUntil = LongArray(n); duds = IntArray(n)
            prev = cur; this.own = own
            startPage(now)
            return null
        }
        if (own != this.own) {
            // What the button was covering has never been read.
            for (r in this.own) eachCell(r) { base[it] = UNKNOWN; quietUntil[it] = 0L }
            this.own = own
        }
        finishRepaints(cur, now)

        val ignored = BooleanArray(base.size)
        for (r in own) eachCell(r) { ignored[it] = true }
        for (p in repaints) eachCell(p.rect) { ignored[it] = true }
        var moving = 0
        for (i in base.indices) {
            if (!ignored[i] && abs(cur.value(i) - before.value(i)) > CHANGED) { movedAt[i] = now; moving++ }
        }
        prev = cur
        val share = moving.toFloat() / base.size

        if (page) return stepPage(cur, share, now)
        // A screen that only slid is left to the blocks, each of which checks for itself.
        val slid = share > BIG_SHARE && unexplained(everything(), basePicture) < SLID_SHARE
        if (share > PAGE_SHARE && !slid) {
            if (pageTimedOut) pageMaxMs = min(pageMaxMs * 2, PAGE_MAX_LIMIT_MS)
            pageTries = 0
            startPage(now)
            return null
        }

        val big = share > BIG_SHARE && !slid
        val changedAreas = if (!big) emptyList() else list.filter { a ->
            var cells = 0; var changed = 0
            if (!a.hidden) eachCell(a.box) { cells++; if (!ignored[it] && base[it] != UNKNOWN && abs(cur.value(it) - base[it]) > CHANGED_UNDER_LABELS) changed++ }
            !a.hidden && changed >= needed(cells)
        }
        // Much is moving and most of the text with it: a scroll on a page with a lot of white.
        if (changedAreas.size >= 2 && changedAreas.size * 2 >= shown.size) { pageTries = 0; startPage(now); return null }
        for (a in list) {
            if (a.hidden) continue
            if (big) a.calmUntil = 0L
            if (now < a.calmUntil) continue
            var cells = 0; var changed = 0
            eachCell(a.box) {
                cells++
                // Our labels let a fifth of what is under them through, hence the lower bar.
                if (!ignored[it] && base[it] != UNKNOWN && abs(cur.value(it) - base[it]) > CHANGED_UNDER_LABELS) changed++
            }
            if (changed < needed(cells)) { a.strikes = 0; continue }
            if (++a.strikes < 2 && !big) continue
            if (same(a.box)) { a.strikes = 0; accept(a.box, cur) } else hide(a, now)
        }
        return if (reading == null && now - lastReadAt >= READ_GAP_MS) nextRead(cur, ignored, now) else null
    }

    private fun stepPage(cur: Luma, moving: Float, now: Long): Read? {
        if (reading != null) return null
        val old = carry
        if (old != null && now > pageSince) {
            val still = moving < PAGE_STILL_SHARE
            if (!still) carryTries = 0
            if (carryTries < CARRY_TRIES && cur !== triedOn) look(everything())?.let { picture ->
                val dy = old.scroll.distance(picture)
                // A video on the page never rests, but the page under it does.
                val rests = still || dy != null && dy == lastWent
                lastWent = dy
                if (still) carryTries++
                if (rests) { if (placeCarried(picture, dy ?: 0, cur, now)) return null; triedOn = cur }
            }
        }
        val waited = now - pageSince
        if (waited < REPAINT_MS) return null
        val busy = movedAt.count { it > 0L && now - it < PAGE_STILL_MS }.toFloat() / base.size
        // A page rarely has nothing at all moving on it, so it only has to be mostly still.
        if (busy >= PAGE_STILL_SHARE && waited < pageMaxMs) return null
        pageTimedOut = busy >= PAGE_STILL_SHARE
        val all = everything()
        return Read(all, true, listOf(all), emptySet(), emptySet(), emptyList(), now, own).also { reading = it }
    }

    private fun startPage(now: Long) {
        val bare = barePicture
        if (!page && bare != null && shown.isNotEmpty()) {
            val known = BooleanArray(base.size) { base[it] != UNKNOWN }
            for (a in list) if (a.hidden) eachCell(a.found.label) { known[it] = false }
            carry = Carry(shown, Scroll(bare), known); carryTries = 0; triedOn = null; lastWent = null
        }
        page = true; pageSince = now; reading = null
        list = emptyList(); shown = emptyList(); repaints = emptyList()
        quietUntil.fill(0L); duds.fill(0)
    }

    /** Puts the labels from before the scroll where their text is now. False if none can be found. */
    private fun placeCarried(picture: Picture, dy: Int, cur: Luma, now: Long): Boolean {
        val old = carry ?: return false
        val scroll = old.scroll
        fun cell(i: Int) = RectF((i % columns * CELL).toFloat(), (i / columns * CELL).toFloat(), ((i % columns + 1) * CELL).toFloat(), ((i / columns + 1) * CELL).toFloat())
        val stayed = BooleanArray(base.size) { scroll.shows(picture, cell(it), 0, CELL, 4) }
        // Bars at the top and bottom that don't scroll along.
        fun fixed(row: Int) = (0 until columns).count { stayed[row * columns + it] } >= columns * 0.9f
        val top = ((0 until rows).firstOrNull { !fixed(it) } ?: 0) * CELL
        val bottom = ((rows - 1 downTo 0).firstOrNull { !fixed(it) } ?: (rows - 1)) * CELL + CELL
        // Text at the edge where more comes into view may have been cut off, or reads on there.
        val from = if (dy > 0) top + EDGE else top; val to = if (dy < 0) bottom - EDGE else bottom

        val areas = ArrayList<Area<T>>(); val lost = ArrayList<RectF>()
        for (a in old.areas) {
            val moved = RectF(a.box).apply { offset(0f, dy.toFloat()) }
            val by = when {
                dy != 0 && a.box.top >= from && a.box.bottom <= to && moved.top >= top && moved.bottom <= bottom && scroll.shows(picture, moved, dy) -> dy
                scroll.shows(picture, a.box, 0) -> 0
                else -> { lost += moved; null }
            } ?: continue
            areas += if (by == 0) Area(a.id, a.found, a.scrolled) else Area(a.id, Found(a.found.text, moved,
                RectF(a.found.label).apply { offset(0f, by.toFloat()) }, a.value), a.scrolled + by)
        }
        if (areas.isEmpty()) return false

        carry = null; page = false; pageTries = 0; pageTimedOut = false; pageMaxMs = PAGE_MAX_MS
        lastReadAt = 0L; carriedAt = now; went = dy
        for (i in base.indices) {
            val r = i / columns; val y = r * CELL - dy
            val came = dy != 0 && y >= from && y + CELL <= to && r * CELL >= top && (r + 1) * CELL <= bottom &&
                old.known[y / CELL * columns + i % columns] && old.known[min(rows - 1, (y + CELL - 1) / CELL) * columns + i % columns] &&
                scroll.shows(picture, cell(i), dy, CELL, 4)
            base[i] = if (came || stayed[i] && old.known[i]) cur.value(i) else UNKNOWN
        }
        for (l in lost) eachCell(l) { base[it] = UNKNOWN }
        basePicture = picture.gray(); barePicture = basePicture?.copy()
        list = areas
        list.forEach { repaint(it.found.label, now) }
        publish()
        return true
    }

    private fun nextRead(cur: Luma, ignored: BooleanArray, now: Long): Read? {
        // What just scrolled into view is all that is missing, so be quick about it.
        val stillMs = if (now - carriedAt < 2000L && carriedAt > 0L) STILL_AFTER_SCROLL_MS else STILL_MS
        val rects = ArrayList<RectF>(); val ids = HashSet<Long>(); val insisted = HashSet<Long>()
        for (a in list) {
            if (!a.hidden || now - a.hiddenAt < REPAINT_MS) continue
            val still = isStill(a.box, now, STILL_MS)
            // The same text after all. Solid labels can hide that until they are gone.
            if (still && a.emptyReads == 0 && a.insists == 0 && unexplained(a.box, barePicture) == 0f) {
                a.hidden = false; a.strikes = 0; a.insists = 0; a.emptyReads = 0
                repaint(a.found.label, now); publish()
                continue
            }
            if (!still && now < a.insistAt || a.emptyReads > 0 && now < a.insistAt) continue
            ids += a.id; rects += a.found.label
            if (!still) insisted += a.id
        }

        // Changes in no block at all, like text that has just appeared.
        val spoken = ignored.copyOf()
        for (a in list) eachCell(if (a.hidden) a.found.label else a.box) { spoken[it] = true }
        val different = BooleanArray(base.size)
        var count = 0
        for (i in base.indices) {
            if (spoken[i] || now < quietUntil[i]) continue
            if (base[i] == UNKNOWN || abs(cur.value(i) - base[i]) > CHANGED) { different[i] = true; count++ }
        }
        if (count == 0) waitingSince = 0L
        else {
            if (waitingSince == 0L) waitingSince = now
            val found = Zones.filter(Zones.connected(HotGrid(columns, rows, different, count)))
            val ready = found.filter { isStill(it.rect, now, stillMs) }
                .filter { b -> !same(b.rect).also { if (it) accept(b.rect, cur) } }
            rects += ready.map { it.rect }
            // Something next to it never stops. Leave that out and read the rest.
            if (ready.size < found.size && now - waitingSince >= LONG_WAIT_MS) {
                val busy = BooleanArray(base.size) { movedAt[it] > 0L && now - movedAt[it] < RESTLESS_MS }
                val around = Zones.dilate(HotGrid(columns, rows, busy, 1), 2)
                var left = 0
                for (i in different.indices) if (different[i] && !around.cells[i]) left++ else different[i] = false
                rects += Zones.filter(Zones.connected(HotGrid(columns, rows, different, left))).map { it.rect }
            }
        }
        if (rects.isEmpty()) return null
        waitingSince = 0L
        val crop = rects.reduce { a, b -> Zones.unionRect(a, b) }
        // The full width, and some room above and below, so no line is cut in half.
        crop.left = 0f; crop.right = (columns * CELL).toFloat()
        crop.top -= CROP_PAD; crop.bottom += CROP_PAD
        return Read(crop, false, rects, ids, insisted, list.filter { it.id !in ids }.map { it.box }, now, own).also { reading = it }
    }

    /** The picture [read] is going to be read from. */
    fun began(read: Read, luma: Luma, picture: Picture?) { read.luma = luma; read.picture = picture }

    /** The read came to nothing, for instance because no picture could be taken. */
    fun abandon(read: Read, now: Long) {
        if (reading !== read) return
        reading = null; lastReadAt = now
    }

    /** What [read] found. Ignored when the page has changed since. */
    fun deliver(read: Read, found: List<Found<T>>, now: Long) {
        val luma = read.luma
        if (reading !== read || luma == null || luma.columns != columns || luma.rows != rows) return
        reading = null; lastReadAt = now
        fun movedSince(r: RectF): Boolean {
            var cells = 0; var moved = 0
            eachCell(r) { cells++; if (movedAt[it] > read.at) moved++ }
            return moved >= needed(cells)
        }

        if (read.page) {
            // Scrolled on while reading: keep what was read for when the page rests.
            if (found.isNotEmpty() && wentOn(read.at, read.picture)) {
                for (i in base.indices) base[i] = luma.value(i)
                basePicture = read.picture?.gray(); barePicture = basePicture?.copy()
                page = false; shown = found.map { Area(nextId++, it) }; list = shown
                startPage(now); pageTries = 0
                return
            }
            if (!pageTimedOut && pageTries < 2 && movedAt.count { it > read.at } > base.size * RETRY_SHARE) {
                pageTries++; startPage(now); return
            }
            page = false; pageTries = 0; carry = null
            if (!pageTimedOut) pageMaxMs = PAGE_MAX_MS
            for (i in base.indices) base[i] = luma.value(i)
            basePicture = read.picture?.gray(); barePicture = basePicture?.copy()
            list = found.map { Area(nextId++, it) }
            list.forEach { repaint(it.found.label, now) }
            publish()
            return
        }

        val old = list.filter { it.id in read.ids }
        val kept = list.filter { it.id !in read.ids }
        for (r in read.rects) {
            val empty = found.none { Zones.intersects(it.box, r) }
            eachCell(r) { i ->
                if (kept.any { !it.hidden && it.box.holds(i) }) return@eachCell
                base[i] = luma.value(i)
                read.picture?.let { basePicture?.copyCell(it, i % columns, i / columns); barePicture?.copyCell(it, i % columns, i / columns) }
                // Nothing to read here: look less and less often at what keeps changing.
                if (empty) quietUntil[i] = now + min(DUD_MS shl min(duds[i]++, 4), DUD_MAX_MS) else duds[i] = 0
            }
        }
        val next = ArrayList(kept)
        val gone = old.toMutableList()
        for (f in found) {
            val match = gone.filter { alike(it.found.text, f.text) && Zones.iou(it.box, f.box) > 0.4f }.maxByOrNull { Zones.iou(it.box, f.box) }
            if (match != null) gone -= match
            // The very same labels in the very same place, when it still says the same.
            val area = match ?: Area(nextId++, f)
            val insisted = read.insisted.isNotEmpty() && old.any { it.id in read.insisted && Zones.intersects(it.box, f.box) }
            if (match != null && ++area.sameReads >= 2 || match != null && insisted) {
                // What moves is behind or beside the text. Leave the labels alone for a while.
                area.calmMs = if (area.calmMs == 0L) CALM_MS else min(area.calmMs * 2, CALM_MAX_MS)
                area.calmUntil = now + area.calmMs
            }
            area.emptyReads = 0; area.strikes = 0
            if (now >= area.calmUntil && movedSince(f.box)) {
                area.hidden = true
                // Its labels are already gone, so there is nothing to wait for.
                area.hiddenAt = now - REPAINT_MS
                area.insistAt = now + INSIST_MS
            } else {
                area.hidden = false; area.insists = 0
                repaint(area.found.label, now)
            }
            next += area
        }
        for (a in gone) {
            if (found.any { Zones.intersects(it.box, a.box) }) continue
            if (a.id in read.insisted) {
                a.insists++
                a.insistAt = now + min(INSIST_MS shl min(a.insists, 4), INSIST_MAX_MS)
                next += a
            } else if (a.emptyReads++ == 0) {
                // One bad look shouldn't cost a block its labels.
                a.insistAt = now + READ_GAP_MS
                next += a
            }
        }
        list = next
        publish()
    }

    private fun hide(a: Area<T>, now: Long) {
        a.hidden = true; a.strikes = 0
        a.hiddenAt = now; a.insistAt = now + INSIST_MS
        repaint(a.found.label, now)
        publish()
    }

    private fun publish() {
        val visible = list.filter { !it.hidden }
        if (visible != shown) shown = visible
    }

    private fun repaint(label: RectF, now: Long) {
        val cur = prev ?: return
        // Cells are known by their top left corner; take in those the label only just reaches.
        val rect = RectF(label).apply { left -= CELL; top -= CELL }
        val keep = HashSet<Int>()
        eachCell(rect) { if (base[it] == UNKNOWN || abs(cur.value(it) - base[it]) > CHANGED) keep += it }
        repaints = repaints + Repaint(rect, now + REPAINT_MS, keep)
    }

    /**
     * Whether the page went somewhere else after [since], when it looked like [before]. What
     * moves under labels being drawn can't be told from the labels, so ask the rest of the page.
     */
    private fun wentOn(since: Long, before: Picture?): Boolean {
        if (before == null || movedAt.count { it >= since } < WENT_CELLS) return false
        val dy = Scroll(before.gray()).distance(look(everything()) ?: return false, shown.map { it.found.label }) ?: return false
        return abs(dy) > Picture.REACH
    }

    /** Takes what our labels look like as given, once they have reached the capture. */
    private fun finishRepaints(cur: Luma, now: Long) {
        val done = repaints.filter { it.until <= now }
        if (done.isEmpty()) return
        if (!page && shown.isNotEmpty() && wentOn(now - REPAINT_MS * 2, barePicture)) { pageTries = 0; startPage(now); return }
        repaints = repaints - done.toSet()
        val visible = list.filter { !it.hidden }
        for (p in done) {
            val picture = look(p.rect)
            eachCell(p.rect) { i ->
                if (visible.any { it.box.holds(i) } || i !in p.keep) {
                    base[i] = cur.value(i)
                    if (picture != null) basePicture?.copyCell(picture, i % columns, i / columns)
                }
            }
        }
    }

    /** Whether [rect] still shows what it did, perhaps a few pixels over. */
    private fun same(rect: RectF): Boolean {
        var known = true
        eachCell(rect) { if (base[it] == UNKNOWN) known = false }
        return known && unexplained(rect, basePicture) == 0f
    }

    private fun unexplained(rect: RectF, before: Picture?): Float {
        return Picture.unexplained(before ?: return 1f, barePicture ?: return 1f, look(rect) ?: return 1f, rect)
    }

    private fun everything() = RectF(0f, 0f, (columns * CELL).toFloat(), (rows * CELL).toFloat())

    /** Takes [rect] as it is now for the grid. The picture stays, so slides add up. */
    private fun accept(rect: RectF, cur: Luma) = eachCell(rect) { if (base[it] != UNKNOWN) base[it] = cur.value(it) }

    private fun isStill(rect: RectF, now: Long, ms: Long): Boolean {
        var still = true
        eachCell(rect) { if (movedAt[it] > 0L && now - movedAt[it] < ms) still = false }
        return still
    }

    /** Cells that have to change before a block counts as changed: about one character. */
    private fun needed(cells: Int) = (cells * 0.03f).toInt().coerceIn(3, 8)

    private fun Luma.value(i: Int) = samples[i].toInt() and 0xFF

    private fun RectF.holds(cell: Int) = contains((cell % columns * CELL).toFloat(), (cell / columns * CELL).toFloat())

    /** Every cell sampled inside [r]. A cell is sampled at its top left corner. */
    private inline fun eachCell(r: RectF, action: (Int) -> Unit) {
        val c0 = max(0, ceil(r.left / CELL).toInt()); val c1 = min(columns - 1, floor(r.right / CELL).toInt())
        val r0 = max(0, ceil(r.top / CELL).toInt()); val r1 = min(rows - 1, floor(r.bottom / CELL).toInt())
        for (row in r0..r1) for (c in c0..c1) action(row * columns + c)
    }

    companion object {
        private const val CELL = Zones.CELL
        private const val UNKNOWN = -1
        private const val CHANGED = Zones.HOT_ON
        private const val CHANGED_UNDER_LABELS = 12

        /** How long a part has to be still before it is read. */
        const val STILL_MS = 300L
        /** The same for a whole page. Anything still arriving after that is read on its own. */
        private const val PAGE_STILL_MS = 200L
        private const val STILL_AFTER_SCROLL_MS = 100L
        private const val CARRY_TRIES = 6
        /** Cells that have to move before it is worth finding out whether the page did. */
        private const val WENT_CELLS = 24
        private const val EDGE = 48
        /** From changing our labels until the capture surely shows it. */
        const val REPAINT_MS = 200L
        private const val READ_GAP_MS = 250L
        private const val LONG_WAIT_MS = 800L
        private const val RESTLESS_MS = 1000L
        private const val CROP_PAD = 64f

        /** This much of the screen moving at once is another page. */
        private const val PAGE_SHARE = 0.35f
        private const val PAGE_STILL_SHARE = 0.03f
        private const val RETRY_SHARE = 0.1f
        private const val PAGE_MAX_MS = 1200L
        private const val PAGE_MAX_LIMIT_MS = 10_000L
        /** This much is a scroll, not a small animation. */
        private const val BIG_SHARE = 0.05f
        /** A screen that slid may have something moving on it as well. */
        private const val SLID_SHARE = 0.25f

        private const val INSIST_MS = 1500L
        private const val INSIST_MAX_MS = 12_000L
        private const val CALM_MS = 10_000L
        private const val CALM_MAX_MS = 60_000L
        private const val DUD_MS = 1000L
        private const val DUD_MAX_MS = 6000L

        /** Close enough to be the same text read twice. */
        internal fun alike(a: String, b: String): Boolean {
            if (a == b) return true
            val allowed = max(a.length, b.length) / 8
            if (allowed == 0 || abs(a.length - b.length) > allowed) return false
            var row = IntArray(b.length + 1) { it }
            for (i in 1..a.length) {
                val next = IntArray(b.length + 1); next[0] = i
                for (j in 1..b.length) next[j] = minOf(row[j] + 1, next[j - 1] + 1, row[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
                row = next
            }
            return row[b.length] <= allowed
        }
    }
}
