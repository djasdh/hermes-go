package io.github.djasdh.hermes_go.phone

/** Test-only projection mirroring the former public tool wire shape. */
fun toolResult(out: ToolOutput): Map<String, Any?> {
    val content = ArrayList<Map<String, Any?>>()
    content += linkedMapOf("type" to "text", "text" to out.text)
    val image = out.image
    if (image != null && out.imageMime != null) {
        content += linkedMapOf(
            "type" to "image",
            "data" to java.util.Base64.getEncoder().encodeToString(image),
            "mimeType" to out.imageMime,
        )
    }
    return linkedMapOf("content" to content, "isError" to out.isError)
}

/** Test-only equivalent of the former MCP normal-reply commit path. */
fun encodedToolReply(commit: PhoneReplyCommit, name: String,
                     args: Map<String, Any?>, call: (String, Map<String, Any?>) -> ToolOutput): String {
    val out = call(name, args)
    val line = Json.write(linkedMapOf("result" to toolResult(out)))
    if (!out.isError && out.focusObservation?.bind(commit) == true) out.nativeReplyCommit = commit
    if (out.nativeReplyCommit === commit) commit.encoded()
    PhoneCallWork.encoded(commit, out, line)
    return line
}
