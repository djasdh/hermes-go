package io.github.djasdh.hermes_go.offline.media

/** 资源 URI 的静态校验：仅接受本地授权资源，拒绝远程 scheme、空白和缺失的必需 URI。 */
internal object ResourceUriRules {
    fun problem(input: ResourceInput): String? {
        val raw = input.uri
        if (raw != null) {
            if (raw.isBlank() || raw != raw.trim()) return ResourceStatus.INVALID_URI
            if (!allowed(input.sourceType, raw)) return ResourceStatus.INVALID_URI
            return null
        }
        if (requiresUri(input.sourceType)) return ResourceStatus.INVALID_URI
        if (input.sourceType == ResourceSourceTypes.LOCAL_FILE && !isAbsoluteLocalPath(input.sourceId)) {
            return ResourceStatus.INVALID_URI
        }
        return null
    }

    private fun requiresUri(sourceType: String): Boolean = when (sourceType) {
        ResourceSourceTypes.IMAGE,
        ResourceSourceTypes.VIDEO,
        ResourceSourceTypes.AUDIO,
        ResourceSourceTypes.DOCUMENT -> true
        ResourceSourceTypes.LOCAL_FILE,
        ResourceSourceTypes.CALENDAR,
        ResourceSourceTypes.CONTACT,
        ResourceSourceTypes.NOTIFICATION -> false
        else -> true
    }

    private fun allowed(sourceType: String, raw: String): Boolean {
        if (raw.any { it.isWhitespace() }) return false
        if (raw.startsWith("/")) {
            return sourceType == ResourceSourceTypes.LOCAL_FILE && isAbsoluteLocalPath(raw)
        }
        return when (sourceType) {
            ResourceSourceTypes.IMAGE,
            ResourceSourceTypes.VIDEO,
            ResourceSourceTypes.AUDIO -> isValidContentUri(raw) || isValidFileUri(raw)
            ResourceSourceTypes.DOCUMENT -> isValidContentUri(raw)
            ResourceSourceTypes.LOCAL_FILE -> isValidFileUri(raw)
            ResourceSourceTypes.CALENDAR,
            ResourceSourceTypes.CONTACT,
            ResourceSourceTypes.NOTIFICATION -> isValidContentUri(raw) || isValidFileUri(raw)
            else -> false
        }
    }

    private fun isAbsoluteLocalPath(raw: String): Boolean =
        raw.length > 1 && raw.startsWith("/")

    private fun isValidContentUri(raw: String): Boolean {
        if (!raw.startsWith("content://")) return false
        val authority = raw.removePrefix("content://")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
        return authority.isNotBlank()
    }

    private fun isValidFileUri(raw: String): Boolean {
        if (!raw.startsWith("file:")) return false
        val path = raw.removePrefix("file:").trimStart('/')
        return path.isNotBlank()
    }
}

/** 媒体片段范围的静态与时长校验；区间为左闭右开。 */
internal object ResourceRangeRules {
    fun syntaxInvalid(input: ResourceInput): Boolean {
        val start = input.startMs
        val end = input.endMs
        if (start != null && start < 0L) return true
        if (end != null && end <= 0L) return true
        if (start != null && end != null && end <= start) return true
        return false
    }

    fun exceedsDuration(input: ResourceInput, durationMs: Long?): Boolean {
        if (durationMs == null || durationMs < 0L) return false
        val start = input.startMs
        val end = input.endMs
        if (start == null && end == null) return false
        if (durationMs == 0L) return true
        if (start != null && start >= durationMs) return true
        if (end != null && end > durationMs) return true
        return false
    }
}

/**
 * 资源有效性校验器（M10 的 validate / validateBatch / exists / canRead / filterValid）。
 *
 * 无内部状态：每次调用依赖显式传入的 prober、权限检查、外部查找函数与时钟，不缓存结果，
 * 也不直接读写向量库。Android 场景可通过 [androidResourceValidator] 使用真实系统接口。
 */
class ResourceValidator(
    private val prober: ResourceProber,
    private val permissions: ResourcePermissionChecker = AllowAllResourcePermissions,
    private val externalLookup: ResourceLookup? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    /** 校验单条资源；来源错误与探测异常都会转成可区分的状态，而不是向外抛出。 */
    fun validate(input: ResourceInput): ResourceValidation {
        val checkedAt = now()
        return try {
            if (baseInvalid(input)) {
                return result(input, ResourceStatus.UNKNOWN, ResourceSuggestedAction.RECHECK, checkedAt, null, null, false, false)
            }
            ResourceUriRules.problem(input)?.let {
                return result(input, ResourceStatus.INVALID_URI, ResourceSuggestedAction.REMOVE, checkedAt, null, null, false, false)
            }
            if (ResourceRangeRules.syntaxInvalid(input)) {
                return result(input, ResourceStatus.INVALID_RANGE, ResourceSuggestedAction.REINDEX, checkedAt, null, null, false, false)
            }
            when (val outcome = observe(input)) {
                is ObservationOutcome.Success -> fromObservation(input, outcome.observation, checkedAt)
                is ObservationOutcome.Failure -> failureResult(input, outcome.status, checkedAt, outcome.retryable)
            }
        } catch (_: SecurityException) {
            failureResult(input, ResourceStatus.PERMISSION_DENIED, checkedAt, false)
        } catch (_: Exception) {
            failureResult(input, ResourceStatus.UNAVAILABLE, checkedAt, true)
        }
    }

    /** 批量校验保持输入顺序；单条探测抛错只影响该条，不影响其余条目。 */
    fun validateBatch(inputs: List<ResourceInput>): List<ResourceValidation> {
        val results = ArrayList<ResourceValidation>(inputs.size)
        for (input in inputs) {
            results += try {
                validate(input)
            } catch (_: Exception) {
                failureResult(input, ResourceStatus.UNAVAILABLE, now(), true)
            }
        }
        return results
    }

    /**
     * 是否确认资源存在：确认存在返回 true，确认不存在返回 false，无法判断（无权限、不可用、
     * 未知来源、非法 URI 等）返回 null，与 [validate] 的 exists 字段保持一致。
     */
    fun exists(input: ResourceInput): Boolean? = validate(input).exists

    /** 当前是否能读取资源内容；元数据变化但内容可读时仍返回 true。 */
    fun canRead(input: ResourceInput): Boolean {
        if (baseInvalid(input)) return false
        if (ResourceUriRules.problem(input) != null) return false
        if (ResourceRangeRules.syntaxInvalid(input)) return false
        val outcome = observe(input)
        if (outcome !is ObservationOutcome.Success) return false
        val observation = outcome.observation
        if (observation.state != ResourceObservationState.PRESENT) return false
        if (!observation.readable) return false
        if (ResourceRangeRules.exceedsDuration(input, observation.durationMs)) return false
        return true
    }

    /** 仅保留 VALID 结果；其他状态全部跳过。 */
    fun filterValid(results: List<ResourceValidation>): List<ResourceValidation> =
        results.filter { it.valid && it.status == ResourceStatus.VALID }

    /**
     * 按原排名逐条校验候选，持续跳过无效项，直到收集到 limit 条有效结果或候选耗尽。
     *
     * 不直接操作向量库；调用方可拿候选列表与已保存的资源引用独立调用。返回的 accepted
     * 保持排名顺序，examined 为实际校验条数；未凑满 limit 时 exhausted 为 true。
     */
    fun <T> filterValid(candidates: List<RankedCandidate<T>>, limit: Int): CandidateFilterResult<T> {
        if (limit <= 0) throw IllegalArgumentException("limit 必须大于 0")
        val accepted = ArrayList<T>()
        val rejected = ArrayList<ResourceValidation>()
        var examined = 0
        for (candidate in candidates) {
            if (accepted.size >= limit) break
            val validation = validate(candidate.resource)
            examined++
            if (validation.valid && validation.status == ResourceStatus.VALID) {
                accepted += candidate.value
            } else {
                rejected += validation
            }
        }
        return CandidateFilterResult(
            accepted = accepted,
            rejected = rejected,
            examined = examined,
            exhausted = accepted.size < limit,
        )
    }

    private sealed interface ObservationOutcome {
        data class Success(val observation: ResourceObservation) : ObservationOutcome
        data class Failure(val status: String, val retryable: Boolean = false) : ObservationOutcome
    }

    private fun observe(input: ResourceInput): ObservationOutcome {
        return try {
            if (!permissions.isGranted(input)) {
                return ObservationOutcome.Failure(ResourceStatus.PERMISSION_DENIED)
            }
            val observation = externalLookup?.lookup(input) ?: prober.probe(input)
            ObservationOutcome.Success(observation)
        } catch (_: SecurityException) {
            ObservationOutcome.Failure(ResourceStatus.PERMISSION_DENIED)
        } catch (_: Exception) {
            ObservationOutcome.Failure(ResourceStatus.UNAVAILABLE, retryable = true)
        }
    }

    private fun baseInvalid(input: ResourceInput): Boolean =
        input.sourceType.isBlank() ||
            input.sourceType !in ResourceSourceTypes.ALL ||
            input.sourceId.isBlank()

    private fun fromObservation(
        input: ResourceInput,
        observation: ResourceObservation,
        checkedAt: Long,
    ): ResourceValidation {
        return when (observation.state) {
            ResourceObservationState.PRESENT -> {
                if (!observation.readable) {
                    return result(
                        input,
                        ResourceStatus.PERMISSION_DENIED,
                        ResourceSuggestedAction.REQUEST_PERMISSION,
                        checkedAt,
                        exists = true,
                        changed = null,
                        readable = false,
                        retryable = false,
                    )
                }
                val changed = detectChanged(input, observation)
                if (ResourceRangeRules.exceedsDuration(input, observation.durationMs)) {
                    return result(
                        input,
                        ResourceStatus.INVALID_RANGE,
                        ResourceSuggestedAction.REINDEX,
                        checkedAt,
                        exists = true,
                        changed = changed,
                        readable = true,
                        retryable = false,
                    )
                }
                if (changed == true) {
                    return result(
                        input,
                        ResourceStatus.CHANGED,
                        ResourceSuggestedAction.REINDEX,
                        checkedAt,
                        exists = true,
                        changed = true,
                        readable = true,
                        retryable = false,
                    )
                }
                result(
                    input,
                    ResourceStatus.VALID,
                    ResourceSuggestedAction.KEEP,
                    checkedAt,
                    exists = true,
                    changed = changed,
                    readable = true,
                    retryable = false,
                )
            }
            ResourceObservationState.DELETED -> result(
                input,
                ResourceStatus.DELETED,
                ResourceSuggestedAction.REMOVE,
                checkedAt,
                exists = false,
                changed = null,
                readable = false,
                retryable = false,
            )
            ResourceObservationState.NOT_FOUND -> result(
                input,
                ResourceStatus.NOT_FOUND,
                ResourceSuggestedAction.REMOVE,
                checkedAt,
                exists = false,
                changed = null,
                readable = false,
                retryable = false,
            )
            ResourceObservationState.TRASHED -> result(
                input,
                ResourceStatus.TRASHED,
                ResourceSuggestedAction.REMOVE,
                checkedAt,
                exists = true,
                changed = null,
                readable = false,
                retryable = false,
            )
            ResourceObservationState.PERMISSION_DENIED ->
                failureResult(input, ResourceStatus.PERMISSION_DENIED, checkedAt, false)
            ResourceObservationState.UNAVAILABLE ->
                failureResult(input, ResourceStatus.UNAVAILABLE, checkedAt, true)
            ResourceObservationState.INVALID_URI ->
                failureResult(input, ResourceStatus.INVALID_URI, checkedAt, false)
            ResourceObservationState.UNKNOWN -> result(
                input,
                ResourceStatus.UNKNOWN,
                ResourceSuggestedAction.RECHECK,
                checkedAt,
                exists = null,
                changed = null,
                readable = false,
                retryable = observation.retryable,
            )
        }
    }

    /** 只要可比较的元数据存在差异即判为变化；没有任何可比较字段时 changed 为 null。 */
    private fun detectChanged(input: ResourceInput, observation: ResourceObservation): Boolean? {
        var compared = false
        var changed = false
        if (input.modifiedAt != null && observation.modifiedAt != null) {
            compared = true
            if (input.modifiedAt != observation.modifiedAt) changed = true
        }
        if (input.sizeBytes != null && observation.sizeBytes != null) {
            compared = true
            if (input.sizeBytes != observation.sizeBytes) changed = true
        }
        if (input.version != null && observation.version != null) {
            compared = true
            if (input.version != observation.version) changed = true
        }
        return if (compared) changed else null
    }

    private fun failureResult(
        input: ResourceInput,
        status: String,
        checkedAt: Long,
        retryable: Boolean,
    ): ResourceValidation = when (status) {
        ResourceStatus.PERMISSION_DENIED -> result(
            input,
            status,
            ResourceSuggestedAction.REQUEST_PERMISSION,
            checkedAt,
            exists = null,
            changed = null,
            readable = false,
            retryable = false,
        )
        ResourceStatus.UNAVAILABLE -> result(
            input,
            status,
            ResourceSuggestedAction.RETRY,
            checkedAt,
            exists = null,
            changed = null,
            readable = false,
            retryable = true,
        )
        ResourceStatus.INVALID_URI -> result(
            input,
            status,
            ResourceSuggestedAction.REMOVE,
            checkedAt,
            exists = null,
            changed = null,
            readable = false,
            retryable = false,
        )
        ResourceStatus.INVALID_RANGE -> result(
            input,
            status,
            ResourceSuggestedAction.REINDEX,
            checkedAt,
            exists = null,
            changed = null,
            readable = false,
            retryable = false,
        )
        else -> result(
            input,
            status,
            ResourceSuggestedAction.RECHECK,
            checkedAt,
            exists = null,
            changed = null,
            readable = false,
            retryable = retryable,
        )
    }

    private fun result(
        input: ResourceInput,
        status: String,
        action: String,
        checkedAt: Long,
        exists: Boolean?,
        changed: Boolean?,
        readable: Boolean,
        retryable: Boolean,
    ): ResourceValidation = ResourceValidation(
        sourceType = input.sourceType,
        sourceId = input.sourceId,
        status = status,
        suggestedAction = action,
        exists = exists,
        changed = changed,
        readable = readable,
        valid = status == ResourceStatus.VALID,
        retryable = retryable,
        checkedAt = checkedAt,
    )

    private fun now(): Long = try {
        clock()
    } catch (_: Exception) {
        0L
    }
}
