import android.graphics.RectF
import com.pinyinpeek.camera.AnnotationStabilizer
import com.pinyinpeek.camera.LabelGeometry
import com.pinyinpeek.camera.SourcePin
import com.pinyinpeek.camera.SourceScript
import com.pinyinpeek.floating.Action
import com.pinyinpeek.floating.Luma
import com.pinyinpeek.floating.ZoneTracker
import com.pinyinpeek.floating.Zones
import com.pinyinpeek.translation.AnnotatedChar
import com.pinyinpeek.translation.AnnotatedWord
import com.pinyinpeek.translation.TranslationMemory

/*
 * JVM assertions over the real overlay helpers, compiled against a stub RectF.
 * Compiles the shipping sources, not copies: if these pass, the arithmetic the
 * overlay uses is the arithmetic that was checked.
 */

private var failures = 0
private var checks = 0

private fun check(name: String, ok: Boolean, detail: String = "") {
    checks++
    if (!ok) failures++
    println((if (ok) "PASS  " else "FAIL  ") + name + if (detail.isEmpty()) "" else "  [$detail]")
}

private fun near(a: Float, b: Float, tol: Float = 0.01f) = kotlin.math.abs(a - b) <= tol

private fun char(c: Char, x: Float, y: Float, side: Float) =
    AnnotatedChar(c, "pin", RectF(x, y, x + side, y + side))

private fun word(text: String, x: Float, y: Float, side: Float, gloss: String = "", vertical: Boolean = false): AnnotatedWord {
    val chars = text.mapIndexed { i, c -> char(c, x + i * side, y, side) }
    return AnnotatedWord(text, chars, gloss, emptyList(), vertical)
}

// ---------------------------------------------------------------------------
// Synthetic lattices: every zone case below is built by hand, no capture, no phone.
// The geometry is the device's: 68 x 150 cells of 16 px = 1080 x 2400.
// ---------------------------------------------------------------------------

private const val COLS = 68
private const val ROWS = 150

/** Deterministic per-cell pseudo-noise. Same value on a phone and on a JVM, no RNG state. */
private fun hash(c: Int, r: Int, seed: Int): Int {
    var h = c * 374761393 + r * 668265263 + seed * 1274126177
    h = (h xor (h ushr 13)) * 1274126177
    return (h xor (h ushr 16)) and 0xFF
}

private fun blank(): Luma = Luma.flat(COLS, ROWS, 235)

/** A text-like patch: dark glyph cells with light gaps, so a change flips ~3/4 of them. */
private fun Luma.paint(c0: Int, r0: Int, c1: Int, r1: Int, seed: Int, dark: Int = 60): Luma {
    val s = samples.copyOf()
    for (r in r0 until r1) for (c in c0 until c1) {
        s[r * columns + c] = (if (hash(c, r, seed) % 3 != 0) dark else 235).toByte()
    }
    return Luma(columns, rows, s)
}

/** A solid block of one luminance — the whole-screen change a page transition makes. */
private fun Luma.fill(c0: Int, r0: Int, c1: Int, r1: Int, luma: Int): Luma {
    val s = samples.copyOf()
    for (r in r0 until r1) for (c in c0 until c1) s[r * columns + c] = luma.toByte()
    return Luma(columns, rows, s)
}

/** A block of uncorrelated noise: what a video frame looks like to the profile search. */
private fun Luma.noisy(c0: Int, r0: Int, c1: Int, r1: Int, seed: Int): Luma {
    val s = samples.copyOf()
    for (r in r0 until r1) for (c in c0 until c1) s[r * columns + c] = hash(c, r, seed).toByte()
    return Luma(columns, rows, s)
}

/** The same screen with its content displaced by (dy, dx) cells: positive is down/right. */
private fun Luma.moved(dy: Int, dx: Int): Luma {
    val s = ByteArray(samples.size) { 235.toByte() }
    for (r in 0 until rows) {
        val sr = r - dy
        if (sr < 0 || sr >= rows) continue
        for (c in 0 until columns) {
            val sc = c - dx
            if (sc < 0 || sc >= columns) continue
            s[r * columns + c] = samples[sr * columns + sc]
        }
    }
    return Luma(columns, rows, s)
}

/**
 * A screen with an irregular signature on both axes — each row has its own mean, each
 * column its own — so a displacement has exactly one correct answer and no aliasing.
 * [dy]/[dx] say where the content has moved to.
 */
private fun field(dy: Int = 0, dx: Int = 0): Luma {
    val s = ByteArray(COLS * ROWS)
    for (r in 0 until ROWS) for (c in 0 until COLS) {
        val sr = r - dy
        val sc = c - dx
        val v = if (sr in 0 until ROWS && sc in 0 until COLS) {
            150 + (sr * 7919) % 61 + (sc * 104729) % 41
        } else 235
        s[r * COLS + c] = v.toByte()
    }
    return Luma(COLS, ROWS, s)
}

/** A page with a paragraph in the middle and blank margins, displaced by [dy] cells. */
private fun page(dy: Int = 0): Luma = blank().paint(4, 20, 48, 100, seed = 7).moved(dy, 0)

/** A vertical ramp: locally correlated, so an out-of-range shift still has a best answer. */
private fun ramp(dy: Int = 0): Luma {
    val s = ByteArray(COLS * ROWS)
    for (r in 0 until ROWS) for (c in 0 until COLS) {
        s[r * COLS + c] = (if (r - dy in 0 until ROWS) 40 + (r - dy) else 235).toByte()
    }
    return Luma(COLS, ROWS, s)
}

private fun kinds(actions: List<Action>): String =
    actions.joinToString(",") { it::class.simpleName ?: "?" }

private fun readIds(actions: List<Action>): List<Long> =
    actions.filterIsInstance<Action.Read>().map { it.zone.id }

private fun hideIds(actions: List<Action>): List<Long> =
    actions.filterIsInstance<Action.Hide>().map { it.zone.id }

/** 100_000 rather than 0, so `now - lastReadAt` never trips over a zero sentinel. */
private const val T0 = 100_000L

fun main() {
    // ---- technique 1: a label's box comes from the OCR box, never from the string ----
    val one = listOf(RectF(0f, 0f, 40f, 40f))
    check("charSize is the box size", near(LabelGeometry.charSize(one), 40f), LabelGeometry.charSize(one).toString())

    // A reading that sees one box a pixel larger, or one character more, must not
    // resize every label on screen.
    val jittered = listOf(RectF(0f, 0f, 40f, 40f), RectF(50f, 0f, 91f, 41f), RectF(0f, 50f, 40f, 90f))
    check("charSize survives a pixel of box jitter", near(LabelGeometry.charSize(jittered), 40f),
        LabelGeometry.charSize(jittered).toString())
    val moreChars = (0 until 7).map { RectF(it * 41f, 0f, it * 41f + 40f, 40f) }
    check("charSize survives an extra character", near(LabelGeometry.charSize(one), LabelGeometry.charSize(moreChars)),
        LabelGeometry.charSize(one).toString() + " vs " + LabelGeometry.charSize(moreChars))

    // The same box, whatever the pinyin inside it, gives the same pill in the same place.
    val boxA = RectF(100f, 200f, 140f, 240f)
    val p1 = LabelGeometry.pinyinRect(boxA, 40f, 14.4f)
    val p2 = LabelGeometry.pinyinRect(boxA, 40f, 14.4f)
    check("pinyin pill is a function of the box", p1.left == p2.left && p1.top == p2.top && p1.right == p2.right,
        p1.toString())
    check("pinyin pill stays above its box", p1.bottom <= boxA.top + 0.1f * 40f + 0.01f && p1.bottom > boxA.top - 1f,
        p1.toString())
    check("pinyin pill is fixed-width, room for a syllable", near(p1.width(), 14.4f * LabelGeometry.SYLLABLE_EMS),
        p1.width().toString())
    check("pinyin pill is called twice the same distance from the box edge",
        near(p1.left - boxA.centerX(), -(p1.right - boxA.centerX())))

    // Large characters, with the font at its cap: the pill follows the text, not the
    // character, so it doesn't black out the line above. Tiny ones keep the old limits.
    val big = RectF(100f, 600f, 300f, 800f)
    val pBig = LabelGeometry.pinyinRect(big, 200f, 60f)
    check("pinyin pill is one line tall over large text", pBig.height() <= 60f * 1.3f, pBig.height().toString())
    check("pinyin pill leaves the line above readable", pBig.top > big.top - 200f * 0.35f, pBig.toString())
    check("pinyin pill still has room for zhuang", pBig.width() >= 60f * 3.6f, pBig.width().toString())
    val pTiny = LabelGeometry.pinyinRect(RectF(0f, 50f, 12f, 62f), 12f, 21f)
    check("pinyin pill over tiny text stays near its character",
        near(pTiny.width(), 12f * LabelGeometry.PINYIN_WIDEN) && near(pTiny.height(), 12f * LabelGeometry.PINYIN_HEIGHT),
        pTiny.toString())
    val gBig = LabelGeometry.glossRect(big, 200f, 48f, 1, false)
    check("gloss pill is one line tall over large text", gBig.height() <= 48f * 1.3f, gBig.height().toString())

    // Gloss pills likewise, one and two lines, horizontal and vertical.
    val g1 = LabelGeometry.glossRect(boxA, 40f, 11.2f, 1, false)
    val g2 = LabelGeometry.glossRect(boxA, 40f, 11.2f, 2, false)
    check("gloss pill is a function of the box", g1.left == LabelGeometry.glossRect(boxA, 40f, 11.2f, 1, false).left)
    check("two-line gloss is twice as tall", near(g2.height(), 2f * g1.height()), g1.height().toString() + "/" + g2.height())
    check("gloss sits under its word", g1.top >= boxA.bottom - 2.1f, g1.toString())
    val gv = LabelGeometry.glossRect(boxA, 40f, 11.2f, 2, true)
    check("vertical gloss turns beside the column", gv.width() < gv.height() && gv.right <= boxA.right + 0.01f,
        gv.toString())

    // Translation pills follow the same rule: a fixed container from the sentence
    // box, one or two lines, sitting above it like a caption over the text.
    val sentence = RectF(100f, 200f, 500f, 240f)
    val t1 = LabelGeometry.translationRect(sentence, 40f, 11.2f, 1)
    val t2 = LabelGeometry.translationRect(sentence, 40f, 11.2f, 2)
    check("translation pill is a function of the box",
        t1.left == LabelGeometry.translationRect(sentence, 40f, 11.2f, 1).left)
    check("translation pill spans its sentence", near(t1.width(), 400f), t1.width().toString())
    check("translation pill sits above its sentence",
        t1.bottom <= sentence.top + 0.1f * 40f + 0.01f && t1.bottom > sentence.top - 1f, t1.toString())
    check("two-line translation is twice as tall", near(t2.height(), 2f * t1.height()),
        t1.height().toString() + "/" + t2.height().toString())
    check("translation pill is centred on its sentence",
        near(t1.left - sentence.centerX(), -(t1.right - sentence.centerX())))
    val tSmall = LabelGeometry.translationRect(RectF(0f, 50f, 30f, 70f), 20f, 8f, 1)
    check("a short sentence still gets a readable pill",
        near(tSmall.width(), 20f * LabelGeometry.TRANSLATION_WIDEN), tSmall.width().toString())

    // The autosize range is bounded on both ends: never bigger than the base, never
    // vanishing, so a longer string cannot grow its pill.
    val steps = LabelGeometry.FONT_STEPS
    check("autosize starts at the base size", steps.first() == 1f)
    check("autosize has a floor", steps.last() >= 0.4f && steps.last() < steps.first(), steps.last().toString())
    check("autosize steps only shrink", steps.toList().zipWithNext().all { (a, b) -> b < a })
    check("fits rejects a too-wide text", !LabelGeometry.fits(10f, 5f, 9f, 20f))
    check("fits accepts an exact fit", LabelGeometry.fits(10f, 20f, 10f, 20f))

    // ---- technique 2: language and direction are pinned once per selection ----
    val pin = SourcePin()
    check("a selection starts unpinned", !pin.isPinned)
    check("first reading pins", pin.pin("你好世界", listOf(false)))
    check("Chinese is pinned as Han", pin.script == SourceScript.HAN && pin.translates)
    check("a later Latin-looking reading cannot flip the pin", !pin.pin("12345", listOf(false)) && pin.script == SourceScript.HAN)
    check("a later horizontal-looking reading cannot flip the direction",
        !pin.pin("abcd", listOf(false, false, false)) && !pin.vertical)
    pin.clear()
    check("clear allows a new selection to pin", pin.pin("hello there", listOf(false)))
    check("English is pinned as not-Chinese", pin.script == SourceScript.OTHER && !pin.translates)
    pin.clear()
    check("columns are recognised", pin.pin("天地玄黄", listOf<Boolean?>(true, true, null)) && pin.vertical)
    check("punctuation does not defeat detection", SourcePin.hanShare("你好，世界") >= SourcePin.HAN_FLOOR,
        SourcePin.hanShare("你好，世界").toString())
    check("digits mixed in do not defeat detection", SourcePin.hanShare("第2章 你好") >= SourcePin.HAN_FLOOR,
        SourcePin.hanShare("第2章 你好").toString())
    check("Latin text has no Han", SourcePin.hanShare("hello world") == 0f)

    // ---- technique 4: translation memory ----
    val memory = TranslationMemory(capacity = 2)
    check("nothing remembered at first", memory.get("甲") == null)
    memory.put("甲", "first")
    check("a line is remembered", memory.get("甲") == "first")
    memory.put("乙", "second")
    check("A -> B -> A hits", memory.get("甲") == "first" && memory.get("乙") == "second")
    memory.get("甲")                       // 甲 is now the most recently used
    memory.put("丙", "third")              // capacity 2: the least recently used goes
    check("least recently used is evicted", memory.get("乙") == null, memory.get("乙").toString())
    check("the line used since is kept", memory.get("甲") == "first" && memory.get("丙") == "third")
    memory.put("", "empty source")
    memory.put("丁", "")
    check("blank pairs are not stored", memory.get("").toString() == "null" && memory.size() == 2, memory.size().toString())

    // ---- existing stabiliser behaviour still holds ----
    val stabilizer = AnnotationStabilizer()
    val held = word("你好", 0f, 0f, 30f)
    val shown = stabilizer.accept(listOf(held))
    check("a reading is shown", shown.size == 1 && shown[0].text == "你好")
    check("the same reading returns the same list instance", stabilizer.accept(listOf(held)) === shown)
    check("a blank reading changes nothing", stabilizer.accept(emptyList()) === shown)

    val moved = word("你好", 4f, 0f, 30f)
    val eased = stabilizer.accept(listOf(moved))
    check("a moved box is eased, not snapped", eased !== shown && near(eased[0].chars[0].box.left, 4f * 0.35f, 0.5f),
        eased[0].chars[0].box.left.toString())

    // A later reading that splits words differently pairs 天气 with the 气 it replaces.
    // Each label must land on its own character, not partway from the old word's first.
    val regrouped = AnnotationStabilizer()
    regrouped.accept(listOf(word("气", 60f, 0f, 60f)))
    val settled = regrouped.accept(listOf(word("天气", 0f, 0f, 60f)), final = true)
    check("a regrouped word lands on its own characters",
        settled.size == 1 && near(settled[0].chars[0].box.left, 0f) && near(settled[0].chars[1].box.left, 60f),
        settled.flatMap { it.chars }.map { it.box.left }.toString())

    val far = word("再见", 500f, 500f, 30f)
    stabilizer.accept(listOf(far))
    stabilizer.accept(listOf(far))
    val afterThird = stabilizer.accept(listOf(far))
    check("a word gone for three readings is dropped", afterThird.none { it.text == "你好" },
        afterThird.map { it.text }.toString())
    check("the newest word survives", afterThird.any { it.text == "再见" })

    // =====================================================================
    // floating/Zones.kt — §4.2 hot grid, §4.4 rects, §4.5 per-zone state
    // machine, §4.7 scroll motion. Pure Kotlin: `now` is a parameter and the
    // only input is a luminance lattice, so all of it is checkable here.
    // =====================================================================

    // ---- §4.2: hysteresis, so a slow fade cannot shred a zone ----
    val flat = blank()
    check("a change under HOT_ON makes no hot cell",
        Zones.hotGrid(flat, flat.fill(10, 10, 20, 16, 225)).count == 0,
        Zones.hotGrid(flat, flat.fill(10, 10, 20, 16, 225)).count.toString())
    val hotA = flat.fill(10, 10, 20, 16, 200)          // |Δ| = 35, over HOT_ON
    val hotB = flat.fill(10, 10, 20, 16, 220)          // |Δ| = 15, under HOT_ON but over HOT_OFF
    check("a glyph-sized swap is hot", Zones.hotGrid(flat, hotA).count > 0)
    check("a cell already hot stays hot down to HOT_OFF",
        Zones.hotGrid(hotA, hotB, null as BooleanArray?, Zones.hotGrid(flat, hotA).cells).count > 0)
    check("... and the same change from cold is not hot",
        Zones.hotGrid(hotA, hotB, null as BooleanArray?, null).count == 0)

    // ---- §4.4 step 3: a caret is decoration, not a zone ----
    // 2 px wide, 20 px tall on screen = one lattice column, two rows: the case that used
    // to blank the whole overlay twice a second.
    val caret = flat.fill(30, 40, 31, 42, 60)
    check("caret-sized change -> no rect", Zones.rects(Zones.hotGrid(flat, caret)).isEmpty(),
        Zones.rects(Zones.hotGrid(flat, caret)).toString())
    check("... and it is filtered on both counts",
        Zones.filter(Zones.connected(Zones.hotGrid(flat, caret))).isEmpty())

    // ---- §4.4 steps 1/4: two stacked lines are one zone ----
    val stacked = flat.paint(10, 40, 30, 42, 1).paint(10, 44, 30, 46, 2)
    val stackedRects = Zones.rects(Zones.hotGrid(flat, stacked))
    check("two stacked changed lines -> one rect", stackedRects.size == 1, stackedRects.toString())
    check("... and that rect covers both lines",
        stackedRects.size == 1 && stackedRects[0].top <= 640f && stackedRects[0].bottom >= 736f,
        stackedRects.toString())

    // ---- §4.4: two components far apart stay two zones ----
    val apart = flat.paint(10, 40, 30, 42, 1).paint(10, 100, 30, 102, 2)
    val apartRects = Zones.rects(Zones.hotGrid(flat, apart))
    check("two far-apart components -> two rects", apartRects.size == 2, apartRects.toString())

    // ---- §4.4 step 4: merge, and why it is not "merge on proximity" ----
    check("two lines 20 px apart merge", Zones.mayMerge(RectF(0f, 0f, 100f, 20f), RectF(0f, 40f, 100f, 60f)))
    check("a spinner beside a paragraph does not",
        !Zones.mayMerge(RectF(0f, 0f, 400f, 40f), RectF(380f, 40f, 480f, 140f)))
    check("a line split by a space merges",
        Zones.mayMerge(RectF(0f, 0f, 100f, 20f), RectF(104f, 0f, 200f, 20f)))

    // ---- §4.4 step 5: outward snap to whole text blocks, on the 16 px grid ----
    val block = RectF(180f, 600f, 900f, 720f)
    val halfWord = RectF(192f, 640f, 272f, 688f)
    val snapped = Zones.snapToBlocks(halfWord, listOf(block), listOf(0f))
    check("a rect touching a block is grown to the whole block",
        snapped.left == 176f && snapped.top == 592f && snapped.right == 912f && snapped.bottom == 720f,
        snapped.toString())
    check("... snapped outward to the 16 px grid",
        (snapped.left % 16f == 0f) && (snapped.top % 16f == 0f) &&
            (snapped.right % 16f == 0f) && (snapped.bottom % 16f == 0f), snapped.toString())
    check("... and snapping is idempotent",
        Zones.snapToBlocks(snapped, listOf(block), listOf(0f)).toString() == snapped.toString())
    check("a rect nowhere near a block is left alone",
        Zones.snapToBlocks(RectF(192f, 100f, 272f, 148f), listOf(block), listOf(0f)).top == 96f,
        Zones.snapToBlocks(RectF(192f, 100f, 272f, 148f), listOf(block), listOf(0f)).toString())
    check("the pad is what decides whether a block is caught",
        Zones.snapToBlocks(RectF(192f, 100f, 272f, 148f), listOf(RectF(180f, 160f, 900f, 280f)), listOf(64f)).top == 96f)
    check("more than MAX_ZONES rects are merged down to MAX_ZONES",
        Zones.cap((0 until 12).map { RectF(it * 100f, 0f, it * 100f + 40f, 40f) }).size == Zones.MAX_ZONES)

    // ---- §4.6: one zone per paragraph, not one per block ----
    val paraBlocks = listOf(
        RectF(80f, 600f, 960f, 640f),
        RectF(80f, 650f, 960f, 690f),
        RectF(80f, 700f, 960f, 740f),
        RectF(80f, 1200f, 500f, 1240f),
    )
    val paraRects = Zones.bootstrap(paraBlocks, listOf(40f, 40f, 40f, 40f))
    check("bootstrap: three stacked lines are one zone, a distant block another",
        paraRects.size == 2, paraRects.toString())

    // ---- §4.3: the navigation share ----
    check("a 47 % change is navigation",
        Zones.isNavigation(Zones.hotGrid(blank(), blank().fill(0, 0, COLS, 70, 40))))
    check("a 20 % change is not",
        !Zones.isNavigation(Zones.hotGrid(blank(), blank().fill(0, 0, COLS, 30, 40))))

    // ---------------------------------------------------------------------
    // §4.5: the per-zone state machine. Every clock below is explicit.
    // ---------------------------------------------------------------------
    val para = RectF(80f, 600f, 960f, 720f)

    // ---- a still screen produces nothing at all ----
    val still = ZoneTracker()
    check("the first frame is only a reference", still.observe(1, flat, T0).isEmpty())
    still.bootstrap(listOf(para), listOf(48f), 1, T0)
    check("bootstrap makes one zone", still.zones.size == 1, still.zones.toString())
    check("a static screen -> nothing", still.observe(2, flat, T0 + 80).isEmpty())
    check("... and nothing on the age tick either", still.age(T0 + 160).isEmpty())
    check("... and still nothing a second later",
        still.observe(3, flat, T0 + 1000).isEmpty() && still.age(T0 + 1100).isEmpty())

    // ---- a caret never produces an action ----
    val caretTracker = ZoneTracker()
    caretTracker.observe(1, flat, T0)
    caretTracker.observe(2, flat.fill(30, 40, 31, 42, 60), T0 + 80)
    val caretActions = caretTracker.observe(3, flat, T0 + 160) + caretTracker.age(T0 + 240)
    check("a caret never produces an action", caretActions.isEmpty(), kinds(caretActions))
    check("... and never a zone", caretTracker.zones.isEmpty())

    // ---- a text change is read, but only after SETTLE_MS ----
    val reading = ZoneTracker()
    reading.observe(1, flat, T0)
    reading.bootstrap(listOf(para), listOf(48f), 1, T0)
    val zone = reading.zones.single()
    val changedText = flat.paint(10, 40, 55, 46, seed = 9)
    check("a changed zone is not read while it is moving",
        reading.observe(2, changedText, T0 + 200).isEmpty())
    check("... it is marked moving", zone.moving)
    check("... not even one tick into the settle", reading.age(T0 + 280).isEmpty())
    check("... not at SETTLE_MS - 1 ms", reading.age(T0 + 449).isEmpty())
    val afterSettle = reading.age(T0 + 450)
    check("a text change -> Read only after SETTLE_MS", readIds(afterSettle) == listOf(zone.id), kinds(afterSettle))

    // ---- three fruitless reads send the zone quiet, and it still comes back ----
    reading.read(zone.id, changed = false, seq = 2, now = T0 + 450)
    check("a read that changed nothing is fruitless", zone.fruitless == 1 && zone.quietUntil == 0L,
        "fruitless=${zone.fruitless} quiet=${zone.quietUntil}")
    reading.read(zone.id, changed = false, seq = 2, now = T0 + 850)
    reading.read(zone.id, changed = false, seq = 2, now = T0 + 1250)
    check("three fruitless reads go quiet for QUIET_BASE_MS",
        zone.fruitless == 3 && zone.quietUntil == T0 + 1250 + Zones.QUIET_BASE_MS,
        "fruitless=${zone.fruitless} quiet=${zone.quietUntil}")
    check("... and the zone is not blanked", !zone.hidden)
    val changedAgain = flat.paint(10, 40, 55, 46, seed = 11)
    check("a moved quiet zone is not read on the spot",
        reading.observe(3, changedAgain, T0 + 1300).isEmpty())
    check("... not once it settles either", reading.age(T0 + 1550).isEmpty())
    val probed = reading.age(T0 + 2750)
    check("a quiet zone is probed when its quiet period ends",
        readIds(probed) == listOf(zone.id), kinds(probed))

    // ---- a read that changes something clears the quiet counter ----
    reading.read(zone.id, changed = true, seq = 3, now = T0 + 2760)
    check("a changed read resets fruitless and quiet",
        zone.fruitless == 0 && zone.quietUntil == 0L && !zone.hidden)

    // ---- §4.3: navigation resets once, then silence until the screen is still ----
    val navT = ZoneTracker()
    val start = blank()
    navT.observe(1, start, T0)
    navT.bootstrap(listOf(para), listOf(48f), 1, T0)
    val navFrame = start.fill(0, 0, COLS, 70, 40)
    val navActions = navT.observe(2, navFrame, T0 + 80)
    check("a >35 % change -> Reset", navActions.size == 1 && navActions[0] is Action.Reset, kinds(navActions))
    check("... and the zones are dropped", navT.zones.isEmpty())
    val animating = navFrame.fill(0, 70, COLS, 140, 60)
    check("the page still animating emits nothing", navT.observe(3, animating, T0 + 160).isEmpty())
    check("... a still frame emits nothing yet", navT.observe(4, animating, T0 + 240).isEmpty())
    check("... and SETTLE_MS of stillness asks for the full-screen read",
        navT.age(T0 + 489).isEmpty())
    val rebuilt = navT.age(T0 + 490)
    check("... which is a Reset(rebuild)",
        rebuilt.size == 1 && (rebuilt[0] as? Action.Reset)?.rebuild == true, kinds(rebuilt))

    // ---- a spinner hides after MOTION_MS and is never read ----
    // The spinner sits inside a bootstrapped paragraph, so it snaps to that block and
    // does not become a zone of its own: its hot share stays far under HIDE_SHARE and
    // MOTION_MS is what hides the zone.
    val spinner = ZoneTracker()
    val article = blank().paint(8, 30, 60, 60, seed = 4)
    spinner.observe(1, article, T0)
    spinner.bootstrap(listOf(RectF(128f, 480f, 960f, 960f)), listOf(48f), 1, T0)
    val articleZone = spinner.zones.single()
    val spinnerActions = ArrayList<Action>()
    var spinSeq = 1L
    val hidesAt = ArrayList<Long>()
    for (k in 1..7) {
        spinSeq++
        val acts = spinner.observe(spinSeq, article.paint(33, 40, 37, 43, seed = 100 + k), T0 + k * 80L)
        spinnerActions += acts
        if (hideIds(acts).contains(articleZone.id)) hidesAt.add(k * 80L)
    }
    check("a spinner is still shown at 400 ms (MOTION_MS is 400)",
        hidesAt.isEmpty() || hidesAt.first() > 400L, "hides at $hidesAt")
    check("a spinner hides after MOTION_MS",
        hidesAt.isNotEmpty() && hidesAt.first() <= 480L, "hides at $hidesAt")
    check("... and is never read", spinnerActions.none { it is Action.Read }, kinds(spinnerActions))
    check("... and does not become a second zone", spinner.zones.size == 1, spinner.zones.toString())

    // A spinner with no text block to belong to is its own zone, hidden on its hot share
    // after two consecutive frames — §9's other spinner case.
    val lonely = ZoneTracker()
    lonely.observe(1, blank(), T0)
    lonely.observe(2, blank().fill(30, 60, 38, 68, 40), T0 + 80)
    val lonelyHide = lonely.observe(3, blank().fill(30, 60, 34, 68, 40), T0 + 160)
    check("a spinner with no block becomes a zone and hides on its hot share",
        lonelyHide.any { it is Action.Hide }, kinds(lonelyHide))
    check("... and is not read", lonelyHide.none { it is Action.Read })

    // ---------------------------------------------------------------------
    // §4.7: the motion vector
    // ---------------------------------------------------------------------
    fun motionOf(before: Luma, after: Luma) =
        Zones.estimate(Zones.profiles(before, null), Zones.profiles(after, null))

    val shift3 = motionOf(field(0), field(3))
    check("a 3-cell vertical shift is vertical", shift3.verdict == Zones.Motion.VERTICAL, shift3.toString())
    check("... with the right sign: the content moved down", shift3.dy == 3, shift3.toString())
    check("... so 48 px of content went by", shift3.dy * Zones.CELL == 48)
    check("... and it is not a fling", !shift3.fling)

    val wander = motionOf(field(0), field(1, 2))
    check("a 20 px horizontal wander is not vertical",
        wander.verdict != Zones.Motion.VERTICAL, wander.toString())
    check("... it reads as horizontal", wander.verdict == Zones.Motion.HORIZONTAL, wander.toString())
    check("a small sideways move is horizontal too",
        motionOf(field(0), field(0, 1)).verdict == Zones.Motion.HORIZONTAL)

    val video = motionOf(blank().noisy(0, 0, COLS, ROWS, seed = 1), blank().noisy(0, 0, COLS, ROWS, seed = 2))
    check("a video-like frame fails MATCH_GAIN: no verdict", video.verdict == Zones.Motion.NONE, video.toString())

    val fling = motionOf(ramp(0), ramp(8))
    check("a shift at the search boundary is a fling",
        fling.verdict == Zones.Motion.VERTICAL && fling.fling, fling.toString())
    check("... reported at the boundary, not the true 8", fling.dy == Zones.SEARCH_Y, fling.toString())

    // ---- §4.7 as a gate: scroll mode hides what moves and reads nothing ----
    // A page of text in the middle of the screen, so a 3-cell scroll is hot inside the
    // paragraph but nowhere near NAV_SHARE over the whole screen.
    val scroller = ZoneTracker()
    scroller.observe(1, page(0), T0)
    scroller.bootstrap(listOf(RectF(64f, 320f, 768f, 1600f)), listOf(48f), 1, T0)
    val scrollZone = scroller.zones.single()
    check("one vertical frame is not yet a scroll",
        run {
            scroller.observe(2, page(3), T0 + 80)
            !scroller.scrolling
        })
    val entered = scroller.observe(3, page(6), T0 + 160)
    check("two same-signed vertical frames enter scroll mode", scroller.scrolling)
    check("... with a hot share a single zone could hide on, but only after 400 ms",
        scrollZone.share < Zones.HIDE_SHARE, "share=${scrollZone.share}")
    check("entering scroll mode hides the moving zone at once",
        hideIds(entered).contains(scrollZone.id), kinds(entered))
    check("... once, never twice", hideIds(entered).count { it == scrollZone.id } == 1, kinds(entered))
    check("while scrolling nothing is read", scroller.observe(4, page(6), T0 + 240).isEmpty())
    val resumed = scroller.age(T0 + 460)
    check("scroll mode ends after SETTLE_MS and the zone is read",
        readIds(resumed) == listOf(scrollZone.id), kinds(resumed))
    check("... and scroll mode is gone", !scroller.scrolling)

    // ---- a fling clears instead of tracking ----
    val flingTracker = ZoneTracker()
    flingTracker.observe(1, ramp(0), T0)
    val flingHot = Zones.hotGrid(ramp(0), ramp(8))
    check("a smooth 96 px shift is nowhere near a navigation",
        !Zones.isNavigation(flingHot), Zones.navigationShare(flingHot).toString())
    val flingActions = flingTracker.observe(2, ramp(8), T0 + 80)
    check("a fling -> Reset, never a track",
        flingActions.size == 1 && flingActions[0] is Action.Reset, kinds(flingActions))

    liveChecks(::check)

    println()
    println(if (failures == 0) "ALL $checks CHECKS PASSED" else "$failures of $checks CHECKS FAILED")
    if (failures != 0) kotlin.system.exitProcess(1)
}
