package com.pinyinpeek.camera

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.RectF
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.ExperimentalZeroShutterLag
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.animation.core.animate
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.doOnLayout
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pinyinpeek.dictionary.DictionaryScreen
import com.pinyinpeek.dictionary.DictionaryViewModel
import com.pinyinpeek.floating.FloatingService
import com.pinyinpeek.translation.AnnotatedWord
import com.pinyinpeek.translation.Models
import androidx.compose.ui.text.style.TextOverflow
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.round
import kotlin.math.sin

private val GLOW = Color(0xFF7EF29A)
private val CARD_BG = Color(0xDD000000)

/** Lines the translation box always reserves, whatever this reading's translation says. */
private const val TRANSLATION_LINES = 4
private val TRANSLATION_LINE_HEIGHT = 20.sp

/** Fixed room for the "Reading 1 of 3" line, so it landing cannot resize the bar. */
private val READING_STATUS_HEIGHT = 22.dp

@Composable
fun CameraScreen(
    cameraVm: CameraViewModel = viewModel(),
    dictVm: DictionaryViewModel = viewModel(),
) {
    val state by cameraVm.state.collectAsStateWithLifecycle()
    val showDict by cameraVm.showDict.collectAsStateWithLifecycle()

    if (showDict) {
        DictionaryScreen(onBack = { cameraVm.toggleDict() }, viewModel = dictVm)
        return
    }

    // No sleeping while aiming or reading a photo. Set on the window: View.keepScreenOn
    // on the preview doesn't reach it from inside Compose.
    val window = (LocalContext.current as? Activity)?.window
    DisposableEffect(window) {
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    val activity = LocalContext.current.findActivity()
    var showEngineSettings by remember {
        // `am start ... --ez show_ocr_settings true` opens this straight away, for testing.
        mutableStateOf(activity?.intent?.getBooleanExtra("show_ocr_settings", false) == true)
    }

    Box(Modifier.fillMaxSize()) {
        if (state.isPreview) {
            PreviewMode(cameraVm)
        } else {
            FrozenMode(state, cameraVm, onEngine = { showEngineSettings = true })
        }
        // The engine choice: explicit, remembered, and never switched on the user's behalf.
        // Once there are results it moves into the bottom bar, whose buttons it would cover.
        if (!showEngineSettings && (state.isPreview || state.recognizedText.isEmpty())) {
            FilledTonalButton(
                onClick = { showEngineSettings = true },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                // Bottom left: clear of the shutter, the lens picker and the edge panels.
                modifier = Modifier.align(Alignment.BottomStart).navigationBarsPadding()
                    .padding(start = 16.dp, bottom = 16.dp).heightIn(min = 40.dp),
            ) {
                Text("OCR", fontSize = 12.sp, color = Color.White)
            }
        }
        if (showEngineSettings) OcrEngineSettings(onClose = { showEngineSettings = false })
    }
}

// ---------- preview ----------

/** The Activity behind a Compose context, which may be wrapped. */
private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is android.content.ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return c as? Activity
}
@androidx.annotation.OptIn(ExperimentalZeroShutterLag::class)
@Composable
private fun PreviewMode(cameraVm: CameraViewModel) {
    val context = LocalContext.current; val lifecycleOwner = LocalLifecycleOwner.current
    val mainExecutor = ContextCompat.getMainExecutor(context)
    var imageCapture by remember { mutableStateOf<ImageCapture?>(null) }
    var previewView by remember { mutableStateOf<PreviewView?>(null) }
    var isCapturing by remember { mutableStateOf(false) }
    // The preview frame on screen at the moment of the tap, shown until the photo is ready.
    var frozenFrame by remember { mutableStateOf<Bitmap?>(null) }

    val prefs = remember { context.getSharedPreferences("pinyin_peek_settings", Context.MODE_PRIVATE) }
    var provider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var lenses by remember { mutableStateOf(emptyList<Lens>()) }
    var lens by remember { mutableStateOf<Lens?>(null) }

    val onLensFailed = { next: Lens? -> lens = next }

    fun bindCamera(view: PreviewView, provider: ProcessCameraProvider, lens: Lens) {
        imageCapture = null
        try {
            provider.unbindAll()
            val preview = Preview.Builder().build().also { it.surfaceProvider = view.surfaceProvider }
            // Takes an already-buffered frame instead of starting a new exposure.
            // CameraX falls back to MINIMIZE_LATENCY where unsupported.
            val capture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG)
                .setFlashMode(ImageCapture.FLASH_MODE_OFF)
                .build()
            // Sharing the view port crops the photo to exactly what the preview
            // shows, so swapping the frozen frame for the photo doesn't jump.
            val group = UseCaseGroup.Builder().addUseCase(preview).addUseCase(capture)
                .apply { view.viewPort?.let { setViewPort(it) } }
                .build()
            val camera = provider.bindToLifecycle(lifecycleOwner, lens.selector, group)
            lens.zoom?.let { camera.cameraControl.setZoomRatio(it) }
            Log.d("PinyinPeek", "camera: ${lens.label} (${lens.key}) bound, zero shutter lag=${camera.cameraInfo.isZslSupported}")
            imageCapture = capture
            prefs.edit().putString("camera", lens.key).apply()
        } catch (e: Exception) {
            Log.e("PinyinPeek", "camera: ${lens.label} (${lens.key}) failed", e)
            // Drop a camera that won't open, and go back to one that might.
            lenses = lenses - lens
            onLensFailed(lenses.default())
        }
    }

    LaunchedEffect(provider, lens) {
        val view = previewView; val p = provider; val l = lens
        if (view != null && p != null && l != null) bindCamera(view, p, l)
    }

    fun takePhoto(capture: ImageCapture) {
        val t0 = SystemClock.elapsedRealtime()
        isCapturing = true
        fun reset() { isCapturing = false; frozenFrame = null }
        capture.takePicture(mainExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                Log.d("PinyinPeek", "shutter: photo after ${SystemClock.elapsedRealtime() - t0}ms, ${image.width}x${image.height}")
                cameraVm.captureFrame(image, onFailure = ::reset)
            }
            override fun onError(e: ImageCaptureException) {
                Log.e("PinyinPeek", "capture failed", e)
                reset()
            }
        })
        // After takePicture, so reading back the preview doesn't delay the photo.
        frozenFrame = previewView?.bitmap
        Log.d("PinyinPeek", "shutter: frozen after ${SystemClock.elapsedRealtime() - t0}ms")
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(modifier = Modifier.fillMaxSize(), factory = { ctx ->
            PreviewView(ctx).also { view ->
                // TextureView-backed, which is what lets us read the current frame.
                view.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                previewView = view
                val future = ProcessCameraProvider.getInstance(ctx)
                // Wait for layout: the view port is only known once the view has a size.
                future.addListener({
                    view.doOnLayout {
                        try {
                            val p = future.get()
                            lenses = findLenses(ctx, p)
                            Log.d("PinyinPeek", "camera: found " + lenses.joinToString { it.label + "=" + it.key })
                            lens = lenses.firstOrNull { it.key == prefs.getString("camera", null) } ?: lenses.default()
                            provider = p
                        } catch (e: Exception) { Log.e("PinyinPeek", "camera init failed", e) }
                    }
                }, mainExecutor)
            }
        })
        frozenFrame?.let {
            // Same dimming as FrozenMode, so the hand-over is seamless.
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                // Front previews are mirrored but photos aren't; flip so text doesn't reverse.
                Image(it.asImageBitmap(), contentDescription = null,
                    modifier = Modifier.fillMaxSize().graphicsLayer { scaleX = if (lens?.isFront == true) -1f else 1f },
                    contentScale = ContentScale.Fit, alpha = 0.8f)
            }
        }
        if (!isCapturing) Button(onClick = { imageCapture?.let(::takePhoto) },
            modifier = Modifier.align(Alignment.BottomCenter).padding(32.dp).size(72.dp).clip(CircleShape), contentPadding = PaddingValues(0.dp)
        ) { Icon(Icons.Default.PhotoCamera, "Capture", modifier = Modifier.fillMaxSize().padding(8.dp)) }
        if (!isCapturing) {
            val pickPhoto = rememberPhotoPicker(cameraVm)
            // Right of the shutter: on a 360 dp wide phone the left side is taken by the OCR button.
            FilledTonalIconButton(onClick = pickPhoto,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 40.dp).offset(x = 96.dp).size(56.dp)
            ) { Icon(Icons.Default.PhotoLibrary, "Open a photo", tint = Color.White) }
        }
        if (isCapturing) CircularProgressIndicator(Modifier.align(Alignment.Center), color = GLOW)
        if (!isCapturing && lenses.size > 1) {
            LensPicker(lenses, lens, onPick = { lens = it },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 120.dp))
        }
        DictionaryButton(cameraVm, Modifier.align(Alignment.TopEnd))
        if (!isCapturing) FloatingButtonSwitch(Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(top = 72.dp, end = 16.dp))
        val last by cameraVm.lastView.collectAsStateWithLifecycle()
        if (!isCapturing) last?.let {
            GoBackThumbnail(it, onClick = { cameraVm.returnToLastView() }, modifier = Modifier.align(Alignment.TopStart))
        }
    }
}

/** Opens the system's photo picker, which needs no permission. */
@Composable
fun rememberPhotoPicker(cameraVm: CameraViewModel): () -> Unit {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) cameraVm.openPhoto(uri)
    }
    return { launcher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
}

@Composable
private fun DictionaryButton(cameraVm: CameraViewModel, modifier: Modifier) {
    FilledTonalButton(onClick = { cameraVm.toggleDict() }, modifier = modifier.statusBarsPadding().padding(16.dp)) {
        Icon(Icons.AutoMirrored.Filled.LibraryBooks, "Saved words", tint = Color.White)
    }
}

/** Turns the floating button on or off, explaining what it does first. */
@Composable
private fun FloatingButtonSwitch(modifier: Modifier) {
    val context = LocalContext.current
    var on by remember { mutableStateOf(FloatingService.isOn(context)) }
    var asking by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        // Android reports no result here, so look at whether it is allowed now.
        if (Settings.canDrawOverlays(context)) { FloatingService.turnOn(context); on = true }
    }
    FilledTonalButton(onClick = { asking = true }, modifier = modifier) {
        Icon(Icons.Default.Layers, "Floating button", tint = if (on) GLOW else Color.White)
    }
    if (!asking) return
    AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text(if (on) "Floating button is on" else "Read Chinese in other apps") },
        text = {
            Text(if (on) "Leave Pinyin Peek and tap the button at the edge of the screen."
                else "A small button floats over other apps. Tap it to read part of the screen, all of it, or to keep labels on as you go. " +
                    "It needs your OK to show over other apps, and Android asks again before it reads the screen. Nothing it sees is saved or leaves the phone.")
        },
        confirmButton = {
            TextButton(onClick = {
                asking = false
                when {
                    on -> { FloatingService.turnOff(context); on = false }
                    Settings.canDrawOverlays(context) -> { FloatingService.turnOn(context); on = true }
                    else -> permission.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + context.packageName)))
                }
            }) { Text(if (on) "Turn off" else "Turn on") }
        },
        dismissButton = { TextButton(onClick = { asking = false }) { Text(if (on) "Keep on" else "Not now") } },
    )
}

/** A small picture of the screen the user left; tapping it goes back there. */
@Composable
private fun GoBackThumbnail(last: LastView, onClick: () -> Unit, modifier: Modifier) {
    val shape = RoundedCornerShape(10.dp)
    Box(modifier.statusBarsPadding().padding(16.dp).clip(shape).background(CARD_BG)
        .border(1.5.dp, Color.White.copy(alpha = 0.8f), shape).clickable(onClickLabel = "Go back", onClick = onClick)) {
        val picture = last.thumbnail ?: last.state.capturedBitmap
        if (picture != null) Image(picture.asImageBitmap(), contentDescription = "Go back to the last screen",
            modifier = Modifier.heightIn(max = 96.dp).widthIn(max = 96.dp), contentScale = ContentScale.Fit)
        else Spacer(Modifier.size(64.dp))
        Box(Modifier.align(Alignment.BottomStart).padding(4.dp).clip(CircleShape).background(GLOW).padding(3.dp)) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, tint = Color.Black, modifier = Modifier.size(16.dp))
        }
    }
}

/** A row of every camera on the phone, e.g. 0.6×  1×  3.3×  Front. */
@Composable
private fun LensPicker(lenses: List<Lens>, selected: Lens?, onPick: (Lens) -> Unit, modifier: Modifier) {
    Row(modifier.clip(CircleShape).background(Color(0x99000000)).padding(4.dp)) {
        lenses.forEach { l ->
            val on = l == selected
            Box(
                Modifier.clip(CircleShape).background(if (on) GLOW else Color.Transparent)
                    .clickable { onPick(l) }.heightIn(min = 40.dp).widthIn(min = 48.dp).padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(l.label, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = if (on) Color.Black else Color.White)
            }
        }
    }
}

// ---------- frozen + selection + results ----------

private const val ZOOM_MAX = 12f
private const val AUTO_ZOOM_MAX = 4f

/** A pinch has to twist this far before the photo turns, so plain zooming doesn't tilt it. */
private const val TWIST_SLOP = 6f
/** Letting go this close to level snaps back to level. */
private const val LEVEL_SNAP = 2f

private fun Offset.turned(degrees: Float): Offset {
    val a = Math.toRadians(degrees.toDouble()); val c = cos(a).toFloat(); val s = sin(a).toFloat()
    return Offset(x * c - y * s, x * s + y * c)
}

/**
 * Lets the photo move freely while zoomed in, with up to half a screen of
 * slack past its edges. Zooming all the way out brings it back to the centre.
 */
private fun clampPan(pan: Offset, zoom: Float, angle: Float, width: Int, height: Int): Offset {
    val slack = 0.5f * (zoom - 1f).coerceIn(0f, 1f)
    val a = Math.toRadians(angle.toDouble())
    val c = abs(cos(a)).toFloat(); val s = abs(sin(a)).toFloat()
    // Where the photo's middle may be, given how far its corners reach when turned.
    fun limit(v: Float, half: Float, size: Int): Float {
        val low = size - half - slack * size; val high = half + slack * size
        return if (low > high) size / 2f else v.coerceIn(low, high)
    }
    val toMiddle = (Offset(width / 2f, height / 2f) * zoom).turned(angle)
    val middle = pan + toMiddle
    return Offset(
        limit(middle.x, zoom * (c * width + s * height) / 2, width),
        limit(middle.y, zoom * (s * width + c * height) / 2, height),
    ) - toMiddle
}

@Composable
private fun FrozenMode(state: AppState, cameraVm: CameraViewModel, onEngine: () -> Unit) {
    // Track the frozen image view size for coordinate mapping
    var viewWidth by remember { mutableStateOf(0) }
    var viewHeight by remember { mutableStateOf(0) }

    // Pinch zoom / turn / pan. A point c of the unzoomed view is drawn at
    // (c * zoom).turned(angle) + pan. Starts as it was when the text was read.
    var zoom by remember(state.capturedBitmap) { mutableFloatStateOf(1f) }
    var pan by remember(state.capturedBitmap) { mutableStateOf(Offset.Zero) }
    var angle by remember(state.capturedBitmap) { mutableFloatStateOf(state.selAngle) }
    // Unzoomed but still turned, so a box dragged on screen stays a level box.
    fun unzoomed(p: Offset) = (p - pan) / zoom

    // Selection being dragged, in unzoomed coordinates turned by dragAngle
    var dragAngle by remember { mutableFloatStateOf(0f) }
    var dragStart by remember { mutableStateOf(Offset.Zero) }
    var dragEnd by remember { mutableStateOf(Offset.Zero) }
    var isDragging by remember { mutableStateOf(false) }

    // Not keyed on state.words: the gesture handler outlives each result and
    // would keep writing to the old state object.
    var selectedWord by remember { mutableStateOf<Int?>(null) }
    // Keyed on the text, not on the words: a second reading of the same area moves
    // boxes around, and that must not throw away the word the user tapped.
    LaunchedEffect(state.recognizedText) { selectedWord = null }
    val hasResults = state.recognizedText.isNotEmpty()
    // An index into a list that has since shrunk points at nothing.
    val chosen = selectedWord?.takeIf { it in state.words.indices }
    val current by rememberUpdatedState(state)

    // Image pixels -> unzoomed view coordinates (ContentScale.Fit)
    val baseScale = if (state.imageWidth > 0 && state.imageHeight > 0)
        minOf(viewWidth.toFloat() / state.imageWidth, viewHeight.toFloat() / state.imageHeight) else 1f
    val baseX = (viewWidth - state.imageWidth * baseScale) / 2f
    val baseY = (viewHeight - state.imageHeight * baseScale) / 2f

    // When results arrive, zoom in on the selection so labels have room. Again when the
    // view is first measured (coming back to a read photo) or resized (folding).
    val density = LocalDensity.current
    LaunchedEffect(hasResults, viewWidth, viewHeight) {
        if (!hasResults || baseScale <= 0f) return@LaunchedEffect
        val margin = with(density) { 28.dp.toPx() }
        val top = with(density) { 72.dp.toPx() }
        // The result bar, at its height with no word selected.
        val bottom = with(density) { 205.dp.toPx() }
        val sel = state.selection
        val w = (sel.width() * baseScale).coerceAtLeast(1f)
        val h = (sel.height() * baseScale).coerceAtLeast(1f)
        val z1 = minOf((viewWidth - margin * 2) / w, (viewHeight - top - bottom) / h).coerceIn(1f, AUTO_ZOOM_MAX)
        val centre = (Offset(sel.exactCenterX(), sel.exactCenterY()).turned(-state.selAngle) * baseScale +
            Offset(baseX, baseY)).turned(angle)
        val p1 = Offset(viewWidth / 2f, top + (viewHeight - top - bottom) / 2f) - centre * z1
        val z0 = zoom; val p0 = pan
        var last = z0 to p0
        animate(0f, 1f) { t, _ ->
            // Stop steering as soon as the user pinches or pans.
            if (zoom == last.first && pan == last.second) {
                zoom = z0 + (z1 - z0) * t
                pan = p0 + (p1 - p0) * t
                last = zoom to pan
            }
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onGloballyPositioned { val s = it.size; if (s.width > 0) { viewWidth = s.width; viewHeight = s.height } }
    ) {
        // Frozen capture image
        state.capturedBitmap?.let { bmp ->
            Image(bitmap = bmp.asImageBitmap(), contentDescription = null,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    transformOrigin = TransformOrigin(0f, 0f)
                    scaleX = zoom; scaleY = zoom; rotationZ = angle
                    translationX = pan.x; translationY = pan.y
                },
                contentScale = ContentScale.Fit,
                // Dimmed once, when the area is picked: never flashed darker and
                // lighter for each reading, which reads as the screen twitching.
                alpha = if (state.hasSelection) 0.7f else 0.8f)
        }

        if (isDragging || (state.hasSelection && !hasResults)) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val a = dragStart * zoom; val b = dragEnd * zoom
                val topLeft = Offset(minOf(a.x, b.x), minOf(a.y, b.y))
                val size = Size(kotlin.math.abs(a.x - b.x), kotlin.math.abs(a.y - b.y))
                if (size.width > 2f || size.height > 2f) {
                    withTransform({ translate(pan.x, pan.y); rotate(angle - dragAngle, Offset.Zero) }) {
                        drawRect(color = Color(0x227EF29A), topLeft = topLeft, size = size)
                        drawRect(color = GLOW, topLeft = topLeft, size = size, style = Stroke(width = 2f))
                    }
                }
            }
        }

        // Pinyin over each character, gloss beside each word. Drawn from whatever
        // the stabiliser is holding, so it stays put while a reading is in flight.
        // The EN style replaces both with translation captions over the sentences.
        if (state.words.isNotEmpty() && !state.englishOverlay) {
            val corner = (Offset(baseX, baseY) * zoom).turned(angle) + pan
            AnnotationOverlay(
                words = state.words,
                scale = baseScale * zoom,
                offsetX = corner.x, offsetY = corner.y, degrees = angle - state.selAngle,
                selected = chosen,
                modifier = Modifier.fillMaxSize(),
            )
        }

        // A number at each sentence of a whole-image reading, matching the numbered
        // list in the bottom bar. Same coordinate space as the annotation overlay.
        state.wholeImage?.let { wi ->
            if (wi.sentences.isNotEmpty()) {
                val corner = (Offset(baseX, baseY) * zoom).turned(angle) + pan
                SentenceBadges(
                    sentences = wi.sentences,
                    scale = baseScale * zoom,
                    offsetX = corner.x, offsetY = corner.y,
                    degrees = angle - state.selAngle,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // EN style: each sentence's translation as a caption pill over its box,
        // in place of the pinyin and gloss pills.
        if (state.englishOverlay) {
            state.wholeImage?.let { wi ->
                if (wi.sentences.isNotEmpty()) {
                    val corner = (Offset(baseX, baseY) * zoom).turned(angle) + pan
                    TranslationOverlay(
                        sentences = wi.sentences,
                        translations = wi.translations,
                        scale = baseScale * zoom,
                        offsetX = corner.x, offsetY = corner.y,
                        degrees = angle - state.selAngle,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        // Gestures. Two fingers always zoom, turn and pan. One finger draws the
        // selection, or pans / taps words once results are showing.
        Box(Modifier.fillMaxSize().pointerInput(state.capturedBitmap) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val results = current.recognizedText.isNotEmpty()
                val canSelect = !results && !current.isProcessing
                var transforming = false
                var moved = false
                var twist = 0f; var turning = false
                while (true) {
                    val event = awaitPointerEvent()
                    val pressed = event.changes.filter { it.pressed }
                    if (pressed.size > 1) { transforming = true; isDragging = false }
                    if (pressed.isEmpty()) break

                    if (transforming) {
                        // The centroid jumps when a finger lands or lifts; skip that event.
                        if (event.changes.all { it.pressed && it.previousPressed }) {
                            val z = (zoom * event.calculateZoom()).coerceIn(1f, ZOOM_MAX)
                            val from = event.calculateCentroid(useCurrent = false)
                            val to = event.calculateCentroid(useCurrent = true)
                            val turn = event.calculateRotation()
                            twist += turn
                            // Once past the slop, the photo follows the fingers for the rest of the gesture.
                            val d = if (turning) turn else if (abs(twist) > TWIST_SLOP) { turning = true; 0f } else 0f
                            angle += d
                            pan = clampPan(to - ((from - pan) * (z / zoom)).turned(d), z, angle, size.width, size.height)
                            zoom = z
                        }
                    } else {
                        val pos = pressed.first().position
                        if (!moved && (pos - down.position).getDistance() > viewConfiguration.touchSlop) {
                            moved = true
                            if (canSelect) { dragStart = unzoomed(down.position); dragAngle = angle; isDragging = true }
                        }
                        if (moved && canSelect) dragEnd = unzoomed(pos)
                        else if (moved) pan = clampPan(pan + event.calculatePan(), zoom, angle, size.width, size.height)
                    }
                    event.changes.forEach { it.consume() }
                }

                if (turning) {
                    angle -= 360f * round(angle / 360f)
                    if (abs(angle) < LEVEL_SNAP) {
                        // Level about the middle of the screen, so the view doesn't jump.
                        val mid = Offset(size.width / 2f, size.height / 2f)
                        pan = mid - (mid - pan).turned(-angle)
                        angle = 0f
                    }
                }

                if (isDragging) {
                    isDragging = false
                    val l = minOf(dragStart.x, dragEnd.x); val t = minOf(dragStart.y, dragEnd.y)
                    val r = maxOf(dragStart.x, dragEnd.x); val b = maxOf(dragStart.y, dragEnd.y)
                    // Minimum size is judged on screen, so small text can be selected when zoomed in.
                    if ((r - l) * zoom > 20f && (b - t) * zoom > 20f) {
                        val img = current
                        val fit = minOf(size.width.toFloat() / img.imageWidth, size.height.toFloat() / img.imageHeight)
                        val corner = Offset((size.width - img.imageWidth * fit) / 2f, (size.height - img.imageHeight * fit) / 2f).turned(dragAngle)
                        cameraVm.onSelection(RectF((l - corner.x) / fit, (t - corner.y) / fit, (r - corner.x) / fit, (b - corner.y) / fit), dragAngle)
                    }
                } else if (!moved && !transforming && results) {
                    // Tap a word for its full definition; tap elsewhere to reselect.
                    val s = current
                    val fit = minOf(size.width.toFloat() / s.imageWidth, size.height.toFloat() / s.imageHeight)
                    val photo = unzoomed(down.position).turned(-angle) -
                        Offset((size.width - s.imageWidth * fit) / 2f, (size.height - s.imageHeight * fit) / 2f)
                    val (x, y) = (photo / fit).turned(s.selAngle)
                    val hit = s.words.indices.filter { i ->
                        val w = s.words[i]; val box = w.box
                        val slop = minOf(box.width(), box.height()) * 0.4f
                        (w.gloss.isNotEmpty() || w.pinyin.isNotEmpty()) &&
                            x in (box.left - slop)..(box.right + slop) && y in (box.top - slop)..(box.bottom + slop)
                    }.minByOrNull { i ->
                        s.words[i].chars.minOf { ch -> (Offset(ch.box.centerX(), ch.box.centerY()) - Offset(x, y)).getDistance() }
                    }
                    if (hit != null) selectedWord = if (selectedWord == hit) null else hit
                    else cameraVm.reselect()
                }
            }
        })

        if (hasResults) {
            ResultBar(
                state = state,
                selected = chosen?.let { state.words[it] },
                cameraVm = cameraVm,
                onEngine = onEngine,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }

        DictionaryButton(cameraVm, Modifier.align(Alignment.TopEnd))

        // Processing indicator
        if (state.isProcessing) CircularProgressIndicator(Modifier.align(Alignment.Center), color = GLOW)

        // "Tap and drag to select text" hint when frozen with no action yet
        if (state.capturedBitmap != null && !state.hasSelection && !state.isProcessing && state.recognizedText.isEmpty()) {
            Box(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(start = 24.dp, end = 24.dp, top = 72.dp)) {
                Card(colors = CardDefaults.cardColors(containerColor = CARD_BG), shape = RoundedCornerShape(8.dp)) {
                    Text("Drag a box around the text, read the whole image, or read a menu. Use two fingers to zoom, turn and move.",
                        modifier = Modifier.padding(12.dp),
                        color = Color.White, fontSize = 13.sp)
                }
            }
            // Also the whole-image read and the retake button
            Row(Modifier.align(Alignment.BottomCenter).padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                FilledTonalButton(onClick = { cameraVm.readWholeImage(angle) }) {
                    Text("Whole image", fontSize = 13.sp, color = Color.White)
                }
                FilledTonalButton(onClick = { cameraVm.readMenu(angle) }) {
                    Text("Menu", fontSize = 13.sp, color = Color.White)
                }
                FilledTonalButton(onClick = { cameraVm.setEnglishOverlay(!state.englishOverlay) }) {
                    Text(if (state.englishOverlay) "EN ✓" else "EN", fontSize = 13.sp,
                        color = if (state.englishOverlay) GLOW else Color.White)
                }
                TextButton(onClick = { cameraVm.retake() }) {
                    Icon(Icons.Default.Replay, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp)); Text(if (state.fromCamera) "Retake" else "Camera", color = Color.White)
                }
            }
        }
    }
}

/** Bottom bar: the passage's translation, the tapped word's dictionary entries, and actions. */
@Composable
private fun ResultBar(
    state: AppState, selected: AnnotatedWord?, cameraVm: CameraViewModel, onEngine: () -> Unit, modifier: Modifier,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CARD_BG),
        shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
        // Swallow taps so they don't reach the reselect handler underneath.
        modifier = modifier.fillMaxWidth().pointerInput(Unit) { detectTapGestures { } },
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            val modelStatus by Models.status.collectAsStateWithLifecycle()
            val density = LocalDensity.current
            // The translation sits in a box of a fixed number of lines. Its height is a
            // constant, not the length of the string, so a longer or shorter reading
            // cannot grow or shrink the bar — the whole screen would shift with it.
            // Anything longer than the box scrolls.
            val translationLines = if (selected != null) 2 else TRANSLATION_LINES
            Box(Modifier.fillMaxWidth().height(with(density) { (TRANSLATION_LINE_HEIGHT * translationLines).toDp() })) {
                val wi = state.wholeImage
                val hasList = wi != null && wi.sentences.isNotEmpty() &&
                    (state.isTranslating || wi.translations.any { it.isNotEmpty() })
                if (hasList) {
                    // A whole-image reading: one numbered line per sentence, filling in
                    // as the engine answers. The numbers match the badges on the photo.
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                        wi!!.sentences.forEachIndexed { i, _ ->
                            val english = wi.translations.getOrElse(i) { "" }
                            Text("${i + 1}. ${english.ifEmpty { "…" }}",
                                fontSize = 15.sp, color = if (english.isEmpty()) Color(0xFF999999) else Color.White,
                                lineHeight = TRANSLATION_LINE_HEIGHT)
                        }
                    }
                } else if (state.translation.isNotEmpty()) {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                        Text(state.translation, fontSize = 15.sp, color = Color.White,
                            lineHeight = TRANSLATION_LINE_HEIGHT)
                    }
                } else {
                    Text(
                        when {
                            !state.isTranslating -> "Couldn't translate the whole passage"
                            modelStatus == Models.Status.DOWNLOADING -> "Downloading the translation model (about 30 MB, once)…"
                            modelStatus == Models.Status.WAITING_FOR_NETWORK -> "The translation model downloads once you're online"
                            else -> "Translating…"
                        },
                        fontSize = 13.sp, color = Color(0xFF999999))
                }
            }
            if (selected != null) {
                HorizontalDivider(Modifier.padding(vertical = 8.dp), color = Color(0xFF333333))
                Column(Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState())) {
                    Text(selected.text, fontSize = 24.sp, color = Color.White, fontWeight = FontWeight.Bold)
                    if (selected.readings.isEmpty()) Text(selected.pinyin, fontSize = 16.sp, color = GLOW)
                    selected.readings.forEach { r ->
                        Text(r.pinyin, fontSize = 16.sp, color = GLOW, modifier = Modifier.padding(top = 4.dp))
                        Text(r.english, fontSize = 14.sp, color = Color(0xFFDDDDDD), lineHeight = 19.sp)
                    }
                }
            } else {
                Text(if (state.englishOverlay) "EN style: translations over the text"
                     else "Tap a word for its full definition",
                    fontSize = 12.sp, color = Color(0xFF999999),
                    modifier = Modifier.padding(top = 4.dp))
            }
            // Reserved to a fixed height like the translation: the comparison result
            // lands a moment after the first reading, and must not resize the bar when
            // it does, nor when its own wording gets longer.
            Box(Modifier.fillMaxWidth().height(READING_STATUS_HEIGHT)) {
                if (state.readings.isNotEmpty()) {
                    Text(if (state.readings.size == 1) "Every scan read the same text"
                        else "Reading ${state.readingIndex + 1} of ${state.readings.size}. Looks wrong? Try the next one.",
                        fontSize = 12.sp, lineHeight = 16.sp, color = GLOW, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                }
            }
            // One row that scrolls sideways: the buttons never wrap onto a second line,
            // so the bar is the same height whatever word is being looked at.
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                TextButton(onClick = { cameraVm.nextReading() }, enabled = state.readings.size > 1) {
                    Text("Next reading", fontSize = 12.sp)
                }
                TextButton(onClick = { cameraVm.saveWord() }, enabled = !state.saved) {
                    Text(if (state.saved) "Saved" else "Save", fontSize = 12.sp,
                        color = if (state.saved) Color.Gray else GLOW)
                }
                TextButton(onClick = { cameraVm.openInPleco(selected?.text) }) {
                    Text(if (selected != null) "${selected.text} in Pleco" else "Open in Pleco", fontSize = 12.sp, color = GLOW)
                }
                TextButton(onClick = { cameraVm.reselect() }) {
                    Text("Reselect", fontSize = 12.sp, color = Color(0xFFBBBBBB))
                }
                TextButton(onClick = { cameraVm.setEnglishOverlay(!state.englishOverlay) }) {
                    Text(if (state.englishOverlay) "EN ✓" else "EN", fontSize = 12.sp,
                        color = if (state.englishOverlay) GLOW else Color(0xFF888888))
                }
                TextButton(onClick = { cameraVm.retake() }) {
                    Text(if (state.fromCamera) "Retake" else "Camera", fontSize = 12.sp, color = Color(0xFF888888))
                }
                TextButton(onClick = onEngine) { Text("OCR", fontSize = 12.sp, color = Color(0xFF888888)) }
            }
        }
    }
}
