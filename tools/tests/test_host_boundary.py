"""生产模式宿主边界端到端测试（仅标准库 unittest，不使用真机/外网）。"""

from __future__ import annotations

import base64
import json
import os
import queue
import struct
import subprocess
import sys
import tempfile
import threading
import unittest
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parents[1]
RESPONSE_TIMEOUT = 10.0
HOST = r'''
import base64, json, os, struct, sys, zlib

def chunk(kind, payload):
    return struct.pack(">I", len(payload)) + kind + payload + struct.pack(">I", zlib.crc32(kind + payload) & 0xFFFFFFFF)

width, height = 16, 12
raw = b"".join(b"\x00" + b"\x10\x20\x30" * width for _ in range(height))
png = (b"\x89PNG\r\n\x1a\n"
       + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
       + chunk(b"IDAT", zlib.compress(raw))
       + chunk(b"IEND", b""))

req = json.loads(sys.stdin.readline())
with open(os.environ["HOST_LOG"], "a", encoding="utf-8") as f:
    f.write(json.dumps(req, ensure_ascii=False) + "\n")
name, args = req["name"], req["arguments"]
if name == "screen":
    out = {
        "success": True,
        "data": {"text": "屏幕 s1", "observation": "s1", "image": {"width": width, "height": height}},
        "image": {"type": "image", "data": base64.b64encode(png).decode("ascii"), "mimeType": "image/png"},
    }
elif name == "tap_xy" and args.get("observation") == "s9":
    out = {"success": False, "error": {"code": "RESULT_UNKNOWN", "message": "设备结果未知", "effect": "possible"}}
else:
    out = {"success": True, "data": {"echo": req}}
print(json.dumps(out, ensure_ascii=False))
'''


class HostBoundaryTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.tmp = Path(self._tmp.name)
        self.log = self.tmp / "requests.jsonl"
        host = self.tmp / "host.py"
        host.write_text(HOST, encoding="utf-8")
        env = {
            "PATH": os.environ.get("PATH", ""),
            "HOME": str(self.tmp),
            "TMPDIR": str(self.tmp),
            "LC_ALL": "C.UTF-8",
            "LANG": "C.UTF-8",
            "PYTHONPATH": str(TOOLS_DIR),
            "PYTHONDONTWRITEBYTECODE": "1",
            "HOST_LOG": str(self.log),
            "HERMES_DEVICE_COMMAND": json.dumps([sys.executable, str(host)], ensure_ascii=False),
            "HERMES_REMINDER_STORE": str(self.tmp / "reminders.sqlite3"),
            "HERMES_MEDIA_ALLOWED_TASKS": "",
        }
        self.proc = subprocess.Popen(
            [sys.executable, "-m", "hermes_mcp"],
            cwd=str(self.tmp),
            env=env,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            encoding="utf-8",
            bufsize=1,
        )
        self.addCleanup(self._stop)
        self.next_id = 0
        self.lines: queue.Queue[str | None] = queue.Queue()
        self.reader = threading.Thread(target=self._read_stdout, daemon=True)
        self.reader.start()

    def _read_stdout(self):
        assert self.proc.stdout is not None
        try:
            for line in self.proc.stdout:
                self.lines.put(line)
        finally:
            self.lines.put(None)

    def _stop(self):
        proc = self.proc
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
        for stream in (proc.stdin, proc.stdout):
            if stream is not None:
                stream.close()

    def exchange(self, message):
        assert self.proc.stdin is not None
        if isinstance(message, str):
            text = message
        else:
            text = json.dumps(message, ensure_ascii=False, separators=(",", ":"))
        self.proc.stdin.write(text + "\n")
        self.proc.stdin.flush()
        try:
            line = self.lines.get(timeout=RESPONSE_TIMEOUT)
        except queue.Empty:
            self.fail(f"等待 MCP 响应超时（{RESPONSE_TIMEOUT} 秒）")
        if line is None:
            self.fail("MCP 服务提前退出")
        return json.loads(line)

    def request(self, method, params=None):
        self.next_id += 1
        message = {"jsonrpc": "2.0", "id": self.next_id, "method": method}
        if params is not None:
            message["params"] = params
        return self.exchange(message)

    def call(self, name, args):
        result = self.request("tools/call", {"name": name, "arguments": args})["result"]
        return result, json.loads(result["content"][0]["text"])

    def host_requests(self):
        if not self.log.exists():
            return []
        return [json.loads(line) for line in self.log.read_text(encoding="utf-8").splitlines()]

    def test_host_boundary(self):
        init = self.request(
            "initialize",
            {
                "protocolVersion": "2025-11-25",
                "capabilities": {},
                "clientInfo": {"name": "boundary", "version": "1"},
            },
        )
        self.assertEqual(init["result"]["protocolVersion"], "2025-11-25")
        assert self.proc.stdin is not None
        self.proc.stdin.write('{"jsonrpc":"2.0","method":"notifications/initialized"}\n')
        self.proc.stdin.flush()

        screen_result, screen_payload = self.call("screen", {"mode": "image"})
        self.assertFalse(screen_result["isError"])
        screen_data = screen_payload["data"]
        observation = screen_data["observation"]
        width = screen_data["image"]["width"]
        height = screen_data["image"]["height"]
        self.assertEqual(screen_data["text"], "屏幕 s1")
        self.assertEqual([block["type"] for block in screen_result["content"]], ["text", "image"])
        image_block = screen_result["content"][1]
        png = base64.b64decode(image_block["data"], validate=True)
        self.assertTrue(png.startswith(b"\x89PNG\r\n\x1a\n"))
        self.assertEqual(struct.unpack(">II", png[16:24]), (width, height))
        self.assertEqual(image_block["mimeType"], "image/png")

        x, y = width // 2, height // 2
        self.assertTrue(0 <= x < width and 0 <= y < height)
        xy_result, _ = self.call("tap_xy", {"observation": observation, "x": x, "y": y})
        self.assertFalse(xy_result["isError"])
        reqs = self.host_requests()
        self.assertEqual([req["name"] for req in reqs], ["screen", "tap_xy"])
        self.assertEqual(reqs[0]["arguments"], {"display": "main", "mode": "image", "detail": False})
        self.assertEqual(reqs[1]["arguments"], {"observation": observation, "x": x, "y": y, "action": "tap"})
        before = len(reqs)
        tap_result, _ = self.call("tap", {"observation": observation, "id": 42})
        self.assertFalse(tap_result["isError"])
        reqs = self.host_requests()
        self.assertEqual(len(reqs), before + 1)
        self.assertEqual(reqs[-1]["name"], "tap")
        self.assertEqual(reqs[-1]["arguments"], {"observation": observation, "id": 42, "long": False})
        bad_calls = [
            ("task", {}),
            ("task_status", {}),
            ("intent", {"kind": "timer", "seconds": 5, "hour": 7}),
            ("tap_xy", {"observation": observation, "x": -1, "y": 10}),
            ("screen", {"mode": "image", "extra": 1}),
        ]
        for name, args in bad_calls:
            with self.subTest(name=name, args=args):
                before = len(self.host_requests())
                result, payload = self.call(name, args)
                self.assertTrue(result["isError"])
                self.assertFalse(payload["success"])
                self.assertEqual(payload["error"]["effect"], "none")
                self.assertEqual(len(self.host_requests()), before)

        before = len(self.host_requests())
        self.next_id += 1
        raw = (
            '{"jsonrpc":"2.0","id":%d,"method":"tools/call","params":'
            '{"name":"tap_xy","arguments":{"observation":"s1","x":1,"x":2,"y":3}}}'
        ) % self.next_id
        duplicate = self.exchange(raw)
        rejected = "error" in duplicate or bool(duplicate.get("result", {}).get("isError"))
        self.assertTrue(rejected, f"重复 JSON 键未被拒绝：{duplicate}")
        self.assertEqual(len(self.host_requests()), before)

        before = len(self.host_requests())
        err_result, err_payload = self.call("tap_xy", {"observation": "s9", "x": 1, "y": 2})
        self.assertTrue(err_result["isError"])
        self.assertEqual(err_payload["error"]["code"], "RESULT_UNKNOWN")
        self.assertEqual(err_payload["error"]["effect"], "possible")
        self.assertEqual(len(self.host_requests()), before + 1)

        pong = self.request("ping")
        self.assertEqual(pong["id"], self.next_id)
        self.assertEqual(pong["result"], {})


if __name__ == "__main__":
    unittest.main()
