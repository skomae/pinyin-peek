package com.pinyinpeek.floating

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Point
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.pinyinpeek.MainActivity
import com.pinyinpeek.PinyinPeekApp
import com.pinyinpeek.R
import com.pinyinpeek.pleco.PlecoIntegration
import com.pinyinpeek.translation.EnglishAvailability
import com.pinyinpeek.translation.Models
import com.pinyinpeek.translation.WordAnnotator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * The optional button that floats over other apps and reads the Chinese under it.
 * Nothing is read until the user picks something from its menu.
 */
class FloatingService : Service() {

    private enum class Task { SELECT, SCREEN, LIVE }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val annotator by lazy { WordAnnotator((application as PinyinPeekApp).dictionary) }
    private val prefs by lazy { settings(this) }
    private val windows by lazy { getSystemService(WindowManager::class.java) }

    private var button: ButtonView? = null
    /** How many reads are going on. */
    private var reading = 0
        set(value) { field = value; button?.working = value > 0 }
    private var capture: ScreenCapture? = null
    private var job: Job? = null
    /** What to do once the user has allowed reading the screen. */
    private var waiting: Task? = null
    private var lastSize = Point()

    // Read by Compose.
    private var labels by mutableStateOf<ScreenText?>(null)
    private var liveLabels by mutableStateOf<List<LiveAreas.Area<ScreenText>>>(emptyList(), referentialEqualityPolicy())
    private val areas = LiveAreas<ScreenText> { (capture ?: return@LiveAreas null).glance(it) }
    /** [areas] compares whole screens at times, so it has a thread of its own, and only that one may use it. */
    private val deciding = Dispatchers.Default.limitedParallelism(1)
    private var labelsTouchable by mutableStateOf(false)
    private var style by mutableStateOf(Style.PINYIN)
    /** Why the English labels are glosses or pinyin, said once in the menu. Null when English works. */
    private var notice by mutableStateOf<String?>(null)
    /** True when [notice] reports a stand-in: the model is not answering. */
    private var noticeWarn by mutableStateOf(false)
    /** What stood in for the last read, so the menu can still say it after the labels are gone. */
    private var standingIn: String? = null

    private val menu: OverlayWindow by lazy {
        OverlayWindow(this) {
            val p = button?.layoutParams as? WindowManager.LayoutParams
            FloatingMenu(style, notice, noticeWarn, buttonX = (p?.x ?: 0).toFloat(), buttonY = (p?.y ?: 0).toFloat(), reading = capture != null,
                onStyle = { style = it; prefs.edit().putString("floating_style", it.name).apply(); onStylePicked() },
                onSelect = { begin(Task.SELECT) }, onScreen = { begin(Task.SCREEN) }, onLive = { begin(Task.LIVE) },
                onOpenApp = { closeMenu(); openApp(Intent.ACTION_MAIN) },
                onStopReading = { closeMenu(); endCapture() },
                onTurnOff = { turnOff(this) }, onDismiss = ::closeMenu)
        }
    }
    private val labelWindow: OverlayWindow by lazy {
        OverlayWindow(this) {
            LiveLabels(liveLabels, style)
            ScreenLabels(labels, style, labelsTouchable,
                onPleco = { stopTask(); PlecoIntegration.lookUp(this, it) }, onClose = ::stopTask)
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        running = this
        lastSize = screenSize(this)
        style = runCatching { Style.valueOf(prefs.getString("floating_style", null)!!) }.getOrDefault(Style.PINYIN)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_TURN_OFF) { turnOff(this); return START_NOT_STICKY }
        try {
            foreground(reading = capture != null)
        } catch (e: Exception) {
            Log.w("PinyinPeek", "floating: not allowed to start", e)
            stopSelf(); return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this)) { turnOff(this); return START_NOT_STICKY }
        refreshButton()
        return START_STICKY
    }

    override fun onDestroy() {
        running = null
        scope.cancel()
        menu.hide(); labelWindow.hide()
        capture?.close(); capture = null
        removeButton()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val size = screenSize(this)
        // Also called for things like dark mode, which don't matter here.
        if (size == lastSize) return
        lastSize = size
        capture?.resize()
        menu.hide()
        // A still of the old screen no longer fits; live mode just reads again.
        if (labelsTouchable) stopTask() else if (labelWindow.isShowing) {
            scope.launch(deciding) { areas.reset() }
            liveLabels = emptyList(); labelWindow.show(touchable = false)
        }
        placeButton()
    }

    // ---------- foreground ----------

    /** Android only allows the screen-reading type after the user has said yes. */
    private fun foreground(reading: Boolean) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("floating", "Floating button", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val off = PendingIntent.getService(this, 1, Intent(this, FloatingService::class.java).setAction(ACTION_TURN_OFF), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, "floating")
            .setSmallIcon(R.drawable.ic_floating)
            .setContentTitle(if (reading) "Pinyin Peek can read the screen" else "Pinyin Peek's floating button is on")
            .setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Turn off", off).build())
            .build()
        val type = when {
            Build.VERSION.SDK_INT >= 34 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                if (reading) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
            Build.VERSION.SDK_INT >= 29 && reading -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            else -> 0
        }
        ServiceCompat.startForeground(this, 1, notification, type)
    }

    // ---------- button ----------

    private val buttonSize by lazy { (48 * resources.displayMetrics.density).toInt() }

    /** Shows the button over other apps, and not over Pinyin Peek itself. */
    private fun refreshButton() {
        if (screensInFront > 0) { menu.hide(); if (job != null || labels != null) stopTask(); removeButton() }
        else if (button == null) addButton()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addButton() {
        val params = overlayParams(buttonSize, buttonSize, 0)
        val view = ButtonView(this).apply { working = reading > 0; setOnClickListener { onButton() } }
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var dragging = false
        // Screen positions: the window moves with the finger, so positions inside it would jitter.
        view.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = params.x; startY = params.y; dragging = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (abs(dx) > slop || abs(dy) > slop) dragging = true
                    if (dragging) {
                        val screen = screenSize(this)
                        params.x = (startX + dx.toInt()).coerceIn(0, screen.x - buttonSize)
                        params.y = (startY + dy.toInt()).coerceIn(0, screen.y - buttonSize)
                        windows.updateViewLayout(v, params)
                    }
                }
                MotionEvent.ACTION_UP -> if (!dragging) v.performClick() else {
                    val screen = screenSize(this)
                    prefs.edit().putBoolean("floating_right", params.x + buttonSize / 2 > screen.x / 2)
                        .putFloat("floating_height", params.y / (screen.y - buttonSize).toFloat()).apply()
                    placeButton()
                }
            }
            true
        }
        try {
            windows.addView(view, params); button = view
            placeButton(); showTask()
        } catch (e: Exception) { Log.w("PinyinPeek", "floating: can't show the button", e) }
    }

    /** Puts the button at its edge. Kept as a side and a fraction, so it survives folding. */
    private fun placeButton() {
        val view = button ?: return
        val params = view.layoutParams as WindowManager.LayoutParams; val screen = screenSize(this)
        val margin = buttonSize / 8
        params.x = if (prefs.getBoolean("floating_right", true)) screen.x - buttonSize - margin else margin
        params.y = (prefs.getFloat("floating_height", 0.4f) * (screen.y - buttonSize)).toInt().coerceIn(0, screen.y - buttonSize)
        windows.updateViewLayout(view, params)
    }

    private fun removeButton() {
        button?.let { runCatching { windows.removeView(it) } }
        button = null
    }

    /** The button is a stop button while anything is going on. */
    private fun showTask() {
        button?.apply { visibility = View.VISIBLE; stops = job != null || labels != null }
    }

    private fun onButton() {
        if (job != null || labels != null) stopTask() else { refreshNotice(); probeEnglish(); menu.show(touchable = true) }
    }

    private fun closeMenu() = menu.hide()

    // ---------- reading ----------

    private fun begin(task: Task) {
        menu.hide()
        if (capture == null) {
            waiting = task
            startActivity(Intent(this, ScreenCaptureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        } else run(task, settleMs = 150)
    }

    private fun onCaptureAnswer(resultCode: Int, data: Intent?) {
        val task = waiting; waiting = null
        if (resultCode != Activity.RESULT_OK || data == null) return
        try {
            foreground(reading = true)
            capture = ScreenCapture(this, resultCode, data, onEnded = {
                Log.d("PinyinPeek", "floating: screen access ended")
                capture = null; stopTask()
                runCatching { foreground(reading = false) }
            })
        } catch (e: Exception) {
            Log.e("PinyinPeek", "floating: can't read the screen", e)
            say("This phone wouldn't let Pinyin Peek read the screen")
            runCatching { foreground(reading = false) }
            return
        }
        // Leaves time for Android's question to slide away.
        if (task != null) run(task, settleMs = 600)
    }

    private fun endCapture() {
        stopTask()
        capture?.close(); capture = null
        foreground(reading = false)
    }

    private fun run(task: Task, settleMs: Long) {
        stopTask()
        val capture = capture ?: return
        // English with no engine says why in the menu, once, instead of a toast over the screen.
        if (task != Task.SELECT && style == Style.ENGLISH) { refreshNotice(); probeEnglish() }
        job = scope.launch {
            try {
                if (task == Task.LIVE) { delay(settleMs); live(capture) } else once(task, capture, settleMs)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e("PinyinPeek", "floating: reading failed", e)
                say("Couldn't read the screen")
                capture.pause()
            }
            job = null
            showTask()
        }
        // The others take the button off the screen while they look at it.
        if (task == Task.LIVE) showTask()
    }

    private fun stopTask() {
        job?.cancel(); job = null
        capture?.pause()
        labels = null; liveLabels = emptyList(); labelsTouchable = false
        labelWindow.hide()
        showTask()
    }

    /** Reads the screen as it is now, with the button out of the way. */
    private suspend fun once(task: Task, capture: ScreenCapture, settleMs: Long) {
        button?.visibility = View.INVISIBLE
        delay(settleMs)
        capture.resume()
        capture.awaitStill(stillMs = 150, maxMs = 1500)
        val screen = capture.snapshot()?.first
        capture.pause()
        showTask()
        if (screen == null) { say("Couldn't read the screen"); return }
        if (task == Task.SELECT) {
            (application as PinyinPeekApp).frozenScreen = screen
            openApp(MainActivity.ACTION_READ_SCREEN)
            return
        }
        val t0 = SystemClock.elapsedRealtime()
        reading++
        val text = try { read(screen) } finally { reading-- }
        Log.d("PinyinPeek", "floating: ${text.words.size} words, ${text.blocks.size} blocks in ${SystemClock.elapsedRealtime() - t0}ms")
        if (text.isEmpty) { say("No Chinese found on this screen"); return }
        labelsTouchable = true
        labels = text
        refreshNotice(text)
        labelWindow.show(touchable = true)
        // Back on top of the labels, so it can still close them.
        removeButton(); addButton()
    }

    private suspend fun read(screen: android.graphics.Bitmap): ScreenText = withContext(Dispatchers.Default) {
        val text = readScreen(screen, annotator)
        screen.recycle()
        if (style == Style.ENGLISH) text.inEnglish() else text
    }

    /**
     * Keeps the screen labelled while it changes. [LiveAreas] decides which labels go and
     * what is read again, so something moving in one place leaves the others alone.
     */
    private suspend fun live(capture: ScreenCapture) = coroutineScope {
        labelsTouchable = false
        withContext(deciding) { areas.reset() }
        liveLabels = emptyList()
        labelWindow.show(touchable = false)
        capture.resume()
        val tooks = ArrayList<Long>()
        while (true) {
            val print = capture.print()
            if (print != null) {
                val t = SystemClock.elapsedRealtime()
                val own = listOfNotNull(buttonRect())
                val (read, shown, took) = withContext(deciding) {
                    val began = SystemClock.elapsedRealtime()
                    Triple(areas.step(print.luma, own, t), areas.shown, SystemClock.elapsedRealtime() - began)
                }
                if (took > 30) Log.d("PinyinPeek", "live: deciding took ${took}ms")
                tooks += took
                if (tooks.size == 200) {
                    tooks.sort()
                    Log.d("PinyinPeek", "live: 200 steps, deciding median ${tooks[100]}ms, p90 ${tooks[180]}ms, most ${tooks[199]}ms")
                    tooks.clear()
                }
                showLive(shown)
                if (read != null) launch { reading++; try { readLive(capture, read) } finally { reading-- } }
            }
            delay(LIVE_STEP_MS)
        }
    }

    private suspend fun readLive(capture: ScreenCapture, read: LiveAreas.Read) {
        val t0 = SystemClock.elapsedRealtime()
        val top = read.crop.top.toInt().coerceAtLeast(0)
        val (shot, picture) = withContext(Dispatchers.Default) {
            capture.atOnce { capture.snapshot(top, read.crop.bottom.toInt()) to capture.look(read.crop) }.let { it.first to it.second?.gray() }
        }
        val (part, print) = shot ?: return withContext(deciding) { areas.abandon(read, t0) }
        withContext(deciding) { areas.began(read, print.luma, picture) }
        val found = withContext(Dispatchers.Default) {
            val texts = readPart(part, top.toFloat(), annotator, read::wants)
            part.recycle()
            val t1 = SystemClock.elapsedRealtime()
            val out = if (style == Style.ENGLISH) inEnglish(texts) else texts
            Log.d("PinyinPeek", "live: read ${if (read.page) "the page" else "rows $top to ${top + read.crop.height().toInt()}"}: " +
                "${texts.size} blocks in ${t1 - t0}ms, english ${SystemClock.elapsedRealtime() - t1}ms")
            out.map { t ->
                val b = t.blocks.first()
                LiveAreas.Found(b.chinese, b.box, RectF(b.box).apply { inset(-b.lineHeight * 2, -b.lineHeight * 1.6f) }, t)
            }
        }
        showLive(withContext(deciding) { areas.deliver(read, found, SystemClock.elapsedRealtime()); areas.shown })
        refreshNotice(ScreenText(emptyList(), liveLabels.flatMap { it.value.blocks }))
    }

    private fun showLive(shown: List<LiveAreas.Area<ScreenText>>) {
        if (shown === liveLabels) return
        val old = liveLabels.toSet(); val new = shown.toSet()
        val moved = new.count { it !in old && it.scrolled != 0f }
        Log.d("PinyinPeek", "live: ${(new - old).size} shown, ${(old - new).size} taken away, ${(new intersect old).size} left alone, $moved moved with the page, last by ${areas.went}")
        liveLabels = shown
    }

    /** Where the button is, with a little room for its edge. */
    private fun buttonRect(): RectF? = (button?.layoutParams as? WindowManager.LayoutParams)?.let {
        RectF(it.x - 8f, it.y - 8f, it.x + buttonSize + 8f, it.y + buttonSize + 8f)
    }

    // ---------- english ----------

    /**
     * One attempt at the model at a time, spaced by the cooldown: a network that doesn't
     * reach Google costs a call a minute here, not one per line per read.
     */
    private fun probeEnglish() {
        if (style != Style.ENGLISH || !EnglishAvailability.probeDue()) return
        EnglishAvailability.noteAttempt()
        Log.d("PinyinPeek", "floating: probing the translation model")
        scope.launch { Models.prepare(this@FloatingService) }
    }

    /**
     * The menu's one line: which translation source is live, and what is standing in for
     * it when a block of the last read wasn't translated. Recomputed on every read, but
     * only pushed to the menu when the words actually change.
     */
    private fun refreshNotice(text: ScreenText? = labels) {
        if (style != Style.ENGLISH) { notice = null; noticeWarn = false; return }
        val line = EnglishAvailability.line()
        val blocks = text?.blocks.orEmpty()
        if (blocks.isNotEmpty()) {
            val glossed = blocks.count { it.english.isEmpty() && it.fallback.isNotEmpty() && !it.pinyinOnly }
            val pinyin = blocks.count { it.english.isEmpty() && it.pinyinOnly }
            standingIn = when {
                blocks.none { it.english.isEmpty() } -> null
                pinyin == 0 -> "showing dictionary glosses"
                glossed == 0 -> "showing pinyin"
                else -> "showing dictionary glosses and pinyin"
            }
        }
        // A line that already says nothing is standing in ("No model — showing dictionary
        // glosses") doesn't need the suffix again; a stale one from an older read must not
        // contradict a model that answers now.
        val working = EnglishAvailability.canAsk()
        if (working && blocks.isEmpty()) standingIn = null
        val next = when {
            standingIn == null -> line
            line.contains("showing") -> line
            else -> "$line — $standingIn"
        }
        val warn = !working
        if (next != notice || warn != noticeWarn) {
            Log.d("PinyinPeek", "floating: menu says \"$next\"")
            notice = next
            noticeWarn = warn
        }
    }

    /** Picking English again asks the model again, so a recovered network is noticed at once. */
    private fun onStylePicked() {
        if (style == Style.ENGLISH) { refreshNotice(); probeEnglish() } else { notice = null; noticeWarn = false }
    }

    private fun openApp(action: String) {
        startActivity(Intent(this, MainActivity::class.java).setAction(action)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }

    private fun say(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    companion object {
        private const val ACTION_TURN_OFF = "com.pinyinpeek.FLOATING_OFF"
        private const val LIVE_STEP_MS = 50L

        @SuppressLint("StaticFieldLeak") // Cleared in onDestroy.
        private var running: FloatingService? = null

        /** How many of Pinyin Peek's own screens are showing. A new one starts before the old one stops. */
        var screensInFront = 0
            set(value) { field = value; running?.refreshButton() }

        private fun settings(context: Context) = context.getSharedPreferences("pinyin_peek_settings", Context.MODE_PRIVATE)

        fun isOn(context: Context) = settings(context).getBoolean("floating_on", false) && Settings.canDrawOverlays(context)

        fun turnOn(context: Context) {
            settings(context).edit().putBoolean("floating_on", true).apply()
            startIfOn(context)
        }

        fun turnOff(context: Context) {
            settings(context).edit().putBoolean("floating_on", false).apply()
            context.stopService(Intent(context, FloatingService::class.java))
        }

        fun startIfOn(context: Context) {
            if (!isOn(context)) return
            try { ContextCompat.startForegroundService(context, Intent(context, FloatingService::class.java)) }
            catch (e: Exception) { Log.w("PinyinPeek", "floating: can't start now", e) }
        }

        fun captureAnswered(resultCode: Int, data: Intent?) { running?.onCaptureAnswer(resultCode, data) }
    }
}
