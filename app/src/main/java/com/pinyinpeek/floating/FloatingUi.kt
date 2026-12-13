package com.pinyinpeek.floating

import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CropFree
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pinyinpeek.camera.AnnotationOverlay

private val GLOW = Color(0xFF7EF29A)
private val CARD = Color(0xFF161C18)
/** Glosses and pinyin stand in for a translation that isn't coming; a step back, not a warning. */
private val STAND_IN = Color(0xFFD6E2D9)

enum class Style { PINYIN, ENGLISH }

/** The choices next to the floating button. */
@Composable
fun FloatingMenu(
    style: Style, notice: String?, noticeWarn: Boolean, buttonX: Float, buttonY: Float, reading: Boolean,
    onStyle: (Style) -> Unit, onSelect: () -> Unit, onScreen: () -> Unit, onLive: () -> Unit,
    onOpenApp: () -> Unit, onStopReading: () -> Unit, onTurnOff: () -> Unit, onDismiss: () -> Unit,
) {
    Box(Modifier.fillMaxSize().background(Color(0x55000000)).pointerInput(Unit) { detectTapGestures { onDismiss() } }) {
        Surface(
            color = CARD, contentColor = Color.White, shape = RoundedCornerShape(20.dp), shadowElevation = 8.dp,
            modifier = Modifier.layout { m, c ->
                // Beside the button, and never off the screen.
                val p = m.measure(c.copy(minWidth = 0, minHeight = 0)); val edge = 12.dp.roundToPx()
                val x = if (buttonX > c.maxWidth / 2f) buttonX.toInt() - p.width - edge else buttonX.toInt() + 64.dp.roundToPx()
                val y = buttonY.toInt() - p.height / 2
                layout(c.maxWidth, c.maxHeight) {
                    p.place(x.coerceIn(edge, maxOf(edge, c.maxWidth - p.width - edge)),
                        y.coerceIn(edge * 4, maxOf(edge * 4, c.maxHeight - p.height - edge * 4)))
                }
            }.width(270.dp).pointerInput(Unit) { detectTapGestures { } },
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
                MenuItem(Icons.Default.CropFree, "Select text", "Freeze the screen and box some text", onSelect)
                MenuItem(Icons.Default.Fullscreen, "Whole screen", "Label all the Chinese on it", onScreen)
                MenuItem(Icons.Default.Autorenew, "Live", "Keep labelling while you use other apps", onLive)
                Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(style == Style.PINYIN, { onStyle(Style.PINYIN) }, { Text("Pinyin + words") })
                    FilterChip(style == Style.ENGLISH, { onStyle(Style.ENGLISH) }, { Text("English") })
                }
                // Said once, in words: which translation source is live, and — when there is
                // no model — that English stays chosen while a stand-in is drawn. Amber for a
                // stand-in, grey for a plain report of what is working. No toast, no banner
                // over the screen, nothing to dismiss.
                if (notice != null) Text(notice, fontSize = 12.sp,
                    color = if (noticeWarn) Color(0xFFFFC97A) else Color(0xFFA9B3AB),
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp))
                HorizontalDivider(color = Color(0xFF333B35))
                MenuItem(Icons.Default.PhotoCamera, "Open Pinyin Peek", null, onOpenApp)
                if (reading) MenuItem(Icons.Default.Close, "Stop screen access", null, onStopReading)
                MenuItem(Icons.Default.Close, "Turn off this button", null, onTurnOff)
            }
        }
    }
}

@Composable
private fun MenuItem(icon: ImageVector, title: String, detail: String?, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, tint = GLOW, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(14.dp))
        Column {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            if (detail != null) Text(detail, fontSize = 12.sp, color = Color(0xFFA9B3AB))
        }
    }
}

/**
 * The labels over the screen. When [touchable], a tap on a word explains it and a tap
 * anywhere else puts the labels away.
 */
@Composable
fun ScreenLabels(text: ScreenText?, style: Style, touchable: Boolean, onPleco: (String) -> Unit, onClose: () -> Unit) {
    if (text == null) return
    var selected by remember(text.words) { mutableStateOf<Int?>(null) }
    Box(Modifier.fillMaxSize().then(if (!touchable) Modifier else Modifier.pointerInput(text.words) {
        detectTapGestures { at ->
            val hit = text.words.indices.filter { i ->
                val b = text.words[i].box; val slop = minOf(b.width(), b.height()) * 0.4f
                RectF(b).apply { inset(-slop, -slop) }.contains(at.x, at.y)
            }.minByOrNull { i -> text.words[i].chars.minOf { (Offset(it.box.centerX(), it.box.centerY()) - at).getDistance() } }
            when {
                hit != null && hit != selected -> selected = hit
                selected != null -> selected = null
                else -> onClose()
            }
        }
    })) {
        // Dimmed a little, to show that this is a still picture of what was read.
        if (touchable) Box(Modifier.fillMaxSize().background(Color(0x33000000)))
        if (style == Style.PINYIN) AnnotationOverlay(
            words = text.words, scale = 1f, offsetX = 0f, offsetY = 0f, degrees = 0f,
            selected = selected, modifier = Modifier.fillMaxSize())
        else EnglishLabels(text)
        selected?.let { text.words.getOrNull(it) }?.let { w ->
            val c = w.chars.first().box
            val block = text.blocks.firstOrNull { it.box.contains(c.centerX(), c.centerY()) }
            val low = c.centerY() > with(LocalDensity.current) { 420.dp.toPx() }
            Card(Modifier.align(if (low) Alignment.TopCenter else Alignment.BottomCenter).systemBarsPadding().padding(16.dp).widthIn(max = 520.dp)
                .fillMaxWidth().pointerInput(Unit) { detectTapGestures { } },
                colors = CardDefaults.cardColors(containerColor = CARD, contentColor = Color.White), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(16.dp)) {
                    if (block != null) {
                        val english by produceState(block.english, block) { if (value.isEmpty()) value = translated(block.chinese) }
                        if (english.isNotEmpty()) Text(english, fontSize = 14.sp, maxLines = 4, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(bottom = 8.dp))
                    }
                    Text(w.text, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                    Column(Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState())) {
                        if (w.readings.isEmpty()) Text(w.pinyin, fontSize = 16.sp, color = GLOW)
                        w.readings.forEach {
                            Text(it.pinyin, fontSize = 16.sp, color = GLOW, modifier = Modifier.padding(top = 4.dp))
                            Text(it.english, fontSize = 14.sp, color = Color(0xFFDDDDDD))
                        }
                    }
                    Row {
                        TextButton(onClick = { onPleco(w.text) }) { Text("Open in Pleco") }
                        TextButton(onClick = onClose) { Text("Close") }
                    }
                }
            }
        }
    }
}

/**
 * The labels of live mode. Each block is laid out by itself, so one that is read again
 * can't resize or move the labels of another.
 */
@Composable
fun LiveLabels(areas: List<LiveAreas.Area<ScreenText>>, style: Style) {
    Box(Modifier.fillMaxSize()) {
        areas.forEach { area ->
            key(area.id) {
                // Moving the finished layer is much quicker than laying the labels out again.
                Box(Modifier.fillMaxSize().graphicsLayer { translationY = area.scrolled }) {
                    if (style == Style.ENGLISH) EnglishLabels(area.value)
                    else AnnotationOverlay(words = area.value.words, scale = 1f, offsetX = 0f, offsetY = 0f, degrees = 0f,
                        selected = null, modifier = Modifier.fillMaxSize())
                }
            }
        }
    }
}

/** One line the English layer draws: its measured text, where it goes, and why it's there. */
private class Label(val text: TextLayoutResult, val at: Offset, val size: Size, val standIn: Boolean)

/**
 * English in place of each block of text, as large as fits. A block the engine didn't
 * translate keeps its dictionary glosses, and a block without those keeps its pinyin, so
 * the layer always has something to draw. Stand-ins are dimmer than a real translation.
 * If even that leaves nothing at all, the pinyin layer is drawn instead, so this layer is
 * never silently empty.
 */
@Composable
private fun EnglishLabels(text: ScreenText) {
    val measurer = rememberTextMeasurer(); val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val screenWidth = constraints.maxWidth.toFloat()
        val labels = remember(text, screenWidth, density) {
            with(density) {
                val pad = 4.dp.toPx(); val smallest = 8.sp.toPx()
                text.blocks.mapNotNull { b ->
                    val line = b.english.ifEmpty { b.fallback }
                    if (line.isEmpty()) return@mapNotNull null
                    var px = (b.lineHeight * 0.8f).coerceIn(smallest, 24.sp.toPx())
                    // A tall, narrow column has no room for English; let it spill to the right.
                    val width = maxOf(b.box.width(), b.lineHeight * 4f).coerceAtMost(screenWidth - 2 * pad)
                    var drawn: TextLayoutResult
                    while (true) {
                        drawn = measurer.measure(line, TextStyle(color = Color.White, fontSize = px.toSp(), lineHeight = (px * 1.2f).toSp()),
                            constraints = Constraints(maxWidth = width.toInt().coerceAtLeast(1)))
                        if (drawn.size.height <= b.box.height() * 1.15f || px <= smallest) break
                        px = (px * 0.9f).coerceAtLeast(smallest)
                    }
                    val size = Size(maxOf(width, drawn.size.width.toFloat()) + 2 * pad, maxOf(b.box.height(), drawn.size.height.toFloat()))
                    val left = (b.box.left - pad).coerceIn(0f, maxOf(0f, screenWidth - size.width))
                    Label(drawn, Offset(left, b.box.top), size, standIn = b.english.isEmpty())
                }
            }
        }
        if (labels.isEmpty()) {
            // Nothing to translate, gloss or spell: draw the pinyin layer rather than nothing.
            AnnotationOverlay(words = text.words, scale = 1f, offsetX = 0f, offsetY = 0f, degrees = 0f,
                selected = null, modifier = Modifier.fillMaxSize())
        } else Canvas(Modifier.fillMaxSize()) {
            val pad = 4.dp.toPx()
            labels.forEach { l ->
                drawRoundRect(CARD, l.at, l.size, CornerRadius(4.dp.toPx()))
                // A real translation reads white; a gloss or pinyin stand-in a step back.
                drawText(l.text, topLeft = Offset(l.at.x + pad, l.at.y + (l.size.height - l.text.size.height) / 2),
                    color = if (l.standIn) STAND_IN else Color.White)
            }
        }
    }
}
