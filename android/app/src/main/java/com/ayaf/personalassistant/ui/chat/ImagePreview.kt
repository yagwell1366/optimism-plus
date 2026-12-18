package com.ayaf.personalassistant.ui.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import java.io.File
import java.io.IOException

// A single preview is shared by the composer and the sent bubble. Keep even the
// largest thumbnail under 640 x 640 px, independent of the camera resolution.
internal const val PREVIEW_EDGE = 640

internal fun previewSampleSize(width: Int, height: Int): Int {
    require(width > 0 && height > 0) { "Choose a valid image." }
    val longest = maxOf(width, height)
    require(longest <= 32_768 && width.toLong() * height <= 128_000_000) {
        "Image dimensions are too large. Try a smaller copy."
    }
    // BitmapFactory.Options.inSampleSize can default to zero on Android.
    var sample = 1
    while (longest > PREVIEW_EDGE * sample) sample *= 2
    return sample
}

internal fun decodeImagePreview(file: File, mime: String): Bitmap {
    val invalid = "Can't preview this image. Try a different file."
    return try {
        if (Build.VERSION.SDK_INT >= 28) {
            // The platform decoder applies EXIF orientation and rejects incomplete images.
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                require(info.mimeType == mime) { invalid }
                decoder.setTargetSampleSize(previewSampleSize(info.size.width, info.size.height))
            }
        } else {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, options)
            require(options.outMimeType == mime) { invalid }
            options.inSampleSize = previewSampleSize(options.outWidth, options.outHeight)
            options.inJustDecodeBounds = false
            BitmapFactory.decodeFile(file.path, options) ?: throw IllegalArgumentException(invalid)
        }
    } catch (e: IOException) {
        throw IllegalArgumentException(invalid, e)
    } catch (e: OutOfMemoryError) {
        throw IllegalArgumentException("Not enough memory. Try a smaller image.", e)
    }
}
