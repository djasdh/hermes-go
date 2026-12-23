package io.github.djasdh.hermes_go.runtime

import android.content.Context
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.json.JSONObject
import org.tukaani.xz.XZInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.security.DigestInputStream
import java.security.MessageDigest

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

    /** True when the active rootfs already matches the packaged archive digest. */
    fun isCurrent(): Boolean {
        if (!paths.installed) return false
        val manifest = packagedManifest() ?: return false
        return matchesInstalled(manifest)
    }

    private fun matchesInstalled(manifest: HermesRuntimeManifest): Boolean {
        val active = paths.activeVersion ?: return false
        return active == manifest.runtimeVersion && installedDigest() == manifest.archiveSha256 &&
            paths.selectableVersionFailure(active) == null
    }

    /**
     * 删除旧托管运行时版本、旧版 runtime/rootfs 以及残留临时目录。
     * 仅在当前按版本安装且已完整匹配 APK 内置清单时生效；不跟随符号链接，
     * 不触碰用户数据与陌生文件，清理失败只记录日志、不会抛出异常。
     */
    fun pruneObsoleteRuntimes() {
        try {
            pruneManagedDirectories()
        } catch (error: Exception) {
            cleanupLog("Hermes runtime cleanup skipped: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    private fun cleanupLog(message: String) {
        try {
            log(message)
        } catch (_: Exception) {
            // 清理日志失败也不能触发回滚。
        }
    }

    /** Returns true when this call installed a new rootfs, false when already current. */
    fun installIfNeeded(): Boolean {
        val manifest = try {
            openAsset(HermesRuntimeManifest.ASSET).use(HermesRuntimeManifest::parse)
        } catch (error: Exception) {
            throw Failure("RUNTIME_ASSET_MISSING", "The packaged Hermes runtime manifest is missing")
        }
        validateManifest(manifest)
        if (paths.installed && matchesInstalled(manifest)) {
            pruneObsoleteRuntimes()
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
        deleteTreeNoFollow(staging)
        deleteTreeNoFollow(backup)
        if (Files.exists(staging.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            Files.exists(backup.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) {
            throw Failure("RUNTIME_STAGING_UNSAFE", "Could not clear stale runtime staging directories")
        }
        if (!staging.mkdirs()) {
            throw Failure("RUNTIME_STAGING_UNSAFE", "Could not create the runtime staging directory")
        }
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
            pruneObsoleteRuntimes()
            cleanupLog("Hermes runtime $version installed at ${paths.versionRootfs(version).absolutePath}")
            return true
        } catch (error: Failure) {
            deleteTreeNoFollow(staging)
            if (committed) rollbackCommittedVersion(versionDirectory, backup) else restoreBackup(versionDirectory, backup)
            restoreActivation(previousVersion)
            throw error
        } catch (error: Exception) {
            deleteTreeNoFollow(staging)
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

    private fun pruneManagedDirectories() {
        val active = paths.activeVersion ?: return
        if (!isCurrent()) return
        if (listOf(paths.runtime, paths.versions, paths.versionDirectory(active), paths.versionRootfs(active))
                .any { !Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }) return
        paths.versions.listFiles().orEmpty().forEach { entry ->
            if (entry.name == active || !Files.isDirectory(entry.toPath(), LinkOption.NOFOLLOW_LINKS)) return@forEach
            if (!isOwnedTempEntry(entry.name) && !isOwnedVersionDirectory(entry, entry.name)) return@forEach
            // 先移到可识别的临时目录，防止中途退出后只剩半个 rootfs、没有清单可供重试。
            val obsolete = if (isOwnedTempEntry(entry.name)) entry else {
                val pending = File(paths.versions, ".${entry.name}.backup-${System.currentTimeMillis()}")
                if (!entry.renameTo(pending)) return@forEach
                pending
            }
            val result = if (deleteTreeNoFollow(obsolete)) "Removed" else "Could not remove"
            cleanupLog("$result obsolete Hermes runtime ${entry.name}")
        }
        paths.runtime.listFiles().orEmpty().forEach { entry ->
            if (!CURRENT_TEMP_PATTERN.matches(entry.name)) return@forEach
            val entryPath = entry.toPath()
            if (!Files.isRegularFile(entryPath, LinkOption.NOFOLLOW_LINKS)) return@forEach
            try {
                Files.deleteIfExists(entryPath)
            } catch (error: Exception) {
                cleanupLog("Could not remove stale runtime pointer temp ${entry.name}: ${error.message}")
            }
        }
        val legacyPath = paths.rootfs.toPath()
        if (!Files.isSymbolicLink(legacyPath) &&
            Files.isDirectory(legacyPath, LinkOption.NOFOLLOW_LINKS) &&
            isOwnedLegacyRootfs(paths.rootfs)
        ) {
            if (deleteTreeNoFollow(paths.rootfs)) {
                cleanupLog("Removed legacy Hermes runtime rootfs")
            } else {
                cleanupLog("Could not remove legacy Hermes runtime rootfs")
            }
        }
    }

    private fun isOwnedTempEntry(name: String): Boolean {
        val match = TEMP_ENTRY_PATTERN.matchEntire(name) ?: return false
        return HermesRuntimePaths.isSafeVersion(match.groupValues[1])
    }

    private fun isOwnedVersionDirectory(directory: File, name: String): Boolean {
        if (!HermesRuntimePaths.isSafeVersion(name)) return false
        val manifestPath = File(directory, "manifest.json").toPath()
        if (!Files.isRegularFile(manifestPath, LinkOption.NOFOLLOW_LINKS)) return false
        return try {
            val json = JSONObject(manifestPath.toFile().readText(Charsets.UTF_8))
            json.optString("runtime") == "hermes-headless" &&
                json.optString("runtimeVersion") == name &&
                json.optString("abi") == "arm64-v8a" &&
                json.optInt("protocolVersion") > 0
        } catch (_: Exception) {
            false
        }
    }

    private fun isOwnedLegacyRootfs(rootfs: File): Boolean {
        val markers = listOf(
            HermesRuntimePaths.GUEST_BRIDGE,
            HermesRuntimePaths.GUEST_HERMES,
            "opt/hermes-go/python/bin/python3.14",
        )
        val markersPresent = markers.all { marker ->
            val path = File(rootfs, marker.trimStart('/')).toPath()
            !Files.isSymbolicLink(path) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
        }
        if (!markersPresent) return false
        val node = File(rootfs, HermesRuntimePaths.GUEST_NODE.trimStart('/')).toPath()
        val systemNode = File(rootfs, "usr/bin/node").toPath()
        return (!Files.isSymbolicLink(node) && Files.isRegularFile(node, LinkOption.NOFOLLOW_LINKS)) ||
            (!Files.isSymbolicLink(systemNode) && Files.isRegularFile(systemNode, LinkOption.NOFOLLOW_LINKS))
    }

    /**
     * 递归删除 [root]，遍历时不跟随符号链接（链接本身仅作为条目删除）。
     * 不抛出异常，返回 [root] 是否已被彻底移除。
     */
    private fun deleteTreeNoFollow(root: File): Boolean {
        val rootPath = root.toPath()
        if (Files.notExists(rootPath, LinkOption.NOFOLLOW_LINKS)) return true
        if (!Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) return false
        return try {
            deleteDirectory(root)
            true
        } catch (error: Exception) {
            cleanupLog("Hermes cleanup failed: ${error.javaClass.simpleName} ${(error as? java.nio.file.FileSystemException)?.reason.orEmpty()}")
            false
        }
    }

    private fun deleteDirectory(directory: File) {
        // PRoot 留下的空挂载点权限为 000，无法遍历，但父目录允许直接删除它们。
        if (!directory.canRead() && directory.delete()) return
        if (!directory.canWrite()) directory.setWritable(true, true)
        val children = directory.listFiles() ?: throw IOException("无法读取待清理运行时目录")
        for (child in children) {
            if (Files.isDirectory(child.toPath(), LinkOption.NOFOLLOW_LINKS)) deleteDirectory(child)
            else Files.deleteIfExists(child.toPath())
        }
        Files.deleteIfExists(directory.toPath())
    }

    companion object {
        private const val MAX_ARCHIVE_BYTES = 512L * 1024L * 1024L
        private const val MAX_UNCOMPRESSED_BYTES = 2L * 1024L * 1024L * 1024L
        private val TEMP_ENTRY_PATTERN = Regex(
            "^\\.([A-Za-z0-9][A-Za-z0-9._-]{0,127})\\.(staging|backup)-\\d+$",
        )
        private val CURRENT_TEMP_PATTERN = Regex("^\\.current\\.\\d+\\.tmp$")
    }

    private fun rollbackCommittedVersion(versionDirectory: File, backup: File) {
        deleteTreeNoFollow(versionDirectory)
        if (backup.exists()) backup.renameTo(versionDirectory)
    }

    private fun restoreBackup(versionDirectory: File, backup: File) {
        if (!backup.exists()) return
        if (versionDirectory.exists()) deleteTreeNoFollow(versionDirectory)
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


