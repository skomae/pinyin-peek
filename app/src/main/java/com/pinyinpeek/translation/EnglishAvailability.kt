package com.pinyinpeek.translation

import android.os.SystemClock
import android.util.Log

/**
 * Whether asking for English is worth it right now.
 *
 * The whole-passage engine is ML Kit's zh→en model, which on a phone is the Google
 * translation model. Where Google's endpoints don't answer, the model can't be fetched:
 * every call comes back empty, so the floating English layer had nothing to draw, and
 * every read spent its time on requests that were never going to arrive.
 *
 * A failure therefore stands for the rest of the session, with one attempt allowed every
 * [RETRY_MS]: a network that comes back is noticed without a restart, and a dead one
 * costs one call a minute instead of one call per line. Nothing here changes the style
 * or the engine the user picked; it only decides what a label falls back to.
 */
object EnglishAvailability {

    /** How long a failure stands before one more attempt is allowed. */
    const val RETRY_MS = 45_000L

    /** The engine gave nothing for a whole screen and hasn't answered since. */
    private var down = false

    /** When the last attempt was made: a probe or a translation. */
    private var triedAt = 0L

    private fun now() = SystemClock.elapsedRealtime()

    fun modelReady(): Boolean = Models.status.value == Models.Status.READY

    private fun modelBusy(): Boolean = when (Models.status.value) {
        Models.Status.CHECKING, Models.Status.DOWNLOADING -> true
        else -> false
    }

    /** True while asking again would only repeat the failure that is already known. */
    fun backingOff(): Boolean = down && now() - triedAt < RETRY_MS

    /** True when English is worth asking for now. */
    fun canAsk(): Boolean = modelReady() && !backingOff()

    /** True when one fresh attempt at the model is allowed, and nothing else is trying. */
    fun probeDue(): Boolean = !modelReady() && !modelBusy() && now() - triedAt >= RETRY_MS

    /** Stamped when a probe starts, so probes are spaced by [RETRY_MS] too. */
    fun noteAttempt() { triedAt = now() }

    fun noteFailure() {
        if (!down) Log.d("PinyinPeek", "english: engine not answering, one retry every ${RETRY_MS}ms")
        down = true
        triedAt = now()
    }

    fun noteSuccess() {
        if (down) Log.d("PinyinPeek", "english: engine answering again")
        down = false
        triedAt = 0L
    }

    /**
     * The menu's one line about translation, in plain words: which of the three sources is
     * live. Said once, never as a toast and never by changing the style behind the user.
     * The style stays ENGLISH either way; when there is no model, the labels below are
     * dictionary glosses or pinyin standing in for a translation.
     */
    fun line(): String = when {
        canAsk() -> "Using ${Models.sourcePhrase() ?: "the model"}"
        modelBusy() -> "Downloading the model"
        modelReady() -> "The model isn't answering — showing dictionary glosses"
        else -> "No model — showing dictionary glosses"
    }
}
