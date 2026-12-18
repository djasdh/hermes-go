package io.github.djasdh.hermes_go.phone

import android.content.ContentValues
import android.graphics.Bitmap
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.provider.MediaStore
import android.test.AndroidTestCase
import java.io.File
import org.json.JSONObject

/** 仅在隔离模拟器运行：从真实 MediaStore 经手机入口连续调用，再删除原件。 */
@Suppress("DEPRECATION")
class PhoneObjectEndpointDeviceTest : AndroidTestCase() {
    fun testMediaRoundTrip() {
        if (android.os.Build.VERSION.SDK_INT < 29) return
        val resolver = context.contentResolver
        val filename = "po-${System.nanoTime()}.png"
        val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, filename)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }))
        val file = File(context.cacheDir, "po-test.json")
        val endpoint = HermesPhoneEndpoint(context, file)
        val control = PhoneControl.get(context)
        val enabled = control.isEnabled()
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { out ->
                val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(0xff336699.toInt())
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                bitmap.recycle()
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            endpoint.start()
            if (!enabled) assertTrue(control.setEnabled(true))
            val config = JSONObject(file.readText())
            LocalSocket().use { socket ->
                socket.connect(LocalSocketAddress(config.getString("abstract"), LocalSocketAddress.Namespace.ABSTRACT))
                socket.soTimeout = 15000
                val writer = socket.outputStream.bufferedWriter()
                val reader = socket.inputStream.bufferedReader()
                fun send(message: JSONObject) {
                    writer.write(message.toString())
                    writer.newLine()
                    writer.flush()
                }
                send(JSONObject().put("dshPhone", 1).put("token", config.getString("token")))
                var id = 0
                fun invoke(name: String, args: JSONObject): JSONObject {
                    id++
                    val caller = JSONObject("""{"v":1,"sessionId":"po","runId":"r","callId":"c$id","runLifecycle":1}""")
                    val params = JSONObject().put("name", name).put("arguments", args)
                        .put("_meta", JSONObject().put("dsh-go/phone-caller", caller))
                    send(JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", "tools/call").put("params", params))
                    val reply = JSONObject(reader.readLine())
                    assertFalse(reply.toString(), reply.has("error"))
                    val result = reply.getJSONObject("result")
                    assertFalse(result.toString(), result.getBoolean("isError"))
                    return JSONObject(result.getJSONArray("content").getJSONObject(0).getString("text"))
                }
                val page = invoke("media", JSONObject("""{"action":"list","types":["image"],"limit":50}"""))
                val items = page.getJSONArray("items")
                val photo = (0 until items.length()).map { items.getJSONObject(it) }.first {
                    it.optString("display_name") == filename
                }
                val ref = JSONObject(photo, arrayOf("kind", "ref", "version"))
                fun request(action: String) = JSONObject().put("action", action).put("resource", ref)
                assertEquals(photo.getString("ref"), invoke("media", request("get")).getString("ref"))
                assertTrue(invoke("resources", request("validate")).getBoolean("valid"))
                assertEquals(1, resolver.delete(uri, null, null))
                assertFalse(invoke("resources", request("validate")).getBoolean("valid"))
            }
        } finally {
            endpoint.close()
            if (!enabled) control.setEnabled(false)
            resolver.delete(uri, null, null)
        }
    }
}
