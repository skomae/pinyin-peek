package com.pinyinpeek.ocr

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import com.pinyinpeek.Boost
import com.pinyinpeek.translation.Models
import kotlinx.coroutines.delay
import java.io.File

/**
 * Times reading a picture with and without [Boost], turn about so that heat and clock speeds
 * treat both alike. Runs at launch when the picture is there, for about three minutes:
 *
 *     adb push page.png /sdcard/Android/data/com.pinyinpeek/files/ocr-bench.png
 *     adb logcat -s OcrBench
 */
internal object OcrBench {
    private const val TAG = "OcrBench"
    private const val ROUNDS = 16
    /** Long enough for the clocks to drop, as they do between two taps. */
    private const val REST_MS = 1200L

    suspend fun run(context: Context) {
        val file = File(context.getExternalFilesDir(null) ?: return, "ocr-bench.png")
        if (!file.exists()) return
        val page = BitmapFactory.decodeFile(file.path) ?: return
        // A selection the size people drag, not the whole page.
        val area = Rect(0, page.height / 4, page.width, page.height / 2)
        Models.prepare(context)
        val tests = mapOf<String, suspend () -> Unit>(
            "page" to { OcrEngine.recognize(page) },
            "first look" to { OcrEngine.recognizeArea(page, area, 0f) },
            "nine looks" to { OcrEngine.recognizeManyWays(page, area, 0f) },
        )
        val took = mutableMapOf<String, MutableList<Long>>()
        repeat(ROUNDS + 1) { round ->
            for ((name, test) in tests) for (on in listOf(round % 2 == 0, round % 2 != 0)) {
                delay(REST_MS)
                Boost.enabled = on
                val t = SystemClock.elapsedRealtime()
                Boost.during { test() }
                // The first round loads things.
                if (round > 0) took.getOrPut("$name, boost ${if (on) "on" else "off"}") { mutableListOf() } += SystemClock.elapsedRealtime() - t
            }
        }
        Boost.enabled = true
        for ((name, ms) in took) ms.sorted().let { Log.i(TAG, "$name: median ${it[it.size / 2]} ms, ${it.first()}-${it.last()}") }
        Log.i(TAG, "done")
    }
}
