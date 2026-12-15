package io.github.djasdh.hermes_go.phone.trace

import io.github.djasdh.hermes_go.phone.ConfirmRequest
import io.github.djasdh.hermes_go.phone.Decision
import io.github.djasdh.hermes_go.phone.HandoffCause
import io.github.djasdh.hermes_go.phone.HandoffResult
import io.github.djasdh.hermes_go.phone.HandoffTakeover
import io.github.djasdh.hermes_go.phone.PhoneTasks
import io.github.djasdh.hermes_go.phone.UserGate

/** Observes blocking native gates without changing any approval or handoff behavior. */
class PhoneTraceGate(private val trace: PhoneTrace, private val tasks: PhoneTasks, private val gate: UserGate) : UserGate by gate {
    override fun confirm(request: ConfirmRequest): Decision =
        trace.wait(tasks, "confirm", { it == Decision.DENY || it == Decision.TIMEOUT }) { gate.confirm(request) }

    override fun handoff(reason: String, timeoutMs: Long): HandoffResult =
        trace.wait(tasks, "handoff") { gate.handoff(reason, timeoutMs) }

    override fun handoff(reason: String, timeoutMs: Long, cause: HandoffCause?): HandoffResult =
        trace.wait(tasks, "handoff") { gate.handoff(reason, timeoutMs, cause) }

    override fun handoff(reason: String, timeoutMs: Long, cause: HandoffCause?, owner: PhoneTasks.Owner): HandoffResult =
        trace.wait(tasks, "handoff") { gate.handoff(reason, timeoutMs, cause, owner) }

    override fun handoff(reason: String, timeoutMs: Long, cause: HandoffCause?, owner: PhoneTasks.Owner, takeover: HandoffTakeover?): HandoffResult =
        trace.wait(tasks, "handoff") { gate.handoff(reason, timeoutMs, cause, owner, takeover) }
}
