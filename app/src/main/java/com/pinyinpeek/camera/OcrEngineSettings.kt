package com.pinyinpeek.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pinyinpeek.ocr.ColorOsAvailability
import com.pinyinpeek.ocr.NpuOcr
import com.pinyinpeek.ocr.OcrEngine
import com.pinyinpeek.ocr.OcrEngineChoice

private val GLOW = Color(0xFF7EF29A)
private val CARD_BG = Color(0xF2000000)

/**
 * Picks which on-device recogniser reads the text.
 *
 * The choice is explicit and remembered; nothing switches engines on its own. ColorOS OCR
 * shows whether the phone will let this app use it, and what it said when it won't.
 */
@Composable
fun OcrEngineSettings(onClose: () -> Unit) {
    val context = LocalContext.current
    var selected by remember { mutableStateOf(OcrEngine.choice()) }
    var colorOs by remember { mutableStateOf<ColorOsAvailability?>(null) }

    var npu by remember { mutableStateOf(NpuOcr.on) }
    val npuStatus by NpuOcr.statusFlow.collectAsState()

    LaunchedEffect(Unit) { colorOs = OcrEngine.colorOsAvailability() }

    // Tapping outside closes; tapping the card must not.
    Box(
        Modifier.fillMaxSize().background(Color(0x99000000)).clickable(onClick = onClose),
        contentAlignment = Alignment.Center,
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = CARD_BG),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.padding(24.dp).widthIn(max = 420.dp).clickable { },
        ) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp).verticalScroll(rememberScrollState())) {
                Text("OCR engine", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                Spacer(Modifier.height(4.dp))
                Text("Chinese text is read on this phone either way.",
                    fontSize = 12.sp, color = Color(0xFF999999))
                Spacer(Modifier.height(12.dp))

                EngineRow(
                    choice = OcrEngineChoice.MLKIT,
                    selected = selected,
                    detail = "Bundled model, works with no network.",
                    onPick = { selected = it; OcrEngine.select(context, it) },
                )

                EngineRow(
                    choice = OcrEngineChoice.COLOROS,
                    selected = selected,
                    detail = when {
                        colorOs == null -> "Checking this phone…"
                        colorOs!!.available -> "This phone's own OCR engine."
                        else -> "Unavailable here: " + colorOs!!.reason
                    },
                    warn = colorOs?.available == false,
                    onPick = { selected = it; OcrEngine.select(context, it) },
                )

                if (selected == OcrEngineChoice.COLOROS && colorOs?.available == false) {
                    Text("ML Kit reads the text until ColorOS OCR can run.",
                        fontSize = 11.sp, color = Color(0xFFFFB74D), modifier = Modifier.padding(top = 4.dp))
                }

                if (NpuOcr.supported) {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
                            .toggleable(npu, role = Role.Switch) { npu = it; NpuOcr.turn(context, it) }) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Prefer the NPU", fontSize = 15.sp, color = Color.White)
                            Text("For the floating button: reads the screen on this phone's AI chip. " +
                                "When that can't be used, the engine above does it.",
                                fontSize = 11.sp, lineHeight = 15.sp, color = Color(0xFF999999))
                            if (npu) Text(npuStatus, fontSize = 11.sp, lineHeight = 15.sp, color = GLOW)
                        }
                        Switch(checked = npu, onCheckedChange = null)
                    }
                }

                Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
                    TextButton(onClick = onClose) { Text("Close", color = GLOW) }
                }
            }
        }
    }
}

@Composable
private fun EngineRow(
    choice: OcrEngineChoice,
    selected: OcrEngineChoice,
    detail: String,
    warn: Boolean = false,
    onPick: (OcrEngineChoice) -> Unit,
) {
    val on = selected == choice
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clickable { onPick(choice) }.padding(vertical = 6.dp),
    ) {
        RadioButton(selected = on, onClick = { onPick(choice) })
        Spacer(Modifier.width(4.dp))
        Column(Modifier.weight(1f)) {
            Text(choice.label, fontSize = 15.sp,
                fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                color = if (on) GLOW else Color.White)
            Text(detail, fontSize = 11.sp, lineHeight = 15.sp,
                color = if (warn) Color(0xFFFFB74D) else Color(0xFF999999))
        }
    }
}
