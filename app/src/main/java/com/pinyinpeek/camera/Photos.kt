package com.pinyinpeek.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.util.Log

/** Enough detail for small print, without running out of memory on a 200 MP photo. */
private const val MAX_SIDE = 4096

/** Opens a picture from another app the right way up, or null if it can't be read. */
fun loadPhoto(context: Context, uri: Uri): Bitmap? = try {
    if (Build.VERSION.SDK_INT >= 28) decode(context, uri) else decodeOld(context, uri)
} catch (e: Exception) {
    Log.w("PinyinPeek", "photo: can't open", e)
    null
}?.let(::onWhite)

@androidx.annotation.RequiresApi(28)
private fun decode(context: Context, uri: Uri): Bitmap =
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
        // Text recognition reads the pixels, which the default kind of bitmap doesn't allow.
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val scale = MAX_SIDE / maxOf(info.size.width, info.size.height).toFloat()
        if (scale < 1f) decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
    }

private fun decodeOld(context: Context, uri: Uri): Bitmap? {
    fun open() = context.contentResolver.openInputStream(uri)
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open()?.use { BitmapFactory.decodeStream(it, null, options) }
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > MAX_SIDE) options.inSampleSize *= 2
    val raw = open()?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
    val turn = when (open()?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> return raw
    }
    return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(turn) }, true)
}

/** Black text on a see-through background would vanish against the app's black screen. */
private fun onWhite(photo: Bitmap): Bitmap {
    if (!photo.hasAlpha()) return photo
    return Bitmap.createBitmap(photo.width, photo.height, Bitmap.Config.ARGB_8888).also {
        Canvas(it).apply { drawColor(Color.WHITE); drawBitmap(photo, 0f, 0f, null) }
    }
}
