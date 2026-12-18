package io.github.djasdh.hermes_go.offline.models

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** M02 表情包识别模型配置；[threads] 与 [maxOutputTokens] 为 null 时使用运行时/模型默认值。 */
data class MemeRecognitionConfig(
    val modelPath: String,
    val threads: Int? = null,
    val maxOutputTokens: Int? = null,
)

/**
 * M02 识别选项。[language] 是期望的输出自然语言；各布尔项控制对应字段是否请求/保留。
 * [analyzeMeaning] 同时控制含义、使用场景（usage）与别名（aliases）。
 */
data class MemeRecognitionOptions(
    val language: String = "zh-CN",
    val extractText: Boolean = true,
    val describeImage: Boolean = true,
    val analyzeEmotion: Boolean = true,
    val analyzeMeaning: Boolean = true,
    val generateTags: Boolean = true,
)

/** M02 模型信息。backend 固定为本地 CPU。 */
data class MemeModelInfo(
    val modelId: String,
    val version: String,
    val backend: String,
    val fileSize: Long,
    val capabilities: List<String>,
)

/** M02 识别与修正结果；调用方持有，不写入任何隐式数据库。 */
data class MemeRecognitionResult(
    val id: String,
    val sourceRef: String?,
    val isMeme: Boolean?,
    val visibleText: String?,
    val description: String?,
    val tone: String?,
    val meaning: String?,
    val subjects: List<String>,
    val actions: List<String>,
    val emotions: List<String>,
    val tags: List<String>,
    val usage: List<String>,
    val aliases: List<String>,
    val uncertain: Boolean,
    val elapsedMs: Long,
    val revision: Long,
    val modifiedBy: String,
    val modifiedAt: Long,
    val corrected: Boolean,
    val reason: String?,
)

/** 三态字段修改：省略不改，显式 Set 赋值，Clear 清除可空字段或清空非空列表。 */
sealed interface FieldUpdate<out T> {
    object Unchanged : FieldUpdate<Nothing>
    data class Set<T>(val value: T) : FieldUpdate<T>
    object Clear : FieldUpdate<Nothing>
}

/** 修正结果时使用的补丁；未列出的字段保持当前值。 */
data class MemeResultPatch(
    val isMeme: FieldUpdate<Boolean> = FieldUpdate.Unchanged,
    val visibleText: FieldUpdate<String> = FieldUpdate.Unchanged,
    val description: FieldUpdate<String> = FieldUpdate.Unchanged,
    val tone: FieldUpdate<String> = FieldUpdate.Unchanged,
    val meaning: FieldUpdate<String> = FieldUpdate.Unchanged,
    val subjects: FieldUpdate<List<String>> = FieldUpdate.Unchanged,
    val actions: FieldUpdate<List<String>> = FieldUpdate.Unchanged,
    val emotions: FieldUpdate<List<String>> = FieldUpdate.Unchanged,
    val tags: FieldUpdate<List<String>> = FieldUpdate.Unchanged,
    val usage: FieldUpdate<List<String>> = FieldUpdate.Unchanged,
    val aliases: FieldUpdate<List<String>> = FieldUpdate.Unchanged,
    val reason: FieldUpdate<String> = FieldUpdate.Unchanged,
)

/** 识别运行时返回的元数据。 */
internal data class RecognitionRuntimeMetadata(
    val capabilities: List<String>,
)

/** 隔离 LiteRT-LM 对话 SDK 的识别运行时接口，真实实现见 [LiteRtRecognitionRuntime]。 */
internal interface RecognitionRuntime : AutoCloseable {
    fun initialize()
    fun metadata(): RecognitionRuntimeMetadata
    fun generate(imageBytes: ByteArray, systemPrompt: String, prompt: String): String
}

internal fun interface RecognitionRuntimeFactory {
    fun create(config: MemeRecognitionConfig): RecognitionRuntime
}

/**
 * M02 表情包识别与显式修正能力。实例持有已加载模型；识别和修正都不建立隐式结果库。
 * 修正方法只依赖传入的当前结果/原结果与作者、时间，可在模型未加载时调用。
 */
class MemeRecognizer internal constructor(
    val config: MemeRecognitionConfig,
    private val runtimeFactory: RecognitionRuntimeFactory,
    private val imageTransformer: ImageTransformer,
    private val clock: () -> Long,
    private val idGenerator: () -> String,
) {
    /** 生产环境使用真实 LiteRT-LM CPU 引擎和 Android 图片旋转实现。 */
    constructor(config: MemeRecognitionConfig) : this(
        config = config,
        runtimeFactory = LiteRtRecognitionRuntimeFactory(),
        imageTransformer = AndroidImageTransformer(),
        clock = System::currentTimeMillis,
        idGenerator = { UUID.randomUUID().toString() },
    )

    private val lock = Any()
    private var runtime: RecognitionRuntime? = null
    private var info: MemeModelInfo? = null

    /** 同步加载对话模型并初始化 CPU 引擎；模型必须支持图片输入。 */
    fun load(): MemeModelInfo = synchronized(lock) {
        if (runtime != null) {
            throw OfflineModelException(OfflineModelErrorCode.ALREADY_LOADED, "模型已经加载")
        }
        validateConfig()
        val file = ModelFileInspector.inspect(config.modelPath)
        val created = try {
            runtimeFactory.create(config)
        } catch (error: OfflineModelException) {
            throw error
        } catch (error: Throwable) {
            throw OfflineModelException(
                OfflineModelErrorCode.MODEL_UNAVAILABLE,
                "无法创建识别运行时",
                error,
            )
        }
        var loaded = false
        try {
            try {
                created.initialize()
            } catch (error: OfflineModelException) {
                throw error
            } catch (error: Throwable) {
                throw OfflineModelException(
                    OfflineModelErrorCode.MODEL_UNAVAILABLE,
                    "模型初始化失败：${error.message ?: error.javaClass.simpleName}",
                    error,
                )
            }
            val metadata = try {
                created.metadata()
            } catch (error: OfflineModelException) {
                throw error
            } catch (error: Throwable) {
                throw OfflineModelException(
                    OfflineModelErrorCode.MODEL_UNAVAILABLE,
                    "读取模型信息失败：${error.message ?: error.javaClass.simpleName}",
                    error,
                )
            }
            val capabilities = metadata.capabilities.toList()
            if (capabilities.none { it == "image" }) {
                throw OfflineModelException(
                    OfflineModelErrorCode.MODEL_UNAVAILABLE,
                    "模型不支持图片输入",
                )
            }
            val modelInfo = MemeModelInfo(
                modelId = file.modelId,
                version = file.version,
                backend = "CPU",
                fileSize = file.fileSize,
                capabilities = capabilities,
            )
            runtime = created
            info = modelInfo
            loaded = true
            modelInfo
        } finally {
            if (!loaded) closeQuietly(created)
        }
    }

    /** 释放已加载的模型；重复调用无副作用。 */
    fun unload() {
        synchronized(lock) {
            val active = runtime ?: return
            runtime = null
            info = null
            try {
                active.close()
            } catch (error: OfflineModelException) {
                throw error
            } catch (error: Throwable) {
                throw OfflineModelException(
                    OfflineModelErrorCode.INFERENCE_FAILED,
                    "释放识别模型失败",
                    error,
                )
            }
        }
    }

    fun isLoaded(): Boolean = synchronized(lock) { runtime != null }

    fun getModelInfo(): MemeModelInfo = synchronized(lock) {
        info ?: throw OfflineModelException(OfflineModelErrorCode.NOT_LOADED, "模型尚未加载")
    }

    /** 对单张图片做一次识别；每次调用创建并关闭独立对话，失败或取消不遗留会话。 */
    fun recognize(
        input: ImageInput,
        options: MemeRecognitionOptions = MemeRecognitionOptions(),
    ): MemeRecognitionResult = synchronized(lock) {
        val active = requireRuntime()
        validateOptions(options)
        val prepared = ImageInputValidator.prepare(input, imageTransformer)
        val prompt = MemePrompt.build(options)
        val startNanos = System.nanoTime()
        val raw = try {
            active.generate(prepared.bytes, MemePrompt.SYSTEM_PROMPT, prompt)
        } catch (error: OfflineModelException) {
            throw error
        } catch (error: Throwable) {
            throw OfflineModelException(
                OfflineModelErrorCode.INFERENCE_FAILED,
                "图片识别推理失败：${error.message ?: error.javaClass.simpleName}",
                error,
            )
        }
        val elapsedMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(0L)
        val parsed = MemeResponseParser.parse(raw, options)
        MemeRecognitionResult(
            id = idGenerator(),
            sourceRef = null,
            isMeme = parsed.isMeme,
            visibleText = parsed.visibleText,
            description = parsed.description,
            tone = parsed.tone,
            meaning = parsed.meaning,
            subjects = parsed.subjects,
            actions = parsed.actions,
            emotions = parsed.emotions,
            tags = parsed.tags,
            usage = parsed.usage,
            aliases = parsed.aliases,
            uncertain = parsed.uncertain,
            elapsedMs = elapsedMs,
            revision = INITIAL_REVISION,
            modifiedBy = MODEL_ACTOR,
            modifiedAt = clock(),
            corrected = false,
            reason = parsed.reason,
        )
    }

    /**
     * 应用补丁并返回新结果。省略字段不变，[FieldUpdate.Clear] 清除可空字段或清空列表；
     * 有实际补丁时版本递增并标记为已修正。空补丁原样返回当前值。
     */
    fun updateResult(
        current: MemeRecognitionResult,
        patch: MemeResultPatch,
        modifiedBy: String,
        modifiedAt: Long,
    ): MemeRecognitionResult {
        validateAudit(current, modifiedBy, modifiedAt)
        if (patch.isEmpty()) return current
        return current.copy(
            isMeme = applyNullable(patch.isMeme, current.isMeme),
            visibleText = applyNullable(patch.visibleText, current.visibleText),
            description = applyNullable(patch.description, current.description),
            tone = applyNullable(patch.tone, current.tone),
            meaning = applyNullable(patch.meaning, current.meaning),
            subjects = applyList(patch.subjects, current.subjects),
            actions = applyList(patch.actions, current.actions),
            emotions = applyList(patch.emotions, current.emotions),
            tags = applyList(patch.tags, current.tags),
            usage = applyList(patch.usage, current.usage),
            aliases = applyList(patch.aliases, current.aliases),
            reason = applyNullable(patch.reason, current.reason),
            revision = current.revision + 1,
            modifiedBy = modifiedBy,
            modifiedAt = modifiedAt,
            corrected = true,
        )
    }

    /** 追加标签（去除首尾空白、忽略空白项、去重保序）；无实际变化时返回当前值。 */
    fun addTags(
        current: MemeRecognitionResult,
        tags: List<String>,
        modifiedBy: String,
        modifiedAt: Long,
    ): MemeRecognitionResult {
        validateAudit(current, modifiedBy, modifiedAt)
        val incoming = normalizeIncomingTags(tags)
        if (incoming.isEmpty()) return current
        val merged = current.tags.toMutableList()
        var changed = false
        for (tag in incoming) {
            if (tag !in merged) {
                merged.add(tag)
                changed = true
            }
        }
        if (!changed) return current
        return current.copy(
            tags = merged.toList(),
            revision = current.revision + 1,
            modifiedBy = modifiedBy,
            modifiedAt = modifiedAt,
            corrected = true,
        )
    }

    /** 移除标签（按去除首尾空白后的精确值匹配）；无实际变化时返回当前值。 */
    fun removeTags(
        current: MemeRecognitionResult,
        tags: List<String>,
        modifiedBy: String,
        modifiedAt: Long,
    ): MemeRecognitionResult {
        validateAudit(current, modifiedBy, modifiedAt)
        val removing = normalizeIncomingTags(tags).toSet()
        if (removing.isEmpty()) return current
        val kept = current.tags.filterNot { it.trim() in removing }
        if (kept.size == current.tags.size) return current
        return current.copy(
            tags = kept,
            revision = current.revision + 1,
            modifiedBy = modifiedBy,
            modifiedAt = modifiedAt,
            corrected = true,
        )
    }

    /**
     * 恢复为同 ID 的原始结果值。内容字段来自 [original]，版本号在当前与原值中较大者上递增，
     * 修正者与时间记录本次恢复操作。
     */
    fun resetResult(
        current: MemeRecognitionResult,
        original: MemeRecognitionResult,
        modifiedBy: String,
        modifiedAt: Long,
    ): MemeRecognitionResult {
        validateAudit(current, modifiedBy, modifiedAt)
        validateAudit(original, modifiedBy, modifiedAt)
        if (current.id != original.id) {
            throw OfflineModelException(
                OfflineModelErrorCode.INVALID_ARGUMENT,
                "恢复结果要求 current 与 original 使用相同 id",
            )
        }
        val nextRevision = maxOf(current.revision, original.revision) + 1
        return original.copy(
            revision = nextRevision,
            modifiedBy = modifiedBy,
            modifiedAt = modifiedAt,
        )
    }

    private fun validateConfig() {
        if (config.modelPath.isBlank()) {
            throw OfflineModelException(OfflineModelErrorCode.INVALID_ARGUMENT, "modelPath 不能为空白")
        }
        config.threads?.let { threads ->
            if (threads !in 1..EmbeddingModel.MAX_THREADS) {
                throw OfflineModelException(
                    OfflineModelErrorCode.INVALID_ARGUMENT,
                    "threads 必须在 1..${EmbeddingModel.MAX_THREADS} 范围内",
                )
            }
        }
        config.maxOutputTokens?.let { tokens ->
            if (tokens !in 1..MAX_OUTPUT_TOKENS) {
                throw OfflineModelException(
                    OfflineModelErrorCode.INVALID_ARGUMENT,
                    "maxOutputTokens 必须在 1..$MAX_OUTPUT_TOKENS 范围内",
                )
            }
        }
    }

    private fun validateOptions(options: MemeRecognitionOptions) {
        if (options.language.isBlank()) {
            throw OfflineModelException(OfflineModelErrorCode.INVALID_ARGUMENT, "language 不能为空白")
        }
        if (options.language.length > MAX_LANGUAGE_LENGTH) {
            throw OfflineModelException(
                OfflineModelErrorCode.INVALID_ARGUMENT,
                "language 超过 $MAX_LANGUAGE_LENGTH 字符上限",
            )
        }
    }

    private fun validateAudit(
        result: MemeRecognitionResult,
        modifiedBy: String,
        modifiedAt: Long,
    ) {
        if (result.id.isBlank()) {
            throw OfflineModelException(OfflineModelErrorCode.INVALID_ARGUMENT, "结果 id 不能为空白")
        }
        if (result.revision < 0L) {
            throw OfflineModelException(OfflineModelErrorCode.INVALID_ARGUMENT, "结果 revision 不能为负数")
        }
        if (modifiedBy.isBlank()) {
            throw OfflineModelException(OfflineModelErrorCode.INVALID_ARGUMENT, "modifiedBy 不能为空白")
        }
        if (modifiedAt < 0L) {
            throw OfflineModelException(OfflineModelErrorCode.INVALID_ARGUMENT, "modifiedAt 不能为负数")
        }
    }

    private fun requireRuntime(): RecognitionRuntime =
        runtime ?: throw OfflineModelException(OfflineModelErrorCode.NOT_LOADED, "模型尚未加载")

    private fun closeQuietly(target: RecognitionRuntime) {
        try {
            target.close()
        } catch (_: Throwable) {
        }
    }

    private fun normalizeIncomingTags(tags: List<String>): List<String> =
        tags.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    private fun MemeResultPatch.isEmpty(): Boolean =
        isMeme === FieldUpdate.Unchanged &&
            visibleText === FieldUpdate.Unchanged &&
            description === FieldUpdate.Unchanged &&
            tone === FieldUpdate.Unchanged &&
            meaning === FieldUpdate.Unchanged &&
            subjects === FieldUpdate.Unchanged &&
            actions === FieldUpdate.Unchanged &&
            emotions === FieldUpdate.Unchanged &&
            tags === FieldUpdate.Unchanged &&
            usage === FieldUpdate.Unchanged &&
            aliases === FieldUpdate.Unchanged &&
            reason === FieldUpdate.Unchanged

    private fun applyNullable(update: FieldUpdate<String>, current: String?): String? =
        when (update) {
            FieldUpdate.Unchanged -> current
            FieldUpdate.Clear -> null
            is FieldUpdate.Set -> update.value
        }

    private fun applyNullable(update: FieldUpdate<Boolean>, current: Boolean?): Boolean? =
        when (update) {
            FieldUpdate.Unchanged -> current
            FieldUpdate.Clear -> null
            is FieldUpdate.Set -> update.value
        }

    private fun applyList(update: FieldUpdate<List<String>>, current: List<String>): List<String> =
        when (update) {
            FieldUpdate.Unchanged -> current
            FieldUpdate.Clear -> emptyList()
            is FieldUpdate.Set -> update.value.toList()
        }

    internal companion object {
        const val INITIAL_REVISION = 1L
        const val MODEL_ACTOR = "model"
        const val MAX_OUTPUT_TOKENS = 65_536
        const val MAX_LANGUAGE_LENGTH = 64
    }
}

/** 构造给对话模型的识别提示词；所有字段名保持英文，内容语言由选项指定。 */
internal object MemePrompt {
    const val SYSTEM_PROMPT =
        "你是离线运行的表情包图片分析器。只输出一个 JSON 对象，不要输出 Markdown 代码围栏或额外说明。"

    fun build(options: MemeRecognitionOptions): String = buildString {
        appendLine("请分析这张图片是否像表情包，并严格按以下要求输出 JSON 对象。")
        appendLine("输出自然语言：${options.language}（JSON 字段名保持英文）。")
        appendLine("各启用项：")
        appendLine("- isMeme：始终判断，boolean 或 null；是否为表情包。")
        appendLine("- extractText=${options.extractText}：visibleText 为图中可辨认配文，无文字或看不清时为 null。")
        appendLine("- describeImage=${options.describeImage}：description 为画面描述，subjects 为主体，actions 为动作。")
        appendLine("- analyzeEmotion=${options.analyzeEmotion}：tone 为语气，emotions 为可观察情绪。")
        appendLine("- analyzeMeaning=${options.analyzeMeaning}：meaning 为可能含义，usage 为使用场景，aliases 为别名或相近梗名。")
        appendLine("- generateTags=${options.generateTags}：tags 为检索标签。")
        appendLine("始终输出 uncertain（boolean，看不清或语境不足时为 true）和 reason（string 或 null，说明不确定原因）。")
        appendLine("未启用项请输出 null（列表输出 []），不要编造看不清的文字或情绪。")
        append(
            """输出 JSON 模板：{"isMeme":null,"visibleText":null,"description":null,"tone":null,"meaning":null,"subjects":[],"actions":[],"emotions":[],"tags":[],"usage":[],"aliases":[],"uncertain":true,"reason":null}""",
        )
    }
}

/** 解析模型返回的 JSON；兼容代码围栏或前后说明文字，并按规定裁剪未启用字段。 */
internal object MemeResponseParser {
    data class Parsed(
        val isMeme: Boolean?,
        val visibleText: String?,
        val description: String?,
        val tone: String?,
        val meaning: String?,
        val subjects: List<String>,
        val actions: List<String>,
        val emotions: List<String>,
        val tags: List<String>,
        val usage: List<String>,
        val aliases: List<String>,
        val uncertain: Boolean,
        val reason: String?,
    )

    fun parse(raw: String, options: MemeRecognitionOptions): Parsed {
        val first = raw.indexOf('{')
        val last = raw.lastIndexOf('}')
        if (first < 0 || last <= first) {
            throw OfflineModelException(
                OfflineModelErrorCode.INFERENCE_FAILED,
                "模型输出不包含 JSON 对象",
            )
        }
        val json = try {
            JSONObject(raw.substring(first, last + 1))
        } catch (error: Exception) {
            throw OfflineModelException(
                OfflineModelErrorCode.INFERENCE_FAILED,
                "模型输出不是有效 JSON",
                error,
            )
        }
        return Parsed(
            isMeme = readNullableBoolean(json, "isMeme"),
            visibleText = if (options.extractText) readNullableString(json, "visibleText") else null,
            description = if (options.describeImage) readNullableString(json, "description") else null,
            tone = if (options.analyzeEmotion) readNullableString(json, "tone") else null,
            meaning = if (options.analyzeMeaning) readNullableString(json, "meaning") else null,
            subjects = if (options.describeImage) readStringList(json, "subjects") else emptyList(),
            actions = if (options.describeImage) readStringList(json, "actions") else emptyList(),
            emotions = if (options.analyzeEmotion) readStringList(json, "emotions") else emptyList(),
            tags = if (options.generateTags) readStringList(json, "tags") else emptyList(),
            usage = if (options.analyzeMeaning) readStringList(json, "usage") else emptyList(),
            aliases = if (options.analyzeMeaning) readStringList(json, "aliases") else emptyList(),
            uncertain = readNullableBoolean(json, "uncertain") ?: false,
            reason = readNullableString(json, "reason"),
        )
    }

    private fun readNullableString(json: JSONObject, key: String): String? {
        if (!json.has(key) || json.isNull(key)) return null
        val value = json.opt(key) as? String ?: return null
        return value.trim().ifEmpty { null }
    }

    private fun readNullableBoolean(json: JSONObject, key: String): Boolean? {
        if (!json.has(key) || json.isNull(key)) return null
        return when (val value = json.opt(key)) {
            null -> null
            is Boolean -> value
            is String -> when (value.trim().lowercase()) {
                "true" -> true
                "false" -> false
                else -> null
            }
            else -> null
        }
    }

    private fun readStringList(json: JSONObject, key: String): List<String> {
        if (!json.has(key) || json.isNull(key)) return emptyList()
        val values = when (val value = json.opt(key)) {
            null -> emptyList()
            is JSONArray -> buildList {
                for (index in 0 until value.length()) {
                    when (val item = value.opt(index)) {
                        null, JSONObject.NULL -> Unit
                        is String -> add(item)
                        is Number, is Boolean -> add(item.toString())
                        else -> Unit
                    }
                }
            }
            is String -> listOf(value)
            else -> emptyList()
        }
        return values.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }
}
