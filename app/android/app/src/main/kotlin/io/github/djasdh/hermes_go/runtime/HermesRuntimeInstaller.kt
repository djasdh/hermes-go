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

    /** True when the installed rootfs already matches the packaged archive digest. */
    fun isCurrent(): Boolean {
        if (!paths.installed) return false
        val manifest = try {
            openAsset(HermesRuntimeManifest.ASSET).use(HermesRuntimeManifest::parse)
        } catch (_: Exception) {
            return false
        }
        return installedDigest() == manifest.archiveSha256
    }

    /** Returns true when this call installed a new rootfs, false when already current. */
    fun installIfNeeded(): Boolean {
        val manifest = try {
            openAsset(HermesRuntimeManifest.ASSET).use(HermesRuntimeManifest::parse)
        } catch (error: Exception) {
            throw Failure("RUNTIME_ASSET_MISSING", "The packaged Hermes runtime manifest is missing")
        }
        if (paths.installed && installedDigest() == manifest.archiveSha256) return false
        log("installing Hermes runtime ${manifest.runtimeVersion} (${manifest.archiveBytes / 1024 / 1024} MiB)")
        val staging = File(paths.base, "runtime/rootfs.staging")
        staging.deleteRecursively()
        staging.mkdirs()
        try {
            openAsset("runtime/${manifest.archive}").use { raw ->
                val counted = CountingInputStream(raw)
                XZInputStream(counted).use { xz ->
                    TarArchiveInputStream(xz).use { tar ->
                        extract(tar, staging, manifest.archiveBytes, counted, progress)
                    }
                }
            }
            if (!File(staging, HermesRuntimePaths.GUEST_BRIDGE.trimStart('/')).isFile) {
                throw Failure("RUNTIME_EXTRACT_INCOMPLETE", "Hermes bridge is missing from the extracted runtime")
            }
            if (!File(staging, HermesRuntimePaths.GUEST_NODE.trimStart('/')).isFile &&
                !File(staging, "usr/bin/node").isFile
            ) {
                throw Failure("RUNTIME_EXTRACT_INCOMPLETE", "Node.js is missing from the extracted runtime")
            }
            val rootfs = paths.rootfs
            if (rootfs.exists()) rootfs.deleteRecursively()
            rootfs.parentFile?.mkdirs()
            if (!staging.renameTo(rootfs)) {
                throw Failure("RUNTIME_COMMIT_FAILED", "Could not move the extracted runtime into place")
            }
            writeInstalledDigest(manifest)
            log("Hermes runtime installed at ${rootfs.absolutePath}")
            return true
        } catch (error: Failure) {
            staging.deleteRecursively()
            throw error
        } catch (error: Exception) {
            staging.deleteRecursively()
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

    private fun installedDigest(): String? = try {
        val json = JSONObject(digestFile().readText(Charsets.UTF_8))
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


