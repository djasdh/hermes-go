package io.github.djasdh.hermes_go

import android.app.Activity
import android.content.ContentResolver
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Native chat image picker: launches the Android photo picker (API 33+) or the
 * system document picker, then decodes, EXIF-rotates, bounds and compresses the
 * selected images to JPEG/PNG bytes for the Flutter composer.
 */
class ChatImagePicker(private val activity: MainActivity) {
    private var pendingResult: MethodChannel.Result? = null
    private var pendingLimit = 1
    private val worker = Executors.newSingleThreadExecutor()

    fun pick(call: MethodCall, result: MethodChannel.Result) {
        if (pendingResult != null) {
            result.error("BUSY", "已有图片选择正在进行", null)
            return
        }
        val limit = (call.argument<Int>("limit") ?: 4).coerceIn(1, 10)
        val intent = buildIntent(limit)
        pendingLimit = limit
        pendingResult = result
        try {
            activity.startActivityForResult(intent, REQUEST_PICK_IMAGES)
        } catch (error: Exception) {
            pendingResult = null
            result.error("UNAVAILABLE", "无法打开图片选择器", error.message)
        }
    }

    private fun buildIntent(limit: Int): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Intent(MediaStore.ACTION_PICK_IMAGES).apply {
                type = "image/*"
                putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, limit)
            }
        } else {
            Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "image/*"
                addCategory(Intent.CATEGORY_OPENABLE)
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, limit > 1)
            }
        }
    }

    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQUEST_PICK_IMAGES) return false
        val result = pendingResult ?: return true
        pendingResult = null
        if (resultCode != Activity.RESULT_OK || data == null) {
            result.success(emptyList<Map<String, Any?>>())
            return true
        }
        val uris = collectUris(data).take(pendingLimit)
        if (uris.isEmpty()) {
            result.success(emptyList<Map<String, Any?>>())
            return true
        }
        val resolver = activity.contentResolver
        worker.execute {
            val images = ArrayList<Map<String, Any?>>()
            for (uri in uris) {
                val image = readImage(resolver, uri) ?: continue
                images.add(image)
            }
            activity.runOnUiThread {
                if (images.isEmpty()) {
                    result.error("READ_FAILED", "无法读取所选图片，请重新选择", null)
                } else {
                    result.success(images)
                }
            }
        }
        return true
    }

    private fun collectUris(data: Intent): List<Uri> {
        val clip = data.clipData
        if (clip != null && clip.itemCount > 0) {
            val uris = ArrayList<Uri>(clip.itemCount)
            for (index in 0 until clip.itemCount) {
                clip.getItemAt(index).uri?.let { uris.add(it) }
            }
            return uris
        }
        return listOfNotNull(data.data)
    }

    private fun readImage(resolver: ContentResolver, uri: Uri): Map<String, Any?>? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val width = bounds.outWidth
            val height = bounds.outHeight
            if (width <= 0 || height <= 0) return null

            var sample = 1
            while (max(width, height) / (sample * 2) >= MAX_DIMENSION / 2) sample *= 2
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
            var bitmap = rotateForExif(resolver, uri, decoded)
            if (bitmap !== decoded) decoded.recycle()

            val largest = max(bitmap.width, bitmap.height)
            if (largest > MAX_DIMENSION) {
                val scale = MAX_DIMENSION.toFloat() / largest
                val scaled = Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * scale).roundToInt().coerceAtLeast(1),
                    (bitmap.height * scale).roundToInt().coerceAtLeast(1),
                    true,
                )
                if (scaled !== bitmap) bitmap.recycle()
                bitmap = scaled
            }

            val hasAlpha = bitmap.hasAlpha()
            val format = if (hasAlpha) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            val quality = if (hasAlpha) 100 else 85
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(format, quality, out)) {
                bitmap.recycle()
                return null
            }
            val bytes = out.toByteArray()
            val ext = if (hasAlpha) "png" else "jpg"
            val mime = if (hasAlpha) "image/png" else "image/jpeg"
            val name = fileName(displayName(resolver, uri), ext)
            bitmap.recycle()
            mapOf("name" to name, "mime" to mime, "bytes" to bytes)
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    private fun displayName(resolver: ContentResolver, uri: Uri): String {
        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) {
                        val value = cursor.getString(index)
                        if (!value.isNullOrBlank()) return value
                    }
                }
            }
        } catch (_: Exception) {
            // Content providers may refuse metadata queries; the extension below still applies.
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "image"
    }

    private fun fileName(displayName: String, ext: String): String {
        val trimmed = displayName.substringAfterLast('/').substringAfterLast('\\').trim().ifEmpty { "image" }
        val stem = trimmed.substringBeforeLast('.', trimmed).ifEmpty { "image" }
        return "$stem.$ext"
    }

    private fun rotateForExif(resolver: ContentResolver, uri: Uri, bitmap: Bitmap): Bitmap {
        val orientation = try {
            resolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }
        return try {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } catch (_: Exception) {
            bitmap
        }
    }

    fun dispose() {
        pendingResult = null
        worker.shutdownNow()
    }

    companion object {
        private const val REQUEST_PICK_IMAGES = 4301
        private const val MAX_DIMENSION = 2048
    }
}
