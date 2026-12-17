package io.github.djasdh.hermes_go.hermes.notification

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import io.github.djasdh.hermes_go.R
import io.github.djasdh.hermes_go.hermes.contract.HermesExtensions

/**
 * 将 Desktop HermesNotification 卡片映射为 Android 通知。
 *
 * 只负责构建 [Notification]，不创建通知渠道，也不调用 notify。渠道由运行时服务
 * 以 `hermes_runtime` 预先创建。API 36 上按官方 Live Updates 规则请求并校验提升，
 * API 26-35 自动回退为标准通知。
 */
internal class LiveNotification(private val context: Context) {
    private val extensions = HermesExtensions()

    fun build(
        card: Map<String, Any?>,
        open: PendingIntent,
        pending: (id: String, remoteInput: Boolean) -> PendingIntent,
        delete: PendingIntent,
    ): Notification {
        val title = card["title"] as? String ?: ""
        val body = card["body"] as? String ?: ""
        val silent = card["silent"] as? Boolean ?: false

        val data = extensions.read(card, HermesExtensions.LIVE_UPDATE)

        val shortText = (data?.get("shortText") as? String)?.takeIf { it.isNotBlank() }
        val ongoing = data?.get("ongoing") as? Boolean ?: false
        val startedAt = (data?.get("startedAt") as? Number)?.toLong()?.takeIf { it > 0L }
        val percent = (data?.get("percent") as? Number)?.toDouble()
            ?.takeIf { it.isFinite() }
            ?.coerceIn(0.0, 100.0)
            ?.toInt()
        val promote = data?.get("promote") as? Boolean ?: false

        // 提升请求只在 API 36+ 且有权限时发出；是否具备结构条件在 build 后再校验。
        val wantsPromotion = ongoing && promote && Build.VERSION.SDK_INT >= 36 &&
            NotificationManagerCompat.from(context).canPostPromotedNotifications()

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_hermes_live)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(open)
            .setDeleteIntent(delete)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setSilent(silent)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setOnlyAlertOnce(ongoing)
            .setRequestPromotedOngoing(wantsPromotion)

        if (ongoing && startedAt != null) {
            // 已开始任务的累计计时，对应 API 36 状态胶囊中的计时器。
            builder.setWhen(startedAt)
                .setShowWhen(true)
                .setUsesChronometer(true)
                .setChronometerCountDown(false)
        } else if (ongoing) {
            builder.setShowWhen(false)
        }

        if (Build.VERSION.SDK_INT >= 36 && shortText != null) {
            builder.setShortCriticalText(shortText)
        }

        if (percent != null) {
            // API 36 使用 ProgressStyle；AndroidX 在旧版本自动回退到标准进度条。
            builder.setStyle(
                NotificationCompat.ProgressStyle()
                    .setProgress(percent)
                    .setProgressIndeterminate(false),
            )
        } else if (body.isNotBlank()) {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(body))
        }

        val replyResultKey = "hermes.reply"
        val actions = card["actions"] as? List<*> ?: emptyList<Any?>()
        for (raw in actions) {
            val action = raw as? Map<*, *> ?: continue
            val id = action["id"] as? String ?: continue
            val text = action["text"] as? String ?: continue
            if (id.isBlank() || text.isBlank()) continue

            when (id) {
                ACTION_OPEN -> builder.addAction(0, text, open)

                ACTION_REPLY -> {
                    val remoteInput = RemoteInput.Builder(replyResultKey)
                        .setLabel(text)
                        .setAllowFreeFormInput(true)
                        .build()
                    val replyAction = NotificationCompat.Action.Builder(
                        0,
                        text,
                        pending(id, true),
                    )
                        .addRemoteInput(remoteInput)
                        .setAuthenticationRequired(true)
                        .setAllowGeneratedReplies(false)
                        .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
                        .build()
                    builder.addAction(replyAction)
                }

                else -> builder.addAction(NotificationCompat.Action.Builder(0, text, pending(id, false))
                    .setAuthenticationRequired(true).build())
            }
        }

        var notification = builder.build()
        if (Build.VERSION.SDK_INT >= 36 && wantsPromotion &&
            !NotificationCompat.hasPromotableCharacteristics(notification)) {
            // 结构条件不满足时不保留提升请求，按普通标准通知显示。
            builder.setRequestPromotedOngoing(false)
            notification = builder.build()
        }
        return notification
    }

    private companion object {
        const val CHANNEL_ID = "hermes_runtime"
        const val ACTION_OPEN = "open"
        const val ACTION_REPLY = "reply"
    }
}
