package io.github.djasdh.hermes_go.phone

import io.github.djasdh.hermes_go.phone.runtime.PhonePlanResult

/** What a tool call returns: one text block, optionally an image, and an error flag. */
class ToolOutput(
    val text: String,
    val isError: Boolean = false,
    val image: ByteArray? = null,
    val imageMime: String? = null,
) {
    // Associated by the native producer with this call only.
    internal var nativeReplyCommit: PhoneReplyCommit? = null
    internal var focusObservation: FocusObservation? = null
    /** Detailed local execution evidence. */
    internal var nativePlanResult: PhonePlanResult? = null
    /** The singleton write or launch was accepted before a sensitive stop; this does not confirm its effect or the foreground target. */
    internal var sensitiveWriteAcknowledged: Boolean = false
    /** Input acknowledgement for an incomplete final page, bound to the original route. */
    internal var partialInputAcknowledgedOn: PhoneScreen? = null
    internal var nativeInterjections: List<String> = emptyList()
    internal var openedPackage: String? = null
}

/** Host attribution, separate from tool arguments. It is not an approval or a task lease. */
data class PhoneCaller(val sessionId: String, val runId: String, val callId: String, val runLifecycle: Int = 0) {
    companion object {
        const val META_KEY = "hermes-go/phone-caller"

        fun identifier(value: Any?): String? = (value as? String)?.takeIf {
            it.length in 1..256 && it.none { c -> c < ' ' || c == '\u007f' }
        }

        fun parse(value: Any?): PhoneCaller? {
            val m = value as? Map<*, *> ?: return null
            if (m["v"] != 1L) return null
            val lifecycle = if (m.containsKey("runLifecycle")) m["runLifecycle"] else 0L
            if (lifecycle != 0L && lifecycle != 1L) return null
            return PhoneCaller(identifier(m["sessionId"]) ?: return null, identifier(m["runId"]) ?: return null,
                identifier(m["callId"]) ?: return null, (lifecycle as Long).toInt())
        }
    }
}
