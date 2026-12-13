package com.pinyinpeek.ocr

import android.content.Context
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Log
import java.io.File

/**
 * Reads a picture through every engine and logs what came back.
 *
 * Drop a PNG at `<external files dir>/ocr-test.png` and the next launch reads it with each
 * engine, so a phone can be checked without a camera in the way:
 *
 *     adb push picture.png /sdcard/Android/data/com.pinyinpeek/files/ocr-test.png
 *     adb logcat -s OcrSelfTest
 */
internal object OcrSelfTest {

    private const val TAG = "OcrSelfTest"
    private const val FILE = "ocr-test.png"

    suspend fun run(context: Context) {
        val file = File(context.getExternalFilesDir(null) ?: return, FILE)
        if (!file.exists()) {
            Log.i(TAG, "no test image at ${file.path}, skipping")
            return
        }
        val bitmap = BitmapFactory.decodeFile(file.path)
        if (bitmap == null) {
            Log.e(TAG, "could not decode ${file.path}")
            return
        }
        Log.i(TAG, "test image ${bitmap.width}x${bitmap.height} from ${file.path}")

        val availability = OcrEngine.colorOsAvailability()
        Log.i(TAG, "coloros available=${availability.available} reason=${availability.reason}")

        for (engine in OcrEngineChoice.entries) {
            val started = SystemClock.elapsedRealtime()
            val result = OcrEngine.recognizeAs(engine, bitmap)
            val ms = SystemClock.elapsedRealtime() - started
            Log.i(TAG, "engine=${engine.key} in ${ms}ms, ${result.lines.size} line(s), " +
                "confidence=${result.confidence}, text=\"${result.text}\"")
            result.lines.forEachIndexed { i, line ->
                val box = line.chars.firstOrNull()?.box
                Log.i(TAG, "engine=${engine.key} line $i \"${line.text}\" chars=${line.chars.size}" +
                    (box?.let { " first box=${it.left.toInt()},${it.top.toInt()},${it.right.toInt()},${it.bottom.toInt()}" } ?: ""))
            }
        }
        if (NpuOcr.on) {
            NpuOcr.prepare()
            repeat(5) {
                val started = SystemClock.elapsedRealtime()
                val result = NpuOcr.recognize(bitmap)
                Log.i(TAG, "engine=npu in ${SystemClock.elapsedRealtime() - started}ms, " +
                    if (result == null) "fell back: ${NpuOcr.status}" else "${result.lines.size} line(s), text=\"${result.text}\"")
            }
        }
        bitmap.recycle()
    }
}
