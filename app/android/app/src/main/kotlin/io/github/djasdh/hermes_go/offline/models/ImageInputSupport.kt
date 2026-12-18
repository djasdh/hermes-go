package io.github.djasdh.hermes_go.offline.models

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import java.io.ByteArrayOutputStream

/** M01/M02 共用的图片输入。rotationDegrees 只允许 0/90/180/270，表示需顺时针旋转的角度。 */
data class ImageInput(
    val data: ByteArray,
    val mimeType: String,
    val rotationDegrees: Int = 0,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ImageInput) return false
        return data.contentEquals(other.data) &&
            mimeType == other.mimeType &&
            rotationDegrees == other.rotationDegrees
    }

    override fun hashCode(): Int {
        var result = data.contentHashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + rotationDegrees
        return result
    }
}

/** 图片解码/旋转后、交给模型运行时的编码字节。 */
internal data class PreparedImage(
    val bytes: ByteArray,
    val mimeType: String,
)

/** 可替换的图片旋转实现，便于在 JVM 单测中隔离 Android Bitmap。 */
internal interface ImageTransformer {
    /** 按顺时针 [degrees] 旋转编码图片，返回同 MIME 类型的编码字节。 */
    fun rotate(encoded: ByteArray, mimeType: String, degrees: Int): ByteArray
}

internal object ImageInputValidator {
    const val MAX_IMAGE_BYTES = 32 * 1024 * 1024

    fun prepare(input: ImageInput, transformer: ImageTransformer): PreparedImage {
        val mimeType = normalizeMimeType(input.mimeType)
        if (input.rotationDegrees !in setOf(0, 90, 180, 270)) {
            throw OfflineModelException(
                OfflineModelErrorCode.INVALID_ARGUMENT,
                "rotationDegrees 只支持 0/90/180/270，收到 ${input.rotationDegrees}",
            )
        }
        val data = input.data
        if (data.isEmpty()) {
            throw OfflineModelException(OfflineModelErrorCode.DECODE_FAILED, "图片数据为空")
        }
        if (data.size > MAX_IMAGE_BYTES) {
            throw OfflineModelException(
                OfflineModelErrorCode.INVALID_ARGUMENT,
                "图片数据超过 ${MAX_IMAGE_BYTES / (1024 * 1024)} MiB 上限",
            )
        }
        if (!matchesMagic(data, mimeType)) {
            throw OfflineModelException(
                OfflineModelErrorCode.DECODE_FAILED,
                "图片内容与声明的 MIME 类型 $mimeType 不符",
            )
        }
        if (input.rotationDegrees == 0) {
            return PreparedImage(data.copyOf(), mimeType)
        }
        val rotated = try {
            transformer.rotate(data, mimeType, input.rotationDegrees)
        } catch (error: OfflineModelException) {
            throw error
        } catch (error: Throwable) {
            throw OfflineModelException(
                OfflineModelErrorCode.DECODE_FAILED,
                "图片旋转/重新编码失败",
                error,
            )
        }
        if (rotated.isEmpty()) {
            throw OfflineModelException(OfflineModelErrorCode.DECODE_FAILED, "图片旋转结果为空")
        }
        if (!matchesMagic(rotated, mimeType)) {
            throw OfflineModelException(
                OfflineModelErrorCode.DECODE_FAILED,
                "图片旋转结果不是有效的 $mimeType 数据",
            )
        }
        return PreparedImage(rotated, mimeType)
    }

    private fun normalizeMimeType(raw: String): String {
        val value = raw.trim().lowercase()
        return when (value) {
            "image/png" -> "image/png"
            "image/jpeg", "image/jpg" -> "image/jpeg"
            else -> throw OfflineModelException(
                OfflineModelErrorCode.INVALID_ARGUMENT,
                "不支持的图片 MIME 类型：$raw",
            )
        }
    }

    private fun matchesMagic(data: ByteArray, mimeType: String): Boolean = when (mimeType) {
        "image/png" -> data.size >= 8 &&
            data[0] == 0x89.toByte() && data[1] == 0x50.toByte() &&
            data[2] == 0x4E.toByte() && data[3] == 0x47.toByte() &&
            data[4] == 0x0D.toByte() && data[5] == 0x0A.toByte() &&
            data[6] == 0x1A.toByte() && data[7] == 0x0A.toByte()
        "image/jpeg" -> data.size >= 3 &&
            data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte() && data[2] == 0xFF.toByte()
        else -> false
    }
}

/**
 * Android 端真实图片旋转：BitmapFactory 解码，Matrix 顺时针旋转后按原 MIME 重新编码。
 * 仅在 rotationDegrees 非 0 且使用默认构造时才会被调用。
 */
internal class AndroidImageTransformer : ImageTransformer {
    override fun rotate(encoded: ByteArray, mimeType: String, degrees: Int): ByteArray {
        val bitmap = try {
            BitmapFactory.decodeByteArray(encoded, 0, encoded.size)
        } catch (error: Exception) {
            throw OfflineModelException(OfflineModelErrorCode.DECODE_FAILED, "图片解码失败", error)
        } ?: throw OfflineModelException(OfflineModelErrorCode.DECODE_FAILED, "图片解码失败")
        var rotated: Bitmap? = null
        try {
            val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
            rotated = try {
                Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            } catch (error: Exception) {
                throw OfflineModelException(
                    OfflineModelErrorCode.DECODE_FAILED,
                    "图片旋转失败",
                    error,
                )
            } ?: throw OfflineModelException(OfflineModelErrorCode.DECODE_FAILED, "图片旋转失败")
            val format = if (mimeType == "image/png") {
                Bitmap.CompressFormat.PNG
            } else {
                Bitmap.CompressFormat.JPEG
            }
            val out = ByteArrayOutputStream()
            if (!rotated.compress(format, 95, out)) {
                throw OfflineModelException(OfflineModelErrorCode.DECODE_FAILED, "图片重新编码失败")
            }
            return out.toByteArray()
        } finally {
            if (rotated != null && rotated !== bitmap) rotated.recycle()
            bitmap.recycle()
        }
    }
}
