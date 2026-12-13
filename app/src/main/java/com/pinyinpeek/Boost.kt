package com.pinyinpeek

import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Asks the phone for more speed while someone is waiting for a reading, and only then.
 *
 * Worth it for work of a second or so. On a Pixel 8 Pro nine looks at a selection took a fifth
 * less time (2.07 to 1.62 s), but a single look (0.2 s) no less, because the phone needs a moment to speed up.
 *
 * A hint session exists from the start of [during] to its end. Nothing is held between
 * readings, so a resting camera, a still Live screen and the floating button cost nothing.
 * It is a hint: Android still decides, and eases off when the phone is hot.
 */
object Boost {

    private const val TAG = "Boost"
    /** Short enough that any reading counts as late, which is what asks for speed. */
    private const val TARGET_NANOS = 8_000_000L
    private const val REPORT_MS = 16L

    private var manager: PerformanceHintManager? = null
    /** For measuring with and without. */
    @Volatile internal var enabled = true

    fun init(context: Context) {
        if (Build.VERSION.SDK_INT >= 31) manager = context.getSystemService(PerformanceHintManager::class.java)
    }

    /** Runs [work] with the phone asked to hurry. Ends with it, however it ends. */
    suspend fun <T> during(work: suspend CoroutineScope.() -> T): T {
        val manager = manager
        if (!enabled || manager == null || Build.VERSION.SDK_INT < 31) return withContext(Dispatchers.Default, work)
        return withContext(Dispatchers.Default) {
            val hurry = launch { hurry(manager) }
            try { work() } finally { hurry.cancel() }
        }
    }

    @RequiresApi(31)
    private suspend fun hurry(manager: PerformanceHintManager) {
        val started = SystemClock.elapsedRealtimeNanos()
        val session = try {
            manager.createHintSession(workers(), TARGET_NANOS)
        } catch (e: Exception) {
            // A thread can end between being listed and being named here.
            Log.d(TAG, "no hint: ${e.message}"); null
        } ?: return
        try {
            while (true) {
                session.reportActualWorkDuration(maxOf(SystemClock.elapsedRealtimeNanos() - started, 2 * TARGET_NANOS))
                delay(REPORT_MS)
            }
        } finally { session.close() }
    }

    /** The threads that read: ours and the recogniser's, but not those that draw. */
    private fun workers(): IntArray = threads()
        .filter { (_, name) -> WORKERS.any { name.startsWith(it) } }.keys.toIntArray()

    private fun threads(): Map<Int, String> = File("/proc/self/task").list().orEmpty().mapNotNull { t ->
        runCatching { t.toInt() to File("/proc/self/task/$t/comm").readText().trim() }.getOrNull()
    }.toMap()

    /** ML Kit reads mostly on "noncooperative"; without those the boost does nothing. */
    private val WORKERS = listOf("DefaultDispatch", "noncooperative", "Thread-", "pool-")
}
