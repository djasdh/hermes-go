package io.github.djasdh.hermes_go.phone

import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import io.github.djasdh.hermes_go.offline.actions.PhoneActions
import io.github.djasdh.hermes_go.offline.actions.PhoneActionException
import io.github.djasdh.hermes_go.offline.actions.MediaActions
import io.github.djasdh.hermes_go.offline.vectors.VectorRecord
import io.github.djasdh.hermes_go.offline.vectors.VectorStore
import android.graphics.Bitmap
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.provider.MediaStore
import android.test.AndroidTestCase
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** 仅在隔离模拟器运行：从真实 MediaStore 经手机入口连续调用，再删除原件。 */
@Suppress("DEPRECATION")
class PhoneObjectEndpointDeviceTest : AndroidTestCase() {
    /** 夹具由 tooling/phone_chains/prepare_video.py 写入隔离模拟器的应用缓存。 */
    fun testVideoFrameAndAudioRoundTrip() = withPhotos(0) { _, _, invoke ->
        val fixture = File(context.cacheDir, "phone-chains.mp4")
        check(fixture.isFile) { "缺少测试视频：请先执行 prepare_video.py" }
        val resolver = context.contentResolver
        val name = "po-${System.nanoTime()}.mp4"
        val uri = checkNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { output -> fixture.inputStream().use { it.copyTo(output) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            val page = invoke("media", JSONObject("""{"action":"list","types":["video"],"limit":50}"""))
            val video = images(page).single { it.getString("display_name") == name }
            fun request(action: String, obj: JSONObject) = JSONObject().put("action", action)
                .put("resource", JSONObject(obj, arrayOf("kind", "ref", "version")))
            val frame = invoke("video", request("frame", video).put("position_ms", 1000))
            val audio = invoke("audio", request("extract", video).put("start_ms", 0).put("end_ms", 1000))
            val media = MediaActions(context)
            for (obj in listOf(frame, audio)) {
                val current = invoke("media", request("get", obj))
                assertEquals(video.getString("ref"), current.getString("source_ref"))
                val ref = listOf("kind", "ref", "version").associateWith { obj.getString(it) }
                if (obj === frame) {
                    assertTrue(current.getLong("timestamp_ms") in 900..1100L)
                    assertTrue(media.image(ref).data.isNotEmpty())
                } else {
                    assertTrue(current.getLong("start_ms") in 0..100L)
                    assertTrue(current.getLong("end_ms") in 900..1100L)
                    assertTrue(media.audio(ref).data.isNotEmpty())
                }
            }
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    fun testMediaRoundTrip() = withPhotos(1) { names, remove, invoke ->
        val photo = images(invoke("media", listing(50))).first { it.optString("display_name") == names.first() }
        val ref = JSONObject(photo, arrayOf("kind", "ref", "version"))
        fun request(action: String) = JSONObject().put("action", action).put("resource", ref)
        assertEquals(photo.getString("ref"), invoke("media", request("get")).getString("ref"))
        assertTrue(invoke("resources", request("validate")).getBoolean("valid"))
        remove()
        assertFalse(invoke("resources", request("validate")).getBoolean("valid"))
    }

    fun testVectorRoundTripWithoutModel() = withPhotos(0) { _, _, invoke ->
        val collection = "device-${System.nanoTime()}"
        fun request(action: String) = JSONObject().put("action", action).put("collection", collection)
        val vector = JSONArray(listOf(1.0, 0.0))
        val record = invoke("vectors", request("upsert").put("vector", vector).put("space_id", "device"))
        try {
            val page = invoke("vectors", request("search").put("vector", vector).put("space_id", "device"))
            val hit = page.getJSONArray("items").getJSONObject(0)
            assertEquals(record.getString("record_id"), hit.getString("id"))
            assertEquals(1.0, hit.getDouble("score"), 0.00001)
        } finally {
            val removed = invoke("vectors", request("delete").put("record_id", record.getString("record_id")))
            assertEquals(1, removed.getInt("value"))
        }
    }

    fun testAnnotationWithoutWeights() = withPhotos(1) { names, _, invoke ->
        val photo = images(invoke("media", listing(50))).single { it.getString("display_name") == names.single() }
        val ref = listOf("kind", "ref", "version").associateWith { photo.getString(it) }
        val dir = File(context.cacheDir, "annotation-${System.nanoTime()}").apply { mkdirs() }
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = dir
            override fun getDatabasePath(name: String) = File(dir, name)
        }
        fun annotation(action: String, vararg args: Pair<String, Any?>) = PhoneActions.call(isolated,
            "annotation", mapOf("resource" to ref, "action" to action, *args))
        try {
            val changes = mapOf("tags" to listOf("测试别名"))
            val updated = annotation("update", "expected_revision" to 0, "changes" to changes)
            assertEquals("pending_model", updated["index_status"])
            assertEquals(1L, updated["revision"])
            val saved = annotation("get")
            assertEquals(changes["tags"], saved["tags"])
            assertEquals(ref["version"], saved["version"])
            try {
                annotation("update", "expected_revision" to 0, "changes" to changes)
                fail("旧版本写入成功")
            } catch (e: PhoneActionException) {
                assertEquals("REVISION_CONFLICT", e.code)
                assertEquals(1L, (e.details as Map<*, *>)["current_revision"])
            }
            assertEquals(true, annotation("delete", "expected_revision" to 1)["deleted"])
            assertEquals(false, annotation("get")["exists"])
        } finally {
            dir.deleteRecursively()
        }
    }

    fun testSystemSearchBackfillsAfterDeletionWithoutWeights() = withPhotos(2) { names, remove, invoke ->
        val rows = images(invoke("media", listing(50)))
        val photos = names.map { name -> rows.first { it.getString("display_name") == name } }
        val dir = File(context.cacheDir, "search-${System.nanoTime()}").apply { mkdirs() }
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getDatabasePath(name: String) = File(dir, name)
        }
        try {
            val store = VectorStore(isolated.getDatabasePath("phone-vectors.db"))
            store.upsertBatch(photos.mapIndexed { i, photo ->
                VectorRecord("$i", "test-space", "image", photo.getString("ref"), "image",
                    floatArrayOf(1f, i.toFloat()), sourceVersion = photo.getString("version"), createdAt = 1, updatedAt = 1)
            })
            remove()
            val query = mapOf("space_id" to "test-space", "limit" to 1, "sources" to listOf("image"))
            val vector = listOf(1.0, 0.0)
            for (name in listOf("vectors", "search")) {
                val args = if (name == "vectors") mapOf("action" to "search", "vector" to vector) else mapOf("query" to vector)
                val page = PhoneActions.call(isolated, name, query + args)
                val hit = (page["items"] as List<*>).single() as Map<*, *>
                assertEquals(photos[1].getString("ref"), hit["ref"])
                assertEquals(photos[1].getString("version"), hit["version"])
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    fun testMediaPaging() = withPhotos(5) { names, _, invoke ->
        val found = mutableListOf<String>()
        val cursors = mutableSetOf<String>()
        val args = listing(2)
        do {
            val page = invoke("media", args)
            val rows = images(page)
            assertTrue(rows.size <= 2)
            found += rows.map { it.getString("display_name") }.filter { it in names }
            if (page.isNull("next_cursor")) break
            val cursor = page.getString("next_cursor")
            assertTrue(cursors.add(cursor))
            args.put("cursor", cursor)
        } while (found.size < names.size && cursors.size < 25)
        assertEquals(names.sorted(), found.sorted())
        assertTrue(cursors.size >= 2)
    }

    fun testBatch() = withPhotos(2) { names, remove, invoke ->
        val items = images(invoke("media", listing(50)))
        val refs = names.map { name ->
            JSONObject(items.first { it.optString("display_name") == name }, arrayOf("kind", "ref", "version"))
        }
        remove()
        val args = JSONObject().put("action", "resolve_batch")
            .put("resources", JSONArray(listOf(refs[1], refs[0], refs[1])))
        val batch = invoke("resources", args).getJSONArray("items")
        assertEquals(3, batch.length())
        assertFalse(batch.getJSONObject(1).getBoolean("ok"))
        for (index in listOf(0, 2)) {
            val resource = batch.getJSONObject(index).getJSONObject("resource")
            val result = invoke("media", JSONObject().put("action", "get").put("resource", resource))
            assertEquals(names[1], result.getString("display_name"))
        }
    }

    private fun listing(limit: Int) = JSONObject("""{"action":"list","types":["image"],"limit":$limit}""")

    private fun images(page: JSONObject): List<JSONObject> = page.getJSONArray("items").let { items ->
        List(items.length()) { items.getJSONObject(it) }
    }

    private fun withPhotos(count: Int, block: (List<String>, () -> Unit, (String, JSONObject) -> JSONObject) -> Unit) {
        check(android.os.Build.VERSION.SDK_INT >= 29)
        val resolver = context.contentResolver
        val names = List(count) { "po-${System.nanoTime()}-$it.png" }
        val uris = mutableListOf<android.net.Uri>()
        val file = File(context.cacheDir, "po-test.json")
        val endpoint = HermesPhoneEndpoint(context, file)
        val control = PhoneControl.get(context)
        val enabled = control.isEnabled()
        try {
            for (filename in names) {
                val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }))
                uris.add(uri)
                checkNotNull(resolver.openOutputStream(uri)).use { out ->
                    val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(0xff336699.toInt())
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                    bitmap.recycle()
                }
                resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            }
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
                send(JSONObject().put("hermesPhone", 1).put("token", config.getString("token")))
                var id = 0
                fun invoke(name: String, args: JSONObject): JSONObject {
                    id++
                    val caller = JSONObject("""{"v":1,"sessionId":"po","runId":"r","callId":"c$id","runLifecycle":1}""")
                    val params = JSONObject().put("name", name).put("arguments", args)
                        .put("_meta", JSONObject().put("hermes-go/phone-caller", caller))
                    send(JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", "tools/call").put("params", params))
                    val reply = JSONObject(reader.readLine())
                    assertFalse(reply.toString(), reply.has("error"))
                    val result = reply.getJSONObject("result")
                    assertFalse(result.toString(), result.getBoolean("isError"))
                    return JSONObject(result.getJSONArray("content").getJSONObject(0).getString("text"))
                }
                block(names, {
                    assertEquals(1, resolver.delete(uris.first(), null, null))
                    uris.removeAt(0)
                }, ::invoke)
            }
        } finally {
            endpoint.close()
            if (!enabled) control.setEnabled(false)
            uris.forEach { resolver.delete(it, null, null) }
        }
    }
}
