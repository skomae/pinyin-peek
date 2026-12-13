package com.pinyinpeek.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.util.Log

/** One recognised character with its box in image pixels. */
data class OcrChar(val char: Char, val box: RectF)

/** One recognised line of text, character by character. */
data class OcrLine(val chars: List<OcrChar>) {
    val text: String get() = chars.joinToString("") { it.char.toString() }

    /** Whether the line runs top to bottom; null for a single character. */
    val vertical: Boolean? get() {
        if (chars.size < 2) return null
        val a = chars.first().box; val b = chars.last().box
        return kotlin.math.abs(b.centerY() - a.centerY()) > kotlin.math.abs(b.centerX() - a.centerX())
    }
}

/** Result of an OCR pass. */
data class OcrResult(
    val lines: List<OcrLine>,
    /** How sure the recogniser was, 0 to 1. */
    val confidence: Float = 0f,
) {
    /** All lines joined with no separator (Chinese has no spaces). */
    val text: String get() = lines.joinToString("") { it.text }

    companion object {
        val EMPTY = OcrResult(emptyList())
    }
}

/**
 * Which on-device recogniser reads the text.
 *
 * The choice is the user's: [MLKIT] unless they pick [COLOROS] in settings. Nothing
 * switches engines behind their back — [COLOROS] that turns out to be unavailable falls
 * back to ML Kit for that read, and says so in the log.
 */
enum class OcrEngineChoice(val key: String, val label: String) {
    MLKIT("mlkit", "ML Kit"),
    COLOROS("coloros", "ColorOS OCR"),
    ;

    companion object {
        fun of(key: String?): OcrEngineChoice = entries.firstOrNull { it.key == key } ?: MLKIT
    }
}

/**
 * On-device Chinese text recognition, with per-character boxes.
 *
 * [recognize] is the whole public surface: callers say "read this bitmap" and get
 * [OcrResult] back, whichever engine is selected.
 */
object OcrEngine {

    private const val TAG = "OcrEngine"
    private const val PREFS = "pinyin_peek_settings"
    private const val KEY_ENGINE = "ocr_engine"

    @Volatile private var appContext: Context? = null

    @Volatile private var choice: OcrEngineChoice = OcrEngineChoice.MLKIT

    /** What the phone said last time it was asked about ColorOS OCR. Null until asked. */
    @Volatile private var colorOs: ColorOsAvailability? = null

    /** Called once from [com.pinyinpeek.PinyinPeekApp] so [recognize] can reach the phone. */
    fun init(context: Context) {
        appContext = context.applicationContext
        choice = OcrEngineChoice.of(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ENGINE, null)
        )
        Log.i(TAG, "engine=${choice.key} selected")
        NpuOcr.init(context.applicationContext)
    }

    /** The engine the user picked. */
    fun choice(): OcrEngineChoice = choice

    /** Remembers [engine] as the user's choice. Takes effect on the next read. */
    fun select(context: Context, engine: OcrEngineChoice) {
        choice = engine
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ENGINE, engine.key).apply()
        Log.i(TAG, "engine=${engine.key} selected by user")
    }

    /**
     * Whether ColorOS OCR can be used here. Asked once per process, because the answer
     * only changes when the phone's software does.
     */
    suspend fun colorOsAvailability(): ColorOsAvailability {
        colorOs?.let { return it }
        val context = appContext
        val answer = if (context == null) {
            ColorOsAvailability(false, "no application context")
        } else {
            ColorOsOcr.probe(context).also { colorOs = it }
        }
        Log.i(TAG, "coloros available=${answer.available} (${answer.reason})")
        return answer
    }

    /** Loads the bundled model by recognising a blank image. */
    suspend fun warmUp() { MlKitOcr.recognize(Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)) }

    /**
     * Recognises Chinese text in [bitmap], with per-character boxes, with the engine the
     * user selected.
     *
     * [minConfidence] drops lines the recogniser was not sure of. It is meant for
     * the quick looks taken while the user waits, not for the reading the app
     * settles on: a box that barely cleared the detector in one look and not the
     * next is what makes labels blink, but it may well be real text. Only ML Kit
     * reports per-line confidence, so the floor applies there.
     */
    suspend fun recognize(bitmap: Bitmap, minConfidence: Float = 0f): OcrResult =
        recognizeAs(choice, bitmap, minConfidence)

    /**
     * Recognises Chinese text on a picture of the screen: on the NPU when the user turned
     * that on and it can, otherwise like [recognize]. Only for screens, whose lines are
     * level: the NPU's reader can't follow the tilted and vertical text a camera sees.
     */
    suspend fun recognizeScreen(bitmap: Bitmap): OcrResult =
        (if (NpuOcr.on) NpuOcr.recognize(bitmap) else null) ?: recognize(bitmap)

    /**
     * Recognises with [engine], falling back to ML Kit if that engine cannot read here.
     * Public so the on-device self test can compare both engines on one picture.
     */
    suspend fun recognizeAs(
        engine: OcrEngineChoice,
        bitmap: Bitmap,
        minConfidence: Float = 0f,
    ): OcrResult {
        if (engine == OcrEngineChoice.COLOROS) {
            val available = colorOsAvailability()
            if (available.available) {
                val result = ColorOsOcr.recognize(bitmap)
                if (result != null) {
                    Log.i(TAG, "engine=coloros read ${result.lines.size} line(s), ${result.text.length} char(s)")
                    return result
                }
                Log.w(TAG, "engine=coloros read failed, falling back to mlkit")
            } else {
                Log.w(TAG, "engine=coloros unavailable, falling back to mlkit: ${available.reason}")
            }
        }
        return MlKitOcr.recognize(bitmap, minConfidence)
    }
}
