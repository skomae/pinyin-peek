package com.pinyinpeek.camera

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pinyinpeek.ocr.Sentence

/** The same green the rest of the camera screen glows with. */
private val BADGE_GLOW = Color(0xFF7EF29A)

/**
 * A numbered circle at the corner of every sentence of a whole-image reading, so the
 * numbered list in the bottom bar can be found on the photo. Drawn in the same
 * coordinate space as [AnnotationOverlay]: image pixels, scaled and turned with it.
 *
 * The numbers are measured once per sentence count, like the annotation pills: a
 * reading that changes a letter must not move a badge.
 */
@Composable
internal fun SentenceBadges(
    sentences: List<Sentence>,
    scale: Float, offsetX: Float, offsetY: Float,
    /** Clockwise turn around the offset, for when the photo is turned after reading. */
    degrees: Float,
    modifier: Modifier = Modifier,
) {
    val measurer = rememberTextMeasurer()
    val labels = remember(sentences.size) {
        sentences.indices.map { i ->
            measurer.measure("${i + 1}", style = TextStyle(
                color = Color.Black, fontSize = 12.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center))
        }
    }
    Canvas(modifier) {
        val r = 10.dp.toPx()
        withTransform({
            translate(offsetX, offsetY)
            rotate(degrees, Offset.Zero)
        }) {
            sentences.forEachIndexed { i, s ->
                // Just inside the sentence's top-left corner, so a sentence at the
                // edge of the photo still carries its number.
                val x = s.box.left * scale + r
                val y = s.box.top * scale + r
                drawCircle(BADGE_GLOW, radius = r, center = Offset(x, y))
                val label = labels.getOrElse(i) { return@forEachIndexed }
                drawText(label, topLeft = Offset(x - label.size.width / 2f, y - label.size.height / 2f))
            }
        }
    }
}