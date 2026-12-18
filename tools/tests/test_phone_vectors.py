"""vectors 分组与 VectorActionCore 参数/校验对齐白盒测试。"""

from __future__ import annotations

import unittest

from hermes_mcp import phone
from hermes_mcp.common import ToolError


def _invalid(test: unittest.TestCase, args: dict) -> None:
    with test.assertRaises(ToolError) as caught:
        phone.validate("vectors", args)
    test.assertEqual(caught.exception.code, "INVALID_ARGUMENT")
    test.assertEqual(caught.exception.effect, "none")


class VectorSchemaTests(unittest.TestCase):
    def test_action_enum_and_parameter_properties(self) -> None:
        _desc, schema = phone.TOOLS["vectors"]
        self.assertEqual(
            schema["properties"]["action"]["enum"],
            ["get", "search", "count", "stats", "upsert", "upsert_batch", "delete",
             "delete_batch", "sync"],
        )
        props = schema["properties"]
        for field in (
            "action", "collection", "include_values", "ref", "vector", "resource",
            "limit", "top_k", "exclude_ids", "min_score", "source_types", "sources",
            "source_ids", "modalities", "from_time", "to_time", "space_id", "input",
            "items", "id", "record_id", "source_type", "source_version", "start_ms",
            "end_ms", "source_time", "cursor",
        ):
            self.assertIn(field, props, field)

    def test_sdk_action_metadata_updated_and_sync_retained(self) -> None:
        spec = phone.GROUP_SPECS["vectors"]
        self.assertEqual(spec["namespace"], "vectors")
        actions = spec["actions"]
        self.assertEqual(
            set(actions),
            {"get", "search", "count", "stats", "upsert", "upsert_batch", "delete",
             "delete_batch", "sync"},
        )
        for name in ("upsert", "upsert_batch", "delete", "delete_batch", "sync"):
            self.assertEqual(actions[name]["side_effect"], "write", name)
        for name in ("get", "search", "count", "stats"):
            self.assertEqual(actions[name]["side_effect"], "read", name)
        self.assertIn("collection", actions["upsert"]["parameters"])
        self.assertIn("include_values", actions["get"]["parameters"])
        self.assertIn("top_k", actions["search"]["parameters"])
        self.assertIn("record_id", actions["delete"]["parameters"])
        self.assertIn("items", actions["upsert_batch"]["parameters"])
        self.assertIn("items", actions["delete_batch"]["parameters"])
        self.assertEqual(
            actions["sync"]["parameters"],
            ("action", "sources", "limit", "cursor", "from_time", "to_time", "modalities",
             "batch_size", "start_date", "end_date", "interval_ms", "frames_limit", "duration_ms", "segments_limit"),
        )


class VectorValidationAcceptTests(unittest.TestCase):
    def test_get_ref_vector_resource_and_include_values(self) -> None:
        cases = [
            {"action": "get", "ref": "emb_abc"},
            {"action": "get", "ref": "emb_abc", "include_values": True},
            {"action": "get", "vector": "emb_abc"},
            {"action": "get", "vector": {"kind": "embedding", "ref": "emb_abc", "version": "v1"}},
            {"action": "get", "resource": "emb_abc"},
            {"action": "get", "resource": {"kind": "embedding", "ref": "emb_abc",
                                           "version": "v1", "space_id": "space-v1"}},
        ]
        for args in cases:
            with self.subTest(args=args):
                self.assertEqual(phone.validate("vectors", args), args)

    def test_search_count_stats_all_parameters(self) -> None:
        search = {
            "action": "search",
            "vector": [0.6, 0.8],
            "limit": 100,
            "collection": "favorites",
            "exclude_ids": [],
            "min_score": 2.5,
            "source_types": ["image", "audio"],
            "sources": ["image"],
            "source_ids": ["image:1"],
            "modalities": ["image"],
            "from_time": -10,
            "to_time": 20,
            "space_id": "space-v1",
        }
        self.assertEqual(phone.validate("vectors", search), search)
        embedding = {"kind": "embedding", "ref": "emb_1", "version": "v1"}
        vector_obj = {"kind": "vector", "values": [1.0, 0.0], "space_id": "space-v1"}
        fallback_obj = {"kind": "vector", "values": None, "vector": [0.0, 1.0]}
        for value in (embedding, vector_obj, fallback_obj):
            args = {"action": "search", "vector": value, "top_k": 50, "collection": "system",
                    "modalities": []}
            with self.subTest(vector=value):
                self.assertEqual(phone.validate("vectors", args), args)
        count = {"action": "count", "collection": "favorites", "space_id": "space-v1",
                 "source_types": ["image"], "sources": ["video"], "source_ids": ["id:1"],
                 "modalities": ["audio"], "from_time": 0, "to_time": 0}
        self.assertEqual(phone.validate("vectors", count), count)
        self.assertEqual(phone.validate("vectors", {"action": "count"}), {"action": "count"})
        self.assertEqual(phone.validate("vectors", {"action": "stats"}), {"action": "stats"})

    def test_upsert_and_batch_all_parameters(self) -> None:
        upsert = {
            "action": "upsert",
            "collection": "favorites",
            "input": "自定义文本",
            "id": "logical-1",
            "source_type": "note",
            "source_id": "note:1",
            "modality": "text",
            "source_version": "v1",
            "space_id": "space-v1",
            "start_ms": 0,
            "end_ms": 1000,
            "source_time": -5,
        }
        self.assertEqual(phone.validate("vectors", upsert), upsert)
        resource_input = {
            "action": "upsert",
            "collection": "相册收藏",
            "input": {"kind": "image", "ref": "image:1", "version": "v1"},
        }
        self.assertEqual(phone.validate("vectors", resource_input), resource_input)
        vector_upsert = {
            "action": "upsert",
            "collection": "favorites",
            "vector": [0.6, 0.8],
            "source_type": "custom",
            "source_id": "custom:1",
            "modality": "image",
        }
        self.assertEqual(phone.validate("vectors", vector_upsert), vector_upsert)
        for vector in (
            {"kind": "embedding", "ref": "emb_1", "version": "v1"},
            {"kind": "vector", "vector": [1, 0], "dimensions": 2},
        ):
            args = {"action": "upsert", "collection": "favorites", "vector": vector}
            with self.subTest(vector=vector):
                self.assertEqual(phone.validate("vectors", args), args)
        # 系统集合权限由设备侧拒绝；参数层保留显式 collection 供原生校验。
        system_args = {"action": "upsert", "collection": "system", "input": "x"}
        self.assertEqual(phone.validate("vectors", system_args), system_args)
        # 批量逐项错误由设备侧隔离，参数层只校验外层 collection/items。
        batch = {
            "action": "upsert_batch",
            "collection": "favorites",
            "items": [
                {"id": "one", "input": "alpha"},
                {"id": "missing"},
                "not-a-map",
            ],
        }
        self.assertEqual(phone.validate("vectors", batch), batch)
        self.assertEqual(
            phone.validate("vectors", {"action": "upsert_batch", "collection": "favorites",
                                       "items": []}),
            {"action": "upsert_batch", "collection": "favorites", "items": []},
        )

    def test_delete_and_delete_batch(self) -> None:
        for args in (
            {"action": "delete", "collection": "favorites", "id": "one"},
            {"action": "delete", "collection": "favorites", "record_id": "custom|a|b|one"},
            {"action": "delete_batch", "collection": "favorites",
             "items": [{"id": "one"}, {"record_id": "custom|a|b|two"}, "bad"]},
            {"action": "delete_batch", "collection": "favorites", "items": []},
        ):
            with self.subTest(args=args):
                self.assertEqual(phone.validate("vectors", args), args)

    def test_sync_retained(self) -> None:
        args = {"action": "sync", "sources": ["media"], "limit": 10, "cursor": "c1",
                "from_time": 0, "to_time": 100, "modalities": ["image", "audio"]}
        self.assertEqual(phone.validate("vectors", args), args)
        self.assertEqual(phone.validate("vectors", {"action": "sync"}), {"action": "sync"})


class VectorValidationRejectTests(unittest.TestCase):
    def test_action_scoped_allowed_fields(self) -> None:
        for args in (
            {"action": "get", "ref": "emb_1", "collection": "system"},
            {"action": "get", "ref": "emb_1", "limit": 1},
            {"action": "search", "vector": [1, 0], "resource": "emb_1"},
            {"action": "search", "vector": [1, 0], "include_values": True},
            {"action": "count", "limit": 1},
            {"action": "stats", "collection": "system"},
            {"action": "upsert", "collection": "fav", "input": "x", "include_values": True},
            {"action": "upsert_batch", "collection": "fav", "items": [], "input": "x"},
            {"action": "delete", "collection": "fav", "id": "x", "vector": [1, 0]},
            {"action": "delete_batch", "collection": "fav", "items": [], "id": "x"},
            {"action": "sync", "collection": "fav"},
            {"action": "sync", "vector": [1, 0]},
            {"action": "unknown"},
            {},
            {"action": "stats", "extra": 1},
        ):
            with self.subTest(args=args):
                _invalid(self, args)

    def test_get_validation(self) -> None:
        for args in (
            {"action": "get"},
            {"action": "get", "ref": "emb_1", "vector": "emb_2"},
            {"action": "get", "ref": "emb_1", "resource": "emb_2"},
            {"action": "get", "ref": "emb_1", "include_values": "yes"},
            {"action": "get", "ref": " "},
            {"action": "get", "ref": "a" * 4097},
            {"action": "get", "ref": "file:///secret"},
            {"action": "get", "ref": "/data/secret"},
            {"action": "get", "ref": "emb\n1"},
            {"action": "get", "ref": "emb_1\\2"},
            {"action": "get", "vector": [1, 0]},
            {"action": "get", "vector": {"kind": "image", "ref": "emb_1", "version": "v1"}},
            {"action": "get", "vector": {"kind": "embedding", "ref": "emb_1"}},
            {"action": "get", "vector": {"kind": "embedding", "ref": "emb_1", "version": ""}},
            {"action": "get", "resource": {"kind": "embedding", "ref": "../bad",
                                           "version": "v1"}},
        ):
            with self.subTest(args=args):
                _invalid(self, args)

    def test_search_count_validation(self) -> None:
        for args in (
            {"action": "search"},
            {"action": "search", "vector": "emb_1"},
            {"action": "search", "vector": []},
            {"action": "search", "vector": [0, 0]},
            {"action": "search", "vector": [1] * 65537},
            {"action": "search", "vector": [1, "x"]},
            {"action": "search", "vector": [1, True]},
            {"action": "search", "vector": {"kind": "other", "values": [1, 0]}},
            {"action": "search", "vector": {"kind": "vector"}},
            {"action": "search", "vector": [1, 0], "limit": 0},
            {"action": "search", "vector": [1, 0], "limit": 101},
            {"action": "search", "vector": [1, 0], "top_k": 0},
            {"action": "search", "vector": [1, 0], "top_k": 101},
            {"action": "search", "vector": [1, 0], "collection": " "},
            {"action": "search", "vector": [1, 0], "collection": "a" * 129},
            {"action": "search", "vector": [1, 0], "collection": "bad\nname"},
            {"action": "search", "vector": [1, 0], "space_id": " "},
            {"action": "search", "vector": [1, 0], "space_id": "s" * 2049},
            {"action": "search", "vector": [1, 0], "space_id": "bad\t"},
            {"action": "search", "vector": [1, 0], "min_score": "0.5"},
            {"action": "search", "vector": [1, 0], "exclude_ids": [" "]},
            {"action": "search", "vector": [1, 0], "modalities": [""]},
            {"action": "search", "vector": [1, 0], "from_time": 10, "to_time": 9},
            {"action": "count", "collection": ""},
            {"action": "count", "space_id": "\n"},
            {"action": "count", "source_ids": [" "]},
            {"action": "count", "from_time": 5, "to_time": 4},
        ):
            with self.subTest(args=args):
                _invalid(self, args)

    def test_upsert_validation(self) -> None:
        for args in (
            {"action": "upsert", "input": "x"},
            {"action": "upsert", "collection": "", "input": "x"},
            {"action": "upsert", "collection": " ", "input": "x"},
            {"action": "upsert", "collection": "a" * 129, "input": "x"},
            {"action": "upsert", "collection": "bad\nname", "input": "x"},
            {"action": "upsert", "collection": "fav"},
            {"action": "upsert", "collection": "fav", "input": "x", "vector": [1, 0]},
            {"action": "upsert", "collection": "fav", "input": "  "},
            {"action": "upsert", "collection": "fav", "input": 3},
            {"action": "upsert", "collection": "fav", "input": {"kind": "image"}},
            {"action": "upsert", "collection": "fav", "input": {"kind": "video", "ref": "v:1"}},
            {"action": "upsert", "collection": "fav", "input": {"kind": "image", "ref": "file:///x"}},
            {"action": "upsert", "collection": "fav", "vector": "emb_1"},
            {"action": "upsert", "collection": "fav", "vector": []},
            {"action": "upsert", "collection": "fav", "vector": [0, 0]},
            {"action": "upsert", "collection": "fav", "vector": {"kind": "vector", "values": []}},
            {"action": "upsert", "collection": "fav", "vector": [1, 0], "id": " "},
            {"action": "upsert", "collection": "fav", "vector": [1, 0], "source_type": " "},
            {"action": "upsert", "collection": "fav", "vector": [1, 0], "source_id": ""},
            {"action": "upsert", "collection": "fav", "vector": [1, 0], "modality": "  "},
            {"action": "upsert", "collection": "fav", "vector": [1, 0], "space_id": " "},
            {"action": "upsert", "collection": "fav", "vector": [1, 0], "start_ms": -1},
            {"action": "upsert", "collection": "fav", "vector": [1, 0], "end_ms": -1},
            {"action": "upsert", "collection": "fav", "vector": [1, 0], "end_ms": 10},
            {"action": "upsert", "collection": "fav", "vector": [1, 0], "start_ms": 10,
             "end_ms": 9},
            {"action": "upsert", "collection": "fav",
             "input": {"kind": "image", "ref": "image:1", "start_ms": 10},
             "end_ms": 9},
        ):
            with self.subTest(args=args):
                _invalid(self, args)

    def test_batch_and_delete_validation(self) -> None:
        for args in (
            {"action": "upsert_batch", "items": []},
            {"action": "upsert_batch", "collection": " ", "items": []},
            {"action": "upsert_batch", "collection": "fav"},
            {"action": "upsert_batch", "collection": "fav", "items": "not-list"},
            {"action": "upsert_batch", "collection": "fav", "items": [{}] * 129},
            {"action": "delete_batch", "items": []},
            {"action": "delete_batch", "collection": "", "items": []},
            {"action": "delete_batch", "collection": "fav"},
            {"action": "delete_batch", "collection": "fav", "items": {}},
            {"action": "delete_batch", "collection": "fav", "items": [{}] * 129},
            {"action": "delete", "id": "x"},
            {"action": "delete", "collection": " ", "id": "x"},
            {"action": "delete", "collection": "fav"},
            {"action": "delete", "collection": "fav", "id": "x", "record_id": "y"},
            {"action": "delete", "collection": "fav", "id": ""},
            {"action": "delete", "collection": "fav", "id": " "},
            {"action": "delete", "collection": "fav", "id": "x\ny"},
            {"action": "delete", "collection": "fav", "id": "x" * 4097},
            {"action": "delete", "collection": "fav", "record_id": ""},
            {"action": "delete", "collection": "fav", "record_id": " "},
            {"action": "delete", "collection": "fav", "record_id": "x\ny"},
            {"action": "delete", "collection": "fav", "record_id": "x" * 8193},
        ):
            with self.subTest(args=args):
                _invalid(self, args)

    def test_sync_validation_retained(self) -> None:
        for args in (
            {"action": "sync", "limit": 0},
            {"action": "sync", "limit": 501},
            {"action": "sync", "from_time": 10, "to_time": 9},
            {"action": "sync", "modalities": [" "]},
            {"action": "sync", "cursor": 3},
            {"action": "sync", "from_time": -1},
            {"action": "sync", "sources": ["s"] * 33},
            {"action": "sync", "modalities": ["m"] * 17},
        ):
            with self.subTest(args=args):
                _invalid(self, args)


if __name__ == "__main__":
    unittest.main()
