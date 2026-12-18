package io.github.djasdh.hermes_go.offline.notifications

import java.util.Locale

/**
 * 通知多行文本在 SQLite 中的无损编码。
 *
 * 格式为若干个“长度:内容”片段（长度按 Kotlin 字符串 UTF-16 单元计），
 * 避免引入 JSON 依赖，并能对损坏内容明确抛出 [NotificationDecodeException]。
 */
internal object NotificationTextLinesCodec {
    fun encode(lines: List<String>): String {
        val out = StringBuilder()
        for (line in lines) {
            out.append(line.length).append(':').append(line)
        }
        return out.toString()
    }

    fun decode(raw: String): List<String> {
        if (raw.isEmpty()) return emptyList()
        val lines = ArrayList<String>()
        var start = 0
        while (start < raw.length) {
            val colon = raw.indexOf(':', start)
            if (colon <= start) {
                throw NotificationDecodeException("多行文本编码缺少长度头，位置 $start")
            }
            val lengthText = raw.substring(start, colon)
            val length = lengthText.toIntOrNull()
                ?: throw NotificationDecodeException("多行文本编码长度不是整数：$lengthText")
            if (length < 0) {
                throw NotificationDecodeException("多行文本编码长度为负数：$length")
            }
            val contentStart = colon + 1
            val contentEnd = contentStart + length
            if (contentEnd < contentStart || contentEnd > raw.length) {
                throw NotificationDecodeException("多行文本编码内容越界，期望长度 $length")
            }
            lines.add(raw.substring(contentStart, contentEnd))
            start = contentEnd
        }
        return lines
    }
}

/** 生成用于关键词匹配的规范化文本列（统一小写）。 */
internal object NotificationSearchText {
    fun build(notification: NotificationData): String {
        val parts = ArrayList<String>()
        notification.title?.let { parts.add(it) }
        notification.text?.let { parts.add(it) }
        notification.bigText?.let { parts.add(it) }
        notification.subText?.let { parts.add(it) }
        parts.addAll(notification.textLines)
        return parts.joinToString("\n").lowercase(Locale.ROOT)
    }
}
