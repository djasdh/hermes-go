package io.github.djasdh.hermes_go.phone

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Process
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/** 每次 PRoot 启动拥有独立的抽象 Unix 套接字。只有同 UID、持有本代令牌的客户端可调用。 */
class HermesPhoneEndpoint(context: Context, private val configFile: File) : AutoCloseable {
    private val host = PhoneControl.get(context).phoneCallHost
    private var active: Launch? = null

    @Synchronized fun start() {
        if (active != null) return
        val launch = Launch()
        try {
            launch.start()
            active = launch
        } catch (error: Exception) {
            launch.close()
            throw error
        }
    }

    @Synchronized override fun close() {
        val launch = active ?: return
        active = null
        launch.close()
    }

    private inner class Launch : PhoneCallHost by host {
        private val name = "hermes-go.phone.${UUID.randomUUID()}"
        private val token = UUID.randomUUID().toString()
        private val server = LocalServerSocket(name)
        private val connections = mutableSetOf<LocalSocket>()
        private val pool = Executors.newFixedThreadPool(PhoneBridgeProtocol.MAX_CONNECTIONS) { body ->
            Thread(body, "hermes-phone-conn").apply { isDaemon = true }
        }
        private val listener = Thread(::acceptLoop, "hermes-phone-accept").apply { isDaemon = true }
        @Volatile private var closed = false
        private var launched = false

        fun start() {
            PhoneBridgeConfig.writeAtomic(configFile, name, token)
            host.beginLaunch()
            launched = true
            listener.start()
        }

        // 准入与退休互斥，端点锁不跨越设备执行或用户确认。
        @Synchronized override fun admit(caller: PhoneCaller): PhoneCallAdmission {
            check(!closed)
            return host.admit(caller)
        }

        @Synchronized override fun endRun(sessionId: String, runId: String, completion: String): String? {
            check(!closed)
            return host.endRun(sessionId, runId, completion)
        }

        fun close() {
            val clients = synchronized(this) {
                closed = true
                connections.toList()
            }
            runCatching { Os.shutdown(server.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { server.close() }
            clients.forEach { disconnect(it) }
            pool.shutdownNow()
            PhoneBridgeConfig.deleteIfOwned(configFile, name, token)
            if (launched) host.endLaunch()
            runCatching { listener.join(2_000) }
            runCatching { pool.awaitTermination(3, TimeUnit.SECONDS) }
        }

        private fun acceptLoop() {
            while (!closed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: return
                val uid = runCatching { socket.peerCredentials.uid }.getOrNull()
                val accepted = synchronized(this) {
                    !closed && uid == Process.myUid() && connections.size < PhoneBridgeProtocol.MAX_CONNECTIONS &&
                        connections.add(socket)
                }
                if (!accepted) {
                    disconnect(socket)
                    continue
                }
                try {
                    pool.execute {
                        try {
                            PhoneBridgeConnection(LocalBridgeChannel(socket), token, this).serve()
                        } finally {
                            synchronized(this) { connections.remove(socket) }
                            runCatching { socket.close() }
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    disconnect(socket)
                    return
                }
            }
        }
    }

    private class LocalBridgeChannel(private val socket: LocalSocket) : PhoneBridgeChannel {
        private val reader = PhoneBridgeLineReader(socket.inputStream)

        override fun readLine(maxBytes: Int, timeoutMs: Int): String? =
            reader.readLine(maxBytes, timeoutMs) { ms -> socket.soTimeout = ms }

        override fun writeLine(line: String) = socket.outputStream.write((line + "\n").toByteArray())
        override fun close() = disconnect(socket)
    }

    private companion object {
        fun disconnect(socket: LocalSocket) {
            runCatching { socket.shutdownInput() }
            runCatching { socket.shutdownOutput() }
            runCatching { socket.close() }
        }
    }
}
