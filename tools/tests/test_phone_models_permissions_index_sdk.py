"""models / permissions / index 的 SDK 白盒测试：分组识别、位置绑定与对象方法。

即使设备尚未实现，分组 schema 的 ``sdk`` 元数据也必须生成正确的调用签名，并把
``index_source`` / ``index_job`` 快照绑定为可继续调用 ``sync()/pause()/resume()``
的资源对象；参数只序列化 ``kind/ref/version``。
"""

from __future__ import annotations

import copy
import inspect
import sys
import types
import unittest
from pathlib import Path
from typing import Any

TOOLS_DIR = Path(__file__).resolve().parents[1]
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

SDK_PATH = TOOLS_DIR / "hermes_plugin" / "phone_sdk.py"

MODEL_IDS = ("embedding", "vision")
SOURCE_IDS = ("image", "video", "audio", "contact", "calendar", "notification", "annotation")


def load_sdk() -> types.ModuleType:
    source = SDK_PATH.read_text(encoding="utf-8")
    module = types.ModuleType("phone_sdk_new_groups_under_test")
    module.__file__ = str(SDK_PATH)
    exec(compile(source, str(SDK_PATH), "exec"), module.__dict__)
    return module


def _schema(
    name: str,
    actions: list[str],
    properties: dict[str, Any],
    action_meta: dict[str, dict[str, Any]],
) -> dict[str, Any]:
    return {
        "name": f"phone_{name}",
        "description": f"{name} 分组。",
        "parameters": {
            "type": "object",
            "properties": {"action": {"type": "string", "enum": actions}, **properties},
            "required": ["action"],
            "additionalProperties": False,
        },
        "sdk": {
            "namespace": name,
            "actions": {
                action: {
                    "name": action,
                    "tool": name,
                    "native": name,
                    "parameters": meta["parameters"],
                    "required": meta.get("required", []),
                    "returns": meta["returns"],
                    "accepts": meta.get("accepts", []),
                    "side_effect": meta["side_effect"],
                }
                for action, meta in action_meta.items()
            },
        },
    }


RESOURCE_OBJECT = {
    "type": "object",
    "properties": {
        "kind": {"type": "string"},
        "ref": {"type": "string"},
        "version": {"type": ["string", "null"]},
    },
    "required": ["kind", "ref"],
}
RESOURCE = {"oneOf": [{"type": "string"}, RESOURCE_OBJECT]}

SCHEMAS: list[dict[str, Any]] = [
    _schema(
        "models",
        ["list", "info"],
        {
            "model": {"type": "string", "enum": list(MODEL_IDS)},
        },
        {
            "list": {
                "parameters": ["action"],
                "returns": "Page[Model]",
                "side_effect": "read",
            },
            "info": {
                "parameters": ["action", "model"],
                "required": ["model"],
                "returns": "Model",
                "side_effect": "read",
            },
        },
    ),
    _schema(
        "permissions",
        ["list"],
        {},
        {
            "list": {
                "parameters": ["action"],
                "returns": "Page[Permission]",
                "side_effect": "read",
            },
        },
    ),
    _schema(
        "index",
        ["status", "sources", "sync", "pause", "resume", "rebuild", "failures"],
        {
            "sources": {"type": "array", "items": {"type": "string", "enum": list(SOURCE_IDS)}},
            "resource": RESOURCE,
        },
        {
            "status": {
                "parameters": ["action"],
                "returns": "IndexStatus",
                "side_effect": "read",
            },
            "sources": {
                "parameters": ["action"],
                "returns": "Page[IndexSource]",
                "side_effect": "read",
            },
            "sync": {
                "parameters": ["action", "sources", "resource"],
                "returns": "IndexJob",
                "accepts": ["IndexSource"],
                "side_effect": "write",
            },
            "pause": {
                "parameters": ["action", "resource"],
                "required": ["resource"],
                "returns": "IndexJob",
                "accepts": ["IndexJob"],
                "side_effect": "write",
            },
            "resume": {
                "parameters": ["action", "resource"],
                "required": ["resource"],
                "returns": "IndexJob",
                "accepts": ["IndexJob"],
                "side_effect": "write",
            },
            "rebuild": {
                "parameters": ["action", "sources"],
                "returns": "IndexJob",
                "side_effect": "write",
            },
            "failures": {
                "parameters": ["action"],
                "returns": "Page[IndexFailure]",
                "side_effect": "read",
            },
        },
    ),
]


def ok(data: dict[str, Any]) -> dict[str, Any]:
    return {"success": True, "data": data}


def source_item(source_id: str) -> dict[str, Any]:
    return {
        "kind": "index_source",
        "ref": f"index_source:{source_id}",
        "version": "v1",
        "id": source_id,
        "state": "ready",
        "indexed": 1,
    }


def job_item(job_id: str, state: str = "running", sources: list[str] | None = None) -> dict[str, Any]:
    return {
        "kind": "index_job",
        "ref": f"index_job:{job_id}",
        "version": "v1",
        "id": job_id,
        "state": state,
        "sources": list(sources if sources is not None else ["image"]),
        "done": False,
    }


class FakeCall:
    def __init__(self, responder: Any = None) -> None:
        self.calls: list[tuple[str, dict[str, Any]]] = []
        self.responder = responder or (
            lambda full_name, args: ok({"value": 1})
        )

    def __call__(self, full_name: str, args: dict[str, Any]) -> Any:
        self.calls.append((full_name, copy.deepcopy(args)))
        value = self.responder(full_name, args) if callable(self.responder) else self.responder
        return copy.deepcopy(value)


class NewGroupSdkTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.sdk = load_sdk()
        cls.Phone = cls.sdk.Phone
        cls.PhoneError = cls.sdk.PhoneError

    def test_groups_are_discovered_from_action_enums_and_sdk_metadata(self) -> None:
        call = FakeCall()
        phone = self.Phone(SCHEMAS, call)

        self.assertIn("models", phone.tools())
        self.assertIn("permissions", phone.tools())
        self.assertIn("index", phone.tools())
        for action in ("list", "info"):
            self.assertTrue(callable(getattr(phone.models, action)))
        self.assertTrue(callable(phone.permissions.list))
        for action in ("status", "sources", "sync", "pause", "resume", "rebuild", "failures"):
            self.assertTrue(callable(getattr(phone.index, action)))
        self.assertEqual(call.calls, [])

        described = phone.describe("index.pause")
        self.assertEqual(described["parameters"]["properties"]["action"]["enum"], ["pause"])
        self.assertNotEqual(phone.describe("index.sources")["parameters"]["properties"]["action"]["enum"],
                            ["pause"])
        self.assertEqual(call.calls, [])

    def test_models_info_and_index_methods_use_documented_positional_arguments(self) -> None:
        calls = FakeCall()

        def responder(full_name: str, args: dict[str, Any]) -> Any:
            if full_name == "phone_models" and args.get("action") == "info":
                return ok({"id": args["model"], "state": "ready"})
            if full_name == "phone_models" and args.get("action") == "list":
                return ok({"items": [{"id": "embedding"}, {"id": "vision"}], "next_cursor": None})
            if full_name == "phone_permissions":
                return ok({"items": [{"id": "media", "status": "granted"}], "next_cursor": None})
            if full_name == "phone_index" and args.get("action") == "sync":
                return ok(job_item("sync-1"))
            if full_name == "phone_index" and args.get("action") == "pause":
                return ok(job_item("sync-1", "paused"))
            if full_name == "phone_index" and args.get("action") == "resume":
                return ok(job_item("sync-1", "running"))
            if full_name == "phone_index" and args.get("action") == "rebuild":
                return ok(job_item("rebuild-1"))
            if full_name == "phone_index" and args.get("action") == "status":
                return ok({"state": "idle"})
            if full_name == "phone_index" and args.get("action") == "sources":
                return ok({"items": [source_item("image")], "next_cursor": None})
            if full_name == "phone_index" and args.get("action") == "failures":
                return ok({"items": [{"id": "failure:1", "source": "image"}], "next_cursor": None})
            raise AssertionError((full_name, args))

        call = FakeCall(responder)
        phone = self.Phone(SCHEMAS, call)

        info_sig = inspect.signature(phone.models.info)
        self.assertEqual(info_sig.parameters["model"].kind, inspect.Parameter.POSITIONAL_OR_KEYWORD)
        self.assertIs(info_sig.parameters["model"].default, inspect.Parameter.empty)
        for action in ("pause", "resume"):
            sig = inspect.signature(getattr(phone.index, action))
            self.assertEqual(sig.parameters["resource"].kind,
                             inspect.Parameter.POSITIONAL_OR_KEYWORD)
            self.assertIs(sig.parameters["resource"].default, inspect.Parameter.empty)
        sync_sig = inspect.signature(phone.index.sync)
        self.assertEqual(sync_sig.parameters["resource"].kind,
                         inspect.Parameter.POSITIONAL_OR_KEYWORD)
        self.assertIsNone(sync_sig.parameters["resource"].default)

        self.assertEqual(
            [item.id for item in phone.models.list().items],
            ["embedding", "vision"],
        )
        self.assertEqual(call.calls[-1], ("phone_models", {"action": "list"}))
        info = phone.models.info("embedding")
        self.assertEqual(info.id, "embedding")
        self.assertEqual(call.calls[-1],
                         ("phone_models", {"action": "info", "model": "embedding"}))
        self.assertEqual(phone.models.info(model="vision").id, "vision")
        self.assertEqual(call.calls[-1],
                         ("phone_models", {"action": "info", "model": "vision"}))

        permissions = phone.permissions.list()
        self.assertEqual(permissions.items[0].id, "media")
        self.assertEqual(call.calls[-1], ("phone_permissions", {"action": "list"}))

        self.assertEqual(phone.index.status().state, "idle")
        self.assertEqual(call.calls[-1], ("phone_index", {"action": "status"}))
        sources = phone.index.sources()
        self.assertEqual([item.id for item in sources.items], ["image"])
        self.assertEqual(call.calls[-1], ("phone_index", {"action": "sources"}))

        job = phone.index.sync(sources=["image"])
        self.assertEqual(job.kind, "index_job")
        self.assertEqual(call.calls[-1],
                         ("phone_index", {"action": "sync", "sources": ["image"]}))
        job2 = phone.index.sync()
        self.assertEqual(job2.state, "running")
        self.assertEqual(call.calls[-1], ("phone_index", {"action": "sync"}))

        self.assertEqual(phone.index.pause(job).state, "paused")
        self.assertEqual(call.calls[-1], (
            "phone_index",
            {"action": "pause", "resource": {
                "kind": "index_job", "ref": "index_job:sync-1", "version": "v1",
            }},
        ))
        self.assertEqual(phone.index.resume(job).state, "running")
        self.assertEqual(call.calls[-1][1]["action"], "resume")
        self.assertEqual(call.calls[-1][1]["resource"]["ref"], "index_job:sync-1")

        rebuilt = phone.index.rebuild(sources=["image"])
        self.assertEqual(rebuilt.kind, "index_job")
        self.assertEqual(call.calls[-1],
                         ("phone_index", {"action": "rebuild", "sources": ["image"]}))
        self.assertEqual(phone.index.rebuild().kind, "index_job")
        self.assertEqual(call.calls[-1], ("phone_index", {"action": "rebuild"}))

        failures = phone.index.failures()
        self.assertEqual(failures.items[0].id, "failure:1")
        self.assertEqual(call.calls[-1], ("phone_index", {"action": "failures"}))

        with self.assertRaises(TypeError):
            phone.models.info()  # type: ignore[call-arg]
        with self.assertRaises(TypeError):
            phone.index.pause()  # type: ignore[call-arg]
        with self.assertRaises(TypeError):
            phone.models.list(extra=1)  # type: ignore[call-arg]

    def test_source_sync_and_job_methods_bind_snapshot_identity(self) -> None:
        view = {
            "kind": "index_source",
            "ref": "index_source:image",
            "version": "v1",
            "id": "image",
            "state": "ready",
            "extra": "不能进入 RPC",
        }
        job = {
            "kind": "index_job",
            "ref": "index_job:sync-1",
            "version": "v1",
            "id": "sync-1",
            "state": "running",
            "sources": ["image"],
            "extra": "不能进入 RPC",
        }

        def responder(full_name: str, args: dict[str, Any]) -> Any:
            action = args.get("action")
            if full_name == "phone_index" and action == "sources":
                return ok({"items": [view], "next_cursor": None})
            if full_name == "phone_index" and action == "sync":
                return ok(job)
            if full_name == "phone_index" and action == "pause":
                return ok({**job, "state": "paused"})
            if full_name == "phone_index" and action == "resume":
                return ok({**job, "state": "running"})
            raise AssertionError((full_name, args))

        call = FakeCall(responder)
        phone = self.Phone(SCHEMAS, call)
        sources = phone.index.sources()
        self.assertEqual(len(call.calls), 1)
        source = sources.items[0]
        self.assertEqual(source.id, "image")
        self.assertTrue(callable(source.sync))
        self.assertEqual(len(call.calls), 1)

        synced = source.sync()
        self.assertEqual(call.calls[-1], (
            "phone_index",
            {"action": "sync", "resource": {
                "kind": "index_source", "ref": "index_source:image", "version": "v1",
            }},
        ))
        self.assertEqual(synced.kind, "index_job")
        self.assertEqual(synced.ref, "index_job:sync-1")
        self.assertTrue(callable(synced.pause))
        self.assertTrue(callable(synced.resume))

        paused = synced.pause()
        self.assertEqual(paused.state, "paused")
        self.assertEqual(call.calls[-1], (
            "phone_index",
            {"action": "pause", "resource": {
                "kind": "index_job", "ref": "index_job:sync-1", "version": "v1",
            }},
        ))
        resumed = paused.resume()
        self.assertEqual(resumed.state, "running")
        self.assertEqual(call.calls[-1], (
            "phone_index",
            {"action": "resume", "resource": {
                "kind": "index_job", "ref": "index_job:sync-1", "version": "v1",
            }},
        ))

        # 直接调用分组方法同样接受已解码对象作为位置参数。
        self.assertEqual(phone.index.pause(synced).state, "paused")
        self.assertEqual(call.calls[-1][0], "phone_index")
        self.assertEqual(call.calls[-1][1]["action"], "pause")
        self.assertEqual(phone.index.resume(synced).state, "running")
        self.assertEqual(call.calls[-1][1]["action"], "resume")

    def test_actual_registry_metadata_drives_new_group_sdk(self) -> None:
        from hermes_mcp import phone as catalog

        schemas: list[dict[str, Any]] = []
        for raw, (description, parameters) in catalog.TOOLS.items():
            if raw == "diagnostics":
                continue
            item = {
                "name": f"phone_{raw}",
                "description": description,
                "parameters": copy.deepcopy(parameters),
            }
            spec = catalog.GROUP_SPECS.get(raw)
            if spec is not None:
                item["sdk"] = {
                    "namespace": spec["namespace"],
                    "actions": copy.deepcopy(spec["actions"]),
                }
            schemas.append(item)

        def responder(full_name: str, args: dict[str, Any]) -> Any:
            if full_name == "phone_models" and args.get("action") == "info":
                return ok({"id": args.get("model"), "state": "ready"})
            if full_name == "phone_models" and args.get("action") == "list":
                return ok({"items": [{"id": "embedding"}, {"id": "vision"}], "next_cursor": None})
            if full_name == "phone_permissions":
                return ok({"items": [{"id": "media", "status": "granted"}], "next_cursor": None})
            if full_name == "phone_index" and args.get("action") == "sources":
                return ok({"items": [source_item("image")], "next_cursor": None})
            if full_name == "phone_index" and args.get("action") == "sync":
                return ok(job_item("sync-1"))
            if full_name == "phone_index" and args.get("action") == "pause":
                return ok(job_item("sync-1", "paused"))
            if full_name == "phone_index" and args.get("action") == "resume":
                return ok(job_item("sync-1", "running"))
            if full_name == "phone_index" and args.get("action") == "status":
                return ok({"state": "idle"})
            if full_name == "phone_index" and args.get("action") == "failures":
                return ok({"items": [], "next_cursor": None})
            if full_name == "phone_index" and args.get("action") == "rebuild":
                return ok(job_item("rebuild-1"))
            raise AssertionError((full_name, args))

        call = FakeCall(responder)
        phone = self.Phone(schemas, call)
        for name in ("models", "permissions", "index"):
            self.assertIn(name, phone.tools())
        self.assertEqual(phone.models.info("embedding").id, "embedding")
        job = phone.index.sync(sources=["image"])
        self.assertEqual(job.kind, "index_job")
        self.assertEqual(job.pause().state, "paused")
        self.assertEqual(job.resume().state, "running")
        source = phone.index.sources().items[0]
        self.assertEqual(source.sync().kind, "index_job")
        self.assertEqual(call.calls[0], ("phone_models", {"action": "info", "model": "embedding"}))
        self.assertEqual(call.calls[1],
                         ("phone_index", {"action": "sync", "sources": ["image"]}))


if __name__ == "__main__":
    unittest.main()
