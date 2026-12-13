import android.graphics.RectF
import com.pinyinpeek.floating.LiveAreas
import com.pinyinpeek.floating.Luma
import com.pinyinpeek.floating.Picture
import com.pinyinpeek.floating.Zones

/**
 * Live labelling against a pretend phone: a page that can change, a capture that shows our
 * own labels over it a little late, and a reader that takes as long as the real one.
 */
private const val W = 72
private const val H = 160
private const val CELL = Zones.CELL

/** Text at cells ([c], [r]), [w] by [h]. */
private data class Text(val says: String, val c: Int, val r: Int, val w: Int = 24, val h: Int = 3, val dy: Int = 0, val fixed: Boolean = false) {
    val box get() = RectF((c * CELL).toFloat(), (r * CELL).toFloat(), ((c + w) * CELL - 1).toFloat(), ((r + h) * CELL - 1).toFloat()).apply { offset(0f, dy.toFloat()) }
}

private class Screen(var texts: List<Text>) {
    /** Something that isn't text: a cell's brightness, given the time and what was there. */
    var extra: (Int, Int, Long, Int) -> Int = { _, _, _, v -> v }
    var scroll = 0
    /** A scroll in pixels, under bars that stay: [bar] rows at the top and bottom. */
    var scrollPx = 0; var bar = 0
    /** The whole picture a few pixels over, as an OLED panel is spared. */
    var slideX = 0; var slideY = 0

    fun visible() = texts.map { it.copy(r = it.r - scroll) }.filter { scrollPx != 0 || bar != 0 || it.r >= 0 && it.r + it.h <= H }
        .map { if (it.fixed) it else it.copy(dy = -scrollPx) }
        .filter { it.fixed || it.box.top >= bar * CELL && it.box.bottom <= (H - bar) * CELL }

    /** One pixel. Strokes are 5 pixels wide, so a slide changes many of them. */
    fun at(px: Int, py: Int, now: Long, shown: List<Text>): Int {
        val x = px - slideX
        val inside = py >= bar * CELL && py < (H - bar) * CELL
        val y = py - slideY + if (inside) scrollPx else 0
        val c = Math.floorDiv(x, CELL); val r = Math.floorDiv(y, CELL)
        var v = 235
        for (t in if (scrollPx == 0 && bar == 0) shown else texts) if ((bar == 0 || t.fixed != inside) && c >= t.c && c < t.c + t.w && r >= t.r && r < t.r + t.h)
            v = if (noise((x - t.c * CELL) / 5, (y - t.r * CELL) / 5, t.says.hashCode()) % 2 == 0) 40 else 235
        return extra(c, r, now, v)
    }
}

private fun noise(a: Int, b: Int, c: Int): Int {
    var h = a * 374761393 + b * 668265263 + c * 1274126177
    h = (h xor (h ushr 13)) * 1274126177
    return (h xor (h ushr 16)) and 0xFF
}

/** [solid] labels cover their text, as English does; pinyin leaves it in view. */
private class Phone(val screen: Screen, val solid: Boolean = true) {
    val live = LiveAreas<Text>(::look)
    var now = 100_000L
    var own = listOf(RectF(1060f, 1000f, 1140f, 1080f))
    /** When each label went up or down, newest last, as the capture sees it 80 ms later. */
    private val drawn = ArrayDeque<Pair<Long, List<RectF>>>()
    private var pending: Triple<LiveAreas.Read, List<LiveAreas.Found<Text>>, Long>? = null

    var reads = 0; var pages = 0
    /** For every text: how often its labels went up and down. */
    val ups = HashMap<String, Int>(); val downs = HashMap<String, Int>()
    /** A read that saw our own labels on what it was reading. */
    var spoiled = 0
    private var showing = emptySet<String>()

    private fun labels(at: Long) = drawn.lastOrNull { it.first + 80 <= at }?.second ?: emptyList()

    private fun pixel(x: Int, y: Int, labels: List<RectF>, shown: List<Text>): Int {
        val v = screen.at(x, y, now, shown)
        val l = labels.firstOrNull { it.contains(x.toFloat(), y.toFloat()) } ?: return v
        if (!solid && RectF(l).apply { inset(30f, 30f) }.contains(x.toFloat(), y.toFloat())) return v
        return (v * 0.2f + (if (noise(x / 5, y / 5, 5) % 2 == 0) 20 else 200) * 0.8f).toInt()
    }

    fun capture(): Luma {
        val l = labels(now); val t = screen.visible()
        return Luma(W, H, ByteArray(W * H) { pixel(it % W * CELL, it / W * CELL, l, t).toByte() })
    }

    private fun look(r: RectF): Picture {
        val x0 = r.left.toInt().coerceAtLeast(0); val y0 = r.top.toInt().coerceAtLeast(0)
        val w = r.right.toInt().coerceAtMost(W * CELL) - x0; val h = r.bottom.toInt().coerceAtMost(H * CELL) - y0
        val l = labels(now); val t = screen.visible()
        // In colour, as the phone gives them.
        val out = ByteArray(w * h * 4)
        for (i in 0 until w * h) out.fill(pixel(x0 + i % w, y0 + i / w, l, t).toByte(), i * 4, i * 4 + 4)
        return Picture(x0, y0, w, h, out, colour = true)
    }

    fun run(ms: Long, each: (Long) -> Unit = {}) {
        val end = now + ms; val start = now
        while (now < end) {
            each(now - start)
            pending?.let { (read, found, at) -> if (now >= at) { pending = null; live.deliver(read, found, now); sync() } }
            val luma = capture()
            live.step(luma, own, now)?.let { read ->
                reads++
                if (read.page) pages++
                live.began(read, luma, look(read.crop))
                val seen = screen.visible().filter { read.wants(it.box) }
                if (labels(now).any { l -> seen.any { Zones.intersects(RectF(it.box), RectF(l).apply { inset(30f, 30f) }) } }) spoiled++
                pending = Triple(read, seen.map { LiveAreas.Found(it.says, it.box, RectF(it.box).apply { inset(-40f, -40f) }, it) }, now + 250)
            }
            sync()
            now += 50
        }
    }

    private fun sync() {
        val next = live.shown.map { it.value.says }.toSet()
        (next - showing).forEach { ups.merge(it, 1, Int::plus) }; (showing - next).forEach { downs.merge(it, 1, Int::plus) }
        if (next != showing || drawn.isEmpty()) drawn.addLast(now to live.shown.map { RectF(it.box).apply { inset(-30f, -30f) } })
        showing = next
    }

    /** Whether exactly what is on the screen is labelled, in its place. */
    fun right() = live.shown.map { it.value.says to it.box.top }.toSet() == screen.visible().map { it.says to it.box.top }.toSet()
    fun says() = live.shown.map { it.value.says }.sorted().toString()
    fun forget() { reads = 0; pages = 0; ups.clear(); downs.clear() }
}

private val GRID = (0 until 5).flatMap { r -> listOf(Text("左$r 商品名称", 4, 10 + r * 28), Text("右$r 商品名称", 40, 10 + r * 28)) }

fun liveChecks(check: (String, Boolean, String) -> Unit) {
    // An unfolded phone full of thin strokes on a 5 px pattern, which rough samples can miss.
    fun strokes(dx: Int, dy: Int, patch: Int = 0): Picture {
        val w = 2248; val h = 2480; val out = ByteArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val u = x - dx + 100; val v = y - dy + 100
            var n = u / 5 * 73856093 xor v / 5 * 19349663; n = n xor (n ushr 13)
            val v0 = if (v / 40 % 2 == 0 && n and 3 == 0) 30 else 230
            out[y * w + x] = (if (x < 300 && y in 600..900) v0 xor patch else v0).toByte()
        }
        return Picture(0, 0, w, h, out)
    }
    val sheet = strokes(0, 0); val whole = RectF(0f, 0f, 2248f, 2480f)
    for ((dx, dy) in listOf(1 to 0, 0 to 1, -2 to 3, 4 to -4)) for (patch in listOf(0, 60)) {
        val left = Picture.unexplained(sheet, sheet, strokes(dx, dy, patch), whole)
        check("a big screen that slid by $dx, $dy" + (if (patch > 0) " beside a moving picture" else "") + " is recognised", left <= 0.03f, "$left")
    }
    val other = Picture.unexplained(sheet, sheet, strokes(0, 743), whole)
    check("a big screen that scrolled isn't taken for one that slid", other > 0.4f, "$other")
    fun patch(c0: Int, r0: Int, c1: Int, r1: Int, seed: (Long) -> Int?): (Int, Int, Long, Int) -> Int =
        { c, r, t, v -> if (c in c0 until c1 && r in r0 until r1) seed(t)?.let { noise(c, r, it) } ?: v else v }

    run {
        val p = Phone(Screen(GRID)); p.run(1500)
        check("live: a page is labelled", p.right(), p.says())
        p.forget(); p.run(20_000)
        check("live: a still page is never read again", p.reads == 0 && p.downs.isEmpty(), "${p.reads} reads, ${p.downs}")
    }
    run {
        // The complaint: one picture in a grid that never stops moving.
        val p = Phone(Screen(GRID).apply { extra = patch(6, 16, 26, 30) { (it / 100).toInt() } }); p.run(3000)
        check("live: a page with a moving picture is labelled", p.right(), p.says())
        p.forget(); p.run(30_000)
        check("live: a moving picture disturbs no labels", p.downs.isEmpty() && p.right(), "${p.downs}")
        check("live: a moving picture costs next to no reading", p.reads <= 6, "${p.reads} reads")
    }
    run {
        val p = Phone(Screen(GRID).apply { extra = patch(6, 16, 12, 20) { if (it / 600 % 2 == 0L) 3 else null } }); p.run(3000); p.forget(); p.run(30_000)
        check("live: something blinking disturbs no labels", p.downs.isEmpty() && p.right(), "${p.downs}")
        check("live: something blinking is looked at less and less", p.reads <= 10, "${p.reads} reads")
    }
    run {
        // The text itself sits on something that moves.
        val p = Phone(Screen(GRID).apply { extra = { c, r, t, v -> if (c in 4 until 28 && r in 10 until 13 && (c + t / 100) % 6 == 0L) 120 else v } })
        p.run(5000); p.forget(); p.run(30_000)
        check("live: text on a moving background blinks rarely", (p.downs["左0 商品名称"] ?: 0) <= 2, "${p.downs}")
        check("live: and only that text", p.downs.keys.all { it == "左0 商品名称" }, "${p.downs}")
    }
    run {
        val s = Screen(GRID); val p = Phone(s); p.run(1500); p.forget()
        s.texts = GRID.map { if (it.says.startsWith("右2")) it.copy(says = "换了别的字") else it }
        p.run(1500)
        check("live: changed text is read again", p.right(), p.says())
        check("live: and nothing else is touched", p.downs.keys == setOf("右2 商品名称"), "${p.downs}")
        check("live: never reads through its own labels", p.spoiled == 0, "${p.spoiled}")
    }
    run {
        val s = Screen(GRID.take(6)); val p = Phone(s); p.run(1500); p.forget()
        s.texts = GRID.take(7); p.run(1500)
        check("live: new text is labelled", p.right(), p.says())
        check("live: without disturbing the rest", p.downs.isEmpty(), "${p.downs}")
        s.texts = GRID.take(3); p.run(2500)
        check("live: labels of text that went away go too", p.right(), p.says())
    }
    for (moving in listOf(false, true)) {
        val name = if (moving) "scrolling beside a moving picture" else "scrolling"
        val s = Screen((0 until 40).map { Text("第$it 行的文字内容", 4 + it % 3 * 2, 4 + it * 8, 20 + it % 5 * 8) })
        if (moving) s.extra = patch(64, 100, 72, 110) { (it / 100).toInt() }
        val p = Phone(s); p.run(2500)
        check("live: $name, before", p.right(), p.says())
        p.run(1000) { t -> s.scroll = (t / 50 * 3).toInt() }
        check("live: $name: no labels left behind meanwhile", p.live.shown.size <= 2, p.says())
        p.run(2500)
        check("live: $name: labelled where it stopped", p.right(), "${p.live.shown.size} of ${s.visible().size}, at ${s.scroll}")
        s.scroll += 2; p.run(2500)
        check("live: $name a little", p.right(), "${p.live.shown.size} of ${s.visible().size}")
        check("live: $name: no read through its own labels", p.spoiled == 0, "${p.spoiled}")
    }
    run {
        val s = Screen(GRID); val p = Phone(s); p.run(1500)
        s.texts = GRID.map { Text("新" + it.says, it.c + 2, it.r + 5, 20) }
        s.extra = { _, _, _, v -> 255 - v }
        p.run(100); check("live: another page drops every label at once", p.live.shown.isEmpty(), p.says())
        p.run(2000); check("live: and is labelled", p.right(), p.says())
    }
    run {
        val s = Screen(GRID); val p = Phone(s); p.own = listOf(RectF(64f, 150f, 144f, 230f)); p.run(1500); p.forget()
        val before = p.live.shown.toSet()
        p.own = listOf(RectF(1000f, 2300f, 1080f, 2380f)); p.run(3000)
        check("live: dragging the button away keeps the labels", p.live.shown.toSet().containsAll(before) && p.right(), p.says())
    }
    run {
        val s = Screen(GRID); s.extra = patch(0, 0, W, H) { (it / 50).toInt() }
        val p = Phone(s); p.run(40_000)
        check("live: a full-screen video isn't read over and over", p.reads <= 10, "${p.reads} reads")
    }
    for (solid in listOf(false, true)) {
        val name = if (solid) "under solid labels" else "under pinyin"
        // Photos slide along with the text, and belong to no block.
        val s = Screen(GRID).apply { extra = { c, r, _, v -> if (c in 4 until 28 && r in 16 until 34) noise(c, r, 9) else v } }
        val p = Phone(s, solid); p.run(3000); p.forget()
        for ((x, y) in listOf(1 to 0, 1 to 1, 0 to 1, -1 to 1, -2 to 0, -2 to -2, 0 to -2, 2 to 0, 0 to 0)) { s.slideX = x; s.slideY = y; p.run(3000) }
        check("live: a screen sliding to spare its panel is never read again, $name", p.reads == 0 && p.live.shown.size == GRID.size, "${p.reads} reads, ${p.live.shown.size} shown")
        check("live: and no label so much as blinks, $name", p.downs.isEmpty(), "${p.downs}")
        s.slideX = 2; s.slideY = 1 // and text changing in the very same moment
        s.texts = GRID.map { if (it.says.startsWith("右2")) it.copy(says = "换了别的字") else it }; p.run(2000)
        check("live: text changing while it slides is noticed, $name", p.right(), p.says())
        check("live: and only that text, $name", p.downs.keys == setOf("右2 商品名称"), "${p.downs}")
        val was = s.extra; s.extra = { c, r, t, v -> if (c in 9 until 12 && r in 122 until 125) (if (v > 100) 40 else 235) else was(c, r, t, v) }
        p.forget(); p.run(1500)
        check("live: one changed character is noticed, $name", p.reads > 0, "${p.reads} reads, ${p.downs}")
        p.forget(); s.slideY = 9; p.run(2500)
        check("live: a real move is read, $name", p.reads > 0, "${p.reads} reads")
    }
    run {
        val s = Screen(GRID).apply { extra = patch(6, 16, 26, 30) { (it / 100).toInt() } }
        val p = Phone(s); p.run(3000); p.forget()
        for (i in 1..20) { s.slideX = i % 3 - 1; s.slideY = i / 3 % 3 - 1; p.run(3000) }
        check("live: sliding beside a moving picture keeps the labels", p.downs.isEmpty() && p.reads <= 12, "${p.reads} reads in 60 s, ${p.downs}")
    }
    for (solid in listOf(false, true)) {
        val name = if (solid) ", English" else ", pinyin"
        // A feed with a video that never stops, scrolling along with the posts.
        val posts = (-20 until 60).map { Text("第$it 条消息的内容", 4 + (it and 3) * 3, 12 + it * 9, 22 + (it * 7 and 15), 3) }
        fun feed() = Screen(posts).apply {
            bar = 8
            extra = { c, r, t, v -> val at = r + scrollPx / CELL; if (c in 42 until 70 && at in 60 until 130) noise(c, at, (t / 40).toInt()) else v }
        }
        run {
            val s = feed(); val p = Phone(s, solid); p.run(5000)
            check("live: a feed with a video$name", p.right(), "${p.says()} of ${s.visible().map { it.says }}")
            p.forget()
            p.run(600) { t -> s.scrollPx = (t * 7 / 10).toInt() }
            s.scrollPx = 431; val stop = p.now
            while (p.live.shown.size < 3 && p.now - stop < 3000) p.run(50)
            val kept = p.live.shown.toList()
            check("live: scrolling beside a video, labels are back soon$name", p.now - stop <= 300 && p.reads == 0, "after ${p.now - stop} ms, ${p.reads} reads")
            check("live: scrolling beside a video, each in its place$name", kept.all { a -> s.visible().any { it.says == a.value.says && it.box.top == a.box.top } }, "")
            p.run(4000)
            check("live: scrolling beside a video, the rest follows$name", p.right(), "${p.live.shown.size} of ${s.visible().size}")
        }
        // The page drifts on a little just after labels were put up, or while it was being read.
        for (late in listOf(-200L, 0L, 50L, 100L, 150L, 200L)) {
            val s = feed(); s.extra = { c, r, _, v -> val at = r + s.scrollPx / CELL; if (c in 42 until 70 && at in 20 until 130) noise(c, at, 3) else v }
            val p = Phone(s, solid)
            if (late < 0) { while (p.reads == 0) p.run(50) } else { while (p.live.shown.isEmpty()) p.run(50); p.run(late) }
            p.run(150) { t -> s.scrollPx = (t / 2).toInt() }; s.scrollPx = 77
            p.run(3000)
            check("live: drifting on $late ms after a read leaves no label behind$name", p.right(), "${p.live.shown.map { it.value.says to it.box.top }} for ${s.visible().map { it.says to it.box.top }}")
        }
    }
    for (solid in listOf(false, true)) for (way in listOf(-1, 1)) {
        val name = (if (way > 0) "up" else "down") + if (solid) ", English" else ", pinyin"
        // A long page under a title bar and over a tab bar, with a picture moving in it.
        val bars = listOf(Text("标题栏文字", 20, 2, fixed = true), Text("底部导航栏", 8, 154, fixed = true))
        val s = Screen(bars + (-20 until 60).map { Text("第$it 条消息的内容", 4 + (it and 3) * 3, 12 + it * 9, 22 + (it * 7 and 15), 3) }).apply { bar = 8 }
        s.extra = { c, r, t, v -> if (c in 60 until 70 && r in 60 until 70) noise(c, r, (t / 100).toInt()) else v }
        val p = Phone(s, solid); p.run(3000)
        check("live: before scrolling $name", p.right(), p.says())
        val before = p.live.shown.map { it.value.says }.toSet()
        p.forget()
        p.run(600) { t -> s.scrollPx = way * (t * 5 / 4).toInt() }
        s.scrollPx = way * 743; val stop = p.now
        while (p.live.shown.size < 3 && p.now - stop < 3000) p.run(50)
        val took = p.now - stop; val kept = p.live.shown.toList()
        check("live: scrolled $name, labels are back at once", took <= 200 && p.reads == 0, "after $took ms, ${p.reads} reads")
        check("live: scrolled $name, each where its text went", kept.all { a -> s.visible().any { it.says == a.value.says && it.box.top == a.box.top } }, "${kept.map { it.value.says to it.box.top }}")
        check("live: scrolled $name, nothing new was made up", kept.all { it.value.says in before }, "")
        p.run(1000)
        check("live: scrolled $name, the rest is read without the page", p.right() && p.pages == 0, "${p.live.shown.size} of ${s.visible().size}, ${p.reads} reads, ${p.pages} pages; missing ${s.visible().map { it.says } - p.live.shown.map { it.value.says }.toSet()}")
        check("live: scrolled $name, never read through labels", p.spoiled == 0, "${p.spoiled}")
        // On, before having rested, and then back.
        p.run(300) { t -> s.scrollPx = way * (743 + t.toInt()) }; p.run(100); p.run(300) { t -> s.scrollPx = way * (1043 - t.toInt() * 2) }
        s.scrollPx = way * 311; p.run(2500)
        check("live: scrolled $name, and back", p.right(), "${p.live.shown.size} of ${s.visible().size}")
    }
}
