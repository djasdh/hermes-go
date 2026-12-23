package io.github.djasdh.hermes_go.runtime

import java.net.URI

/**
 * Pure target validation for remote Hermes Webapp connections.
 *
 * Flutter computes [HermesConnectionConfig.connectUrl] from the user-entered
 * server [HermesConnectionConfig.url]. Android only accepts the canonical,
 * query-free WebSocket URL that belongs to that exact server; credentials and
 * embedded tokens never enter the stored target or Bridge command line.
 */
internal object HermesConnectionTarget {
    private data class Parsed(
        val scheme: String,
        val host: String,
        val port: Int,
        val path: String,
        val query: String?,
        val fragment: String?,
        val hasCredentials: Boolean,
    )

    /** Returns a safe user-facing error reason, or null when the pair is valid. */
    fun validate(url: String, connectUrl: String): String? {
        val rawUrl = url.trim()
        val rawConnect = connectUrl.trim()
        if (rawUrl.isEmpty()) return "Server URL is required"
        if (rawConnect.isEmpty()) return "Gateway connect URL is required"
        if (!isCleanInput(rawUrl)) return "Server URL contains credentials or unsupported characters"
        if (!isCleanInput(rawConnect)) return "Gateway connect URL contains credentials or unsupported characters"
        if (!rawConnect.contains("://")) return "Gateway connect URL must be an absolute ws:// or wss:// URL"

        val server = parse(rawUrl, allowHttp = true) ?: return "Server URL is invalid"
        if (server.hasCredentials || server.query != null || server.fragment != null) {
            return "Server URL must not contain credentials, a query or a fragment"
        }
        val gateway = parse(rawConnect, allowHttp = false) ?: return "Gateway connect URL must be a valid ws:// or wss:// URL"
        if (gateway.hasCredentials) return "Gateway connect URL must not contain credentials"
        if (gateway.query != null || gateway.fragment != null) {
            return "Gateway connect URL must not contain a query or fragment"
        }
        if (!gateway.path.endsWith("/api/ws")) return "Gateway connect URL must end with /api/ws"

        val expectedPath = expectedGatewayPath(server.path)
        if (gateway.scheme != server.scheme ||
            gateway.host != server.host ||
            gateway.port != server.port ||
            gateway.path != expectedPath
        ) {
            return "Gateway connect URL does not match the server URL"
        }
        return null
    }

    /** Same canonicalization as Flutter's resolveGatewayUrl, without any query. */
    fun deriveConnectUrl(url: String): String? {
        val raw = sanitizeLegacyUrl(url)
        if (raw.isEmpty() || !isCleanInput(raw)) return null
        val parsed = parse(raw, allowHttp = true) ?: return null
        if (parsed.hasCredentials || parsed.query != null || parsed.fragment != null) return null
        val host = hostForUrl(parsed.host)
        val port = if (parsed.port == defaultPort(parsed.scheme)) "" else ":${parsed.port}"
        return "${parsed.scheme}://$host$port${expectedGatewayPath(parsed.path)}"
    }

    /**
     * Removes historical credentials/token-bearing query strings from stored
     * URLs. The new format is always query-free, so dropping the whole query
     * is both simpler and safer than trying to preserve unknown parameters.
     */
    fun sanitizeLegacyUrl(raw: String): String {
        var text = raw.trim()
        if (text.isEmpty()) return ""
        val cut = text.indexOfAny(charArrayOf('?', '#'))
        if (cut >= 0) text = text.substring(0, cut)
        val schemeAt = text.indexOf("://")
        if (schemeAt >= 0) {
            val prefix = text.substring(0, schemeAt + 3)
            val rest = text.substring(schemeAt + 3)
            val slash = rest.indexOf('/')
            val authority = if (slash >= 0) rest.substring(0, slash) else rest
            val path = if (slash >= 0) rest.substring(slash) else ""
            val at = authority.lastIndexOf('@')
            val cleanAuthority = if (at >= 0) authority.substring(at + 1) else authority
            return prefix + cleanAuthority + path
        }
        val slash = text.indexOf('/')
        val authority = if (slash >= 0) text.substring(0, slash) else text
        val path = if (slash >= 0) text.substring(slash) else ""
        val at = authority.lastIndexOf('@')
        val cleanAuthority = if (at >= 0) authority.substring(at + 1) else authority
        return cleanAuthority + path
    }

    private fun expectedGatewayPath(path: String): String {
        // Flutter strips trailing slashes before appending /api/ws.
        val base = path.trimEnd('/')
        return if (base.endsWith("/api/ws")) base else "$base/api/ws"
    }

    private fun parse(raw: String, allowHttp: Boolean): Parsed? {
        val withScheme = if (raw.contains("://")) raw else "ws://$raw"
        val uri = try {
            URI(withScheme)
        } catch (_: Exception) {
            return null
        }
        val rawScheme = uri.scheme?.lowercase() ?: return null
        val scheme = when (rawScheme) {
            "ws", "http" -> "ws"
            "wss", "https" -> "wss"
            else -> return null
        }
        if (!allowHttp && rawScheme != "ws" && rawScheme != "wss") return null

        val rawAuthority = uri.rawAuthority ?: return null
        val hasCredentials = uri.rawUserInfo != null || rawAuthority.contains('@')
        val host = uri.host?.lowercase()
        if (host.isNullOrEmpty()) return null
        val rawPort = uri.port
        if (rawPort == 0 || rawPort > 65535) return null
        val port = if (rawPort > 0) rawPort else defaultPort(scheme)
        return Parsed(
            scheme = scheme,
            host = host,
            port = port,
            path = uri.rawPath ?: "",
            query = uri.rawQuery,
            fragment = uri.rawFragment,
            hasCredentials = hasCredentials,
        )
    }

    private fun defaultPort(scheme: String): Int = if (scheme == "wss") 443 else 80

    private fun hostForUrl(host: String): String =
        if (host.contains(':') && !host.startsWith("[")) "[$host]" else host

    /** Mirrors Flutter's resolver: whitespace, backslashes, queries, fragments and userinfo are refused. */
    private fun isCleanInput(raw: String): Boolean =
        raw.none { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f } &&
            raw.none { it == '\\' || it == '?' || it == '#' || it == '@' }
}
