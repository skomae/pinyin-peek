import android.graphics.RectF
import com.pinyinpeek.camera.AnnotationStabilizer
import com.pinyinpeek.camera.LabelGeometry
import com.pinyinpeek.camera.SourcePin
import com.pinyinpeek.camera.SourceScript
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
    val p1 = LabelGeometry.pinyinRect(boxA, 40f)
    val p2 = LabelGeometry.pinyinRect(boxA, 40f)
    check("pinyin pill is a function of the box", p1.left == p2.left && p1.top == p2.top && p1.right == p2.right,
        p1.toString())
    check("pinyin pill stays above its box", p1.bottom <= boxA.top + 0.1f * 40f + 0.01f && p1.bottom > boxA.top - 1f,
        p1.toString())
    check("pinyin pill is fixed-width, room for a syllable", near(p1.width(), 40f * LabelGeometry.PINYIN_WIDEN),
        p1.width().toString())
    check("pinyin pill is called twice the same distance from the box edge",
        near(p1.left - boxA.centerX(), -(p1.right - boxA.centerX())))

    // Gloss pills likewise, one and two lines, horizontal and vertical.
    val g1 = LabelGeometry.glossRect(boxA, 40f, 1, false)
    val g2 = LabelGeometry.glossRect(boxA, 40f, 2, false)
    check("gloss pill is a function of the box", g1.left == LabelGeometry.glossRect(boxA, 40f, 1, false).left)
    check("two-line gloss is twice as tall", near(g2.height(), 2f * g1.height()), g1.height().toString() + "/" + g2.height())
    check("gloss sits under its word", g1.top >= boxA.bottom - 2.1f, g1.toString())
    val gv = LabelGeometry.glossRect(boxA, 40f, 2, true)
    check("vertical gloss turns beside the column", gv.width() < gv.height() && gv.right <= boxA.right + 0.01f,
        gv.toString())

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

    val far = word("再见", 500f, 500f, 30f)
    stabilizer.accept(listOf(far))
    stabilizer.accept(listOf(far))
    val afterThird = stabilizer.accept(listOf(far))
    check("a word gone for three readings is dropped", afterThird.none { it.text == "你好" },
        afterThird.map { it.text }.toString())
    check("the newest word survives", afterThird.any { it.text == "再见" })

    println()
    println(if (failures == 0) "ALL $checks CHECKS PASSED" else "$failures of $checks CHECKS FAILED")
    if (failures != 0) kotlin.system.exitProcess(1)
}
