package io.github.djasdh.hermes_go.offline.actions

import android.content.Context

internal fun sourceKind(source: String, ref: String): String = when (ref.substringBefore(':')) {
    "frame", "thumb", "contact-photo" -> "image"
    "aseg" -> "audio"
    "vseg" -> "video"
    "event" -> "event"
    else -> if (source == "annotation" || source.isBlank()) ref.substringBefore(':') else source
}

/** 统一原生入口。每次操作只绑定应用上下文，不缓存上次的资源或结果。 */
object PhoneActions {
    fun call(context: Context, name: String, args: Map<String, Any?>): Map<String, Any?> {
        val app = context.applicationContext
        return try {
            when (name) {
                "media", "video", "audio" -> MediaActions(app).call(name, args)
                "contacts", "calendar_list" -> PeopleActions(app).call(name, args)
                "notifications" -> NotificationActions(app).call(args["action"] as? String ?: "", args)
                "vision", "annotation" -> VisionActions(app).call(name, args)
                "search" -> SearchActions(app).call(name, args)
                "vectors", "embedding" -> if (name == "vectors" && args["action"] == "sync") {
                    SearchActions(app).call(name, args)
                } else {
                    VectorActions(app).use { it.call(name, args) }
                }
                "resources" -> ResourceActions { lookup(app, it) }.call(args)
                else -> throw PhoneActionException("INVALID_ARGUMENT", "未知手机能力")
            }
        } catch (e: Exception) {
            throw e.asPhoneError()
        }
    }

    private fun lookup(context: Context, input: Any): Map<String, Any?> {
        val ref = (input as? Map<*, *>)?.get("ref") as? String ?: input as? String
        val kind = (input as? Map<*, *>)?.get("kind") as? String
        if (ref?.startsWith("contact-photo:") == true) {
            val photo = PeopleActions(context).call("contacts", mapOf(
                "action" to "photo", "resource" to ref.removePrefix("contact-photo:"),
            ))
            return photo.filterKeys { it in setOf("kind", "ref", "version", "mime_type") }
        }
        val inferred = when {
            kind != null -> kind
            ref == null -> null
            ref.startsWith("emb_") -> "embedding"
            ref.matches(Regex("[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}")) -> "notification"
            ':' !in ref -> "contact"
            else -> ref.substringBefore(':')
        }
        val name = when (inferred) {
            "image", "video", "frame", "audio", "thumb", "vseg", "aseg" -> "media"
            "contact" -> "contacts"
            "event", "calendar" -> "calendar_list"
            "notification" -> "notifications"
            "embedding" -> "vectors"
            else -> throw PhoneActionException("INVALID_ARGUMENT", "无法解析资源引用")
        }
        return call(context, name, mapOf("action" to "get", "resource" to input))
    }
}
