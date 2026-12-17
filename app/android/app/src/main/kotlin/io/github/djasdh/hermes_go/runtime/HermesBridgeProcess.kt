package io.github.djasdh.hermes_go.runtime

import org.json.JSONObject
import java.io.File
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Owns one Node Bridge child process (`bridge.cjs` inside PRoot) and maps its
 * JSON Lines frames onto callbacks. Android lifecycle is owned by
 * [HermesRuntimeController]/[HermesRuntimeService], not by this class.
 */
class HermesBridgeProcess(
    private val paths: HermesRuntimePaths,
    private val commandBuilder: HermesCommandBuilder,
    private val listener: Listener,
) {
    interface Listener {
        fun onEvent(event: HermesBridgeFrame.Event)
        fun onLog(line: String, stream: String)
        fun onExit(code: Int, expected: Boolean)
    }

    class Failure(
        val code: String,
        message: String,
        val data: Any? = null,
    ) : Exception(message)

    @Volatile private var process: Process? = null
    @Volatile private var writer: BufferedWriter? = null
    @Volatile private var stopping = false
    private val pending = ConcurrentHashMap<String, (Result<Any?>) -> Unit>()
    private val nextId = AtomicLong()

    val alive: Boolean get() = process?.isAlive == true

    fun start() {
        check(!alive) { "bridge already started" }
        if (!paths.installed) throw Failure("RUNTIME_NOT_INSTALLED", "Hermes runtime is not installed")
        paths.ensure()
        File(paths.home, ".l2s").mkdirs()

        val command = commandBuilder.build(paths)
        val child = try {
            ProcessBuilder(command.argv)
                .directory(command.workingDirectory)
                .apply {
                    environment().clear()
                    environment().putAll(command.environment)
                }
                .start()
        } catch (error: Exception) {
            throw Failure("RUNTIME_START_FAILED", error.message ?: "Could not start the Hermes bridge")
        }

        synchronized(this) {
            process = child
            writer = BufferedWriter(OutputStreamWriter(child.outputStream, StandardCharsets.UTF_8))
        }

        thread(name = "hermes-bridge-stdout", isDaemon = true) {
            try {
                child.inputStream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                    lines.forEach { line -> handleLine(line) }
                }
            } catch (error: Exception) {
                if (!stopping) listener.onLog("bridge stdout closed: ${error.message}", "system")
            }
        }
        thread(name = "hermes-bridge-stderr", isDaemon = true) {
            try {
                child.errorStream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                    lines.forEach { line -> listener.onLog(line, "stderr") }
                }
            } catch (_: Exception) {
                // Process teardown closes the pipe.
            }
        }
        thread(name = "hermes-bridge-wait", isDaemon = true) {
            val code = try {
                child.waitFor()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                -1
            }
            val expected = stopping
            synchronized(this) {
                if (process === child) {
                    process = null
                    writer = null
                }
            }
            failPending("BRIDGE_EXITED", "Hermes bridge exited with code $code")
            listener.onExit(code, expected)
        }
        listener.onLog("started Hermes bridge", "system")
    }

    fun call(method: String, params: JSONObject?, callback: (Result<Any?>) -> Unit) {
        val target = process
        if (target == null || !target.isAlive) {
            callback(Result.failure(Failure("RUNTIME_NOT_RUNNING", "Hermes bridge is not running")))
            return
        }
        val id = "kotlin-${nextId.incrementAndGet()}"
        pending[id] = callback
        val line = HermesBridgeProtocol.encodeCall(id, method, params)
        try {
            synchronized(this) {
                val out = writer ?: throw Failure("RUNTIME_NOT_RUNNING", "Hermes bridge stdin is closed")
                out.write(line)
                out.newLine()
                out.flush()
            }
        } catch (error: Exception) {
            pending.remove(id)
            callback(Result.failure(Failure("BRIDGE_WRITE_FAILED", error.message ?: "Could not write to Hermes bridge")))
        }
    }

    fun stop() {
        stopping = true
        val child = synchronized(this) { process } ?: return
        runCatching {
            synchronized(this) {
                val out = writer ?: return@runCatching
                out.write("""{"type":"call","id":"kotlin-stop","method":"disconnect"}""")
                out.newLine()
                out.flush()
                out.close()
            }
        }
        if (!child.waitFor(4, TimeUnit.SECONDS)) {
            child.destroy()
            if (!child.waitFor(2, TimeUnit.SECONDS)) child.destroyForcibly()
        }
    }

    private fun handleLine(line: String) {
        val frame = HermesBridgeProtocol.parse(line) ?: return
        // SDP 含临时媒体凭据；字幕和通道消息同样只交给当前界面。
        if (frame !is HermesBridgeFrame.Event || !frame.name.startsWith("desktop.live.")) {
            listener.onLog(line, "stdout")
        }
        when (frame) {
            is HermesBridgeFrame.Result -> {
                pending.remove(frame.id)?.invoke(Result.success(frame.value))
            }
            is HermesBridgeFrame.Failure -> {
                val id = frame.id
                if (id == null) {
                    listener.onLog("bridge error: ${frame.code} ${frame.message}", "system")
                } else {
                    pending.remove(id)?.invoke(
                        Result.failure(Failure(frame.code, frame.message, frame.data)),
                    )
                }
            }
            is HermesBridgeFrame.Event -> listener.onEvent(frame)
        }
    }

    private fun failPending(code: String, message: String) {
        val ids = pending.keys.toList()
        for (id in ids) {
            pending.remove(id)?.invoke(Result.failure(Failure(code, message)))
        }
    }
}

