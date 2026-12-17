package io.github.djasdh.hermes_go.runtime

import android.content.Context
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.json.JSONObject
import org.tukaani.xz.XZInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Paths
import java.security.MessageDigest
import java.security.DigestInputStream

/**
 * Installs the packaged PRoot rootfs on first start. The archive is an XZ tar of
 * the guest filesystem produced by runtime/hermes/build_runtime.py; extraction
 * is staged and only committed after the bridge/Node files are present.
 */
class HermesRuntimeInstaller(
    private val openAsset: (String) -> InputStream,
    private val paths: HermesRuntimePaths,
    private val log: (String) -> Unit = {},
    private val progress: (Long, Long) -> Unit = { _, _ -> },
) {
    constructor(
        context: Context,
        paths: HermesRuntimePaths,
        log: (String) -> Unit = {},
        progress: (Long, Long) -> Unit = { _, _ -> },
    ) : this({ context.assets.open(it) }, paths, log, progress)

    class Failure(val code: String, message: String) : Exception(message)

    private fun packagedManifest(): HermesRuntimeManifest? = try {
        openAsset(HermesRuntimeManifest.ASSET).use(HermesRuntimeManifest::parse)
    } catch (_: Exception) {
        null
    }

    /** True when the selected rootfs already matches the packaged archive digest. */
    fun isCurrent(): Boolean {
        if (!paths.installed) return false
        val manifest = packagedManifest() ?: return false
        return installedDigest() == manifest.archiveSha256 && activeVersionComplete(manifest.capabilities)
    }

    /**
     * 用户手工选择的版本可以比 APK 旧，但必须具备本次宿主声明的全部能力；
     * 否则启动时改用内置版本，避免新界面调用旧 Bridge 不存在的接口。
     */
    fun selectedRuntimeCompatible(): Boolean {
        val manifest = packagedManifest() ?: return false
        val active = paths.activeVersion ?: return isCurrent()
        return paths.selectableVersionFailure(active, manifest.capabilities) == null
    }

    /** 主机要求运行时具备的能力（来自 APK 内置 manifest）。 */
    fun requiredCapabilities(): List<String> = packagedManifest()?.capabilities ?: emptyList()

    private fun activeVersionComplete(requiredCapabilities: Collection<String> = emptySet()): Boolean {
        val active = paths.activeVersion ?: return true
        return paths.selectableVersionFailure(active, requiredCapabilities) == null
    }

    /** Returns true when this call installed a new rootfs, false when already current. */
    fun installIfNeeded(): Boolean {
        val manifest = try {
            openAsset(HermesRuntimeManifest.ASSET).use(HermesRuntimeManifest::parse)
        } catch (error: Exception) {
            throw Failure("RUNTIME_ASSET_MISSING", "The packaged Hermes runtime manifest is missing")
        }
        validateManifest(manifest)
        if (paths.installed && installedDigest() == manifest.archiveSha256 &&
            activeVersionComplete(manifest.capabilities)
        ) {
            return false
        }
        log("installing Hermes runtime ${manifest.runtimeVersion} (${manifest.archiveBytes / 1024 / 1024} MiB)")
        val version = manifest.runtimeVersion
        if (!HermesRuntimePaths.isSafeVersion(version)) {
            throw Failure("RUNTIME_MANIFEST_INVALID", "Runtime version contains unsafe characters: $version")
        }
        val versionDirectory = paths.versionDirectory(version)
        val staging = File(paths.versions, ".${version}.staging-${Thread.currentThread().id}")
        val stagedRootfs = File(staging, "rootfs")
        val backup = File(paths.versions, ".${version}.backup-${Thread.currentThread().id}")
        val previousVersion = paths.activeVersion
        staging.deleteRecursively()
        backup.deleteRecursively()
        staging.mkdirs()
        var committed = false
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            openAsset("runtime/${manifest.archive}").use { source ->
                val raw = DigestInputStream(source, digest)
                val counted = CountingInputStream(raw)
                XZInputStream(counted).use { xz ->
                    val tar = TarArchiveInputStream(xz)
                    extract(tar, stagedRootfs, manifest.archiveBytes, counted, progress)
                    // TarArchiveInputStream stops after the tar EOF blocks without asking
                    // the XZ layer to consume its index/footer. Drain the decompressed
                    // stream to EOF so the compressed byte count and digest cover the
                    // complete archive.
                    val drain = ByteArray(64 * 1024)
                    while (xz.read(drain) != -1) {
                        // Drained bytes are not part of the tar payload.
                    }
                }
                if (counted.bytesRead != manifest.archiveBytes) {
                    throw Failure(
                        "RUNTIME_ARCHIVE_SIZE_MISMATCH",
                        "Runtime archive size mismatch (wanted ${manifest.archiveBytes}, got ${counted.bytesRead})",
                    )
                }
            }
            val actualDigest = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actualDigest.equals(manifest.archiveSha256, ignoreCase = true)) {
                throw Failure(
                    "RUNTIME_ARCHIVE_DIGEST_MISMATCH",
                    "Runtime archive checksum mismatch (wanted ${manifest.archiveSha256}, got $actualDigest)",
                )
            }
            if (!File(stagedRootfs, HermesRuntimePaths.GUEST_BRIDGE.trimStart('/')).isFile) {
                throw Failure("RUNTIME_EXTRACT_INCOMPLETE", "Hermes bridge is missing from the extracted runtime")
            }
            if (!File(stagedRootfs, HermesRuntimePaths.GUEST_NODE.trimStart('/')).isFile &&
                !File(stagedRootfs, "usr/bin/node").isFile
            ) {
                throw Failure("RUNTIME_EXTRACT_INCOMPLETE", "Node.js is missing from the extracted runtime")
            }
            if (!File(stagedRootfs, HermesRuntimePaths.GUEST_HERMES.trimStart('/')).isFile ||
                !File(stagedRootfs, "opt/hermes-go/python/bin/python3.14").isFile
            ) {
                throw Failure("RUNTIME_EXTRACT_INCOMPLETE", "Hermes runtime dependencies are missing from the extracted runtime")
            }
            val manifestFile = File(staging, "manifest.json")
            writeManifest(manifestFile, manifest)
            // Preserve an existing active version until the replacement has
            // been committed. If activation fails, the old directory and
            // pointer can be restored as a working rollback target.
            if (versionDirectory.exists() && !versionDirectory.renameTo(backup)) {
                throw Failure("RUNTIME_COMMIT_FAILED", "Could not stage the previous runtime version")
            }
            versionDirectory.parentFile?.mkdirs()
            if (!staging.renameTo(versionDirectory)) {
                if (backup.exists()) backup.renameTo(versionDirectory)
                throw Failure("RUNTIME_COMMIT_FAILED", "Could not move the extracted runtime into place")
            }
            committed = true
            // The old pointer remains active until the complete version has
            // been extracted, checked and committed. A failed activation can
            // therefore keep the previous working runtime. If this is the
            // first version, activation is the first pointer write.
            try {
                paths.activateVersion(version)
            } catch (error: Exception) {
                rollbackCommittedVersion(versionDirectory, backup)
                committed = false
                throw Failure("RUNTIME_ACTIVATION_FAILED", error.message ?: "Could not activate Hermes runtime")
            }
            writeInstalledDigest(manifest)
            backup.deleteRecursively()
            log("Hermes runtime $version installed at ${paths.versionRootfs(version).absolutePath}")
            return true
        } catch (error: Failure) {
            staging.deleteRecursively()
            if (committed) rollbackCommittedVersion(versionDirectory, backup) else restoreBackup(versionDirectory, backup)
            restoreActivation(previousVersion)
            throw error
        } catch (error: Exception) {
            staging.deleteRecursively()
            if (committed) rollbackCommittedVersion(versionDirectory, backup) else restoreBackup(versionDirectory, backup)
            restoreActivation(previousVersion)
            throw Failure("RUNTIME_INSTALL_FAILED", error.message ?: "Could not install the Hermes runtime")
        }
    }

    private fun extract(
        tar: TarArchiveInputStream,
        root: File,
        totalBytes: Long,
        counter: CountingInputStream,
        progress: (Long, Long) -> Unit,
    ) {
        val rootPath = root.canonicalFile
        val rootPrefix = rootPath.path + File.separator
        var lastReport = 0L
        while (true) {
            val entry: TarArchiveEntry = tar.nextEntry ?: break
            val name = entry.name.removePrefix("./").trimStart('/')
            if (name.isEmpty() || name == ".") continue
            val target = File(root, name)
            if (!target.canonicalPath.startsWith(rootPrefix)) {
                throw Failure("RUNTIME_ARCHIVE_UNSAFE", "Runtime archive contains an unsafe path: $name")
            }
            when {
                entry.isDirectory -> target.mkdirs()
                entry.isSymbolicLink -> {
                    target.parentFile?.mkdirs()
                    Files.deleteIfExists(target.toPath())
                    Files.createSymbolicLink(target.toPath(), Paths.get(entry.linkName))
                }
                entry.isLink -> {
                    target.parentFile?.mkdirs()
                    Files.deleteIfExists(target.toPath())
                    val link = File(root, entry.linkName.removePrefix("./").trimStart('/'))
                    if (!link.canonicalPath.startsWith(rootPrefix)) {
                        throw Failure(
                            "RUNTIME_ARCHIVE_UNSAFE",
                            "Runtime archive contains an unsafe hard-link target: ${entry.linkName}",
                        )
                    }
                    try {
                        Files.createLink(target.toPath(), link.toPath())
                    } catch (_: Exception) {
                        link.copyTo(target, overwrite = true)
                    }
                }
                else -> {
                    target.parentFile?.mkdirs()
                    FileOutputStream(target).use { output -> tar.copyTo(output) }
                    if (entry.mode and 0x49 != 0) target.setExecutable(true, false)
                }
            }
            val read = counter.bytesRead
            if (read - lastReport >= 2 * 1024 * 1024) {
                lastReport = read
                progress(read.coerceAtMost(totalBytes), totalBytes)
            }
        }
        progress(totalBytes, totalBytes)
    }

    private fun digestFile(): File = File(paths.base, "runtime/version.json")

    private fun installedManifestFile(): File = paths.activeVersion?.let { paths.versionManifest(it) } ?: digestFile()

    private fun installedDigest(): String? = try {
        val json = JSONObject(installedManifestFile().readText(Charsets.UTF_8))
        json.optString("archiveSha256").takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }

    private fun writeInstalledDigest(manifest: HermesRuntimeManifest) {
        digestFile().parentFile?.mkdirs()
        digestFile().writeText(
            JSONObject()
                .put("runtimeVersion", manifest.runtimeVersion)
                .put("archiveSha256", manifest.archiveSha256)
                .put("installedAt", System.currentTimeMillis())
                .toString(2),
            Charsets.UTF_8,
        )
    }

    private fun writeManifest(file: File, manifest: HermesRuntimeManifest) {
        file.parentFile?.mkdirs()
        val capabilities = org.json.JSONArray()
        manifest.capabilities.forEach(capabilities::put)
        file.writeText(
            JSONObject()
                .put("schema", 1)
                .put("runtime", manifest.runtime)
                .put("protocolVersion", manifest.protocolVersion)
                .put("hostVersion", manifest.hostVersion)
                .put("runtimeVersion", manifest.runtimeVersion)
                .put("abi", manifest.abi)
                .put("archive", manifest.archive)
                .put("archiveBytes", manifest.archiveBytes)
                .put("archiveSha256", manifest.archiveSha256)
                .put("uncompressedBytes", manifest.uncompressedBytes)
                .put("hermesVersion", manifest.hermesVersion)
                .put("hermesCommit", manifest.hermesCommit)
                .put("sharedCommit", manifest.sharedCommit)
                .put("desktopCommit", manifest.desktopCommit)
                .put("nodeVersion", manifest.nodeVersion)
                .put("nodeMinimumMajor", manifest.nodeMinimumMajor)
                .put("pythonVersion", manifest.pythonVersion)
                .put("bridgeVersion", manifest.bridgeVersion)
                .put("capabilities", capabilities)
                .toString(2),
            Charsets.UTF_8,
        )
    }

    private fun validateManifest(manifest: HermesRuntimeManifest) {
        if (manifest.protocolVersion != HermesRuntimeManifest.SUPPORTED_PROTOCOL) {
            throw Failure("RUNTIME_PROTOCOL_INCOMPATIBLE", "Unsupported Bridge protocol: ${manifest.protocolVersion}")
        }
        if (manifest.runtime != "hermes-headless") {
            throw Failure("RUNTIME_MANIFEST_INVALID", "Unsupported Hermes runtime: ${manifest.runtime}")
        }
        if (manifest.hostVersion.isBlank() || manifest.bridgeVersion.isBlank() ||
            manifest.hostVersion != manifest.bridgeVersion
        ) {
            throw Failure("RUNTIME_MANIFEST_INVALID", "Headless host and bridge versions do not match")
        }
        if (manifest.abi != "arm64-v8a") {
            throw Failure("RUNTIME_ABI_MISMATCH", "Unsupported Hermes runtime ABI: ${manifest.abi}")
        }
        if (!HermesRuntimePaths.isSafeVersion(manifest.runtimeVersion)) {
            throw Failure("RUNTIME_MANIFEST_INVALID", "Runtime version contains unsafe characters: ${manifest.runtimeVersion}")
        }
        if (!Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\.tar\\.xz").matches(manifest.archive)) {
            throw Failure("RUNTIME_MANIFEST_INVALID", "Runtime archive name is unsafe: ${manifest.archive}")
        }
        if (manifest.archiveBytes <= 0 || manifest.archiveBytes > MAX_ARCHIVE_BYTES) {
            throw Failure("RUNTIME_MANIFEST_INVALID", "Runtime archive size is outside the allowed range")
        }
        if (manifest.uncompressedBytes <= 0 || manifest.uncompressedBytes > MAX_UNCOMPRESSED_BYTES) {
            throw Failure("RUNTIME_MANIFEST_INVALID", "Runtime uncompressed size is outside the allowed range")
        }
        if (!Regex("[0-9a-fA-F]{64}").matches(manifest.archiveSha256)) {
            throw Failure("RUNTIME_MANIFEST_INVALID", "Runtime archiveSha256 is invalid")
        }
        if (manifest.nodeMinimumMajor <= 0) {
            throw Failure("RUNTIME_MANIFEST_INVALID", "Runtime Node minimum major is invalid")
        }
    }

    companion object {
        private const val MAX_ARCHIVE_BYTES = 512L * 1024L * 1024L
        private const val MAX_UNCOMPRESSED_BYTES = 2L * 1024L * 1024L * 1024L
    }

    private fun rollbackCommittedVersion(versionDirectory: File, backup: File) {
        versionDirectory.deleteRecursively()
        if (backup.exists()) backup.renameTo(versionDirectory)
    }

    private fun restoreBackup(versionDirectory: File, backup: File) {
        if (!backup.exists()) return
        if (versionDirectory.exists()) versionDirectory.deleteRecursively()
        backup.renameTo(versionDirectory)
    }

    private fun restoreActivation(previousVersion: String?) {
        if (previousVersion == null) paths.deactivateVersion()
        else runCatching { paths.activateVersion(previousVersion) }
    }
}

private class CountingInputStream(stream: InputStream) : FilterInputStream(stream) {
    var bytesRead: Long = 0
        private set

    override fun read(): Int {
        val value = super.read()
        if (value != -1) bytesRead += 1
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = super.read(buffer, offset, length)
        if (count > 0) bytesRead += count
        return count
    }

    override fun skip(count: Long): Long {
        val skipped = super.skip(count)
        if (skipped > 0) bytesRead += skipped
        return skipped
    }
}


