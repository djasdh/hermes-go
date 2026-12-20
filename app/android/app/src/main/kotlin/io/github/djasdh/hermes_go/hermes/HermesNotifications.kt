package io.github.djasdh.hermes_go.hermes

import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.github.djasdh.hermes_go.MainActivity
import io.github.djasdh.hermes_go.R
import io.github.djasdh.hermes_go.hermes.interaction.HermesInteraction
import io.github.djasdh.hermes_go.hermes.notification.LiveNotification
import io.github.djasdh.hermes_go.hermes.phone.PhoneActions
import io.github.djasdh.hermes_go.i18n.AppStrings
import io.github.djasdh.hermes_go.phone.PhoneControl
import io.github.djasdh.hermes_go.phone.PhoneRegistry
import io.github.djasdh.hermes_go.phone.mascot.MascotNoticeKind
import io.github.djasdh.hermes_go.phone.mascot.MascotPromptChoice
import io.github.djasdh.hermes_go.phone.mascot.MascotPromptPriority
import io.github.djasdh.hermes_go.phone.mascot.MascotPromptQuestion
import io.github.djasdh.hermes_go.phone.mascot.MascotPromptRequest
import io.github.djasdh.hermes_go.phone.mascot.MascotPromptResponse
import io.github.djasdh.hermes_go.phone.mascot.MascotTiming
import io.github.djasdh.hermes_go.runtime.HermesRuntimeController
import java.util.UUID
import java.util.concurrent.Executors

/** 与运行时服务同寿命。进程重启、任务切换、问题结算后，旧的系统按钮都失效。 */
internal class HermesNotifications(
    private val context: Context,
    private val call: (String, Fields, (Result<Any?>) -> Unit) -> Unit,
) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val renderer = LiveNotification(context)
    private val handler = Handler(Looper.getMainLooper())
    private val state = HermesCoordinator()
    private val phone by lazy { PhoneControl.get(context) }
    private val phoneSink: (Fields) -> Unit = { if (state.phone(it)) schedule() }
    private var scheduled = false
    private val refresh = Runnable { scheduled = false; render() }
    private var last: Fields? = null
    private val inFlight = mutableSetOf<HermesInteraction>()
    private val resyncing = mutableSetOf<Pair<String, String>>()
    private var binding: Binding? = null
    private var offline = false
    private var lifecycle = 0
    private var lastMascotFeedSignature: String? = null
    private var lastMascotSessionId: String? = null
    private var lastMascotFeedSessionId: String? = null
    private var lastMascotPromptKey: String? = null
    private var mascotPromptDismissed: String? = null

    // 界面文字允许流式更新，只有动作所指的对象发生变化才换票。
    private class Binding(val turn: Any, val prompt: HermesInteraction?, val task: Long?, val actions: List<String>) {
        val nonce = UUID.randomUUID().toString()
    }

    fun start() {
        active = this
        manager.cancel(ID)
        phone.addSink(phoneSink)
        PhoneRegistry.mascotHost?.let { handler.post { publishMascot() } }
    }

    fun close() {
        phone.removeSink(phoneSink)
        if (active === this) active = null
        clear()
    }

    fun clear() {
        resetMascot()
        handler.removeCallbacksAndMessages(null)
        scheduled = false
        lifecycle++
        binding = null
        last = null
        offline = false
        inFlight.clear()
        resyncing.clear()
        state.reset()
        manager.cancel(ID)
    }

    /**
     * 吉祥物宿主注册/重连后重新发布当前会话的授权/反问与实时气泡。
     * [resetHost] 为 true 时清空本地"已展示"记录（无障碍服务重连换了新宿主），但不取消别的来源。
     */
    internal fun republishMascot(resetHost: Boolean = false) {
        val run = Runnable {
            if (resetHost) {
                lastMascotPromptKey = null
                lastMascotFeedSignature = null
                lastMascotSessionId = null
                lastMascotFeedSessionId = null
                mascotPromptDismissed = null
            }
            publishMascot()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run.run() else handler.post(run)
    }

    private fun resetMascot() {
        val host = PhoneRegistry.mascotHost
        val promptKey = lastMascotPromptKey
        val session = lastMascotSessionId
        lastMascotPromptKey = null
        lastMascotFeedSignature = null
        lastMascotSessionId = null
        lastMascotFeedSessionId = null
        mascotPromptDismissed = null
        if (host != null) {
            if (promptKey != null) host.dismissPrompt(promptKey, "session-ended")
            // 只撤回该 Hermes 会话的气泡/授权反问；不误伤同进程的手机确认卡片或其他会话的工具反问。
            if (session != null) host.clearSession(session) else host.clearSession(null)
        }
    }

    fun bridge(name: String, data: Fields) {
        when (name) {
            "connection.state" -> when (data["state"]) {
                "connected" -> {
                    val previous = state.connectionEpoch
                    if (!state.bindConnectionEpoch(data["epoch"])) {
                        disconnect()
                        return
                    }
                    if (previous != null && previous != state.connectionEpoch) {
                        resetMascot()
                        lifecycle++
                        binding = null
                        last = null
                        inFlight.clear()
                        resyncing.clear()
                        manager.cancel(ID)
                    }
                    offline = false
                    schedule()
                }
                else -> disconnect()
            }
            "desktop.changed" -> {
                if (offline) return
                when (val change = state.applyChanged(data)) {
                    is StateChange.Applied -> schedule()
                    is StateChange.NeedState -> requestState(change.sessionId, change.profile)
                    StateChange.Ignored -> Unit
                }
            }
        }
    }

    private fun disconnect() {
        resetMascot()
        offline = true
        lifecycle++
        binding = null
        last = null
        inFlight.clear()
        resyncing.clear()
        state.reset()
        manager.cancel(ID)
    }

    private fun requestState(sessionId: String, profile: String) {
        if (offline) return
        val key = profile to sessionId
        if (!resyncing.add(key)) return
        val token = lifecycle
        schedule()
        call("desktop.state", mapOf("session_id" to sessionId, "profile" to profile)) { outcome ->
            if (lifecycle != token || offline) return@call
            resyncing.remove(key)
            state.applyState(outcome.getOrNull().fields())
            schedule()
        }
    }

    private fun schedule() {
        if (!scheduled) {
            scheduled = true
            handler.postDelayed(refresh, 350)
        }
    }

    private fun Binding.current() =
        turn === state.turn && prompt === state.prompt && task == state.phoneView?.taskId

    internal fun render() {
        val card = state.card
        val turn = state.turn
        val key = state.shownKey
        // 吉祥物独立于系统通知权限; 通知被用户关闭时仍可在无障碍浮层展示会话气泡/授权反问。
        publishMascot()
        if (offline || card == null || turn == null || key in resyncing) {
            if (last != null) manager.cancel(ID)
            last = null
            binding = null
            return
        }
        if (!manager.areNotificationsEnabled()) {
            if (last != null) manager.cancel(ID)
            last = null
            binding = null
            return
        }
        if (state.prompt in inFlight) return
        val old = binding
        if (card == last && old?.current() == true) return
        val actions = (card["actions"] as? List<*>).orEmpty().mapNotNull { it.fields()["id"] as? String }
        val ticket = old?.takeIf { it.current() && it.actions == actions }
            ?: Binding(turn, state.prompt, state.phoneView?.taskId, actions)
        fun intent(id: String) = Uri.Builder().scheme("hermes-action").authority(ticket.nonce).appendPath(id).build()
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java)
            .setAction(OPEN).setData(intent("open"))
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        fun pending(id: String, input: Boolean): PendingIntent {
            val flags = when {
                !input -> PendingIntent.FLAG_IMMUTABLE
                Build.VERSION.SDK_INT >= 31 -> PendingIntent.FLAG_MUTABLE
                else -> 0
            }
            // URI 仅包含随机票据与本地索引，避免把 Desktop 的请求编号放入系统 Intent。
            val index = if (id == "dismiss") id else actions.indexOf(id).toString()
            return PendingIntent.getBroadcast(context, 0, Intent(context, HermesActionReceiver::class.java)
                .setAction(ACTION).setData(intent(index)), flags)
        }
        try {
            val notification = renderer.build(card, open, ::pending, pending("dismiss", false))
            manager.notify(ID, notification)
            binding = ticket
            last = card
        } catch (_: SecurityException) {
            // 构建期间系统通知权限可能被撤销。
            binding = null
            last = null
        }
    }

    private fun promptKeyFor(port: HermesMascotPrompt): String =
        "hermes:${port.sessionId}:${port.prompt.kind}:${port.prompt.promptId}"

    private fun buildMascotRequest(port: HermesMascotPrompt, key: String): MascotPromptRequest? {
        val prompt = port.prompt
        val direct = port.directQuestion
        if (direct != null) {
            return MascotPromptRequest(
                key = key,
                title = AppStrings.get(context, R.string.mascot_title_ask),
                body = "",
                priority = MascotPromptPriority.QUESTION,
                questions = listOf(
                    MascotPromptQuestion(
                        qid = prompt.promptId,
                        text = direct.text,
                        choices = direct.choices.map { MascotPromptChoice(it, it) },
                        freeForm = direct.freeForm,
                        multiSelect = direct.multiSelect,
                    ),
                ),
                timeoutMs = MascotTiming.PROMPT_MAX_MS,
                sessionId = port.sessionId,
            )
        }
        val actions = when (prompt.kind) {
            "approval" -> port.actions.filter {
                it.first.startsWith("approve:") || it.first.startsWith("reject:") || it.first == "open"
            }
            else -> port.actions.filter { it.first == "open" }
        }.map { (id, label) -> MascotPromptChoice(id, label) }
        val resolved = actions.ifEmpty {
            listOf(MascotPromptChoice("open", AppStrings.get(context, R.string.phone_prompt_open)))
        }
        val approval = prompt.kind == "approval"
        return MascotPromptRequest(
            key = key,
            title = AppStrings.get(context, if (approval) R.string.phone_prompt_approval_title else R.string.mascot_title_ask),
            body = prompt.text,
            priority = if (approval) MascotPromptPriority.AUTHORIZATION else MascotPromptPriority.QUESTION,
            actions = resolved,
            timeoutMs = MascotTiming.PROMPT_MAX_MS,
            sessionId = port.sessionId,
        )
    }

    /**
     * 把当前会话同步到吉祥物：待处理授权/反问优先保持并替换通知里的简单操作；
     * 否则发布最近回复/流式文本/工具进度，内容或签名变化才刷新（避免无意义重置 5 秒计时）。
     * 通知路径不删除：吉祥物不可用/忙/锁屏时仍由系统通知降级承载。
     */
    private fun publishMascot() {
        val host = PhoneRegistry.mascotHost ?: return
        val port = state.mascotPrompt()
        val prompt = port?.prompt
        if (prompt == null) {
            mascotPromptDismissed = null
        } else if (mascotPromptDismissed != null && mascotPromptDismissed != prompt.promptId) {
            mascotPromptDismissed = null
        }
        val showPrompt = !MainActivity.chatVisible && port != null && prompt != null &&
            prompt !in inFlight && prompt.promptId != mascotPromptDismissed
        if (port != null && showPrompt) {
            val key = promptKeyFor(port)
            val oldKey = lastMascotPromptKey
            if (oldKey != key) {
                if (oldKey != null) host.dismissPrompt(oldKey, "replaced")
                val request = buildMascotRequest(port, key) ?: return
                val accepted = host.presentPrompt(request) { response -> onMascotAnswer(port, request, response) }
                lastMascotPromptKey = if (accepted) key else null
                if (accepted) {
                    lastMascotSessionId = port.sessionId
                    lastMascotFeedSignature = null
                    lastMascotFeedSessionId = null
                }
            }
            return
        }
        lastMascotPromptKey?.let { old ->
            lastMascotPromptKey = null
            host.dismissPrompt(old, if (MainActivity.chatVisible) "foreground" else "settled")
        }
        val feed = state.mascotFeed()
        if (feed != null) {
            lastMascotSessionId = feed.sessionId
            lastMascotFeedSessionId = feed.sessionId
            if (lastMascotFeedSignature != feed.signature) {
                val kind = if (feed.kind == "tool") MascotNoticeKind.TOOL else MascotNoticeKind.REPLY
                if (host.publishFeed(feed.sessionId, feed.text, kind)) {
                    lastMascotFeedSignature = feed.signature
                }
            }
        } else {
            // 没有新内容时不主动清掉当前气泡：最后一次结果继续走完整的 5 秒计时并保留历史，
            // 也不误伤手机操控或其他来源已经发布的同进程气泡；只有真正切到别的会话才撤旧气泡。
            val previousFeedSession = lastMascotFeedSessionId
            val currentSession = state.sessionId
            if (previousFeedSession != null && currentSession != null && previousFeedSession != currentSession) {
                host.clearFeed(previousFeedSession)
            }
            lastMascotFeedSignature = null
            lastMascotFeedSessionId = currentSession
            lastMascotSessionId = currentSession
        }
    }

    /** 吉祥物卡片回答/取消：经 HermesCoordinator 再次核对当前 prompt 后才生成回执并发送。 */
    private fun onMascotAnswer(port: HermesMascotPrompt, request: MascotPromptRequest, response: MascotPromptResponse) {
        if (lastMascotPromptKey == request.key) lastMascotPromptKey = null
        // 仅切换展示位置，不把未回答的问题记为用户已关闭。
        if (response is MascotPromptResponse.Cancelled && response.reason == "foreground") return
        // 同一 prompt 在状态结算前不再反复弹出；通知继续展示，避免重复打扰。
        mascotPromptDismissed = port.prompt.promptId
        when (response) {
            is MascotPromptResponse.Cancelled -> Unit
            is MascotPromptResponse.Action -> {
                if (response.value == "open") {
                    openSession(port.sessionId)
                    return
                }
                val call = state.answerMascotPrompt(
                    port.sessionId, port.prompt.promptId, port.prompt.kind, actionId = response.value,
                ) ?: return
                send(port.prompt, call) {}
            }
            is MascotPromptResponse.Answers -> {
                val answer = response.answers[request.questions.firstOrNull()?.qid ?: port.prompt.promptId]
                    ?: response.answers.values.firstOrNull() ?: return
                val call = state.answerMascotPrompt(
                    port.sessionId, port.prompt.promptId, port.prompt.kind, actionId = null, answer = answer,
                ) ?: return
                send(port.prompt, call) {}
            }
        }
    }

    private fun openSession(sessionId: String) {
        runCatching { HermesRuntimeController.get(context).focus(sessionId) }
        if (PhoneControl.peek()?.reopen() != true) {
            runCatching {
                context.startActivity(
                    Intent(context, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            }
        }
    }

    fun focus(intent: Intent): String? = binding?.takeIf {
        intent.action == OPEN && intent.data?.authority == it.nonce && it.current()
    }?.let { state.sessionId }

    fun receive(intent: Intent) {
        val ticket = binding ?: return
        if (intent.action != ACTION || intent.data?.authority != ticket.nonce || !ticket.current()) return
        val index = intent.data?.lastPathSegment ?: return
        if (index == "dismiss") {
            state.dismiss(ticket.turn)
            render()
            return
        }
        if (context.getSystemService(KeyguardManager::class.java).isDeviceLocked || offline) return
        val key = state.shownKey
        if (key != null && key in resyncing) return
        val id = ticket.actions.getOrNull(index.toIntOrNull() ?: return) ?: return
        val sid = state.sessionId ?: return
        val task = state.phoneView
        if (ticket.prompt == null && task != null && id in task.actions) {
            binding = null
            val perform = Runnable {
                try {
                    PhoneActions(phone).execute(sid, task.taskId, id) { handler.post { schedule() } }
                } catch (_: Exception) {
                    handler.post { schedule() }
                }
            }
            if (id == "takeover") takeover.execute(perform) else perform.run()
            return
        }
        val text = if (id == "reply") RemoteInput.getResultsFromIntent(intent)?.getCharSequence("hermes.reply")?.toString() else null
        val command = state.respond(id, text) ?: return
        binding = null
        send(ticket.prompt, command) {}
    }

    internal fun mascotPreview(sessionId: String?) = state.mascotPreview(sessionId)
    internal fun mascotConversation(sessionId: String?) = state.mascotConversation(sessionId)
    internal val mascotSessionId get() = state.sessionId

    fun mascotComposer(): ((String, (Boolean) -> Unit) -> Unit)? {
        val compose = state.mascotComposer() ?: return null
        return { text, done ->
            val command = compose(text)
            if (active !== this || offline || command == null) done(false)
            else send(null, command, done)
        }
    }

    private fun send(p: HermesInteraction?, command: BridgeCall, done: (Boolean) -> Unit) {
        if (p != null && !inFlight.add(p)) return done(false)
        call(command.first, command.second) { outcome ->
            val ok = if (p == null) outcome.isSuccess else outcome.getOrNull() == true
            if (p != null) inFlight.remove(p)
            schedule()
            done(ok)
        }
    }

    companion object {
        const val ID = 4712
        private val takeover = Executors.newSingleThreadExecutor { Thread(it, "hermes-notification-takeover") }
        const val OPEN = "io.github.djasdh.hermes_go.hermes.OPEN"
        private const val ACTION = "io.github.djasdh.hermes_go.hermes.ACT"
        var active: HermesNotifications? = null
            private set
    }
}

class HermesActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        HermesNotifications.active?.receive(intent)
    }
}
