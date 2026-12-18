package io.github.djasdh.hermes_go.offline.notifications

import java.util.Base64

/** 解码后的分页游标位置。 */
internal data class NotificationCursorPosition(
    val lastSeenAt: Long,
    val recordId: String,
)

/**
 * 不透明分页游标编解码。
 *
 * 游标绑定排序方式，避免调用方在翻页途中切换排序导致漏项或重复。
 * 字段顺序固定为：版本、排序、lastSeenAt、recordId。
 */
internal object NotificationCursors {
    private const val VERSION = "1"
    private const val SEPARATOR = '\n'

    fun encode(sort: String, lastSeenAt: Long, recordId: String): String {
        NotificationSort.requireValid(sort)
        NotificationValidation.requireNonNegative(lastSeenAt, "lastSeenAt")
        NotificationValidation.requireNonBlank(recordId, "recordId")
        val raw = listOf(VERSION, sort, lastSeenAt.toString(), recordId).joinToString(SEPARATOR.toString())
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray(Charsets.UTF_8))
    }

    fun decode(cursor: String, expectedSort: String): NotificationCursorPosition {
        NotificationSort.requireValid(expectedSort)
        if (cursor.isBlank()) throw NotificationArgumentException("cursor 不能为空")
        val raw = try {
            String(Base64.getUrlDecoder().decode(cursor), Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            throw NotificationArgumentException("cursor 不是合法的 Base64URL 文本")
        }
        val parts = raw.split(SEPARATOR, limit = 4)
        if (parts.size != 4 || parts[0] != VERSION) {
            throw NotificationArgumentException("cursor 格式无效或版本不受支持")
        }
        val sort = parts[1]
        if (sort !in NotificationSort.ALL) {
            throw NotificationArgumentException("cursor 包含不支持的排序方式：$sort")
        }
        if (sort != expectedSort) {
            throw NotificationArgumentException("cursor 与当前排序方式不匹配：$sort != $expectedSort")
        }
        val lastSeenAt = parts[2].toLongOrNull()
            ?: throw NotificationArgumentException("cursor 中的时间不是合法整数")
        if (lastSeenAt < 0L) throw NotificationArgumentException("cursor 中的时间不能为负数")
        val recordId = parts[3]
        if (recordId.isBlank()) throw NotificationArgumentException("cursor 缺少 recordId")
        return NotificationCursorPosition(lastSeenAt, recordId)
    }
}
