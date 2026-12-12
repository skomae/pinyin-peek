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
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Downloads and warms everything the app needs to read Chinese. See "Doctrine"
 * in the README.
 *
 * ML Kit stores the translation model in the app's no-backup directory: it is
 * not a cache, survives updates, and goes only on uninstall or clear-data.
 */
object Models {

    enum class Status { CHECKING, DOWNLOADING, READY, WAITING_FOR_NETWORK }

    private val _status = MutableStateFlow(Status.CHECKING)
    /** State of the translation model. Everything else ships inside the APK. */
    val status = _status.asStateFlow()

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

    /** Translates a whole passage, first waiting for the model if necessary. */
    suspend fun translate(chinese: String): String {
        if (chinese.isBlank()) return ""
        status.first { it == Status.READY }
        return withTimeout(10_000L) { translator.translate(chinese.trim()).await() }
    }

    /**
     * Downloads the translation model if missing, then runs each engine once.
     * Safe to call repeatedly. Returns false if the model couldn't be fetched.
     */
    suspend fun prepare(context: Context): Boolean = mutex.withLock {
        if (_status.value == Status.READY) return true
        val start = SystemClock.elapsedRealtime()
        coroutineScope {
            launch(Dispatchers.Default) { warmBundled(context) }
            prepareTranslator()
        }.also { ok ->
            Log.d("PinyinPeek", "models: ${if (ok) "ready" else "NOT ready"} after ${SystemClock.elapsedRealtime() - start}ms")
        }
    }

    private suspend fun prepareTranslator(): Boolean = try {
        val model = TranslateRemoteModel.Builder(TranslateLanguage.CHINESE).build()
        if (!RemoteModelManager.getInstance().isModelDownloaded(model).await()) {
            Log.d("PinyinPeek", "models: downloading translation model")
            _status.value = Status.DOWNLOADING
        }
        // No Wi-Fi condition: it is ~30 MB, once, and the app is incomplete without it.
        withTimeout(TimeUnit.MINUTES.toMillis(9)) {
            translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
        }
        withTimeout(30_000L) { translator.translate("你好").await() }
        _status.value = Status.READY
        true
    } catch (e: Exception) {
        if (e is CancellationException && e !is TimeoutCancellationException) throw e
        Log.w("PinyinPeek", "models: translation model unavailable: ${e.message}")
        _status.value = Status.WAITING_FOR_NETWORK
        false
    }

    private suspend fun warmBundled(context: Context) {
        try {
            (context.applicationContext as PinyinPeekApp).dictionary.lookup("你好")
            HanLP.segment("你好世界")
            HanLP.convertToSimplifiedChinese("漢")
            PinyinConverter.toPinyinChars("你好")
            OcrEngine.warmUp()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w("PinyinPeek", "models: warm-up failed", e)
        }
    }
}

/** Prepares models in the background, retrying until it succeeds. */
class PrepareModelsWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.Default) {
        if (Models.prepare(applicationContext)) Result.success() else Result.retry()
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
