package com.pinyinpeek.camera

import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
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
import com.pinyinpeek.ocr.Sentence

private val TRANSLATION_COLOR = Color(0xFFFFE08A)

/** The gap before something [inner] long in the middle of [outer]. */
private fun centredT(outer: Float, inner: Int) = ((outer - inner) / 2f).coerceAtLeast(0f)

private fun RectF.tScaled(s: Float) = Rect(left * s, top * s, right * s, bottom * s)
private fun Rect.asRectF() = RectF(left, top, right, bottom)
private fun RectF.asRect() = Rect(left, top, right, bottom)

/**
 * Draws each sentence's translation as a caption pill above its box — the
 * overlay the EN style of the photo screen uses in place of pinyin and glosses.
 *
 * The same rules as [AnnotationOverlay]: the pill is a fixed container decided
 * by the sentence box alone, the font is auto-sized inside it within the
 * bounded ladder, and a caption that has no free space — one that would land
 * on another sentence or on an already-placed pill — is left out. Identical
 * geometry renders identically between passes.
 */
@Composable
internal fun TranslationOverlay(
    sentences: List<Sentence>,
    translations: List<String>,
    scale: Float, offsetX: Float, offsetY: Float,
    /** Clockwise turn around the offset, for when the photo is turned after reading. */
    degrees: Float,
    modifier: Modifier = Modifier,
) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    // Independent of the offset, so panning never re-measures text.
    val labels = remember(sentences, translations, scale, density) {
        layoutTranslationLabels(sentences, translations, scale, measurer, density)
    }

    Canvas(modifier) {
        val radius = CornerRadius(3.dp.toPx())
        withTransform({
            translate(offsetX, offsetY)
            rotate(degrees, Offset.Zero)
        }) {
            // All pills before any text: a later pill covers what an earlier one
            // drew, never the other way round.
            labels.forEach { l -> drawRoundRect(PILL_BG, l.rect.topLeft, l.rect.size, radius) }
            labels.forEach { l ->
                drawText(l.text, topLeft = Offset(l.rect.left + l.dx, l.rect.top + l.dy))
            }
        }
    }
}

private fun layoutTranslationLabels(
    sentences: List<Sentence>, translations: List<String>, scale: Float,
    measurer: TextMeasurer, density: Density,
): List<Label> = with(density) {
    if (sentences.size != translations.size) return emptyList()
    val boxes = sentences.map { it.box.tScaled(scale) }
    if (boxes.isEmpty()) return emptyList()
    // One character size for the whole reading. Sentence boxes are wide and
    // short, so charSize's min(width, height) is the line height — the same
    // number the pinyin pills are sized for.
    val size = LabelGeometry.charSize(boxes.map { it.asRectF() })
    val pad = 2.dp.toPx()
    val minPx = 7.sp.toPx()
    val base = (size * 0.28f).coerceIn(minPx, 16.sp.toPx())

    fun measure(text: String, px: Float, lines: Int, maxWidth: Float) = measurer.measure(
        text,
        style = TextStyle(color = TRANSLATION_COLOR, fontSize = px.toSp(), lineHeight = (px * 1.15f).toSp(),
            fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center),
        overflow = TextOverflow.Ellipsis, maxLines = lines, softWrap = lines > 1,
        constraints = Constraints(maxWidth = maxWidth.toInt().coerceAtLeast(1)),
    )

    fun autosize(text: String, lines: Int, maxWidth: Float, maxHeight: Float): TextLayoutResult {
        var last: TextLayoutResult? = null
        for (step in LabelGeometry.FONT_STEPS) {
            val measured = measure(text, (base * step).coerceAtLeast(minPx), lines, maxWidth)
            last = measured
            if (LabelGeometry.fits(measured.size.width.toFloat(), measured.size.height.toFloat(), maxWidth, maxHeight)) {
                return measured
            }
        }
        return last!!
    }

    // The sentences' own boxes are taken space: a caption lands in the free
    // air above a sentence, never across another sentence's characters.
    val taken = boxes.map { it.deflate(size * 0.25f) }.toMutableList()
    val out = mutableListOf<Label>()
    // Top to bottom: the upper sentences get their captions first, so a crowded
    // page keeps the labels next to the text they belong to.
    val order = sentences.indices.sortedBy { sentences[it].box.top }
    for (i in order) {
        val english = translations[i]
        if (english.isEmpty()) continue
        val box = boxes[i]
        var label: Label? = null
        for (lines in intArrayOf(1, 2)) {
            val rect = LabelGeometry.translationRect(box.asRectF(), size, base, lines).asRect()
            if (taken.any { it.overlaps(rect.deflate(1f)) }) continue
            val text = autosize(english, lines, rect.width - pad * 2, rect.height)
            // A translation cut short says less than no translation at all.
            if (text.hasVisualOverflow) continue
            taken += rect
            label = Label(text, rect, false, centredT(rect.width, text.size.width),
                centredT(rect.height, text.size.height))
            break
        }
        label?.let { out += it }
    }
    out
}