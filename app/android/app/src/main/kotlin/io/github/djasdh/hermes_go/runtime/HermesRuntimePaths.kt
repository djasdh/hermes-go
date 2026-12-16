package io.github.djasdh.hermes_go.runtime

import android.content.Context
import java.io.File

/**
 * Persistent layout of the local Hermes runtime. The Android filesystem is the
 * host side; guest paths refer to the PRoot rootfs.
 *
 *   files/hermes/runtime/rootfs/   Ubuntu rootfs with Node + Hermes + bridge.cjs
 *   files/hermes/home/             -> /root (HERMES_HOME=/root/.hermes)
 *   files/hermes/support/          PRoot bind helpers (empty, shm)
 *   files/hermes/logs/             bridge/runtime diagnostics
 */
data class HermesRuntimePaths(
    val base: File,
    val rootfs: File,
    val home: File,
    val support: File,
    val tmp: File,
    val logs: File,
) {
    val bridgeLog: File get() = File(logs, "bridge.log")
    val runtimeLog: File get() = File(logs, "runtime.log")
    val phone: File get() = File(support, "phone")

    val installed: Boolean
        get() = File(rootfs, GUEST_BRIDGE.trimStart('/')).isFile &&
            (File(rootfs, GUEST_NODE.trimStart('/')).isFile ||
                File(rootfs, "usr/bin/node").isFile) &&
            File(rootfs, GUEST_HERMES.trimStart('/')).isFile &&
            File(rootfs, "opt/hermes-go/python/bin/python3.14").isFile

    val guestNode: String
        get() = if (File(rootfs, GUEST_NODE.trimStart('/')).isFile) GUEST_NODE else "/usr/bin/node"

    fun ensure() {
        listOf(
            base,
            rootfs,
            home,
            File(home, ".hermes"),
            File(home, "workspace"),
            support,
            phone,
            File(support, "empty"),
            File(support, "shm"),
            tmp,
            logs,
        ).forEach { it.mkdirs() }
    }

    companion object {
        const val GUEST_HOME = "/root"
        const val GUEST_HERMES_HOME = "/root/.hermes"
        const val GUEST_WORKSPACE = "/root/workspace"
        const val GUEST_BRIDGE = "/opt/hermes-go/bridge/bridge.cjs"
        const val GUEST_NODE = "/opt/hermes-go/bin/node"
        const val GUEST_HERMES = "/opt/hermes-go/bin/hermes"
        const val GUEST_PHONE = "/opt/hermes-go/phone"
        const val PHONE_ARCHIVE = "hermes-phone.zip"

        fun of(context: Context): HermesRuntimePaths {
            val base = File(context.filesDir, "hermes")
            return HermesRuntimePaths(
                base = base,
                rootfs = File(base, "runtime/rootfs"),
                home = File(base, "home"),
                support = File(base, "support"),
                tmp = File(context.cacheDir, "hermes-proot"),
                logs = File(base, "logs"),
            )
        }
    }
}
