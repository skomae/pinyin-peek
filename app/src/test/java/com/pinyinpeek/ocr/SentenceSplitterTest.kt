package com.pinyinpeek.ocr

import android.graphics.RectF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The splitter works in fields and strings only — never a RectF method — so these
 * run on the JVM against the stub android.jar, whose RectF fields are real and
 * whose methods are not.
 */
class SentenceSplitterTest {

    private fun cell(left: Float, top: Float, right: Float, bottom: Float) = RectF().apply {
        this.left = left; this.top = top; this.right = right; this.bottom = bottom
    }

    /** A horizontal line of [text], one character cell per character, starting at ([left], [top]). */
    private fun hline(text: String, left: Float, top: Float, charW: Float = 40f, charH: Float = 44f) =
        OcrLine(text.mapIndexed { i, c -> OcrChar(c, cell(left + i * charW, top, left + (i + 1) * charW, top + charH)) })

    /** A vertical line of [text], one character cell per character, starting at ([left], [top]). */
    private fun vline(text: String, left: Float, top: Float, charW: Float = 44f, charH: Float = 40f) =
        OcrLine(text.mapIndexed { i, c -> OcrChar(c, cell(left, top + i * charH, left + charW, top + (i + 1) * charH)) })

    @Test
    fun splitsOnFullStop() {
        val out = SentenceSplitter.split(listOf(hline("你好。世界。", 0f, 0f)))
        assertEquals(listOf("你好。", "世界。"), out.map { it.text })
    }

    @Test
    fun wrappedLineJoinsTheParagraph() {
        // The first line carries no terminator: it reads on into the second.
        val out = SentenceSplitter.split(listOf(
            hline("今天天气很好", 0f, 0f),
            hline("我们去看电影。", 0f, 44f),
        ))
        assertEquals(listOf("今天天气很好我们去看电影。"), out.map { it.text })
    }

    @Test
    fun paragraphGapSplitsWithoutPunctuation() {
        val out = SentenceSplitter.split(listOf(
            hline("第一段没有标点", 0f, 0f),
            hline("第二段隔了一行", 0f, 200f),
        ))
        assertEquals(listOf("第一段没有标点", "第二段隔了一行"), out.map { it.text })
    }

    @Test
    fun closingQuoteStaysWithItsSentence() {
        val out = SentenceSplitter.split(listOf(hline("太好了！”", 0f, 0f)))
        assertEquals(listOf("太好了！”"), out.map { it.text })
    }

    @Test
    fun ellipsisRunEndsOneSentence() {
        val out = SentenceSplitter.split(listOf(hline("等一下……好吧。", 0f, 0f)))
        assertEquals(listOf("等一下……", "好吧。"), out.map { it.text })
    }

    @Test
    fun remainderWithoutTerminatorIsASentence() {
        val out = SentenceSplitter.split(listOf(hline("你好。还没说完", 0f, 0f)))
        assertEquals(listOf("你好。", "还没说完"), out.map { it.text })
    }

    @Test
    fun verticalColumnsAreSeparateFlowsInOrder() {
        val out = SentenceSplitter.split(listOf(
            vline("第一列。", 100f, 0f),
            vline("第二列！", 50f, 0f),
        ))
        // Input order is reading order: the recogniser already ordered the columns.
        assertEquals(listOf("第一列。", "第二列！"), out.map { it.text })
    }

    @Test
    fun punctuationAloneIsDropped() {
        val out = SentenceSplitter.split(listOf(hline("。。。，、", 0f, 0f)))
        assertTrue(out.isEmpty())
    }

    @Test
    fun barePriceIsDropped() {
        val out = SentenceSplitter.split(listOf(hline("2元", 0f, 0f)))
        assertTrue(out.isEmpty())
    }

    @Test
    fun priceWithCounterAndSeparatorIsDropped() {
        val out = SentenceSplitter.split(listOf(hline("5元/3个", 0f, 0f)))
        assertTrue(out.isEmpty())
    }

    @Test
    fun itemWithItsPriceOnOneLineStays() {
        val out = SentenceSplitter.split(listOf(hline("糯米鸡4元", 0f, 0f)))
        assertEquals(listOf("糯米鸡4元"), out.map { it.text })
    }

    @Test
    fun menuRowKeepsTheItemAndDropsThePricesLine() {
        // A board read as two lines per row: the item stays, the price goes.
        val out = SentenceSplitter.split(listOf(
            hline("香酥油条", 0f, 0f),
            hline("2元", 600f, 0f),
        ))
        assertEquals(listOf("香酥油条"), out.map { it.text })
    }

    @Test
    fun quantityWithoutADigitIsContent() {
        val out = SentenceSplitter.split(listOf(hline("半份", 0f, 0f)))
        assertEquals(listOf("半份"), out.map { it.text })
    }

    @Test
    fun menuRowSplitsAtEveryPrice() {
        // A row carrying several items becomes one sentence per item, not a run-on.
        val out = SentenceSplitter.split(listOf(hline("纯肉包 3元 粉条鲜肉包 2元 酸菜鲜肉包 2元", 0f, 0f)))
        assertEquals(listOf("纯肉包 3元", "粉条鲜肉包 2元", "酸菜鲜肉包 2元"), out.map { it.text })
    }

    @Test
    fun decimalPricesSplitAtTheBoundary() {
        val out = SentenceSplitter.split(listOf(hline("白菜素包 1.5元 叉烧包 2.5元", 0f, 0f)))
        assertEquals(listOf("白菜素包 1.5元", "叉烧包 2.5元"), out.map { it.text })
    }

    @Test
    fun quantityPriceWithSeparatorStaysInItsItem() {
        val out = SentenceSplitter.split(listOf(hline("香脆藕夹 5元/3个 汉口油香 2元", 0f, 0f)))
        assertEquals(listOf("香脆藕夹 5元/3个", "汉口油香 2元"), out.map { it.text })
    }

    @Test
    fun proseWithTwoPricesStaysWhole() {
        // Two prices, but the slots are not menu items — the row is prose.
        val out = SentenceSplitter.split(listOf(hline("从3元涨到5元", 0f, 0f)))
        assertEquals(listOf("从3元涨到5元"), out.map { it.text })
    }

    @Test
    fun pricePairIsNotAMenu() {
        val out = SentenceSplitter.split(listOf(hline("3元 5元", 0f, 0f)))
        assertTrue(out.isEmpty())
    }

    @Test
    fun rowStartingWithAPriceStillSplits() {
        // The recogniser dropped the first item's name, so the row starts with its
        // price. The remaining slots carry the words: still a menu row, and the
        // bare "3元" fragment is dropped as a price.
        val out = SentenceSplitter.split(listOf(hline("3元 粉条鲜肉包 2元 酸菜鲜肉包 2元", 0f, 0f)))
        assertEquals(listOf("粉条鲜肉包 2元", "酸菜鲜肉包 2元"), out.map { it.text })
    }

    @Test
    fun menuRowSitsAmongProseLines() {
        // The prose around a menu row keeps its own sentences; the row splits at prices.
        val out = SentenceSplitter.split(listOf(
            hline("今天天气很好", 0f, 0f),
            hline("纯肉包 3元 粉条鲜肉包 2元", 0f, 44f),
            hline("我们去看电影。", 0f, 88f),
        ))
        assertEquals(
            listOf("今天天气很好", "纯肉包 3元", "粉条鲜肉包 2元", "我们去看电影。"),
            out.map { it.text },
        )
    }

    @Test
    fun menuFragmentsDoNotOverlapAndCoverTheRow() {
        val out = SentenceSplitter.split(listOf(hline("纯肉包 3元 粉条鲜肉包 2元", 0f, 0f)))
        assertEquals(2, out.size)
        // Each fragment covers exactly its own characters: six wide, then nine.
        assertEquals(240f, out[0].box.right, 0.001f)  // "纯肉包 3元" = six characters
        assertEquals(600f, out[1].box.right, 0.001f)  // the row ends at fifteen characters
        assertTrue(out[0].box.left < out[1].box.left)
    }

    @Test
    fun sentenceBoxIsTheUnionOfItsCharacters() {
        val out = SentenceSplitter.split(listOf(
            hline("今天天气很好", 0f, 0f),
            hline("我们去看电影。", 0f, 44f),
        ))
        val box = out.single().box
        assertEquals(0f, box.left, 0.001f)
        assertEquals(0f, box.top, 0.001f)
        assertEquals(280f, box.right, 0.001f)  // the longer of the two lines: seven characters
        assertEquals(88f, box.bottom, 0.001f)  // both lines
    }
}