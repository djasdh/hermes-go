"""对象分组工具声明、参数校验与 Device/Backend 通用分发测试。"""

from __future__ import annotations

import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any
from unittest import mock

from hermes_mcp import backend as backend_module
from hermes_mcp import device as device_module
from hermes_mcp import phone
from hermes_mcp.common import ToolError
from tests.test_phone import bridge_env, text_result

TOOLS_DIR = Path(__file__).resolve().parents[1]

GROUPS = {
    "media": ["access", "albums", "list", "get", "thumbnail", "read", "images", "videos"],
    "video": ["info", "frame", "frames", "segment", "audio"],
    "audio": ["tracks", "extract", "segments"],
    "contacts": ["list", "get", "find_by_email", "find_by_phone", "photo"],
    "calendar_list": ["events", "get", "attendees", "reminders"],
    "notifications": ["status", "active", "list", "get", "delete", "prune", "stats"],
    "embedding": ["info", "text", "image", "audio", "similarity", "batch"],
    "vectors": ["get", "search", "count", "stats", "upsert", "upsert_batch", "delete", "delete_batch", "sync"],
    "vision": ["describe", "extract_text", "recognize_meme", "analyze"],
    "annotation": ["get", "update", "delete", "reset", "rebuild"],
    "resources": ["validate", "exists", "can_read", "resolve", "validate_batch", "resolve_batch"],
}


class GroupSchemaTests(unittest.TestCase):
    def test_group_tools_registered_with_action_enums(self) -> None:
        for name, actions in GROUPS.items():
            with self.subTest(name=name):
                self.assertIn(name, phone.TOOLS)
                _desc, schema = phone.TOOLS[name]
                self.assertEqual(schema["type"], "object")
                self.assertIs(schema["additionalProperties"], False)
                action = schema["properties"]["action"]
                self.assertEqual(action["type"], "string")
                self.assertEqual(action["enum"], actions)
        self.assertIn("search", phone.TOOLS)
        search_schema = phone.TOOLS["search"][1]
        self.assertNotIn("action", search_schema["properties"])
        self.assertIn("query", search_schema["required"])
        self.assertIn("query", search_schema["properties"])

    def test_declared_primary_object_keys(self) -> None:
        for name in ("media", "video", "audio", "contacts", "notifications", "vision", "annotation"):
            with self.subTest(name=name):
                props = phone.TOOLS[name][1]["properties"]
                self.assertIn("resource", props)
        self.assertIn("resource", phone.TOOLS["calendar_list"][1]["properties"])
        self.assertIn("resource", phone.TOOLS["embedding"][1]["properties"])
        self.assertIn("text", phone.TOOLS["embedding"][1]["properties"])
        self.assertIn("vector", phone.TOOLS["vectors"][1]["properties"])
        self.assertIn("left", phone.TOOLS["embedding"][1]["properties"])
        self.assertIn("right", phone.TOOLS["embedding"][1]["properties"])
        self.assertIn("inputs", phone.TOOLS["embedding"][1]["properties"])
        self.assertIn("resources", phone.TOOLS["resources"][1]["properties"])
        sync_props = phone.TOOLS["vectors"][1]["properties"]
        for field in ("sources", "limit", "cursor", "from_time", "to_time", "modalities"):
            self.assertIn(field, sync_props)

    def test_catalog_declarations_have_metadata(self) -> None:
        self.assertTrue({"media", "video", "audio", "contacts", "calendar_list", "notifications",
                         "embedding", "vectors", "vision", "annotation", "resources", "search"} <= set(phone.GROUP_SPECS))
        for name, spec in phone.GROUP_SPECS.items():
            with self.subTest(name=name):
                self.assertEqual(spec["native"], name)
                self.assertEqual(spec["tool"], name)
                self.assertTrue(spec["description"].strip())
                if name == "calendar_list":
                    self.assertEqual(spec["namespace"], "calendar")
                if name != "search":
                    for action in spec["actions"]:
                        item = spec["actions"][action]
                        self.assertEqual(item["name"], action)
                        self.assertEqual(item["native"], name)
                        self.assertIn(item["side_effect"], ("read", "write"))
                        self.assertIn("accepts", item)
                        self.assertIn("returns", item)
                        self.assertIn("parameters", item)


class GroupValidationTests(unittest.TestCase):
    def test_resource_accepts_string_or_snapshot_object(self) -> None:
        values = [
            "image:1",
            {"kind": "image", "ref": "image:1", "version": "v1"},
            {"kind": "image", "ref": "image:1", "version": None},
            {"kind": "image", "ref": "image:1", "version": "", "width": 4},
        ]
        for value in values:
            with self.subTest(value=value):
                result = phone.validate("media", {"action": "get", "resource": value})
                self.assertEqual(result["resource"], value)
        for bad in ("", "  ", {}, {"kind": "image"}, {"ref": "image:1"},
                    {"kind": "", "ref": "image:1"}, {"kind": "image", "ref": ""},
                    {"kind": "image", "ref": "image:1", "version": 3}):
            with self.subTest(bad=bad):
                with self.assertRaises(ToolError) as caught:
                    phone.validate("media", {"action": "get", "resource": bad})
                self.assertEqual(caught.exception.code, "INVALID_ARGUMENT")

    def test_action_specific_required_parameters(self) -> None:
        cases = [
            ("media", {"action": "get"}),
            ("media", {"action": "thumbnail"}),
            ("media", {"action": "read"}),
            ("video", {"action": "frame", "resource": "video:1"}),
            ("video", {"action": "info"}),
            ("audio", {"action": "extract", "resource": "video:1"}),
            ("contacts", {"action": "find_by_email"}),
            ("contacts", {"action": "find_by_phone"}),
            ("contacts", {"action": "get"}),
            ("calendar_list", {"action": "get"}),
            ("calendar_list", {"action": "events"}),
            ("notifications", {"action": "get"}),
            ("notifications", {"action": "delete"}),
            ("embedding", {"action": "text"}),
            ("embedding", {"action": "image"}),
            ("embedding", {"action": "audio"}),
            ("embedding", {"action": "similarity", "left": "v1"}),
            ("embedding", {"action": "batch"}),
            ("vectors", {"action": "get"}),
            ("vectors", {"action": "search"}),
            ("vectors", {"action": "sync", "limit": 0}),
            ("vision", {"action": "describe"}),
            ("annotation", {"action": "update", "resource": "image:1"}),
            ("annotation", {"action": "update", "resource": "image:1", "expected_revision": 0}),
            ("resources", {"action": "validate"}),
            ("resources", {"action": "validate_batch"}),
            ("resources", {"action": "resolve_batch"}),
            ("search", {}),
        ]
        for name, args in cases:
            with self.subTest(name=name, args=args):
                with self.assertRaises(ToolError) as caught:
                    phone.validate(name, args)
                self.assertEqual(caught.exception.code, "INVALID_ARGUMENT")

    def test_accepts_documented_action_arguments(self) -> None:
        cases = [
            ("media", {"action": "list", "types": ["image"], "limit": 2}),
            ("media", {"action": "get", "resource": {"kind": "image", "ref": "image:1", "version": "a"}}),
            ("media", {"action": "thumbnail", "resource": "image:1", "max_width": 128}),
            ("media", {"action": "read", "resource": "video:1"}),
            ("video", {"action": "info", "resource": "video:1"}),
            ("video", {"action": "frame", "resource": "video:1", "position_ms": 1000}),
            ("video", {"action": "frames", "resource": "video:1", "start_ms": 0, "end_ms": 1000, "interval_ms": 500}),
            ("audio", {"action": "tracks", "resource": "video:1"}),
            ("audio", {"action": "extract", "resource": "video:1", "start_ms": 0, "end_ms": 1000}),
            ("audio", {"action": "segments", "resource": "video:1", "start_ms": 0, "track_index": 0}),
            ("contacts", {"action": "list", "query": "张"}),
            ("contacts", {"action": "find_by_email", "email": "a@example.org"}),
            ("contacts", {"action": "find_by_phone", "phone": "13800000001"}),
            ("contacts", {"action": "get", "resource": "contact:lk1"}),
            ("contacts", {"action": "photo", "resource": "contact:lk1"}),
            ("calendar_list", {"action": "events", "start_date": "2026-12-19", "end_date": "2026-12-20"}),
            ("calendar_list", {"action": "get", "resource": "event:1"}),
            ("calendar_list", {"action": "attendees", "resource": "event:1"}),
            ("calendar_list", {"action": "reminders", "resource": "event:1"}),
            ("notifications", {"action": "status"}),
            ("notifications", {"action": "active"}),
            ("notifications", {"action": "list", "limit": 1}),
            ("notifications", {"action": "get", "resource": "notification:n1"}),
            ("notifications", {"action": "delete", "resource": "notification:n1"}),
            ("notifications", {"action": "prune", "from_time": 0, "to_time": 10}),
            ("notifications", {"action": "stats"}),
            ("embedding", {"action": "info"}),
            ("embedding", {"action": "text", "text": "猫"}),
            ("embedding", {"action": "image", "resource": "image:1"}),
            ("embedding", {"action": "audio", "resource": "audio:a1"}),
            ("embedding", {"action": "similarity", "left": "a", "right": "b"}),
            ("embedding", {"action": "batch", "inputs": ["猫", {"kind": "image", "ref": "image:1", "version": "v"}]}),
            ("vectors", {"action": "get", "resource": "embedding:1"}),
            ("vectors", {"action": "search", "vector": "embedding:1", "limit": 2}),
            ("vectors", {"action": "count"}),
            ("vectors", {"action": "stats"}),
            ("vectors", {"action": "sync"}),
            ("vectors", {"action": "sync", "sources": ["media"], "limit": 10, "cursor": "c1",
                         "from_time": 0, "to_time": 100, "modalities": ["image", "audio"]}),
            ("vision", {"action": "describe", "resource": "image:1"}),
            ("vision", {"action": "extract_text", "resource": "image:1"}),
            ("vision", {"action": "recognize_meme", "resource": "image:1"}),
            ("vision", {"action": "analyze", "resource": "image:1"}),
            ("annotation", {"action": "get", "resource": "image:1"}),
            ("annotation", {"action": "update", "resource": "image:1", "expected_revision": 0,
                            "changes": {"tags": ["测试别名"]}}),
            ("annotation", {"action": "delete", "resource": "image:1"}),
            ("annotation", {"action": "reset", "resource": "image:1", "expected_revision": 2}),
            ("resources", {"action": "validate", "resource": "image:1"}),
            ("resources", {"action": "exists", "resource": "image:1"}),
            ("resources", {"action": "can_read", "resource": "image:1"}),
            ("resources", {"action": "resolve", "resource": "image:1"}),
            ("resources", {"action": "validate_batch", "resources": ["image:1", "image:deleted"]}),
            ("resources", {"action": "resolve_batch", "resources": ["image:1", "image:deleted"]}),
            ("search", {"query": "猫", "sources": ["image"], "modalities": ["image"], "limit": 5}),
            ("search", {"query": {"kind": "image", "ref": "image:1", "version": "v"},
                        "sources": ["image"], "exclude_ids": ["image:1"], "limit": 1}),
        ]
        for name, args in cases:
            with self.subTest(name=name, args=args):
                result = phone.validate(name, args)
                self.assertEqual(result, args)

    def test_rejects_unknown_actions_and_fields(self) -> None:
        for name, args in [
            ("media", {}),
            ("vectors", {"action": "get"}),
            ("media", {"action": "delete"}),
            ("video", {"action": "frame", "resource": "video:1", "position_ms": -1}),
            ("audio", {"action": "extract", "resource": "video:1", "start_ms": 10, "end_ms": 10}),
            ("contacts", {"action": "find_by_email", "email": ""}),
            ("notifications", {"action": "list", "limit": 0}),
            ("embedding", {"action": "text", "text": 3}),
            ("embedding", {"action": "batch", "inputs": []}),
            ("vectors", {"action": "search", "vector": "v", "min_score": 2}),
            ("vision", {"action": "describe", "resource": "image:1", "evil": True}),
            ("annotation", {"action": "update", "resource": "image:1", "expected_revision": -1, "changes": {}}),
            ("annotation", {"action": "update", "resource": "image:1", "expected_revision": 0, "changes": []}),
            ("resources", {"action": "validate", "resource": "image:1", "resources": ["image:1"]}),
            ("resources", {"action": "resolve_batch", "resource": "image:1"}),
            ("search", {"query": "", "sources": ["image"]}),
            ("search", {"query": "猫", "action": "search"}),
            ("search", {"query": {}, "sources": ["image"]}),
        ]:
            with self.subTest(name=name, args=args):
                with self.assertRaises(ToolError) as caught:
                    phone.validate(name, args)
                self.assertEqual(caught.exception.code, "INVALID_ARGUMENT")

    def test_legacy_calendar_list_parameters_and_output(self) -> None:
        args = {"start_date": "2026-12-19", "end_date": "2026-12-20"}
        self.assertEqual(phone.validate("calendar_list", args), args)
        for bad in (
            {"start_date": "2026-12-19", "end_date": "2026-12-19"},
            {"start_date": "2026-12-19", "end_date": "2027-03-01"},
            {"start_date": "2026-02-30", "end_date": "2026-03-01"},
            {"start_date": "2026-12-19", "end_date": "2026-12-20", "action": "events", "extra": 1},
            {"start_date": "2026-12-19", "end_date": "2026-12-20", "extra": True},
        ):
            with self.subTest(bad=bad):
                with self.assertRaises(ToolError) as caught:
                    phone.validate("calendar_list", bad)
                self.assertEqual(caught.exception.code, "INVALID_ARGUMENT")


class GroupDeviceDispatchTests(unittest.TestCase):
    def test_generic_device_dispatch_passthrough_and_native_name(self) -> None:
        payload = {"items": [{"kind": "image", "ref": "image:1", "version": "v1"}], "next_cursor": None}
        seen: list[dict[str, Any]] = []

        def handler(request: dict[str, Any]) -> dict[str, Any]:
            seen.append(request)
            return text_result(json.dumps({"success": True, "data": payload}))

        args = {"action": "list", "types": ["image"]}
        with bridge_env(handler) as (_bridge, _):
            dev = device_module.Device()
            try:
                data, image = dev.call("media", args)
                self.assertEqual(data, payload)
                self.assertIsNone(image)
                self.assertNotIn("text", data)
                params = seen[-1]["params"]
                self.assertEqual(params["name"], "media")
                self.assertEqual(params["arguments"], args)

                plain = {"ref": "image:1", "tracks": [{"track_index": 0}]}
                handler_plain = lambda request: text_result(json.dumps(plain))  # noqa: E731
                # 新连接替换 handler 的简单方式：直接检查返回值即可。
                _ = handler_plain
            finally:
                dev.close()

    def test_plain_json_receipt_also_passthrough(self) -> None:
        payload = {"ref": "video:1", "tracks": [{"track_index": 0}]}

        def handler(request: dict[str, Any]) -> dict[str, Any]:
            self.assertEqual(request["params"]["name"], "audio")
            return text_result(json.dumps(payload))

        with bridge_env(handler):
            dev = device_module.Device()
            try:
                data, _ = dev.call("audio", {"action": "tracks", "resource": "video:1"})
                self.assertEqual(data, payload)
                self.assertNotIn("text", data)
            finally:
                dev.close()

    def test_calendar_list_legacy_uses_old_wire_shape_and_new_actions_keep_action(self) -> None:
        seen: list[dict[str, Any]] = []

        def handler(request: dict[str, Any]) -> dict[str, Any]:
            seen.append(request)
            return text_result(json.dumps({"success": True, "data": {"events": []}}))

        with bridge_env(handler):
            dev = device_module.Device()
            try:
                data, _ = dev.call("calendar_list", {"start_date": "2026-12-19", "end_date": "2026-12-20"})
                self.assertEqual(data, {"events": []})
                self.assertEqual(seen[-1]["params"]["name"], "calendar_list")
                self.assertEqual(seen[-1]["params"]["arguments"],
                                 {"start_date": "2026-12-19", "end_date": "2026-12-20"})
                dev.call("calendar_list", {"action": "events", "start_date": "2026-12-19", "end_date": "2026-12-20"})
                self.assertEqual(seen[-1]["params"]["arguments"],
                                 {"action": "events", "start_date": "2026-12-19", "end_date": "2026-12-20"})
            finally:
                dev.close()

    def test_write_action_timeout_marks_effect_possible(self) -> None:
        def handler(request: dict[str, Any]) -> dict[str, Any]:
            import time
            time.sleep(0.35)
            return text_result(json.dumps({"success": True, "data": {}}))

        with bridge_env(handler, timeout_ms=120):
            dev = device_module.Device()
            try:
                with self.assertRaises(ToolError) as caught:
                    dev.call("annotation", {"action": "update", "resource": "image:1",
                                            "expected_revision": 0, "changes": {"tags": ["x"]}})
                self.assertEqual(caught.exception.code, "TIMEOUT")
                self.assertEqual(caught.exception.effect, "possible")
            finally:
                dev.close()

        def read_handler(request: dict[str, Any]) -> dict[str, Any]:
            import time
            time.sleep(0.35)
            return text_result(json.dumps({"success": True, "data": {}}))

        with bridge_env(read_handler, timeout_ms=120):
            dev = device_module.Device()
            try:
                with self.assertRaises(ToolError) as caught:
                    dev.call("media", {"action": "list"})
                self.assertEqual(caught.exception.code, "TIMEOUT")
                self.assertEqual(caught.exception.effect, "none")
            finally:
                dev.close()

    def test_native_error_envelope_is_preserved(self) -> None:
        def handler(request: dict[str, Any]) -> dict[str, Any]:
            return text_result(json.dumps({
                "success": False,
                "error": {"code": "NOT_FOUND", "message": "资源不存在", "effect": "none"},
            }), is_error=True)

        with bridge_env(handler):
            dev = device_module.Device()
            try:
                with self.assertRaises(ToolError) as caught:
                    dev.call("media", {"action": "get", "resource": "image:deleted"})
                self.assertEqual(caught.exception.code, "NOT_FOUND")
                self.assertEqual(caught.exception.message, "资源不存在")
            finally:
                dev.close()

    def test_invalid_native_receipt_is_bridge_error(self) -> None:
        def handler(request: dict[str, Any]) -> dict[str, Any]:
            return text_result("不是 JSON")

        with bridge_env(handler):
            dev = device_module.Device()
            try:
                with self.assertRaises(ToolError) as caught:
                    dev.call("vectors", {"action": "stats"})
                self.assertEqual(caught.exception.code, "BRIDGE_ERROR")
            finally:
                dev.close()


class GroupBackendHostTests(unittest.TestCase):
    def test_host_dispatch_passthrough_and_normalized_args(self) -> None:
        script = (
            "import json, sys\n"
            "request = json.loads(sys.stdin.readline())\n"
            "data = {'echo_name': request['name'], 'echo_args': request['arguments'], 'items': [1, 2]}\n"
            "print(json.dumps({'success': True, 'data': data}, separators=(',', ':')))\n"
        )
        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch.dict(
                os.environ,
                {"HERMES_DEVICE_COMMAND": json.dumps([sys.executable, "-c", script])},
                clear=False,
            ):
                data, image = backend_module.Backend().call(
                    "vectors", {"action": "sync", "sources": ["media"], "limit": 3}
                )
                self.assertIsNone(image)
                self.assertEqual(data["echo_name"], "vectors")
                self.assertEqual(data["echo_args"], {"action": "sync", "sources": ["media"], "limit": 3})
                self.assertEqual(data["items"], [1, 2])

                legacy, _ = backend_module.Backend().call(
                    "calendar_list", {"start_date": "2026-12-19", "end_date": "2026-12-20"}
                )
                self.assertEqual(legacy["echo_name"], "calendar_list")
                self.assertEqual(legacy["echo_args"], {"start_date": "2026-12-19", "end_date": "2026-12-20"})


class GroupPluginCatalogTests(unittest.TestCase):
    def test_plugin_catalog_exposes_group_tools(self) -> None:
        sys.path.insert(0, str(TOOLS_DIR))
        from hermes_plugin.phone_tools import iter_phone_tools

        catalog = {registered: (raw, description, parameters)
                   for raw, registered, description, parameters in iter_phone_tools()}
        for group in [*GROUPS, "search"]:
            with self.subTest(group=group):
                registered = f"phone_{group}"
                self.assertIn(registered, catalog)
                raw, description, parameters = catalog[registered]
                self.assertEqual(raw, group)
                self.assertTrue(description.strip())
                self.assertIsInstance(parameters, dict)


if __name__ == "__main__":
    unittest.main()
