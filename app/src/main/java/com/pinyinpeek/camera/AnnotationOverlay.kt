package com.pinyinpeek.camera

import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pinyinpeek.translation.AnnotatedWord

private val PINYIN_COLOR = Color(0xFF7EF29A)
private val GLOSS_COLOR = Color(0xFFFFE08A)
internal val PILL_BG = Color(0xE6000000)

/**
 * A measured label. [rect] is the pill, relative to the image's top-left, and is
 * worked out from the character box alone — never from [text], so a slightly
 * different reading of the same box draws the same pill in the same place.
 */
internal class Label(
    val text: TextLayoutResult,
    val rect: Rect,
    val rotated: Boolean,
    /** Where the text starts inside the pill, from its top-left corner (top-right when [rotated]). */
    val dx: Float,
    val dy: Float,
)

/**
 * Draws pinyin over each character and a short gloss beside each word.
 *
 * Every pill is a fixed container sized to its OCR box, with the text auto-sized
 * inside it within a bounded range. Pills never grow to fit their string, so
 * identical geometry renders identically between passes and no label can push the
 * ones beside it around.
 *
 * Labels keep a readable on-screen size whatever the zoom. A gloss that has no
 * free space is left out, and appears once the user zooms in far enough.
 */
@Composable
internal fun AnnotationOverlay(
    words: List<AnnotatedWord>,
    scale: Float, offsetX: Float, offsetY: Float,
    /** Clockwise turn around the offset, for when the photo is turned after reading. */
    degrees: Float,
    selected: Int?,
    modifier: Modifier = Modifier,
) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    // Independent of the offset, so panning never re-measures text.
    val labels = remember(words, scale, density) { layoutLabels(words, scale, measurer, density) }

    Canvas(modifier) {
        val radius = CornerRadius(3.dp.toPx())
        withTransform({
            translate(offsetX, offsetY)
            rotate(degrees, Offset.Zero)
        }) {
            words.forEachIndexed { i, w ->
                if (w.gloss.isEmpty() && w.pinyin.isEmpty()) return@forEachIndexed
                val box = w.box.scaled(scale)
                drawRoundRect(
                    color = if (i == selected) PINYIN_COLOR else PINYIN_COLOR.copy(alpha = 0.4f),
                    topLeft = box.topLeft, size = box.size, cornerRadius = radius,
                    style = Stroke(if (i == selected) 2.5.dp.toPx() else 1.dp.toPx()),
                )
            }
            // All pills before any text: neighbours overlap over small characters, and a
            // pill drawn later would cover the end of the syllable before it.
            labels.forEach { l -> drawRoundRect(PILL_BG, l.rect.topLeft, l.rect.size, radius) }
            labels.forEach { l ->
                if (l.rotated) {
                    withTransform({
                        translate(l.rect.right - l.dx, l.rect.top + l.dy)
                        rotate(90f, Offset.Zero)
                    }) { drawText(l.text) }
                } else {
                    drawText(l.text, topLeft = Offset(l.rect.left + l.dx, l.rect.top + l.dy))
                }
            }
        }
    }
}

private fun RectF.scaled(s: Float) = Rect(left * s, top * s, right * s, bottom * s)

/** Bridges to [LabelGeometry], which works in Android geometry so it can be tested off-device. */
private fun Rect.asRectF() = RectF(left, top, right, bottom)
private fun RectF.asRect() = Rect(left, top, right, bottom)

/** The gap before something [inner] long in the middle of [outer]. */
private fun centred(outer: Float, inner: Int) = ((outer - inner) / 2f).coerceAtLeast(0f)

private fun layoutLabels(
    words: List<AnnotatedWord>, scale: Float, measurer: TextMeasurer, density: Density,
): List<Label> = with(density) {
    val charBoxes = words.flatMap { w -> w.chars.map { it.box.scaled(scale) } }
    if (charBoxes.isEmpty()) return emptyList()
    // One character size for the whole selection, snapped: single OCR boxes are noisy,
    // and a size that moves with the reading resizes every label at once.
    val size = LabelGeometry.charSize(charBoxes.map { it.asRectF() })
    val pad = 2.dp.toPx()
    val minPx = 7.sp.toPx()
    val pinyinBase = (size * 0.36f).coerceIn(minPx, 20.sp.toPx())
    val glossBase = (size * 0.28f).coerceIn(minPx, 16.sp.toPx())

    fun measure(text: String, color: Color, px: Float, lines: Int, maxWidth: Float) = measurer.measure(
        text,
        style = TextStyle(color = color, fontSize = px.toSp(), lineHeight = (px * 1.15f).toSp(),
            fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center),
        overflow = TextOverflow.Ellipsis, maxLines = lines, softWrap = lines > 1,
        constraints = Constraints(maxWidth = maxWidth.toInt().coerceAtLeast(1)),
    )

    /**
     * Auto-sizes [text] inside a fixed pill, largest step of the ladder first. The
     * pill is decided already; only the font moves, and only within the ladder.
     */
    fun autosize(
        text: String, color: Color, base: Float, lines: Int, maxWidth: Float, maxHeight: Float,
    ): TextLayoutResult {
        var last: TextLayoutResult? = null
        for (step in LabelGeometry.FONT_STEPS) {
            val measured = measure(text, color, (base * step).coerceAtLeast(minPx), lines, maxWidth)
            last = measured
            if (LabelGeometry.fits(measured.size.width.toFloat(), measured.size.height.toFloat(), maxWidth, maxHeight)) {
                return measured
            }
        }
        return last!!
    }

    val pinyin = words.flatMap { it.chars }.filter { it.pinyin.isNotEmpty() }.map { c ->
        val box = c.box.scaled(scale)
        val rect = LabelGeometry.pinyinRect(box.asRectF(), size, pinyinBase).asRect()
        val text = autosize(c.pinyin, PINYIN_COLOR, pinyinBase, 1, rect.width - pad * 2, rect.height)
        // Flush with the bottom of the pill, which is what sits over the character.
        Label(text, rect, false, centred(rect.width, text.size.width), (rect.height - text.size.height).coerceAtLeast(0f))
    }

    val taken = (pinyin.map { it.rect } + charBoxes.map { it.deflate(size * 0.12f) }).toMutableList()
    val glosses = words.filter { it.gloss.isNotEmpty() }.mapNotNull { w ->
        val box = w.box.scaled(scale)
        // One line if it fits the free space, two otherwise. Both pills come from the
        // box, so the same word always lands in the same place.
        var label: Label? = null
        for (lines in intArrayOf(1, 2)) {
            val rect = LabelGeometry.glossRect(box.asRectF(), size, glossBase, lines, w.vertical).asRect()
            if (taken.any { it.overlaps(rect.deflate(1f)) }) continue
            val text = if (w.vertical) {
                autosize(w.gloss, GLOSS_COLOR, glossBase, lines, rect.height - pad * 2, rect.width)
            } else {
                autosize(w.gloss, GLOSS_COLOR, glossBase, lines, rect.width - pad * 2, rect.height)
            }
            // A gloss cut short says less than no gloss at all.
            if (text.hasVisualOverflow) continue
            taken += rect
            label = if (w.vertical) {
                Label(text, rect, true, centred(rect.width, text.size.height), centred(rect.height, text.size.width))
            } else {
                Label(text, rect, false, centred(rect.width, text.size.width), centred(rect.height, text.size.height))
            }
            break
        }
        label
    }
    glosses + pinyin
}
