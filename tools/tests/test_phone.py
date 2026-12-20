"""手机工具 V1 校验、紧凑 schema 与真实桥接适配测试（假本地 socket）。"""

from __future__ import annotations

import base64
import json
import os
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from contextlib import contextmanager
from pathlib import Path
from typing import Any, Callable
from unittest import mock

from hermes_mcp import device as device_module
from hermes_mcp import phone
from hermes_mcp.common import ToolError

TOOLS_DIR = Path(__file__).resolve().parents[1]
EXPECTED = {
    "apps", "open", "intent", "calendar_list", "notify", "clipboard", "screen",
    "tap", "tap_xy", "type", "scroll", "key", "collect", "run", "handoff",
    "android_shell", "diagnostics", "mascot",
    "media", "video", "audio", "contacts", "notifications", "embedding",
    "vectors", "vision", "annotation", "resources", "search",
    "models", "permissions", "index",
}


def text_result(text: str, *, image: tuple[str, str] | None = None, is_error: bool = False) -> dict[str, Any]:
    content: list[dict[str, Any]] = [{"type": "text", "text": text}]
    if image:
        content.append({"type": "image", "data": image[0], "mimeType": image[1]})
    return {"content": content, "isError": is_error}


class FakeBridge:
    def __init__(self, handler: Callable[[dict[str, Any]], Any], *, unix_name: str | None = None) -> None:
        self.handler = handler
        self.requests: list[dict[str, Any]] = []
        self.hellos: list[dict[str, Any]] = []
        self._lock = threading.Lock()
        self._stop = threading.Event()
        if unix_name is not None:
            self._server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            self._server.bind(b"\x00" + unix_name.encode())
            self.port = None
        else:
            self._server = socket.socket()
            self._server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            self._server.bind(("127.0.0.1", 0))
            self.port = self._server.getsockname()[1]
        self._server.listen(4)
        self._server.settimeout(0.2)
        self._thread = threading.Thread(target=self._serve, daemon=True)
        self._thread.start()

    def _serve(self) -> None:
        while not self._stop.is_set():
            try:
                conn, _ = self._server.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(target=self._serve_conn, args=(conn,), daemon=True).start()

    def _serve_conn(self, conn: socket.socket) -> None:
        reader = conn.makefile("rb")
        try:
            hello = reader.readline()
            if not hello:
                return
            with self._lock:
                self.hellos.append(json.loads(hello.decode()))
            while not self._stop.is_set():
                line = reader.readline()
                if not line:
                    return
                if not line.strip():
                    continue
                request = json.loads(line.decode())
                with self._lock:
                    self.requests.append(request)
                reply = self.handler(request)
                if isinstance(reply, dict) and reply.get("__close__") is True:
                    return
                if isinstance(reply, dict) and "__raw__" in reply:
                    raw = reply["__raw__"]
                    try:
                        conn.sendall(raw.encode() if isinstance(raw, str) else bytes(raw))
                    except OSError:
                        return
                    continue
                response: dict[str, Any] = {"jsonrpc": "2.0", "id": request.get("id")}
                if isinstance(reply, dict) and "__error__" in reply:
                    response["error"] = reply["__error__"]
                else:
                    response["result"] = reply
                try:
                    conn.sendall((json.dumps(response, ensure_ascii=False, separators=(",", ":")) + "\n").encode())
                except OSError:
                    return
        except OSError:
            pass
        finally:
            try:
                reader.close()
                conn.close()
            except OSError:
                pass

    def close(self) -> None:
        self._stop.set()
        try:
            self._server.close()
        except OSError:
            pass
        self._thread.join(timeout=2)


@contextmanager
def bridge_env(handler: Callable[[dict[str, Any]], Any], *, timeout_ms: int = 60000, unix: str | None = None):
    bridge = FakeBridge(handler, unix_name=unix)
    with tempfile.TemporaryDirectory() as tmp:
        config = os.path.join(tmp, "bridge.json")
        with open(config, "w", encoding="utf-8") as handle:
            json.dump(
                {"v": 1, "abstract": unix, "tcpPort": bridge.port, "token": "tok-123"},
                handle,
            )
        with mock.patch.dict(
            os.environ,
            {"HERMES_PHONE_BRIDGE_CONFIG": config, "HERMES_PHONE_TIMEOUT_MS": str(timeout_ms)},
            clear=False,
        ):
            try:
                yield bridge, config
            finally:
                bridge.close()


class PhoneValidationTests(unittest.TestCase):
    def test_catalog_and_run_schema_compact(self) -> None:
        self.assertEqual(set(phone.TOOLS), EXPECTED)
        self.assertNotIn("task", phone.TOOLS)
        for name, (desc, schema) in phone.TOOLS.items():
            self.assertTrue(desc.strip(), name)
            self.assertEqual(schema.get("type"), "object", name)
            self.assertIs(schema.get("additionalProperties"), False, name)
        size = len(json.dumps(phone.TOOLS["run"]))
        self.assertLess(size, 8192)
        run_props = phone.TOOLS["run"][1]["properties"]
        self.assertIn("steps", run_props)
        step_props = run_props["steps"]["items"]["properties"]
        for field in ("do", "on", "text", "direction", "key", "until", "expect", "timeout_ms"):
            self.assertIn(field, step_props)
        self.assertIn("in", step_props["on"]["properties"])
        self.assertIn("exists", step_props["expect"]["properties"])

    def test_defaults_and_errors(self) -> None:
        self.assertEqual(phone.validate("apps", {}), {"limit": 100, "offset": 0})
        self.assertEqual(phone.validate("screen", {}), {"display": "main", "mode": "tree", "detail": False})
        self.assertEqual(
            phone.validate("tap_xy", {"observation": "s7", "x": 1, "y": 2}),
            {"observation": "s7", "x": 1, "y": 2, "action": "tap"},
        )
        self.assertEqual(phone.validate("collect", {"observation": "s7", "list": 2})["max_pages"], 10)
        self.assertEqual(phone.validate("android_shell", {"command": "id"})["timeout_ms"], 30000)
        self.assertEqual(phone.validate("diagnostics", {}), {"section": "summary", "refresh": True})
        for args in [
            {"display": "main", "extra": 1},
            {"mode": "bad"},
            {"detail": "yes"},
        ]:
            with self.subTest(args=args), self.assertRaises(ToolError) as caught:
                phone.validate("screen", args)
            self.assertEqual(caught.exception.code, "INVALID_ARGUMENT")
        with self.assertRaises(ToolError) as caught:
            phone.validate("task", {"goal": "x"})
        self.assertEqual(caught.exception.code, "UNKNOWN_TOOL")
        with self.assertRaises(ToolError):
            phone.validate("tap_xy", {"observation": "s7", "x": 1, "y": 2, "action": "swipe"})
        with self.assertRaises(ToolError):
            phone.validate("tap_xy", {"observation": "s7", "x": 1, "y": 2, "x2": 3, "y2": 4})
        with self.assertRaises(ToolError):
            phone.validate("collect", {"observation": "s7", "list": 2, "max_pages": 31})
        with self.assertRaises(ToolError):
            phone.validate("open", {"url": "https://x", "display": "background"})
        with self.assertRaises(ToolError):
            phone.validate("clipboard", {"action": "read", "text": "x"})
        with self.assertRaises(ToolError):
            phone.validate("calendar_list", {"start_date": "2026-01-01", "end_date": "2026-02-02"})
        with self.assertRaises(ToolError):
            phone.validate("calendar_list", {"start_date": "2026-02-30", "end_date": "2026-03-01"})
        with self.assertRaises(ToolError):
            phone.validate("android_shell", {"command": "echo 你好" * 300})
        with self.assertRaises(ToolError):
            phone.validate("android_shell", {"command": "echo a\u202eb"})
        with self.assertRaises(ToolError):
            phone.validate("diagnostics", {"section": "appErrors"})

    def test_mascot_schema_and_semantics(self) -> None:
        self.assertNotIn("say", phone.TOOLS["mascot"][1]["properties"]["action"]["enum"])
        self.assertEqual(phone.validate("mascot", {"action": "show"}), {"action": "show"})
        self.assertEqual(
            phone.validate("mascot", {"action": "show", "mood": "happy", "text": " 你好 "}),
            {"action": "show", "mood": "happy", "text": "你好"},
        )
        self.assertEqual(
            phone.validate("mascot", {"action": "show", "text": "第一行\n第二行", "mood": "working"}),
            {"action": "show", "text": "第一行\n第二行", "mood": "working"},
        )
        self.assertEqual(
            phone.validate("mascot", {"action": "live", "text": "执行工具", "percent": 42}),
            {"action": "live", "text": "执行工具", "percent": 42},
        )
        self.assertEqual(
            phone.validate("mascot", {"action": "ask", "question": "继续吗？"}),
            {
                "action": "ask",
                "question": "继续吗？",
                "free_form": True,
                "multi_select": False,
                "timeout_ms": 120000,
            },
        )
        self.assertEqual(
            phone.validate(
                "mascot",
                {
                    "action": "ask",
                    "question": "选哪些？",
                    "choices": [" A ", "B"],
                    "multi_select": True,
                    "timeout_ms": 5000,
                },
            ),
            {
                "action": "ask",
                "question": "选哪些？",
                "choices": ["A", "B"],
                "free_form": False,
                "multi_select": True,
                "timeout_ms": 5000,
            },
        )
        self.assertEqual(phone.validate("mascot", {"action": "hide"}), {"action": "hide"})
        self.assertEqual(phone.validate("mascot", {"action": "status"}), {"action": "status"})
        self.assertEqual(phone.validate("mascot", {"action": "collapse"}), {"action": "collapse"})
        for args in [
            {"action": "hide", "text": "x"},
            {"action": "say"},
            {"action": "say", "text": "x", "percent": 1},
            {"action": "live", "text": "x", "percent": 101},
            {"action": "live", "text": "x", "percent": True},
            {"action": "show", "mood": "angry"},
            {"action": "ask", "question": "x", "choices": []},
            {"action": "ask", "question": "x", "choices": ["A", "A"]},
            {"action": "ask", "question": "x", "choices": ["A"], "free_form": True, "multi_select": True},
            {"action": "ask", "question": "x", "multi_select": True},
            {"action": "ask", "question": "x", "free_form": False},
            {"action": "ask", "question": "x", "timeout_ms": 999},
            {"action": "ask", "question": "x", "timeout_ms": 600001},
            {"action": "ask", "question": "x", "text": "y"},
            {"action": "status", "mood": "idle"},
        ]:
            with self.subTest(args=args), self.assertRaises(ToolError):
                phone.validate("mascot", args)

    def test_intent_kind_fields(self) -> None:
        self.assertEqual(
            phone.validate("intent", {"kind": "alarm", "hour": 7, "minute": 30}),
            {"kind": "alarm", "hour": 7, "minute": 30},
        )
        self.assertEqual(
            phone.validate("intent", {"kind": "navigate", "lat": 30, "lng": 120})["mode"],
            "drive",
        )
        self.assertEqual(
            phone.validate("intent", {"kind": "navigate", "destination": "公园"})["destination"],
            "公园",
        )
        self.assertEqual(
            phone.validate(
                "intent",
                {
                    "kind": "calendar",
                    "title": "x",
                    "begin": "2026-01-01T00:00",
                    "end": "2026-01-01T01:00",
                },
            )["end"],
            "2026-01-01T01:00",
        )
        bad = [
            {"kind": "alarm", "hour": 7},
            {"kind": "alarm", "minute": 30},
            {"kind": "alarm", "hour": 7, "minute": 30, "seconds": 10},
            {"kind": "timer", "seconds": 10, "title": "x"},
            {"kind": "dial", "number": "12*3"},
            {"kind": "navigate", "lat": 30},
            {"kind": "navigate", "destination": "公园", "lat": 30, "lng": 120},
            {"kind": "navigate", "destination": "公园", "lat": 30},
            {"kind": "navigate", "mode": "fly", "destination": "x"},
            {"kind": "settings", "page": "app_notifications"},
            {"kind": "settings", "page": "wifi", "app": "x"},
            {"kind": "calendar", "title": "x", "begin": "2026-10-24T20:00", "end": "2026-10-24T19:00"},
            {"kind": "calendar", "title": "x", "begin": "2026-10-24T20:00", "end": "2026-10-24T20:00"},
            {
                "kind": "calendar",
                "title": "x",
                "begin": "2026-01-01T00:00",
                "end": "2026-01-01T01:00+08:00",
            },
        ]
        for args in bad:
            with self.subTest(args=args), self.assertRaises(ToolError):
                phone.validate("intent", args)

    def test_type_and_scroll_semantics(self) -> None:
        # V1 允许当前焦点 submit:true 与后台焦点；不按旧原生 focus_text 限制拒绝。
        focus = phone.validate("type", {"text": "hi", "submit": True})
        self.assertEqual(focus, {"display": "main", "text": "hi", "submit": True})
        self.assertEqual(phone.validate("type", {"text": "x", "display": "background"})["display"], "background")
        target = phone.validate(
            "type", {"observation": "b3", "id": 2, "text": "hello", "submit": True}
        )
        self.assertEqual(target["display"], "background")
        self.assertTrue(target["submit"])
        # 后台输入对齐 run 的 500 UTF-16 单元上限（包括 emoji 双单元）。
        phone.validate("type", {"display": "background", "text": "x" * 500})
        phone.validate("type", {"observation": "b3", "id": 2, "text": "😀" * 250})
        self.assertEqual(phone.validate("type", {"observation": "s3", "id": 2, "text": "x" * 501})["text"], "x" * 501)
        for args in [
            {"observation": "s7", "text": "x"},
            {"id": 2, "text": "x"},
            {"observation": "s7", "id": 2, "text": "x", "display": "background"},
            {"display": "background", "text": "x" * 501},
            {"display": "background", "text": "😀" * 251},
            {"observation": "b3", "id": 2, "text": "x" * 501},
        ]:
            with self.subTest(args=args), self.assertRaises(ToolError):
                phone.validate("type", args)
        self.assertEqual(
            phone.validate("scroll", {"direction": "down", "observation": "b3", "id": 2})["display"],
            "background",
        )
        for args in [
            {"direction": "down", "id": 2},
            {"direction": "down", "observation": "s7"},
            {"direction": "sideways"},
        ]:
            with self.subTest(args=args), self.assertRaises(ToolError):
                phone.validate("scroll", args)

    def test_run_strict_recursive_validation(self) -> None:
        def nested_selector(levels: int) -> dict[str, Any]:
            selector: dict[str, Any] = {"text": "leaf"}
            for _ in range(levels):
                selector = {"text": "node", "in": selector}
            return selector

        valid = phone.validate(
            "run",
            {
                "display": "background",
                "steps": [
                    {"do": "open", "app": "Demo", "expect": {"exists": {"description": "确认"}}},
                    {
                        "do": "tap",
                        "on": nested_selector(6),
                        "long": True,
                        "expect": {"any": [{"app": "com.demo"}, {"changed": True}]},
                        "optional": True,
                        "timeout_ms": 500,
                    },
                    {
                        "do": "type",
                        "on": {"observation": "b2", "id": 4},
                        "text": "abc",
                        "submit": True,
                    },
                    {"do": "scroll", "on": {"role": "list"}, "direction": "down"},
                    {"do": "collect", "on": {"text": "列表"}, "max_pages": 3, "until": "尾"},
                    {"do": "wait", "until": {"text_equals": {"on": {"text": "完成"}, "text": "完成"}}},
                    {"do": "key", "key": "back"},
                    {"do": "read"},
                ],
            },
        )
        self.assertEqual(valid["display"], "background")
        self.assertEqual(valid["steps"][3]["direction"], "down")

        bad_cases = [
            {"steps": []},
            {"steps": [{"do": "read"} for _ in range(31)]},
            {"steps": [{"do": "scroll", "dir": "down"}]},
            {"steps": [{"do": "tap", "on": {"observation": "s7", "id": 2, "text": "混"}}]},
            {"steps": [{"do": "tap", "on": {"index": 0}}]},
            {"steps": [{"do": "tap", "on": {"observation": "b2", "id": 3}}]},
            {
                "display": "background",
                "steps": [{"do": "tap", "on": {"observation": "s2", "id": 3}}],
            },
            {
                "steps": [
                    {
                        "do": "tap",
                        "on": {"text": "root", "in": {"observation": "b2", "id": 3}},
                    }
                ]
            },
            {"steps": [{"do": "tap", "on": {"text": "x"}, "expect": {"exists": {"observation": "b2", "id": 3}}}]},
            {
                "steps": [
                    {
                        "do": "wait",
                        "until": {
                            "any": [{"app": "x"}, {"gone": {"text": "l", "in": {"observation": "b2", "id": 3}}}]
                        },
                    }
                ]
            },
            {
                "steps": [
                    {
                        "do": "wait",
                        "until": {
                            "text_equals": {"on": {"observation": "b2", "id": 3}, "text": "x"}
                        },
                    }
                ]
            },
            {"steps": [{"do": "type", "on": {"text": "x"}, "text": "a", "bogus": 1}]},
            {"steps": [{"do": "wait", "until": {"changed": False}}]},
            {"steps": [{"do": "wait", "until": {"app": "a", "changed": True}}]},
            {"steps": [{"do": "wait", "until": {"app": "a", "any": [{"changed": True}]}}]},
            {"steps": [{"do": "wait", "until": "bad"}]},
            {"steps": [{"do": "collect", "on": {"text": "x"}, "until": {"app": "x"}}]},
            {"display": "background", "steps": [{"do": "type", "text": "x" * 501}]},
            # 深层 selector 混用/未知字段/类型错误必须被递归捕获。
            {"steps": [{"do": "tap", "on": nested_selector(7) | {"in": {"observation": "s1", "id": 2, "text": "x"}}}]},
            {"steps": [{"do": "tap", "on": nested_selector(8)}]},
            {"steps": [{"do": "tag", "on": {"text": "x"}}]},
            # 深层 condition 未知字段/递归类型错误必须被捕获。
            {
                "steps": [
                    {
                        "do": "wait",
                        "until": {
                            "any": [
                                {"app": "x"},
                                {"any": [{"app": "y", "bogus": 1}]},
                            ]
                        },
                    }
                ]
            },
        ]
        for args in bad_cases:
            with self.subTest(args=args), self.assertRaises(ToolError):
                phone.validate("run", args)
        phone.validate(
            "run",
            {"steps": [{"do": "tap", "on": {"observation": "s2", "id": 3}}, {"do": "read"}]},
        )
        phone.validate(
            "run",
            {
                "display": "background",
                "steps": [
                    {
                        "do": "wait",
                        "until": {
                            "all": [
                                {"exists": {"observation": "b2", "id": 3}},
                                {"text_equals": {"on": {"text": "x", "in": {"observation": "b4", "id": 1}}, "text": "x"}},
                            ]
                        },
                    }
                ],
            },
        )
        deep_valid = phone.validate(
            "run",
            {"steps": [{"do": "wait", "until": {"any": [{"app": "x"}]}}]},
        )
        self.assertEqual(deep_valid["display"], "main")


class DeviceTests(unittest.TestCase):
    def test_screen_image_tap_xy_no_reread_and_socket_identity(self) -> None:
        image = base64.b64encode(b"png-data").decode()

        def handler(request: dict[str, Any]) -> dict[str, Any]:
            self.assertEqual(request["method"], "tools/call")
            name = request["params"]["name"]
            if name == "screen":
                return text_result(
                    "屏幕 b3 · 后台屏 · Demo · 竖屏 · 键盘收起 · 共 1 项\n[1] 按钮 确定",
                    image=(image, "image/png"),
                )
            if name == "tap_xy":
                return text_result("后台坐标动作已提交。\n\n屏幕 b4 · 后台屏 · Demo")
            if name == "tap":
                return text_result("已点击。\n\n屏幕 b5 · 后台屏 · Demo")
            raise AssertionError(name)

        with bridge_env(handler) as (bridge, _):
            dev = device_module.Device()
            try:
                data, img = dev.call("screen", {"display": "background", "mode": "both", "detail": True})
                self.assertEqual(data["observation"], "b3")
                self.assertEqual(img, {"type": "image", "data": image, "mimeType": "image/png"})
                req = bridge.requests[0]["params"]
                self.assertEqual(req["name"], "screen")
                self.assertEqual(req["arguments"], {"background": True, "image": True, "detail": True})
                self.assertEqual(bridge.hellos[0], {"hermesPhone": 1, "token": "tok-123"})

                data2, img2 = dev.call("tap_xy", {"observation": "b3", "x": 42, "y": 36})
                self.assertEqual(data2["observation"], "b4")
                self.assertIsNone(img2)
                self.assertEqual(
                    bridge.requests[1]["params"]["arguments"],
                    {"observation": "b3", "x": 42, "y": 36, "action": "tap"},
                )
                self.assertEqual(sum(r["params"]["name"] == "screen" for r in bridge.requests if r["method"] == "tools/call"), 1)

                dev.call(
                    "tap_xy",
                    {"observation": "b4", "x": 1, "y": 2, "action": "swipe", "x2": 3, "y2": 4, "duration_ms": 500},
                )
                self.assertEqual(
                    bridge.requests[2]["params"]["arguments"],
                    {"observation": "b4", "x": 1, "y": 2, "action": "swipe", "x2": 3, "y2": 4, "duration_ms": 500},
                )
                data3, _ = dev.call("tap", {"observation": "b4", "id": 2, "long": True})
                self.assertEqual(data3["observation"], "b5")
                self.assertEqual(
                    bridge.requests[3]["params"]["arguments"],
                    {"screen": "b4", "id": 2, "long": True},
                )
            finally:
                dev.close()

    def test_type_focus_submit_and_run_conversion(self) -> None:
        requests: list[tuple[str, dict[str, Any]]] = []

        def handler(request: dict[str, Any]) -> dict[str, Any]:
            name = request["params"]["name"]
            args = request["params"]["arguments"]
            requests.append((name, args))
            if name in {"type", "run"}:
                return text_result("完成 1 步\n\n屏幕 s2·Demo")
            raise AssertionError(name)

        with bridge_env(handler):
            dev = device_module.Device()
            try:
                data, _ = dev.call("type", {"observation": "s1", "id": 3, "text": "hi", "submit": True})
                self.assertEqual(data["observation"], "s2")
                self.assertEqual(
                    requests[-1],
                    ("type", {"screen": "s1", "id": 3, "text": "hi", "submit": True}),
                )

                data, _ = dev.call("type", {"text": "focus", "submit": True})
                self.assertEqual(data["observation"], "s2")
                self.assertEqual(
                    requests[-1],
                    ("run", {"screen": "main", "steps": [{"do": "type", "text": "focus", "submit": True}]}),
                )

                data, _ = dev.call("type", {"text": "bg", "display": "background"})
                self.assertEqual(
                    requests[-1],
                    ("run", {"screen": "background", "steps": [{"do": "type", "text": "bg"}]}),
                )

                dev.call(
                    "run",
                    {
                        "display": "background",
                        "steps": [
                            {
                                "do": "open",
                                "app": "Demo",
                                "expect": {"exists": {"description": "确定"}},
                            },
                            {
                                "do": "tap",
                                "on": {"observation": "b2", "id": 4},
                                "expect": {"any": [{"app": "com.demo"}, {"changed": True}]},
                            },
                            {
                                "do": "type",
                                "on": {
                                    "text": "输入",
                                    "description": "名字",
                                    "view_id": "id/name",
                                    "role": "input",
                                    "in": {"role": "list"},
                                    "index": 0,
                                },
                                "text": "abc",
                                "submit": True,
                            },
                            {"do": "scroll", "on": {"text": "列表"}, "direction": "down"},
                            {"do": "collect", "on": {"text": "列表"}, "max_pages": 3, "until": "尾"},
                            {
                                "do": "wait",
                                "until": {"text_equals": {"on": {"text": "完成"}, "text": "完成"}},
                            },
                            {"do": "key", "key": "back"},
                            {"do": "read"},
                        ],
                    },
                )
                self.assertEqual(requests[-1][0], "run")
                native = requests[-1][1]
                self.assertEqual(native["screen"], "background")
                steps = native["steps"]
                self.assertEqual(steps[0]["expect"]["exists"], {"desc": "确定"})
                self.assertEqual(steps[1]["on"], {"screen": "b2", "id": 4})
                self.assertEqual(steps[1]["expect"], {"any": [{"app": "com.demo"}, {"changed": True}]})
                self.assertEqual(
                    steps[2]["on"],
                    {
                        "text": "输入",
                        "desc": "名字",
                        "view_id": "id/name",
                        "role": "input",
                        "in": {"role": "list"},
                        "index": 0,
                    },
                )
                self.assertEqual(steps[3]["dir"], "down")
                self.assertNotIn("direction", steps[3])
                self.assertEqual(steps[5]["until"]["text_equals"]["on"], {"text": "完成"})
            finally:
                dev.close()

    def test_identity_meta_diagnostics_and_other_mappings(self) -> None:
        seen: list[dict[str, Any]] = []

        def handler(request: dict[str, Any]) -> dict[str, Any]:
            seen.append(request)
            name = request["params"]["name"]
            if name == "diagnostics":
                return text_result(
                    json.dumps(
                        {
                            "code": "ok",
                            "collectedAt": "t",
                            "section": "appErrors",
                            "text": "log",
                            "reportPath": "/root/.hermes/diagnostics.md",
                            "refreshed": False,
                        }
                    )
                )
            if name == "android_shell":
                return text_result(json.dumps({"started": True, "exitCode": 0, "stdout": "ok"}))
            if name == "apps":
                return text_result("共 3 个应用（名称 · 包名）：\nA · a\nB · b\nC · c")
            if name == "open":
                return text_result("已打开。\n\n屏幕 b1 · 后台屏")
            if name == "key":
                return text_result("按键已提交。\n\n屏幕 s6·Demo")
            if name == "collect":
                return text_result("收集到 1 条：\n1. a\n\n屏幕 s8·Demo")
            if name == "handoff":
                return text_result("用户点了继续。\n\n屏幕 s7·Demo")
            if name == "clipboard":
                return text_result("clip")
            raise AssertionError(name)

        with bridge_env(handler) as (bridge, _):
            dev1 = device_module.Device()
            dev2 = device_module.Device()
            try:
                data, _ = dev1.call("diagnostics", {"section": "app_errors", "refresh": False})
                self.assertEqual(seen[-1]["params"]["arguments"], {"section": "appErrors", "refresh": False})
                self.assertEqual(data["section"], "app_errors")
                self.assertEqual(data["text"], "log")

                dev2.call("clipboard", {"action": "read"})
                caller1 = seen[0]["params"]["_meta"]["hermes-go/phone-caller"]
                caller2 = seen[1]["params"]["_meta"]["hermes-go/phone-caller"]
                self.assertEqual(caller1["v"], 1)
                self.assertEqual(caller1["runLifecycle"], 1)
                self.assertEqual(caller1["sessionId"], caller2["sessionId"])
                self.assertEqual(caller1["runId"], caller2["runId"])
                self.assertNotEqual(caller1["callId"], caller2["callId"])
                self.assertNotEqual(caller1["sessionId"], "")
                for request in seen:
                    if request["method"] == "tools/call":
                        self.assertEqual(request["params"]["_meta"]["hermes-go/phone-caller"]["runLifecycle"], 1)

                data, _ = dev1.call("android_shell", {"command": "id", "timeout_ms": 1500})
                self.assertTrue(data["started"])
                self.assertEqual(seen[-1]["params"]["arguments"], {"command": "id", "timeout_ms": 1500})

                data, _ = dev1.call("apps", {"limit": 1, "offset": 1})
                self.assertEqual(data["apps"], [{"name": "B", "package": "b"}])
                self.assertEqual(data["total"], 3)
                self.assertTrue(data["has_more"])

                data, _ = dev1.call("open", {"app": "Demo", "display": "background"})
                self.assertEqual(seen[-1]["params"]["arguments"], {"background": True, "app": "Demo"})
                self.assertEqual(data["observation"], "b1")

                dev1.call("key", {"key": "home"})
                self.assertEqual(seen[-1]["params"]["arguments"], {"key": "home"})
                dev1.call("key", {"key": "back", "display": "background"})
                self.assertEqual(seen[-1]["params"]["arguments"], {"key": "back", "screen": "b0"})

                data, _ = dev1.call(
                    "collect", {"observation": "s8", "list": 2, "max_pages": 5, "until": "end"}
                )
                self.assertEqual(
                    seen[-1]["params"]["arguments"], {"screen": "s8", "list": 2, "max_pages": 5, "until": "end"}
                )
                self.assertEqual(data["observation"], "s8")

                data, _ = dev1.call("handoff", {"reason": "请手动验证", "display": "background", "timeout_ms": 5000})
                self.assertEqual(seen[-1]["params"]["arguments"], {"reason": "请手动验证"})
                self.assertEqual(data["observation"], "s7")
                self.assertTrue(all(r["params"]["_meta"]["hermes-go/phone-caller"]["v"] == 1 for r in bridge.requests if r["method"] == "tools/call"))
            finally:
                dev1.close()
                dev2.close()

    def test_mascot_device_mapping_and_structured_receipt(self) -> None:
        seen: list[dict[str, Any]] = []

        def handler(request: dict[str, Any]) -> dict[str, Any]:
            seen.append(request)
            if request["params"]["name"] != "mascot":
                raise AssertionError(request)
            args = request["params"]["arguments"]
            if args["action"] == "ask":
                return text_result(json.dumps({"ok": True, "answered": True,
                                               "answers": {"mascot": '["A","B"]'}}))
            return text_result(json.dumps({"ok": True, "visible": False, "text": "你好"}))

        with bridge_env(handler) as (_bridge, _):
            dev = device_module.Device()
            try:
                data, _ = dev.call("mascot", {"action": "ask", "question": "选哪些？",
                                               "choices": ["A", "B"], "multi_select": True,
                                               "timeout_ms": 5000})
                self.assertTrue(data["answered"])
                self.assertEqual(data["answers"], {"mascot": '["A","B"]'})
                self.assertEqual(seen[-1]["params"]["arguments"], {
                    "action": "ask", "question": "选哪些？", "choices": ["A", "B"],
                    "free_form": False, "multi_select": True, "timeout_ms": 5000,
                })
                self.assertEqual(seen[-1]["params"]["_meta"]["hermes-go/phone-caller"]["runLifecycle"], 1)
                data, _ = dev.call("mascot", {"action": "show", "mood": "happy"})
                self.assertFalse(data["visible"])
                self.assertEqual(data["text"], "你好")
            finally:
                dev.close()


    def test_dispatch_anomalies_and_empty_content_mark_write_possible(self) -> None:
        mode = {"kind": "bad_json"}

        def handler(request: dict[str, Any]) -> Any:
            name = request["params"]["name"]
            kind = mode["kind"]
            if kind == "bad_json":
                return {"__raw__": "not-json\n"}
            if kind == "empty_content":
                return {"content": [], "isError": False}
            if kind == "blank_text":
                return text_result("   ")
            if kind == "bad_image":
                return {"content": [{"type": "image", "data": "", "mimeType": "image/png"}]}
            if kind == "bad_result":
                return []
            if kind == "long_line":
                return text_result("x" * 400)
            if name == "screen":
                return text_result("屏幕 s1·ok")
            raise AssertionError(kind)

        with bridge_env(handler) as (bridge, _):
            dev = device_module.Device()
            try:
                for kind in ("bad_json", "empty_content", "blank_text", "bad_image", "bad_result"):
                    mode["kind"] = kind
                    with self.subTest(tool="tap", kind=kind), self.assertRaises(ToolError) as caught:
                        dev.call("tap", {"observation": "s7", "id": 2})
                    self.assertEqual(caught.exception.code, "BRIDGE_ERROR")
                    self.assertEqual(caught.exception.effect, "possible")
                    with self.subTest(tool="screen", kind=kind), self.assertRaises(ToolError) as caught:
                        dev.call("screen", {})
                    self.assertEqual(caught.exception.effect, "none")
                before = len(bridge.requests)
                mode["kind"] = "long_line"
                with mock.patch.object(device_module, "_MAX_LINE", 128):
                    with self.assertRaises(ToolError) as caught:
                        dev.call("tap", {"observation": "s7", "id": 2})
                    self.assertEqual(caught.exception.code, "BRIDGE_ERROR")
                    self.assertEqual(caught.exception.effect, "possible")
                # Each malformed call is sent once; no replay.
                self.assertEqual(len(bridge.requests), before + 1)
            finally:
                dev.close()

    def test_abstract_socket_and_peer_credentials(self) -> None:
        unix_name = "hermes-phone-test-" + os.urandom(6).hex()

        def handler(request: dict[str, Any]) -> dict[str, Any]:
            if request["params"]["name"] == "screen":
                return text_result("屏幕 s1·Abstract")
            raise AssertionError(request)

        with bridge_env(handler, unix=unix_name) as (bridge, _):
            dev = device_module.Device()
            try:
                data, _ = dev.call("screen", {})
                self.assertEqual(data["observation"], "s1")
                self.assertEqual(bridge.hellos[0]["token"], "tok-123")
            finally:
                dev.close()

    def test_native_error_timeout_no_replay_and_missing_config(self) -> None:
        mode = {"kind": "deny"}

        def handler(request: dict[str, Any]) -> dict[str, Any]:
            name = request["params"]["name"]
            if mode["kind"] == "slow":
                time.sleep(0.35)
                return text_result("屏幕 s9·late")
            if mode["kind"] == "close":
                return {"__close__": True}
            if mode["kind"] == "protocol":
                return {"__error__": {"code": -32602, "message": "bad"}}
            if name == "tap" and mode["kind"] == "deny":
                return text_result("用户拒绝了这次点击", is_error=True)
            if name == "tap" and mode["kind"] == "uncertain":
                return text_result("这一步超时了，可能已经产生了部分效果", is_error=True)
            if name == "screen":
                return text_result("没有读取这个屏幕的内容。", is_error=True)
            raise AssertionError(name)

        with bridge_env(handler) as (bridge, _):
            dev = device_module.Device()
            try:
                for kind, effect in (("deny", "none"), ("uncertain", "possible")):
                    mode["kind"] = kind
                    with self.assertRaises(ToolError) as caught:
                        dev.call("tap", {"observation": "s7", "id": 2})
                    self.assertEqual(caught.exception.effect, effect)
                mode["kind"] = "deny"
                with self.assertRaises(ToolError) as caught:
                    dev.call("screen", {})
                self.assertEqual(caught.exception.effect, "none")
                mode["kind"] = "protocol"
                with self.assertRaises(ToolError) as caught:
                    dev.call("tap", {"observation": "s7", "id": 2})
                self.assertEqual(caught.exception.code, "BRIDGE_ERROR")
                self.assertEqual(caught.exception.effect, "possible")
                mode["kind"] = "close"
                with self.assertRaises(ToolError) as caught:
                    dev.call("tap", {"observation": "s7", "id": 2})
                self.assertEqual(caught.exception.code, "BRIDGE_ERROR")
                self.assertEqual(caught.exception.effect, "possible")
                self.assertEqual(sum(r["method"] == "tools/call" for r in bridge.requests), 5)
            finally:
                dev.close()

        with bridge_env(handler, timeout_ms=120) as (bridge, _):
            mode["kind"] = "slow"
            dev = device_module.Device()
            try:
                before = len(bridge.requests)
                with self.assertRaises(ToolError) as caught:
                    dev.call("tap", {"observation": "s7", "id": 2})
                self.assertEqual(caught.exception.code, "TIMEOUT")
                self.assertEqual(caught.exception.effect, "possible")
                self.assertIn("未自动重放", caught.exception.message)
                time.sleep(0.45)
                self.assertEqual(len(bridge.requests), before + 1)
                with self.assertRaises(ToolError) as caught:
                    dev.call("screen", {})
                self.assertEqual(caught.exception.effect, "none")
                time.sleep(0.45)
                self.assertEqual(len(bridge.requests), before + 2)
            finally:
                dev.close()

        with mock.patch.dict(
            os.environ, {"HERMES_PHONE_BRIDGE_CONFIG": "/tmp/no-such-phone-bridge.json"}, clear=False
        ):
            dev = device_module.Device()
            try:
                with self.assertRaises(ToolError) as caught:
                    dev.call("screen", {})
                self.assertEqual(caught.exception.code, "DEVICE_UNAVAILABLE")
            finally:
                dev.close()

    def test_process_exit_sends_run_end_best_effort(self) -> None:
        def handler(request: dict[str, Any]) -> dict[str, Any]:
            if request.get("method") == "hermes-go/phone-run-end":
                return {}
            if request.get("method") == "tools/call":
                return text_result("屏幕 s1·Proc")
            raise AssertionError(request)

        with bridge_env(handler) as (bridge, config):
            script = (
                "from hermes_mcp.device import Device\n"
                "data, _ = Device().call('screen', {})\n"
                "assert data['observation'] == 's1', data\n"
            )
            env = dict(os.environ)
            env["HERMES_PHONE_BRIDGE_CONFIG"] = config
            result = subprocess.run(
                [sys.executable, "-c", script],
                cwd=TOOLS_DIR,
                env=env,
                capture_output=True,
                text=True,
                timeout=15,
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            deadline = time.monotonic() + 2
            while time.monotonic() < deadline:
                ended = [r for r in bridge.requests if r.get("method") == "hermes-go/phone-run-end"]
                if ended:
                    break
                time.sleep(0.02)
            calls = [r for r in bridge.requests if r.get("method") == "tools/call"]
            ended = [r for r in bridge.requests if r.get("method") == "hermes-go/phone-run-end"]
            self.assertEqual(len(calls), 1)
            self.assertEqual(len(ended), 1)
            call_meta = calls[0]["params"]["_meta"]["hermes-go/phone-caller"]
            end_params = ended[0]["params"]
            self.assertEqual(end_params["v"], 1)
            self.assertEqual(end_params["sessionId"], call_meta["sessionId"])
            self.assertEqual(end_params["runId"], call_meta["runId"])
            self.assertEqual(call_meta["runLifecycle"], 1)
            self.assertIn(end_params["completion"], ("completed", "other", "unknown"))


if __name__ == "__main__":
    unittest.main()
