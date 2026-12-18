package io.github.djasdh.hermes_go.offline.actions

import io.github.djasdh.hermes_go.offline.audio.AudioExtractionException
import io.github.djasdh.hermes_go.offline.frames.FrameException
import io.github.djasdh.hermes_go.offline.media.*
import io.github.djasdh.hermes_go.offline.models.OfflineModelException
import io.github.djasdh.hermes_go.offline.notifications.NotificationPermissionException
import io.github.djasdh.hermes_go.offline.vectors.*
import java.io.FileNotFoundException
import java.util.concurrent.CancellationException

class PhoneActionException(val code: String, message: String, val details: Any? = null) : Exception(message)

internal fun Exception.asPhoneError(): PhoneActionException {
    val code = when (this) {
        is CancellationException -> throw this
        is PhoneActionException -> return this
        is MediaPermissionDeniedException, is VectorPermissionException,
        is NotificationPermissionException, is SecurityException -> "PERMISSION_DENIED"
        is MediaNotFoundException, is FileNotFoundException, is NoSuchElementException,
        is NotificationNotFoundException -> "NOT_FOUND"
        is NotificationStaleReferenceException, is MediaStaleException -> "CHANGED"
        is VisionActionException -> if (code == "RESOURCE_CHANGED") "CHANGED" else this.code
        is NotificationVectorCleanupException -> "CLEANUP_INCOMPLETE"
        is MediaDecodeException, is VectorDecodingException -> "DECODE_FAILED"
        is AudioExtractionException -> this.code.name
        is FrameException -> this.code.name
        is OfflineModelException -> this.code.name
        is VectorActionException -> if (this.code == "VERSION_MISMATCH") "CHANGED" else this.code
        is DimensionConflictException -> "DIMENSION_CONFLICT"
        is IllegalArgumentException, is MediaInvalidArgumentException, is InvalidVectorArgumentException,
        is NonFiniteVectorException, is ZeroVectorException -> "INVALID_ARGUMENT"
        else -> "UNAVAILABLE"
    }
    val details = (this as? VisionActionException)?.details
    return PhoneActionException(code, "手机资源操作失败：$code", details).also { it.initCause(this) }
}

/** 每次都从来源重新解析。调用者的元数据只用于校验，不能覆盖系统回执。 */
internal class ResourceActions(private val lookup: (Any) -> Map<String, Any?>) {
    fun call(args: Map<String, Any?>): Map<String, Any?> {
        val action = args["action"]
        if (action == "resolve_batch" || action == "validate_batch") {
            val inputs = args["resources"] as? List<*>
            require(inputs != null && inputs.size <= 100)
            return mapOf("items" to inputs.map { item ->
                if (action == "validate_batch") validate(item) else try {
                    mapOf("ok" to true, "resource" to resolve(item))
                } catch (e: Exception) {
                    mapOf("ok" to false, "error" to mapOf("code" to e.asPhoneError().code))
                }
            })
        }
        val input = args["resource"]
        return when (action) {
            "resolve" -> resolve(input)
            "validate" -> validate(input)
            "exists" -> mapOf("value" to validate(input)["exists"])
            "can_read" -> mapOf("value" to validate(input)["valid"])
            else -> throw IllegalArgumentException("未知资源操作")
        }
    }

    private fun validate(input: Any?): Map<String, Any?> {
        val status = try {
            resolve(input)
            ResourceStatus.VALID
        } catch (e: Exception) {
            e.asPhoneError().code
        }
        val exists = when (status) {
            ResourceStatus.VALID, ResourceStatus.CHANGED -> true
            ResourceStatus.NOT_FOUND, ResourceStatus.DELETED -> false
            else -> null
        }
        return mapOf("status" to status, "valid" to (status == ResourceStatus.VALID), "exists" to exists)
    }

    private fun resolve(input: Any?): Map<String, Any?> {
        val obj = input as? Map<*, *>
        val ref = input as? String ?: obj?.get("ref") as? String
        if (ref.isNullOrBlank() || "://" in ref || ref.startsWith('/')) {
            throw PhoneActionException("INVALID_ARGUMENT", "需要手机资源引用")
        }
        val current = lookup(input!!)
        if (obj?.get("kind") != null && obj["kind"] != current["kind"]) {
            throw PhoneActionException("INVALID_ARGUMENT", "资源类型不匹配")
        }
        if (obj?.get("version") != null && obj["version"] != current["version"]) {
            throw PhoneActionException("CHANGED", "资源版本已变化")
        }
        return current
    }
}
