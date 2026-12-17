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
    private val resuming = mutableMapOf<String, Any>()
    private val displayed = mutableMapOf<String, List<HermesInteraction>>()
    private val deadlines = mutableMapOf<String, Runnable>()
    private var reconnect = emptyList<String>()
    private var binding: Binding? = null
    private var offline = false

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
        deadlines.clear()
        binding = null
        last = null
        reconnect = emptyList()
        offline = false
        resuming.clear()
        inFlight.clear()
        state.reset()
        displayed.keys.toList().forEach(::sync)
        manager.cancel(ID)
    }

    fun bridge(name: String, data: Fields) {
        if (name == "connection.state") {
            if (data["state"] == "connected") {
                offline = false
                val ids = reconnect
                reconnect = emptyList()
                ids.forEach(::resume)
                schedule()
            } else {
                offline = true
                reconnect = state.activeSessions
                resuming.clear()
                binding = null
                last = null
                manager.cancel(ID)
            }
            return
        }
        if (name != "gateway.event" && name != "gateway.server_request") return
        val id = if (name == "gateway.server_request") data["params"].fields()["session_id"] as? String
            else (data["session_id"] ?: data["payload"].fields()["session_id"]) as? String
        if (id.isNullOrBlank() || id.length > 512) return
        if (data["type"] == "session.replay_gap") {
            resume(id)
            return
        }
        state.bridge(name, data)
        sync(id)
        schedule()
    }

    private fun resume(id: String) {
        if (id in resuming || offline || resuming.size >= 32) return
        val token = Any()
        resuming[id] = token
        schedule()
        call("gateway.request", mapOf("method" to "session.resume", "params" to mapOf("session_id" to id))) { outcome ->
            if (resuming[id] !== token) return@call
            resuming.remove(id)
            val snapshot = outcome.getOrNull().fields()
            if (snapshot["session_id"] == id && snapshot["running"] is Boolean) {
                state.restore(snapshot)
            } else {
                state.forget(id)
            }
            sync(id)
            schedule()
        }
    }

    private fun sync(id: String) {
        // 有界的会话表淘汰旧会话时同步撤销 UI 中持有的授权。
        for (old in displayed.keys.toList()) {
            if (old != id && state.pending(old) == null) {
                displayed.remove(old)
                deadlines.remove(old)?.let(handler::removeCallbacks)
                publish(promptEvent(old))
            }
        }
        val queue = state.pendingQueue(id)
        val prompt = queue.firstOrNull()
        if (displayed[id].orEmpty() == queue) return
        if (displayed[id]?.firstOrNull() === prompt && prompt != null) {
            displayed[id] = queue
            publish(promptEvent(id))
            return
        }
        deadlines.remove(id)?.let(handler::removeCallbacks)
        if (prompt == null) displayed.remove(id) else {
            displayed[id] = queue
            val seconds = (state.source(prompt)["timeout_s"] as? Number)?.toLong()
            if (seconds != null && seconds in 1..86400L) {
                // 以 Gateway 快照为准，客户端计时到期不能代替用户发送决定。
                val deadline = Runnable { if (state.pending(id) === prompt) resume(id) }
                deadlines[id] = deadline
                handler.postDelayed(deadline, seconds * 1000)
            }
        }
        publish(promptEvent(id))
    }

    fun promptEvent(id: String): Fields {
        val prompts = state.pendingQueue(id).map { p ->
            val raw = state.source(p)
            raw + mapOf("kind" to p.kind, "approvalKind" to raw["kind"], "prompt_id" to p.promptId, "requestId" to p.requestId,
                "execution_generation" to p.generation, "choices" to p.choices, "session_id" to p.sessionId)
        }
        return mapOf("type" to "interaction", "session_id" to id, "prompt" to prompts.firstOrNull(), "prompts" to prompts)
    }

    private fun schedule() {
        if (!scheduled) {
            scheduled = true
            handler.postDelayed(refresh, 350)
        }
    }

    private fun Binding.current() = turn === state.turn && prompt === state.prompt && task == state.phoneView?.taskId

    internal fun render() {
        val card = state.card
        val turn = state.turn
        if (offline || card == null || turn == null || state.sessionId in resuming || !manager.areNotificationsEnabled()) {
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
        if (context.getSystemService(KeyguardManager::class.java).isDeviceLocked || offline || state.sessionId in resuming) return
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
        val p = state.find(args["requestId"] as? String, args["session_id"] as? String,
            (args["execution_generation"] as? Number)?.toLong(), args["prompt_id"] as? String)
        if (p == null || p.kind != args["kind"] || offline || p.sessionId in resuming) return done(false)
        val answer = args["answer"] as? String ?: return done(false)
        val command = if (args["answers"] is Map<*, *>) {
            val answers = args["answers"].fields().mapValues { it.value as? String ?: return done(false) }
            if (answers.keys != p.questions.map { it.qid }.toSet()) return done(false)
            p.respondAnswers(answers)
        } else p.respond(answer, args["reason"] as? String)
        if (command == null) return done(false)
        send(p, command, done)
    }

    private fun send(p: HermesInteraction?, command: BridgeCall, done: (Boolean) -> Unit) {
        if (p != null && !inFlight.add(p)) return done(false)
        call(command.first, command.second) { outcome ->
            val result = outcome.getOrNull().fields()
            val ok = when {
                p == null -> outcome.isSuccess
                p.requestId != null -> result["delivered"] == true
                else -> result["prompt_id"] == p.promptId && result["status"] in setOf("resolved", "already_resolved")
            }
            if (p != null && inFlight.remove(p) && ok) {
                state.settled(p)
                sync(p.sessionId)
            }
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
