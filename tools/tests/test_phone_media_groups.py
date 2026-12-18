"""媒体/视频/音频分组声明与实际 MediaActions 契约对齐测试。"""

from __future__ import annotations

import unittest

from hermes_mcp import phone
from hermes_mcp.common import ToolError


class _GroupCase(unittest.TestCase):
    def assert_invalid(self, name: str, args: dict) -> None:
        with self.assertRaises(ToolError) as caught:
            phone.validate(name, args)
        self.assertEqual(caught.exception.code, "INVALID_ARGUMENT", args)


class MediaGroupContractTests(_GroupCase):
    def test_actions_include_list_shortcuts_and_expected_metadata(self) -> None:
        self.assertEqual(
            phone.GROUP_ACTIONS["media"],
            ("access", "albums", "list", "get", "thumbnail", "read", "images", "videos"),
        )
        self.assertEqual(phone.GROUP_SPECS["media"]["actions"]["images"]["returns"], "Page[Image]")
        self.assertEqual(phone.GROUP_SPECS["media"]["actions"]["videos"]["returns"], "Page[Video]")
        self.assertEqual(phone.GROUP_SPECS["media"]["actions"]["thumbnail"]["returns"], "Image")
        self.assertEqual(phone.GROUP_SPECS["media"]["actions"]["get"]["accepts"], ("Image", "Video", "Audio"))
        self.assertEqual(phone.GROUP_SPECS["media"]["actions"]["read"]["accepts"], ("Image", "Video"))

    def test_list_and_albums_support_pagination_limits_and_shortcut_filters(self) -> None:
        valid = [
            {"action": "list", "types": ["image"], "limit": 200},
            {"action": "list", "images": True, "videos": False, "limit": 1},
            {"action": "list", "sort": "takenAt_desc"},
            {"action": "list", "sort": "durationMs_asc", "mime_types": []},
            {"action": "list", "from_time": 10, "to_time": 10},
            {"action": "albums", "limit": 200, "cursor": "c1"},
            {"action": "images", "limit": 200},
            {"action": "videos", "cursor": "c1"},
        ]
        for args in valid:
            with self.subTest(args=args):
                self.assertEqual(phone.validate("media", args), args)

        invalid = [
            {"action": "list", "limit": 0},
            {"action": "list", "limit": 201},
            {"action": "list", "types": ["audio"]},
            {"action": "list", "types": ["image", "image"]},
            {"action": "list", "sort": "newest"},
            {"action": "list", "from_time": 20, "to_time": 10},
            {"action": "list", "images": "yes"},
            {"action": "albums", "limit": 201},
            {"action": "albums", "cursor": ""},
            {"action": "access", "resource": "image:1"},
            {"action": "delete"},
        ]
        for args in invalid:
            with self.subTest(args=args):
                self.assert_invalid("media", args)

    def test_thumbnail_matches_real_dimensions_mime_and_limits(self) -> None:
        valid = [
            {"action": "thumbnail", "resource": "image:1"},
            {"action": "thumbnail", "resource": "image:1", "width": 2048, "height": 2048,
             "mime_type": "image/png"},
            {"action": "thumbnail", "resource": "image:1", "max_width": 2048,
             "max_height": 128, "quality": 100},
            {"action": "thumbnail", "resource": "video:1", "width": 1, "height": 1},
        ]
        for args in valid:
            with self.subTest(args=args):
                self.assertEqual(phone.validate("media", args), args)

        invalid = [
            {"action": "thumbnail"},
            {"action": "thumbnail", "resource": "image:1", "width": 0},
            {"action": "thumbnail", "resource": "image:1", "width": 2049},
            {"action": "thumbnail", "resource": "image:1", "height": 2049},
            {"action": "thumbnail", "resource": "image:1", "max_width": 2049},
            {"action": "thumbnail", "resource": "image:1", "mime_type": "image/gif"},
            {"action": "thumbnail", "resource": "image:1", "mime_type": "IMAGE/PNG"},
            {"action": "thumbnail", "resource": "image:1", "quality": 0},
        ]
        for args in invalid:
            with self.subTest(args=args):
                self.assert_invalid("media", args)

    def test_read_exposes_bounded_max_bytes(self) -> None:
        valid = [
            {"action": "read", "resource": "image:1"},
            {"action": "read", "resource": "video:1", "max_bytes": 1},
            {"action": "read", "resource": {"kind": "image", "ref": "image:1", "version": ""},
             "max_bytes": 2 * 1024 * 1024},
        ]
        for args in valid:
            with self.subTest(args=args):
                self.assertEqual(phone.validate("media", args), args)

        for args in (
            {"action": "read", "resource": "image:1", "max_bytes": 0},
            {"action": "read", "resource": "image:1", "max_bytes": 2 * 1024 * 1024 + 1},
            {"action": "read"},
        ):
            with self.subTest(args=args):
                self.assert_invalid("media", args)

    def test_cases_py_media_calls_stay_compatible(self) -> None:
        cases = [
            {"action": "list", "types": ["image"]},
            {"action": "list", "types": ["video"], "limit": 1},
            {"action": "get", "resource": "image:1"},
            {"action": "get", "resource": {"kind": "image", "ref": "image:1", "version": "v1"}},
            {"action": "get", "resource": {"kind": "video", "ref": "vseg:v1:x.y", "version": "v1"}},
            {"action": "get", "resource": {"kind": "audio", "ref": "aseg:v1:x.y", "version": "v1"}},
            {"action": "thumbnail", "resource": {"kind": "image", "ref": "image:1", "version": "v1"}},
        ]
        for args in cases:
            with self.subTest(args=args):
                self.assertEqual(phone.validate("media", args), args)


class VideoGroupContractTests(_GroupCase):
    def test_actions_include_segment_and_video_audio(self) -> None:
        self.assertEqual(
            phone.GROUP_ACTIONS["video"],
            ("info", "frame", "frames", "segment", "audio"),
        )
        self.assertEqual(phone.GROUP_SPECS["video"]["actions"]["segment"]["returns"], "Video")
        self.assertEqual(phone.GROUP_SPECS["video"]["actions"]["frames"]["returns"], "Page[Image]")

    def test_frame_options_match_real_limits(self) -> None:
        valid = [
            {"action": "frame", "resource": "video:1", "position_ms": 0},
            {"action": "frame", "resource": "video:1", "position_ms": 1000,
             "max_width": 20000, "max_height": 1, "quality": 0,
             "mime_type": "image/webp", "apply_rotation": False},
            {"action": "frame", "resource": "video:1", "position_ms": 1,
             "quality": 100, "mime_type": "image/png"},
        ]
        for args in valid:
            with self.subTest(args=args):
                self.assertEqual(phone.validate("video", args), args)

        invalid = [
            {"action": "frame", "resource": "video:1"},
            {"action": "frame", "resource": "video:1", "position_ms": -1},
            {"action": "frame", "resource": "video:1", "position_ms": 0, "quality": -1},
            {"action": "frame", "resource": "video:1", "position_ms": 0, "quality": 101},
            {"action": "frame", "resource": "video:1", "position_ms": 0, "max_width": 0},
            {"action": "frame", "resource": "video:1", "position_ms": 0, "mime_type": "text/plain"},
            {"action": "frame", "resource": "video:1", "position_ms": 0, "width": 10},
        ]
        for args in invalid:
            with self.subTest(args=args):
                self.assert_invalid("video", args)

    def test_frames_require_interval_and_cap_at_fifty_frames(self) -> None:
        valid = [
            {"action": "frames", "resource": "video:1", "interval_ms": 1},
            {"action": "frames", "resource": "video:1", "start_ms": 0, "end_ms": 1000,
             "interval_ms": 500, "max_frames": 50, "limit": 50,
             "key_frame_only": True, "apply_rotation": False, "quality": 0,
             "mime_type": "image/jpeg"},
            {"action": "frames", "resource": "video:1", "interval_ms": 1000, "max_frames": 1},
        ]
        for args in valid:
            with self.subTest(args=args):
                self.assertEqual(phone.validate("video", args), args)

        invalid = [
            {"action": "frames", "resource": "video:1"},
            {"action": "frames", "resource": "video:1", "interval_ms": 0},
            {"action": "frames", "resource": "video:1", "interval_ms": 1000, "max_frames": 0},
            {"action": "frames", "resource": "video:1", "interval_ms": 1000, "max_frames": 51},
            {"action": "frames", "resource": "video:1", "interval_ms": 1000, "limit": 51},
            {"action": "frames", "resource": "video:1", "interval_ms": 1000, "start_ms": 10, "end_ms": 10},
            {"action": "frames", "resource": "video:1", "interval_ms": 1000, "end_ms": 0},
            {"action": "frames", "resource": "video:1", "interval_ms": 1000, "mime_type": "image/gif"},
        ]
        for args in invalid:
            with self.subTest(args=args):
                self.assert_invalid("video", args)

    def test_segment_action_bounds_and_duration_alias(self) -> None:
        valid = [
            {"action": "segment", "resource": "video:1", "end_ms": 1},
            {"action": "segment", "resource": "video:1", "start_ms": 1000, "end_ms": 2000},
            {"action": "segment", "resource": "video:1", "start_ms": 0, "end_ms": 120000},
            {"action": "segment", "resource": "video:1", "start_ms": 5000, "duration_ms": 120000},
            {"action": "segment", "resource": "video:1", "duration_ms": 1},
        ]
        for args in valid:
            with self.subTest(args=args):
                self.assertEqual(phone.validate("video", args), args)

        invalid = [
            {"action": "segment"},
            {"action": "segment", "resource": "video:1"},
            {"action": "segment", "resource": "video:1", "start_ms": 0, "end_ms": 0},
            {"action": "segment", "resource": "video:1", "start_ms": 10, "end_ms": 9},
            {"action": "segment", "resource": "video:1", "start_ms": 0, "end_ms": 120001},
            {"action": "segment", "resource": "video:1", "start_ms": 1000, "end_ms": 121001},
            {"action": "segment", "resource": "video:1", "duration_ms": 0},
            {"action": "segment", "resource": "video:1", "duration_ms": 120001},
            {"action": "segment", "resource": "video:1", "start_ms": -1, "end_ms": 10},
        ]
        for args in invalid:
            with self.subTest(args=args):
                self.assert_invalid("video", args)

    def test_video_audio_alias_uses_audio_extract_contract(self) -> None:
        valid = [
            {"action": "audio", "resource": "video:1", "start_ms": 0, "end_ms": 1000},
            {"action": "audio", "resource": {"kind": "video", "ref": "video:1", "version": "v1"},
             "start_ms": 0, "track_index": 0, "sample_rate": 384000, "channels": 8,
             "encoding": "PCM_S16LE"},
        ]
        for args in valid:
            with self.subTest(args=args):
                self.assertEqual(phone.validate("video", args), args)

        invalid = [
            {"action": "audio", "resource": "video:1"},
            {"action": "audio", "resource": "video:1", "start_ms": 10, "end_ms": 10},
            {"action": "audio", "resource": "video:1", "start_ms": 0, "end_ms": 120001},
            {"action": "audio", "resource": "video:1", "start_ms": 0, "encoding": "PCM_F32LE"},
        ]
        for args in invalid:
            with self.subTest(args=args):
                self.assert_invalid("video", args)

    def test_cases_py_video_frame_and_audio_aliases_stay_compatible(self) -> None:
        cases = [
            {"action": "info", "resource": "video:1"},
            {"action": "frame", "resource": "video:1", "position_ms": 1000},
            {"action": "frame", "resource": {"kind": "video", "ref": "video:1", "version": "v1"},
             "position_ms": 1000},
            {"action": "audio", "resource": "video:1", "start_ms": 0, "end_ms": 1000},
        ]
        for args in cases:
            with self.subTest(args=args):
                self.assertEqual(phone.validate("video", args), args)


class AudioGroupContractTests(_GroupCase):
    def test_tracks_and_segments_pagination(self) -> None:
        valid = [
            {"action": "tracks", "resource": "video:1"},
            {"action": "tracks", "resource": "video:1", "limit": 200, "cursor": "c1"},
            {"action": "segments", "resource": "video:1", "start_ms": 0,
             "limit": 200, "cursor": "c1"},
            {"action": "extract", "resource": "video:1", "start_ms": 0, "end_ms": 1000},
        ]
        for args in valid:
            with self.subTest(args=args):
                self.assertEqual(phone.validate("audio", args), args)

        invalid = [
            {"action": "tracks"},
            {"action": "tracks", "resource": "video:1", "limit": 0},
            {"action": "tracks", "resource": "video:1", "limit": 201},
            {"action": "tracks", "resource": "video:1", "cursor": ""},
            {"action": "segments", "resource": "video:1", "start_ms": 0, "limit": 201},
            {"action": "segments", "resource": "video:1", "start_ms": 0, "cursor": ""},
        ]
        for args in invalid:
            with self.subTest(args=args):
                self.assert_invalid("audio", args)
        self.assertEqual(phone.GROUP_SPECS["audio"]["actions"]["tracks"]["returns"], "Page[AudioTrack]")
        self.assertEqual(phone.GROUP_SPECS["audio"]["actions"]["segments"]["returns"], "Page[Audio]")
        self.assertEqual(phone.GROUP_SPECS["audio"]["actions"]["tracks"]["accepts"], ("Video",))
        self.assertEqual(phone.GROUP_SPECS["audio"]["actions"]["extract"]["accepts"], ("Video",))

    def test_sample_rate_channels_encoding_and_range_limits(self) -> None:
        valid = [
            {"action": "extract", "resource": "video:1", "start_ms": 0},
            {"action": "extract", "resource": "video:1", "start_ms": 0, "end_ms": 120000,
             "sample_rate": 384000, "channels": 8, "encoding": "PCM_S16LE", "track_index": 0},
            {"action": "segments", "resource": "video:1", "start_ms": 1, "end_ms": 120001,
             "sample_rate": 8000, "channels": 1},
        ]
        for args in valid:
            with self.subTest(args=args):
                self.assertEqual(phone.validate("audio", args), args)

        invalid = [
            {"action": "extract", "resource": "video:1"},
            {"action": "extract", "resource": "video:1", "start_ms": -1},
            {"action": "extract", "resource": "video:1", "start_ms": 10, "end_ms": 10},
            {"action": "extract", "resource": "video:1", "start_ms": 0, "end_ms": 120001},
            {"action": "extract", "resource": "video:1", "start_ms": 0, "sample_rate": 7999},
            {"action": "extract", "resource": "video:1", "start_ms": 0, "sample_rate": 384001},
            {"action": "extract", "resource": "video:1", "start_ms": 0, "channels": 0},
            {"action": "extract", "resource": "video:1", "start_ms": 0, "channels": 9},
            {"action": "extract", "resource": "video:1", "start_ms": 0, "encoding": "PCM_F32LE"},
            {"action": "extract", "resource": "video:1", "start_ms": 0, "track_index": -1},
        ]
        for args in invalid:
            with self.subTest(args=args):
                self.assert_invalid("audio", args)

    def test_chunk_duration_overlap_defaults_and_limits(self) -> None:
        valid = [
            {"action": "segments", "resource": "video:1", "start_ms": 0},
            {"action": "segments", "resource": "video:1", "start_ms": 0,
             "chunk_duration_ms": 100},
            {"action": "segments", "resource": "video:1", "start_ms": 0,
             "chunk_duration_ms": 120000, "overlap_ms": 119999},
            {"action": "segments", "resource": "video:1", "start_ms": 0,
             "overlap_ms": 29999},
        ]
        for args in valid:
            with self.subTest(args=args):
                self.assertEqual(phone.validate("audio", args), args)

        invalid = [
            {"action": "segments", "resource": "video:1", "start_ms": 0,
             "chunk_duration_ms": 99},
            {"action": "segments", "resource": "video:1", "start_ms": 0,
             "chunk_duration_ms": 120001},
            {"action": "segments", "resource": "video:1", "start_ms": 0,
             "chunk_duration_ms": 1000, "overlap_ms": 1000},
            {"action": "segments", "resource": "video:1", "start_ms": 0,
             "chunk_duration_ms": 1000, "overlap_ms": 1001},
            {"action": "segments", "resource": "video:1", "start_ms": 0,
             "overlap_ms": 30000},
            {"action": "segments", "resource": "video:1", "start_ms": 0,
             "chunk_duration_ms": 120000, "overlap_ms": 120000},
            {"action": "segments", "resource": "video:1", "start_ms": 0,
             "overlap_ms": -1},
        ]
        for args in invalid:
            with self.subTest(args=args):
                self.assert_invalid("audio", args)

    def test_cases_py_audio_extract_and_embedding_audio_input_compatible(self) -> None:
        cases = [
            {"action": "extract", "resource": "video:1", "start_ms": 0, "end_ms": 1000},
            {"action": "extract", "resource": {"kind": "video", "ref": "video:1", "version": "v1"},
             "start_ms": 0, "end_ms": 1000},
            {"action": "tracks", "resource": "video:1"},
        ]
        for args in cases:
            with self.subTest(args=args):
                self.assertEqual(phone.validate("audio", args), args)
        # 音频片段引用可以继续用于 embedding.audio。
        audio = {"kind": "audio", "ref": "aseg:v1:x.y", "version": "v1"}
        self.assertEqual(
            phone.validate("embedding", {"action": "audio", "resource": audio}),
            {"action": "audio", "resource": audio},
        )


if __name__ == "__main__":
    unittest.main()
