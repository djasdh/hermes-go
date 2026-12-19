"""models / permissions / index 新分组的白盒契约测试（schema、校验、元数据与分发）。

这些用例先于生产分组声明冻结契约：列表响应使用 ``items``，模型 id 为
``embedding`` / ``vision``，索引来源 id 为七种固定来源；任务对象用
``index_job`` 快照表示，索引来源对象用 ``index_source`` 快照表示。
"""

from __future__ import annotations

import copy
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any
from unittest import mock

TOOLS_DIR = Path(__file__).resolve().parents[1]
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

from hermes_mcp import backend as backend_module  # noqa: E402
from hermes_mcp import device as device_module  # noqa: E402
from hermes_mcp import phone  # noqa: E402
from hermes_mcp.common import ToolError  # noqa: E402
from tests.test_phone import bridge_env, text_result  # noqa: E402

MODEL_IDS = ("embedding", "vision")
SOURCE_IDS = ("image", "video", "audio", "contact", "calendar", "notification", "annotation")

GROUPS = {
    "models": ["list", "info"],
    "permissions": ["list"],
    "index": ["status", "sources", "sync", "pause", "resume", "rebuild", "failures"],
}

EXPECTED_METADATA: dict[str, dict[str, dict[str, Any]]] = {
    "models": {
        "list": {
            "parameters": ("action",),
            "required": (),
            "returns": "Page[Model]",
            "accepts": (),
            "side_effect": "read",
        },
        "info": {
            "parameters": ("action", "model"),
            "required": ("model",),
            "returns": "Model",
            "accepts": (),
            "side_effect": "read",
        },
    },
    "permissions": {
        "list": {
            "parameters": ("action",),
            "required": (),
            "returns": "Page[Permission]",
            "accepts": (),
            "side_effect": "read",
        },
    },
    "index": {
        "status": {
            "parameters": ("action",),
            "required": (),
            "returns": "IndexStatus",
            "accepts": (),
            "side_effect": "read",
        },
        "sources": {
            "parameters": ("action",),
            "required": (),
            "returns": "Page[IndexSource]",
            "accepts": (),
            "side_effect": "read",
        },
        "sync": {
            "parameters": ("action", "sources", "resource"),
            "required": (),
            "returns": "IndexJob",
            "accepts": ("IndexSource",),
            "side_effect": "write",
        },
        "pause": {
            "parameters": ("action", "resource"),
            "required": ("resource",),
            "returns": "IndexJob",
            "accepts": ("IndexJob",),
            "side_effect": "write",
        },
        "resume": {
            "parameters": ("action", "resource"),
            "required": ("resource",),
            "returns": "IndexJob",
            "accepts": ("IndexJob",),
            "side_effect": "write",
        },
        "rebuild": {
            "parameters": ("action", "sources"),
            "required": (),
            "returns": "IndexJob",
            "accepts": (),
            "side_effect": "write",
        },
        "failures": {
            "parameters": ("action",),
            "required": (),
            "returns": "Page[IndexFailure]",
            "accepts": (),
            "side_effect": "read",
        },
    },
}


def assert_invalid(test: unittest.TestCase, name: str, args: dict[str, Any]) -> None:
    with test.assertRaises(ToolError) as caught:
        phone.validate(name, args)
    test.assertEqual(caught.exception.code, "INVALID_ARGUMENT", (name, args))
    test.assertEqual(caught.exception.effect, "none", (name, args))


class NewGroupDeclarationTests(unittest.TestCase):
    def test_group_tools_are_registered_with_strict_action_schemas(self) -> None:
        for name, actions in GROUPS.items():
            with self.subTest(name=name):
                self.assertTrue(name in phone.TOOLS, f"缺少手机工具分组 {name}")
                description, schema = phone.TOOLS[name]
                self.assertTrue(description.strip())
                self.assertEqual(schema["type"], "object")
                self.assertIs(schema["additionalProperties"], False)
                self.assertEqual(schema["required"], ["action"])
                action = schema["properties"]["action"]
                self.assertEqual(action["type"], "string")
                self.assertEqual(action["enum"], actions)
        self.assertIn("model", phone.TOOLS["models"][1]["properties"])
        self.assertIn("sources", phone.TOOLS["index"][1]["properties"])
        self.assertIn("resource", phone.TOOLS["index"][1]["properties"])

    def test_group_specs_freeze_actions_side_effects_and_contracts(self) -> None:
        for name, actions in GROUPS.items():
            with self.subTest(name=name):
                self.assertTrue(name in phone.GROUP_SPECS, f"缺少 GROUP_SPECS[{name}]")
                self.assertEqual(phone.GROUP_ACTIONS[name], tuple(actions))
                self.assertTrue(name in phone.GROUP_TOOLS, f"缺少 GROUP_TOOLS[{name}]")
                spec = phone.GROUP_SPECS[name]
                self.assertEqual(spec["group"], name)
                self.assertEqual(spec["tool"], name)
                self.assertEqual(spec["native"], name)
                self.assertEqual(spec["namespace"], name)
                self.assertTrue(spec["description"].strip())
                self.assertEqual(set(spec["actions"]), set(actions))
                for action, expected in EXPECTED_METADATA[name].items():
                    with self.subTest(name=name, action=action):
                        item = spec["actions"][action]
                        self.assertEqual(item["name"], action)
                        self.assertEqual(item["tool"], name)
                        self.assertEqual(item["native"], name)
                        self.assertEqual(item["parameters"], expected["parameters"])
                        self.assertEqual(item["required"], expected["required"])
                        self.assertEqual(item["returns"], expected["returns"])
                        self.assertEqual(item["accepts"], expected["accepts"])
                        self.assertEqual(item["side_effect"], expected["side_effect"])
                        args = {"action": action}
                        self.assertEqual(phone.action_side_effect(name, args), expected["side_effect"])
                        self.assertEqual(
                            phone.is_write_action(name, args),
                            expected["side_effect"] == "write",
                        )

    def test_plugin_tool_catalog_exposes_new_groups(self) -> None:
        from hermes_plugin import phone_tools

        catalog = {
            registered: (raw, description, parameters)
            for raw, registered, description, parameters in phone_tools.iter_phone_tools()
        }
        for name in GROUPS:
            with self.subTest(name=name):
                registered = f"phone_{name}"
                self.assertTrue(registered in catalog, f"缺少插件工具 {registered}")
                raw, description, parameters = catalog[registered]
                self.assertEqual(raw, name)
                self.assertTrue(description.strip())
                self.assertEqual(parameters, phone.TOOLS[name][1])
        metadata = phone_tools.schema_metadata()
        for name in GROUPS:
            with self.subTest(name=name):
                item = metadata.get(f"phone_{name}")
                self.assertIsInstance(item, dict)
                self.assertEqual(item["namespace"], name)
                self.assertEqual(set(item["actions"]), set(GROUPS[name]))
                self.assertEqual(item["actions"], json.loads(json.dumps(
                    phone.GROUP_SPECS[name]["actions"], ensure_ascii=False
                )))


class ModelsAndPermissionsValidationTests(unittest.TestCase):
    def test_models_list_and_info_accept_documented_args(self) -> None:
        self.assertEqual(phone.validate("models", {"action": "list"}), {"action": "list"})
        for model_id in MODEL_IDS:
            with self.subTest(model=model_id):
                args = {"action": "info", "model": model_id}
                self.assertEqual(phone.validate("models", args), args)

    def test_models_reject_unknown_model_missing_and_extra_fields(self) -> None:
        for args in (
            {},
            {"action": "unknown"},
            {"action": "list", "model": "embedding"},
            {"action": "list", "extra": 1},
            {"action": "info"},
            {"action": "info", "model": "missing"},
            {"action": "info", "model": ""},
            {"action": "info", "model": " "},
            {"action": "info", "model": 1},
            {"action": "info", "model": None},
            {"action": "info", "model": "embedding", "extra": 1},
            {"action": "info", "model": "embedding", "resource": "image:1"},
            {"action": "delete"},
        ):
            with self.subTest(args=args):
                assert_invalid(self, "models", copy.deepcopy(args))

    def test_permissions_list_accepts_only_action(self) -> None:
        self.assertEqual(phone.validate("permissions", {"action": "list"}), {"action": "list"})
        for args in (
            {},
            {"action": "get"},
            {"action": "list", "resource": "image:1"},
            {"action": "list", "extra": True},
        ):
            with self.subTest(args=args):
                assert_invalid(self, "permissions", copy.deepcopy(args))


class IndexValidationTests(unittest.TestCase):
    def test_accepts_all_actions_and_documented_source_ids(self) -> None:
        valid = [
            {"action": "status"},
            {"action": "sources"},
            {"action": "failures"},
            {"action": "sync"},
            {"action": "sync", "sources": ["image"]},
            {"action": "sync", "sources": list(SOURCE_IDS)},
            {"action": "sync", "resource": "index_source:image"},
            {"action": "sync", "resource": {
                "kind": "index_source", "ref": "index_source:video", "version": "v1",
            }},
            {"action": "pause", "resource": "index_job:sync-1"},
            {"action": "pause", "resource": {
                "kind": "index_job", "ref": "index_job:sync-1", "version": "v1",
            }},
            {"action": "resume", "resource": "index_job:sync-1"},
            {"action": "resume", "resource": {
                "kind": "index_job", "ref": "index_job:sync-1", "version": "v1",
            }},
            {"action": "rebuild"},
            {"action": "rebuild", "sources": ["image"]},
            {"action": "rebuild", "sources": list(SOURCE_IDS)},
        ]
        for args in valid:
            with self.subTest(args=args):
                self.assertEqual(phone.validate("index", copy.deepcopy(args)), args)
        for source_id in SOURCE_IDS:
            with self.subTest(source=source_id):
                args = {"action": "sync", "sources": [source_id]}
                self.assertEqual(phone.validate("index", copy.deepcopy(args)), args)

    def test_accepts_source_and_job_snapshot_objects(self) -> None:
        source = {
            "kind": "index_source", "ref": "index_source:image", "version": "v1",
            "id": "image", "state": "ready",
        }
        job = {
            "kind": "index_job", "ref": "index_job:sync-1", "version": "v1",
            "id": "sync-1", "state": "running",
        }
        self.assertEqual(
            phone.validate("index", {"action": "sync", "resource": source}),
            {"action": "sync", "resource": source},
        )
        for action in ("pause", "resume"):
            with self.subTest(action=action):
                args = {"action": action, "resource": job}
                self.assertEqual(phone.validate("index", copy.deepcopy(args)), args)

    def test_rejects_unknown_actions_fields_and_invalid_sources(self) -> None:
        for args in (
            {},
            {"action": "delete"},
            {"action": "status", "extra": 1},
            {"action": "sources", "sources": ["image"]},
            {"action": "failures", "resource": "index_job:sync-1"},
            {"action": "sync", "sources": []},
            {"action": "sync", "sources": "image"},
            {"action": "sync", "sources": ["image", "image"]},
            {"action": "sync", "sources": ["media"]},
            {"action": "sync", "sources": ["unknown"]},
            {"action": "sync", "sources": [1]},
            {"action": "sync", "sources": ["image"], "resource": "index_source:image"},
            {"action": "sync", "resource": ""},
            {"action": "sync", "resource": " "},
            {"action": "sync", "resource": "image:1"},
            {"action": "sync", "resource": {"kind": "index_source"}},
            {"action": "sync", "resource": {"ref": "index_source:image"}},
            {"action": "sync", "resource": 1},
            {"action": "pause"},
            {"action": "pause", "resource": ""},
            {"action": "pause", "resource": " "},
            {"action": "pause", "resource": "index_job:"},
            {"action": "pause", "resource": {"kind": "index_job"}},
            {"action": "pause", "resource": {"ref": "index_job:sync-1"}},
            {"action": "pause", "resource": 2},
            {"action": "resume"},
            {"action": "resume", "resource": None},
            {"action": "rebuild", "sources": []},
            {"action": "rebuild", "sources": ["unknown"]},
            {"action": "rebuild", "sources": "image"},
            {"action": "rebuild", "resource": "index_job:sync-1"},
        ):
            with self.subTest(args=args):
                assert_invalid(self, "index", copy.deepcopy(args))


class NewGroupDispatchTests(unittest.TestCase):
    def test_device_passthrough_and_native_names(self) -> None:
        seen: list[dict[str, Any]] = []

        def handler(request: dict[str, Any]) -> dict[str, Any]:
            seen.append(request)
            name = request["params"]["name"]
            if name == "models":
                payload = {"items": [{"id": "embedding"}, {"id": "vision"}], "next_cursor": None}
            elif name == "permissions":
                payload = {"items": [{"id": "media", "status": "granted"}], "next_cursor": None}
            else:
                payload = {"kind": "index_job", "ref": "index_job:sync-1", "version": "v1",
                           "state": "running"}
            return text_result(json.dumps({"success": True, "data": payload}))

        with bridge_env(handler):
            dev = device_module.Device()
            try:
                models, image = dev.call("models", {"action": "list"})
                self.assertIsNone(image)
                self.assertEqual([item["id"] for item in models["items"]], ["embedding", "vision"])
                self.assertEqual(seen[-1]["params"]["name"], "models")
                self.assertEqual(seen[-1]["params"]["arguments"], {"action": "list"})

                permissions, _ = dev.call("permissions", {"action": "list"})
                self.assertEqual(permissions["items"][0]["id"], "media")
                self.assertEqual(seen[-1]["params"]["name"], "permissions")

                job_args = {"action": "sync", "sources": ["image"]}
                job, _ = dev.call("index", job_args)
                self.assertEqual(job["kind"], "index_job")
                self.assertEqual(seen[-1]["params"]["name"], "index")
                self.assertEqual(seen[-1]["params"]["arguments"], job_args)
            finally:
                dev.close()

    def test_write_timeout_marks_possible_and_read_timeout_stays_none(self) -> None:
        def slow(request: dict[str, Any]) -> dict[str, Any]:
            import time
            time.sleep(0.35)
            return text_result(json.dumps({"success": True, "data": {}}))

        with bridge_env(slow, timeout_ms=120):
            dev = device_module.Device()
            try:
                with self.assertRaises(ToolError) as caught:
                    dev.call("index", {"action": "pause", "resource": "index_job:sync-1"})
                self.assertEqual(caught.exception.code, "TIMEOUT")
                self.assertEqual(caught.exception.effect, "possible")
                with self.assertRaises(ToolError) as caught:
                    dev.call("index", {"action": "sources"})
                self.assertEqual(caught.exception.code, "TIMEOUT")
                self.assertEqual(caught.exception.effect, "none")
            finally:
                dev.close()

    def test_backend_host_passthrough_for_new_groups(self) -> None:
        script = (
            "import json, sys\n"
            "request = json.loads(sys.stdin.readline())\n"
            "data = {'echo_name': request['name'], 'echo_args': request['arguments'],\n"
            "        'items': [1]}\n"
            "print(json.dumps({'success': True, 'data': data}, separators=(',', ':')))\n"
        )
        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch.dict(
                os.environ,
                {"HERMES_DEVICE_COMMAND": json.dumps([sys.executable, "-c", script])},
                clear=False,
            ):
                data, _ = backend_module.Backend().call(
                    "models", {"action": "info", "model": "embedding"}
                )
                self.assertEqual(data["echo_name"], "models")
                self.assertEqual(data["echo_args"], {"action": "info", "model": "embedding"})
                index_data, _ = backend_module.Backend().call(
                    "index", {"action": "sync", "sources": ["image"]}
                )
                self.assertEqual(index_data["echo_name"], "index")
                self.assertEqual(index_data["echo_args"],
                                 {"action": "sync", "sources": ["image"]})


if __name__ == "__main__":
    unittest.main()
