package com.pinyinpeek.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot

/** One camera the user can pick. [zoom] is set for lenses reached by zooming a fused camera. */
data class Lens(val cameraId: String, val label: String, val isFront: Boolean, val zoom: Float? = null) {
    val key: String get() = if (zoom == null) cameraId else "$cameraId@$zoom"

    @get:OptIn(ExperimentalCamera2Interop::class)
    val selector: CameraSelector
        get() = CameraSelector.Builder()
            .addCameraFilter { infos -> infos.filter { Camera2CameraInfo.from(it).cameraId == cameraId } }
            .build()
}

private class Sensor(val id: String, val facing: Int?, val focal: Float, val physicalIds: Set<String>, val minZoom: Float)

/**
 * Lists every distinct camera, back ones first from widest to longest.
 *
 * Phones also report "fused" cameras that switch between several sensors. One is
 * left out when all its sensors can be opened directly. Otherwise it stands in for
 * its main sensor, and its ultra-wide is reached by zooming out.
 */
@OptIn(ExperimentalCamera2Interop::class)
fun findLenses(context: Context, provider: ProcessCameraProvider): List<Lens> {
    val manager = context.getSystemService(CameraManager::class.java)
    val all = provider.availableCameraInfos.mapNotNull { info ->
        val id = Camera2CameraInfo.from(info).cameraId
        try { readSensor(id, manager.getCameraCharacteristics(id)) }
        catch (e: Exception) { Log.w("PinyinPeek", "camera $id: unreadable", e); null }
    }
    val ids = all.map { it.id }.toSet()
    val (redundant, fused) = all.filter { it.physicalIds.isNotEmpty() }.partition { ids.containsAll(it.physicalIds) }
    val sensors = all.filter { s ->
        s !in redundant && fused.none { f -> s.id in f.physicalIds && abs(s.focal / f.focal - 1f) < 0.05f }
    }

    val back = sensors.filter { it.facing == CameraCharacteristics.LENS_FACING_BACK }
    val main = back.firstOrNull { it in fused } ?: back.firstOrNull()
    // The phone's own figure for its ultra-wide, so the label matches its camera app.
    val statedWide = redundant.filter { it.facing == CameraCharacteristics.LENS_FACING_BACK && it.minZoom < 0.95f }
        .minOfOrNull { it.minZoom }
    val widest = back.minByOrNull { it.focal }
    val backLenses = back.flatMap { s ->
        val measured = s.focal / main!!.focal
        val ratio = if (s == widest && measured < 0.95f && statedWide != null) statedWide else measured
        val wide = ratio * s.minZoom
        val needsWide = s.minZoom < 0.95f && back.none { it.focal / main.focal < wide * 1.25f }
        listOfNotNull(
            if (needsWide) wide to Lens(s.id, zoomLabel(wide), false, zoom = s.minZoom) else null,
            ratio to Lens(s.id, zoomLabel(ratio), false),
        )
    }.sortedBy { it.first }.map { it.second }

    fun numbered(list: List<Sensor>, name: String, front: Boolean) =
        list.mapIndexed { i, s -> Lens(s.id, if (i == 0) name else "$name ${i + 1}", front) }
    val front = sensors.filter { it.facing == CameraCharacteristics.LENS_FACING_FRONT }
    return backLenses + numbered(front, "Front", true) + numbered(sensors - back.toSet() - front.toSet(), "External", false)
}

/** The main back camera if there is one. */
fun List<Lens>.default(): Lens? = firstOrNull { it.label == "1×" } ?: firstOrNull()

private fun zoomLabel(ratio: Float) = String.format(Locale.US, "%.1f", ratio).removeSuffix(".0") + "×"

private fun readSensor(id: String, c: CameraCharacteristics): Sensor {
    val size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
    val mm = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
    // 35 mm equivalent, so sensors of different sizes can be compared.
    val focal = if (size != null && mm != null && size.width > 0f) mm * 43.27f / hypot(size.width, size.height) else 26f
    return Sensor(
        id, c.get(CameraCharacteristics.LENS_FACING), focal,
        physicalIds = if (Build.VERSION.SDK_INT >= 28) c.physicalCameraIds else emptySet(),
        minZoom = if (Build.VERSION.SDK_INT >= 30) c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.lower ?: 1f else 1f,
    )
}
