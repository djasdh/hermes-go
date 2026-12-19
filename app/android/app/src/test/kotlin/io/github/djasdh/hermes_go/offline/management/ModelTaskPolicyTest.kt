package io.github.djasdh.hermes_go.offline.management

import java.io.File
import java.lang.reflect.InvocationTargetException
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 模型任务控制策略的纯 JVM 行为测试。
 *
 * 背景：`ModelTaskCoordinator.cleanupCancelledFiles` 当前会在取消下载后删除目标模型文件；
 * `ModelTransferService` 的 `ACTION_STOP` 只停止服务，不会暂停/持久化活动下载；
 * 服务超时也没有统一暂停入口。这里冻结一个不依赖 Android 的小型生产策略对象，供
 * Coordinator/Service 直接调用，并把文件清理与暂停持久化策略从 Android 组件中分离出来。
 *
 * 实现组需在 `io.github.djasdh.hermes_go.offline.management` 提供以下 public 类型：
 *
 * ```kotlin
 * enum class ModelServiceStopReason { NOTIFICATION_STOP, SERVICE_TIMEOUT }
 *
 * data class ModelTaskRecord(
 *     val id: String,
 *     val status: String,
 *     val downloadedBytes: Long,
 *     val url: String? = null,
 *     val error: String? = null,
 *     val updatedAt: Long = 0L,
 * )
 *
 * class ModelTransferPolicy(
 *     private val repository: ModelRepository,
 *     private val stateFile: File,
 * ) {
 *     /** 只清理该模型在 repository.cacheDir 的临时分片/元数据；绝不删除 rootDir 下已安装权重、
 *      * 模型目录兄弟缓存或其他模型缓存。 */
 *     fun cleanupCancelledFiles(descriptor: ModelDescriptor)
 *
 *     /** 原子持久化任务记录到 stateFile，供独立实例恢复。 */
 *     fun saveTasks(tasks: List<ModelTaskRecord>)
 *
 *     /** 从 stateFile 读取任务记录；文件不存在时返回空列表。 */
 *     fun loadTasks(): List<ModelTaskRecord>
 *
 *     /**
 *      * 通知停止或服务超时：将所有 status == "downloading" 的任务改为 "paused"，
 *      * 原样保留 id/downloadedBytes/url 等断点信息；非 downloading 任务保持不变；
 *      * 写盘持久化并返回更新后的完整任务列表。
 *      */
 *     fun pauseActiveDownloads(reason: ModelServiceStopReason): List<ModelTaskRecord>
 * }
 * ```
 *
 * 基线期生产策略类不存在，本测试通过反射调用，因此可编译且每个用例都以明确
 * `RED[missing-capability]` 失败；生产策略实现后无需修改本测试即可转绿。
 */
class ModelTaskPolicyTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private data class TaskFixture(
        val id: String,
        val status: String,
        val downloadedBytes: Long,
        val url: String? = null,
        val error: String? = null,
        val updatedAt: Long = 0L,
    ) {
        fun toProduction(): Any = PolicyBridge.construct(
            "ModelTaskRecord",
            id,
            status,
            downloadedBytes,
            url,
            error,
            updatedAt,
        )

        companion object {
            fun fromProduction(raw: Any): TaskFixture = TaskFixture(
                id = PolicyBridge.call(raw, "getId") as String,
                status = PolicyBridge.call(raw, "getStatus") as String,
                downloadedBytes = (PolicyBridge.call(raw, "getDownloadedBytes") as Number).toLong(),
                url = PolicyBridge.call(raw, "getUrl") as String?,
                error = PolicyBridge.call(raw, "getError") as String?,
                updatedAt = (PolicyBridge.call(raw, "getUpdatedAt") as Number).toLong(),
            )
        }
    }

    private class PolicyHandle(val raw: Any) {
        fun cleanupCancelledFiles(descriptor: ModelDescriptor) {
            PolicyBridge.call(raw, "cleanupCancelledFiles", descriptor)
        }

        fun saveTasks(tasks: List<TaskFixture>) {
            PolicyBridge.call(raw, "saveTasks", tasks.map { it.toProduction() })
        }

        fun loadTasks(): List<TaskFixture> =
            (PolicyBridge.call(raw, "loadTasks") as List<*>)
                .map { TaskFixture.fromProduction(it ?: throw AssertionError("loadTasks 返回了 null 元素")) }

        fun pauseActiveDownloads(reasonName: String): List<TaskFixture> {
            val reason = PolicyBridge.enumConstant("ModelServiceStopReason", reasonName)
            return (PolicyBridge.call(raw, "pauseActiveDownloads", reason) as List<*>)
                .map { TaskFixture.fromProduction(it ?: throw AssertionError("pauseActiveDownloads 返回了 null 元素")) }
        }
    }

    private fun newPolicy(repository: ModelRepository, stateFile: File): PolicyHandle =
        PolicyHandle(PolicyBridge.construct("ModelTransferPolicy", repository, stateFile))

    @Test
    fun cancelledDownloadCleanupOnlyRemovesTemporaryCacheAndNeverInstalledWeights() {
        val bytes = "embedding-installed-model-weights".toByteArray()
        val descriptor = ModelDescriptor(
            id = "embedding",
            version = "1.0.0",
            fileName = "embedding.litertlm",
            sizeBytes = bytes.size.toLong(),
            sha256 = sha256(bytes),
        )
        val base = File(temp.root, "cancel-cleanup")
        val repository = ModelRepository(File(base, "models"), File(base, "cache"))
        val source = File(base, "import-source.bin").apply {
            parentFile!!.mkdirs()
            writeBytes(bytes)
        }
        val installed = repository.importVerified(descriptor, source)
        val target = installed.file
        val siblingXnnpackCache = File(target.parentFile, "${target.name}.xnnpack").apply {
            writeText("compiled-model-cache")
        }
        val unrelatedTargetSibling = File(target.parentFile, "keep-me.txt").apply {
            writeText("keep")
        }

        val partial = File(
            File(File(repository.cacheDir, descriptor.id), descriptor.version),
            "${descriptor.fileName}.part",
        )
        partial.parentFile!!.mkdirs()
        partial.writeBytes("temporary-partial".toByteArray())
        val partialMeta = File(partial.parentFile, "${partial.name}.meta").apply {
            writeText("etag=\"partial\"")
        }
        val otherModelPartial = File(
            File(File(repository.cacheDir, "vision"), "1.0.0"),
            "vision.litertlm.part",
        )
        otherModelPartial.parentFile!!.mkdirs()
        otherModelPartial.writeBytes("other-model-partial".toByteArray())

        newPolicy(repository, File(base, "offline/model-tasks.json"))
            .cleanupCancelledFiles(descriptor)

        assertTrue("取消下载不得删除已安装模型目标文件", target.isFile)
        assertArrayEquals("已安装模型权重内容必须保持不变", bytes, target.readBytes())
        assertNotNull("取消清理后已安装模型仍应可识别", repository.installed(descriptor))
        assertEquals("取消下载不得触碰模型目录的兄弟缓存", "compiled-model-cache", siblingXnnpackCache.readText())
        assertEquals("取消下载不得触碰模型目录的其他文件", "keep", unrelatedTargetSibling.readText())
        assertFalse("该模型的临时下载分片应被清理", partial.exists())
        assertFalse("该模型的临时分片元数据应被清理", partialMeta.exists())
        assertTrue("其他模型的临时分片不得被误删", otherModelPartial.isFile)
    }

    @Test
    fun notificationStopPausesAllActiveDownloadsAndPersistsCheckpoints() {
        assertStopPausesAndPersists("NOTIFICATION_STOP", "stop-notification")
    }

    @Test
    fun serviceTimeoutPausesAllActiveDownloadsAndPersistsCheckpoints() {
        assertStopPausesAndPersists("SERVICE_TIMEOUT", "stop-timeout")
    }

    private fun assertStopPausesAndPersists(reasonName: String, caseName: String) {
        val base = File(temp.root, caseName)
        val repository = ModelRepository(File(base, "models"), File(base, "cache"))
        val stateFile = File(base, "offline/model-tasks.json")
        val policy = newPolicy(repository, stateFile)
        val seed = listOf(
            TaskFixture(
                id = "embedding",
                status = "downloading",
                downloadedBytes = 12_345L,
                url = "https://mirror.example/embedding.litertlm",
                error = null,
                updatedAt = 111L,
            ),
            TaskFixture(
                id = "vision",
                status = "downloading",
                downloadedBytes = 262_144L,
                url = null,
                error = null,
                updatedAt = 222L,
            ),
            TaskFixture(
                id = "already-paused",
                status = "paused",
                downloadedBytes = 4_096L,
                url = "https://mirror.example/paused.litertlm",
                error = null,
                updatedAt = 333L,
            ),
            TaskFixture(
                id = "failed",
                status = "error",
                downloadedBytes = 777L,
                url = "https://mirror.example/failed.litertlm",
                error = "HTTP 500",
                updatedAt = 444L,
            ),
        )
        policy.saveTasks(seed)
        assertEquals(
            "saveTasks/loadTasks 应能持久化活动断点",
            seed.map { it.id to it.downloadedBytes }.toSet(),
            newPolicy(repository, stateFile).loadTasks().map { it.id to it.downloadedBytes }.toSet(),
        )

        val returned = policy.pauseActiveDownloads(reasonName).associateBy { it.id }
        assertEquals("暂停操作应返回完整任务集合", seed.map { it.id }.toSet(), returned.keys)
        for (activeId in listOf("embedding", "vision")) {
            val before = seed.first { it.id == activeId }
            val after = returned.getValue(activeId)
            assertEquals("活动下载 $activeId 在 $reasonName 下必须暂停", "paused", after.status)
            assertEquals("暂停时 $activeId 的断点字节数不得丢失", before.downloadedBytes, after.downloadedBytes)
            assertEquals("暂停时 $activeId 的 URL 不得丢失", before.url, after.url)
        }
        for (inactiveId in listOf("already-paused", "failed")) {
            val before = seed.first { it.id == inactiveId }
            val after = returned.getValue(inactiveId)
            assertEquals("非活动任务状态不应改变：$inactiveId", before.status, after.status)
            assertEquals("非活动任务断点不应改变：$inactiveId", before.downloadedBytes, after.downloadedBytes)
            assertEquals("非活动任务 URL 不应改变：$inactiveId", before.url, after.url)
            assertEquals("非活动任务错误不应改变：$inactiveId", before.error, after.error)
            assertEquals("非活动任务时间不应改变：$inactiveId", before.updatedAt, after.updatedAt)
        }

        assertTrue("暂停后必须写入持久化状态文件", stateFile.isFile && stateFile.length() > 0L)
        val persisted = newPolicy(repository, stateFile).loadTasks().associateBy { it.id }
        assertEquals("独立实例加载的任务集合应与写入一致", seed.map { it.id }.toSet(), persisted.keys)
        for (activeId in listOf("embedding", "vision")) {
            val before = seed.first { it.id == activeId }
            val after = persisted.getValue(activeId)
            assertEquals("持久化后活动下载 $activeId 必须保持 paused", "paused", after.status)
            assertEquals("持久化后 $activeId 的断点字节数必须保留", before.downloadedBytes, after.downloadedBytes)
            assertEquals("持久化后 $activeId 的下载 URL 必须保留", before.url, after.url)
        }
        for (inactiveId in listOf("already-paused", "failed")) {
            val before = seed.first { it.id == inactiveId }
            val after = persisted.getValue(inactiveId)
            assertEquals("持久化后非活动任务状态不变：$inactiveId", before.status, after.status)
            assertEquals("持久化后非活动任务断点不变：$inactiveId", before.downloadedBytes, after.downloadedBytes)
            assertEquals("持久化后非活动任务错误不变：$inactiveId", before.error, after.error)
        }
    }

    private object PolicyBridge {
        private const val PACKAGE = "io.github.djasdh.hermes_go.offline.management"

        fun productionClass(simpleName: String): Class<*> {
            val fq = "$PACKAGE.$simpleName"
            return try {
                Class.forName(fq, true, PolicyBridge::class.java.classLoader)
            } catch (error: ClassNotFoundException) {
                throw AssertionError(
                    "RED[missing-capability]: 缺少纯 JVM 模型任务策略生产类 $fq（契约见 ModelTaskPolicyTest.kt）",
                    error,
                )
            }
        }

        private fun primitiveWrapper(type: Class<*>): Class<*>? = when (type) {
            Boolean::class.javaPrimitiveType -> Boolean::class.javaObjectType
            Byte::class.javaPrimitiveType -> Byte::class.javaObjectType
            Short::class.javaPrimitiveType -> Short::class.javaObjectType
            Int::class.javaPrimitiveType -> Int::class.javaObjectType
            Long::class.javaPrimitiveType -> Long::class.javaObjectType
            Float::class.javaPrimitiveType -> Float::class.javaObjectType
            Double::class.javaPrimitiveType -> Double::class.javaObjectType
            Char::class.javaPrimitiveType -> Char::class.javaObjectType
            else -> null
        }

        private fun accepts(param: Class<*>, arg: Any?): Boolean {
            if (arg == null) return !param.isPrimitive
            val effective = if (param.isPrimitive) primitiveWrapper(param)!! else param
            return effective.isInstance(arg)
        }

        private fun describeArgs(args: Array<out Any?>): String =
            args.joinToString(", ", "(", ")") { it?.javaClass?.name ?: "null" }

        private inline fun <T> invoke(block: () -> T): T = try {
            block()
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }

        fun construct(name: String, vararg args: Any?): Any {
            val type = productionClass(name)
            val constructor = type.constructors.firstOrNull { candidate ->
                candidate.parameterCount == args.size &&
                    candidate.parameterTypes.indices.all { index -> accepts(candidate.parameterTypes[index], args[index]) }
            } ?: throw AssertionError(
                "RED[contract-mismatch]: ${type.name} 缺少匹配构造器 ${describeArgs(args)}",
            )
            return invoke { constructor.newInstance(*args) }
        }

        fun call(target: Any, name: String, vararg args: Any?): Any? {
            val method = target.javaClass.methods.firstOrNull { candidate ->
                candidate.name == name &&
                    candidate.parameterCount == args.size &&
                    candidate.parameterTypes.indices.all { index -> accepts(candidate.parameterTypes[index], args[index]) }
            } ?: throw AssertionError(
                "RED[contract-mismatch]: ${target.javaClass.name}.$name${describeArgs(args)} 不存在",
            )
            return invoke { method.invoke(target, *args) }
        }

        fun enumConstant(enumName: String, constantName: String): Any {
            val enumClass = productionClass(enumName)
            if (!enumClass.isEnum) {
                throw AssertionError("RED[contract-mismatch]: ${enumClass.name} 应为 enum")
            }
            val constants = enumClass.enumConstants.orEmpty()
            return constants.firstOrNull { (it as Enum<*>).name == constantName }
                ?: throw AssertionError(
                    "RED[contract-mismatch]: ${enumClass.name} 缺少枚举项 $constantName，实际=${constants.map { (it as Enum<*>).name }}",
                )
        }
    }
}
