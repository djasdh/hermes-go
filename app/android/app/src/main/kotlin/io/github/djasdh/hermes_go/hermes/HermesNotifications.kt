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
import io.github.djasdh.hermes_go.hermes.interaction.HermesInteraction
import io.github.djasdh.hermes_go.hermes.notification.LiveNotification
import io.github.djasdh.hermes_go.hermes.phone.PhoneActions
import io.github.djasdh.hermes_go.phone.PhoneControl
import java.util.UUID
import java.util.concurrent.Executors

/** 与运行时服务同寿命。进程重启、任务切换、问题结算后，旧的系统按钮都失效。 */
internal class HermesNotifications(
    private val context: Context,
    private val call: (String, Fields, (Result<Any?>) -> Unit) -> Unit,
    private val publish: (Fields) -> Unit,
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
    private val publishedPrompts = mutableMapOf<String, List<Map<String, Any?>>>()
    private var binding: Binding? = null
    private var offline = false
    private var lifecycle = 0

    // 界面文字允许流式更新，只有动作所指的对象发生变化才换票。
    private class Binding(val turn: Any, val prompt: HermesInteraction?, val task: Long?, val actions: List<String>) {
        val nonce = UUID.randomUUID().toString()
    }

    fun start() {
        active = this
        manager.cancel(ID)
        phone.addSink(phoneSink)
    }

    fun close() {
        phone.removeSink(phoneSink)
        if (active === this) active = null
        clear()
    }

    fun clear() {
        handler.removeCallbacksAndMessages(null)
        scheduled = false
        lifecycle++
        binding = null
        last = null
        offline = false
        inFlight.clear()
        resyncing.clear()
        state.reset()
        publishClearedPrompts()
        manager.cancel(ID)
    }

    fun bridge(name: String, data: Fields) {
        when (name) {
            "connection.state" -> when (data["state"]) {
                "connected" -> {
                    offline = false
                    schedule()
                }
                else -> disconnect()
            }
            "desktop.changed" -> {
                if (offline) return
                when (val change = state.applyChanged(data)) {
                    is StateChange.Applied -> {
                        syncPromptPublication(change.sessionId)
                        schedule()
                    }
                    is StateChange.NeedState -> requestState(change.sessionId, change.profile)
                    StateChange.Ignored -> Unit
                }
            }
            "desktop.state" -> {
                if (offline) return
                if (state.applyState(data)) {
                    val id = data["session_id"] as? String
                    if (id != null) syncPromptPublication(id)
                    schedule()
                }
            }
        }
    }

    private fun disconnect() {
        offline = true
        lifecycle++
        binding = null
        last = null
        inFlight.clear()
        resyncing.clear()
        state.reset()
        publishClearedPrompts()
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
            val snapshot = outcome.getOrNull().fields()
            if (state.applyState(snapshot)) publishPromptsForSnapshot(sessionId)
            schedule()
        }
    }

    private fun publishPromptsForSnapshot(sessionId: String) {
        syncPromptPublication(sessionId)
    }

    private fun syncPromptPublication(sessionId: String) {
        val prompts = state.rawPrompts(sessionId)
        if (publishedPrompts[sessionId] == prompts) return
        if (prompts.isEmpty()) publishedPrompts.remove(sessionId) else publishedPrompts[sessionId] = prompts
        publish(promptEvent(sessionId))
    }

    private fun publishClearedPrompts() {
        val ids = publishedPrompts.keys.toList()
        publishedPrompts.clear()
        ids.forEach { publish(promptEvent(it)) }
    }

    fun promptEvent(id: String): Fields {
        val prompts = state.rawPrompts(id)
        return mapOf(
            "type" to "interaction",
            "session_id" to id,
            "prompt" to prompts.firstOrNull(),
            "prompts" to prompts,
        )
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
        if (offline || card == null || turn == null || key in resyncing || !manager.areNotificationsEnabled()) {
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

    fun answer(args: Fields, done: (Boolean) -> Unit) {
        if (offline) return done(false)
        val invocation = state.answerCall(args) ?: return done(false)
        if ((invocation.profile to invocation.sessionId) in resyncing) return done(false)
        send(invocation.prompt, invocation.call, done)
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
