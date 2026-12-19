package io.github.djasdh.hermes_go.runtime

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import io.github.djasdh.hermes_go.MainActivity
import io.github.djasdh.hermes_go.R
import org.json.JSONObject
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Live 语音后台收音所需的麦克风前台服务（manifest 声明 `foregroundServiceType="microphone"`）。
 *
 * 由 Flutter 在用户仍处于前台时启动；按官方 Android 14+ 要求声明
 * `FOREGROUND_SERVICE_MICROPHONE` 与 `RECORD_AUDIO`，并在启动/切后台失败时立即回滚。
 * 通知只提供挂断操作：经同一 Node Bridge 发送一次 `desktop.live.end`，随后移除通知并释放服务。
 */
class HermesLiveAudioService : Service() {
    companion object {
        private const val TAG = "HermesLiveAudio"
        internal const val ACTION_START = "io.github.djasdh.hermes_go.live.START"
        internal const val ACTION_HANGUP = "io.github.djasdh.hermes_go.live.HANGUP"
        private const val EXTRA_REQUEST = "request"
        private const val EXTRA_SESSION_ID = "session_id"
        private const val EXTRA_PROFILE = "profile"
        private const val EXTRA_CALL_ID = "callId"
        private const val CHANNEL_ID = "hermes_live_voice"
        internal const val NOTIFICATION_ID = 4714

        private val main = Handler(Looper.getMainLooper())
        private var requestSeq = 0L
        private var pendingStart: PendingStart? = null
        @Volatile private var activeTarget: Target? = null
        @Volatile private var serviceRunning = false
        private var current: HermesLiveAudioService? = null

        // 仅在系统授权后、创建 MediaProjection 之前，为同一通话追加前台类型。
        fun screenSharing(callId: String?, enabled: Boolean): Boolean {
            val service = current ?: return false
            if (!serviceRunning || callId.isNullOrBlank() || activeTarget?.callId != callId) return false
            return service.startForegroundCompat(service.buildNotification(), enabled)
        }

        private data class Target(val sessionId: String, val profile: String, val callId: String?)

        private class PendingStart(
            val request: Long,
            val target: Target,
            private val callback: (Throwable?) -> Unit,
        ) {
            private val done = AtomicBoolean(false)
            fun finish(error: Throwable? = null) {
                if (done.compareAndSet(false, true)) callback(error)
            }
        }

        fun start(
            context: Context,
            sessionId: String?,
            profile: String?,
            callId: String?,
            callback: (Throwable?) -> Unit,
        ) {
            val app = context.applicationContext ?: context
            val run = Runnable {
                pendingStart?.finish(CancellationException("Live 启动被新的请求替换"))
                pendingStart = null
                if (checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    callback(SecurityException(app.getString(R.string.live_audio_permission_missing)))
                    return@Runnable
                }
                val request = ++requestSeq
                val target = Target(sessionId.orEmpty(), profile.orEmpty(), callId?.takeIf { it.isNotBlank() })
                val pending = PendingStart(request, target, callback)
                pendingStart = pending
                val intent = Intent(app, HermesLiveAudioService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_REQUEST, request)
                    .putExtra(EXTRA_SESSION_ID, sessionId.orEmpty())
                    .putExtra(EXTRA_PROFILE, profile.orEmpty())
                    .putExtra(EXTRA_CALL_ID, callId.orEmpty())
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        app.startForegroundService(intent)
                    } else {
                        app.startService(intent)
                    }
                } catch (error: Throwable) {
                    if (pendingStart === pending) pendingStart = null
                    pending.finish(error)
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) run.run() else main.post(run)
        }

        fun updateTarget(sessionId: String?, profile: String?, callId: String?) {
            val run = Runnable {
                val current = activeTarget ?: return@Runnable
                val nextSession = sessionId?.takeIf { it.isNotBlank() } ?: current.sessionId
                val nextProfile = profile?.takeIf { it.isNotBlank() } ?: current.profile
                val nextCallId = callId?.takeIf { it.isNotBlank() } ?: current.callId
                activeTarget = Target(nextSession, nextProfile, nextCallId)
            }
            if (Looper.myLooper() == Looper.getMainLooper()) run.run() else main.post(run)
        }

        fun stop(context: Context) {
            val app = context.applicationContext ?: context
            val run = Runnable {
                requestSeq++
                val hadPending = pendingStart != null
                pendingStart?.finish(CancellationException("Live 已停止"))
                pendingStart = null
                activeTarget = null
                try {
                    // 若服务尚未真正启动，让已发出的 START 到达后自行进前台再清理，
                    // 避免 startForegroundService 尚未满足时被 stopService 直接结束导致系统异常。
                    if (serviceRunning || !hadPending) {
                        app.stopService(Intent(app, HermesLiveAudioService::class.java))
                    }
                } catch (error: Throwable) {
                    Log.w(TAG, "stop live audio service failed", error)
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) run.run() else main.post(run)
        }

        private fun checkSelfPermission(context: Context, permission: String): Int =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                context.checkSelfPermission(permission)
            } else {
                context.packageManager.checkPermission(permission, context.packageName)
            }
    }

    private var runningForeground = false
    private var hangUpInFlight = false
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HANGUP -> {
                hangUp()
                return START_NOT_STICKY
            }
            ACTION_START, null -> Unit
            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        val request = intent?.getLongExtra(EXTRA_REQUEST, -1L) ?: -1L
        val wasRunning = runningForeground
        val pending = pendingStart
        val completing = when {
            pending != null && pending.request == request -> pending
            // stop 后马上又 start 时旧 START 可能先到：直接按最新待启动目标启动，随后到达的 START 保持前台。
            pending != null -> pending
            else -> null
        }
        val target = when {
            completing != null -> completing.target
            pending == null && !wasRunning -> activeTarget
            else -> activeTarget
        }
        ensureChannel()
        if (target != null) activeTarget = target
        // startForegroundService 发出的任何 START 都必须在本回调内满足 startForeground，否则系统会杀进程。
        if (!startForegroundCompat(buildNotification())) {
            activeTarget = null
            if (completing != null && pendingStart === completing) pendingStart = null
            completing?.finish(IllegalStateException(getString(R.string.live_audio_start_failed)))
            runningForeground = false
            serviceRunning = false
            stopSelf()
            return START_NOT_STICKY
        }
        runningForeground = true
        serviceRunning = true
        current = this
        if (completing != null) {
            if (pendingStart === completing) pendingStart = null
            hangUpInFlight = false
            completing.finish(null)
            return START_NOT_STICKY
        }
        // 已被 stop 取消且服务此前未在运行：进前台满足系统契约后立即撤回。
        if (!wasRunning) {
            activeTarget = null
            runningForeground = false
            serviceRunning = false
            hangUpInFlight = false
            stopForegroundCompat()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (current === this) current = null
        // 只清理本实例的前台/目标状态；不取消可能已排队的新 START 请求。
        activeTarget = null
        runningForeground = false
        serviceRunning = false
        stopForegroundCompat()
        super.onDestroy()
    }

    private fun hangUp() {
        if (hangUpInFlight) return
        hangUpInFlight = true
        val target = activeTarget
        val finish = {
            activeTarget = null
            runningForeground = false
            stopForegroundCompat()
            stopSelf()
        }
        if (target == null || target.sessionId.isBlank() || target.profile.isBlank()) {
            finish()
            return
        }
        val params = JSONObject().apply {
            put("session_id", target.sessionId)
            put("profile", target.profile)
            target.callId?.takeIf { it.isNotBlank() }?.let { put("callId", it) }
        }
        try {
            HermesRuntimeController.get(applicationContext).call("desktop.live.end", params) { outcome ->
                if (outcome.isFailure) {
                    Log.i(TAG, "Live hangup end failed: ${outcome.exceptionOrNull()?.message}")
                }
                main.post(finish)
            }
        } catch (error: Throwable) {
            Log.w(TAG, "Live hangup request failed", error)
            main.post(finish)
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.live_audio_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.live_audio_channel_description)
                setShowBadge(false)
            },
        )
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val hangUp = PendingIntent.getService(
            this,
            1,
            Intent(this, HermesLiveAudioService::class.java).setAction(ACTION_HANGUP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_stat_hermes_live)
            .setContentTitle(getString(R.string.live_audio_notification_title))
            .setContentText(getString(R.string.live_audio_notification_text))
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_CALL)
            .setContentIntent(open)
            .addAction(0, getString(R.string.live_audio_hangup), hangUp)
            .build()
    }

    private fun startForegroundCompat(notification: Notification, screen: Boolean = false): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = if (screen) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
            val mic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            startForeground(NOTIFICATION_ID, notification, mic or projection)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        true
    } catch (error: Throwable) {
        Log.w(TAG, "start microphone foreground service failed", error)
        false
    }

    private fun stopForegroundCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
    }
}
