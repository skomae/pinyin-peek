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
private val PILL_BG = Color(0xE6000000)

/** A measured label. [rect] is the pill, relative to the image's top-left. */
private class Label(val text: TextLayoutResult, val rect: Rect, val pad: Float, val rotated: Boolean)

/**
 * Draws pinyin over each character and a short gloss beside each word.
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
            labels.forEach { l ->
                drawRoundRect(PILL_BG, l.rect.topLeft, l.rect.size, radius)
                if (l.rotated) {
                    withTransform({
                        translate(l.rect.right, l.rect.top + l.pad)
                        rotate(90f, Offset.Zero)
                    }) { drawText(l.text) }
                } else {
                    drawText(l.text, topLeft = Offset(l.rect.left + l.pad, l.rect.top))
                }
            }
        }
    }
}

private fun RectF.scaled(s: Float) = Rect(left * s, top * s, right * s, bottom * s)

private fun layoutLabels(
    words: List<AnnotatedWord>, scale: Float, measurer: TextMeasurer, density: Density,
): List<Label> = with(density) {
    val charBoxes = words.flatMap { w -> w.chars.map { it.box.scaled(scale) } }
    if (charBoxes.isEmpty()) return emptyList()
    // One character size for the whole selection: single OCR boxes are noisy.
    val size = charBoxes.map { minOf(it.width, it.height) }.sorted()[charBoxes.size / 2]
    val pad = 2.dp.toPx()
    val minPx = 7.sp.toPx()

    fun measure(text: String, color: Color, px: Float, lines: Int, maxWidth: Float) = measurer.measure(
        text,
        style = TextStyle(color = color, fontSize = px.toSp(), lineHeight = (px * 1.15f).toSp(),
            fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center),
        overflow = TextOverflow.Ellipsis, maxLines = lines, softWrap = lines > 1,
        constraints = Constraints(maxWidth = maxWidth.toInt().coerceAtLeast(1)),
    )

    val pinyin = words.flatMap { it.chars }.filter { it.pinyin.isNotEmpty() }.map { c ->
        val box = c.box.scaled(scale)
        var px = (size * 0.36f).coerceIn(minPx, 20.sp.toPx())
        var text = measure(c.pinyin, PINYIN_COLOR, px, 1, 10_000f)
        val fit = size * 1.1f
        if (text.size.width > fit && px > minPx) {
            px = (px * fit / text.size.width).coerceAtLeast(minPx)
            text = measure(c.pinyin, PINYIN_COLOR, px, 1, 10_000f)
        }
        val w = text.size.width + pad * 2
        val h = text.size.height.toFloat()
        // Overlap the box's top margin slightly, so tight lines still fit.
        Label(text, Rect(Offset(box.center.x - w / 2, box.top + size * 0.1f - h), Size(w, h)), pad, false)
    }

    val taken = (pinyin.map { it.rect } + charBoxes.map { it.deflate(size * 0.12f) }).toMutableList()
    val glossPx = (size * 0.28f).coerceIn(minPx, 16.sp.toPx())
    val glosses = words.filter { it.gloss.isNotEmpty() }.mapNotNull { w ->
        val box = w.box.scaled(scale)
        val along = if (w.vertical) box.height else box.width
        // Roomiest first: (max width, lines, font size).
        val attempts = listOf(
            Triple(maxOf(along, size * 3f), 1, glossPx),
            Triple(maxOf(along, size * 1.8f), 2, glossPx),
            Triple(along * 1.1f, 2, minPx),
            Triple(along * 1.1f, 1, minPx),
        )
        attempts.firstNotNullOfOrNull { (width, lines, px) ->
            val text = measure(w.gloss, GLOSS_COLOR, px, lines, width)
            val long = text.size.width + pad * 2
            val short = text.size.height.toFloat()
            val rect = if (w.vertical) {
                Rect(Offset(box.right - size * 0.05f, box.center.y - long / 2), Size(short, long))
            } else {
                Rect(Offset(box.center.x - long / 2, box.bottom - size * 0.05f), Size(long, short))
            }
            if (taken.any { it.overlaps(rect.deflate(1f)) }) null
            else { taken += rect; Label(text, rect, pad, w.vertical) }
        }
    }
    glosses + pinyin
}
