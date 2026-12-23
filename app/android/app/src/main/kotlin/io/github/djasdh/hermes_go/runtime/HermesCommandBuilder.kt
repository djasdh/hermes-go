package io.github.djasdh.hermes_go.runtime

import java.io.File

data class HermesProcessCommand(
    val argv: List<String>,
    val environment: Map<String, String>,
    val workingDirectory: File,
)

/**
 * Builds the PRoot invocation that runs the Node Bridge inside the Ubuntu
 * rootfs. Mirrors the launch template Hermes Go uses for its engine:
 *
 *   libproot.so ... --rootfs=<rootfs> --cwd=/root
 *     -b <files>/home:/root
 *     -b <cache>/hermes-proot:/tmp
 *     /usr/bin/env -i HOME=/root ... python3.14 hermes-phone.zip node bridge.cjs
 *
 * Native PRoot libraries are extracted from the APK into nativeLibraryDir
 * (`libproot.so`, `libproot-loader.so`, `libtalloc.so`, `libandroid-shmem.so`).
 */
class HermesCommandBuilder(
    private val nativeLibraryDir: String,
    private val sdkInt: Int,
) {
    fun build(paths: HermesRuntimePaths): HermesProcessCommand {
        val proot = File(nativeLibraryDir, "libproot.so")
        val loader = File(nativeLibraryDir, "libproot-loader.so")
        if (!proot.isFile) throw HermesBridgeProcess.Failure("RUNTIME_NOT_INSTALLED", "libproot.so is missing")
        if (!loader.isFile) throw HermesBridgeProcess.Failure("RUNTIME_NOT_INSTALLED", "libproot-loader.so is missing")
        if (!paths.selectedRootfs.isDirectory) {
            throw HermesBridgeProcess.Failure("RUNTIME_NOT_INSTALLED", "Hermes rootfs is not installed")
        }

        val support = paths.support
        val phoneArchive = "${HermesRuntimePaths.GUEST_PHONE}/${HermesRuntimePaths.PHONE_ARCHIVE}"
        val argv = mutableListOf(
            proot.absolutePath,
            "--kill-on-exit", "--link2symlink", "--sysvipc", "-L", "-0",
            "--rootfs=${paths.selectedRootfs.absolutePath}",
            "--cwd=${HermesRuntimePaths.GUEST_HOME}",
            "-b", "/dev",
            "-b", "/dev/urandom:/dev/random",
            "-b", "/proc",
            "-b", "/proc/self/fd:/dev/fd",
            "-b", "/proc/self/fd/0:/dev/stdin",
            "-b", "/proc/self/fd/1:/dev/stdout",
            "-b", "/proc/self/fd/2:/dev/stderr",
            "-b", "/sys",
            "-b", "/system",
        )
        if (sdkInt >= 29) argv += listOf("-b", "/apex")
        argv += listOf(
            "-b", "${File(support, "empty").absolutePath}:/sys/fs/selinux",
            "-b", "${File(support, "shm").absolutePath}:/dev/shm",
            "-b", "${paths.home.absolutePath}:${HermesRuntimePaths.GUEST_HOME}",
            "-b", "${paths.tmp.absolutePath}:/tmp",
            "-b", "${paths.phone.absolutePath}:${HermesRuntimePaths.GUEST_PHONE}",
            "/usr/bin/env", "-i",
            "HOME=${HermesRuntimePaths.GUEST_HOME}",
            "HERMES_HOME=${HermesRuntimePaths.GUEST_HERMES_HOME}",
            "PATH=/opt/hermes-go/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "TMPDIR=/tmp",
            "LANG=C.UTF-8",
            "TERM=xterm-256color",
            // 双栈域名在 IPv6 不可达时，默认 250ms 可能在 IPv4 握手完成前就放弃该地址。
            "NODE_OPTIONS=--dns-result-order=ipv4first --network-family-autoselection-attempt-timeout=2000",
            "HERMES_BIN=${HermesRuntimePaths.GUEST_HERMES}",
            "PYTHONPATH=/opt/hermes-go/pylib:/opt/hermes-go/hermes-agent:$phoneArchive",
            "/opt/hermes-go/python/bin/python3.14",
            phoneArchive,
            paths.guestNode,
            HermesRuntimePaths.GUEST_BRIDGE,
        )

        val environment = mapOf(
            "PROOT_LOADER" to loader.absolutePath,
            "PROOT_TMP_DIR" to paths.tmp.absolutePath,
            "PROOT_L2S_DIR" to File(paths.home, ".l2s").absolutePath,
            "LD_LIBRARY_PATH" to nativeLibraryDir,
            "HOME" to paths.home.absolutePath,
            "TMPDIR" to paths.tmp.absolutePath,
        )
        return HermesProcessCommand(argv, environment, paths.home)
    }
}
