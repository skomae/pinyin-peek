package com.pinyinpeek

import android.Manifest
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pinyinpeek.camera.CameraScreen
import com.pinyinpeek.camera.CameraViewModel
import com.pinyinpeek.camera.rememberPhotoPicker
import com.pinyinpeek.floating.FloatingService

class MainActivity : FragmentActivity() {
    private val cameraVm: CameraViewModel by viewModels()

    override fun onStart() {
        super.onStart()
        FloatingService.screensInFront++
        // Back on after a restart of the phone or of the app.
        FloatingService.startIfOn(this)
    }

    /** Coming back from another app always starts at the camera, with a way back. */
    override fun onStop() {
        super.onStop()
        FloatingService.screensInFront--
        // Folding the phone, or just turning the screen off, isn't leaving.
        if (isChangingConfigurations || !getSystemService(PowerManager::class.java).isInteractive) return
        cameraVm.leaveForCamera(::screenThumbnail)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openPicture(intent)
    }

    /** Opens a picture sent from another app's share menu, or the screen the floating button read. */
    private fun openPicture(intent: Intent) {
        if (intent.action == ACTION_READ_SCREEN) {
            val app = application as PinyinPeekApp
            app.frozenScreen?.let(cameraVm::showPhoto)
            app.frozenScreen = null
            return
        }
        if (intent.action != Intent.ACTION_SEND) return
        val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) ?: return
        // Only what the other app granted, never a path into this app's own files.
        if (uri.scheme == ContentResolver.SCHEME_CONTENT) cameraVm.openPhoto(uri)
    }

    private fun screenThumbnail(): Bitmap? = try {
        val view = window.decorView
        val scale = 360f / maxOf(view.width, view.height)
        Bitmap.createBitmap((view.width * scale).toInt(), (view.height * scale).toInt(), Bitmap.Config.ARGB_8888)
            .also { view.draw(Canvas(it).apply { scale(scale, scale) }) }
    } catch (e: Exception) {
        Log.w("PinyinPeek", "thumbnail failed", e)
        null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Not when Android recreates the screen, which keeps what was open.
        if (savedInstanceState == null) openPicture(intent)
        setContent {
            MaterialTheme(
                colorScheme = PINYIN_PEEK_COLORS,
            ) {
                App(cameraVm)
            }
        }
    }

    companion object { const val ACTION_READ_SCREEN = "com.pinyinpeek.READ_SCREEN" }
}

internal val PINYIN_PEEK_COLORS = darkColorScheme(
    primary = Color(0xFF7EF29A),
    onPrimary = Color.Black,
    primaryContainer = Color(0xFF7EF29A).copy(alpha = 0.3f),
    secondary = Color(0xFF5EC47A),
    onSecondary = Color.Black,
    surface = Color(0xFF121B14),
    onSurface = Color(0xFFE0E0E0),
    background = Color(0xFF0A120B),
    onBackground = Color(0xFFE0E0E0),
    error = Color(0xFFCF6679),
    onError = Color.Black,
    outline = Color(0xFF444444),
)

@Composable
fun App(cameraVm: CameraViewModel) {
    val context = LocalContext.current
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> hasCameraPermission = granted }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission && cameraVm.state.value.isPreview) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    val state by cameraVm.state.collectAsStateWithLifecycle()
    val showDict by cameraVm.showDict.collectAsStateWithLifecycle()

    // Pictures from other apps and saved words don't need the camera.
    if (hasCameraPermission || !state.isPreview || showDict) {
        CameraScreen(cameraVm)
    } else {
        Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    "Camera permission is needed to scan Chinese text",
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Spacer(Modifier.height(16.dp))
                Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                    Text("Grant Permission")
                }
                TextButton(onClick = rememberPhotoPicker(cameraVm)) { Text("Open a photo instead") }
            }
        }
    }
}