package com.pinyinpeek

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.util.Log
import com.pinyinpeek.camera.LastView
import com.pinyinpeek.floating.FloatingService
import com.pinyinpeek.ocr.OcrBench
import com.pinyinpeek.ocr.OcrEngine
import com.pinyinpeek.ocr.OcrSelfTest
import com.pinyinpeek.translation.DictionaryEngine
import com.pinyinpeek.translation.Models
import com.pinyinpeek.translation.PrepareModelsWorker
import com.pinyinpeek.tts.Tts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class PinyinPeekApp : Application() {

    /** What was on screen when the user last left for another app. */
    val lastView = MutableStateFlow<LastView?>(null)

    /** The screen as the floating button saw it, on its way to the photo screen. */
    var frozenScreen: Bitmap? = null

    val dictionary by lazy { DictionaryEngine(this) }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        OcrEngine.init(this)
        Boost.init(this)
        // Only the application for now: the voice engine binds on the first tap, not every start.
        Tts.init(this)
        // Every process start, which includes the first launch after install.
        scope.launch {
            if (!Models.prepare(this@PinyinPeekApp)) PrepareModelsWorker.enqueue(this@PinyinPeekApp, needsNetwork = true)
        }
        scope.launch { OcrSelfTest.run(this@PinyinPeekApp); OcrBench.run(this@PinyinPeekApp) }
    }
}

/** Runs after each app update, so models are checked before the app is next opened. */
class AppUpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        Log.d("PinyinPeek", "models: app updated, preparing")
        // A job, because a download can outlast the time a receiver is allowed.
        PrepareModelsWorker.enqueue(context, needsNetwork = false)
        FloatingService.startIfOn(context)
    }
}
