"""个人助理工具、生产分发与外部宿主命令测试。"""

from __future__ import annotations

import json
import os
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

from hermes_mcp import backend, personal
from hermes_mcp.backend import Backend
from hermes_mcp.common import ToolError

HOST_SCRIPT = r'''
import json, os, sys, time
mode = os.environ.get("HOST_MODE", "ok")
pidfile = os.environ.get("HOST_PIDFILE")
if pidfile:
    open(pidfile, "w", encoding="utf-8").write(str(os.getpid()))
line = sys.stdin.readline()
log = os.environ.get("HOST_LOG")
if log:
    env_seen = {k: v for k, v in os.environ.items() if k.startswith(("HERMES_MEDIA_", "HERMES_PHONE_", "LEGACY_PHONE_")) or k == "PHONE_BRIDGE_CONFIG"}
    open(log, "a", encoding="utf-8").write(json.dumps({"argv": sys.argv[1:], "request": json.loads(line), "env": env_seen}, ensure_ascii=False) + "\n")
if mode == "sleep":
    time.sleep(30)
    sys.exit(0)
if mode == "nonzero":
    print(json.dumps({"success": True, "data": {"posted": True}}))
    sys.exit(7)
if mode == "stderr":
    sys.stderr.write("HOST_SECRET_ERROR")
    print(json.dumps({"success": True, "data": {"posted": True}}))
    sys.exit(3)
if mode == "oversize":
    sys.stdout.write('{"success":true,"data":{"x":"' + "a" * 5000 + '"}}\n')
    sys.exit(0)
if mode == "extra":
    sys.stdout.write('{"success":true,"data":{}}\n{"success":true,"data":{}}\n')
    sys.exit(0)
if mode == "badjson":
    print("{bad")
    sys.exit(0)
if mode == "badimage":
    print(json.dumps({"success": True, "data": {"posted": True}, "image": {"type": "image", "data": "!", "mimeType": "image/png"}}))
    sys.exit(0)
if mode == "error":
    print(json.dumps({"success": False, "error": {"code": "PERMISSION_DENIED", "message": "未授权", "effect": "possible"}}))
    sys.exit(0)
delay = float(os.environ.get("HOST_DELAY", "0"))
if delay:
    time.sleep(delay)
request = json.loads(line)
name, args = request["name"], request["arguments"]
if mode == "nonfinite":
    sys.stdout.write('{"success":true,"data":{"v":1e999}}\n')
    sys.exit(0)
if mode in ("notices", "notices_image"):
    response = {"success": True, "data": {"notices": [{"id": "n1", "app": "微信", "package": "com.tencent.mm", "posted_at": "2026-01-01T00:00:00Z", "title": "秘密", "text": "正文", "ongoing": False, "extra": "drop"}], "count": 1, "truncated": False, "extra_top": 1}}
    if mode == "notices_image":
        response["image"] = {"type": "image", "data": "aGVsbG8=", "mimeType": "image/png"}
elif mode == "notices_many":
    row = {"id": "n1", "app": "A", "package": "com.tencent.mm", "posted_at": "2026-01-01T00:00:00Z", "ongoing": False}
    response = {"success": True, "data": {"notices": [row, {**row, "id": "n2"}, {**row, "id": "n3"}], "count": 3, "truncated": False}}
elif mode == "notices_pkg":
    response = {"success": True, "data": {"notices": [{"id": "n1", "app": "A", "package": "com.other.app", "posted_at": "2026-01-01T00:00:00Z", "ongoing": False}], "count": 1, "truncated": False}}
elif mode == "lookup":
    response = {"success": True, "data": {"status": "verified", "conclusion": "开放", "applicable_date": "2026-12-16", "evidence": [{"title": "公告", "url": "https://example.com/a", "quote": "正常开放", "fetched_at": "2026-01-01T00:00:00Z"}], "checked_at": "2026-01-01T00:00:00Z"}}
elif mode == "lookup_noevidence":
    response = {"success": True, "data": {"status": "verified", "conclusion": "开放", "evidence": [], "checked_at": "2026-01-01T00:00:00Z"}}
elif mode == "lookup_date":
    response = {"success": True, "data": {"status": "partial", "conclusion": "待定", "applicable_date": "2026-12-17", "evidence": [], "checked_at": "2026-01-01T00:00:00Z"}}
elif mode == "photo_mismatch":
    response = {"success": True, "data": {"id": "wrong", "name": "a.jpg", "width": 10, "height": 20, "mime_type": "image/jpeg"}, "image": {"type": "image", "data": "aGVsbG8=", "mimeType": "image/jpeg"}}
elif mode == "photo_noimage":
    response = {"success": True, "data": {"id": args["id"], "name": "a.jpg", "width": 10, "height": 20, "mime_type": "image/jpeg"}}
elif mode == "photo":
    response = {"success": True, "data": {"id": args["id"], "name": "a.jpg", "width": 10, "height": 20, "mime_type": "image/jpeg"}, "image": {"type": "image", "data": "aGVsbG8=", "mimeType": "image/jpeg"}}
elif name == "type":
    if mode == "type_empty":
        response = {"success": True, "data": {}}
    elif mode == "type_false":
        response = {"success": True, "data": {"entered": False, "submitted": False, "length": 0}}
    elif mode == "type_contradiction":
        response = {"success": True, "data": {"entered": False, "submitted": True, "length": 3}}
    elif mode == "type_malformed":
        response = {"success": True, "data": {"entered": "true", "submitted": False, "length": 0}}
    elif mode == "type_error":
        response = {"success": False, "error": {"code": "NATIVE_FAILED", "message": args["text"], "effect": "possible", "details": {"native_text": args["text"]}}}
    else:
        response = {"success": True, "data": {"entered": True, "submitted": bool(args.get("submit")), "length": len(args["text"])}}
elif name == "notify_user":
    response = {"success": True, "data": {"posted": True, "notification_id": "n-1"}}
elif name == "reminder":
    if args.get("action") == "list":
        response = {"success": True, "data": {"reminders": [], "truncated": False}}
    else:
        response = {"success": True, "data": {"reminder": {"id": "r1", "text": "x", "time": "2030-01-01T00:00:00+00:00", "timezone": "+00:00", "status": "scheduled"}}}
else:
    response = {"success": True, "data": {"echo": {"name": name, "arguments": args}}}
print(json.dumps(response, ensure_ascii=False))
'''


class PersonalToolTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls._script_dir = tempfile.TemporaryDirectory()
        cls.script = Path(cls._script_dir.name) / "host.py"
        cls.script.write_text(HOST_SCRIPT, encoding="utf-8")

    @classmethod
    def tearDownClass(cls) -> None:
        cls._script_dir.cleanup()

    def setUp(self) -> None:
        self._case = tempfile.TemporaryDirectory()
        self.addCleanup(self._case.cleanup)
        self.case_dir = Path(self._case.name)
        self.log = self.case_dir / "host.log"
        self.store = self.case_dir / "reminders.sqlite3"

    def host_env(self, mode: str = "ok", **extra: str) -> dict[str, str]:
        values = {"HERMES_DEVICE_COMMAND": json.dumps([sys.executable, str(self.script)], ensure_ascii=False), "HOST_MODE": mode, "HOST_LOG": str(self.log), "HERMES_DEVICE_TIMEOUT": "", "HERMES_DEVICE_MAX_REQUEST": "", "HERMES_DEVICE_MAX_RESPONSE": "", "HERMES_REMINDER_STORE": str(self.store)}
        values.update(extra)
        return values

    def local_env(self) -> dict[str, str]:
        return {"HERMES_DEVICE_COMMAND": "", "HERMES_REMINDER_STORE": str(self.store), "HERMES_MEDIA_ALLOWED_TASKS": ""}

    def expect(self, code: str, fn) -> ToolError:
        with self.assertRaises(ToolError) as caught:
            fn()
        self.assertEqual(caught.exception.code, code)
        return caught.exception

    def read_calls(self) -> list[dict]:
        return [json.loads(line) for line in self.log.read_text(encoding="utf-8").splitlines()]

    def test_tools_and_validation(self) -> None:
        self.assertEqual(set(personal.TOOLS), {"photos_recent", "photo_view", "notify_user", "recent_notices", "map_open", "reminder", "public_lookup"})
        self.assertEqual(personal.validate("photos_recent", {}), {"limit": 20, "offset": 0})
        self.assertEqual(personal.validate("photo_view", {"id": " 42 "}), {"id": "42", "max_edge": 1280})
        self.assertEqual(personal.validate("recent_notices", {}), {"limit": 20, "include_content": False})
        created = personal.validate("reminder", {"action": "create", "text": " 喝水 ", "time": "2030-01-01T09:00:00+08:00", "timezone": "Asia/Shanghai"})
        self.assertEqual(created["text"], "喝水")
        bad_cases = [
            ("photos_recent", {"limit": 0}), ("photos_recent", {"offset": True}), ("photos_recent", {"album": "   "}), ("photos_recent", {"extra": 1}),
            ("photo_view", {}), ("photo_view", {"id": "1", "max_edge": 32}), ("notify_user", {"text": "   "}), ("recent_notices", {"package": "com.x;y"}),
            ("map_open", {}), ("map_open", {"address": "x", "lat": 1, "lng": 2}), ("map_open", {"address": "x", "lat": 1}), ("map_open", {"lat": 91, "lng": 0}), ("map_open", {"address": "x", "mode": "fly"}),
            ("reminder", {"action": "create", "text": "a"}), ("reminder", {"action": "create", "text": "a", "time": "2030-01-01T09:00:00"}),
            ("reminder", {"action": "create", "text": "a", "time": "2030-01-01T09:00:00+08:60"}),
            ("reminder", {"action": "create", "text": "a", "time": "2030-01-01T09:00:00+08:00", "timezone": "+08:60"}),
            ("reminder", {"action": "list", "start": "2030-01-02T00:00:00Z", "end": "2030-01-01T00:00:00Z"}),
            ("reminder", {"action": "update", "id": "r1"}), ("reminder", {"action": "cancel", "id": "r1", "text": "x"}),
            ("public_lookup", {"question": " "}), ("public_lookup", {"question": "x", "date": "2030-02-30"}), ("public_lookup", {"question": "x", "timezone": "Mars/Phobos"}),
        ]
        for name, args in bad_cases:
            with self.subTest(name=name, args=args):
                error = self.expect("INVALID_ARGUMENT", lambda: personal.validate(name, args))
                self.assertEqual(error.effect, "none")

    def test_reminder_timezone_offset_consistency(self) -> None:
        def create(time_text: str, timezone: str) -> dict:
            return {"action": "create", "text": "会议", "time": time_text, "timezone": timezone}

        def update(time_text: str, timezone: str) -> dict:
            return {"action": "update", "id": "r1", "time": time_text, "timezone": timezone}

        # 复现缺陷：+08:30 与 Asia/Shanghai(+08:00) 不一致，必须在入口一致拦截。
        # IANA 夏令时、固定偏移与极端日期同样按“该时刻的偏移”校验。
        rejected = [
            create("2030-01-01T09:00:00+08:30", "Asia/Shanghai"),
            update("2030-01-01T09:00:00+08:30", "Asia/Shanghai"),
            create("2030-01-01T09:00:00+08:00", "+08:30"),
            create("2030-01-01T09:00:00+08:00", "UTC"),
            create("2030-01-01T09:00:00-04:00", "America/New_York"),  # 冬季应为 -05:00
            create("2026-03-08T02:30:00-05:00", "America/New_York"),  # 春季跳变：本地时间不存在
            create("0001-01-01T00:00:00+00:00", "America/New_York"),  # 极端日期不溢出
            create("0001-01-01T00:00:00+23:59", "+23:59"),  # 边界转换溢出
            create("9999-12-31T23:59:59+00:00", "Asia/Shanghai"),
        ]
        for args in rejected:
            with self.subTest(rejected=args):
                error = self.expect("INVALID_ARGUMENT", lambda: personal.validate("reminder", args))
                self.assertEqual(error.effect, "none")

        accepted = [
            create("2030-01-01T09:00:00+08:00", "Asia/Shanghai"),
            create("2026-03-08T03:30:00-04:00", "America/New_York"),  # 春季跳变后的真实时刻
            create("2030-07-01T09:00:00-04:00", "America/New_York"),  # 夏令时 -04:00
            create("2030-01-01T09:00:00-05:00", "America/New_York"),  # 冬令时 -05:00
            create("2026-11-01T01:30:00-04:00", "America/New_York"),  # 秋季第一次 1:30（EDT）
            create("2026-11-01T01:30:00-05:00", "America/New_York"),  # 秋季第二次 1:30（EST，合法）
            create("2030-01-01T09:00:00+08:30", "+08:30"),
            create("9999-12-31T23:59:59+08:00", "Asia/Shanghai"),
            update("2030-01-01T09:00:00+08:00", "Asia/Shanghai"),
            update("2026-11-01T01:30:00-05:00", "America/New_York"),
            {"action": "update", "id": "r1", "timezone": "Asia/Shanghai"},
            {"action": "update", "id": "r1", "time": "2030-01-01T09:00:00+08:00"},
        ]
        for args in accepted:
            with self.subTest(accepted=args):
                self.assertIsInstance(personal.validate("reminder", args), dict)

        # 生产本地存储：有歧义的 create 不落库，避免按错误时刻误投递。
        with mock.patch.dict(os.environ, self.local_env(), clear=False):
            backend = Backend()
            self.addCleanup(backend.close)
            ambiguous = create("2030-01-01T09:00:00+08:30", "Asia/Shanghai")
            self.expect("INVALID_ARGUMENT", lambda: backend.call("reminder", ambiguous))
            listed, _ = backend.call("reminder", {"action": "list"})
            self.assertEqual(listed["reminders"], [])

        # 外部宿主：有歧义参数在启动宿主前被拦截，不泄漏给宿主。
        with mock.patch.dict(os.environ, self.host_env(), clear=False):
            self.expect("INVALID_ARGUMENT", lambda: Backend().call("reminder", ambiguous))
            self.assertFalse(self.log.exists())

    def test_external_host_success_image_and_no_shell(self) -> None:
        marker = self.case_dir / "pwned"
        argv = [sys.executable, str(self.script), f"x; touch {marker}"]
        with mock.patch.dict(os.environ, self.host_env(HERMES_DEVICE_COMMAND=json.dumps(argv)), clear=False):
            backend = Backend()
            self.addCleanup(backend.close)
            data, image = backend.call("notify", {"title": "标题", "text": "正文"})
            self.assertIsNone(image)
            self.assertEqual(data["echo"], {"name": "notify", "arguments": {"title": "标题", "text": "正文"}})
            posted, _ = backend.call("notify_user", {"text": "你好"})
            self.assertEqual(posted, {"posted": True, "notification_id": "n-1"})
            self.assertFalse(marker.exists())
            calls = self.read_calls()
            self.assertEqual(calls[0]["argv"], argv[2:])
            self.assertEqual(calls[1]["request"], {"name": "notify_user", "arguments": {"text": "你好"}})
        with mock.patch.dict(os.environ, self.host_env("photo"), clear=False):
            photo, image = Backend().call("photo_view", {"id": "p1"})
            self.assertEqual(photo["id"], "p1")
            self.assertEqual(image, {"type": "image", "data": "aGVsbG8=", "mimeType": "image/jpeg"})

    def test_no_spawn_for_invalid_calls(self) -> None:
        with mock.patch.dict(os.environ, self.host_env(), clear=False):
            self.expect("INVALID_ARGUMENT", lambda: Backend().call("notify_user", {"text": "  "}))
            self.expect("UNKNOWN_TOOL", lambda: Backend().call("not_a_tool", {}))
        self.assertFalse(self.log.exists())

    def test_host_errors_nonzero_and_limits(self) -> None:
        cases = [("error", "PERMISSION_DENIED", "possible"), ("badjson", "INVALID_RESPONSE", "possible"), ("extra", "INVALID_RESPONSE", "possible"), ("badimage", "INVALID_RESPONSE", "possible"), ("nonfinite", "INVALID_RESPONSE", "possible"), ("nonzero", "HOST_FAILED", "possible"), ("stderr", "HOST_FAILED", "possible")]
        for mode, code, effect in cases:
            with self.subTest(mode=mode):
                with mock.patch.dict(os.environ, self.host_env(mode), clear=False):
                    error = self.expect(code, lambda: Backend().call("notify_user", {"text": "x"}))
                    self.assertEqual(error.effect, effect)
                    self.assertNotIn("HOST_SECRET_ERROR", error.message)
        with mock.patch.dict(os.environ, self.host_env("oversize", HERMES_DEVICE_MAX_RESPONSE="256"), clear=False):
            started = time.monotonic()
            self.expect("RESPONSE_TOO_LARGE", lambda: Backend().call("notify_user", {"text": "x"}))
            self.assertLess(time.monotonic() - started, 2.0)
        with mock.patch.dict(os.environ, self.host_env(HERMES_DEVICE_MAX_REQUEST="128"), clear=False):
            self.expect("REQUEST_TOO_LARGE", lambda: Backend().call("notify_user", {"text": "x" * 300}))
        for value in ("not json", "[]", '["python", 1]'):
            with self.subTest(value=value):
                with mock.patch.dict(os.environ, self.host_env(HERMES_DEVICE_COMMAND=value), clear=False):
                    self.expect("INVALID_CONFIG", lambda: Backend().call("notify_user", {"text": "x"}))
        self.assertGreaterEqual(backend.COMMAND_TIMEOUT, 600.0)

    def test_nonascii_digit_config_rejected_cleanly(self) -> None:
        # int() 对非 ASCII 数字（²）与超长数字串（Python 3.11+ 全局位数限制）
        # 都会抛 ValueError；配置解析必须返回 INVALID_CONFIG/none，
        # 不能把异常逃逸成 INTERNAL_ERROR/possible。
        for name in ("HERMES_DEVICE_MAX_REQUEST", "HERMES_DEVICE_MAX_RESPONSE"):
            for value in ("²", "3" * 5000):
                with self.subTest(name=name, value=value[:8]):
                    with mock.patch.dict(os.environ, self.host_env(**{name: value}), clear=False):
                        error = self.expect(
                            "INVALID_CONFIG", lambda: Backend().call("notify_user", {"text": "x"})
                        )
                        self.assertEqual(error.effect, "none")
        self.assertFalse(self.log.exists())

    def test_timeout_kills_process_group(self) -> None:
        pidfile = self.case_dir / "host.pid"
        env = self.host_env("sleep", HERMES_DEVICE_TIMEOUT="0.2", HOST_PIDFILE=str(pidfile))
        started = time.monotonic()
        with mock.patch.dict(os.environ, env, clear=False):
            self.expect("TIMEOUT", lambda: Backend().call("notify_user", {"text": "x"}))
        self.assertLess(time.monotonic() - started, 2.0)
        pid = int(pidfile.read_text(encoding="utf-8"))
        time.sleep(0.05)
        with self.assertRaises(ProcessLookupError):
            os.kill(pid, 0)

    def test_local_unavailable_media_dispatch_and_close(self) -> None:
        with mock.patch.dict(os.environ, self.local_env(), clear=False):
            backend = Backend()
            self.addCleanup(backend.close)
            for name, args in [("photos_recent", {}), ("photo_view", {"id": "1"}), ("recent_notices", {}), ("public_lookup", {"question": "x"})]:
                with self.subTest(name=name):
                    self.expect("UNAVAILABLE", lambda: backend.call(name, args))
            self.expect("INVALID_ARGUMENT", lambda: backend.call("notify", {"title": "x"}))
            self.expect("UNAVAILABLE", lambda: backend.call("get_media_result", {"provider": "ark", "task_id": "task-1"}))
            self.expect("INVALID_ARGUMENT", lambda: backend.call("get_media_result", {"provider": "bad", "task_id": "task-1"}))
            backend.close()

    def test_reminder_local_contract_and_sqlite(self) -> None:
        with mock.patch.dict(os.environ, self.local_env(), clear=False):
            backend = Backend()
            self.addCleanup(backend.close)
            created, _ = backend.call("reminder", {"action": "create", "text": " 喝水 ", "time": "2030-01-01T09:00:00+08:00", "timezone": "Asia/Shanghai"})
            first = created["reminder"]
            self.assertEqual(first, {"id": first["id"], "text": "喝水", "time": "2030-01-01T09:00:00+08:00", "timezone": "Asia/Shanghai", "status": "scheduled"})
            self.assertTrue(self.store.exists())
            second, _ = backend.call("reminder", {"action": "create", "text": "开会", "time": "2030-01-02T00:00:00Z"})
            self.assertEqual(second["reminder"]["timezone"], "+00:00")
            listed, _ = backend.call("reminder", {"action": "list"})
            self.assertEqual(set(listed), {"reminders", "truncated"})
            self.assertFalse(listed["truncated"])
            self.assertEqual([item["id"] for item in listed["reminders"]], [first["id"], second["reminder"]["id"]])
            limited, _ = backend.call("reminder", {"action": "list", "limit": 1})
            self.assertTrue(limited["truncated"])
            updated, _ = backend.call("reminder", {"action": "update", "id": first["id"], "text": "喝热水"})
            self.assertEqual(updated["reminder"]["text"], "喝热水")
            self.assertEqual(updated["reminder"]["status"], "scheduled")
            cancelled, _ = backend.call("reminder", {"action": "cancel", "id": second["reminder"]["id"]})
            self.assertEqual(cancelled["reminder"]["status"], "cancelled")
            self.expect("NOT_FOUND", lambda: backend.call("reminder", {"action": "cancel", "id": "missing"}))
            persisted, _ = Backend().call("reminder", {"action": "list"})
            self.assertEqual([item["id"] for item in persisted["reminders"]], [first["id"]])

    def test_reminder_delivery_and_external_receipt(self) -> None:
        with mock.patch.dict(os.environ, self.local_env(), clear=False):
            backend = Backend()
            self.addCleanup(backend.close)
            backend.call("reminder", {"action": "create", "text": "旧提醒", "time": "2020-01-01T00:00:00Z"})
            future, _ = backend.call("reminder", {"action": "create", "text": "未来", "time": "2099-01-01T00:00:00Z"})
            with mock.patch.dict(os.environ, self.host_env("ok"), clear=False):
                fired = backend.deliver_due_reminders(now="2026-01-01T00:00:00Z")
                self.assertEqual(len(fired), 1)
                self.assertEqual(fired[0]["status"], "fired")
                self.assertEqual(set(fired[0]), {"id", "text", "time", "timezone", "status"})
                self.assertEqual(self.read_calls()[-1]["request"]["name"], "notify_user")
            remaining, _ = backend.call("reminder", {"action": "list"})
            self.assertEqual([item["id"] for item in remaining["reminders"]], [future["reminder"]["id"]])
            self.log.unlink()
            due, _ = backend.call("reminder", {"action": "create", "text": "失败", "time": "2020-01-01T00:00:00Z"})
            with mock.patch.dict(os.environ, self.host_env("error"), clear=False):
                self.expect("PERMISSION_DENIED", lambda: backend.deliver_due_reminders(now="2026-01-01T00:00:00Z"))
            still, _ = backend.call("reminder", {"action": "list"})
            self.assertIn(due["reminder"]["id"], [item["id"] for item in still["reminders"]])
        with mock.patch.dict(os.environ, self.host_env("ok"), clear=False):
            receipt, _ = Backend().call("reminder", {"action": "create", "text": "x", "time": "2030-01-01T00:00:00+00:00"})
            self.assertEqual(set(receipt), {"reminder"})
            self.assertEqual(set(receipt["reminder"]), {"id", "text", "time", "timezone", "status"})

    def test_personal_result_contracts(self) -> None:
        with mock.patch.dict(os.environ, self.host_env("notices"), clear=False):
            data, _ = Backend().call("recent_notices", {"package": "com.tencent.mm"})
            self.assertEqual(data, {"notices": [{"id": "n1", "app": "微信", "package": "com.tencent.mm", "posted_at": "2026-01-01T00:00:00Z", "ongoing": False}], "count": 1, "truncated": False})
            full, _ = Backend().call("recent_notices", {"package": "com.tencent.mm", "include_content": True})
            self.assertEqual(full["notices"][0]["title"], "秘密")
            self.assertNotIn("extra", full["notices"][0])
        expectations = [
            ("notices_image", "recent_notices", {"package": "com.tencent.mm"}, "INVALID_RESPONSE"),
            ("notices_many", "recent_notices", {"limit": 2}, "INVALID_RESPONSE"),
            ("notices_pkg", "recent_notices", {"package": "com.tencent.mm"}, "INVALID_RESPONSE"),
            ("lookup_noevidence", "public_lookup", {"question": "开不开"}, "INVALID_RESPONSE"),
            ("lookup_date", "public_lookup", {"question": "开不开", "date": "2026-12-16"}, "INVALID_RESPONSE"),
            ("photo_mismatch", "photo_view", {"id": "p1"}, "INVALID_RESPONSE"),
            ("photo_noimage", "photo_view", {"id": "p1"}, "INVALID_RESPONSE"),
        ]
        for mode, name, args, code in expectations:
            with self.subTest(mode=mode):
                with mock.patch.dict(os.environ, self.host_env(mode), clear=False):
                    self.expect(code, lambda: Backend().call(name, args))
        with mock.patch.dict(os.environ, self.host_env("lookup"), clear=False):
            lookup, _ = Backend().call("public_lookup", {"question": "开不开", "date": "2026-12-16"})
            self.assertEqual(lookup["status"], "verified")
            self.assertEqual(lookup["applicable_date"], "2026-12-16")
            self.assertEqual(lookup["evidence"][0]["quote"], "正常开放")

    def test_type_receipt_projection(self) -> None:
        text = "保密输入内容"
        # 外部命令：真实的 V1 三字段原样投影，不泄露原文或图片。
        with mock.patch.dict(os.environ, self.host_env(), clear=False):
            data, image = Backend().call("type", {"text": text, "submit": True})
        self.assertEqual(data, {"entered": True, "submitted": True, "length": len(text)})
        self.assertIsNone(image)
        self.assertNotIn(text, json.dumps(data, ensure_ascii=False))
        request = self.read_calls()[-1]["request"]
        self.assertEqual(request["name"], "type")
        self.assertEqual(request["arguments"]["text"], text)

        # 宿主明确 entered=false/submitted=false：不能按请求 submit=true 改报成功。
        with mock.patch.dict(os.environ, self.host_env("type_false"), clear=False):
            data, _ = Backend().call("type", {"text": text, "submit": True})
        self.assertEqual(data, {"entered": False, "submitted": False, "length": 0})

        # 空、矛盾、畸形回执一律拒绝，且 effect=possible。
        for mode in ("type_empty", "type_contradiction", "type_malformed"):
            with self.subTest(mode=mode):
                with mock.patch.dict(os.environ, self.host_env(mode), clear=False):
                    error = self.expect("INVALID_RESPONSE", lambda: Backend().call("type", {"text": text}))
                self.assertEqual(error.effect, "possible")
                self.assertNotIn(text, error.message)

        # 宿主错误 message 含原文：固定文案，保留安全的 code/effect。
        with mock.patch.dict(os.environ, self.host_env("type_error"), clear=False):
            error = self.expect("NATIVE_FAILED", lambda: Backend().call("type", {"text": text}))
        self.assertEqual(error.effect, "possible")
        self.assertEqual(error.message, "type 工具执行失败")
        self.assertNotIn(text, error.message)

        # 兼容桥：明确的普通原生成功回执（非空 text + observation）才投影；
        # 回执未说 submitted 时，不因请求 submit=true 而声称提交成功。
        receipt = ({"text": "输入完成", "observation": "s2"}, None)
        with mock.patch.dict(os.environ, self.local_env(), clear=False):
            with mock.patch.object(Backend, "_device_call", return_value=receipt):
                data, image = Backend().call("type", {"text": text, "submit": True})
        self.assertEqual(data, {"entered": True, "submitted": False, "length": len(text)})
        self.assertIsNone(image)

        # 空/未知兼容桥回执不伪报成功。
        for empty in ({}, {"text": ""}, {"text": "未知"}, {"observation": "s2"}):
            with self.subTest(receipt=empty):
                with mock.patch.dict(os.environ, self.local_env(), clear=False):
                    with mock.patch.object(Backend, "_device_call", return_value=(empty, None)):
                        error = self.expect("INVALID_RESPONSE", lambda: Backend().call("type", {"text": text}))
                self.assertEqual(error.effect, "possible")

        # 兼容桥失败（含原文 message/details）不伪造成功，文案固定。
        with mock.patch.dict(os.environ, self.local_env(), clear=False):
            with mock.patch.object(Backend, "_device_call", side_effect=ToolError(
                "TIMEOUT", text, effect="possible", details={"native_text": text}
            )):
                error = self.expect("TIMEOUT", lambda: Backend().call("type", {"text": text}))
        self.assertEqual(error.effect, "possible")
        self.assertEqual(error.message, "type 工具执行失败")
        self.assertIsNone(error.details)
        self.assertNotIn(text, error.message)

    def test_host_env_excludes_media_and_phone_secrets(self) -> None:
        env = self.host_env("ok", HERMES_MEDIA_ARK_API_KEY="media-secret", HERMES_MEDIA_DOWNLOAD_DIR="/secret", HERMES_PHONE_TOKEN="phone-token", HERMES_PHONE_CONFIG="/secret.json", LEGACY_PHONE_BRIDGE_CONFIG="/secret2", PHONE_BRIDGE_CONFIG="/secret3")
        with mock.patch.dict(os.environ, env, clear=False):
            data, _ = Backend().call("notify_user", {"text": "x"})
        self.assertEqual(data, {"posted": True, "notification_id": "n-1"})
        self.assertEqual(self.read_calls()[-1]["env"], {})

    def test_reminder_fired_is_terminal_and_skips_changed(self) -> None:
        with mock.patch.dict(os.environ, self.local_env(), clear=False):
            backend = Backend()
            self.addCleanup(backend.close)
            created, _ = backend.call("reminder", {"action": "create", "text": "到点", "time": "2020-01-01T00:00:00Z"})
            reminder_id = created["reminder"]["id"]
            with mock.patch.dict(os.environ, self.host_env("ok"), clear=False):
                fired = backend.deliver_due_reminders(now="2026-01-01T00:00:00Z")
            self.assertEqual([item["id"] for item in fired], [reminder_id])
            self.assertEqual(fired[0]["status"], "fired")
            self.expect("ALREADY_FIRED", lambda: backend.call("reminder", {"action": "update", "id": reminder_id, "text": "复活"}))
            self.assertEqual(backend.call("reminder", {"action": "list"})[0]["reminders"], [])
            rescheduled, _ = backend.call("reminder", {"action": "create", "text": "改期", "time": "2020-01-01T00:00:00Z"})
            backend.call("reminder", {"action": "update", "id": rescheduled["reminder"]["id"], "time": "2099-01-01T00:00:00Z"})
            cancelled, _ = backend.call("reminder", {"action": "create", "text": "取消", "time": "2020-01-01T00:00:00Z"})
            backend.call("reminder", {"action": "cancel", "id": cancelled["reminder"]["id"]})
            before = len(self.read_calls())
            with mock.patch.dict(os.environ, self.host_env("ok"), clear=False):
                self.assertEqual(backend.deliver_due_reminders(now="2026-01-01T00:00:00Z"), [])
            self.assertEqual(len(self.read_calls()), before)

    def test_reminder_concurrent_delivery_not_duplicated(self) -> None:
        with mock.patch.dict(os.environ, self.local_env(), clear=False):
            created, _ = Backend().call("reminder", {"action": "create", "text": "并发", "time": "2020-01-01T00:00:00Z"})
            self.assertEqual(created["reminder"]["status"], "scheduled")
        results: list[list[dict]] = []
        errors: list[ToolError] = []

        def deliver() -> None:
            try:
                results.append(Backend().deliver_due_reminders(now="2026-01-01T00:00:00Z"))
            except ToolError as error:
                errors.append(error)

        with mock.patch.dict(os.environ, self.host_env("ok", HOST_DELAY="0.3"), clear=False):
            first = threading.Thread(target=deliver)
            first.start()
            deadline = time.monotonic() + 3
            while not self.log.exists() and time.monotonic() < deadline:
                time.sleep(0.01)
            self.assertTrue(self.log.exists())
            second = threading.Thread(target=deliver)
            second.start()
            first.join(timeout=5)
            second.join(timeout=5)
            self.assertFalse(first.is_alive() or second.is_alive())
            self.assertEqual(errors, [])
            fired = [item for result in results for item in result]
            self.assertEqual(len(fired), 1)
            self.assertEqual(fired[0]["status"], "fired")
            self.assertEqual(len(self.read_calls()), 1)
        with mock.patch.dict(os.environ, self.local_env(), clear=False):
            listed, _ = Backend().call("reminder", {"action": "list"})
            self.assertEqual(listed["reminders"], [])


if __name__ == "__main__":
    unittest.main()
