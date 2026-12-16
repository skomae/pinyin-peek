package com.pinyinpeek.translation

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.hankcs.hanlp.HanLP
import com.pinyinpeek.PinyinPeekApp
import com.pinyinpeek.ocr.OcrEngine
import com.pinyinpeek.pinyin.PinyinConverter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Loads and warms everything the app needs to read Chinese. See "Doctrine"
 * in the README.
 *
 * The translation model is wanted in this order, and the last is never a mode change —
 * it is what the labels fall back to when nothing else answers:
 *
 *  1. a pack carried in this APK ([LocalTranslationPack]): no network at all;
 *  2. ML Kit's own download, when the network reaches Google;
 *  3. nothing: dictionary glosses and pinyin, decided in `EnglishAvailability`.
 *
 * [source] says which of the three is live, so the floating menu can say it in plain words.
 *
 * ML Kit stores the translation model in the app's no-backup directory: it is
 * not a cache, survives updates, and goes only on uninstall or clear-data.
 */
object Models {

    private const val TAG = "PinyinPeek"

    /** How long a download is given before it is given up on for this run. */
    private const val READY_TIMEOUT_MS = 45_000L

    /** How long loading a pack that is already on disk may take. */
    private const val LOAD_TIMEOUT_MS = 30_000L

    enum class Status {
        CHECKING,
        DOWNLOADING,
        READY,
        WAITING_FOR_NETWORK,
        /** A pack is on disk but won't load, and downloading it again didn't help either. */
        UNAVAILABLE,
    }

    /** Where the model that is answering came from. */
    enum class Source {
        /** Copied out of this APK. Getting it involved no network. */
        BUNDLED,

        /** ML Kit downloaded it. */
        DOWNLOADED,

        /** No model is loaded. */
        NONE,
    }

    private val _status = MutableStateFlow(Status.CHECKING)
    /** State of the translation model. Everything else ships inside the APK. */
    val status = _status.asStateFlow()

    private val _source = MutableStateFlow(Source.NONE)
    /** Which of the three is live. Set only once it has been proven to answer. */
    val source = _source.asStateFlow()

    /** The menu's words for the live source, or null when there is no model. */
    fun sourcePhrase(): String? = when (_source.value) {
        Source.BUNDLED -> "the bundled model"
        Source.DOWNLOADED -> "the downloaded model"
        Source.NONE -> null
    }

    private val mutex = Mutex()

    // One client for the life of the process, so it stays warm between screens.
    private val translator by lazy {
        Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.CHINESE)
                .setTargetLanguage(TranslateLanguage.ENGLISH)
                .build()
        )
    }

    /**
     * Translates a whole passage, first waiting for the model if necessary — but only
     * for [READY_TIMEOUT_MS]. A model that never arrives must not leave the caller
     * waiting forever: it gets "" and the labels fall back.
     */
    suspend fun translate(chinese: String): String {
        if (chinese.isBlank()) return ""
        if (!awaitReady()) return ""
        return withTimeout(10_000L) { translator.translate(chinese.trim()).await() }
    }

    /** Waits for [status] to settle, at most [READY_TIMEOUT_MS]. */
    private suspend fun awaitReady(): Boolean {
        if (_status.value == Status.READY) return true
        // WAITING_FOR_NETWORK is settled too: no download is in flight, so waiting out
        // the timeout would only stall the caller; the worker still retries in the background.
        val settled = withTimeoutOrNull(READY_TIMEOUT_MS) {
            status.first {
                it == Status.READY || it == Status.UNAVAILABLE || it == Status.WAITING_FOR_NETWORK
            }
        }
        if (settled == Status.READY) return true
        // Only claim "unavailable" when nothing is actually in progress; a download
        // that is merely slow keeps its own status.
        if (_status.value == Status.CHECKING) _status.value = Status.UNAVAILABLE
        Log.w(TAG, "models: translation not available (status=${settled ?: _status.value})")
        return false
    }

    /**
     * Makes the translator usable, in the order above, then runs each engine once.
     * Safe to call repeatedly, and cheap on every launch after the first: putting the
     * pack in place is a marker check, and a warm translator short-circuits.
     */
    suspend fun prepare(context: Context): Boolean = mutex.withLock {
        if (_status.value == Status.READY) return true
        val start = SystemClock.elapsedRealtime()
        // The pack has to be on disk before the translator is touched, so this runs
        // first, outside any timeout: the copy is local and must not be rushed.
        val bundled = LocalTranslationPack.ensure(context)
        coroutineScope {
            launch(Dispatchers.Default) { warmBundled(context) }
            prepareTranslator(bundled)
        }.also { ok ->
            Log.d(TAG, "models: ${if (ok) "ready" else "NOT ready"} after ${SystemClock.elapsedRealtime() - start}ms " +
                "(status=${_status.value}, source=${_source.value})")
        }
    }

    private suspend fun prepareTranslator(bundled: Boolean): Boolean {
        if (bundled) {
            // The pack is already where ML Kit reads it, so this loads it from disk and
            // never touches the network.
            if (probe("bundled pack, loaded from disk")) {
                _source.value = Source.BUNDLED
                return true
            }
            // Only a pack ML Kit refuses on its own is worth a download attempt.
            Log.d(TAG, "models: bundled pack did not load; trying ML Kit's download path")
            if (download()) {
                _source.value = Source.DOWNLOADED
                return true
            }
            // A pack on disk that won't load is not fixed by retrying, and the network
            // didn't either: say so and stop.
            _source.value = Source.NONE
            _status.value = Status.UNAVAILABLE
            return false
        }
        if (download()) {
            _source.value = Source.DOWNLOADED
            return true
        }
        _source.value = Source.NONE
        _status.value = Status.WAITING_FOR_NETWORK
        return false
    }

    /** Loads the model as it sits on disk. No download call, so nothing reaches the network. */
    private suspend fun probe(what: String): Boolean = try {
        withTimeout(LOAD_TIMEOUT_MS) { translator.translate("你好").await() }
        _status.value = Status.READY
        Log.d(TAG, "models: translator ready ($what)")
        true
    } catch (e: Exception) {
        if (e is CancellationException && e !is TimeoutCancellationException) throw e
        Log.w(TAG, "models: $what failed: ${e.message}")
        false
    }

    /** ML Kit's own path: fetch the model, then load it. Bounded by [READY_TIMEOUT_MS]. */
    private suspend fun download(): Boolean = try {
        val model = TranslateRemoteModel.Builder(TranslateLanguage.CHINESE).build()
        if (!RemoteModelManager.getInstance().isModelDownloaded(model).await()) {
            Log.d(TAG, "models: downloading the translation model")
            _status.value = Status.DOWNLOADING
        }
        // No Wi-Fi condition: it is a one-off, and the app is incomplete without it.
        withTimeout(READY_TIMEOUT_MS) {
            translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
        }
        withTimeout(LOAD_TIMEOUT_MS) { translator.translate("你好").await() }
        _status.value = Status.READY
        Log.d(TAG, "models: translator ready (downloaded)")
        true
    } catch (e: Exception) {
        if (e is CancellationException && e !is TimeoutCancellationException) throw e
        Log.w(TAG, "models: translation model unavailable: ${e.message}")
        false
    }

    /** Side by side: none needs another, and the first reading needs them all. */
    private suspend fun warmBundled(context: Context) = coroutineScope {
        val start = SystemClock.elapsedRealtime()
        fun warm(what: String, work: suspend () -> Unit) = launch(Dispatchers.Default) {
            try {
                work()
                Log.d(TAG, "models: $what warm after ${SystemClock.elapsedRealtime() - start}ms")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "models: warming up $what failed", e)
            }
        }
        warm("ocr") { OcrEngine.warmUp() }
        warm("pinyin") { PinyinConverter.toPinyinChars("你好") }
        warm("words") { HanLP.segment("你好世界"); HanLP.convertToSimplifiedChinese("漢") }
        warm("dictionary") { (context.applicationContext as PinyinPeekApp).dictionary.lookup("你好") }
    }
}

/** Prepares models in the background, retrying until it succeeds. */
class PrepareModelsWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.Default) {
        when {
            Models.prepare(applicationContext) -> Result.success()
            // A pack that is on disk but won't load cannot be fixed by retrying.
            Models.status.value == Models.Status.UNAVAILABLE -> {
                Log.w("PinyinPeek", "models: bundled translation pack unusable, not retrying")
                Result.failure()
            }
            else -> Result.retry()
        }
    }

    companion object {
        fun enqueue(context: Context, needsNetwork: Boolean) {
            val request = OneTimeWorkRequestBuilder<PrepareModelsWorker>()
                .setConstraints(Constraints.Builder()
                    .setRequiredNetworkType(if (needsNetwork) NetworkType.CONNECTED else NetworkType.NOT_REQUIRED)
                    .build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                if (needsNetwork) "models-when-online" else "models-after-update", ExistingWorkPolicy.KEEP, request)
        }
    }
}

private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { cont.resume(it) }
    addOnFailureListener { e -> cont.resumeWithException(e) }
    addOnCanceledListener { cont.cancel() }
}
