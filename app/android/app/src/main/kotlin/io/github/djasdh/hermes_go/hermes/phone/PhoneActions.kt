package io.github.djasdh.hermes_go.hermes.phone

import io.github.djasdh.hermes_go.phone.PhoneControl

/** 只操作展示时的任务；接管由任务自己的 PhoneCore 复核权限和屏幕归属。 */
internal class PhoneActions(private val control: PhoneControl) {
    fun execute(sessionId: String, taskId: Long, action: String, done: (Boolean) -> Unit) {
        if (sessionId.isBlank() || taskId <= 0L || control.taskSession(taskId) != sessionId) return done(false)
        val tasks = control.taskState(taskId) ?: return done(false)
        val state = tasks.snapshot()
        if (state.id != taskId || !state.active || state.stopped) return done(false)
        val owner = tasks.activeOwner(taskId) ?: return done(false)
        if (!control.taskOwnerCurrent(taskId, owner)) return done(false)
        when (action) {
            "pause" -> done(!state.paused && control.pauseTask(taskId, true))
            "resume" -> done(state.paused && control.pauseTask(taskId, false))
            "stop" -> done(control.stopShownTask("用户在通知中停止", taskId))
            "takeover" -> control.takeOverBackgroundTask(taskId) { done(it["state"] == "moved") }
            else -> done(false)
        }
    }

}
