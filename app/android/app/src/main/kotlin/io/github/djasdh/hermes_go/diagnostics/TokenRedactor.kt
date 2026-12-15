package io.github.djasdh.hermes_go.diagnostics

internal object TokenRedactor {
    // Singular token names are credentials except explicit counts and pagination cursors.
    internal const val TOKEN_NAME =
        "(?!(?:[A-Za-z0-9_.-]*[_.-])?" +
        "(?:(?:max|min|prompt|completion|input|output|next|prev|previous|continuation|page|cursor|total)[_-]?)+" +
        "token(?![A-Za-z0-9_.-]))[A-Za-z0-9_.-]*token"
    private val TOKEN = Regex("(?<![A-Za-z0-9_.-])($TOKEN_NAME)=[A-Za-z0-9._~%:+/=-]+", RegexOption.IGNORE_CASE)
    fun redact(line: String): String = TOKEN.replace(line) { "${it.groupValues[1]}=•••" }
}
