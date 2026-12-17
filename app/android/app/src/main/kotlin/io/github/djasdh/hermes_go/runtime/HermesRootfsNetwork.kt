package io.github.djasdh.hermes_go.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import java.io.File

/**
 * The PRoot rootfs carries an empty `/etc/resolv.conf`, so glibc inside the
 * guest cannot resolve names even when the phone itself has working DNS. That
 * surfaces as `Temporary failure in name resolution` from the model provider.
 *
 * Android owns DNS configuration and hands it out per-network, so mirror the
 * active network's resolvers into the rootfs before every start.
 */
class HermesRootfsNetwork(
    private val context: Context,
    private val paths: HermesRuntimePaths,
) {
    private val resolvConf: File get() = File(paths.selectedRootfs, "etc/resolv.conf")
    private val hosts: File get() = File(paths.selectedRootfs, "etc/hosts")

    /** Returns the resolvers written, or an empty list when the rootfs is missing. */
    fun ensureResolvers(): List<String> {
        if (!paths.selectedRootfs.isDirectory) return emptyList()
        val servers = activeResolvers()
        val content = buildString {
            servers.forEach { append("nameserver ").append(it).append('\n') }
            append("options timeout:2 attempts:2\n")
        }
        writeIfChanged(resolvConf, content)
        if (!hosts.isFile || hosts.length() == 0L) {
            writeIfChanged(
                hosts,
                "127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n",
            )
        }
        Log.i(TAG, "rootfs resolvers: ${servers.joinToString(", ")}")
        return servers
    }

    private fun activeResolvers(): List<String> {
        val fromNetwork = runCatching {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val properties = manager?.activeNetwork?.let(manager::getLinkProperties)
            properties?.dnsServers.orEmpty().mapNotNull { it.hostAddress }
        }.getOrElse { emptyList() }

        val usable = fromNetwork.filterNot { it.isBlank() }
        // IPv4 first: IPv6 resolvers inside PRoot are frequently unreachable
        // when the phone is behind a VPN, while IPv4 keeps working.
        val ordered = usable.sortedBy { if (it.contains(':')) 1 else 0 }
        return (ordered + FALLBACKS).distinct().take(MAX_SERVERS)
    }

    private fun writeIfChanged(target: File, content: String) {
        runCatching {
            target.parentFile?.mkdirs()
            if (target.isFile && target.readText() == content) return
            target.writeText(content)
        }.onFailure { Log.w(TAG, "cannot write ${target.name}: ${it.message}") }
    }

    private companion object {
        const val TAG = "HermesRuntime"
        const val MAX_SERVERS = 4
        val FALLBACKS = listOf("223.5.5.5", "119.29.29.29", "8.8.8.8")
    }
}
