package io.github.djasdh.hermes_go.phone

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.test.AndroidTestCase
import java.io.File
import org.json.JSONObject

/** 用真实的本机套接字、应用 UID 和 PhoneCore 检查鉴权、主开关、只读查询与结束围栏。 */
@Suppress("DEPRECATION")
class HermesPhoneEndpointDeviceTest : AndroidTestCase() {
    fun testLocalPhoneCall() {
        val config = File(context.cacheDir, "test-phone-endpoint.json")
        val endpoint = HermesPhoneEndpoint(context, config)
        val control = PhoneControl.get(context)
        val enabled = control.isEnabled()
        try {
            endpoint.start()
            val settings = JSONObject(config.readText())
            val address = LocalSocketAddress(settings.getString("abstract"), LocalSocketAddress.Namespace.ABSTRACT)
            LocalSocket().use { client ->
                client.connect(address)
                client.soTimeout = 15_000
                val writer = client.outputStream.bufferedWriter()
                val reader = client.inputStream.bufferedReader()
                fun send(line: String) {
                    writer.write(line)
                    writer.newLine()
                    writer.flush()
                }
                send(JSONObject().put("hermesPhone", 1).put("token", settings.getString("token")).toString())
                fun apps(id: Int): JSONObject {
                    val meta = """{"hermes-go/phone-caller":{"v":1,"sessionId":"test","runId":"r1","callId":"c$id","runLifecycle":1}}"""
                    send("""{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"apps","arguments":{"query":"com.android.settings"},"_meta":$meta}}""")
                    return JSONObject(reader.readLine()).getJSONObject("result")
                }
                if (!enabled) {
                    assertTrue(apps(1).getBoolean("isError"))
                    assertTrue(control.setEnabled(true))
                }
                val listing = apps(2)
                assertFalse(listing.toString(), listing.getBoolean("isError"))
                assertTrue(listing.getJSONArray("content").getJSONObject(0).getString("text").contains("com.android.settings"))
                send("""{"jsonrpc":"2.0","id":3,"method":"hermes-go/phone-run-end","params":{"v":1,"sessionId":"test","runId":"r1","completion":"completed"}}""")
                assertTrue(JSONObject(reader.readLine()).has("result"))
                assertTrue(apps(4).getBoolean("isError"))
            }
        } finally {
            endpoint.close()
            if (!enabled) control.setEnabled(false)
        }
        assertFalse(config.exists())
    }
}
