package com.pinyinpeek.floating

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.pinyinpeek.PINYIN_PEEK_COLORS

/** Android blocks touches to the app underneath through anything more solid than this. */
private const val TOUCH_THROUGH_ALPHA = 0.8f

fun overlayParams(width: Int, height: Int, flags: Int) = WindowManager.LayoutParams(
    width, height, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or flags,
    PixelFormat.TRANSLUCENT,
).apply {
    gravity = Gravity.TOP or Gravity.START
    // Cover the status bar and camera cut-out, so window and screen pixels are the same.
    if (Build.VERSION.SDK_INT >= 30) {
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        fitInsetsTypes = 0
    } else if (Build.VERSION.SDK_INT >= 28) {
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }
}

/** A full-screen Compose layer over other apps. */
class OverlayWindow(private val context: Context, private val content: @Composable () -> Unit) {
    private var view: View? = null
    private var owner: Owner? = null

    val isShowing get() = view != null

    /** With [touchable] false, touches reach the app underneath. */
    fun show(touchable: Boolean) {
        hide()
        val size = screenSize(context)
        val params = overlayParams(size.x, size.y, if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        if (!touchable) params.alpha = TOUCH_THROUGH_ALPHA
        val o = Owner()
        val v = ComposeView(context).apply {
            setViewTreeLifecycleOwner(o)
            setViewTreeSavedStateRegistryOwner(o)
            setContent { MaterialTheme(colorScheme = PINYIN_PEEK_COLORS) { this@OverlayWindow.content() } }
        }
        try {
            context.getSystemService(WindowManager::class.java).addView(v, params)
            view = v; owner = o
        } catch (e: Exception) {
            Log.w("PinyinPeek", "floating: can't show overlay", e)
            o.stop()
        }
    }

    fun hide() {
        view?.let { runCatching { context.getSystemService(WindowManager::class.java).removeViewImmediate(it) } }
        owner?.stop()
        view = null; owner = null
    }

    /** Stands in for the activity that Compose normally lives in. */
    private class Owner : SavedStateRegistryOwner {
        private val registry = LifecycleRegistry(this)
        private val saved = SavedStateRegistryController.create(this)
        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry get() = saved.savedStateRegistry
        init { saved.performRestore(null); registry.currentState = Lifecycle.State.RESUMED }
        fun stop() { registry.currentState = Lifecycle.State.DESTROYED }
    }
}
