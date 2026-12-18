package io.github.djasdh.hermes_go.offline.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaRulesTest {
    private fun item(
        id: String,
        type: String = MediaItemType.IMAGE,
        displayName: String? = id,
        takenAt: Long? = null,
        addedAt: Long? = null,
        modifiedAt: Long? = null,
        sizeBytes: Long? = null,
        durationMs: Long? = null,
    ) = MediaItem(
        id = id,
        uri = "content://media/external_primary/${if (type == MediaItemType.IMAGE) "images" else "video"}/media/1",
        type = type,
        displayName = displayName,
        mimeType = if (type == MediaItemType.IMAGE) "image/jpeg" else "video/mp4",
        albumId = null,
        albumName = null,
        version = mediaVersion(modifiedAt, sizeBytes),
        width = 100,
        height = 100,
        rotationDegrees = 0,
        sizeBytes = sizeBytes,
        durationMs = durationMs,
        takenAt = takenAt,
        addedAt = addedAt,
        modifiedAt = modifiedAt,
    )

    @Test
    fun accessLevelsDistinguishFullPartialDeniedAndLegacyVersions() {
        val none = emptySet<String>()
        fun has(granted: Set<String>): (String) -> Boolean = { it in granted }

        assertEquals(MediaAccess.DENIED, MediaAccessRules.resolve(34, has(none), MediaKind.IMAGE))
        val partial = setOf(MediaPermissionNames.READ_MEDIA_VISUAL_USER_SELECTED)
        assertEquals(MediaAccess.PARTIAL, MediaAccessRules.resolve(34, has(partial), MediaKind.IMAGE))
        assertEquals(MediaAccess.PARTIAL, MediaAccessRules.resolve(34, has(partial), MediaKind.VIDEO))
        // Android 13 还没有部分照片访问，只有选中权限时必须报告拒绝。
        assertEquals(MediaAccess.DENIED, MediaAccessRules.resolve(33, has(partial), MediaKind.IMAGE))

        val fullImage = partial + MediaPermissionNames.READ_MEDIA_IMAGES
        assertEquals(MediaAccess.FULL, MediaAccessRules.resolve(34, has(fullImage), MediaKind.IMAGE))
        assertEquals(MediaAccess.PARTIAL, MediaAccessRules.resolve(34, has(fullImage), MediaKind.VIDEO))

        val legacy = setOf(MediaPermissionNames.READ_EXTERNAL_STORAGE)
        assertEquals(MediaAccess.FULL, MediaAccessRules.resolve(32, has(legacy), MediaKind.VIDEO))
        assertEquals(MediaAccess.DENIED, MediaAccessRules.resolve(32, has(none), MediaKind.VIDEO))

        assertTrue(MediaAccessRules.audioGranted(33, has(setOf(MediaPermissionNames.READ_MEDIA_AUDIO))))
        assertFalse(MediaAccessRules.audioGranted(33, has(legacy)))
        assertTrue(MediaAccessRules.audioGranted(32, has(legacy)))
        assertFalse(MediaAccessRules.audioGranted(32, has(none)))
    }

    @Test
    fun mediaAndAlbumIdsRoundTripDistinguishVolumesAndRejectBadInput() {
        val imageId = MediaIds.encode(MediaItemType.IMAGE, "external_primary", 7L)
        assertEquals("image:external_primary:7", imageId)
        assertEquals(ParsedMediaId(MediaItemType.IMAGE, "external_primary", 7L), MediaIds.parse(imageId))
        assertTrue(imageId != MediaIds.encode(MediaItemType.IMAGE, "1234-5678", 7L))
        assertTrue(
            MediaIds.encode(MediaItemType.IMAGE, "external_primary", 7L) !=
                MediaIds.encode(MediaItemType.VIDEO, "external_primary", 7L),
        )
        for (bad in listOf(
            "",
            "image:external_primary",
            "image:external_primary:abc",
            "image:external_primary:0",
            "audio:external_primary:1",
            "image::1",
            "image:external_primary:1:extra",
        )) {
            assertThrows(MediaInvalidArgumentException::class.java) { MediaIds.parse(bad) }
        }
        assertThrows(MediaInvalidArgumentException::class.java) {
            MediaIds.encode(MediaItemType.IMAGE, "", 1L)
        }
        assertThrows(MediaInvalidArgumentException::class.java) {
            MediaIds.encode(MediaItemType.IMAGE, "v", 0L)
        }

        assertEquals("external_primary:100", MediaIds.encodeAlbum("external_primary", "100"))
        assertEquals(ParsedAlbumId("external_primary", "100"), MediaIds.parseAlbum("external_primary:100"))
        for (bad in listOf("", "100", ":100", "external_primary:", "a:b:c")) {
            assertThrows(MediaInvalidArgumentException::class.java) { MediaIds.parseAlbum(bad) }
        }
    }

    @Test
    fun queryNormalizationAcceptsValidInputAndConvertsModifiedAfterToSeconds() {
        val cursor = MediaCursor.encode(25)
        val normalized = MediaQueryRules.normalize(
            MediaQuery(
                types = listOf(MediaItemType.IMAGE, MediaItemType.IMAGE),
                mimeTypes = listOf("image/jpeg", "image/jpeg"),
                albumId = "external_primary:100",
                cursor = cursor,
                fromTime = 1_000L,
                toTime = 2_000L,
                modifiedAfter = 1_500L,
                limit = 10,
                sort = MediaSort.TAKEN_AT_DESC,
            ),
        )
        assertEquals(listOf(MediaItemType.IMAGE), normalized.types)
        assertEquals(listOf("image/jpeg"), normalized.mimeTypes)
        assertEquals(ParsedAlbumId("external_primary", "100"), normalized.album)
        assertEquals(25, normalized.offset)
        assertEquals(1_500L, normalized.modifiedAfter)
        assertEquals(MediaSortSpec(MediaSortField.TAKEN_AT, descending = true), normalized.sort)

        assertEquals(0L, MediaQueryRules.modifiedAfterSeconds(0L))
        assertEquals(2L, MediaQueryRules.modifiedAfterSeconds(1_500L))
        assertEquals(2L, MediaQueryRules.modifiedAfterSeconds(2_000L))
        assertEquals(3L, MediaQueryRules.modifiedAfterSeconds(2_001L))

        assertEquals(0, MediaCursor.decode(MediaCursor.encode(0)))
        assertEquals(123, MediaCursor.decode(MediaCursor.encode(123)))
    }

    @Test
    fun queryNormalizationRejectsInvalidParametersAndCursor() {
        assertThrows(MediaInvalidArgumentException::class.java) {
            MediaQueryRules.normalize(MediaQuery(limit = 0))
        }
        assertThrows(MediaInvalidArgumentException::class.java) {
            MediaQueryRules.normalize(MediaQuery(limit = -3))
        }
        assertThrows(MediaInvalidArgumentException::class.java) {
            MediaQueryRules.normalize(MediaQuery(types = listOf("audio")))
        }
        assertThrows(MediaInvalidArgumentException::class.java) {
            MediaQueryRules.normalize(MediaQuery(mimeTypes = listOf(" ")))
        }
        assertThrows(MediaInvalidArgumentException::class.java) {
            MediaQueryRules.normalize(MediaQuery(albumId = "bad-album-id"))
        }
        assertThrows(MediaInvalidArgumentException::class.java) {
            MediaQueryRules.normalize(MediaQuery(fromTime = -1L))
        }
        assertThrows(MediaInvalidArgumentException::class.java) {
            MediaQueryRules.normalize(MediaQuery(toTime = -1L))
        }
        assertThrows(MediaInvalidArgumentException::class.java) {
            MediaQueryRules.normalize(MediaQuery(fromTime = 2_000L, toTime = 1_000L))
        }
        assertThrows(MediaInvalidArgumentException::class.java) {
            MediaQueryRules.normalize(MediaQuery(modifiedAfter = -1L))
        }
        assertThrows(MediaInvalidArgumentException::class.java) {
            MediaQueryRules.normalize(MediaQuery(sort = "newest"))
        }
        assertThrows(MediaInvalidArgumentException::class.java) {
            MediaQueryRules.normalize(MediaQuery(sort = "takenAt"))
        }
        assertThrows(MediaInvalidArgumentException::class.java) {
            MediaQueryRules.normalize(MediaQuery(cursor = "not-valid-base64!!"))
        }
        assertThrows(MediaInvalidArgumentException::class.java) {
            MediaQueryRules.normalize(MediaQuery(cursor = ""))
        }
        assertThrows(MediaInvalidArgumentException::class.java) { MediaCursor.decode("AAAA") }
        assertThrows(MediaInvalidArgumentException::class.java) { MediaCursor.encode(-1) }
        // 空列表按“条件不允许任何值”处理，属于合法查询。
        assertTrue(MediaQueryRules.normalize(MediaQuery(types = emptyList())).types.isEmpty())
        assertEquals(emptyList<String>(), MediaQueryRules.normalize(MediaQuery(mimeTypes = emptyList())).mimeTypes)
        // 左闭右开允许空区间边界相等。
        assertEquals(1_000L, MediaQueryRules.normalize(MediaQuery(fromTime = 1_000L, toTime = 1_000L)).fromTime)
    }

    @Test
    fun mergePageSortsNullsLastUsesStableIdTieBreakAndPaginatesWithCursor() {
        val images = listOf(
            item("image:external_primary:2", takenAt = 200L, displayName = "B"),
            item("image:external_primary:1", takenAt = 100L, displayName = "a"),
        )
        val videos = listOf(
            item("video:external_primary:3", type = MediaItemType.VIDEO, takenAt = 300L, durationMs = 1_000L),
            item("video:external_primary:4", type = MediaItemType.VIDEO, takenAt = null, durationMs = 2_000L),
        )
        val desc = MediaSortSpec(MediaSortField.TAKEN_AT, descending = true)
        val firstPage = MediaPaging.mergePage(listOf(images, videos), desc, offset = 0, limit = 2)
        assertEquals(
            listOf("video:external_primary:3", "image:external_primary:2"),
            firstPage.items.map { it.id },
        )
        assertTrue(firstPage.hasMore)
        assertNotNull(firstPage.nextCursor)
        val nextOffset = MediaCursor.decode(firstPage.nextCursor!!)
        assertEquals(2, nextOffset)

        val secondPage = MediaPaging.mergePage(listOf(images, videos), desc, offset = nextOffset, limit = 2)
        assertEquals(
            listOf("image:external_primary:1", "video:external_primary:4"),
            secondPage.items.map { it.id },
        )
        assertFalse(secondPage.hasMore)
        assertNull(secondPage.nextCursor)

        val asc = MediaSortSpec(MediaSortField.TAKEN_AT, descending = false)
        val ascPage = MediaPaging.mergePage(listOf(images, videos), asc, offset = 0, limit = 10)
        assertEquals(
            listOf(
                "image:external_primary:1",
                "image:external_primary:2",
                "video:external_primary:3",
                "video:external_primary:4",
            ),
            ascPage.items.map { it.id },
        )

        // 相同字段值时按 id 文本升序；缺失值 desc/asc 都排在最后。
        val ties = listOf(
            item("image:external_primary:2", takenAt = 50L),
            item("image:external_primary:10", takenAt = 50L),
        )
        assertEquals(
            listOf("image:external_primary:10", "image:external_primary:2"),
            MediaPaging.mergePage(listOf(ties), desc, 0, 10).items.map { it.id },
        )
        val text = listOf(
            item("image:external_primary:1", displayName = "alpha"),
            item("image:external_primary:2", displayName = "Beta"),
            item("image:external_primary:3", displayName = null),
        )
        assertEquals(
            listOf("image:external_primary:1", "image:external_primary:2", "image:external_primary:3"),
            MediaPaging.mergePage(
                listOf(text),
                MediaSortSpec(MediaSortField.DISPLAY_NAME, descending = false),
                0,
                10,
            ).items.map { it.id },
        )

        val exhausted = MediaPaging.mergePage(listOf(images, videos), desc, offset = 10, limit = 2)
        assertTrue(exhausted.items.isEmpty())
        assertFalse(exhausted.hasMore)
        assertNull(exhausted.nextCursor)
        assertThrows(MediaInvalidArgumentException::class.java) {
            MediaPaging.mergePage(listOf(images), desc, -1, 2)
        }
        assertThrows(MediaInvalidArgumentException::class.java) {
            MediaPaging.mergePage(listOf(images), desc, 0, 0)
        }
    }

    @Test
    fun albumAggregatorCountsTypesPicksLatestCoverAndKeepsAlbumsSeparatedByVolume() {
        val rows = listOf(
            AlbumRow("primary", "10", "Camera", MediaItemType.IMAGE, "1", "uri-1", 1_000L),
            AlbumRow("primary", "10", "Camera", MediaItemType.VIDEO, "2", "uri-2", 3_000L),
            AlbumRow("primary", "10", "Camera", MediaItemType.IMAGE, "3", "uri-3", 2_000L),
            AlbumRow("sdcard", "10", "Camera", MediaItemType.IMAGE, "4", "uri-4", 5_000L),
            AlbumRow("primary", "20", null, MediaItemType.VIDEO, "5", "uri-5", 100L),
            AlbumRow("primary", "", null, MediaItemType.IMAGE, "6", "uri-6", 9_000L),
        )
        val albums = AlbumAggregator.aggregate(rows)
        assertEquals(3, albums.size)
        assertEquals(
            listOf("primary:20", "primary:10", "sdcard:10"),
            albums.map { it.id },
        )
        val primaryCamera = albums.first { it.id == "primary:10" }
        assertEquals("Camera", primaryCamera.name)
        assertEquals(2L, primaryCamera.imageCount)
        assertEquals(1L, primaryCamera.videoCount)
        assertEquals("uri-2", primaryCamera.coverUri)

        val unnamed = albums.first { it.id == "primary:20" }
        assertEquals("20", unnamed.name)
        assertEquals(0L, unnamed.imageCount)
        assertEquals(1L, unnamed.videoCount)
        assertEquals("uri-5", unnamed.coverUri)

        val sdCamera = albums.first { it.id == "sdcard:10" }
        assertEquals(1L, sdCamera.imageCount)
        assertEquals(0L, sdCamera.videoCount)
        assertEquals("uri-4", sdCamera.coverUri)
        assertTrue(AlbumAggregator.aggregate(emptyList()).isEmpty())
    }

    @Test
    fun mediaStoreVersionMatchesM04MappingForM10Checks() {
        // M04 映射与 M10 校验共用 mediaStoreVersion：秒级 modified 转毫秒，再与字节数合成版本。
        assertEquals(mediaVersion(2_000L, 50L), mediaStoreVersion(2L, 50L))
        assertEquals("2000:50", mediaStoreVersion(2L, 50L))
        assertNull(mediaStoreVersion(null, null))
        assertNull(mediaStoreVersion(0L, -1L))
        assertEquals(mediaVersion(null, 50L), mediaStoreVersion(0L, 50L))
        assertEquals(mediaVersion(1_000L, null), mediaStoreVersion(1L, null))
        assertEquals("1000:null", mediaStoreVersion(1L, null))
    }

    @Test
    fun thumbnailRulesValidateDimensionsAndMimeType() {
        MediaThumbnailRules.validate(1, 1, MediaThumbnailRules.MIME_JPEG)
        MediaThumbnailRules.validate(MediaThumbnailRules.MAX_DIMENSION, 512, MediaThumbnailRules.MIME_PNG)
        for (bad in listOf(
            Triple(0, 100, MediaThumbnailRules.MIME_JPEG),
            Triple(-1, 100, MediaThumbnailRules.MIME_JPEG),
            Triple(100, 0, MediaThumbnailRules.MIME_PNG),
            Triple(MediaThumbnailRules.MAX_DIMENSION + 1, 100, MediaThumbnailRules.MIME_JPEG),
            Triple(100, 100, "image/gif"),
            Triple(100, 100, ""),
        )) {
            assertThrows(MediaInvalidArgumentException::class.java) {
                MediaThumbnailRules.validate(bad.first, bad.second, bad.third)
            }
        }
    }
}
