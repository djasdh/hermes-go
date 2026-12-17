package io.github.djasdh.hermes_go.runtime

import android.content.Context
import java.io.File
import java.util.regex.Pattern

/**
 * Persistent layout of the local Hermes runtime. The Android filesystem is the
 * host side; guest paths refer to the PRoot rootfs.
 *
 *   files/hermes/runtime/versions/<version>/rootfs/
 *                                  immutable versioned rootfs
 *   files/hermes/runtime/current    atomically activated version name
 *   files/hermes/runtime/rootfs/    legacy rootfs fallback for older installs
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

    val runtime: File get() = File(base, "runtime")
    val versions: File get() = File(runtime, "versions")
    val currentPointer: File get() = File(runtime, "current")

    /** The selected version, or null for a pre-versioned legacy install. */
    val activeVersion: String?
        get() = readVersion(currentPointer)

    /** Rootfs selected by the activation pointer, with legacy fallback. */
    val selectedRootfs: File
        get() = activeVersion?.let { versionRootfs(it) } ?: rootfs

    val installed: Boolean
        get() = File(selectedRootfs, GUEST_BRIDGE.trimStart('/')).isFile &&
            (File(selectedRootfs, GUEST_NODE.trimStart('/')).isFile ||
                File(selectedRootfs, "usr/bin/node").isFile) &&
            File(selectedRootfs, GUEST_HERMES.trimStart('/')).isFile &&
            File(selectedRootfs, "opt/hermes-go/python/bin/python3.14").isFile

    val guestNode: String
        get() = if (File(selectedRootfs, GUEST_NODE.trimStart('/')).isFile) GUEST_NODE else "/usr/bin/node"

    fun versionDirectory(version: String): File {
        require(isSafeVersion(version)) { "Unsafe runtime version: $version" }
        return File(versions, version)
    }

    fun versionRootfs(version: String): File = File(versionDirectory(version), "rootfs")

    fun versionManifest(version: String): File = File(versionDirectory(version), "manifest.json")

    /** Atomically selects an already-installed version. */
    fun activateVersion(version: String) {
        require(isSafeVersion(version)) { "Unsafe runtime version: $version" }
        val candidate = versionRootfs(version)
        check(candidate.isDirectory) { "Runtime version is not installed: $version" }
        runtime.mkdirs()
        val temporary = File(runtime, ".current.${Thread.currentThread().id}.tmp")
        temporary.writeText("$version\n", Charsets.UTF_8)
        try {
            try {
                java.nio.file.Files.move(
                    temporary.toPath(),
                    currentPointer.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                java.nio.file.Files.move(
                    temporary.toPath(),
                    currentPointer.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } finally {
            temporary.delete()
        }
    }

    fun deactivateVersion() {
        currentPointer.delete()
    }

    fun ensure() {
        listOf(
            base,
            runtime,
            versions,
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

    private fun readVersion(pointer: File): String? = try {
        pointer.readText(Charsets.UTF_8).trim().takeIf(::isSafeVersion)
    } catch (_: Exception) {
        null
    }

    companion object {
        private val VERSION_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")

        fun isSafeVersion(version: String): Boolean = VERSION_PATTERN.matcher(version).matches()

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
