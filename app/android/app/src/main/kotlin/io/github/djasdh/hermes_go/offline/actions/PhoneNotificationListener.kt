package io.github.djasdh.hermes_go.offline.actions

import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.NotificationListenerService.RankingMap
import android.service.notification.StatusBarNotification
import io.github.djasdh.hermes_go.offline.indexing.IndexNotificationTrigger
import io.github.djasdh.hermes_go.offline.notifications.NotificationArgumentException
import io.github.djasdh.hermes_go.offline.notifications.NotificationData
import io.github.djasdh.hermes_go.offline.notifications.NotificationPermissionException
import io.github.djasdh.hermes_go.offline.notifications.NotificationRecord
import io.github.djasdh.hermes_go.offline.notifications.NotificationSystem

/**
 * 真实系统通知监听服务。
 *
 * 权限由用户在系统“通知使用权”中授予；Manifest 声明由接口组统一添加。服务只保存
 * M09 契约允许的历史字段，维护连接/中断覆盖区间，并负责将系统回调写入私有历史库。
 * 它不持有向量索引，也不主动联网。
 */
class PhoneNotificationListener : NotificationListenerService() {

    private val historyGateway: NotificationHistoryGateway by lazy {
        AndroidNotificationHistoryGateway(applicationContext)
    }
    private val ingestor: NotificationIngestor by lazy {
        NotificationIngestor(historyGateway)
    }
    private val coverageStore: NotificationCoverageStore by lazy {
        NotificationCoverageStore(applicationContext)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        val now = System.currentTimeMillis()
        coverageStore.connected(now)
        try {
            // 连接时补存系统当前仍在通知栏中的通知，避免监听服务启动前短暂存在的项没有记录。
            val active = NotificationSystem.getActiveNotifications(this)
            ingestor.seedActive(active, now)
        } catch (_: Exception) {
            // 采集失败不能拖垮监听服务；覆盖区间和权限状态由 status 明确暴露。
        }
        // seed/连接后异步合并触发一次通知来源增量；自有通知由 changed 前的包过滤排除。
        IndexNotificationTrigger.schedule(this)
        instance = this
        connected = true
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val now = System.currentTimeMillis()
        try {
            val event = NotificationSystem.fromPosted(sbn, now, this)
            val notification = event.notification ?: return
            ingestor.posted(notification, now)
            if (sbn.packageName != packageName) {
                IndexNotificationTrigger.schedule(this)
            }
        } catch (_: Exception) {
            // 单条通知异常不影响后续监听。
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?, rankingMap: RankingMap?, reason: Int) {
        if (sbn == null) return
        val now = System.currentTimeMillis()
        try {
            ingestor.removed(sbn.key, now)
            if (sbn.packageName != packageName) {
                IndexNotificationTrigger.schedule(this)
            }
        } catch (_: Exception) {
            // 划掉事件记录失败不能中断监听服务；历史已有记录保持原状态。
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        val now = System.currentTimeMillis()
        if (connected) {
            try {
                coverageStore.disconnected(now)
            } catch (_: Exception) {
                // 覆盖区间写入失败不应影响系统回调。
            }
        }
        if (instance === this) instance = null
        connected = false
    }

    override fun onDestroy() {
        val now = System.currentTimeMillis()
        if (connected && instance === this) {
            try {
                coverageStore.disconnected(now)
            } catch (_: Exception) {
            }
        }
        if (instance === this) {
            instance = null
            connected = false
        }
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var instance: PhoneNotificationListener? = null

        @Volatile
        private var connected: Boolean = false

        /** 监听服务当前是否已由系统连接。 */
        fun isConnected(): Boolean = connected && instance != null

        fun hasAccess(context: Context): Boolean = NotificationSystem.hasAccess(context)

        /**
         * 读取系统当前活动通知（非历史）。无权限优先报权限错误，其次报告服务未连接。
         */
        fun activeNotifications(context: Context): List<NotificationData> {
            NotificationSystem.requireAccess(context)
            val service = instance
            if (!connected || service == null) {
                throw NotificationUnavailableException("通知监听服务未连接")
            }
            return try {
                NotificationSystem.getActiveNotifications(service)
            } catch (e: SecurityException) {
                throw NotificationPermissionException("读取活动通知被系统拒绝：${e.message}")
            }
        }
    }
}

/** 将系统回调写入历史的最小可测入口；更新、划掉和重发语义由历史库决定。 */
internal class NotificationIngestor(
    private val history: NotificationHistoryGateway,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    fun posted(notification: NotificationData, timestamp: Long = clock()): NotificationRecord =
        history.saveOrUpdate(notification, timestamp)

    fun removed(notificationKey: String, timestamp: Long = clock()): Boolean =
        history.markRemoved(notificationKey, timestamp)

    fun seedActive(notifications: List<NotificationData>, timestamp: Long = clock()): List<NotificationRecord> {
        if (notifications.isEmpty()) return emptyList()
        val existing = history.findActiveByKeys(notifications.map { it.key })
        return notifications.map { notification ->
            val current = existing[notification.key]
            if (current != null && current.notification == notification) {
                current
            } else {
                history.saveOrUpdate(notification, timestamp)
            }
        }
    }
}

internal data class NotificationCoverageGap(
    val start: Long,
    val end: Long?,
)

/**
 * 通知采集覆盖区间：首次连接起点、最近连接/断开时间以及已知中断区间。
 * 只记录监听服务真实经历的状态，不补造授权前或系统隐藏内容的覆盖。
 */
internal data class NotificationCoverageState(
    val startedAt: Long? = null,
    val lastConnectedAt: Long? = null,
    val lastDisconnectedAt: Long? = null,
    val gaps: List<NotificationCoverageGap> = emptyList(),
) {
    fun connected(now: Long): NotificationCoverageState {
        requireCoverageTime(now)
        val closedGaps = if (gaps.isNotEmpty() && gaps.last().end == null) {
            val open = gaps.last()
            gaps.dropLast(1) + open.copy(end = maxOf(now, open.start))
        } else {
            gaps
        }
        return copy(
            startedAt = startedAt ?: now,
            lastConnectedAt = now,
            gaps = closedGaps,
        )
    }

    fun disconnected(now: Long): NotificationCoverageState {
        requireCoverageTime(now)
        if (lastConnectedAt == null || (gaps.isNotEmpty() && gaps.last().end == null)) {
            return copy(lastDisconnectedAt = now)
        }
        return copy(
            lastDisconnectedAt = now,
            gaps = gaps + NotificationCoverageGap(now, null),
        )
    }

    fun toMap(): Map<String, Any?> = linkedMapOf(
        "started_at" to startedAt,
        "last_connected_at" to lastConnectedAt,
        "last_disconnected_at" to lastDisconnectedAt,
        "gaps" to gaps.map { gap ->
            linkedMapOf(
                "start" to gap.start,
                "end" to gap.end,
            )
        },
    )
}

private fun requireCoverageTime(now: Long) {
    if (now < 0L) throw NotificationArgumentException("时间不能为负数：$now")
}

/** 覆盖状态的私有持久化编码，不依赖 JSON 实现，损坏内容安全退回空状态。 */
internal object NotificationCoverageCodec {
    private const val VERSION = "v1"
    private const val FIELD_SEPARATOR = "|"
    private const val GAP_SEPARATOR = ";"

    fun encode(state: NotificationCoverageState): String {
        val gaps = state.gaps.joinToString(GAP_SEPARATOR) { gap ->
            "${gap.start}:${gap.end?.toString() ?: "-"}"
        }
        return listOf(
            VERSION,
            state.startedAt?.toString() ?: "-",
            state.lastConnectedAt?.toString() ?: "-",
            state.lastDisconnectedAt?.toString() ?: "-",
            gaps,
        ).joinToString(FIELD_SEPARATOR)
    }

    fun decode(raw: String?): NotificationCoverageState {
        if (raw.isNullOrEmpty()) return NotificationCoverageState()
        return try {
            val parts = raw.split(FIELD_SEPARATOR, limit = 5)
            if (parts.size != 5 || parts[0] != VERSION) return NotificationCoverageState()
            val startedAt = parseNullableTime(parts[1])
            val lastConnectedAt = parseNullableTime(parts[2])
            val lastDisconnectedAt = parseNullableTime(parts[3])
            val gaps = if (parts[4].isEmpty()) {
                emptyList()
            } else {
                parts[4].split(GAP_SEPARATOR).map { entry ->
                    val fields = entry.split(":", limit = 2)
                    if (fields.size != 2) throw IllegalArgumentException("gap 字段不完整")
                    val start = parseRequiredTime(fields[0])
                    val end = if (fields[1] == "-") null else parseRequiredTime(fields[1])
                    if (end != null && end < start) throw IllegalArgumentException("gap 终点早于起点")
                    NotificationCoverageGap(start, end)
                }
            }
            NotificationCoverageState(
                startedAt = startedAt,
                lastConnectedAt = lastConnectedAt,
                lastDisconnectedAt = lastDisconnectedAt,
                gaps = gaps,
            )
        } catch (_: RuntimeException) {
            NotificationCoverageState()
        }
    }

    private fun parseNullableTime(value: String): Long? =
        if (value == "-") null else parseRequiredTime(value)

    private fun parseRequiredTime(value: String): Long {
        val parsed = value.toLongOrNull() ?: throw IllegalArgumentException("时间不是整数")
        if (parsed < 0L) throw IllegalArgumentException("时间不能为负数")
        return parsed
    }
}

internal class NotificationCoverageStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun read(): NotificationCoverageState =
        NotificationCoverageCodec.decode(prefs.getString(KEY_COVERAGE, null))

    fun connected(now: Long): NotificationCoverageState = update { it.connected(now) }

    fun disconnected(now: Long): NotificationCoverageState = update { it.disconnected(now) }

    private fun update(transform: (NotificationCoverageState) -> NotificationCoverageState): NotificationCoverageState {
        val next = transform(read())
        prefs.edit().putString(KEY_COVERAGE, NotificationCoverageCodec.encode(next)).commit()
        return next
    }

    private companion object {
        private const val PREFS_NAME = "phone_notification_coverage"
        private const val KEY_COVERAGE = "coverage_v1"
    }
}
