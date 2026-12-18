package io.github.djasdh.hermes_go.offline.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ResourceValidityTest {
    private val fixedNow = 1_700_000_000_000L
    private val clock: () -> Long = { fixedNow }

    private fun input(
        sourceType: String = ResourceSourceTypes.IMAGE,
        sourceId: String = "src-1",
        uri: String? = "content://media/external_primary/images/media/1",
        version: String? = null,
        modifiedAt: Long? = null,
        sizeBytes: Long? = null,
        startMs: Long? = null,
        endMs: Long? = null,
    ) = ResourceInput(
        sourceType = sourceType,
        sourceId = sourceId,
        uri = uri,
        version = version,
        modifiedAt = modifiedAt,
        sizeBytes = sizeBytes,
        startMs = startMs,
        endMs = endMs,
    )

    private fun validatorFor(observation: ResourceObservation): ResourceValidator =
        ResourceValidator(
            prober = ResourceProber { observation },
            clock = clock,
        )

    @Test
    fun validResourcePassesAndChangedMetadataIsRejectedForReindex() {
        val observation = ResourceObservation(
            state = ResourceObservationState.PRESENT,
            modifiedAt = 1_000L,
            sizeBytes = 50L,
            version = "v1",
            durationMs = 5_000L,
            readable = true,
        )
        val validator = validatorFor(observation)

        val valid = validator.validate(
            input(modifiedAt = 1_000L, sizeBytes = 50L, version = "v1", startMs = 0L, endMs = 5_000L),
        )
        assertEquals("src-1", valid.sourceId)
        assertEquals(ResourceSourceTypes.IMAGE, valid.sourceType)
        assertEquals(ResourceStatus.VALID, valid.status)
        assertEquals(ResourceSuggestedAction.KEEP, valid.suggestedAction)
        assertEquals(true, valid.exists)
        assertEquals(false, valid.changed)
        assertTrue(valid.readable)
        assertTrue(valid.valid)
        assertFalse(valid.retryable)
        assertEquals(fixedNow, valid.checkedAt)

        val noBaseline = validator.validate(input())
        assertEquals(ResourceStatus.VALID, noBaseline.status)
        assertNull(noBaseline.changed)

        val sizeChanged = validator.validate(input(modifiedAt = 1_000L, sizeBytes = 51L))
        assertEquals(ResourceStatus.CHANGED, sizeChanged.status)
        assertEquals(ResourceSuggestedAction.REINDEX, sizeChanged.suggestedAction)
        assertEquals(true, sizeChanged.exists)
        assertEquals(true, sizeChanged.changed)
        assertTrue(sizeChanged.readable)
        assertFalse(sizeChanged.valid)
        assertFalse(sizeChanged.retryable)

        val timeChanged = validator.validate(input(modifiedAt = 1_001L))
        assertEquals(ResourceStatus.CHANGED, timeChanged.status)
        val versionChanged = validator.validate(input(version = "v2"))
        assertEquals(ResourceStatus.CHANGED, versionChanged.status)
    }

    @Test
    fun distinctObservationStatesAndPermissionDenialMapToDistinctStatuses() {
        val base = input()

        val deleted = validatorFor(ResourceObservation(ResourceObservationState.DELETED, readable = false))
            .validate(base)
        assertEquals(ResourceStatus.DELETED, deleted.status)
        assertEquals(ResourceSuggestedAction.REMOVE, deleted.suggestedAction)
        assertEquals(false, deleted.exists)
        assertNull(deleted.changed)
        assertFalse(deleted.readable)
        assertFalse(deleted.valid)
        assertFalse(deleted.retryable)

        val notFound = validatorFor(ResourceObservation(ResourceObservationState.NOT_FOUND, readable = false))
            .validate(base)
        assertEquals(ResourceStatus.NOT_FOUND, notFound.status)
        assertEquals(ResourceSuggestedAction.REMOVE, notFound.suggestedAction)
        assertEquals(false, notFound.exists)

        val trashed = validatorFor(ResourceObservation(ResourceObservationState.TRASHED, readable = false))
            .validate(base)
        assertEquals(ResourceStatus.TRASHED, trashed.status)
        assertEquals(ResourceSuggestedAction.REMOVE, trashed.suggestedAction)
        assertEquals(true, trashed.exists)
        assertFalse(trashed.readable)

        val unavailable = validatorFor(
            ResourceObservation(ResourceObservationState.UNAVAILABLE, readable = false, retryable = true),
        ).validate(base)
        assertEquals(ResourceStatus.UNAVAILABLE, unavailable.status)
        assertEquals(ResourceSuggestedAction.RETRY, unavailable.suggestedAction)
        assertNull(unavailable.exists)
        assertFalse(unavailable.readable)
        assertTrue(unavailable.retryable)

        val unknown = validatorFor(
            ResourceObservation(ResourceObservationState.UNKNOWN, readable = false, retryable = false),
        ).validate(base)
        assertEquals(ResourceStatus.UNKNOWN, unknown.status)
        assertEquals(ResourceSuggestedAction.RECHECK, unknown.suggestedAction)
        assertNull(unknown.exists)
        assertFalse(unknown.retryable)

        val deniedObservation = validatorFor(
            ResourceObservation(ResourceObservationState.PERMISSION_DENIED, readable = false),
        ).validate(base)
        assertEquals(ResourceStatus.PERMISSION_DENIED, deniedObservation.status)
        assertEquals(ResourceSuggestedAction.REQUEST_PERMISSION, deniedObservation.suggestedAction)
        assertFalse(deniedObservation.retryable)

        val invalidUriObservation = validatorFor(
            ResourceObservation(ResourceObservationState.INVALID_URI, readable = false),
        ).validate(base)
        assertEquals(ResourceStatus.INVALID_URI, invalidUriObservation.status)
        assertEquals(ResourceSuggestedAction.REMOVE, invalidUriObservation.suggestedAction)

        // 探测到记录存在但不可读，不能当成删除。
        val unreadable = validatorFor(
            ResourceObservation(ResourceObservationState.PRESENT, readable = false),
        ).validate(base)
        assertEquals(ResourceStatus.PERMISSION_DENIED, unreadable.status)
        assertEquals(true, unreadable.exists)
        assertFalse(unreadable.readable)

        var probed = false
        val deniedByPermission = ResourceValidator(
            prober = ResourceProber {
                probed = true
                ResourceObservation(ResourceObservationState.PRESENT)
            },
            permissions = ResourcePermissionChecker { false },
            clock = clock,
        ).validate(base)
        assertEquals(ResourceStatus.PERMISSION_DENIED, deniedByPermission.status)
        assertNull(deniedByPermission.exists)
        assertFalse(deniedByPermission.readable)
        assertFalse(deniedByPermission.retryable)
        assertFalse(probed)
    }

    @Test
    fun invalidInputsAreRejectedBeforeProbing() {
        var calls = 0
        val validator = ResourceValidator(
            prober = ResourceProber {
                calls++
                ResourceObservation(ResourceObservationState.PRESENT, readable = true)
            },
            clock = clock,
        )

        val remote = validator.validate(input(uri = "https://example.com/a.jpg"))
        assertEquals(ResourceStatus.INVALID_URI, remote.status)
        assertEquals(ResourceSuggestedAction.REMOVE, remote.suggestedAction)
        assertNull(remote.exists)
        assertFalse(remote.valid)
        assertEquals(0, calls)
        assertEquals(ResourceStatus.INVALID_URI, validator.validate(input(uri = " ")).status)
        assertEquals(ResourceStatus.INVALID_URI, validator.validate(input(uri = null)).status)
        assertEquals(
            ResourceStatus.INVALID_URI,
            validator.validate(input(sourceType = ResourceSourceTypes.DOCUMENT, uri = "file:///tmp/a.pdf")).status,
        )
        assertEquals(
            ResourceStatus.INVALID_URI,
            validator.validate(
                input(
                    sourceType = ResourceSourceTypes.CALENDAR,
                    sourceId = "1",
                    uri = "http://example.com/event",
                ),
            ).status,
        )
        assertEquals(
            ResourceStatus.INVALID_URI,
            validator.validate(
                input(sourceType = ResourceSourceTypes.LOCAL_FILE, sourceId = "relative/path", uri = null),
            ).status,
        )
        assertEquals(0, calls)

        // 本地文件可不传 URI，而用绝对路径 sourceId。
        val local = validator.validate(
            input(sourceType = ResourceSourceTypes.LOCAL_FILE, sourceId = "/tmp/a.bin", uri = null),
        )
        assertEquals(ResourceStatus.VALID, local.status)
        assertEquals(1, calls)

        calls = 0
        for (bad in listOf(
            input(startMs = -1L, endMs = 10L),
            input(startMs = 10L, endMs = 0L),
            input(startMs = 10L, endMs = 10L),
            input(startMs = 20L, endMs = 10L),
            input(startMs = null, endMs = 0L),
        )) {
            val result = validator.validate(bad)
            assertEquals(ResourceStatus.INVALID_RANGE, result.status)
            assertEquals(ResourceSuggestedAction.REINDEX, result.suggestedAction)
            assertNull(result.exists)
            assertFalse(result.valid)
        }
        assertEquals(0, calls)

        val withDuration = validatorFor(
            ResourceObservation(ResourceObservationState.PRESENT, durationMs = 1_000L, readable = true),
        )
        val beyond = withDuration.validate(input(endMs = 1_001L))
        assertEquals(ResourceStatus.INVALID_RANGE, beyond.status)
        assertEquals(true, beyond.exists)
        assertTrue(beyond.readable)
        assertFalse(beyond.valid)
        assertEquals(ResourceStatus.VALID, withDuration.validate(input(startMs = 0L, endMs = 1_000L)).status)
        assertEquals(ResourceStatus.INVALID_RANGE, withDuration.validate(input(startMs = 1_000L)).status)

        calls = 0
        val unknownType = validator.validate(input(sourceType = "cloud", uri = null))
        assertEquals(ResourceStatus.UNKNOWN, unknownType.status)
        assertEquals(ResourceSuggestedAction.RECHECK, unknownType.suggestedAction)
        assertNull(unknownType.exists)
        assertFalse(unknownType.valid)
        assertFalse(unknownType.retryable)
        val blankId = validator.validate(input(sourceId = " "))
        assertEquals(ResourceStatus.UNKNOWN, blankId.status)
        assertEquals(0, calls)
    }

    @Test
    fun uriRulesAcceptSupportedLocalSourceTypesAndRejectRemoteSchemes() {
        val validator = validatorFor(ResourceObservation(ResourceObservationState.PRESENT, readable = true))
        val supported = listOf(
            input(sourceType = ResourceSourceTypes.IMAGE, uri = "content://media/external_primary/images/media/1"),
            input(sourceType = ResourceSourceTypes.VIDEO, uri = "content://media/external_primary/video/media/1"),
            input(sourceType = ResourceSourceTypes.AUDIO, uri = "content://media/external_primary/audio/media/1"),
            input(
                sourceType = ResourceSourceTypes.CALENDAR,
                sourceId = "1",
                uri = "content://com.android.calendar/events/1",
            ),
            input(
                sourceType = ResourceSourceTypes.CONTACT,
                sourceId = "lookup-key",
                uri = "content://com.android.contacts/contacts/lookup/lookup-key",
            ),
            input(sourceType = ResourceSourceTypes.NOTIFICATION, sourceId = "n1", uri = null),
            input(sourceType = ResourceSourceTypes.LOCAL_FILE, sourceId = "f", uri = "file:///tmp/a.bin"),
            input(
                sourceType = ResourceSourceTypes.DOCUMENT,
                uri = "content://com.android.providers.downloads.documents/document/1",
            ),
        )
        for (item in supported) {
            assertEquals(item.sourceType, ResourceStatus.VALID, validator.validate(item).status)
        }
        for (bad in listOf("http://x/a", "https://x/a", "ftp://x/a", "content://", "file://", "//host/a")) {
            assertEquals(bad, ResourceStatus.INVALID_URI, validator.validate(input(uri = bad)).status)
        }
        assertEquals(
            ResourceStatus.VALID,
            validator.validate(input(sourceType = ResourceSourceTypes.LOCAL_FILE, uri = "/tmp/a.bin")).status,
        )
        assertEquals(
            ResourceStatus.INVALID_URI,
            validator.validate(
                input(sourceType = ResourceSourceTypes.LOCAL_FILE, uri = "content://media/x/1"),
            ).status,
        )
    }

    @Test
    fun batchPreservesOrderAndIsolatesSingleFailureOrException() {
        val inputs = listOf(
            input(sourceId = "a"),
            input(sourceId = "b"),
            input(sourceId = "c"),
            input(sourceId = "d"),
        )
        val validator = ResourceValidator(
            prober = ResourceProber { value ->
                when (value.sourceId) {
                    "a" -> ResourceObservation(ResourceObservationState.PRESENT, readable = true)
                    "b" -> throw IllegalStateException("provider crashed")
                    "c" -> throw SecurityException("revoked")
                    else -> ResourceObservation(ResourceObservationState.NOT_FOUND, readable = false)
                }
            },
            clock = clock,
        )
        val results = validator.validateBatch(inputs)
        assertEquals(listOf("a", "b", "c", "d"), results.map { it.sourceId })
        assertEquals(
            listOf(
                ResourceStatus.VALID,
                ResourceStatus.UNAVAILABLE,
                ResourceStatus.PERMISSION_DENIED,
                ResourceStatus.NOT_FOUND,
            ),
            results.map { it.status },
        )
        assertTrue(results[1].retryable)
        assertEquals(ResourceSuggestedAction.RETRY, results[1].suggestedAction)
        assertFalse(results[2].retryable)
        assertEquals(ResourceSuggestedAction.REQUEST_PERMISSION, results[2].suggestedAction)
        assertTrue(results.all { it.checkedAt == fixedNow })

        val singleFailure = validator.validate(input(sourceId = "b"))
        assertEquals(ResourceStatus.UNAVAILABLE, singleFailure.status)
        assertTrue(singleFailure.retryable)
        assertNull(singleFailure.exists)
        assertFalse(singleFailure.readable)
    }

    @Test
    fun externalLookupCanHandleNotificationAndFallsBackWhenReturningNull() {
        val lookup = ResourceLookup { value ->
            if (value.sourceType == ResourceSourceTypes.NOTIFICATION) {
                ResourceObservation(ResourceObservationState.PRESENT, modifiedAt = 50L, readable = true)
            } else {
                null
            }
        }
        var probeCalls = 0
        val validator = ResourceValidator(
            prober = ResourceProber {
                probeCalls++
                ResourceObservation(ResourceObservationState.PRESENT, modifiedAt = 50L, readable = true)
            },
            externalLookup = lookup,
            clock = clock,
        )
        val notification = validator.validate(
            input(sourceType = ResourceSourceTypes.NOTIFICATION, sourceId = "n1", uri = null),
        )
        assertEquals(ResourceStatus.VALID, notification.status)
        assertEquals(0, probeCalls)

        val image = validator.validate(input(modifiedAt = 50L))
        assertEquals(ResourceStatus.VALID, image.status)
        assertEquals(1, probeCalls)
    }

    @Test
    fun existsAndCanReadReflectObservationWithoutTreatingChangeAsUnreadable() {
        val observations = ArrayDeque<ResourceObservation>()
        val validator = ResourceValidator(
            prober = ResourceProber { observations.removeFirst() },
            clock = clock,
        )
        fun check(observation: ResourceObservation, value: ResourceInput = input()): Pair<Boolean?, Boolean> {
            // exists 与 canRead 各自独立探测一次，不共享缓存。
            observations.addLast(observation)
            observations.addLast(observation)
            return validator.exists(value) to validator.canRead(value)
        }

        assertEquals(true to true, check(ResourceObservation(ResourceObservationState.PRESENT, readable = true)))
        // 大小变化只影响 changed，不使可读内容失效。
        assertEquals(
            true to true,
            check(
                ResourceObservation(ResourceObservationState.PRESENT, readable = true, sizeBytes = 999L),
                input(sizeBytes = 1L),
            ),
        )
        assertEquals(true to false, check(ResourceObservation(ResourceObservationState.PRESENT, readable = false)))
        assertEquals(true to false, check(ResourceObservation(ResourceObservationState.TRASHED, readable = false)))
        assertEquals(false to false, check(ResourceObservation(ResourceObservationState.DELETED, readable = false)))
        assertEquals(false to false, check(ResourceObservation(ResourceObservationState.NOT_FOUND, readable = false)))
        assertEquals(
            null to false,
            check(ResourceObservation(ResourceObservationState.UNAVAILABLE, readable = false, retryable = true)),
        )
        assertEquals(
            null to false,
            check(ResourceObservation(ResourceObservationState.PERMISSION_DENIED, readable = false)),
        )
        assertEquals(
            true to false,
            check(
                ResourceObservation(ResourceObservationState.PRESENT, readable = true, durationMs = 100L),
                input(endMs = 101L),
            ),
        )

        val denied = ResourceValidator(
            prober = ResourceProber { ResourceObservation(ResourceObservationState.PRESENT) },
            permissions = ResourcePermissionChecker { false },
            clock = clock,
        )
        assertNull(denied.exists(input()))
        assertFalse(denied.canRead(input()))

        observations.addLast(ResourceObservation(ResourceObservationState.PRESENT, readable = true))
        assertFalse(validator.canRead(input(startMs = 10L, endMs = 10L)))
        observations.addLast(ResourceObservation(ResourceObservationState.PRESENT, readable = true))
        assertNull(validator.exists(input(startMs = 10L, endMs = 10L)))

        val unreachable = ResourceValidator(prober = ResourceProber { error("不应探测非法 URI") }, clock = clock)
        assertNull(unreachable.exists(input(uri = "http://example.com/a")))
        assertNull(unreachable.exists(input(sourceType = "unknown", uri = null)))
        assertFalse(unreachable.canRead(input(uri = "http://example.com/a")))
    }

    @Test
    fun filterValidKeepsOnlyValidResultsAndCandidateFilterStopsAtLimitOrExhaustion() {
        val validator = validatorFor(ResourceObservation(ResourceObservationState.PRESENT, readable = true))
        val results = listOf(
            ResourceValidation(
                "image", "a", ResourceStatus.VALID, ResourceSuggestedAction.KEEP,
                true, false, true, true, false, fixedNow,
            ),
            ResourceValidation(
                "image", "b", ResourceStatus.CHANGED, ResourceSuggestedAction.REINDEX,
                true, true, true, false, false, fixedNow,
            ),
            ResourceValidation(
                "image", "c", ResourceStatus.DELETED, ResourceSuggestedAction.REMOVE,
                false, null, false, false, false, fixedNow,
            ),
            ResourceValidation(
                "image", "d", ResourceStatus.PERMISSION_DENIED, ResourceSuggestedAction.REQUEST_PERMISSION,
                null, null, false, false, false, fixedNow,
            ),
            ResourceValidation(
                "image", "e", ResourceStatus.UNAVAILABLE, ResourceSuggestedAction.RETRY,
                null, null, false, false, true, fixedNow,
            ),
        )
        assertEquals(listOf("a"), validator.filterValid(results).map { it.sourceId })
        assertTrue(validator.filterValid(emptyList()).isEmpty())

        val ranked = listOf(
            RankedCandidate("gone", input(sourceId = "gone")),
            RankedCandidate("good1", input(sourceId = "good1", sizeBytes = 10L)),
            RankedCandidate(
                "denied",
                input(sourceType = ResourceSourceTypes.NOTIFICATION, sourceId = "denied", uri = null),
            ),
            RankedCandidate("changed", input(sourceId = "changed", sizeBytes = 10L)),
            RankedCandidate("good2", input(sourceId = "good2", sizeBytes = 10L)),
            RankedCandidate("good3", input(sourceId = "good3", sizeBytes = 10L)),
        )
        var probeCalls = 0
        val filter = ResourceValidator(
            prober = ResourceProber { value ->
                probeCalls++
                when (value.sourceId) {
                    "gone" -> ResourceObservation(ResourceObservationState.DELETED, readable = false)
                    "changed" -> ResourceObservation(
                        ResourceObservationState.PRESENT,
                        sizeBytes = 99L,
                        readable = true,
                    )
                    else -> ResourceObservation(
                        ResourceObservationState.PRESENT,
                        sizeBytes = 10L,
                        readable = true,
                    )
                }
            },
            permissions = ResourcePermissionChecker { it.sourceId != "denied" },
            clock = clock,
        )

        val first = filter.filterValid(ranked, limit = 2)
        assertEquals(listOf("good1", "good2"), first.accepted)
        assertEquals(
            listOf(
                ResourceStatus.DELETED,
                ResourceStatus.PERMISSION_DENIED,
                ResourceStatus.CHANGED,
            ),
            first.rejected.map { it.status },
        )
        assertEquals(5, first.examined)
        assertFalse(first.exhausted)
        assertEquals(4, probeCalls) // 无权限项不探测；收满 2 条后不再校验 good3。

        val all = filter.filterValid(ranked, limit = 10)
        assertEquals(listOf("good1", "good2", "good3"), all.accepted)
        assertEquals(6, all.examined)
        assertTrue(all.exhausted)
        assertEquals(
            listOf(
                ResourceStatus.DELETED,
                ResourceStatus.PERMISSION_DENIED,
                ResourceStatus.CHANGED,
            ),
            all.rejected.map { it.status },
        )

        assertThrows(IllegalArgumentException::class.java) { filter.filterValid(ranked, limit = 0) }
        assertThrows(IllegalArgumentException::class.java) { filter.filterValid(ranked, limit = -1) }
        val empty = filter.filterValid(emptyList<RankedCandidate<String>>(), limit = 2)
        assertTrue(empty.accepted.isEmpty())
        assertTrue(empty.rejected.isEmpty())
        assertEquals(0, empty.examined)
        assertTrue(empty.exhausted)
    }
}
