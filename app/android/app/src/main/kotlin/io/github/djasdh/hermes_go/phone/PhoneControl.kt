package io.github.djasdh.hermes_go.phone

import io.github.djasdh.hermes_go.i18n.AppStrings
import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import io.github.djasdh.hermes_go.MainActivity
import io.github.djasdh.hermes_go.R
import io.github.djasdh.hermes_go.phone.a11y.A11yKeeper
import io.github.djasdh.hermes_go.phone.a11y.MlKitLocalOcr
import io.github.djasdh.hermes_go.phone.a11y.PhoneA11yService
import io.github.djasdh.hermes_go.phone.background.HandoffMoveState
import io.github.djasdh.hermes_go.phone.background.BackgroundControl
import io.github.djasdh.hermes_go.phone.background.BackgroundPreview
import io.github.djasdh.hermes_go.phone.background.SecureSettingsGrant
import io.github.djasdh.hermes_go.phone.mascot.MascotArgumentException
import io.github.djasdh.hermes_go.phone.mascot.MascotAskSpec
import io.github.djasdh.hermes_go.phone.mascot.MascotNoticeKind
import io.github.djasdh.hermes_go.phone.mascot.MascotPromptChoice
import io.github.djasdh.hermes_go.phone.mascot.MascotPromptPriority
import io.github.djasdh.hermes_go.phone.mascot.MascotPromptQuestion
import io.github.djasdh.hermes_go.phone.mascot.MascotPromptRequest
import io.github.djasdh.hermes_go.phone.mascot.MascotPromptResponse
import io.github.djasdh.hermes_go.phone.mascot.MascotToolCodec
import io.github.djasdh.hermes_go.phone.mascot.MascotToolRequest
import io.github.djasdh.hermes_go.phone.trace.PhoneTrace
import io.github.djasdh.hermes_go.phone.trace.PhoneTraceGate
import io.github.djasdh.hermes_go.phone.trace.PhoneTraceStore
import io.github.djasdh.hermes_go.phone.trace.PhoneTraceSelfCheck
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Process-wide owner of phone control on Android: the master switch and app lists (prefs),
 * the [PhoneEnv] the core runs against, the task's status line, the screen-off stop, and the
 * status pushed to Flutter.
 */
class PhoneControl private constructor(private val app: Context) : PhoneEnv, ControlListener {
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    @Volatile private var policiesCache: PhonePolicies = readPolicies()
    private val main = Handler(Looper.getMainLooper())
    private val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val ticker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "hermes-phone-status").apply { isDaemon = true } }

    private val taskIds = java.util.concurrent.atomic.AtomicLong()
    private val handoffIo = Executors.newCachedThreadPool { r -> Thread(r, "hermes-phone-handoff").apply { isDaemon = true } }
    private val checkingDeadPeer = java.util.concurrent.atomic.AtomicBoolean()
    private val cleanupIo = Executors.newSingleThreadExecutor { r -> Thread(r, "hermes-phone-cleanup").apply { isDaemon = true } }
    internal val traceIo = Executors.newSingleThreadExecutor { r -> Thread(r, "hermes-phone-trace").apply { isDaemon = true } }
    private val traceStore = PhoneTraceStore(
        read = { app.getSharedPreferences("phone_trace", Context.MODE_PRIVATE).getString("tasks", null) },
        commit = { value -> app.getSharedPreferences("phone_trace", Context.MODE_PRIVATE)
            .edit().putString("tasks", value).commit() },
    )
    internal val trace = PhoneTrace(SystemClock::elapsedRealtime, { record -> traceIo.execute { traceStore.append(record) } })

    /** Developer-only read on the plugin IO lane. Failed persistence never changes a phone action. */
    internal fun traceRecords(): List<Map<String, Any?>> = traceStore.recordsWithCurrent(trace)

    private val taskJournal = PhoneTaskJournal(
        read = { app.getSharedPreferences("phone_task_journal", Context.MODE_PRIVATE).getString("records", null) },
        commit = { value -> app.getSharedPreferences("phone_task_journal", Context.MODE_PRIVATE)
            .edit().putString("records", value).commit() },
        save = { value -> app.getSharedPreferences("phone_task_journal", Context.MODE_PRIVATE)
            .edit().putString("records", value).apply() },
    )

    val tasks = PhoneTasks(clock = SystemClock::elapsedRealtime, idSource = taskIds::incrementAndGet)
    val log = ActionLog()
    val system = SystemActions(app)
    private val localizedUi = PhoneUiText { key, args ->
        when (key) {
            "phone_log_clipboard_write" -> return@PhoneUiText AppStrings.plural(app, R.plurals.phone_log_clipboard_write, args[0] as Int, *args.toTypedArray())
            "phone_log_type" -> return@PhoneUiText AppStrings.plural(app, R.plurals.phone_log_type, args[2] as Int, *args.toTypedArray())
        }
        val id = when (key) {
            "phone_shell_confirm" -> R.string.phone_shell_confirm
            "phone_waived_status" -> R.string.phone_waived_status
            "phone_move_background" -> R.string.phone_move_background
            "phone_opening_background" -> R.string.phone_opening_background
            "phone_reading_background" -> R.string.phone_reading_background
            "phone_reading_screen" -> R.string.phone_reading_screen
            "phone_system_handler_unconfirmed" -> R.string.phone_system_handler_unconfirmed
            "phone_system_attempt_stopped" -> R.string.phone_system_attempt_stopped
            "phone_system_review_notice" -> R.string.phone_system_review_notice
            "phone_system_review_unavailable" -> R.string.phone_system_review_unavailable
            "phone_system_review_timeout" -> R.string.phone_system_review_timeout
            "phone_system_review_continued" -> R.string.phone_system_review_continued
            "phone_reading_list" -> R.string.phone_reading_list
            "phone_acting" -> R.string.phone_acting
            "phone_status_tap" -> R.string.phone_status_tap
            "phone_status_long_tap" -> R.string.phone_status_long_tap
            "phone_status_type" -> R.string.phone_status_type
            "phone_status_scroll" -> R.string.phone_status_scroll
            "phone_status_tap_xy" -> R.string.phone_status_tap_xy
            "phone_status_coordinate" -> R.string.phone_status_coordinate
            "phone_status_key" -> R.string.phone_status_key
            "phone_status_press" -> R.string.phone_status_press
            "phone_key_back" -> R.string.phone_key_back
            "phone_key_home" -> R.string.phone_key_home
            "phone_key_recents" -> R.string.phone_key_recents
            "phone_key_notifications" -> R.string.phone_key_notifications
            "phone_confirm_first_app" -> R.string.phone_confirm_first_app
            "phone_confirm_plan_apps" -> R.string.phone_confirm_plan_apps
            "phone_confirm_element" -> R.string.phone_confirm_element
            "phone_confirm_tap" -> R.string.phone_confirm_tap
            "phone_confirm_long_tap" -> R.string.phone_confirm_long_tap
            "phone_confirm_type" -> R.string.phone_confirm_type
            "phone_confirm_submit" -> R.string.phone_confirm_submit
            "phone_confirm_existing_submit" -> R.string.phone_confirm_existing_submit
            "phone_confirm_tap_xy" -> R.string.phone_confirm_tap_xy
            "phone_confirm_background_coordinate" -> R.string.phone_confirm_background_coordinate
            "phone_confirm_visual_main" -> R.string.phone_confirm_visual_main
            "phone_confirm_visual_background" -> R.string.phone_confirm_visual_background
            "phone_confirm_coordinate_long" -> R.string.phone_confirm_coordinate_long
            "phone_confirm_coordinate_swipe" -> R.string.phone_confirm_coordinate_swipe
            "phone_confirm_scroll" -> R.string.phone_confirm_scroll
            "phone_confirm_key" -> R.string.phone_confirm_key
            "phone_current_app" -> R.string.phone_current_app
            "phone_log_apps" -> R.string.phone_log_apps
            "phone_log_apps_filtered" -> R.string.phone_log_apps_filtered
            "phone_log_open_url" -> R.string.phone_log_open_url
            "phone_log_open_url_scheme" -> R.string.phone_log_open_url_scheme
            "phone_log_open_app" -> R.string.phone_log_open_app
            "phone_log_system_returned_success" -> R.string.phone_log_system_returned_success
            "phone_log_system_returned_failure" -> R.string.phone_log_system_returned_failure
            "phone_log_open_background" -> R.string.phone_log_open_background
            "phone_log_notify" -> R.string.phone_log_notify
            "phone_log_clipboard_read" -> R.string.phone_log_clipboard_read
            "phone_log_background_read" -> R.string.phone_log_background_read
            "phone_log_screen_read" -> R.string.phone_log_screen_read
            "phone_log_collect" -> R.string.phone_log_collect
            "phone_log_scroll" -> R.string.phone_log_scroll
            "phone_log_tap_xy" -> R.string.phone_log_tap_xy
            "phone_log_coordinate" -> R.string.phone_log_coordinate
            "phone_log_key" -> R.string.phone_log_key
            "phone_log_handoff" -> R.string.phone_log_handoff
            "phone_log_long_tap" -> R.string.phone_log_long_tap
            "phone_log_tap" -> R.string.phone_log_tap
            "phone_log_submit" -> R.string.phone_log_submit
            "phone_log_type_secret" -> R.string.phone_log_type_secret
            "phone_role_button" -> R.string.phone_role_button
            "phone_role_input" -> R.string.phone_role_input
            "phone_role_list" -> R.string.phone_role_list
            "phone_role_switch" -> R.string.phone_role_switch
            "phone_role_checkbox" -> R.string.phone_role_checkbox
            "phone_role_radio" -> R.string.phone_role_radio
            "phone_role_slider" -> R.string.phone_role_slider
            "phone_role_dropdown" -> R.string.phone_role_dropdown
            "phone_role_link" -> R.string.phone_role_link
            "phone_role_tab" -> R.string.phone_role_tab
            "phone_role_image" -> R.string.phone_role_image
            "phone_role_text" -> R.string.phone_role_text
            else -> null
        }
        id?.let { AppStrings.get(app, it, *args.toTypedArray()) }
    }

    override val installedPackage: String get() = app.packageName
    override fun uiText(): PhoneUiText = localizedUi

    private val displaySelection = PhoneDisplaySelection()
    private val legacyObservations = PhoneTaskObservations(tasks)
    val core = PhoneCore(this, tasks, log,
        onExecution = { owner -> selectExecution(tasks, owner) })
    val notificationGate = NotificationGate(app) { text, ifCurrent -> setStatusLine(text, ifCurrent) }
    val prompts: PhonePrompts = PhonePrompts(app, tasks, ::isEnabled, ::isLocked, notificationGate, ::reopen, displaySelection) { id, session ->
        sessions.task(id)?.takeIf { it.sessionId == null || it.sessionId == session }?.tasks
    }
    private val sessions = PhoneTaskSessions(SystemClock::elapsedRealtime, taskIds::incrementAndGet, ::createSessionCore, tasks, core, ::emitStatus,
        { task ->
            if (task.sessionId != null) onSessionTask(task.tasks, task.tasks.snapshot())
            refreshScreenOff()
        },
        settleResources = { taskId -> background.endTask(taskId) },
        parkScreen = { taskId -> background.parkSealedTask(taskId) },
        parkedCleanupChanged = ::refreshScreenOff,
        dispatchCleanup = { action ->
            if (Looper.myLooper() == Looper.getMainLooper()) cleanupIo.execute(action) else action()
        },
        journal = taskJournal,
        trace = trace,
        backgroundCapacity = { background.parallelism().effectiveLimit },
        recoveryReady = { isEnabled() && !isLocked() },
        prepareBackground = { task, owner -> background.prepareForTask(owner) { task.tasks.isCurrent(owner) } },
        cancelScope = { record, state ->
            // Registry admission stays sealed until these lock-free side effects finish.
            background.sealTask(state.id)
            shell.cancel(state.id)
            if (state.stopped) record.activeWorker?.interruptCurrent(record.tasks)
            prompts.stopTask(record.tasks)
        })

    private fun createSessionCore(task: PhoneTasks, sessionId: String?): PhoneCore {
        val gate = PhoneTraceGate(trace, task, prompts.scoped(task, sessionId) { isEnabled() })
        val observations = PhoneTaskObservations(task)
        val env = object : PhoneEnv by this@PhoneControl {
            override fun enabled(): Boolean = isEnabled()
            override fun gate(): UserGate = gate
            override fun onTaskStarted(owner: PhoneTasks.Owner) {}
            override fun driver(screen: PhoneScreen, owner: PhoneTasks.Owner): PhoneDriver? =
                driverForTask(screen, task, owner)?.let { observations.bind(it, owner) }
            override fun notifyFix(kind: String) = notifyFixFor(task, kind)
        }
        task.addListener { state -> onSessionTask(task, state) }
        return PhoneCore(env, task, log, core.worker,
            onExecution = { owner -> selectExecution(task, owner) })
    }

    private fun onSessionTask(task: PhoneTasks, state: PhoneTasks.Snapshot) {
        trace.state(task, state)
        if (!state.active || state.paused || state.stopped) shell.cancel(state.id)
        preview.refresh()
        prompts.check()
        val record = sessions.all().firstOrNull { it.tasks === task } ?: return
        if (!state.active) sessions.onInactive(record, state)
        updateTaskUi(task, state)
        emitStatus()
        scheduleSyncTicker()
    }

    @Volatile private var lastStatus: Map<String, Any?>? = null
    // Only the process-lifetime ticker capture lane reads or increments this value.
    private var statusRevision = 0L
    // Only accessed on the single-threaded `ticker` executor.
    private var tickFuture: ScheduledFuture<*>? = null
    private var stableKeepFuture: ScheduledFuture<*>? = null
    @Volatile private var keptTask = 0L
    private var screenReceiver: BroadcastReceiver? = null
    private val sinks = CopyOnWriteArraySet<(Map<String, Any?>) -> Unit>()
    val background: BackgroundControl = BackgroundControl.get(app)
    val shell = io.github.djasdh.hermes_go.phone.shell.AndroidShellController(app) {
        ticker.execute { emitStatus() }
    }
    val preview = BackgroundPreview(app, background::previewTarget, { taskId ->
        val task = sessions.task(taskId)?.tasks?.snapshot()
        task?.active == true && task.id == taskId && !isLocked()
    }, ::emitStatus)

    /** 手机端点的最小接口：仅转发准入、执行和精确 run 结束，不绕过授权/主开关/停止。 */
    internal val phoneCallHost: PhoneCallHost = object : PhoneCallHost {
        override fun beginLaunch() {
            sessions.beginCallerLaunch()
        }

        override fun admit(caller: PhoneCaller): PhoneCallAdmission {
            val admission = sessions.admit(caller)
            return PhoneCallAdmission { name, args -> sessions.run(admission, name, args) }
        }

        override fun endRun(sessionId: String, runId: String, completion: String): String? {
            val task = try {
                sessions.admitEnd(sessionId, runId, completion)
            } catch (_: PhoneTaskSessions.CapacityExceeded) {
                return PhoneTaskSessions.CAPACITY_MESSAGE
            }
            // 只结束该 run 的工具反问等待；会话气泡与最近结果保留，
            // 授权/反问由 Hermes 会话状态结算/断线路径及时撤回。
            retireMascotAsks(sessionId, runId, "ended")
            if (task != null) {
                cleanupIo.execute {
                    try {
                        background.sealTask(task.tasks.snapshot().id)
                    } finally {
                        sessions.settleEnd(task)
                    }
                }
            }
            return null
        }

        override fun endLaunch() {
            retireMascotAsks(null, null, "ended")
            sessions.retire()
        }

        override fun mascot(caller: PhoneCaller, args: Map<String, Any?>): ToolOutput {
            sessions.detachedRefusal(caller)?.let { return ToolOutput(it, isError = true) }
            return handleMascotTool(caller, args)
        }
    }

    /** 正在等待用户回答的工具反问：按调用回合隔离，回合结束/关闭开关时取消并回执未回答。 */
    private class MascotAskWaiter(val sessionId: String, val runId: String) {
        val latch = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        @Volatile var response: MascotPromptResponse? = null
        val finish: (MascotPromptResponse) -> Unit = { value ->
            if (done.compareAndSet(false, true)) {
                response = value
                latch.countDown()
            }
        }
    }

    private val mascotAsks = HashMap<String, MascotAskWaiter>()

    private fun retireMascotAsks(sessionId: String?, runId: String?, reason: String) {
        val due = synchronized(mascotAsks) {
            mascotAsks.filter { (_, waiter) ->
                (sessionId == null || waiter.sessionId == sessionId) &&
                    (runId == null || waiter.runId == runId)
            }
        }
        for ((key, waiter) in due) {
            synchronized(mascotAsks) { mascotAsks.remove(key) }
            PhoneRegistry.mascotHost?.dismissPrompt(key, reason)
            waiter.finish(MascotPromptResponse.Cancelled(reason))
        }
    }

    /**
     * `phone_mascot` 的实际执行：
     * - 参数由 [MascotToolCodec] 严格校验（与 Python schema 一致），不接受任意命令；
     * - 只读写无障碍服务上的吉祥物组件；授权/反问由该组件回调，工具调用在桥接线程等待；
     * - ask 超时/取消/忙/不可用都返回结构化回执，不伪造用户答案。
     */
    private fun handleMascotTool(caller: PhoneCaller, rawArgs: Map<String, Any?>): ToolOutput {
        val request = try {
            MascotToolCodec.parse(rawArgs)
        } catch (error: MascotArgumentException) {
            return ToolOutput(
                Json.write(mapOf("ok" to false, "reason" to "invalid", "message" to error.message)),
                isError = true,
            )
        }
        val host = PhoneRegistry.mascotHost
        if (host == null) {
            return ToolOutput(
                Json.write(mapOf("ok" to false, "reason" to "unavailable", "message" to "吉祥物悬浮层当前不可用（无障碍服务未连接）。")),
                isError = true,
            )
        }
        fun result(map: Map<String, Any?>): ToolOutput = ToolOutput(Json.write(map), isError = false)
        fun status(): Map<String, Any?> = mapOf("ok" to true) + host.status()
        return when (request) {
            is MascotToolRequest.Show -> {
                val ok = host.show(request.mood, request.text, caller.sessionId)
                if (ok) result(mapOf("ok" to true, "visible" to true) + host.status())
                else ToolOutput(Json.write(mapOf("ok" to false, "reason" to "unavailable")), isError = true)
            }
            MascotToolRequest.Hide -> {
                val hidden = host.hide()
                result(mapOf(
                    "ok" to hidden,
                    "hidden" to hidden,
                    "reason" to if (hidden) null else "prompt_active",
                ) + host.status())
            }
            is MascotToolRequest.Live -> {
                val text = if (request.percent != null) "${request.text} · ${request.percent}%" else request.text
                val ok = host.updateLive(text, MascotNoticeKind.LIVE, request.mood, caller.sessionId)
                result(mapOf("ok" to ok, "percent" to request.percent) + host.status())
            }
            is MascotToolRequest.Status -> result(status())
            MascotToolRequest.Collapse -> {
                val collapsed = host.collapse()
                result(mapOf(
                    "ok" to collapsed,
                    "collapsed" to collapsed,
                    "reason" to if (collapsed) null else "prompt_active",
                ) + host.status())
            }
            is MascotToolRequest.Ask -> askMascot(caller, request.spec, host) { result(it) }
        }
    }

    private fun askMascot(
        caller: PhoneCaller,
        spec: MascotAskSpec,
        host: io.github.djasdh.hermes_go.phone.mascot.MascotHost,
        result: (Map<String, Any?>) -> ToolOutput,
    ): ToolOutput {
        val key = "mascot-ask:${caller.sessionId}:${caller.callId}"
        val question = MascotPromptQuestion(
            qid = spec.qid,
            text = spec.question,
            choices = spec.choices.map { MascotPromptChoice(it, it) },
            freeForm = spec.freeForm,
            multiSelect = spec.multiSelect,
        )
        val prompt = MascotPromptRequest(
            key = key,
            title = AppStrings.get(app, R.string.mascot_title_ask),
            body = "",
            priority = MascotPromptPriority.QUESTION,
            questions = listOf(question),
            timeoutMs = spec.timeoutMs,
            sessionId = caller.sessionId,
        )
        val waiter = MascotAskWaiter(caller.sessionId, caller.runId)
        synchronized(mascotAsks) {
            // 同一 callId 重复调用（不应发生）不覆盖旧等待。
            if (key in mascotAsks) return result(mapOf("ok" to false, "answered" to false, "reason" to "busy"))
            mascotAsks[key] = waiter
        }
        if (waiter.done.get()) {
            synchronized(mascotAsks) { mascotAsks.remove(key) }
            return result(mapOf("ok" to false, "answered" to false, "reason" to "ended"))
        }
        val presented = try {
            host.presentPrompt(prompt, waiter.finish)
        } catch (_: Exception) {
            false
        }
        if (waiter.done.get()) {
            // 展示期间回合结束：立即撤回，避免遗留孤儿卡片。
            host.dismissPrompt(key, waiter.response?.let { (it as? MascotPromptResponse.Cancelled)?.reason } ?: "ended")
            synchronized(mascotAsks) { mascotAsks.remove(key) }
            val reason = (waiter.response as? MascotPromptResponse.Cancelled)?.reason ?: "ended"
            return result(mapOf("ok" to false, "answered" to false, "reason" to reason))
        }
        if (!presented) {
            synchronized(mascotAsks) { mascotAsks.remove(key) }
            return result(mapOf("ok" to false, "answered" to false, "reason" to "busy"))
        }
        val completed = try {
            waiter.latch.await(spec.timeoutMs + 1_500L, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!completed) {
            host.dismissPrompt(key, "timeout")
            waiter.finish(MascotPromptResponse.Cancelled("timeout"))
        }
        synchronized(mascotAsks) { mascotAsks.remove(key) }
        val response = waiter.response
        val payload: Map<String, Any?> = when (response) {
            is MascotPromptResponse.Answers -> {
                val normalized = prompt.normalizedAnswers(response.answers)
                if (normalized == null) mapOf("ok" to false, "answered" to false, "reason" to "invalid")
                else mapOf("ok" to true, "answered" to true, "answers" to normalized)
            }
            is MascotPromptResponse.Action -> mapOf("ok" to false, "answered" to false, "reason" to "unsupported")
            is MascotPromptResponse.Cancelled -> mapOf("ok" to false, "answered" to false, "reason" to response.reason)
            null -> mapOf("ok" to false, "answered" to false, "reason" to "timeout")
        }
        return result(payload)
    }

    internal val selfCheck = PhoneSelfCheck(sessions, background, SystemClock::elapsedRealtime,
        unavailable = {
            when {
                !isEnabled() -> PhoneSelfCheckReport.Reason.PHONE_DISABLED
                Build.VERSION.SDK_INT < io.github.djasdh.hermes_go.phone.background.BackgroundPolicy.MIN_SDK -> PhoneSelfCheckReport.Reason.UNSUPPORTED
                isLocked() -> PhoneSelfCheckReport.Reason.LOCKED
                else -> null
            }
        }, prepareReceiver = ::registerScreenOffNow,
        changed = { refreshScreenOff(); emitStatus() })

    private val traceCheckPrefs = app.getSharedPreferences("phone_trace_self_check", Context.MODE_PRIVATE)
    private val traceCheckStore = PhoneTraceStore(
        read = { traceCheckPrefs.getString("tasks", null) },
        commit = { traceCheckPrefs.edit().putString("tasks", it).commit() },
    )
    private val traceCheckIo = Executors.newSingleThreadExecutor { r -> Thread(r, "hermes-phone-trace-check").apply { isDaemon = true } }
    internal val traceSelfCheck = PhoneTraceSelfCheck(sessions, core.worker, SystemClock::elapsedRealtime,
        execute = { traceCheckIo.execute(it) },
        persist = { record, written -> traceIo.execute { written(traceCheckStore.append(record)) } },
        // A new reader forces parsing the serialized value; writer cache cannot prove readback.
        readSaved = { PhoneTraceStore({ traceCheckPrefs.getString("tasks", null) }, { false }).all() },
        changed = ::refreshScreenOff)

    internal fun startTraceSelfCheck(client: Any, live: () -> Boolean): Map<String, Any?> {
        val driver = PhoneRegistry.mainDriver ?: return PhoneTraceSelfCheck.refused("unavailable")
        if (isLocked() || !registerScreenOffNow()) return PhoneTraceSelfCheck.refused("unavailable")
        return traceSelfCheck.start(client, live, driver) { PhoneRegistry.mainDriver === driver && !isLocked() }
            .also { refreshScreenOff() }
    }

    internal fun stopSelfChecks(client: Any? = null) { selfCheck.stop(client); traceSelfCheck.stop(client) }

    init {
        PhoneRegistry.notificationGate = notificationGate
        PhoneRegistry.promptGate = prompts
        PhoneRegistry.controlListener = this
        PhoneRegistry.unlocks = { policies().unlocks }
        // Never enter registry from a BackgroundControl callback's ownership monitor.
        background.onStatusChanged = { ticker.execute { sessions.backgroundCapacityChanged() } }
        background.onPreviewChanged = { main.post { preview.refresh() } }
        background.localOcrAllowed = { target ->
            isEnabled() && !isLocked() && target.packageName != app.packageName &&
                target.packageName !in policies().denyPackages
        }
        (app as? Application)?.let { AppVisibility.register(it) }
        tasks.addListener { onTask(it) }
        runCatching {
            val uri = Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            app.contentResolver.registerContentObserver(uri, false, object : ContentObserver(main) {
                override fun onChange(selfChange: Boolean) {
                    if (isEnabled()) ticker.execute(::keep)
                    emitStatus()
                    scheduleSyncTicker()
                }
            })
        }
        // The app's start: a force stop took the accessibility service out of the settings.
        cleanupIo.execute { taskJournal.load(); emitStatus() }
        ticker.execute {
            keep()
            syncTicker()
        }
    }

    // ── Switch and app lists ────────────────────────────────────────────────────────

    fun isEnabled(): Boolean = switchedOn(app)

    /** Off stops control tasks after any in-flight keeper settings write; diagnostics keeps its transport.
     * On needs an engine restart (the UI does it); the rebind gap never holds this switch.
     */
    fun setEnabled(enabled: Boolean): Boolean {
        synchronized(keeperSwitchLock) {
            prefs.edit().putBoolean(K_ENABLED, enabled).apply()
        }
        if (!enabled) {
            // l10n:keep agent stop reason
            sessions.stopAll("手机操控已关闭")
            PhoneRegistry.mascotHost?.let { host ->
                host.clearSession(null)
                host.hide()
            }
            retireMascotAsks(null, null, "disabled")
            shell.cancelAll()
            stopSelfChecks()
            background.sealTask()
            sessions.retire()
            displaySelection.clear()
            PhoneRegistry.overlayGate?.clearStatus { /* Stale displayed status only. */ }
            core.worker.retire()
            refreshScreenOff()
            // Let A11yKeeper reset its backoff counter when control is switched off.
            ticker.execute {
                stableKeepFuture?.cancel(false)
                stableKeepFuture = null
                keep()
            }
        } else {
            tasks.clearStop()
            ticker.execute(::keep)
        }
        emitStatus()
        scheduleSyncTicker()
        return true
    }

    override fun policies(): PhonePolicies = policiesCache

    /** Construction only, before any registry/worker can read the published cache. */
    private fun readPolicies(): PhonePolicies {
        val stored = prefs.getString(K_POLICIES, null)
        return try {
            PhonePolicies.fromMap(stored?.let { Json.parse(it) as? Map<*, *> })
        } catch (_: Exception) {
            PhonePolicies()
        }
    }

    fun setPolicies(map: Map<*, *>?): Boolean {
        applyLocalOcrPolicyUpdate(map,
            publish = { MlKitLocalOcr.get(app).setEnabled(it) },
            commit = { app.getSharedPreferences(MlKitLocalOcr.PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(MlKitLocalOcr.KEY, it).commit() },
        )?.let { return it }
        // Partial updates keep what they don't mention (the 免确认 switch sends only its flag).
        // 解除限制 is refused while any task, selected or not, may still act; restoring never is.
        val p = sessions.updatePolicies(map, { policiesCache }, { policiesCache = it }) ?: return false
        // The plugin serializes setters on its IO executor; never hold admission over preferences IO.
        prefs.edit().putString(K_POLICIES, Json.write(p.toMap())).apply()
        return true
    }

    /** `getPolicies`: the lists, a label for every listed package, and the shipped defaults. */
    fun policiesMap(): Map<String, Any?> {
        val p = policies()
        val labels = LinkedHashMap<String, String>()
        for (pkg in (p.denyPackages + p.confirmEveryWritePackages + p.alwaysAllowPackages +
                PhonePolicies().denyPackages + PhonePolicies().confirmEveryWritePackages).distinct()) {
            label(pkg)?.let { labels[pkg] = it }
        }
        return p.toMap() + mapOf("labels" to labels, "defaults" to PhonePolicies().toMap(),
            LOCAL_OCR_POLICY_FIELD to MlKitLocalOcr.get(app).enabled)
    }

    internal fun label(pkg: String): String? = try {
        app.packageManager.getApplicationLabel(app.packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) {
        null
    }

    // ── Task ────────────────────────────────────────────────────────────────────────

    fun stopTask(reason: String, taskId: Long? = null): Boolean {
        if (taskId != null && sessions.stopParked(taskId)) return true
        val record = if (taskId == null) sessions.all().firstOrNull { it.sessionId == null } ?: return false
            else sessions.task(taskId) ?: return false
        val state = record.tasks.snapshot()
        if (taskId != null && state.id != taskId) return false
        return sessions.stop(record, state, reason)
    }

    /** A notification's 停止操作: only the task it was shown for, and only while that task still runs. */
    fun stopShownTask(reason: String, taskId: Long): Boolean {
        val task = sessions.task(taskId)?.tasks ?: return false
        return stopOwner(task, task.activeOwner(taskId) ?: return false, reason)
    }

    /** Exact owner only: a stopped, ended or replaced one is refused, never redirected to another task. */
    private fun stopOwner(task: PhoneTasks, owner: PhoneTasks.Owner, reason: String): Boolean {
        val record = sessions.task(owner.taskId)?.takeIf { it.tasks === task } ?: return false
        return sessions.stop(record, owner, reason)
    }
    internal fun parkedDisplay(taskId: Long): Map<String, Any?>? = sessions.parkedDisplay(taskId)
    internal fun localTurnStarted(launch: Long, session: String): Boolean = sessions.localTurnStarted(launch, session)
    internal fun localSessionRemoved(launch: Long, session: String): Boolean {
        val removed = sessions.sessionRemoved(launch, session)
        if (removed) {
            PhoneRegistry.mascotHost?.clearSession(session)
            retireMascotAsks(session, null, "session-ended")
        }
        return removed
    }
    fun retryTaskCleanup(taskId: Long): Boolean = sessions.retryCleanup(taskId)
    fun resumeTask(taskId: Long): Boolean {
        val record = sessions.task(taskId) ?: return false
        val expected = record.tasks.snapshot()
        if (expected.id != taskId) return false
        return sessions.resume(record, expected)
    }
    fun pauseTask(taskId: Long, paused: Boolean): Boolean {
        val task = sessions.task(taskId)?.tasks ?: return false
        val owner = task.activeOwner(taskId) ?: return false
        return task.setPausedIfCurrent(owner, paused)
    }
    /** Local Flutter control. The reply describes the move as soon as it can be checked.
     * The existing handoff card may stay open waiting for the person after this reply. */
    fun takeOverBackgroundTask(taskId: Long, takeover: HandoffTakeover? = null, reply: (Map<String, Any?>) -> Unit) {
        val record = sessions.task(taskId)
        val owner = record?.tasks?.activeOwner(taskId)
        val replied = java.util.concurrent.atomic.AtomicBoolean()
        fun answer(state: String, pkg: String? = null, reason: String? = null) {
            if (replied.compareAndSet(false, true))
                reply(mapOf("taskId" to taskId, "state" to state, "packageName" to pkg, "foregroundConfirmed" to (state == "moved" && pkg != null), "reason" to reason))
        }
        if (record == null || owner == null || !background.ownsTask(owner)) {
            answer("notMoved", reason = "displayUnavailable")
            return
        }
        fun move(): String {
            if (!record.core.mayTakeOver(owner)) {
                answer("notMoved", reason = "ownerUnavailable")
                throw IllegalStateException("原任务已结束或手机已锁定。") // l10n:keep agent handoff result
            }
            val receipt = background.handoffToMain(owner) { record.core.mayTakeOver(owner) }
            answer(receipt.state.wire, receipt.packageName, receipt.reason)
            val pkg = receipt.packageName
            if (receipt.state != HandoffMoveState.MOVED || pkg == null) {
                record.tasks.setPausedIfCurrent(owner, true)
                throw IllegalStateException("尚未确认原应用位于主屏前台，请核对当前页面。") // l10n:keep agent handoff result
            }
            return "已把 ${label(pkg) ?: pkg} 搬到主屏。操作完点「继续」，将先重新读取主屏。" // l10n:keep agent handoff result
        }
        if (record.core.duringHandoff(owner, takeover) {
            if (!sessions.joinTakeover(record, owner)) {
                answer("notMoved", reason = "taskUnavailable")
                false
            } else {
                try { move() } catch (_: IllegalStateException) { answer("unconfirmed", reason = "handoffUnavailable") }
                true
            }
        }) return
        if (takeover != null) {
            answer("notMoved", reason = "handoffEnded")
            return
        }
        val admission = sessions.admitTakeover(record, owner, ::move)
        if (admission == null) {
            if (sessions.takeoverPending(record)) answer("pending", reason = "takeoverPending")
            else answer("notMoved", reason = "taskUnavailable")
            return
        }
        handoffIo.execute {
            try { sessions.run(admission, PhoneToolCatalog.HANDOFF, mapOf("reason" to "请在主屏接手当前任务。")) } // l10n:keep agent handoff result
            finally { answer("notMoved", reason = "handoffUnavailable") }
        }
    }

    fun taskState(taskId: Long): PhoneTasks? = sessions.task(taskId)?.tasks
    fun taskBusy(taskId: Long): Boolean = sessions.task(taskId)?.let(sessions::isBusy) == true
    fun taskSession(taskId: Long): String? = sessions.task(taskId)?.sessionId
    fun completedTask(taskId: Long, runId: String, generation: Long): PhoneTasks.Owner? = sessions.completed(taskId, runId, generation)
    fun taskOwnerCurrent(taskId: Long, owner: PhoneTasks.Owner): Boolean = sessions.ownerCurrent(taskId, owner)


    /**
     * Dart (`finishTask`): the turn that drove the phone ended. Ends the task — a stop's hold too —
     * and closes the overlay, ball and cards included. False when there was nothing to end, or a
     * phone call still runs, or the requested task changed. Any thread.
     */
    fun finishTask(expectedTaskId: Long? = null): Boolean {
        val taskId = expectedTaskId ?: tasks.snapshot().id
        return tasks.finish(taskId)
    }

    fun finishTaskScope(expectedTaskId: Long): PhoneTasks.Owner? {
        val record = sessions.task(expectedTaskId) ?: return null
        val expected = record.tasks.snapshot()
        if (expected.id != expectedTaskId) return null
        return sessions.finish(record, expected)
    }

    /** 尝试返回宿主页面；系统仍可能限制后台启动。 */
    fun reopen(): Boolean {
        val intent = Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        val from: Context = PhoneA11yService.instance ?: app
        return try {
            from.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun onTask(s: PhoneTasks.Snapshot) {
        trace.state(tasks, s)
        if (!s.active || s.paused || s.stopped) shell.cancel(s.id)
        preview.refresh() // Clear local pixels before endTask can enter blocking release IPC.
        prompts.check()
        val record = sessions.all().firstOrNull { it.tasks === tasks }
        if (!s.active && record != null) sessions.onInactive(record, s)
        updateTaskUi(tasks, s)
        emitStatus()
        scheduleSyncTicker()
    }

    private fun selectExecution(task: PhoneTasks, owner: PhoneTasks.Owner): (((() -> Unit) -> Boolean)?) {
        val ticket = displaySelection.select(task, owner) ?: return null
        // Selecting another owner retires the previous controls, even for an apps-only execution.
        // Consecutive calls by the same owner keep its displayed control. Platform sinks
        // run after the short Tasks -> selection commit, never while either lock is held.
        PhoneRegistry.overlayGate?.clearStatus { /* Check displayed status's own guard only. */ }
        emitStatus()
        return displaySelection.guard(ticket)
    }

    private fun updateTaskUi(task: PhoneTasks, state: PhoneTasks.Snapshot) {
        if (state.active && state.id != keptTask) {
            keptTask = state.id
            ticker.execute(::keep)
        }
        if (!state.active) {
            val cleanup = displaySelection.inactive(task, state)
            cleanup {} // Clear the matching line now, outside any UI/Binder operation.
            // Always enqueue: an old displayed status may be stale after B became selected.
            PhoneRegistry.overlayGate?.clearStatus(cleanup)
        }
    }

    private fun setStatusLine(text: String?, ifCurrent: (() -> Unit) -> Boolean) {
        if (!displaySelection.status(text, ifCurrent)) return
    }

    /** One coherent task/owner/line snapshot; never splice another execution's line into its id. */
    fun liveTask(): LiveTask? = displaySelection.view()?.let {
        LiveTask(it.state.id, it.line, it.state.app, it.state.paused)
    }

    data class LiveTask(val id: Long, val line: String?, val app: String?, val paused: Boolean)

    /** 当前显示的任务是否运行在后台虚拟屏（不触发吉祥物自动出现）。 */
    fun liveTaskOnBackground(): Boolean {
        val view = displaySelection.view() ?: return false
        return background.hasTask(view.owner) || background.ownsTask(view.owner)
    }

    fun takeOverCandidate(takeover: HandoffTakeover?): HandoffTakeover? =
        takeover?.takeIf { background.ownsTask(it.owner) }

    fun foregroundLine(): String? = liveTask()?.let { foregroundLine(it) }

    fun foregroundLine(task: LiveTask): String =
        task.line ?: AppStrings.get(app, R.string.phone_running) + (task.app?.let { label -> " · $label" } ?: "")

    /** Receiver ownership stays on main; a pending selfcheck outlives an engine bridge. */
    private fun refreshScreenOff() {
        if (Looper.myLooper() != main.looper) { main.post { refreshScreenOff() }; return }
        // Her runs stop with the screen too, switch or not.
        if (sessions.all().any { it.tasks.snapshot().active } || sessions.backgroundHeldSlots() > 0 ||
            selfCheck.needsReceiver || traceSelfCheck.needsReceiver) registerScreenOffNow()
        else {
            screenReceiver?.let { runCatching { app.unregisterReceiver(it) } }
            screenReceiver = null
        }
        scheduleSyncTicker()
    }

    /** The local start method runs on main and requires registration before taking a lease. */
    private fun registerScreenOffNow(): Boolean {
        if (screenReceiver != null) return true
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != Intent.ACTION_SCREEN_OFF) return
                stopSelfChecks()
                preview.refresh()
                background.requestInterrupt {
                    sessions.stopAll("熄屏", PhoneTasks.StopSource.SCREEN_OFF) // l10n:keep agent stop reason
                }
                cleanupIo.execute { background.finishInterrupt() }
            }
        }
        return try {
            app.registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
            screenReceiver = receiver
            true
        } catch (_: Exception) { false }
    }

    // ── Things the plugin asks for ──────────────────────────────────────────────────

    fun a11yEnabledInSettings(): Boolean = PhoneA11yService.isEnabled(app)

    fun accessibilitySettingsIntent(): Intent {
        val component = PhoneA11yService.component(app).flattenToString()
        // Undocumented but honoured by AOSP Settings and several ROMs: highlight our row.
        val args = Bundle().apply { putString(":settings:fragment_args_key", component) }
        return Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .putExtra(":settings:fragment_args_key", component)
            .putExtra(":settings:show_fragment_args", args)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun appDetailsIntent(): Intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.packageName}"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /**
     * 「读一下当前屏幕」: the person's own on-device check, never sent to a model, so it shows
     * whatever is in front (Hermes's own settings page included; the own-app rule is for tool calls).
     */
    fun testScreen(): Map<String, Any?> {
        val driver = PhoneRegistry.mainDriver
            ?: return mapOf("ok" to false, "reason" to if (a11yEnabledInSettings()) AppStrings.get(app, R.string.phone_a11y_connecting) else AppStrings.get(app, R.string.phone_a11y_off))
        val outcome = sessions.readForSelfCheck(core.worker, 8_000, 15_000) {
            if (PhoneRegistry.mainDriver !== driver) throw InterruptedException()
            val av = driver.availability()
            val read = if (!av.ok) null to (av.userReason ?: av.reason ?: AppStrings.get(app, R.string.phone_a11y_unavailable)) else driver.observe(detail = false, image = false) to null
            if (PhoneRegistry.mainDriver !== driver) throw InterruptedException()
            read
        } ?: return mapOf("ok" to false, "reason" to AppStrings.get(app, R.string.phone_busy))
        return when (outcome) {
            is SerialWorker.Outcome.Done -> {
                val (snap, reason) = outcome.value
                if (snap == null) mapOf("ok" to false, "reason" to reason) else mapOf("ok" to true, "text" to snap.text)
            }
            is SerialWorker.Outcome.TimedOut -> mapOf("ok" to false, "reason" to if (outcome.queued) AppStrings.get(app, R.string.phone_busy) else AppStrings.get(app, R.string.phone_read_timeout))
            is SerialWorker.Outcome.Failed -> mapOf("ok" to false, "reason" to (outcome.error.message ?: outcome.error.javaClass.simpleName))
            SerialWorker.Outcome.Interrupted -> mapOf("ok" to false, "reason" to AppStrings.get(app, R.string.phone_stopped))
        }
    }

    fun acknowledgeTaskInterruption(batchToken: String): Boolean =
        taskJournal.acknowledge(batchToken).also { emitStatus() }

    fun retryTaskInterruptionStorage(): Boolean = sessions.retryJournalStorage().also { emitStatus() }

    /** Capture on the same lane as events; never occupy the plugin control queue while waiting. */
    fun status(done: (Result<Map<String, Any?>>) -> Unit) {
        ticker.execute {
            val value = try { Result.success(captureStatus()) }
                catch (failure: Throwable) { Result.failure(failure) }
            done(value)
        }
    }

    /** Called only on ticker: complete sampling and revision assignment cannot interleave. */
    private fun captureStatus(): Map<String, Any?> {
        val value = linkedMapOf<String, Any?>(
            "enabled" to isEnabled(),
            "a11y" to linkedMapOf("enabled" to a11yEnabledInSettings(), "serviceConnected" to (PhoneRegistry.mainDriver != null)),
            "overlay" to (PhoneRegistry.overlayGate != null),
            "notifications" to nm.areNotificationsEnabled(),
            "confirmationNotifications" to notificationGate.available(),
            "background" to backgroundStatus(),
            "a11yKeeper" to keeperStatus(),
            "task" to tasks.snapshot().toMap(),
            "taskInterruption" to taskJournal.status(),
            "taskProtocol" to 1,
            "callerCapability" to sessions.callerCapability(),
            "parkedBackgroundDisplays" to sessions.parkedDisplays(),
            "tasks" to sessions.snapshot(),
            "selectedTaskId" to (displaySelection.ticket()?.owner?.taskId ?: 0L),
            "parallelLimit" to 1,
            "device" to linkedMapOf(
                "manufacturer" to Build.MANUFACTURER,
                "sdkInt" to Build.VERSION.SDK_INT,
                "sideloaded" to sideloaded(),
                "restricted" to RestrictedSettings.read(app),
            ),
        )
        value["statusRevision"] = ++statusRevision
        return value
    }

    fun setBackgroundParallelLimit(value: Any?): Map<String, Any?> {
        val result = background.setBackgroundParallelLimit(value)
        if (result["ok"] == true) sessions.backgroundCapacityChanged()
        return result
    }

    private fun backgroundStatus(): Map<String, Any?> = try {
        background.status() + mapOf(
            "preview" to mapOf("v" to 1, "enabled" to preview.enabled),
            "parallelism" to background.parallelism().map(sessions.backgroundHeldSlots()),
        )
    } catch (e: Exception) {
        linkedMapOf("mode" to "off", "ready" to false, "reason" to (e.message ?: AppStrings.get(app, R.string.phone_background_error)), "androidOk" to (Build.VERSION.SDK_INT >= 34), "preview" to mapOf("v" to 1, "enabled" to preview.enabled))
    }

    /** 自动恢复无障碍: whether it may work (the permission), the one-tap way to it, the command for the other. */
    private fun keeperStatus(): Map<String, Any?> {
        val granted = A11yKeeper.granted(app)
        return linkedMapOf(
            "granted" to granted,
            "path" to runCatching { background.grantPath(granted) }.getOrDefault(SecureSettingsGrant.SETUP),
            "command" to SecureSettingsGrant.command(app.packageName),
        )
    }

    /**
     * 自动恢复无障碍 → the one tap: the shell-uid engine grants WRITE_SECURE_SETTINGS over Shizuku or
     * self-ADB. Shizuku without its own permission asks for that first (`pending`) and grants once
     * the person allows. Blocks; the plugin thread.
     */
    fun grantSecureSettings(mayStart: () -> Boolean): Map<String, Any?> {
        if (!mayStart()) return mapOf("ok" to false,
            "reason" to AppStrings.get(app, R.string.background_selection_cancelled))
        return when (val path = background.grantPath(A11yKeeper.granted(app))) {
            SecureSettingsGrant.GRANTED -> mapOf("ok" to true)
            SecureSettingsGrant.SHIZUKU, SecureSettingsGrant.ADB -> {
                val attempt = background.grantSecureSettings(path, mayStart)
                val ok = A11yKeeper.granted(app)
                if (ok) ticker.execute(::keep)
                emitStatus()
                scheduleSyncTicker()
                val failed = SecureSettingsGrant.failureReason(ok, attempt)
                mapOf("ok" to ok, "reason" to failed?.let { AppStrings.get(app, it) })
            }
            SecureSettingsGrant.SHIZUKU_PERMISSION -> {
                // Permission may arrive after a new mode/off intent. Keep the original UI lease
                // through both the manager callback and this worker's queue.
                val asked = background.requestShizukuPermission { ticker.execute { grantSecureSettings(mayStart) } }
                mapOf("ok" to false, "pending" to asked, "reason" to if (asked) null else AppStrings.get(app, R.string.background_shizuku_permission))
            }
            else -> mapOf("ok" to false, "reason" to AppStrings.get(app, R.string.a11y_keeper_needs_setup))
        }
    }

    private fun keep() {
        runCatching { A11yKeeper.check(app) }
    }

    private val sideloadedCached: Boolean? by lazy {
        try {
            val installer = if (Build.VERSION.SDK_INT >= 30) {
                app.packageManager.getInstallSourceInfo(app.packageName).installingPackageName
            } else {
                @Suppress("DEPRECATION") app.packageManager.getInstallerPackageName(app.packageName)
            }
            installer == null || installer !in STORES
        } catch (_: Exception) {
            null
        }
    }

    /** Installed from a browser or file manager rather than a store (Android 13+ restricted settings apply). */
    private fun sideloaded(): Boolean? = sideloadedCached

    fun addSink(sink: (Map<String, Any?>) -> Unit) {
        sinks += sink
        ticker.execute {
            pushIfChanged(force = true)
            syncTicker()
        }
    }

    fun removeSink(sink: (Map<String, Any?>) -> Unit) {
        sinks -= sink
        scheduleSyncTicker()
    }

    /** Called by MainActivity on resume/pause/stop to refresh status and stop idle foreground polling. */
    fun onAppVisibilityChanged(resumed: Boolean) {
        if (resumed) emitStatus()
        scheduleSyncTicker()
    }

    /** Recomputes the status off the main thread and pushes it if it changed. */
    fun emitStatus() {
        if (sinks.isEmpty()) return
        ticker.execute { pushIfChanged(force = false) }
    }

    private fun pushIfChanged(force: Boolean) {
        if (sinks.isEmpty()) return
        val s = try {
            captureStatus()
        } catch (_: Exception) {
            return
        }
        val report = s - "statusRevision"
        if (!force && report == lastStatus) return
        lastStatus = report
        main.post {
            if (sinks.isEmpty()) return@post
            val outgoing = capacityStatusForDelivery(s, background.configuredParallelLimit())
            sinks.forEach { runCatching { it(outgoing) } }
            // Capture/lastStatus/revision stay on ticker; never splice a new limit into old facts.
            if (outgoing !== s) ticker.execute { pushIfChanged(force = true) }
        }
    }

    private fun needsPeriodicTick(): Boolean {
        if (sessions.all().any { it.tasks.activeOwner() != null }) return true
        if (sessions.backgroundHeldSlots() > 0 || sessions.parkedDisplays().isNotEmpty()) return true
        if (isEnabled() && !PhoneA11yService.isConnected() && A11yKeeper.granted(app)) return true
        if (isEnabled() && AppVisibility.visible && sinks.isNotEmpty()) return true
        return false
    }

    private fun scheduleSyncTicker() {
        ticker.execute(::syncTicker)
    }

    private fun syncTicker() {
        runCatching { sessions.all().forEach { it.tasks.expireIdle() } }
        val want = runCatching { needsPeriodicTick() }.getOrDefault(false)
        if (want && tickFuture == null) {
            tickFuture = ticker.scheduleWithFixedDelay({ tick() }, 2, 2, TimeUnit.SECONDS)
        } else if (!want && tickFuture != null) {
            tickFuture?.cancel(false)
            tickFuture = null
        }
    }

    private fun scheduleStableKeepReset() {
        stableKeepFuture?.cancel(false)
        // One-shot check slightly after KeeperPlan.STABLE_MS (60 s) so backoff resets even when backgrounded.
        stableKeepFuture = ticker.schedule({
            stableKeepFuture = null
            keep()
        }, 61, TimeUnit.SECONDS)
    }

    /** Demand-driven 2 s tick while active tasks, parked displays, A11y recovery, or enabled foreground UI need it. */
    private fun tick() {
        try {
            sessions.all().forEach { it.tasks.expireIdle() }
            sessions.expireParkedDisplays { cleanup -> cleanupIo.execute(cleanup) }
            val lost = background.deadPeerOwners()
            if (lost.isNotEmpty() && checkingDeadPeer.compareAndSet(false, true)) cleanupIo.execute {
                try { lost.forEach(sessions::backgroundPeerDied) }
                finally { checkingDeadPeer.set(false) }
            }
            if (isEnabled()) A11yKeeper.check(app)
            pushIfChanged(force = false)
        } catch (_: Exception) {
        } finally {
            syncTicker()
        }
    }

    // ── ControlListener (the overlay's 暂停 / 停止 / 插话, the service's own stops) ──

    override fun shownControls(): TaskControls? =
        displaySelection.controls { task, owner, reason -> stopOwner(task, owner, reason) }

    override fun onStopAllRequested(reason: String, source: PhoneTasks.StopSource) {
        stopSelfChecks()
        sessions.stopAll(reason, source)
    }

    override fun onAccessibilityChanged(connected: Boolean) {
        if (isEnabled()) {
            ticker.execute {
                keep()
                if (connected) {
                    scheduleStableKeepReset()
                } else {
                    stableKeepFuture?.cancel(false)
                    stableKeepFuture = null
                }
            }
        }
        emitStatus()
        scheduleSyncTicker()
    }

    // ── PhoneEnv ────────────────────────────────────────────────────────────────────

    override fun enabled(): Boolean = isEnabled()

    override fun isLocked(): Boolean {
        val km = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val power = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        return km.isKeyguardLocked || !power.isInteractive
    }

    private val tracedGate by lazy { PhoneTraceGate(trace, tasks, prompts) }
    override fun gate(): UserGate = tracedGate

    /**
     * The background driver is registered per task: bring it up on first use (worker thread; may
     * connect). The main one may be on its way back (自动恢复无障碍): give it a few seconds.
     */
    override fun driver(screen: PhoneScreen): PhoneDriver? {
        val owner = tasks.activeOwner() ?: return null
        return driver(screen, owner)
    }

    override fun driver(screen: PhoneScreen, owner: PhoneTasks.Owner): PhoneDriver? =
        driverForTask(screen, tasks, owner)?.let { legacyObservations.bind(it, owner) }

    private fun driverForTask(screen: PhoneScreen, task: PhoneTasks, owner: PhoneTasks.Owner): PhoneDriver? {
        if (screen == PhoneScreen.MAIN && PhoneRegistry.mainDriver == null && A11yKeeper.check(app)) {
            val until = SystemClock.elapsedRealtime() + KEEPER_WAIT_MS
            while (PhoneRegistry.mainDriver == null && SystemClock.elapsedRealtime() < until) Thread.sleep(100)
        }
        if (screen != PhoneScreen.BACKGROUND) return PhoneRegistry.mainDriver
        return runCatching {
            background.driverForTask(owner, { task.isCurrent(owner) }) { commit ->
                task.runIfCurrent(owner, commit)
            }
        }.getOrNull()
    }

    override fun beforeHandoff(screen: PhoneScreen, owner: PhoneTasks.Owner): String? {
        if (screen != PhoneScreen.BACKGROUND) return null
        check(background.hasTask(owner)) { "原后台屏当前不可用，请核对任务状态。" } // l10n:keep agent handoff result
        return "后台屏和应用已保留，停在刚才的页面。需要亲自操作时可点「在主屏接手」。操作完点「继续」，将先重新读取主屏。" // l10n:keep agent handoff result
    }

    override fun a11yState(): A11yState = when {
        PhoneRegistry.mainDriver != null -> A11yState.CONNECTED
        a11yEnabledInSettings() -> A11yState.ENABLED_NOT_CONNECTED
        else -> A11yState.DISABLED
    }

    override fun backgroundUnavailable(): String {
        val reason = (backgroundStatus()["reason"] as? String)?.let { "（$it）" } ?: ""
        // l10n:keep agent stop reason
        return "不打扰模式（后台屏）用不了$reason。只能在主屏操作；要用后台屏请用户到 设置 → 手机操控 → 不打扰模式 开通。"
    }

    override fun system(): SystemApi = system

    override fun dataAction(name: String, args: Map<String, Any?>): Map<String, Any?> =
        io.github.djasdh.hermes_go.offline.actions.PhoneActions.call(app, name, args)

    override fun androidShell(): PhoneShellExecutor = PhoneShellExecutor { ownerId, command, timeoutMs, live, confirm ->
        shell.execute(ownerId, command, timeoutMs, live, confirm)
    }

    override fun zone(): ZoneId = ZoneId.systemDefault()

    override fun notifyFix(kind: String) = notifyFixFor(tasks, kind)

    private fun notifyFixFor(task: PhoneTasks, kind: String, open: Boolean = false) {
        if (!task.firstNotice(kind)) return
        if (open) runCatching { app.startActivity(accessibilitySettingsIntent()) }
        if (!nm.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL_FIX, AppStrings.get(app, R.string.phone_fix_channel), NotificationManager.IMPORTANCE_HIGH))
        }
        val pi = PendingIntent.getActivity(app, 0, accessibilitySettingsIntent(), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(app, CHANNEL_FIX) else @Suppress("DEPRECATION") Notification.Builder(app)
        val text = if (a11yEnabledInSettings()) AppStrings.get(app, R.string.phone_a11y_disconnected_notice) else AppStrings.get(app, R.string.phone_a11y_enable_notice)
        nm.notify(
            NOTIFY_FIX_ID,
            b.setSmallIcon(R.drawable.ic_stat_hermes).setContentTitle(AppStrings.get(app, R.string.phone_a11y_title)).setContentText(text)
                .setContentIntent(pi).setAutoCancel(true).build(),
        )
    }

    companion object {
        private const val PREFS = "hermes_phone"
        private const val K_ENABLED = "enabled"

        /** Only master preference publication and the keeper's final settings writes share this lock. */
        internal val keeperSwitchLock = Any()
        private const val K_POLICIES = "policies"
        private const val CHANNEL_FIX = "hermes-phone-fix"
        private const val NOTIFY_FIX_ID = 4099

        /** How long a call needing the main screen waits for 自动恢复无障碍 to bring it back. */
        private const val KEEPER_WAIT_MS = 3_000L

        /** Installer packages of app stores; anything else (or none) counts as sideloaded. */
        private val STORES = setOf(
            "com.android.vending", "com.xiaomi.market", "com.heytap.market", "com.oppo.market", "com.bbk.appstore",
            "com.huawei.appmarket", "com.hihonor.appmarket", "com.tencent.android.qqdownloader", "com.baidu.appsearch",
            "com.wandoujia.phoenix2", "com.qihoo.appstore", "com.sec.android.app.samsungapps", "com.meizu.mstore",
            "com.smartisanos.appstore", "zte.com.market", "com.lenovo.leos.appstore", "com.coolapk.market",
        )

        @Volatile private var instance: PhoneControl? = null

        fun get(context: Context): PhoneControl =
            instance ?: synchronized(this) {
                instance ?: PhoneControl(context.applicationContext).also { instance = it }
            }

        /** Without creating it. */
        fun peek(): PhoneControl? = instance

        /** The master switch 「手机操控」, without creating the controller. */
        fun switchedOn(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(K_ENABLED, false)
    }
}

private const val LOCAL_OCR_POLICY_FIELD = "localOcrEnabled"

/** Null leaves the existing policy update untouched. OCR uses its own single-key transaction. */
internal fun applyLocalOcrPolicyUpdate(map: Map<*, *>?, publish: (Boolean) -> Unit,
    commit: (Boolean) -> Boolean): Boolean? {
    if (map?.containsKey(LOCAL_OCR_POLICY_FIELD) != true) return null
    if (map.size != 1) return false
    val enabled = map[LOCAL_OCR_POLICY_FIELD] as? Boolean ?: return false
    // OFF revokes admission even if storage fails. ON waits for a confirmed save.
    if (!enabled) publish(false)
    val saved = try { commit(enabled) } catch (_: Exception) { false }
    if (!saved) return false
    if (enabled) publish(true)
    return true
}

/** Strip a stale capacity block; never splice a new limit into old effective/held facts. */
internal fun capacityStatusForDelivery(status: Map<String, Any?>, configuredLimit: Int): Map<String, Any?> {
    val background = status["background"] as? Map<*, *> ?: return status
    val parallelism = background["parallelism"] as? Map<*, *> ?: return status
    val sampled = parallelism["configuredLimit"] as? Int ?: return status
    if (sampled == configuredLimit) return status
    return status + ("background" to (background - "parallelism"))
}
