"""手机对象 SDK 白盒测试：先于实现固定对象、分页、方法绑定与无隐式 RPC。"""

from __future__ import annotations

import copy
import inspect
import json
import sys
import types
import unittest
from pathlib import Path
from typing import Any

TOOLS_DIR = Path(__file__).resolve().parents[1]
SDK_PATH = TOOLS_DIR / "hermes_plugin" / "phone_sdk.py"


def load_sdk() -> types.ModuleType:
    source = SDK_PATH.read_text(encoding="utf-8")
    module = types.ModuleType("phone_objects_sdk_under_test")
    module.__file__ = str(SDK_PATH)
    exec(compile(source, str(SDK_PATH), "exec"), module.__dict__)
    return module


def _obj(description: str, properties: dict[str, Any], required: list[str] | None = None) -> dict[str, Any]:
    schema: dict[str, Any] = {
        "type": "object",
        "properties": properties,
        "additionalProperties": False,
    }
    if required:
        schema["required"] = required
    return {"description": description, "parameters": schema}


RESOURCE = {
    "type": "object",
    "properties": {
        "kind": {"type": "string"},
        "ref": {"type": "string"},
        "version": {"type": "string"},
    },
    "required": ["kind", "ref"],
}

SCHEMAS: list[dict[str, Any]] = [
    {"name": "phone_media", **_obj(
        "媒体库访问。",
        {
            "action": {"type": "string", "enum": ["access", "albums", "list", "get", "thumbnail", "read"]},
            "resource": RESOURCE,
            "types": {"type": "array", "items": {"type": "string"}},
            "limit": {"type": "integer"},
            "cursor": {"type": "string"},
        },
        ["action"],
    )},
    {"name": "phone_video", **_obj(
        "视频信息与帧。",
        {
            "action": {"type": "string", "enum": ["info", "frame", "frames"]},
            "resource": RESOURCE,
            "position_ms": {"type": "integer"},
        },
        ["action", "resource"],
    )},
    {"name": "phone_audio", **_obj(
        "音轨与音频片段。",
        {
            "action": {"type": "string", "enum": ["tracks", "extract", "segments"]},
            "resource": RESOURCE,
            "start_ms": {"type": "integer"},
            "end_ms": {"type": "integer"},
            "track": {"type": "integer"},
        },
        ["action", "resource"],
    )},
    {"name": "phone_contacts", **_obj(
        "联系人。",
        {
            "action": {"type": "string", "enum": ["list", "get", "find_by_email", "find_by_phone", "photo"]},
            "resource": RESOURCE,
            "email": {"type": "string"},
            "phone": {"type": "string"},
        },
        ["action"],
    )},
    {"name": "phone_calendar_list", **_obj(
        "日历与日程。",
        {
            "action": {"type": "string", "enum": ["events", "get", "attendees", "reminders"]},
            "resource": RESOURCE,
            "start_date": {"type": "string"},
            "end_date": {"type": "string"},
        },
        ["action"],
    )},
    {"name": "phone_notifications", **_obj(
        "通知历史。",
        {
            "action": {"type": "string", "enum": ["status", "active", "list", "get", "delete", "prune", "stats"]},
            "resource": RESOURCE,
            "limit": {"type": "integer"},
            "cursor": {"type": "string"},
        },
        ["action"],
    )},
    {"name": "phone_embedding", **_obj(
        "向量编码。",
        {
            "action": {"type": "string", "enum": ["info", "text", "image", "audio", "similarity", "batch"]},
            "resource": RESOURCE,
            "text": {"type": "string"},
            "left": RESOURCE,
            "right": RESOURCE,
            "inputs": {"type": "array"},
        },
        ["action"],
    )},
    {"name": "phone_vectors", **_obj(
        "向量库。",
        {
            "action": {"type": "string", "enum": ["get", "search", "count", "stats", "similarity"]},
            "resource": RESOURCE,
            "vector": RESOURCE,
            "left": RESOURCE,
            "right": RESOURCE,
            "limit": {"type": "integer"},
            "cursor": {"type": "string"},
        },
        ["action"],
    )},
    {"name": "phone_vision", **_obj(
        "视觉理解。",
        {
            "action": {"type": "string", "enum": ["describe", "extract_text", "recognize_meme", "analyze"]},
            "resource": RESOURCE,
        },
        ["action", "resource"],
    )},
    {"name": "phone_annotation", **_obj(
        "显式标注。",
        {
            "action": {"type": "string", "enum": ["get", "update", "delete", "reset"]},
            "resource": RESOURCE,
            "expected_revision": {"type": "integer"},
            "changes": {"type": "object"},
        },
        ["action", "resource"],
    )},
    {"name": "phone_resources", **_obj(
        "资源校验与批量操作。",
        {
            "action": {"type": "string", "enum": [
                "validate", "exists", "can_read", "resolve",
                "validate_batch", "resolve_batch",
            ]},
            "resource": RESOURCE,
            "resources": {"type": "array", "items": RESOURCE},
        },
        ["action"],
    )},
    {"name": "phone_search", **_obj(
        "统一搜索。",
        {
            "query": {"type": ["string", "object"]},
            "sources": {"type": "array"},
            "modalities": {"type": "array"},
            "limit": {"type": "integer"},
            "exclude_ids": {"type": "array"},
        },
        ["query"],
    )},
    {"name": "phone_intent", **_obj(
        "旧版意图工具。",
        {
            "kind": {"type": "string"},
            "number": {"type": "string"},
        },
        ["kind"],
    )},
    {"name": "phone_diagnostics", **_obj("诊断", {"action": {"type": "string", "enum": ["run"]}})},
]


def schema_for(name: str) -> dict[str, Any]:
    for item in SCHEMAS:
        if item["name"] == name:
            return copy.deepcopy(item)
    raise KeyError(name)


class FakeCall:
    def __init__(self, response: Any = None) -> None:
        self.response = response if response is not None else {"success": True, "data": {"value": 1}}
        self.calls: list[tuple[str, dict[str, Any]]] = []

    def __call__(self, full_name: str, args: dict[str, Any]) -> Any:
        self.calls.append((full_name, copy.deepcopy(args)))
        if callable(self.response):
            value = self.response(full_name, args)
            return copy.deepcopy(value)
        return copy.deepcopy(self.response)


def ok(data: dict[str, Any]) -> dict[str, Any]:
    return {"success": True, "data": data}


class PhoneObjectSdkTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.sdk = load_sdk()
        cls.Phone = cls.sdk.Phone
        cls.PhoneError = cls.sdk.PhoneError

    def test_discovers_groups_from_action_enum_and_keeps_legacy_direct_tool(self) -> None:
        call = FakeCall()
        phone = self.Phone(SCHEMAS, call)
        self.assertIn("media", phone.tools())
        for group in ("video", "audio", "contacts", "calendar_list", "notifications",
                      "embedding", "vectors", "vision", "annotation", "resources", "search"):
            self.assertIn(group, phone.tools())
        self.assertNotIn("embed", phone.tools())
        self.assertNotIn("diagnostics", phone.tools())
        self.assertFalse(hasattr(phone, "diagnostics"))
        self.assertIs(phone.calendar, phone.calendar_list)
        self.assertTrue(callable(phone.embed))
        self.assertEqual(call.calls, [])

        self.assertTrue(callable(phone.media.list))
        self.assertTrue(callable(phone.media.get))
        self.assertTrue(callable(phone.embedding.similarity))
        self.assertTrue(callable(phone.resources.resolve_batch))
        self.assertTrue(callable(phone.search))
        self.assertFalse(hasattr(phone.media, "not_an_action"))
        self.assertFalse(hasattr(phone.media, "action"))
        self.assertEqual(call.calls, [])

        described = phone.describe("media")
        self.assertEqual(described["name"], "phone_media")
        self.assertIn("get", described["parameters"]["properties"]["action"]["enum"])
        described["parameters"]["properties"]["action"]["enum"].clear()
        self.assertIn("get", phone.describe("media")["parameters"]["properties"]["action"]["enum"])
        scoped = phone.describe("media.get")
        self.assertEqual(scoped["parameters"]["properties"]["action"]["enum"], ["get"])
        self.assertEqual(call.calls, [])

    def test_method_signatures_bind_first_positional_key_and_special_cases(self) -> None:
        call = FakeCall()
        phone = self.Phone(SCHEMAS, call)

        sig = inspect.signature(phone.video.frame)
        self.assertNotIn("action", sig.parameters)
        self.assertEqual(sig.parameters["resource"].kind, inspect.Parameter.POSITIONAL_OR_KEYWORD)
        self.assertEqual(sig.parameters["resource"].default, inspect.Parameter.empty)

        resource = {"kind": "image", "ref": "image:1", "version": "v1", "extra": "drop"}
        phone.media.get(resource)
        self.assertEqual(call.calls[-1], (
            "phone_media",
            {"action": "get", "resource": resource},
        ))

        # 位置参数键：text / vector / left+right / inputs / resources / query。
        phone.embedding.text("猫")
        self.assertEqual(call.calls[-1], ("phone_embedding", {"action": "text", "text": "猫"}))
        phone.vectors.search(resource, limit=2)
        self.assertEqual(call.calls[-1], (
            "phone_vectors",
            {"action": "search", "vector": resource, "limit": 2},
        ))
        phone.embedding.similarity(resource, {"kind": "image", "ref": "image:2"})
        self.assertEqual(call.calls[-1], (
            "phone_embedding",
            {"action": "similarity", "left": resource, "right": {"kind": "image", "ref": "image:2"}},
        ))
        phone.embedding.batch([resource])
        self.assertEqual(call.calls[-1], (
            "phone_embedding",
            {"action": "batch", "inputs": [resource]},
        ))
        phone.resources.resolve_batch([resource, "image:deleted", resource])
        self.assertEqual(call.calls[-1], (
            "phone_resources",
            {"action": "resolve_batch", "resources": [resource, "image:deleted", resource]},
        ))
        phone.resources.validate_batch([resource])
        self.assertEqual(call.calls[-1], (
            "phone_resources",
            {"action": "validate_batch", "resources": [resource]},
        ))
        phone.search("猫", sources=["image"], limit=1)
        self.assertEqual(call.calls[-1], (
            "phone_search",
            {"query": "猫", "sources": ["image"], "limit": 1},
        ))
        # 没有独立 phone_embed 注册：按输入 kind 分派到 embedding 动作。
        phone.embed(resource)
        self.assertEqual(call.calls[-1], (
            "phone_embedding",
            {"action": "image", "resource": resource},
        ))
        phone.embed("猫文本")
        self.assertEqual(call.calls[-1], (
            "phone_embedding",
            {"action": "text", "text": "猫文本"},
        ))
        audio = {"kind": "audio", "ref": "audio:1", "version": "v1"}
        phone.embed(audio)
        self.assertEqual(call.calls[-1], (
            "phone_embedding",
            {"action": "audio", "resource": audio},
        ))
        with self.assertRaises(self.PhoneError):
            phone.embed({"kind": "unknown", "ref": "x:1"})
        # 旧式日历直接调用仍保留。
        phone.calendar_list(start_date="2026-12-19", end_date="2026-12-20")
        self.assertEqual(call.calls[-1], (
            "phone_calendar_list",
            {"start_date": "2026-12-19", "end_date": "2026-12-20"},
        ))

        with self.assertRaises(TypeError):
            phone.media.get(resource, extra=1)  # type: ignore[call-arg]
        with self.assertRaises(TypeError):
            phone.video.info()  # type: ignore[call-arg]
        with self.assertRaises(TypeError):
            phone.search()  # type: ignore[call-arg]

    def test_decodes_objects_nested_records_pages_and_scalars(self) -> None:
        snapshot = {
            "kind": "image",
            "ref": "image:1",
            "version": "v1",
            "width": 100,
            "meta": {"camera": "x", "nested": {"ok": True}, "value": {"keep": 1}},
            "samples": [{"id": 1}, {"id": 2}],
        }

        def responder(full_name: str, args: dict[str, Any]) -> Any:
            if full_name == "phone_media":
                return ok(snapshot)
            if full_name == "phone_resources":
                return ok({"value": 7})
            if full_name == "phone_search":
                return ok({
                    "items": [
                        {"kind": "image", "ref": "image:1", "version": "v1", "score": 0.9},
                        {"kind": "image", "ref": "image:2", "version": "v2", "score": 0.4},
                    ],
                    "next_cursor": "c2",
                    "coverage": {"image": "full"},
                })
            if full_name == "phone_notifications":
                return ok({
                    "items": [{"kind": "notification", "ref": "notification:1", "version": "n1"}],
                    "next_cursor": None,
                    "plain": {"ref": "not-a-contract", "label": "普通字典"},
                })
            raise AssertionError((full_name, args))

        call = FakeCall(responder)
        phone = self.Phone(SCHEMAS, call)

        image = phone.media.get("image:1")
        self.assertEqual(image.kind, "image")
        self.assertEqual(image["ref"], "image:1")
        self.assertEqual(image.meta.camera, "x")
        self.assertEqual(image.meta["nested"].ok, True)
        self.assertEqual(image.meta.value.keep, 1)
        self.assertEqual(image.get("ref"), "image:1")
        self.assertEqual(image.samples[1].id, 2)
        self.assertIsInstance(image, dict)
        self.assertEqual(json.loads(json.dumps(image))["ref"], "image:1")
        # 普通嵌套字典即使带 ref/kind 也不升级为带方法的资源对象。
        self.assertFalse(hasattr(image.meta, "thumbnail"))
        self.assertEqual(hash(image), hash(image))
        self.assertEqual(image, image)
        self.assertEqual(call.calls, [("phone_media", {"action": "get", "resource": "image:1"})])

        self.assertEqual(phone.resources.exists("image:1"), 7)

        page = phone.search("猫", sources=["image"])
        self.assertFalse(call.calls[-1][1].get("cursor"))
        self.assertEqual(len(page), 2)
        self.assertTrue(page)
        self.assertEqual(page.items[0].score, 0.9)
        self.assertEqual(page["items"][1]["ref"], "image:2")
        self.assertEqual(page.next_cursor, "c2")
        self.assertEqual(page.coverage["image"], "full")
        self.assertEqual(page[0].ref, "image:1")
        self.assertEqual([item.ref for item in page[1:]], ["image:2"])
        self.assertFalse(callable(page.items))
        self.assertEqual([item.ref for item in page], ["image:1", "image:2"])
        self.assertEqual(len(call.calls), 3)

        notices = phone.notifications.list(limit=1)
        self.assertEqual(notices.plain["ref"], "not-a-contract")
        self.assertFalse(hasattr(notices.plain, "thumbnail"))
        self.assertEqual(notices.plain.label, "普通字典")
        self.assertEqual(notices[0].ref, "notification:1")
        self.assertFalse(notices.next_cursor)
        with self.assertRaises(KeyError):
            notices["missing"]

    def test_serializes_only_identity_recursively_and_rejects_bad_arguments(self) -> None:
        call = FakeCall(lambda full_name, args: ok({
            "kind": "image", "ref": "image:1", "version": "v1", "score": 0.9,
        }))
        phone = self.Phone(SCHEMAS, call)
        image = phone.media.get("image:1")
        call.calls.clear()

        phone.resources.validate(image)
        self.assertEqual(call.calls[-1][1], {
            "action": "validate",
            "resource": {"kind": "image", "ref": "image:1", "version": "v1"},
        })

        # 嵌套字典与列表递归保留，资源对象仅传身份。
        phone.resources.resolve_batch([image, {"ref": "raw", "x": [image]}])
        self.assertEqual(call.calls[-1][1]["resources"][0], {
            "kind": "image", "ref": "image:1", "version": "v1",
        })
        self.assertEqual(call.calls[-1][1]["resources"][1]["x"][0], {
            "kind": "image", "ref": "image:1", "version": "v1",
        })

        before = len(call.calls)
        cyclic: list[Any] = []
        cyclic.append(cyclic)
        with self.assertRaises(self.PhoneError):
            phone.resources.resolve_batch(cyclic)
        cyclic_dict: dict[str, Any] = {}
        cyclic_dict["self"] = cyclic_dict
        with self.assertRaises(self.PhoneError):
            phone.resources.resolve(cyclic_dict)
        with self.assertRaises(self.PhoneError):
            phone.media.get(object())
        page_call = FakeCall(ok({
            "items": [{"kind": "image", "ref": "image:1", "version": "v1"}],
            "next_cursor": None,
        }))
        page_phone = self.Phone(SCHEMAS, page_call)
        page = page_phone.search("猫")
        page_call.calls.clear()
        before = len(call.calls)
        with self.assertRaises(self.PhoneError):
            phone.resources.resolve(page)
        self.assertEqual(page_call.calls, [])
        self.assertEqual(len(call.calls), before)

    def test_object_methods_bind_registered_operations(self) -> None:
        responses = {
            ("phone_media", "get"): {"kind": "video", "ref": "video:1", "version": "v1", "duration_ms": 5000},
            ("phone_media", "thumbnail"): {"kind": "image", "ref": "thumb:1", "version": "v1"},
            ("phone_video", "frame"): {
                "kind": "image", "ref": "frame:1", "version": "v1",
                "timestamp_ms": 1000, "source": {"ref": "video:1"},
            },
            ("phone_audio", "extract"): {
                "kind": "audio", "ref": "audio:1", "version": "v1",
                "start_ms": 0, "end_ms": 1000,
            },
            ("phone_calendar_list", "events"): {
                "items": [{"kind": "event", "ref": "event:1", "version": "v1", "title": "会"}],
                "next_cursor": None,
            },
            ("phone_calendar_list", "attendees"): {
                "items": [{"kind": "contact", "ref": "contact:1", "version": "v1", "email": "a@example.org"}],
                "next_cursor": None,
            },
            ("phone_embedding", "audio"): {
                "kind": "embedding", "ref": "embedding:1", "version": "v1",
                "space_id": "space-a", "dimensions": 768,
            },
            ("phone_embedding", "similarity"): {"value": 0.75},
            ("phone_search", None): {
                "items": [{"kind": "image", "ref": "image:1", "version": "v1", "score": 0.9}],
                "next_cursor": None,
            },
        }

        def responder(full_name: str, args: dict[str, Any]) -> Any:
            key = (full_name, args.get("action"))
            if key not in responses and full_name == "phone_search":
                key = (full_name, None)
            return ok(copy.deepcopy(responses[key]))

        call = FakeCall(responder)
        phone = self.Phone(SCHEMAS, call)

        video = phone.media.get("video:1")
        self.assertEqual(call.calls, [("phone_media", {"action": "get", "resource": "video:1"})])
        # 访问属性、比较、哈希、repr 不触发 RPC。
        self.assertEqual(video.duration_ms, 5000)
        self.assertEqual(repr(video), repr(video))
        self.assertEqual(video, video)
        hash(video)
        self.assertEqual(len(call.calls), 1)

        frame = video.frame(position_ms=1000)
        self.assertEqual(call.calls[-1], (
            "phone_video",
            {
                "action": "frame",
                "resource": {"kind": "video", "ref": "video:1", "version": "v1"},
                "position_ms": 1000,
            },
        ))
        self.assertEqual(frame.kind, "image")
        self.assertEqual(frame.timestamp_ms, 1000)
        self.assertEqual(frame.source.ref, "video:1")
        self.assertEqual(len(call.calls), 2)

        clip = video.audio(start_ms=0, end_ms=1000)
        self.assertEqual(call.calls[-1], (
            "phone_audio",
            {
                "action": "extract",
                "resource": {"kind": "video", "ref": "video:1", "version": "v1"},
                "start_ms": 0,
                "end_ms": 1000,
            },
        ))
        self.assertEqual(clip.start_ms, 0)
        self.assertEqual(clip.end_ms, 1000)

        event = phone.calendar.events(start_date="2026-12-19", end_date="2026-12-20")[0]
        people = event.attendees()
        self.assertEqual(call.calls[-1], (
            "phone_calendar_list",
            {
                "action": "attendees",
                "resource": {"kind": "event", "ref": "event:1", "version": "v1"},
            },
        ))
        self.assertEqual(people[0].email, "a@example.org")

        embedding = phone.embedding.audio(clip)
        self.assertEqual(embedding.dimensions, 768)
        self.assertEqual(embedding.space_id, "space-a")
        score = embedding.similarity(embedding)
        self.assertEqual(score, 0.75)
        self.assertEqual(call.calls[-1], (
            "phone_embedding",
            {
                "action": "similarity",
                "left": {"kind": "embedding", "ref": "embedding:1", "version": "v1"},
                "right": {"kind": "embedding", "ref": "embedding:1", "version": "v1"},
            },
        ))

        hit = phone.search("猫", sources=["image"])[0]
        thumb = hit.thumbnail()
        self.assertEqual(call.calls[-1], (
            "phone_media",
            {
                "action": "thumbnail",
                "resource": {"kind": "image", "ref": "image:1", "version": "v1"},
            },
        ))
        self.assertEqual(thumb.ref, "thumb:1")
        self.assertTrue(callable(hit.thumbnail))
        with self.assertRaises(AttributeError):
            getattr(hit, "definitely_missing")

    def test_page_iter_is_lazy_and_aborts_on_non_advancing_cursor(self) -> None:
        pages = [
            {
                "items": [
                    {"kind": "image", "ref": "image:1", "version": "v1"},
                    {"kind": "image", "ref": "image:2", "version": "v1"},
                ],
                "next_cursor": "c2",
                "coverage": None,
            },
            {
                "items": [
                    {"kind": "image", "ref": "image:3", "version": "v1"},
                    {"kind": "image", "ref": "image:4", "version": "v1"},
                ],
                "next_cursor": "c3",
                "coverage": None,
            },
            {
                "items": [{"kind": "image", "ref": "image:5", "version": "v1"}],
                "next_cursor": None,
                "coverage": None,
            },
        ]

        def responder(full_name: str, args: dict[str, Any]) -> Any:
            cursor = args.get("cursor")
            index = {None: 0, "c2": 1, "c3": 2}[cursor]
            return ok(copy.deepcopy(pages[index]))

        call = FakeCall(responder)
        phone = self.Phone(SCHEMAS, call)

        iterator = phone.media.iter(types=["image"], limit=2)
        self.assertEqual(call.calls, [])
        first = next(iterator)
        self.assertEqual(first.ref, "image:1")
        self.assertEqual(len(call.calls), 1)

        iterator2 = phone.media.iter(types=["image"], limit=2)
        refs = [item.ref for item in iterator2]
        self.assertEqual(refs, [f"image:{index}" for index in range(1, 6)])
        # 第一次提前退出的迭代只请求 1 页；完整遍历再请求 3 页。
        self.assertEqual(len(call.calls), 4)
        self.assertEqual(call.calls[-1][1]["action"], "list")
        self.assertEqual(call.calls[-1][1]["limit"], 2)
        self.assertEqual(call.calls[-1][1]["cursor"], "c3")

        # page.iter() 同样惰性翻页。
        call.calls.clear()
        page = phone.media.list(types=["image"], limit=2)
        self.assertEqual(len(call.calls), 1)
        page_it = page.iter()
        self.assertEqual(next(page_it).ref, "image:1")
        self.assertEqual(len(call.calls), 1)
        rest = [item.ref for item in page_it]
        self.assertEqual(rest, [f"image:{index}" for index in range(2, 6)])
        self.assertEqual(len(call.calls), 3)
        self.assertTrue(all(call_item[1]["action"] == "list" for call_item in call.calls))

        # 重复游标必须报错而不是无限循环。
        stuck_calls = FakeCall(ok({
            "items": [{"kind": "image", "ref": "image:1", "version": "v1"}],
            "next_cursor": "stuck",
        }))
        stuck_phone = self.Phone(SCHEMAS, stuck_calls)
        with self.assertRaises(self.PhoneError):
            list(stuck_phone.media.iter(types=["image"], limit=2))
        self.assertEqual(len(stuck_calls.calls), 2)
        stuck_page = stuck_phone.media.list(types=["image"], limit=2)
        with self.assertRaises(self.PhoneError):
            list(stuck_page.iter())

    def test_errors_effect_and_no_implicit_rpc(self) -> None:
        call = FakeCall({
            "success": False,
            "error": {"code": "NOT_FOUND", "message": "引用失效", "effect": "none", "details": {"ref": "x"}},
        })
        phone = self.Phone(SCHEMAS, call)
        self.assertEqual(call.calls, [])
        # 发现、属性、签名、帮助与文档都不调用宿主。
        _ = phone.tools()
        _ = phone.describe("media")
        _ = inspect.signature(phone.media.get)
        _ = inspect.signature(phone.search)
        _ = repr(phone)
        _ = dir(phone)
        _ = phone.media
        _ = phone.calendar
        self.assertEqual(call.calls, [])

        with self.assertRaises(self.PhoneError) as caught:
            phone.media.get("image:missing")
        self.assertEqual(caught.exception.code, "NOT_FOUND")
        self.assertEqual(caught.exception.message, "引用失效")
        self.assertEqual(caught.exception.effect, "none")
        self.assertEqual(caught.exception.details, {"ref": "x"})
        self.assertEqual(len(call.calls), 1)

        # 失效对象的方法调用同样透传错误，且不自动重放写操作。
        write_call = FakeCall(ok({"kind": "annotation", "ref": "image:1", "revision": 1}))
        write_phone = self.Phone(SCHEMAS, write_call)
        annotation = write_phone.annotation.get("image:1")
        write_call.calls.clear()
        write_call.response = {
            "success": False,
            "error": {"code": "VERSION_CONFLICT", "message": "旧版本", "effect": "none"},
        }
        with self.assertRaises(self.PhoneError) as caught:
            annotation.update(expected_revision=0, changes={"tags": ["x"]})
        self.assertEqual(caught.exception.code, "VERSION_CONFLICT")
        self.assertEqual(len(write_call.calls), 1)

    def test_legacy_intent_returns_original_data_for_parsing(self) -> None:
        call = FakeCall(ok({
            "kind": "dial",
            "dialed": True,
            "number": "13800000001",
            "nested": {"x": 1},
        }))
        phone = self.Phone(SCHEMAS, call)
        reply = phone.intent(kind="dial", number="13800000001")
        self.assertIs(type(reply), dict)
        self.assertEqual(reply["number"], "13800000001")
        self.assertIs(type(reply["nested"]), dict)
        self.assertEqual(call.calls, [(
            "phone_intent",
            {"kind": "dial", "number": "13800000001"},
        )])

    def test_sdk_action_metadata_controls_signature_and_help(self) -> None:
        schemas = [schema_for("phone_media")]
        schema = schemas[0]
        schema["sdk"] = {
            "namespace": "media",
            "actions": {
                "list": {
                    "name": "list",
                    "parameters": ["action", "types", "limit"],
                    "required": ["action", "limit"],
                    "accepts": ["Image", "Video"],
                    "returns": "Page[Image]",
                    "side_effect": "read",
                },
            },
        }
        call = FakeCall(ok({"items": [], "next_cursor": None}))
        phone = self.Phone(schemas, call)
        sig = inspect.signature(phone.media.list)
        self.assertEqual(list(sig.parameters), ["types", "limit"])
        self.assertIsNone(sig.parameters["types"].default)
        self.assertIs(sig.parameters["limit"].default, inspect.Parameter.empty)
        doc = inspect.getdoc(phone.media.list)
        self.assertIn("Page[Image]", doc)
        self.assertIn("Image", doc)
        self.assertIn("Video", doc)
        self.assertIn("limit", doc)
        self.assertIn("必填", doc)
        with self.assertRaises(TypeError):
            phone.media.list(types=["image"])
        phone.media.list(types=["image"], limit=1)
        self.assertEqual(call.calls[-1], (
            "phone_media",
            {"types": ["image"], "limit": 1, "action": "list"},
        ))

    def test_actual_registry_compatibility_and_sdk_metadata(self) -> None:
        tools_dir = str(TOOLS_DIR)
        if tools_dir not in sys.path:
            sys.path.insert(0, tools_dir)
        from hermes_mcp import phone as catalog

        def registry_schemas(with_sdk: bool) -> list[dict[str, Any]]:
            result = []
            for raw, (description, parameters) in catalog.TOOLS.items():
                if raw == "diagnostics":
                    continue
                item = {
                    "name": f"phone_{raw}",
                    "description": description,
                    "parameters": copy.deepcopy(parameters),
                }
                if with_sdk:
                    spec = catalog.GROUP_SPECS.get(raw)
                    if spec:
                        item["sdk"] = {
                            "namespace": spec["namespace"],
                            "actions": copy.deepcopy(spec["actions"]),
                        }
                result.append(item)
            return result

        call = FakeCall(ok({"items": [], "next_cursor": None}))
        phone = self.Phone(registry_schemas(False), call)
        phone.calendar_list(start_date="2026-12-19", end_date="2026-12-20")
        self.assertEqual(call.calls[-1], (
            "phone_calendar_list",
            {"start_date": "2026-12-19", "end_date": "2026-12-20"},
        ))
        phone.calendar.events(start_date="2026-12-19", end_date="2026-12-20")
        self.assertEqual(call.calls[-1], (
            "phone_calendar_list",
            {
                "start_date": "2026-12-19",
                "end_date": "2026-12-20",
                "action": "events",
            },
        ))
        phone.media.list(types=["image"])
        self.assertEqual(call.calls[-1], (
            "phone_media",
            {"types": ["image"], "action": "list"},
        ))
        phone.search("猫", sources=["image"])
        self.assertEqual(call.calls[-1], (
            "phone_search",
            {"query": "猫", "sources": ["image"]},
        ))
        self.assertEqual(call.calls[-1][0], "phone_search")

        metadata_phone = self.Phone(registry_schemas(True), call)
        replies = iter([ok({"kind": "video", "ref": "video:1", "version": "v1"}),
                         ok({"kind": "audio", "ref": "aseg:1", "version": "v1"}),
                         ok({"id": "a", "record_id": "row:1", "collection": "mine"}),
                         ok({"value": 1})])
        calls = FakeCall(lambda *_: next(replies))
        registered = self.Phone(registry_schemas(True), calls)
        video = registered.media.get("video:1")
        audio = video.audio(start_ms=0, end_ms=1000)
        self.assertEqual(calls.calls[-1][0], "phone_audio")
        receipt = registered.vectors.upsert(audio, collection="mine")
        self.assertEqual(calls.calls[-1][1]["input"], dict(audio))
        self.assertEqual(registered.vectors.delete(receipt), 1)
        self.assertEqual(calls.calls[-1][1], {"action": "delete", "collection": "mine", "record_id": "row:1"})
        list_sig = inspect.signature(metadata_phone.media.list)
        self.assertEqual(list(list_sig.parameters), [
            "types", "images", "videos", "mime_types", "album_id", "cursor", "from_time", "to_time",
            "modified_after", "limit", "sort",
        ])
        self.assertNotIn("resource", list_sig.parameters)
        self.assertIn("Page[Image|Video]", inspect.getdoc(metadata_phone.media.list))
        frame_sig = inspect.signature(metadata_phone.video.frame)
        self.assertEqual(frame_sig.parameters["resource"].kind,
                         inspect.Parameter.POSITIONAL_OR_KEYWORD)
        self.assertIn("position_ms", frame_sig.parameters)
        self.assertEqual(frame_sig.parameters["position_ms"].kind,
                         inspect.Parameter.KEYWORD_ONLY)
        frame_doc = inspect.getdoc(metadata_phone.video.frame)
        self.assertIn("Video", frame_doc)
        self.assertIn("Image", frame_doc)
        # sdk.namespace 产生别名，参数来自动作声明而不是整张 properties。
        self.assertIs(metadata_phone.calendar, metadata_phone.calendar_list)
        metadata_phone.embed({"kind": "image", "ref": "image:1", "version": "1"})
        self.assertEqual(call.calls[-1], (
            "phone_embedding",
            {"action": "image", "resource": {"kind": "image", "ref": "image:1", "version": "1"}},
        ))


if __name__ == "__main__":
    unittest.main()
