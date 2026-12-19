"""通过真实 stdio MCP 进程对 41 个合成工具做黑盒验收。

只使用 Python 标准库，不导入合成实现；无网络、无真机。公共客户端供 fuzz 复用。
"""

from __future__ import annotations

import base64
import json
import queue
import struct
import subprocess
import sys
import threading
import time
import unittest
import zlib
from dataclasses import dataclass
from datetime import date
from pathlib import Path
from typing import Any

TOOLS_DIR = Path(__file__).resolve().parent.parent

EXPECTED_TOOLS = {
    "apps", "open", "intent", "calendar_list", "notify", "clipboard", "screen",
    "tap", "tap_xy", "type", "scroll", "key", "collect", "run", "handoff",
    "android_shell", "diagnostics", "mascot",
    "media", "video", "audio", "contacts", "notifications", "embedding",
    "vectors", "vision", "annotation", "resources", "search",
    "models", "permissions", "index",
    "photos_recent", "photo_view", "notify_user", "recent_notices", "map_open",
    "reminder", "public_lookup",
    "get_media_result", "resume_media",
}


@dataclass
class PngImage:
    """解码后的 8 位非隔行 PNG。"""

    width: int
    height: int
    color_type: int
    palette: list[tuple[int, int, int]]
    rows: list[bytes]

    def pixel_rgb(self, x: int, y: int) -> tuple[int, int, int]:
        if not (0 <= x < self.width and 0 <= y < self.height):
            raise AssertionError("像素坐标越界")
        if self.color_type == 3:
            index = self.rows[y][x]
            if index >= len(self.palette):
                raise AssertionError("调色板索引越界")
            return self.palette[index]
        if self.color_type == 2:
            row = self.rows[y]
            return (row[x * 3], row[x * 3 + 1], row[x * 3 + 2])
        if self.color_type in (0, 4):
            value = self.rows[y][x * (2 if self.color_type == 4 else 1)]
            return (value, value, value)
        raise AssertionError(f"未支持的 PNG 颜色类型 {self.color_type}")

    def digest(self) -> tuple[int, int, int, bytes]:
        return (self.width, self.height, self.color_type, b"".join(self.rows))


def decode_png_base64(data: str) -> PngImage:
    raw = base64.b64decode(data, validate=True)
    if raw[:8] != b"\x89PNG\r\n\x1a\n":
        raise AssertionError("不是 PNG 签名")
    chunks: list[tuple[bytes, bytes]] = []
    pos = 8
    while pos + 12 <= len(raw):
        length = int(struct.unpack(">I", raw[pos:pos + 4])[0])
        kind = raw[pos + 4:pos + 8]
        payload = raw[pos + 8:pos + 8 + length]
        crc = int(struct.unpack(">I", raw[pos + 8 + length:pos + 12 + length])[0])
        if zlib.crc32(kind + payload) & 0xFFFFFFFF != crc:
            raise AssertionError("PNG 块 CRC 不匹配")
        chunks.append((kind, payload))
        pos += 12 + length
        if kind == b"IEND":
            break
    if not chunks or chunks[0][0] != b"IHDR" or chunks[-1][0] != b"IEND":
        raise AssertionError("PNG 块结构不完整")
    ihdr = chunks[0][1]
    width = int(struct.unpack(">I", ihdr[0:4])[0])
    height = int(struct.unpack(">I", ihdr[4:8])[0])
    bit_depth, color_type, compression, filter_method, interlace = struct.unpack(">BBBBB", ihdr[8:13])
    if bit_depth != 8 or compression != 0 or filter_method != 0 or interlace != 0:
        raise AssertionError("PNG 编码参数不受支持")
    palette: list[tuple[int, int, int]] = []
    idat = bytearray()
    for kind, payload in chunks[1:]:
        if kind == b"PLTE":
            for index in range(0, len(payload) - 2, 3):
                palette.append((payload[index], payload[index + 1], payload[index + 2]))
        elif kind == b"IDAT":
            idat.extend(payload)
    channels = {0: 1, 2: 3, 3: 1, 4: 2, 6: 4}[color_type]
    stride = width * channels
    pixels = zlib.decompress(bytes(idat))
    if len(pixels) != (stride + 1) * height:
        raise AssertionError("PNG 像素数据长度不正确")
    rows: list[bytes] = []
    previous = bytes(stride)
    offset = 0
    for _ in range(height):
        filter_type = pixels[offset]
        offset += 1
        row = bytearray(pixels[offset:offset + stride])
        offset += stride
        if filter_type == 1:
            for index in range(channels, stride):
                row[index] = (row[index] + row[index - channels]) & 0xFF
        elif filter_type == 2:
            for index in range(stride):
                row[index] = (row[index] + previous[index]) & 0xFF
        elif filter_type == 3:
            for index in range(stride):
                left = row[index - channels] if index >= channels else 0
                row[index] = (row[index] + ((left + previous[index]) // 2)) & 0xFF
        elif filter_type == 4:
            for index in range(stride):
                left = row[index - channels] if index >= channels else 0
                up = previous[index]
                up_left = previous[index - channels] if index >= channels else 0
                estimate = left + up - up_left
                if abs(estimate - left) <= abs(estimate - up) and abs(estimate - left) <= abs(estimate - up_left):
                    predictor = left
                elif abs(estimate - up) <= abs(estimate - up_left):
                    predictor = up
                else:
                    predictor = up_left
                row[index] = (row[index] + predictor) & 0xFF
        elif filter_type != 0:
            raise AssertionError(f"不支持的 PNG 过滤器 {filter_type}")
        rows.append(bytes(row))
        previous = rows[-1]
    return PngImage(width, height, color_type, palette, rows)


class McpProcess:
    """逐行 JSON-RPC 的 stdio MCP 客户端（验收与 fuzz 共用）。"""

    def __init__(self) -> None:
        self.process = subprocess.Popen(
            [sys.executable, "-m", "hermes_mcp", "--synthetic"],
            cwd=str(TOOLS_DIR), stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL, text=True, encoding="utf-8", bufsize=1,
        )
        if self.process.stdin is None or self.process.stdout is None:
            raise AssertionError("无法打开子进程管道")
        self._lines: queue.Queue[str | None] = queue.Queue()
        self._next_id = 0
        threading.Thread(target=self._read_loop, daemon=True).start()

    def _read_loop(self) -> None:
        assert self.process.stdout is not None
        for line in self.process.stdout:
            self._lines.put(line)
        self._lines.put(None)

    def send_raw(self, text: str) -> None:
        assert self.process.stdin is not None
        self.process.stdin.write(text)
        self.process.stdin.flush()

    def send_json(self, message: dict[str, Any]) -> None:
        self.send_raw(json.dumps(message, ensure_ascii=False, separators=(",", ":")) + "\n")

    def read_json(self, timeout: float = 15.0) -> dict[str, Any]:
        deadline = time.monotonic() + timeout
        while True:
            try:
                line = self._lines.get(timeout=max(0.0, deadline - time.monotonic()))
            except queue.Empty:
                raise AssertionError("等待 MCP 响应超时") from None
            if line is None:
                raise AssertionError("MCP 进程提前退出")
            if not line.strip():
                continue
            parsed: Any = json.loads(line)
            if not isinstance(parsed, dict):
                raise AssertionError("MCP 响应不是对象")
            return parsed

    def request(self, method: str, params: dict[str, Any] | None = None) -> dict[str, Any]:
        self._next_id += 1
        request_id = self._next_id
        message: dict[str, Any] = {"jsonrpc": "2.0", "id": request_id, "method": method}
        if params is not None:
            message["params"] = params
        self.send_json(message)
        while True:
            response = self.read_json()
            if response.get("id") == request_id:
                return response

    def notify(self, method: str) -> None:
        self.send_json({"jsonrpc": "2.0", "method": method})

    def initialize(self) -> dict[str, Any]:
        response = self.request("initialize", {
            "protocolVersion": "2025-11-25", "capabilities": {},
            "clientInfo": {"name": "acceptance", "version": "1"},
        })
        result = response.get("result")
        if not isinstance(result, dict):
            raise AssertionError(f"initialize 失败：{response}")
        self.notify("notifications/initialized")
        return result

    def ping(self) -> None:
        response = self.request("ping", {})
        if "error" in response or response.get("result") != {}:
            raise AssertionError(f"进程不健康：{response}")

    def _parse_call(self, name: str, arguments: dict[str, Any]) -> tuple[dict[str, Any], Any, dict[str, Any] | None]:
        response = self.request("tools/call", {"name": name, "arguments": arguments})
        if "error" in response:
            raise AssertionError(f"{name} 协议错误：{response['error']}")
        result = response.get("result")
        if not isinstance(result, dict):
            raise AssertionError(f"{name} 缺少 result 对象")
        content = result.get("content")
        if not isinstance(content, list) or not content:
            raise AssertionError(f"{name} 缺少 content")
        first = content[0]
        if not isinstance(first, dict) or first.get("type") != "text" or not isinstance(first.get("text"), str):
            raise AssertionError(f"{name} 首个 content 必须是 text")
        payload: Any = json.loads(first["text"])
        if not isinstance(payload, dict) or not isinstance(payload.get("success"), bool):
            raise AssertionError(f"{name} 文本不是合法结果信封")
        success = payload["success"]
        is_error = result.get("isError")
        if not isinstance(is_error, bool) or is_error is not (not success):
            raise AssertionError(f"{name} 的 isError 与 success 不同步")
        image: dict[str, Any] | None = None
        for block in content[1:]:
            if isinstance(block, dict) and block.get("type") == "image":
                image = block
        if success:
            data = payload.get("data")
            if not isinstance(data, dict) or "error" in payload:
                raise AssertionError(f"{name} 成功响应缺少 data 对象")
            return payload, data, image
        return payload, payload.get("error"), image

    def ok(self, name: str, arguments: dict[str, Any] | None = None) -> tuple[dict[str, Any], dict[str, Any] | None]:
        payload, data, image = self._parse_call(name, arguments or {})
        if payload.get("success") is not True or not isinstance(data, dict):
            raise AssertionError(f"{name} 预期成功，实际失败：{data}")
        return data, image

    def err(self, name: str, arguments: dict[str, Any] | None = None,
            code: str | None = None) -> dict[str, Any]:
        payload, error, _ = self._parse_call(name, arguments or {})
        if payload.get("success") is not False or not isinstance(error, dict):
            raise AssertionError(f"{name} 预期失败，实际成功：{error}")
        if error.get("effect") not in ("none", "possible", "applied"):
            raise AssertionError(f"{name} effect 非法：{error}")
        if not isinstance(error.get("code"), str) or not isinstance(error.get("message"), str):
            raise AssertionError(f"{name} 错误字段非法：{error}")
        if code is not None and error["code"] != code:
            raise AssertionError(f"{name} 预期 {code}，实际 {error['code']}")
        return error

    def close(self) -> None:
        if self.process.stdin is not None:
            try:
                self.process.stdin.close()
            except OSError:
                pass
        try:
            self.process.wait(timeout=3)
        except subprocess.TimeoutExpired:
            self.process.kill()
            self.process.wait(timeout=3)
        if self.process.stdout is not None:
            self.process.stdout.close()


def _find(elements: list[Any], **conditions: Any) -> dict[str, Any]:
    for element in elements:
        if isinstance(element, dict) and all(element.get(key) == value for key, value in conditions.items()):
            return element
    raise AssertionError(f"找不到元素：{conditions}")


class AcceptanceBase(unittest.TestCase):
    def spawn(self) -> McpProcess:
        client = McpProcess()
        self.addCleanup(client.close)
        client.initialize()
        return client

    def assert_png(self, image: dict[str, Any] | None, width: int | None = None,
                   height: int | None = None) -> PngImage:
        if image is None:
            raise AssertionError("缺少图片块")
        self.assertEqual(image.get("type"), "image")
        self.assertEqual(image.get("mimeType"), "image/png")
        data = image.get("data")
        if not isinstance(data, str):
            raise AssertionError("图片 data 必须是 base64 字符串")
        decoded = decode_png_base64(data)
        if width is not None:
            self.assertEqual(decoded.width, width)
        if height is not None:
            self.assertEqual(decoded.height, height)
        return decoded


class ProtocolAcceptanceTests(AcceptanceBase):
    def test_protocol_and_tools(self) -> None:
        client = McpProcess()
        self.addCleanup(client.close)
        init = client.initialize()
        self.assertEqual(init["protocolVersion"], "2025-11-25")
        listing = client.request("tools/list", {})
        result = listing.get("result")
        self.assertIsInstance(result, dict)
        assert isinstance(result, dict)
        tools = result.get("tools")
        self.assertIsInstance(tools, list)
        assert isinstance(tools, list)
        names = {tool.get("name") for tool in tools if isinstance(tool, dict)}
        self.assertEqual(names, EXPECTED_TOOLS)
        self.assertEqual(len(tools), 41)
        for tool in tools:
            assert isinstance(tool, dict)
            schema = tool.get("inputSchema")
            self.assertIsInstance(schema, dict)
            assert isinstance(schema, dict)
            self.assertEqual(schema.get("type"), "object")
            self.assertIs(schema.get("additionalProperties"), False)
        data, image = client.ok("apps")
        self.assertIsNone(image)
        self.assertEqual(data["total"], 13)
        client.err("apps", {"query": "设置", "evil": 1})
        client.err("no_such_tool", {})


class PhoneAcceptanceTests(AcceptanceBase):
    def test_system_tools_and_screens(self) -> None:
        client = self.spawn()
        apps, _ = client.ok("apps")
        self.assertEqual(apps["limit"], 100)
        self.assertEqual([item["package"] for item in client.ok("apps", {"query": "设置"})[0]["apps"]],
                         ["com.android.settings"])
        self.assertEqual(len(client.ok("apps", {"limit": 2, "offset": 1})[0]["apps"]), 2)
        client.err("apps", {"limit": 0})
        client.err("apps", {"offset": -1})
        client.err("apps", {"surprise": True})

        tree, image = client.ok("screen", {"detail": True})
        self.assertTrue(str(tree["observation"]).startswith("s"))
        self.assertEqual((tree["display"], tree["width"], tree["height"], tree["rotation"]),
                         ("main", 1080, 2400, 0))
        self.assertFalse(tree["truncated"])
        self.assertIsNone(image)
        elements = tree["elements"]
        self.assertTrue(elements)
        for element in elements:
            self.assertIn(element["source"], ("accessibility", "ocr"))
            b, c = element["bounds"], element["center"]
            self.assertTrue(b["left"] <= c["x"] < b["right"] and b["top"] <= c["y"] < b["bottom"])
        bg, _ = client.ok("screen", {"display": "background"})
        self.assertTrue(str(bg["observation"]).startswith("b"))
        self.assertEqual((bg["width"], bg["height"]), (720, 1280))
        image_only, block = client.ok("screen", {"mode": "image"})
        self.assertNotIn("elements", image_only)
        self.assertEqual(image_only["image"]["mime_type"], "image/png")
        decoded = self.assert_png(block, 1080, 2400)
        both, both_image = client.ok("screen", {"mode": "both", "detail": True})
        self.assertIn("elements", both)
        self.assert_png(both_image, 1080, 2400)
        self.assertTrue(decoded.digest()[3])
        client.err("screen", {"display": "side"})
        client.err("screen", {"image": True})

        opened, _ = client.ok("open", {"app": "设置"})
        self.assertEqual(opened["package"], "com.android.settings")
        self.assertTrue(any(el.get("text") == "WLAN" for el in opened["elements"]))
        bg_open, _ = client.ok("open", {"app": "设置", "display": "background"})
        self.assertEqual(bg_open["display"], "background")
        client.err("open", {"app": "设置", "url": "https://example.test/"})
        client.err("open", {})
        client.err("open", {"app": "不存在的应用"})
        client.err("open", {"url": "https://example.test/", "display": "background"})
        client.err("open", {"url": "ftp://example.test/x"})
        client.err("open", {"app": "设置", "extra": 1})

        alarm, _ = client.ok("intent", {"kind": "alarm", "hour": 7, "minute": 30, "days": [5, 1, 3], "message": "晨跑"})
        self.assertEqual(alarm["alarm"]["days"], [1, 3, 5])
        client.err("intent", {"kind": "alarm", "hour": 7})
        client.err("intent", {"kind": "alarm", "hour": 24, "minute": 0})
        client.err("intent", {"kind": "alarm", "hour": 7, "minute": 0, "title": "混用"})
        client.err("intent", {"kind": "alarm", "hour": 7, "minute": 0, "days": [1, 1]})
        self.assertTrue(client.ok("intent", {"kind": "timer", "seconds": 90})[0]["scheduled"])
        client.err("intent", {"kind": "timer", "seconds": 0})
        event, _ = client.ok("intent", {"kind": "calendar", "title": "合成会议", "begin": "2026-10-24T19:00"})
        self.assertEqual(event["event"]["title"], "合成会议")
        client.err("intent", {"kind": "calendar", "title": "坏时间", "begin": "2026-10-24T19:00", "end": "2026-10-24T18:00"})
        client.err("intent", {"kind": "calendar", "title": "坏日期", "begin": "2026-02-30T10:00"})
        self.assertTrue(client.ok("intent", {"kind": "dial", "number": "+86 138-0000-0000"})[0]["dialed"])
        client.err("intent", {"kind": "dial", "number": "abc"})
        self.assertEqual(client.ok("intent", {"kind": "sms_draft", "number": "10086", "text": "查询余额"})[0]["draft"]["text"], "查询余额")
        self.assertTrue(client.ok("intent", {"kind": "share", "text": "合成分享", "app": "信息"})[0]["shared"])
        client.err("intent", {"kind": "share", "text": "合成分享", "app": "不存在的应用"})
        nav, _ = client.ok("intent", {"kind": "navigate", "lat": 39.9, "lng": 116.4, "mode": "walk"})
        self.assertIn("39.9", nav["navigation"]["uri"])
        client.err("intent", {"kind": "navigate", "lat": 39.9})
        client.err("intent", {"kind": "navigate"})
        client.err("intent", {"kind": "navigate", "lat": 91, "lng": 0})
        client.err("intent", {"kind": "navigate", "destination": "公园", "mode": "fly"})
        self.assertTrue(client.ok("intent", {"kind": "settings", "page": "wifi"})[0]["opened"])
        app_notice, _ = client.ok("intent", {"kind": "settings", "page": "app_notifications", "app": "信息"})
        self.assertEqual(app_notice["app"]["package"], "com.android.messaging")
        client.err("intent", {"kind": "settings", "page": "app_notifications"})
        client.err("intent", {"kind": "settings", "page": "wifi", "app": "信息"})
        client.err("intent", {"kind": "unknown"})

        cal, _ = client.ok("calendar_list", {"start_date": "2026-10-20", "end_date": "2026-11-20"})
        titles = [item["title"] for item in cal["events"]]
        self.assertIn("合成会议", titles)
        self.assertGreaterEqual(titles.count("夜跑"), 2)
        self.assertLessEqual(cal["count"], 50)
        client.err("calendar_list", {"start_date": "2026-10-24", "end_date": "2026-10-24"})
        client.err("calendar_list", {"start_date": "2026-10-01", "end_date": "2026-11-20"})
        client.err("calendar_list", {"start_date": "2026-02-30", "end_date": "2026-03-02"})

        self.assertTrue(client.ok("notify", {"title": "合成标题", "text": "合成正文"})[0]["delivered"])
        client.err("notify", {"title": "", "text": "正文"})
        client.err("notify", {"title": "标题"})
        self.assertTrue(client.ok("clipboard", {"action": "write", "text": "写入剪贴板"})[0]["written"])
        self.assertEqual(client.ok("clipboard", {"action": "read"})[0]["text"], "写入剪贴板")
        client.err("clipboard", {"action": "read", "text": "不应传入"})
        client.err("clipboard", {"action": "write"})
        client.err("clipboard", {"action": "copy"})

    def test_screen_actions_collect_run_and_tap_xy(self) -> None:
        client = self.spawn()
        opened, _ = client.ok("open", {"app": "备忘录"})
        self.assertTrue(opened["truncated"])
        notes = client.ok("screen", {"detail": True})[0]
        list_id = _find(notes["elements"], view_id="notes:list")["id"]
        tapped, _ = client.ok("tap", {"observation": notes["observation"], "id": 3})
        self.assertEqual((tapped["action"], tapped["dispatched"]), ("tap", True))
        self.assertIn(tapped["source"], ("accessibility", "ocr"))
        self.assertIn("x", tapped["point"])
        self.assertTrue(tapped["changed"])
        client.err("tap", {"observation": notes["observation"], "id": 1}, "STALE_OBSERVATION")
        client.err("tap", {"observation": tapped["observation"], "id": 999}, "NOT_FOUND")
        client.err("tap", {"observation": tapped["observation"]})

        back, _ = client.ok("key", {"key": "back"})
        self.assertEqual((back["key"], back["dispatched"], back["changed"]), ("back", True, True))
        back_scene = client.ok("screen", {"detail": True})[0]
        list_id = _find(back_scene["elements"], view_id="notes:list")["id"]
        obs2 = back_scene["observation"]
        collected, _ = client.ok("collect", {"observation": obs2, "list": list_id, "max_pages": 2})
        self.assertEqual((collected["pages"], collected["stopped_by"]), (2, "max_pages"))
        self.assertTrue(collected["truncated"])
        self.assertEqual(collected["count"], len(collected["items"]))
        self.assertTrue(all(set(item) >= {"index", "text"} for item in collected["items"]))
        self.assertEqual([item["text"] for item in collected["items"]],
                         list(dict.fromkeys(item["text"] for item in collected["items"])))
        until, _ = client.ok("collect", {"observation": obs2, "list": list_id, "until": "备忘 05"})
        self.assertEqual(until["stopped_by"], "until")
        self.assertTrue(any("备忘 05" in item["text"] for item in until["items"]))
        client.err("collect", {"observation": obs2, "list": _find(back_scene["elements"], text="备忘录")["id"]})
        client.err("collect", {"observation": obs2, "list": list_id, "max_pages": 0})
        client.err("collect", {"observation": obs2, "list": list_id, "max_pages": 31})

        scrolled, _ = client.ok("scroll", {"direction": "down", "display": "main"})
        self.assertEqual((scrolled["direction"], scrolled["dispatched"], scrolled["moved"]), ("down", True, True))
        self.assertFalse(scrolled["reached_end"])
        self.assertEqual(scrolled["scrolled"]["page"], 1)
        self.assertTrue(any("备忘 21" in el.get("text", "") for el in scrolled["elements"]))
        down2 = client.ok("scroll", {"direction": "down"})[0]
        self.assertTrue(down2["reached_end"])
        client.ok("scroll", {"direction": "up"})
        up2 = client.ok("scroll", {"direction": "up"})[0]
        self.assertEqual(up2["scrolled"]["page"], 0)
        client.err("scroll", {"direction": "sideways"})
        client.err("scroll", {"direction": "down", "id": 2})
        client.err("scroll", {"direction": "up", "observation": up2["observation"], "id": 999})

        info = client.ok("open", {"app": "信息"})[0]
        contact = _find(info["elements"], text="张三")
        client.ok("tap", {"observation": info["observation"], "id": contact["id"]})
        thread = client.ok("screen", {"detail": True})[0]
        self.assertTrue(any("张三" in el.get("text", "") for el in thread["elements"]))
        input_el = _find(thread["elements"], view_id="messages:input")
        typed, _ = client.ok("type", {"observation": thread["observation"], "id": input_el["id"], "text": "你好，合成测试"})
        self.assertEqual(set(typed), {"entered", "submitted", "length"})
        self.assertEqual((typed["entered"], typed["submitted"], typed["length"]), (True, False, len("你好，合成测试")))
        # 输入后未再次 screen 就复用输入前的观测必须失败（只失效，不生成新屏）。
        client.err("type", {"observation": thread["observation"], "id": input_el["id"],
                            "text": "复用旧图"}, "STALE_OBSERVATION")
        typed_scene = client.ok("screen", {"detail": True})[0]
        self.assertTrue(any(el.get("text") == "你好，合成测试" for el in typed_scene["elements"]))
        sent, _ = client.ok("type", {"observation": typed_scene["observation"], "id": input_el["id"], "text": "已发送内容", "submit": True})
        self.assertEqual(set(sent), {"entered", "submitted", "length"})
        self.assertEqual((sent["entered"], sent["submitted"], sent["length"]), (True, True, len("已发送内容")))
        sent_scene = client.ok("screen", {"detail": True})[0]
        self.assertTrue(any(el.get("text") == "我：已发送内容" for el in sent_scene["elements"]))
        client.err("type", {"observation": sent_scene["observation"], "id": input_el["id"]})
        client.err("type", {"observation": sent_scene["observation"], "text": "缺 id"})
        client.err("type", {"observation": sent_scene["observation"], "id": 1, "text": "非输入框"})

        focused_scene = client.ok("screen", {"detail": True})[0]
        focus_input = _find(focused_scene["elements"], view_id="messages:input")
        client.ok("tap", {"observation": focused_scene["observation"], "id": focus_input["id"]})
        focused_typed, _ = client.ok("type", {"text": "焦点输入文字"})
        self.assertEqual(set(focused_typed), {"entered", "submitted", "length"})
        self.assertEqual((focused_typed["entered"], focused_typed["submitted"]), (True, False))
        focus_scene = client.ok("screen", {"detail": True})[0]
        self.assertTrue(any(el.get("text") == "焦点输入文字" for el in focus_scene["elements"]))
        focus_sent, _ = client.ok("type", {"text": "焦点提交", "submit": True})
        self.assertEqual((focus_sent["entered"], focus_sent["submitted"]), (True, True))
        client.err("type", {"observation": focus_scene["observation"], "id": focus_input["id"],
                            "text": "复用旧图"}, "STALE_OBSERVATION")
        focus_sent_scene = client.ok("screen", {"detail": True})[0]
        self.assertTrue(any(el.get("text") == "我：焦点提交" for el in focus_sent_scene["elements"]))
        self.assertEqual(client.ok("type", {"text": "x" * 600})[0]["length"], 600)
        client.err("type", {"text": "x" * 2001})
        # 后台没有焦点时由 _exec_type 拒绝，而不是在入口无条件收紧参数。
        client.err("type", {"text": "后台焦点", "display": "background"}, "NO_FOCUS")

        client.ok("open", {"app": "登录测试"})
        login = client.ok("screen", {"detail": True})[0]
        for label in ("密码", "验证码"):
            field = _find(login["elements"], description=label)
            client.err("type", {"observation": login["observation"], "id": field["id"], "text": "secret"}, "SECRET_FIELD")
        account = _find(login["elements"], description="账号")
        account_typed, _ = client.ok("type", {"observation": login["observation"], "id": account["id"], "text": "demo"})
        self.assertEqual(set(account_typed), {"entered", "submitted", "length"})
        account_scene = client.ok("screen", {"detail": True})[0]
        self.assertTrue(any(el.get("text") == "demo" for el in account_scene["elements"]))

        home, _ = client.ok("key", {"key": "home"})
        self.assertEqual((home["package"], home["dispatched"]), ("com.android.launcher3", True))
        recents, _ = client.ok("key", {"key": "recents"})
        self.assertEqual((recents["package"], recents["dispatched"]), ("com.android.systemui", True))
        self.assertEqual(client.ok("key", {"key": "notifications"})[0]["app"], "通知栏")
        client.err("key", {"key": "power"})

        client.ok("open", {"app": "画布"})
        canvas = client.ok("screen", {"detail": True})[0]
        self.assertTrue(canvas["elements"])
        self.assertTrue(all(el["source"] == "ocr" for el in canvas["elements"]))
        canvas_img, block = client.ok("screen", {"mode": "image"})
        before = self.assert_png(block, canvas["width"], canvas["height"])
        px, py = canvas["width"] // 2, canvas["height"] // 2
        before_pixel = before.pixel_rgb(px, py)
        obs_canvas = canvas_img["observation"]
        # 越界先拒绝，不消耗原观测；随后正确坐标成功
        client.err("tap_xy", {"observation": obs_canvas, "x": canvas["width"], "y": 0})
        gesture, _ = client.ok("tap_xy", {"observation": obs_canvas, "x": px, "y": py})
        self.assertEqual((gesture["action"], gesture["dispatched"], gesture["display"]), ("tap", True, "main"))
        self.assertEqual(gesture["start"], {"x": px, "y": py})
        self.assertNotIn("end", gesture)
        self.assertTrue(gesture["changed"])
        self.assertTrue(any("已触达 1 次" in el.get("text", "") for el in gesture["elements"]))
        client.err("tap_xy", {"observation": obs_canvas, "x": px, "y": py}, "OBSERVATION_CONSUMED")
        after_data, after_block = client.ok("screen", {"mode": "image"})
        after = self.assert_png(after_block)
        self.assertNotEqual(before_pixel, after.pixel_rgb(px, py))
        self.assertNotEqual(before.digest(), after.digest())
        client.err("tap_xy", {"observation": after_data["observation"], "x": after_data["width"], "y": 0})
        client.err("tap_xy", {"observation": after_data["observation"], "x": 1, "y": 1, "x2": 2, "y2": 2})
        client.err("tap_xy", {"observation": after_data["observation"], "x": 1, "y": 1, "action": "swipe"})
        swipe, _ = client.ok("tap_xy", {"observation": after_data["observation"], "x": 40, "y": 40,
                                        "action": "swipe", "x2": 120, "y2": 160, "duration_ms": 250})
        self.assertEqual((swipe["action"], swipe["dispatched"], swipe["duration_ms"]), ("swipe", True, 250))
        self.assertEqual((swipe["start"], swipe["end"]), ({"x": 40, "y": 40}, {"x": 120, "y": 160}))
        client.err("tap_xy", {"observation": after_data["observation"], "x": 1, "y": 1})
        expired, _ = client.ok("screen", {"mode": "image"})
        for _ in range(6):
            client.ok("apps")
        client.err("tap_xy", {"observation": expired["observation"], "x": 10, "y": 10}, "OBSERVATION_EXPIRED")

        native, native_block = client.ok("screen", {"mode": "image"})
        self.assert_png(native_block, 1080, 2400)
        for _ in range(18):
            client.ok("apps")
        client.err("tap_xy", {"observation": native["observation"], "x": 10, "y": 10}, "OBSERVATION_EXPIRED")

    def test_run_handoff_shell_and_diagnostics(self) -> None:
        client = self.spawn()
        plan = {"steps": [
            {"do": "open", "app": "信息"},
            {"do": "tap", "on": {"text": "张三"}, "expect": {"exists": {"text": "发送"}}},
            {"do": "type", "on": {"view_id": "messages:input"}, "text": "计划消息", "submit": True},
            {"do": "read", "expect": {"exists": {"text": "我：计划消息"}}},
        ]}
        result, _ = client.ok("run", plan)
        self.assertEqual((result["completed"], result["changed"]), (4, True))
        self.assertTrue(any(el.get("text") == "我：计划消息" for el in result["elements"]))
        plan2 = {"steps": [
            {"do": "open", "app": "备忘录"},
            {"do": "scroll", "on": {"view_id": "notes:list"}, "direction": "down",
             "expect": {"exists": {"text": "备忘 21：合成条目 21"}}},
            {"do": "collect", "on": {"view_id": "notes:list"}, "max_pages": 2},
            {"do": "wait", "until": {"all": [{"exists": {"view_id": "notes:list"}}, {"app": "com.example.notes"}]}},
        ]}
        result2, _ = client.ok("run", plan2)
        self.assertEqual(result2["completed"], 4)
        self.assertTrue(any("备忘 21" in el.get("text", "") for el in result2["elements"]))
        optional, _ = client.ok("run", {"steps": [{"do": "tap", "on": {"text": "不存在"}, "optional": True}]})
        self.assertTrue(optional["steps"][0]["skipped"])
        error = client.err("run", {"steps": [{"do": "open", "app": "设置"}, {"do": "tap", "on": {"text": "不存在"}}]})
        self.assertEqual(error["effect"], "possible")
        client.err("run", {"steps": [{"do": "read"}] * 31})
        client.err("run", {"steps": []})
        client.err("run", {"steps": [{"do": "explode"}]})
        client.err("run", {"steps": [{"do": "tap", "on": {"index": 0}}]})
        client.err("run", {"display": "background", "steps": [{"do": "open", "url": "https://example.test/"}]})

        self.assertEqual(client.ok("handoff", {"reason": "请用户输入验证码", "timeout_ms": 5000})[0]["status"], "continue")
        self.assertEqual(client.ok("handoff", {"reason": "请停止", "timeout_ms": 5000})[0]["status"], "stop")
        timeout = client.ok("handoff", {"reason": "等待", "timeout_ms": 100, "display": "background"})[0]
        self.assertTrue(timeout["timed_out"])
        client.err("handoff", {"reason": ""})
        client.err("handoff", {"reason": "等待", "timeout_ms": 0})

        shell_id, _ = client.ok("android_shell", {"command": "id"})
        self.assertEqual(shell_id["exit_code"], 0)
        self.assertIn("uid=2000(shell)", shell_id["stdout"])
        self.assertEqual(client.ok("android_shell", {"command": "echo 合成输出"})[0]["stdout"].strip(), "合成输出")
        self.assertIn("package:com.android.settings", client.ok("android_shell", {"command": "pm list packages"})[0]["stdout"])
        self.assertEqual(client.ok("android_shell", {"command": "no_such_command"})[0]["exit_code"], 127)
        client.err("android_shell", {"command": "sleep 5", "timeout_ms": 100}, "TIMEOUT")
        client.err("android_shell", {"command": "top"}, "UNSUPPORTED_COMMAND")
        client.err("android_shell", {"command": "v" * 2049})

        client.err("diagnostics", {"section": "summary", "refresh": False}, "UNAVAILABLE")
        first, _ = client.ok("diagnostics", {"section": "summary"})
        self.assertFalse(first["from_cache"])
        self.assertTrue(str(first["report_path"]).endswith("/summary.txt"))
        cached, _ = client.ok("diagnostics", {"section": "summary", "refresh": False})
        self.assertTrue(cached["from_cache"])
        self.assertEqual(cached["captured_at"], first["captured_at"])
        client.err("open", {"app": "不存在的应用"})
        self.assertIn("open", client.ok("diagnostics", {"section": "app_errors"})[0]["text"])
        self.assertIn("NOT_FOUND", client.ok("diagnostics", {"section": "failure"})[0]["text"])
        for section in ("evidence", "engine", "voice"):
            self.assertTrue(client.ok("diagnostics", {"section": section})[0]["text"])
        client.err("diagnostics", {"section": "secret"})
        client.err("diagnostics", {"path": "/etc/passwd"})


class PersonalAcceptanceTests(AcceptanceBase):
    def test_personal_tools(self) -> None:
        client = self.spawn()
        recent, image = client.ok("photos_recent")
        self.assertIsNone(image)
        photos = recent["photos"]
        self.assertTrue(photos)
        self.assertEqual([p["taken_at"] for p in photos], sorted((p["taken_at"] for p in photos), reverse=True))
        self.assertTrue(all("mime_type" in p for p in photos))
        filtered, _ = client.ok("photos_recent", {"album": "旅行", "limit": 2, "offset": 1})
        self.assertTrue(all(p["album"] == "旅行" for p in filtered["photos"]))
        client.err("photos_recent", {"limit": 0})
        client.err("photos_recent", {"offset": -1})
        client.err("photos_recent", {"limit": 51})
        photo_id = photos[0]["id"]
        viewed, view_image = client.ok("photo_view", {"id": photo_id, "max_edge": 128})
        self.assertEqual(viewed["id"], photo_id)
        self.assertLessEqual(max(viewed["image"]["width"], viewed["image"]["height"]), 128)
        png = self.assert_png(view_image, viewed["image"]["width"], viewed["image"]["height"])
        self.assertLessEqual(max(png.width, png.height), 128)
        client.err("photo_view", {"id": "missing"}, "NOT_FOUND")
        client.err("photo_view", {"id": photo_id, "max_edge": 63})
        client.err("photo_view", {"id": photo_id, "question": "不支持"})

        posted, _ = client.ok("notify_user", {"text": "伙伴通知正文", "title": "伙伴标题"})
        self.assertTrue(posted["posted"])
        client.err("notify_user", {"text": ""})
        notices, _ = client.ok("recent_notices")
        self.assertTrue(all("ongoing" in row and "title" not in row for row in notices["notices"]))
        with_content, _ = client.ok("recent_notices", {"include_content": True, "limit": 5})
        self.assertTrue(any(row.get("text") == "伙伴通知正文" for row in with_content["notices"]))
        wx, _ = client.ok("recent_notices", {"package": "com.tencent.mm", "include_content": True})
        self.assertTrue(wx["notices"] and all(row["package"] == "com.tencent.mm" for row in wx["notices"]))
        client.err("recent_notices", {"package": "不是包名"})

        mapped, _ = client.ok("map_open", {"address": "北京市天安门", "map": "amap", "mode": "drive"})
        self.assertEqual((mapped["mode"], mapped["package"], mapped["launched"]), ("drive", "com.autonavi.minimap", True))
        self.assertTrue(client.ok("map_open", {"lat": 39.9, "lng": 116.4, "map": "system"})[0]["launched"])
        client.err("map_open", {"address": "北京", "lat": 39.9, "lng": 116.4})
        client.err("map_open", {"lat": 39.9})
        client.err("map_open", {})
        client.err("map_open", {"lat": 91, "lng": 0})
        client.err("map_open", {"address": "北京", "map": "google"})
        client.err("map_open", {"address": "北京", "map": "amap", "mode": "search"}, "UNAVAILABLE")
        client.err("map_open", {"address": "北京", "map": "baidu"}, "UNAVAILABLE")
        default_map = client.ok("map_open", {"address": "北京"})[0]
        self.assertEqual((default_map["map"], default_map["package"]), ("system", "com.android.intentresolver"))

        created, _ = client.ok("reminder", {"action": "create", "text": "合成提醒",
                                            "time": "2026-10-27T08:00:00+08:00", "timezone": "Asia/Shanghai"})
        rid = created["reminder"]["id"]
        self.assertEqual(set(created["reminder"]), {"id", "text", "time", "timezone", "status"})
        self.assertEqual(created["reminder"]["status"], "scheduled")
        client.err("reminder", {"action": "create", "text": "合成提醒", "time": "2026-10-27T08:00:00+08:00"}, "DUPLICATE")
        second = client.ok("reminder", {"action": "create", "text": "第二条提醒", "time": "2026-10-28T09:30:00+08:00"})[0]
        rid2 = second["reminder"]["id"]
        listing, _ = client.ok("reminder", {"action": "list", "start": "2026-10-27T00:00:00+08:00",
                                            "end": "2026-10-28T23:59:59+08:00"})
        self.assertEqual(set(listing), {"reminders", "truncated"})
        self.assertTrue({rid, rid2} <= {item["id"] for item in listing["reminders"]})
        self.assertTrue(all(set(item) == {"id", "text", "time", "timezone", "status"} for item in listing["reminders"]))
        past = client.ok("reminder", {"action": "create", "text": "过去提醒", "time": "2026-10-23T08:00:00+08:00"})[0]
        past_id = past["reminder"]["id"]
        self.assertEqual(past["reminder"]["status"], "fired")
        client.err("reminder", {"action": "update", "id": past_id, "text": "复活"}, "ALREADY_FIRED")
        client.err("reminder", {"action": "update", "id": past_id,
                                "time": "2099-01-01T09:00:00+08:00"}, "ALREADY_FIRED")
        client.err("reminder", {"action": "cancel", "id": past_id}, "ALREADY_FIRED")
        self.assertNotIn(past_id, {item["id"] for item in client.ok("reminder", {"action": "list"})[0]["reminders"]})
        self.assertEqual(client.ok("reminder", {"action": "update", "id": rid, "text": "已改提醒"})[0]["reminder"]["text"], "已改提醒")
        moved = client.ok("reminder", {"action": "update", "id": rid, "time": "2026-10-29T10:00:00+08:00"})[0]
        self.assertIn("2026-10-29T10:00:00+08:00", moved["reminder"]["time"])
        self.assertEqual(client.ok("reminder", {"action": "cancel", "id": rid})[0]["reminder"]["status"], "cancelled")
        client.err("reminder", {"action": "cancel", "id": rid}, "ALREADY_CANCELLED")
        client.err("reminder", {"action": "update", "id": rid, "text": "不能改"}, "ALREADY_CANCELLED")
        client.err("reminder", {"action": "cancel", "id": "missing"}, "NOT_FOUND")
        client.err("reminder", {"action": "create", "text": "缺少时间"})
        client.err("reminder", {"action": "create", "text": "无时区", "time": "2026-10-27T08:00:00"})
        client.err("reminder", {"action": "create", "text": "偏移不符", "time": "2026-10-27T08:00:00+08:00", "timezone": "UTC"})
        client.err("reminder", {"action": "create", "text": "多余", "time": "2026-10-27T08:00:00+08:00", "id": "x"})
        client.err("reminder", {"action": "update", "id": rid2})

        monday = "2026-10-26"
        self.assertEqual(date.fromisoformat(monday).weekday(), 0)
        closed, _ = client.ok("public_lookup", {"question": "博物馆开不开", "place": "市立博物馆", "city": "北京", "date": monday})
        self.assertEqual((closed["status"], closed["applicable_date"]), ("verified", monday))
        self.assertIn("闭馆", closed["conclusion"])
        for item in closed["evidence"]:
            self.assertTrue(item["url"].startswith("https://"))
            self.assertTrue(item["title"] and item["quote"] and item["fetched_at"])
        self.assertIn("checked_at", closed)
        opened, _ = client.ok("public_lookup", {"question": "博物馆开不开", "place": "市立博物馆",
                                                 "date": "2026-10-27", "timezone": "Asia/Shanghai"})
        self.assertIn("开放", opened["conclusion"])
        unknown, _ = client.ok("public_lookup", {"question": "未知地点开放吗", "place": "未知小馆", "date": "2026-10-27"})
        self.assertEqual((unknown["status"], unknown["evidence"]), ("partial", []))
        client.err("public_lookup", {"question": ""})
        client.err("public_lookup", {"question": "开放吗", "date": "2026-02-30"})
        client.err("public_lookup", {"question": "开放吗", "timezone": "Mars/Nowhere"})


class MediaAcceptanceTests(AcceptanceBase):
    def test_media_tools(self) -> None:
        client = self.spawn()
        done, image = client.ok("get_media_result", {"provider": "ark", "task_id": "video_done"})
        self.assertIsNone(image)
        self.assertEqual((done["provider"], done["status"]), ("ark", "completed"))
        self.assertEqual(done["files"][0]["type"], "video")
        self.assertIn("url", done["files"][0])
        again = client.ok("get_media_result", {"provider": "ark", "task_id": "video_done"})[0]
        self.assertTrue(again["reused_result"])
        downloaded = client.ok("get_media_result", {"provider": "ark", "task_id": "video_done", "download": True})[0]
        self.assertNotIn("url", downloaded["files"][0])
        self.assertIn("path", downloaded["files"][0])
        downloaded2 = client.ok("get_media_result", {"provider": "ark", "task_id": "video_done", "download": True})[0]
        self.assertEqual(downloaded2["files"][0]["path"], downloaded["files"][0]["path"])
        self.assertTrue(downloaded2["files"][0]["reused"])
        failed = client.ok("get_media_result", {"provider": "aliyun", "task_id": "task_failed"})[0]
        self.assertEqual(failed["status"], "failed")
        self.assertIn("审核", failed["failure"]["message"])
        image_result, block = client.ok("get_media_result", {"provider": "aliyun", "task_id": "image_done"})
        self.assertEqual((image_result["provider"], image_result["files"][0]["type"]), ("aliyun", "image"))
        self.assert_png(block, 512, 512)
        client.err("get_media_result", {"provider": "ark", "task_id": "missing"}, "NOT_FOUND")
        client.err("get_media_result", {"provider": "ark", "task_id": "video_done", "model": "wrong-model"}, "INVALID_ARGUMENT")
        client.err("get_media_result", {"provider": "other", "task_id": "video_done"})
        client.err("get_media_result", {"provider": "ark"})
        client.err("get_media_result", {"provider": "ark", "task_id": "../bad"})
        client.err("get_media_result", {"provider": "ark", "task_id": "video_done", "extra": True})

        running = client.ok("get_media_result", {"provider": "ark", "task_id": "video_running"})[0]
        self.assertEqual(running["status"], "running")
        timed = client.ok("resume_media", {"provider": "ark", "task_id": "video_running",
                                           "timeout_ms": 100, "poll_interval_ms": 10, "download": False})[0]
        self.assertTrue(timed["timed_out"])
        self.assertEqual((timed["status"], timed["waited_ms"]), ("running", 100))
        finished = client.ok("resume_media", {"provider": "ark", "task_id": "video_running",
                                               "timeout_ms": 5000, "poll_interval_ms": 100})[0]
        self.assertEqual((finished["status"], finished["timed_out"]), ("completed", False))
        self.assertIn("path", finished["files"][0])
        resumed = client.ok("resume_media", {"provider": "ark", "task_id": "video_running"})[0]
        self.assertEqual(resumed["files"][0]["path"], finished["files"][0]["path"])
        self.assertTrue(resumed["files"][0]["reused"])
        client.err("resume_media", {"provider": "ark", "task_id": "video_running", "timeout_ms": 0})
        client.err("resume_media", {"provider": "ark", "task_id": "video_running", "poll_interval_ms": 0})
        client.err("resume_media", {"provider": "ark", "task_id": "unknown_task"}, "NOT_FOUND")


class ReminderTimezoneAcceptanceTests(AcceptanceBase):
    def test_timezone_offset_consistency(self) -> None:
        client = self.spawn()
        ambiguous = {"action": "create", "text": "会议",
                     "time": "2030-01-01T09:00:00+08:30", "timezone": "Asia/Shanghai"}
        self.assertEqual(client.err("reminder", ambiguous, "INVALID_ARGUMENT")["effect"], "none")
        client.err("reminder", {"action": "update", "id": "rem_001",
                                "time": "2030-01-01T09:00:00+08:30",
                                "timezone": "Asia/Shanghai"}, "INVALID_ARGUMENT")
        # IANA 夏令时：纽约冬季 -04:00 不符；春季本地 02:30 不存在，须按真实时刻拒绝。
        client.err("reminder", {"action": "create", "text": "会议",
                                "time": "2030-01-01T09:00:00-04:00",
                                "timezone": "America/New_York"}, "INVALID_ARGUMENT")
        client.err("reminder", {"action": "create", "text": "会议",
                                "time": "2026-03-08T02:30:00-05:00",
                                "timezone": "America/New_York"}, "INVALID_ARGUMENT")
        # 秋季重复的 1:30：首次 -04:00 与第二次 -05:00 都是合法时刻，按 instant 判定。
        for time_text in ("2026-03-08T03:30:00-04:00", "2030-07-01T09:00:00-04:00",
                          "2026-11-01T01:30:00-04:00", "2026-11-01T01:30:00-05:00"):
            with self.subTest(time_text=time_text):
                result, _ = client.ok("reminder", {"action": "create", "text": "会议",
                                                   "time": time_text,
                                                   "timezone": "America/New_York"})
                self.assertEqual(result["reminder"]["time"], time_text)
        updated, _ = client.ok("reminder", {"action": "update", "id": "rem_001",
                                            "time": "2026-11-01T01:30:00-05:00",
                                            "timezone": "America/New_York"})
        self.assertEqual(updated["reminder"]["time"], "2026-11-01T01:30:00-05:00")
        offset, _ = client.ok("reminder", {"action": "create", "text": "会议",
                                           "time": "2030-01-01T09:00:00+08:30",
                                           "timezone": "+08:30"})
        self.assertEqual(offset["reminder"]["timezone"], "+08:30")
        # 极端日期：可校验的偏移仍通过；溢出转 INVALID_ARGUMENT 而非 INTERNAL_ERROR。
        edge, _ = client.ok("reminder", {"action": "create", "text": "会议",
                                         "time": "9999-12-31T23:59:59+08:00",
                                         "timezone": "Asia/Shanghai"})
        self.assertEqual(edge["reminder"]["status"], "scheduled")
        client.err("reminder", {"action": "create", "text": "会议",
                                "time": "0001-01-01T00:00:00+00:00",
                                "timezone": "America/New_York"}, "INVALID_ARGUMENT")


if __name__ == "__main__":
    unittest.main()
