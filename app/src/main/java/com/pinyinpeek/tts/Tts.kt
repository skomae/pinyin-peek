package com.pinyinpeek.tts

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Locale

/**
 * The app's one voice. A line is read again only when its speaker is tapped; nothing here ever
 * speaks on its own, and there is nothing to configure.
 *
 * A tap replaces whatever is playing instead of queueing behind it, so tapping twice reads the
 * line twice rather than leaving two voices talking over each other. A phone with no voice for a
 * language stays silent for that line: the icon is a convenience, not a promise. Nothing crashes
 * and nothing explains itself on screen when a voice is missing.
 */
object Tts {
    private const val TAG = "PinyinPeek"

    /** The line being read, for its icon to light up. Null while nothing is playing. */
    val speaking = MutableStateFlow<String?>(null)

    private val main = Handler(Looper.getMainLooper())

    private var context: Context? = null
    private var engine: TextToSpeech? = null
    private var starting = false
    private var ready = false
    /** Set when the phone answered with no engine at all; there is no point asking again. */
    private var noEngine = false
    private var chinese: Locale? = null
    private var english: Locale? = null
    /** A line asked for before the engine was ready. The first tap waits for the handshake. */
    private var pending: Line? = null
    private var currentId: String? = null
    private var ids = 0
    /** Languages already reported as missing, so the log says it once. */
    private val missing = mutableSetOf<Boolean>()

    private data class Line(val text: String, val chinese: Boolean, val tag: String)

    /** Remembers the application only; the engine is made on the first tap. */
    fun init(context: Context) {
        this.context = context.applicationContext
    }

    /**
     * Reads [text] aloud in the language it is written in, and marks [tag] as playing until the
     * line ends. [tag] names the line on screen, so its own icon lights up.
     */
    fun speak(text: String, chinese: Boolean, tag: String) {
        val line = text.trim()
        if (line.isEmpty() || noEngine) return
        if (!ready) {
            pending = Line(line, chinese, tag)
            open()
            return
        }
        say(Line(line, chinese, tag))
    }

    /** Binds the engine. Between the tap and the engine's answer the line waits in [pending]. */
    private fun open() {
        if (noEngine || engine != null || starting) return
        val ctx = context
        if (ctx == null) {
            noEngine = true
            return
        }
        starting = true
        engine = try {
            TextToSpeech(ctx) { status -> main.post { onInit(status) } }
        } catch (e: Exception) {
            Log.w(TAG, "tts: no engine on this phone", e)
            starting = false
            noEngine = true
            pending = null
            null
        }
    }

    private fun onInit(status: Int) {
        starting = false
        if (status != TextToSpeech.SUCCESS) {
            Log.w(TAG, "tts: engine refused to start ($status)")
            noEngine = true
            pending = null
            // No shutdown: nothing was bound, and asking would only log a warning.
            engine = null
            return
        }
        val e = engine ?: return
        ready = true
        // Media volume, like any other sound the phone plays, not the ringer's.
        e.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        e.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) = finish(utteranceId)
            override fun onStop(utteranceId: String?, interrupted: Boolean) = finish(utteranceId)
            @Deprecated("Some engines still call this form.")
            override fun onError(utteranceId: String?) = finish(utteranceId)
            override fun onError(utteranceId: String?, errorCode: Int) = finish(utteranceId)
        })
        chinese = pick(e, Locale.SIMPLIFIED_CHINESE)
        english = pick(e, Locale.US)
        Log.i(
            TAG,
            "tts: ready, zh=${chinese?.toLanguageTag() ?: "missing"}, en=${english?.toLanguageTag() ?: "missing"}"
        )
        pending?.let { say(it) }
        pending = null
    }

    /** The voice this engine has for [wanted], or null when it has none. */
    private fun pick(e: TextToSpeech, wanted: Locale): Locale? {
        val same = e.availableLanguages.orEmpty().filter { it.language == wanted.language }
        val best = same.firstOrNull { it.country == wanted.country } ?: same.firstOrNull() ?: wanted
        return best.takeIf { e.setLanguage(it) >= TextToSpeech.LANG_AVAILABLE }
    }

    private fun say(line: Line) {
        val e = engine ?: return
        val voice = if (line.chinese) chinese else english
        if (voice == null || e.setLanguage(voice) < TextToSpeech.LANG_AVAILABLE) {
            if (missing.add(line.chinese)) {
                Log.i(TAG, "tts: no ${if (line.chinese) "Chinese" else "English"} voice on this phone")
            }
            return
        }
        // Flush, then speak: a tap replaces the last line rather than queueing behind it.
        e.stop()
        ids++
        val id = "pinyinpeek-$ids"
        currentId = id
        speaking.value = line.tag
        val result = e.speak(line.text, TextToSpeech.QUEUE_FLUSH, null, id)
        if (result != TextToSpeech.SUCCESS) {
            Log.w(TAG, "tts: speak failed ($result)")
            speaking.value = null
        }
    }

    /** Clears the icon, but only for the line still playing: a newer tap owns it otherwise. */
    private fun finish(utteranceId: String?) {
        if (utteranceId == null || utteranceId != currentId) return
        currentId = null
        speaking.value = null
    }
}
