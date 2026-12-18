package io.github.djasdh.hermes_go.offline.media

/** M10 支持的资源来源类型，对应契约里的 sourceType 字符串。 */
object ResourceSourceTypes {
    const val IMAGE = "image"
    const val VIDEO = "video"
    const val AUDIO = "audio"
    const val CALENDAR = "calendar"
    const val CONTACT = "contact"
    const val NOTIFICATION = "notification"
    const val LOCAL_FILE = "local_file"
    const val DOCUMENT = "document"

    val ALL: Set<String> = setOf(
        IMAGE,
        VIDEO,
        AUDIO,
        CALENDAR,
        CONTACT,
        NOTIFICATION,
        LOCAL_FILE,
        DOCUMENT,
    )
}

/** 资源有效性状态；只有 VALID 会被检索候选过滤放行。 */
object ResourceStatus {
    const val VALID = "VALID"
    const val DELETED = "DELETED"
    const val NOT_FOUND = "NOT_FOUND"
    const val CHANGED = "CHANGED"
    const val PERMISSION_DENIED = "PERMISSION_DENIED"
    const val TRASHED = "TRASHED"
    const val UNAVAILABLE = "UNAVAILABLE"
    const val INVALID_URI = "INVALID_URI"
    const val INVALID_RANGE = "INVALID_RANGE"
    const val UNKNOWN = "UNKNOWN"

    val ALL: Set<String> = setOf(
        VALID,
        DELETED,
        NOT_FOUND,
        CHANGED,
        PERMISSION_DENIED,
        TRASHED,
        UNAVAILABLE,
        INVALID_URI,
        INVALID_RANGE,
        UNKNOWN,
    )
}

/** 给调用方的索引维护建议；不直接操作向量库或系统数据。 */
object ResourceSuggestedAction {
    const val KEEP = "KEEP"
    const val REMOVE = "REMOVE"
    const val REINDEX = "REINDEX"
    const val REQUEST_PERMISSION = "REQUEST_PERMISSION"
    const val RETRY = "RETRY"
    const val RECHECK = "RECHECK"
}

/** 待校验的资源引用；时间 Long 均为 Unix 毫秒，startMs/endMs 为媒体内相对毫秒区间。 */
data class ResourceInput(
    val sourceType: String,
    val sourceId: String,
    val uri: String? = null,
    val version: String? = null,
    val modifiedAt: Long? = null,
    val sizeBytes: Long? = null,
    val startMs: Long? = null,
    val endMs: Long? = null,
)

/** 单条资源的校验结果，字段与契约一致。 */
data class ResourceValidation(
    val sourceType: String,
    val sourceId: String,
    val status: String,
    val suggestedAction: String,
    val exists: Boolean?,
    val changed: Boolean?,
    val readable: Boolean,
    val valid: Boolean,
    val retryable: Boolean,
    val checkedAt: Long,
)

/** 一次来源探测观察到的状态，不缓存；由 Android 适配层或外部查找函数提供。 */
enum class ResourceObservationState {
    PRESENT,
    DELETED,
    NOT_FOUND,
    TRASHED,
    PERMISSION_DENIED,
    UNAVAILABLE,
    INVALID_URI,
    UNKNOWN,
}

/**
 * 来源探测快照。
 *
 * modifiedAt/sizeBytes/version 用于判断资源是否已变化；durationMs 是媒体总时长（毫秒），
 * 用于校验请求片段的 startMs/endMs 是否越界。字段未知时保留 null。
 */
data class ResourceObservation(
    val state: ResourceObservationState,
    val modifiedAt: Long? = null,
    val sizeBytes: Long? = null,
    val version: String? = null,
    val durationMs: Long? = null,
    val readable: Boolean = true,
    val retryable: Boolean = false,
)

/** 来源探测函数；实现可以是真实 Android 接口，也可以是测试替身。 */
fun interface ResourceProber {
    fun probe(input: ResourceInput): ResourceObservation
}

/**
 * 外部数据查找函数，用于通知历史等不属于 Android 公共提供程序的数据。
 * 返回 null 表示交给后续内置探测继续处理。
 */
fun interface ResourceLookup {
    fun lookup(input: ResourceInput): ResourceObservation?
}

/** 权限检查函数；与来源探测分离，便于区分无权限与资源删除。 */
fun interface ResourcePermissionChecker {
    fun isGranted(input: ResourceInput): Boolean
}

/** 默认不设权限门槛，仅用于纯逻辑测试或调用方已完成授权判断的场景。 */
object AllowAllResourcePermissions : ResourcePermissionChecker {
    override fun isGranted(input: ResourceInput): Boolean = true
}

/** 候选过滤的输入：保留调用方的原始排名条目及其资源引用。 */
data class RankedCandidate<T>(
    val value: T,
    val resource: ResourceInput,
)

/** 候选过滤结果：accepted 保持原排名；rejected 记录被跳过的校验结果，便于观察原因。 */
data class CandidateFilterResult<T>(
    val accepted: List<T>,
    val rejected: List<ResourceValidation>,
    val examined: Int,
    val exhausted: Boolean,
)
