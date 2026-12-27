package com.pinyinpeek.camera

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.camera.core.ImageProxy
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.pinyinpeek.dictionary.Word
import com.pinyinpeek.dictionary.WordDatabase
import com.pinyinpeek.ocr.OcrEngine
import com.pinyinpeek.ocr.OcrResult
import com.pinyinpeek.ocr.INTERIM_MIN_CONFIDENCE
import com.pinyinpeek.ocr.Sentence
import com.pinyinpeek.ocr.MenuReader
import com.pinyinpeek.ocr.SentenceSplitter
import com.pinyinpeek.ocr.rankReadings
import com.pinyinpeek.ocr.recognizeArea
import com.pinyinpeek.ocr.recognizeManyWays
import com.pinyinpeek.pinyin.PinyinConverter
import com.pinyinpeek.pleco.PlecoIntegration
import com.pinyinpeek.translation.AnnotatedWord
import com.pinyinpeek.translation.Models
import com.pinyinpeek.translation.TranslationMemory
import com.pinyinpeek.translation.WordAnnotator
import com.pinyinpeek.Boost
import com.pinyinpeek.PinyinPeekApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import com.pinyinpeek.ocr.OcrLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

data class AppState(
    val isPreview: Boolean = true,
    /** False when the photo is a screen the floating button read, not a camera shot. */
    val fromCamera: Boolean = true,
    val isProcessing: Boolean = false,
    val capturedBitmap: Bitmap? = null,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val hasSelection: Boolean = false,
    /** Selected area, in photo pixels after turning the photo by [selAngle] degrees. */
    val selection: Rect = Rect(),
    val selAngle: Float = 0f,
    val recognizedText: String = "",
    /** Words with per-character pinyin, boxes in the same turned pixels as [selection]. */
    val words: List<AnnotatedWord> = emptyList(),
    val translation: String = "",
    val saved: Boolean = false,
    val isTranslating: Boolean = false,
    /** Every distinct reading of the selection, most believable first. Empty until compared. */
    val readings: List<OcrResult> = emptyList(),
    val readingIndex: Int = 0,
    /** The sentences of a whole-image reading and their translations. Null for a selection. */
    val wholeImage: WholeImage? = null,
    /** EN style: translation captions over the photo instead of pinyin and gloss pills. */
    val englishOverlay: Boolean = false,
)

/**
 * A whole-image reading: the sentences it was split into, and the translation of
 * each. [translations] runs parallel to [sentences]; an empty entry is a sentence
 * the engine has not answered for yet, so the bar can fill in one sentence at a
 * time instead of arriving all at once.
 */
data class WholeImage(val sentences: List<Sentence>, val translations: List<String>)

/** A screen the user can return to from the camera. */
data class LastView(val state: AppState, val showDict: Boolean, val thumbnail: Bitmap?)

class CameraViewModel(application: Application) : AndroidViewModel(application) {

    private val db = WordDatabase.get(application)
    private val annotator by lazy { WordAnnotator(getApplication<PinyinPeekApp>().dictionary) }

    private val _state = MutableStateFlow(AppState())
    val state = _state.asStateFlow()

    private val lastViewFlow = getApplication<PinyinPeekApp>().lastView
    val lastView = lastViewFlow.asStateFlow()

    private val _showDict = MutableStateFlow(false)
    val showDict = _showDict.asStateFlow()

    private var translateJob: Job? = null
    private var scanJob: Job? = null

    /** Holds the labels on the page between readings, so they neither drift nor blink. */
    private val stabilizer = AnnotationStabilizer()

    /**
     * What this selection is and which way it runs, decided once. Without it a look
     * that reads differently could swap the pinyin direction or the translation
     * engine mid-selection, and the overlay would lay itself out again between two
     * looks at the same page.
     */
    private val sourcePin = SourcePin()

    /** Translations already made, so re-reading a line costs nothing and never blanks the bar. */
    private val translations = TranslationMemory()

    /** Whether the current read covers the whole photo rather than a selection. */
    private var wholeMode = false
    private var menuMode = false

    private suspend fun annotate(lines: List<OcrLine>, dx: Float, dy: Float) =
        withContext(Dispatchers.Default) { annotator.annotate(lines, dx, dy, sourcePin.vertical) }

    /**
     * Fills in the sentence translation, waiting for the model to download if it must.
     * The previous translation stays on screen meanwhile: emptying and refilling the
     * bar between readings is itself a jump.
     */
    private fun translate(text: String) {
        translateJob?.cancel()
        // A line read again comes back from memory in the same frame, which is the
        // whole point of the cache: no blank bar, no second wait.
        translations.get(text)?.let { remembered ->
            _state.value = _state.value.copy(translation = remembered, isTranslating = false)
            return
        }
        // Pinned once per selection: text that is not Chinese is not run through a
        // Chinese→English engine, and that choice cannot flip halfway through.
        if (!sourcePin.translates) {
            _state.value = _state.value.copy(translation = text, isTranslating = false)
            return
        }
        _state.value = _state.value.copy(isTranslating = true)
        translateJob = viewModelScope.launch {
            val t0 = android.os.SystemClock.elapsedRealtime()
            val translation = try {
                Models.translate(text)
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                Log.w("PinyinPeek", "translation failed: " + e.message)
                ""
            }
            Log.d("PinyinPeek", "translated ${text.length} chars in ${android.os.SystemClock.elapsedRealtime() - t0}ms")
            translations.put(text, translation)
            _state.value = _state.value.copy(translation = translation, isTranslating = false)
        }
    }

    /** Pins the selection on its first reading; every later reading for it is a no-op. */
    private fun pinFor(reading: OcrResult) {
        if (reading.text.isBlank()) return
        if (sourcePin.pin(reading.text, reading.lines.map { it.vertical })) {
            Log.d("PinyinPeek", "pinned: ${sourcePin.script} vertical=${sourcePin.vertical} for ${reading.text.take(12)}")
        }
    }

    fun captureFrame(imageProxy: ImageProxy, onFailure: () -> Unit) {
        viewModelScope.launch {
            val t0 = android.os.SystemClock.elapsedRealtime()
            val bitmap = withContext(Dispatchers.Default) { imageProxyToBitmap(imageProxy) }
            Log.d("PinyinPeek", "shutter: decode+rotate ${android.os.SystemClock.elapsedRealtime() - t0}ms")
            if (bitmap == null) { onFailure(); return@launch }
            _state.value = _state.value.copy(isPreview = false, capturedBitmap = bitmap,
                imageWidth = bitmap.width, imageHeight = bitmap.height)
        }
    }

    /**
     * Reads the text in [area], which is in the photo's pixels after turning the photo
     * [degrees] clockwise about its top-left corner.
     *
     * Shows a first reading at once, then looks again in several filtered ways and swaps
     * in a more believable reading if there is one.
     */
    fun onSelection(area: RectF, degrees: Float) {
        val s = _state.value; val bmp = s.capturedBitmap ?: return
        val bounds = RectF(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat())
        Matrix().apply { postRotate(degrees) }.mapRect(bounds)
        if (!bounds.intersect(area)) return
        val rect = Rect(bounds.left.toInt(), bounds.top.toInt(),
            bounds.right.toInt().coerceAtLeast(bounds.left.toInt() + 1), bounds.bottom.toInt().coerceAtLeast(bounds.top.toInt() + 1))
        scan(bmp, rect, degrees, whole = _state.value.englishOverlay)
    }

    /**
     * Switches the overlay between pinyin and gloss pills and translation
     * captions over the photo. A read that is already on screen is taken again
     * in the new style, so the toggle answers at once; the choice sticks for
     * the reads that follow.
     */
    fun setEnglishOverlay(on: Boolean) {
        if (_state.value.englishOverlay == on) return
        _state.value = _state.value.copy(englishOverlay = on)
        val s = _state.value
        val bmp = s.capturedBitmap ?: return
        if (!s.hasSelection || s.recognizedText.isEmpty()) return
        scan(bmp, s.selection, s.selAngle, whole = on)
    }

    /**
     * Reads the entire photo instead of a selection: every line is recognised, the
     * lines are split into sentences natively, and each sentence is translated on its
     * own. [degrees] is the turn the photo is showing at, exactly as for [onSelection].
     */
    fun readWholeImage(degrees: Float) {
        val s = _state.value; val bmp = s.capturedBitmap ?: return
        val bounds = RectF(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat())
        Matrix().apply { postRotate(degrees) }.mapRect(bounds)
        val rect = Rect(bounds.left.toInt(), bounds.top.toInt(),
            bounds.right.toInt().coerceAtLeast(bounds.left.toInt() + 1), bounds.bottom.toInt().coerceAtLeast(bounds.top.toInt() + 1))
        scan(bmp, rect, degrees, whole = true)
    }

    /**
     * Reads the entire photo as a menu: the same scan, then the reading is pruned
     * to the board — the stall around it is not menu — and the section headings
     * get their native translation. [degrees] as for [readWholeImage].
     */
    fun readMenu(degrees: Float) {
        val s = _state.value; val bmp = s.capturedBitmap ?: return
        val bounds = RectF(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat())
        Matrix().apply { postRotate(degrees) }.mapRect(bounds)
        val rect = Rect(bounds.left.toInt(), bounds.top.toInt(),
            bounds.right.toInt().coerceAtLeast(bounds.left.toInt() + 1), bounds.bottom.toInt().coerceAtLeast(bounds.top.toInt() + 1))
        scan(bmp, rect, degrees, whole = true, menu = true)
    }

    /**
     * The shared scan behind both reads: recognises [rect] of [bmp] — the photo's
     * pixels after turning it [degrees] clockwise about its top-left corner — shows a
     * first reading at once, then looks again in several filtered ways and swaps in a
     * more believable reading if there is one. [whole] marks a reading of the entire
     * photo, which is translated sentence by sentence instead of as one passage.
     */
    private fun scan(bmp: Bitmap, rect: Rect, degrees: Float, whole: Boolean, menu: Boolean = false) {
        // A new area means new labels: nothing from the last one may be matched onto it.
        stabilizer.clear()
        // ... and a new area gets its own pinned language and direction, once.
        sourcePin.clear()
        translateJob?.cancel()
        wholeMode = whole
        menuMode = menu
        val s = _state.value
        val selecting = s.copy(hasSelection = true, isProcessing = true, selection = rect, selAngle = degrees,
            recognizedText = "", words = emptyList(), translation = "", isTranslating = false,
            saved = false, readings = emptyList(), readingIndex = 0, wholeImage = null)
        _state.value = selecting

        scanJob?.cancel()
        scanJob = viewModelScope.launch {
            try {
                val t0 = android.os.SystemClock.elapsedRealtime()
                // The look the user waits for is read with a confidence floor: a block
                // that barely cleared the detector here is what blinks on the next pass.
                val first = withContext(Dispatchers.Default) {
                    OcrEngine.recognizeArea(bmp, rect, degrees, INTERIM_MIN_CONFIDENCE)
                }
                // Pinned before anything is drawn from it, and only once per selection.
                pinFor(first)
                if (first.text.isNotBlank()) show(first)
                val t1 = android.os.SystemClock.elapsedRealtime()
                // Only these are worth a boost: one look is over before the phone has sped up.
                val readings = Boost.during {
                    val all = OcrEngine.recognizeManyWays(bmp, rect, degrees) + first
                    rankReadings(all.filter { it.text.isNotBlank() }, annotator::wordShare)
                }
                Log.d("PinyinPeek", "read in ${t1 - t0}ms, then ${readings.size} readings in ${android.os.SystemClock.elapsedRealtime() - t1}ms, first was best=${readings.firstOrNull()?.text == first.text}")
                when {
                    // Nothing readable came back: whatever is on screen stays there.
                    readings.isEmpty() -> _state.value = _state.value.copy(isProcessing = false)
                    readings[0].text == first.text -> _state.value = _state.value.copy(readings = readings)
                    else -> show(readings[0], readings = readings, final = true)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e("PinyinPeek", "scan failed: " + e.message)
                _state.value = _state.value.copy(isProcessing = false)
            }
        }
    }

    /**
     * Puts [reading] on screen and starts translating it.
     *
     * The boxes go through [stabilizer], so a reading of an area already on screen
     * only moves what really differs, and words the reading agrees with keep the
     * positions they already had.
     */
    private suspend fun show(reading: OcrResult, readings: List<OcrResult>? = null, final: Boolean = false) {
        val s = _state.value
        // Never annotate before the selection is pinned: the first reading decides the
        // direction every label on this selection is laid out in.
        pinFor(reading)
        val words = stabilizer.accept(
            annotate(reading.lines, s.selection.left.toFloat(), s.selection.top.toFloat()),
            final = final,
        )
        val saved = db.wordDao().exists(reading.text)
        val newText = s.recognizedText != reading.text
        _state.value = s.copy(isProcessing = false, recognizedText = reading.text, words = words,
            saved = saved, readings = readings ?: s.readings)
        // Only translate text that is new; saying the same thing again would only
        // flicker the bottom bar. A whole-image reading is new when its sentences
        // are: the list it already shows carries the translations across itself.
        val shouldTranslate = if (wholeMode) newText || s.wholeImage == null
                              else newText || (!s.isTranslating && s.translation.isEmpty())
        if (shouldTranslate) {
            if (wholeMode) translateWhole(reading) else translate(reading.text)
        }
    }

    /**
     * Splits a whole-image reading into sentences and translates each one on its own:
     * an engine given one complete sentence translates it far better than the same
     * text glued into a wall. Sentences whose text did not change since the last
     * reading keep their translations, so a better reading never blanks the bar.
     */
    private fun translateWhole(reading: OcrResult) {
        translateJob?.cancel()
        val dx = _state.value.selection.left.toFloat(); val dy = _state.value.selection.top.toFloat()
        val base = if (menuMode) MenuReader.read(reading.lines) else SentenceSplitter.split(reading.lines)
        val sentences = base.map { s ->
            s.copy(box = RectF(s.box).apply { offset(dx, dy) })
        }
        // Pinned once per read: text that is not Chinese is not run through a
        // Chinese→English engine, and that choice cannot flip halfway through.
        if (!sourcePin.translates || sentences.isEmpty()) {
            _state.value = _state.value.copy(translation = reading.text, isTranslating = false)
            return
        }
        // Menu mode: the section headings have a native translation — the engine
        // reads 包点 as "packet point" — and memory hands it to the runner for free.
        if (menuMode) {
            for (s in sentences) MenuReader.headingTranslation(s.text)?.let { translations.put(s.text, it) }
        }
        val current = _state.value.wholeImage
        val seed = MutableList(sentences.size) { i ->
            current?.let { c ->
                if (c.sentences.getOrNull(i)?.text == sentences[i].text) c.translations.getOrElse(i) { "" } else ""
            } ?: ""
        }
        _state.value = _state.value.copy(wholeImage = WholeImage(sentences, seed))
        runSentenceTranslation(sentences, seed)
    }

    /**
     * Translates [sentences] one at a time, publishing after each so the bar fills in
     * instead of arriving all at once. [seed] carries the translations already known;
     * only the gaps go to the engine, and a gap already in memory comes back free.
     */
    private fun runSentenceTranslation(sentences: List<Sentence>, seed: List<String>) {
        translateJob?.cancel()
        _state.value = _state.value.copy(isTranslating = true)
        translateJob = viewModelScope.launch {
            val out = MutableList(sentences.size) { seed.getOrElse(it) { "" } }
            for (i in sentences.indices) {
                if (out[i].isNotEmpty()) continue
                val text = sentences[i].text
                val english = translations.get(text) ?: try {
                    Models.translate(text)
                } catch (e: Exception) {
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    Log.w("PinyinPeek", "sentence translation failed: " + e.message)
                    ""
                }
                if (english.isNotEmpty()) {
                    translations.put(text, english)
                    out[i] = english
                    _state.value = _state.value.copy(
                        wholeImage = _state.value.wholeImage?.copy(translations = out.toList()))
                }
            }
            _state.value = _state.value.copy(isTranslating = false)
            Log.d("PinyinPeek", "whole image: ${out.count { it.isNotEmpty() }}/${sentences.size} sentences translated")
        }
    }

    /** For when the text was still misread: shows the next most believable reading. */
    fun nextReading() {
        val s = _state.value
        if (s.readings.size < 2) return
        val index = (s.readingIndex + 1) % s.readings.size
        scanJob?.cancel()
        scanJob = viewModelScope.launch {
            _state.value = _state.value.copy(readingIndex = index)
            show(s.readings[index], final = true)
        }
    }

    /** Sets the current screen aside and shows the camera. Does nothing if already there. */
    fun leaveForCamera(thumbnail: () -> Bitmap?) {
        val s = _state.value
        if (s.isPreview && !_showDict.value) return
        // Stop unfinished work, which would otherwise overwrite the camera screen.
        scanJob?.cancel(); translateJob?.cancel()
        stabilizer.clear()
        lastViewFlow.value = LastView(
            s.copy(isProcessing = false, isTranslating = false, hasSelection = s.recognizedText.isNotEmpty()),
            _showDict.value, thumbnail())
        _state.value = AppState()
        _showDict.value = false
    }

    fun returnToLastView() {
        val last = lastViewFlow.value ?: return
        lastViewFlow.value = null
        _state.value = last.state
        _showDict.value = last.showDict
        val wi = last.state.wholeImage
        when {
            // A whole-image reading left half-translated picks its gaps back up; the
            // sentences it already has come from memory in the same frame.
            wi != null && wi.translations.any { it.isEmpty() } -> {
                wholeMode = true
                runSentenceTranslation(wi.sentences, wi.translations)
            }
            wi == null && last.state.recognizedText.isNotEmpty() && last.state.translation.isEmpty() -> {
                wholeMode = false
                translate(last.state.recognizedText)
            }
        }
    }

    fun reselect() {
        scanJob?.cancel()
        translateJob?.cancel()
        stabilizer.clear()
        sourcePin.clear()
        wholeMode = false
        val s = _state.value
        _state.value = s.copy(hasSelection = false,
            recognizedText = "", words = emptyList(), translation = "", isTranslating = false, saved = false, readings = emptyList(), readingIndex = 0, wholeImage = null)
    }

    fun saveWord() {
        val s = _state.value; if (s.recognizedText.isBlank() || s.saved) return
        viewModelScope.launch {
            val fp = s.words.map { it.pinyin }.filter { it.isNotEmpty() }.joinToString(" ")
            val english = s.translation.ifBlank {
                s.words.filter { it.gloss.isNotEmpty() }.joinToString(" · ") { it.text + ": " + it.gloss }
            }
            db.wordDao().insert(Word(chinese = s.recognizedText, pinyin = fp,
                pinyinPlain = PinyinConverter.stripTones(fp), english = english))
            if (_state.value.recognizedText == s.recognizedText) _state.value = _state.value.copy(saved = true)
        }
    }

    /** Looks up [word], or the whole passage when no word is selected. */
    fun openInPleco(word: String?) {
        val text = word ?: _state.value.recognizedText.ifBlank { return }
        PlecoIntegration.lookUp(getApplication(), text)
    }

    fun retake() {
        scanJob?.cancel(); translateJob?.cancel(); stabilizer.clear(); sourcePin.clear()
        wholeMode = false
        _state.value = AppState()
    }
    fun toggleDict() { _showDict.value = !_showDict.value }

    /** Opens a picture chosen in the photo picker or shared by another app. */
    fun openPhoto(uri: Uri) {
        scanJob?.cancel(); translateJob?.cancel(); stabilizer.clear(); sourcePin.clear()
        wholeMode = false
        _showDict.value = false
        _state.value = AppState(isPreview = false, fromCamera = false, isProcessing = true)
        scanJob = viewModelScope.launch {
            val photo = withContext(Dispatchers.IO) { loadPhoto(getApplication(), uri) }
            if (photo != null) showPhoto(photo)
            else {
                Toast.makeText(getApplication(), "Couldn't open that picture", Toast.LENGTH_SHORT).show()
                _state.value = AppState()
            }
        }
    }

    /**
     * Shows [photo] as the frozen screen, so text can be boxed on it.
     * Used for the screen the floating button read.
     */
    fun showPhoto(photo: Bitmap) {
        scanJob?.cancel(); translateJob?.cancel()
        wholeMode = false
        _showDict.value = false
        _state.value = AppState(isPreview = false, fromCamera = false, capturedBitmap = photo,
            imageWidth = photo.width, imageHeight = photo.height)
    }

    private fun imageProxyToBitmap(proxy: ImageProxy): Bitmap? {
        val rot = proxy.imageInfo.rotationDegrees
        val crop = android.graphics.Rect(proxy.cropRect)
        return try {
            val raw = if (proxy.format == ImageFormat.JPEG) {
                val buf = proxy.planes[0].buffer; val bytes = ByteArray(buf.remaining()).also { buf.get(it) }; proxy.close()
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } else {
                val y = proxy.planes[0]; val u = proxy.planes[1]; val v = proxy.planes[2]
                val yb = y.buffer; val ub = u.buffer; val vb = v.buffer
                val ys = yb.remaining(); val us = ub.remaining(); val vs = vb.remaining()
                val nv21 = ByteArray(ys + us + vs); yb.get(nv21, 0, ys)
                if (u.pixelStride == 1) { ub.get(nv21, ys, us); vb.get(nv21, ys + us, vs) }
                else for (r in 0 until proxy.height / 2) for (c in 0 until proxy.width / 2) {
                    val idx = r * u.rowStride + c * u.pixelStride
                    nv21[ys + r * proxy.width + c * 2] = vb.get(idx)
                    nv21[ys + r * proxy.width + c * 2 + 1] = ub.get(idx)
                }
                proxy.close()
                val yuv = android.graphics.YuvImage(nv21, ImageFormat.NV21, proxy.width, proxy.height, null)
                val out = ByteArrayOutputStream()
                yuv.compressToJpeg(android.graphics.Rect(0, 0, proxy.width, proxy.height), 90, out)
                BitmapFactory.decodeByteArray(out.toByteArray(), 0, out.size())
            } ?: return null
            // Crop to what the preview showed, and rotate, in a single pass. Right-angle
            // turns map pixels exactly, so filtering would only cost time.
            if (!crop.intersect(0, 0, raw.width, raw.height)) crop.set(0, 0, raw.width, raw.height)
            val m = Matrix().apply { postRotate(rot.toFloat()) }
            Bitmap.createBitmap(raw, crop.left, crop.top, crop.width(), crop.height(), m, false)
                .also { if (it !== raw) raw.recycle() }
        } catch (e: Exception) { try { proxy.close() } catch (_: Exception) {}; null }
    }
}
