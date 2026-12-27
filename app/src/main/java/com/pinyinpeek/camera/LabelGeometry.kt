package com.pinyinpeek.camera

import android.graphics.RectF

/**
 * The boxes labels are laid out in, worked out from the OCR box alone.
 *
 * A label is never sized to the text it holds. Two readings of the same character
 * that disagree by a letter must give the same pill in the same place, or the pills
 * next to them move too and the whole overlay shuffles on every pass. So every
 * number here comes from the character box, or from the label's base font size, which
 * is itself worked out from the character size. The text inside is auto-sized within
 * the pill, never allowed to grow it.
 *
 * The font size is what keeps pills tight: it stops growing at a readable size, so a
 * pill that followed the character alone would be mostly empty black over large text.
 *
 * Kept free of Compose so the arithmetic can be asserted on a JVM.
 */
object LabelGeometry {

    /** Label font sizes, as a share of the label's base size, largest first. */
    val FONT_STEPS = floatArrayOf(1f, 0.85f, 0.72f, 0.6f, 0.5f)

    /** Character sizes snap to this many pixels. */
    const val QUANTUM = 2f

    /** A pinyin pill is at most this many character widths wide, whatever the pinyin says. */
    const val PINYIN_WIDEN = 1.45f

    /** A pinyin pill is at most this many character heights tall. */
    const val PINYIN_HEIGHT = 1.3f

    /** Room for the longest syllable ("zhuang"), in font sizes. A pinyin pill is no wider. */
    const val SYLLABLE_EMS = 3.8f

    /** Height of one line of label text, accents and descenders included, in font sizes. */
    const val LINE_EMS = 1.25f

    /** A gloss pill is at least this many character widths long. */
    const val GLOSS_WIDEN = 2.2f

    /** One line of a gloss pill is at most this share of a character height. */
    const val GLOSS_LINE = 0.42f

    /** A translation pill spans at least this many character widths. */
    const val TRANSLATION_WIDEN = 2.6f

    /**
     * The pill a sentence's translation is drawn in: above the sentence box,
     * spanning its width, [lines] lines tall at [fontPx]. Sentence boxes are
     * wide and short, so the pill runs across the box like a caption over it —
     * the same fixed-container rule as the pinyin and gloss pills: the box
     * decides the pill, the ladder decides the font inside it.
     */
    fun translationRect(box: RectF, charSize: Float, fontPx: Float, lines: Int): RectF {
        val width = maxOf(box.width(), charSize * TRANSLATION_WIDEN)
        val height = minOf(charSize * GLOSS_LINE, fontPx * LINE_EMS) * lines
        val bottom = box.top + charSize * 0.1f
        return RectF(
            box.centerX() - width / 2f, bottom - height,
            box.centerX() + width / 2f, bottom,
        )
    }

    /**
     * The one character size every label in a selection is drawn for: the median of
     * the character boxes, snapped to [QUANTUM]. Snapping is what keeps it still —
     * a reading that sees one more character, or one box a pixel larger, otherwise
     * resizes every label on screen at once.
     */
    fun charSize(charBoxes: List<RectF>): Float {
        if (charBoxes.isEmpty()) return QUANTUM
        val sizes = charBoxes.map { minOf(it.width(), it.height()) }.sorted()
        val snapped = (sizes[sizes.size / 2] / QUANTUM).toInt() * QUANTUM
        return maxOf(snapped, QUANTUM)
    }

    /**
     * The pill a character's pinyin is drawn in: above the box, with room for one line
     * of any syllable at [fontPx], the base size of the pinyin labels.
     */
    fun pinyinRect(box: RectF, charSize: Float, fontPx: Float): RectF {
        val width = minOf(maxOf(box.width() * PINYIN_WIDEN, charSize * 0.9f), fontPx * SYLLABLE_EMS)
        val height = minOf(charSize * PINYIN_HEIGHT, fontPx * LINE_EMS)
        val bottom = box.top + charSize * 0.1f
        return RectF(
            box.centerX() - width / 2f, bottom - height,
            box.centerX() + width / 2f, bottom,
        )
    }

    /**
     * The pill a word's gloss is drawn in, [lines] lines tall at [fontPx]. Horizontal glosses sit
     * under the word and run across it; vertical ones turn to sit beside the column.
     */
    fun glossRect(box: RectF, charSize: Float, fontPx: Float, lines: Int, vertical: Boolean): RectF {
        val along = maxOf(if (vertical) box.height() else box.width(), charSize * GLOSS_WIDEN)
        val across = minOf(charSize * GLOSS_LINE, fontPx * LINE_EMS) * lines
        return if (vertical) {
            val right = box.right - charSize * 0.05f
            RectF(right - across, box.centerY() - along / 2f, right, box.centerY() + along / 2f)
        } else {
            val top = box.bottom - charSize * 0.05f
            RectF(box.centerX() - along / 2f, top, box.centerX() + along / 2f, top + across)
        }
    }

    /** Whether a text measured at [width] × [height] fits the pill it was measured for. */
    fun fits(width: Float, height: Float, maxWidth: Float, maxHeight: Float): Boolean =
        width <= maxWidth + 0.01f && height <= maxHeight + 0.01f
}
