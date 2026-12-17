package io.github.djasdh.hermes_go.runtime

import android.content.Context
import org.json.JSONObject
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

    /**
     * Checks that [version] is a complete, activatable runtime version. Returns
     * null when it is safe to select, otherwise an explicit failure explaining
     * why the version must be rejected.
     */
    fun selectableVersionFailure(
        version: String,
        requiredCapabilities: Collection<String> = emptySet(),
    ): HermesRuntimeInstaller.Failure? {
        if (!isSafeVersion(version)) {
            return HermesRuntimeInstaller.Failure(
                "RUNTIME_VERSION_INVALID",
                "Invalid runtime version: $version",
            )
        }
        val directory = File(versions, version)
        if (!directory.isDirectory) {
            return HermesRuntimeInstaller.Failure(
                "RUNTIME_VERSION_NOT_INSTALLED",
                "Runtime version is not installed: $version",
            )
        }
        val manifestFile = File(directory, "manifest.json")
        if (!manifestFile.isFile) {
            return HermesRuntimeInstaller.Failure(
                "RUNTIME_MANIFEST_MISSING",
                "Runtime version $version is missing manifest.json",
            )
        }
        val manifestVersion: String
        val capabilities: Set<String>
        try {
            val json = JSONObject(manifestFile.readText(Charsets.UTF_8))
            val runtime = json.optString("runtime")
            if (json.optInt("protocolVersion") != HermesRuntimeManifest.SUPPORTED_PROTOCOL) {
                return HermesRuntimeInstaller.Failure(
                    "RUNTIME_PROTOCOL_INCOMPATIBLE",
                    "Runtime version $version requires a different Bridge protocol",
                )
            }
            if (runtime != "hermes-headless") {
                return HermesRuntimeInstaller.Failure(
                    "RUNTIME_MANIFEST_INCOMPATIBLE",
                    "Runtime version $version has unsupported runtime '$runtime'",
                )
            }
            val abi = json.optString("abi")
            if (abi != EXPECTED_ABI) {
                return HermesRuntimeInstaller.Failure(
                    "RUNTIME_ABI_MISMATCH",
                    "Runtime version $version targets ABI '$abi', expected '$EXPECTED_ABI'",
                )
            }
            val hostVersion = json.optString("hostVersion")
            val bridgeVersion = json.optString("bridgeVersion")
            if (hostVersion.isBlank() || bridgeVersion.isBlank() || hostVersion != bridgeVersion) {
                return HermesRuntimeInstaller.Failure(
                    "RUNTIME_HOST_INCOMPATIBLE",
                    "Runtime version $version has incompatible host metadata",
                )
            }
            manifestVersion = json.optString("runtimeVersion")
            val declared = json.optJSONArray("capabilities")
            capabilities = buildSet {
                if (declared != null) {
                    for (index in 0 until declared.length()) {
                        declared.optString(index).takeIf { it.isNotBlank() }?.let(::add)
                    }
                }
            }
        } catch (error: Exception) {
            if (error is HermesRuntimeInstaller.Failure) return error
            return HermesRuntimeInstaller.Failure(
                "RUNTIME_MANIFEST_INVALID",
                "Could not read manifest for runtime version $version: ${error.message ?: "invalid JSON"}",
            )
        }
        if (manifestVersion != version) {
            return HermesRuntimeInstaller.Failure(
                "RUNTIME_MANIFEST_MISMATCH",
                "Runtime manifest version '$manifestVersion' does not match directory '$version'",
            )
        }
        val missingCapability = requiredCapabilities.firstOrNull { it !in capabilities }
        if (missingCapability != null) {
            return HermesRuntimeInstaller.Failure(
                "RUNTIME_CAPABILITY_MISSING",
                "Runtime version $version is missing required capability '$missingCapability'",
            )
        }
        val rootfs = File(directory, "rootfs")
        if (!rootfs.isDirectory) {
            return HermesRuntimeInstaller.Failure(
                "RUNTIME_ROOTFS_INCOMPLETE",
                "Rootfs is missing from runtime version $version",
            )
        }
        val missing = REQUIRED_ROOTFS_FILES.firstOrNull { !File(rootfs, it).isFile }
        if (missing != null) {
            return HermesRuntimeInstaller.Failure(
                "RUNTIME_ROOTFS_INCOMPLETE",
                "Runtime version $version is incomplete: missing /$missing",
            )
        }
        val nodePresent = File(rootfs, GUEST_NODE.trimStart('/')).isFile ||
            File(rootfs, "usr/bin/node").isFile
        if (!nodePresent) {
            return HermesRuntimeInstaller.Failure(
                "RUNTIME_ROOTFS_INCOMPLETE",
                "Runtime version $version is incomplete: missing node binary",
            )
        }
        return null
    }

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
        private const val EXPECTED_ABI = "arm64-v8a"

        fun isSafeVersion(version: String): Boolean = VERSION_PATTERN.matcher(version).matches()

        const val GUEST_HOME = "/root"
        const val GUEST_HERMES_HOME = "/root/.hermes"
        const val GUEST_WORKSPACE = "/root/workspace"
        const val GUEST_BRIDGE = "/opt/hermes-go/bridge/bridge.cjs"
        const val GUEST_NODE = "/opt/hermes-go/bin/node"
        const val GUEST_HERMES = "/opt/hermes-go/bin/hermes"
        const val GUEST_PHONE = "/opt/hermes-go/phone"
        const val PHONE_ARCHIVE = "hermes-phone.zip"

        private val REQUIRED_ROOTFS_FILES = listOf(
            GUEST_BRIDGE.trimStart('/'),
            GUEST_HERMES.trimStart('/'),
            "opt/hermes-go/python/bin/python3.14",
        )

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
