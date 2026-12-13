package com.pinyinpeek.camera

import android.graphics.RectF

/**
 * The boxes labels are laid out in, worked out from the OCR box alone.
 *
 * A label is never sized to the text it holds. Two readings of the same character
 * that disagree by a letter must give the same pill in the same place, or the pills
 * next to them move too and the whole overlay shuffles on every pass. So every
 * number here comes from the character box: the pill is the box widened by a fixed
 * share, and the text inside is auto-sized within it, never allowed to grow it.
 *
 * Kept free of Compose so the arithmetic can be asserted on a JVM.
 */
object LabelGeometry {

    /** Label font sizes, as a share of the label's base size, largest first. */
    val FONT_STEPS = floatArrayOf(1f, 0.85f, 0.72f, 0.6f, 0.5f)

    /** Character sizes snap to this many pixels. */
    const val QUANTUM = 2f

    /** A pinyin pill is this many character widths wide, whatever the pinyin says. */
    const val PINYIN_WIDEN = 1.45f

    /** A pinyin pill is this many character heights tall. */
    const val PINYIN_HEIGHT = 1.3f

    /** A gloss pill is at least this many character widths long. */
    const val GLOSS_WIDEN = 2.2f

    /** One line of a gloss pill is this share of a character height. */
    const val GLOSS_LINE = 0.42f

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

    /** The pill a character's pinyin is drawn in: above the box, a fixed width and height. */
    fun pinyinRect(box: RectF, charSize: Float): RectF {
        val width = maxOf(box.width() * PINYIN_WIDEN, charSize * 0.9f)
        val bottom = box.top + charSize * 0.1f
        return RectF(
            box.centerX() - width / 2f, bottom - charSize * PINYIN_HEIGHT,
            box.centerX() + width / 2f, bottom,
        )
    }

    /**
     * The pill a word's gloss is drawn in, [lines] lines tall. Horizontal glosses sit
     * under the word and run across it; vertical ones turn to sit beside the column.
     */
    fun glossRect(box: RectF, charSize: Float, lines: Int, vertical: Boolean): RectF {
        val along = maxOf(if (vertical) box.height() else box.width(), charSize * GLOSS_WIDEN)
        val across = charSize * GLOSS_LINE * lines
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
