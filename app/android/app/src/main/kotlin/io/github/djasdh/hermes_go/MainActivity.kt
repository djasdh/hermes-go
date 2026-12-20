package io.github.djasdh.hermes_go

import android.content.Context
import android.app.NotificationManager
import android.provider.Settings
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import io.github.djasdh.hermes_go.assistant.HermesAssistantBridge
import io.github.djasdh.hermes_go.feel.FeelPlugin
import io.github.djasdh.hermes_go.hermes.HermesNotifications
import io.github.djasdh.hermes_go.offline.OfflineManagement
import io.github.djasdh.hermes_go.runtime.HermesRuntimeController
import io.github.djasdh.hermes_go.performance.PerformancePlugin
import io.github.djasdh.hermes_go.phone.PhoneControl
import io.github.djasdh.hermes_go.phone.PhoneRegistry
import io.github.djasdh.hermes_go.phone.PhonePlugin
import io.github.djasdh.hermes_go.phone.background.BackgroundControl
import io.github.djasdh.hermes_go.runtime.HermesLiveAudioService
import io.github.djasdh.hermes_go.runtime.HermesRuntimePlugin
import io.github.djasdh.hermes_go.runtime.HermesRuntimeService
import io.github.djasdh.hermes_go.theme.DynamicColorPlugin
import java.lang.ref.WeakReference
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

private class PendingLiveAudioStart(
    val sessionId: String?,
    val profile: String?,
    val callId: String?,
    val requestCode: Int,
    private val result: MethodChannel.Result,
) {
    private val replied = AtomicBoolean(false)

    val done: Boolean get() = replied.get()

    fun success() {
        if (replied.compareAndSet(false, true)) {
            runCatching { result.success(mapOf("ok" to true)) }
        }
    }

    fun error(code: String, message: String) {
        if (replied.compareAndSet(false, true)) {
            runCatching { result.error(code, message, null) }
        }
    }
}

class MainActivity : FlutterActivity() {
    private var appChannel: MethodChannel? = null
    private var liveChannel: MethodChannel? = null
    private var assistantChannel: MethodChannel? = null
    private var pendingLiveAudioStart: PendingLiveAudioStart? = null
    private var liveAudioRequestSeq = 0
    private val assistantBridge = HermesAssistantBridge()
    private val visibilityToken = Any()
    private val visible get() = visibleHost === visibilityToken
    private var chatImagePicker: ChatImagePicker? = null
    private var offlineManagement: OfflineManagement? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        if (savedInstanceState == null && intent.action == Intent.ACTION_ASSIST) {
            assistantBridge.onAssistantIntent(wasForeground = false)
        }
        super.onCreate(savedInstanceState)
        // Fully transparent system bars, no OEM scrim behind the gesture handle.
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) window.setDecorFitsSystemWindows(false)
        // The app's sounds follow the media volume (feel/FeelPlugin.kt): Android 8 points idle volume
        // keys at the ringer, 9 and later already at media.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) volumeControlStream = AudioManager.STREAM_MUSIC
        handleRuntimeDebugIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == Intent.ACTION_ASSIST) {
            // onNewIntent 前系统会先暂停前台 Activity，直到 onStop 才算离开原界面。
            assistantBridge.onAssistantIntent(wasForeground = visible)
        }
        handleRuntimeDebugIntent(intent)
    }

    /** Device-test hook: `adb shell am start ... --ez hermes.start true`. */
    private fun handleRuntimeDebugIntent(intent: Intent?) {
        if (intent?.action == HermesNotifications.OPEN) {
            HermesNotifications.active?.focus(intent)?.let { HermesRuntimeController.get(this).focus(it) }
            return
        }
        when {
            intent?.getBooleanExtra("hermes.start", false) == true -> HermesRuntimeService.start(this)
            intent?.getBooleanExtra("hermes.install", false) == true -> HermesRuntimeService.start(this)
            intent?.getBooleanExtra("hermes.stop", false) == true -> HermesRuntimeService.stop(this)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        cachedMaxMode = null
    }

    override fun onStop() {
        if (visible) setHostVisible(false)
        super.onStop()
        PhoneControl.peek()?.onAppVisibilityChanged(resumed = false)
        offlineManagement?.onHostForegroundChanged(false)
    }

    override fun onResume() {
        super.onResume()
        setHostVisible(true)
        BackgroundControl.get(applicationContext).restoreKeptChannel()
        PhoneControl.peek()?.onAppVisibilityChanged(resumed = true)
        inForeground = true
        offlineManagement?.onHostForegroundChanged(true)
        applyRefreshRate()
    }

    override fun onPause() {
        inForeground = false
        applyRefreshRate()
        super.onPause()
        PhoneControl.peek()?.onAppVisibilityChanged(resumed = false)
    }

    // 短暂失焦（权限对话框、切换 Intent）期间聊天页仍可见，直到 onStop 再交给浮层。
    private fun setHostVisible(on: Boolean) {
        visibleHost = if (on) visibilityToken else null
        PhoneRegistry.mascotHost?.setHostVisible(on)
        HermesNotifications.active?.republishMascot()
        PhoneControl.peek()?.prompts?.onHostVisible(on)
    }

    /**
     * The window's preferred display mode, from the in-app refresh-rate setting.
     *
     * `preferredDisplayModeId = 0` means "no preference": the system picks, and its own
     * refresh-rate setting and power saving still decide. Apps that never ask stay at 60 or
     * 90 Hz on some 120 Hz phones; once an app does ask, those systems show their per-app
     * switch as an in-app setting.
     */
    private fun applyRefreshRate() {
        val want = if (inForeground && (refreshMode == "max" || (refreshMode != "system" && framesActive))) {
            maxDisplayMode()
        } else null
        val target = want?.modeId ?: 0
        if (window.attributes.preferredDisplayModeId != target) {
            window.attributes = window.attributes.apply { preferredDisplayModeId = target }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val cached = votedView?.get()
        val view = if (cached != null && cached.isAttachedToWindow) {
            cached
        } else {
            flutterSurfaceView(findViewById<View>(FlutterActivity.FLUTTER_VIEW_ID)) ?: return
        }
        if (view !== cached) {
            votedView = WeakReference(view)
            view.holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) = applyRefreshRate()
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
                override fun surfaceDestroyed(holder: SurfaceHolder) {}
            })
        }
        val surface = view.holder.surface
        if (surface.isValid) surface.setFrameRate(want?.refreshRate ?: 0f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
    }

    private fun maxDisplayMode(): Display.Mode? {
        @Suppress("DEPRECATION")
        val display = windowManager.defaultDisplay
        val now = display.mode
        val cached = cachedMaxMode
        if (cached != null && display.displayId == cachedDisplayId &&
            now.physicalWidth == cachedWidth && now.physicalHeight == cachedHeight) {
            return cached
        }
        val best = display.supportedModes
            .filter { it.physicalWidth == now.physicalWidth && it.physicalHeight == now.physicalHeight }
            .maxByOrNull { it.refreshRate }
        cachedDisplayId = display.displayId
        cachedWidth = now.physicalWidth
        cachedHeight = now.physicalHeight
        cachedMaxMode = best
        return best
    }

    private var cachedMaxMode: Display.Mode? = null
    private var cachedDisplayId: Int = Display.INVALID_DISPLAY
    private var cachedWidth: Int = 0
    private var cachedHeight: Int = 0

    /** Flutter's SurfaceView, which [applyRefreshRate] also votes on. */
    private var votedView: WeakReference<SurfaceView>? = null

    private fun flutterSurfaceView(view: View?): SurfaceView? {
        if (view is SurfaceView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                flutterSurfaceView(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        flutterEngine.plugins.add(PhonePlugin())
        flutterEngine.plugins.add(PerformancePlugin())
        flutterEngine.plugins.add(DynamicColorPlugin())
        flutterEngine.plugins.add(FeelPlugin())
        flutterEngine.plugins.add(HermesRuntimePlugin())
        chatImagePicker = ChatImagePicker(this)
        offlineManagement = OfflineManagement(this).also { manager ->
            manager.initialize()
            manager.attach(flutterEngine.dartExecutor.binaryMessenger)
        }
        appChannel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "hermes/app")
        appChannel!!.setMethodCallHandler { call, result ->
            when (call.method) {
                "getTimeZoneId" -> result.success(TimeZone.getDefault().id)
                "getStorageDir" -> result.success(filesDir.absolutePath)
                "permissionStatus" -> {
                    val manager = getSystemService(NotificationManager::class.java)
                    result.success(mapOf(
                        "notification" to manager.areNotificationsEnabled(),
                        "microphone" to (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED),
                        "camera" to (checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED),
                    ))
                }
                "requestPermission" -> {
                    val permission = call.argument<String>("permission")
                    val androidPermission = when (permission) {
                        "notification" -> if (Build.VERSION.SDK_INT >= 33) android.Manifest.permission.POST_NOTIFICATIONS else null
                        "microphone" -> android.Manifest.permission.RECORD_AUDIO
                        "camera" -> android.Manifest.permission.CAMERA
                        else -> null
                    }
                    if (androidPermission == null) {
                        result.success(false)
                    } else if (checkSelfPermission(androidPermission) == PackageManager.PERMISSION_GRANTED) {
                        result.success(true)
                    } else {
                        requestPermissions(arrayOf(androidPermission), when (permission) {
                            "notification" -> 4712
                            "microphone" -> 4713
                            else -> 4714
                        })
                        result.success(true)
                    }
                }
                "notificationSettings" -> {
                    val manager = getSystemService(NotificationManager::class.java)
                    if (Build.VERSION.SDK_INT >= 33 && !manager.areNotificationsEnabled() &&
                        checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED &&
                        !getPreferences(MODE_PRIVATE).getBoolean("notificationAsked", false)) {
                        getPreferences(MODE_PRIVATE).edit().putBoolean("notificationAsked", true).apply()
                        requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 4712)
                    } else {
                        val standard = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                        val opened = Build.VERSION.SDK_INT >= 36 && manager.areNotificationsEnabled() &&
                            runCatching { startActivity(Intent(standard).setAction(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)) }.isSuccess
                        if (!opened) startActivity(standard)
                    }
                    result.success(null)
                }
                "assistantSettings" -> result.success(openAssistantSettings())
                "pickImages" -> chatImagePicker?.pick(call, result)
                // 设置 → 性能 → 刷新率: auto | max | system, and whether Flutter is drawing.
                "setRefreshRateMode" -> {
                    when (call.argument<String>("mode")) {
                        "auto", "max", "system" -> refreshMode = call.argument<String>("mode")!!
                    }
                    applyRefreshRate()
                    result.success(null)
                }
                "setFrameActive" -> {
                    framesActive = call.argument<Boolean>("active") ?: framesActive
                    applyRefreshRate()
                    result.success(null)
                }
                "bringToFront" -> {
                    startActivity(
                        Intent(this, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    )
                    result.success(null)
                }
                "shareText" -> {
                    val text = call.argument<String>("text").orEmpty()
                    if (text.isEmpty()) {
                        result.success(false)
                    } else {
                        try {
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, text)
                                call.argument<String>("subject")?.takeIf { it.isNotBlank() }?.let {
                                    putExtra(Intent.EXTRA_SUBJECT, it)
                                }
                            }
                            startActivity(Intent.createChooser(send, call.argument<String>("chooserTitle") ?: "分享"))
                            result.success(true)
                        } catch (error: Exception) {
                            result.error("UNAVAILABLE", "无法打开分享面板", error.message)
                        }
                    }
                }
                else -> result.notImplemented()
            }
        }
        // Live 后台收音前台服务：启动结果回传 Dart，失败时由 Dart 展示错误/清理。
        liveChannel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "hermes/live")
        liveChannel!!.setMethodCallHandler { call, result ->
            when (call.method) {
                "start" -> startLiveAudio(call, result)
                "screenSharing" -> result.success(HermesLiveAudioService.screenSharing(
                    call.argument<String>("callId"), call.argument<Boolean>("enabled") == true,
                ))
                "update" -> {
                    HermesLiveAudioService.updateTarget(
                        call.argument<String>("session_id"),
                        call.argument<String>("profile"),
                        call.argument<String>("callId"),
                    )
                    result.success(mapOf("ok" to true))
                }
                "stop", "cancel" -> {
                    cancelPendingLiveAudioStart()
                    HermesLiveAudioService.stop(this)
                    result.success(mapOf("ok" to true))
                }
                else -> result.notImplemented()
            }
        }
        // 数字助理独立界面：复用当前 Flutter 引擎，由 Dart 打开独立 route。
        assistantChannel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "hermes/assistant")
        assistantBridge.attach(assistantChannel!!)
        assistantChannel!!.setMethodCallHandler { call, result ->
            when (call.method) {
                "takeLaunch" -> result.success(assistantBridge.takeLaunch())
                "finish" -> {
                    assistantBridge.finish(this@MainActivity)
                    result.success(null)
                }
                else -> result.notImplemented()
            }
        }
    }

    /**
     * 首次使用 Live：在前台 Activity 请求真实 RECORD_AUDIO 权限，等待用户响应后再启动
     * 麦克风前台服务。权限对话框/服务冷启动期间不设超时；`stop`/`cancel` 会取消待启动请求，
     * 退出页面后即使系统稍后返回授权结果也不会误启动服务或通话。
     */
    private fun startLiveAudio(call: io.flutter.plugin.common.MethodCall, result: MethodChannel.Result) {
        pendingLiveAudioStart?.error("LIVE_AUDIO_START_CANCELLED", "Live 启动被新的请求替换")
        pendingLiveAudioStart = null
        val requestCode = LIVE_AUDIO_PERMISSION_BASE + (++liveAudioRequestSeq % 1000)
        val request = PendingLiveAudioStart(
            call.argument<String>("session_id"),
            call.argument<String>("profile"),
            call.argument<String>("callId"),
            requestCode,
            result,
        )
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startLiveAudioService(request)
            return
        }
        pendingLiveAudioStart = request
        try {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), requestCode)
        } catch (error: Throwable) {
            if (pendingLiveAudioStart === request) pendingLiveAudioStart = null
            request.error(
                "LIVE_AUDIO_START_FAILED",
                error.message?.takeIf { it.isNotBlank() } ?: getString(R.string.live_audio_start_failed),
            )
        }
    }

    private fun startLiveAudioService(request: PendingLiveAudioStart) {
        HermesLiveAudioService.start(this, request.sessionId, request.profile, request.callId) { error ->
            if (request.done) return@start
            if (error == null) {
                request.success()
            } else {
                request.error(
                    "LIVE_AUDIO_START_FAILED",
                    error.message?.takeIf { it.isNotBlank() } ?: getString(R.string.live_audio_start_failed),
                )
            }
        }
    }

    private fun cancelPendingLiveAudioStart() {
        val pending = pendingLiveAudioStart ?: return
        pendingLiveAudioStart = null
        pending.error("LIVE_AUDIO_START_CANCELLED", "Live 已停止")
    }

    /** 打开系统“默认数字助理”设置页；只提供入口，不自动设置默认项。 */
    private fun openAssistantSettings(): Boolean {
        // AOSP 的 ASSISTANT 角色 requestable=false，createRequestRoleIntent 会被
        // RequestRoleActivity 直接取消；应打开系统的“数字助理应用”设置页。
        for (action in listOf(Settings.ACTION_VOICE_INPUT_SETTINGS, Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) {
            if (runCatching { startActivity(Intent(action)) }.isSuccess) return true
        }
        return false
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        offlineManagement?.onActivityResult(requestCode, resultCode, data)
        chatImagePicker?.onActivityResult(requestCode, resultCode, data)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        offlineManagement?.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val pending = pendingLiveAudioStart ?: return
        if (pending.requestCode != requestCode) return
        pendingLiveAudioStart = null
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (granted) {
            startLiveAudioService(pending)
        } else {
            pending.error("LIVE_AUDIO_PERMISSION_DENIED", getString(R.string.live_audio_permission_missing))
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        offlineManagement?.onTrimMemory(level)
    }

    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        offlineManagement?.dispose()
        offlineManagement = null
        cancelPendingLiveAudioStart()
        runCatching { HermesLiveAudioService.stop(this) }
        liveChannel?.setMethodCallHandler(null)
        liveChannel = null
        appChannel?.setMethodCallHandler(null)
        appChannel = null
        assistantChannel?.setMethodCallHandler(null)
        assistantChannel = null
        assistantBridge.detach()
        chatImagePicker?.dispose()
        chatImagePicker = null
        votedView = null
        cachedMaxMode = null
        super.cleanUpFlutterEngine(flutterEngine)
    }

    // Back on the home screen sends the app to the background instead of finishing the activity
    // (Android 12's default for launcher roots): coming back finds it as it was.
    override fun popSystemNavigator(): Boolean = moveTaskToBack(true)

    /** Flutter produced motion frames recently (owned solely by RefreshRateService in auto mode). */
    private var framesActive = false

    companion object {
        private const val LIVE_AUDIO_PERMISSION_BASE = 4732

        /** 设置 → 性能 → 刷新率; the Flutter side owns the stored choice. */
        private var refreshMode = "auto"

        /** The app is on screen (resumed). */
        @Volatile var inForeground = false
            private set
        private var visibleHost: Any? = null
        internal val chatVisible get() = visibleHost != null
    }
}
