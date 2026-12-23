package com.pinyinpeek.ocr

import android.graphics.RectF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Menu mode's reading: the board is where the prices are, and the stall around
 * it is pruned. The same stub-RectF JVM deal as the splitter's tests.
 */
class MenuReaderTest {

    private fun cell(left: Float, top: Float, right: Float, bottom: Float) = RectF().apply {
        this.left = left; this.top = top; this.right = right; this.bottom = bottom
    }

    private fun hline(text: String, left: Float, top: Float, charW: Float = 40f, charH: Float = 44f) =
        OcrLine(text.mapIndexed { i, c -> OcrChar(c, cell(left + i * charW, top, left + (i + 1) * charW, top + charH)) })

    @Test
    fun headingTranslationIsNativeAndTrimmed() {
        assertEquals("buns & dim sum", MenuReader.headingTranslation("包点"))
        assertEquals("drinks", MenuReader.headingTranslation(" 饮品 "))
        assertNull(MenuReader.headingTranslation("糯米鸡"))
        assertNull(MenuReader.headingTranslation("纯肉包 3元"))
    }

    @Test
    fun theBoardIsKeptAndTheStallIsPruned() {
        // A sign far above the board, a heading, three price rows, a note far below.
        val out = MenuReader.read(listOf(
            hline("Street food stall", 0f, 0f),
            hline("包点", 200f, 360f),
            hline("纯肉包 3元 粉条鲜肉包 2元", 100f, 400f),
            hline("茄子青椒包 2元 白菜素包 1.5元", 100f, 444f),
            hline("糯米鸡 4元 八宝粥 3元", 100f, 488f),
            hline("谢谢光临", 0f, 1200f),
        ))
        // The heading and every item — menu rows cut at their prices — and the
        // stall around the board, pruned away.
        assertEquals(
            listOf("包点", "纯肉包 3元", "粉条鲜肉包 2元", "茄子青椒包 2元",
                "白菜素包 1.5元", "糯米鸡 4元", "八宝粥 3元"),
            out.map { it.text },
        )
    }

    @Test
    fun twoPriceLinesAreNotABoard() {
        // Fewer than three price lines: no board to prune to, nothing is dropped.
        val out = MenuReader.read(listOf(
            hline("糯米鸡 4元", 0f, 0f),
            hline("白粥 2元", 0f, 1000f),
        ))
        assertEquals(listOf("糯米鸡 4元", "白粥 2元"), out.map { it.text })
    }

    @Test
    fun aHeadingOneLineAboveTheBoardStays() {
        // The padding is one line height: a heading a line above the first price
        // row is on the board; anything further out is the stall.
        val out = MenuReader.read(listOf(
            hline("远", 0f, 0f),
            hline("包点", 0f, 360f),
            hline("纯肉包 3元 白粥 2元", 0f, 404f),
            hline("豆浆 3元 油条 2.5元", 0f, 448f),
            hline("茶叶蛋 1.5元", 0f, 492f),
        ))
        assertTrue(out.any { it.text == "包点" })
        assertTrue(out.none { it.text == "远" })
    }
}