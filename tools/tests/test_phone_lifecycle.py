"""进程内插件手机生命周期测试（复用 test_phone 的假桥接设施）。"""

from __future__ import annotations

import os
import threading
import time
import unittest
from unittest import mock

from hermes_mcp import device as device_module
from hermes_mcp import lifecycle as lifecycle_module
from hermes_mcp.common import ToolError
from hermes_mcp.lifecycle import PhoneLifecycle
from tests.test_phone import bridge_env, text_result


class FakeCtx:
    def __init__(self) -> None:
        self.middleware: dict[str, object] = {}
        self.hooks: dict[str, list[object]] = {}
        self.unload: list[object] = []

    def register_middleware(self, kind: str, callback: object) -> None:
        self.middleware[kind] = callback

    def register_hook(self, name: str, callback: object) -> None:
        self.hooks.setdefault(name, []).append(callback)

    def on_unload(self, callback: object) -> None:
        self.unload.append(callback)

    def fire(self, name: str, **kwargs: object) -> None:
        for callback in self.hooks.get(name, []):
            callback(**kwargs)  # type: ignore[operator]

    def run_middleware(self, tool_name: str, args: object, next_call: object, **kwargs: object) -> object:
        callback = self.middleware["tool_execution"]
        return callback(tool_name=tool_name, args=args, next_call=next_call, **kwargs)  # type: ignore[operator]


def ok_handler(request: dict) -> dict:
    if request.get("method") == "tools/call":
        name = request["params"]["name"]
        if name == "screen":
            return text_result("屏幕 s3 · Demo")
        if name == "scroll":
            return text_result("已滚动。\n\n屏幕 s4 · Demo")
        return text_result("ok")
    return {}


def meta_of(call: dict) -> dict:
    return call["params"]["_meta"]["hermes-go/phone-caller"]


def calls_of(bridge: object) -> list[dict]:
    return [r for r in bridge.requests if r.get("method") == "tools/call"]


class PhoneLifecycleTests(unittest.TestCase):
    def test_middleware_context_identity_and_non_phone_bypass(self) -> None:
        with bridge_env(ok_handler) as (bridge, _):
            lifecycle = PhoneLifecycle()
            ctx = FakeCtx()
            self.assertIs(lifecycle.register(ctx), lifecycle)
            self.assertEqual(ctx.middleware.keys(), {"tool_execution"})
            self.assertEqual(
                set(ctx.hooks),
                {"on_session_end", "on_session_finalize", "on_session_reset", "on_session_delete", "agent_loop_stopped"},
            )
            self.assertEqual(len(ctx.unload), 1)
            try:
                seen = []

                def non_phone(payload: object) -> str:
                    seen.append(payload)
                    return "bypass"

                self.assertEqual(
                    ctx.run_middleware("terminal", {"command": "x"}, non_phone, session_id="s", turn_id="t"),
                    "bypass",
                )
                self.assertEqual(seen, [{"command": "x"}])
                self.assertEqual(calls_of(bridge), [])

                def phone_next(payload: dict) -> tuple:
                    return lifecycle.call("screen", payload)

                data, image = ctx.run_middleware(
                    "phone_screen",
                    {"display": "main"},
                    phone_next,
                    session_id="sess-m",
                    turn_id="turn-m",
                    tool_call_id="call-m",
                )
                self.assertIsNone(image)
                self.assertEqual(data["observation"], "s3")
                self.assertEqual(
                    meta_of(calls_of(bridge)[-1]),
                    {"v": 1, "sessionId": "sess-m", "runId": "turn-m", "callId": "call-m", "runLifecycle": 1},
                )

                data, _ = lifecycle.call(
                    "screen", {"display": "main"}, session_id="direct-s", turn_id="direct-t", tool_call_id="direct-c"
                )
                self.assertEqual(data["observation"], "s3")
                self.assertEqual(meta_of(calls_of(bridge)[-1])["sessionId"], "direct-s")

                before = len(calls_of(bridge))
                with self.assertRaises(ToolError) as caught:
                    lifecycle.call(
                        "screen",
                        {"display": "main", "sessionId": "forged"},
                        session_id="direct-s",
                        turn_id="direct-t",
                        tool_call_id="direct-c2",
                    )
                self.assertEqual(caught.exception.code, "INVALID_ARGUMENT")
                self.assertEqual(len(calls_of(bridge)), before)
            finally:
                lifecycle.close()

    def test_missing_session_id_rejected_without_fallback(self) -> None:
        with bridge_env(ok_handler) as (bridge, _):
            lifecycle = PhoneLifecycle()
            try:
                for args in ({}, {"session_id": "forged-in-args"}):
                    with self.assertRaises(ToolError) as caught:
                        lifecycle.call("screen", args)
                    self.assertEqual(caught.exception.code, "INVALID_ARGUMENT")
                    self.assertEqual(caught.exception.effect, "none")
                self.assertEqual(bridge.requests, [])
            finally:
                lifecycle.close()

    def test_per_turn_backend_isolates_observations_and_connections(self) -> None:
        with bridge_env(ok_handler) as (bridge, _):
            lifecycle = PhoneLifecycle()
            try:
                lifecycle.call("screen", {"display": "main"}, session_id="s1", turn_id="t1", tool_call_id="c1")
                lifecycle.call(
                    "scroll", {"direction": "down", "display": "main"},
                    session_id="s2", turn_id="t2", tool_call_id="c2",
                )
                names = [call["params"]["name"] for call in calls_of(bridge)]
                self.assertEqual(names, ["screen", "screen", "scroll"])
                self.assertEqual(calls_of(bridge)[-1]["params"]["arguments"]["screen"], "s3")
                self.assertGreaterEqual(len(bridge.hellos), 2)
            finally:
                lifecycle.close()

    def test_late_turn_end_does_not_cancel_new_turn(self) -> None:
        with bridge_env(ok_handler) as (bridge, _):
            lifecycle = PhoneLifecycle()
            ctx = FakeCtx()
            lifecycle.register(ctx)
            try:
                lifecycle.call("screen", {"display": "main"}, session_id="s", turn_id="t1", tool_call_id="c1")
                ctx.fire("on_session_end", session_id="s", turn_id="t1", completed=True)
                ends = [r for r in bridge.requests if r.get("method") == "hermes-go/phone-run-end"]
                self.assertEqual(len(ends), 1)
                self.assertEqual(ends[0]["params"]["runId"], "t1")

                hellos_before = len(bridge.hellos)
                lifecycle.call("screen", {"display": "main"}, session_id="s", turn_id="t2", tool_call_id="c2")
                self.assertGreater(len(bridge.hellos), hellos_before)

                # 迟到/重复的旧回合结束不得影响新回合。
                ctx.fire("on_session_end", session_id="s", turn_id="t1", completed=False, interrupted=True)
                lifecycle.call("screen", {"display": "main"}, session_id="s", turn_id="t2", tool_call_id="c3")
                self.assertEqual(meta_of(calls_of(bridge)[-1])["runId"], "t2")
                self.assertEqual(len([r for r in bridge.requests if r.get("method") == "hermes-go/phone-run-end"]), 1)

                ctx.fire("on_session_end", session_id="s", turn_id="t2", completed=True)
                ends = [r for r in bridge.requests if r.get("method") == "hermes-go/phone-run-end"]
                self.assertEqual(len(ends), 2)
                self.assertEqual(ends[1]["params"]["runId"], "t2")
                self.assertEqual(ends[1]["params"]["completion"], "completed")
            finally:
                lifecycle.close()

    def test_queued_call_rejected_after_turn_cancel(self) -> None:
        started = threading.Event()
        release = threading.Event()
        calls = 0
        lock = threading.Lock()

        def handler(request: dict) -> dict:
            nonlocal calls
            if request.get("method") == "tools/call":
                with lock:
                    calls += 1
                    index = calls
                if index == 1:
                    started.set()
                    release.wait(timeout=3)
                return text_result("屏幕 s9 · Demo")
            return {}

        with bridge_env(handler, timeout_ms=5000) as (bridge, _):
            lifecycle = PhoneLifecycle()
            ctx = FakeCtx()
            lifecycle.register(ctx)
            errors: list[BaseException] = []

            def invoke(call_id: str) -> None:
                try:
                    lifecycle.call("screen", {"display": "main"}, session_id="s", turn_id="tq", tool_call_id=call_id)
                except BaseException as exc:
                    errors.append(exc)

            try:
                first = threading.Thread(target=invoke, args=("c1",))
                first.start()
                self.assertTrue(started.wait(timeout=2))
                second = threading.Thread(target=invoke, args=("c2",))
                second.start()
                time.sleep(0.08)
                ctx.fire("on_session_end", session_id="s", turn_id="tq", interrupted=True)
                first.join(timeout=2)
                second.join(timeout=2)
                self.assertFalse(first.is_alive())
                self.assertFalse(second.is_alive())
                self.assertEqual(len(errors), 2)
                self.assertTrue(all(isinstance(error, ToolError) for error in errors))
                self.assertEqual([c["params"]["_meta"]["hermes-go/phone-caller"]["callId"] for c in calls_of(bridge)], ["c1"])
                ends = [r for r in bridge.requests if r.get("method") == "hermes-go/phone-run-end"]
                self.assertEqual(len(ends), 1)
                self.assertEqual(ends[0]["params"]["completion"], "other")
            finally:
                release.set()
                lifecycle.close()

    def test_unload_cleans_up_and_config_paths_match(self) -> None:
        self.assertEqual(device_module._DEFAULT_CONFIG, "/opt/hermes-go/phone/bridge.json")
        self.assertEqual(lifecycle_module.PLUGIN_BRIDGE_CONFIG, "/opt/hermes-go/phone/bridge.json")
        with bridge_env(ok_handler) as (bridge, _):
            lifecycle = PhoneLifecycle()
            ctx = FakeCtx()
            lifecycle.register(ctx)
            lifecycle.call("screen", {"display": "main"}, session_id="s", turn_id="t", tool_call_id="c")
            ctx.unload[0]()  # type: ignore[operator]
            ends = [r for r in bridge.requests if r.get("method") == "hermes-go/phone-run-end"]
            self.assertEqual(len(ends), 1)
            self.assertEqual(ends[0]["params"]["sessionId"], "s")
            with self.assertRaises(ToolError) as caught:
                lifecycle.call("screen", {"display": "main"}, session_id="s", turn_id="t2", tool_call_id="c2")
            self.assertEqual(caught.exception.code, "DEVICE_UNAVAILABLE")

        with mock.patch.dict(os.environ, {"HERMES_PHONE_BRIDGE_CONFIG": ""}, clear=False):
            with self.assertRaises(ToolError) as stdio:
                device_module._load_config()
            self.assertIn("/opt/hermes-go/phone/bridge.json", stdio.exception.message)
            with device_module.caller_context("s", "t", "c", config_path=lifecycle_module.PLUGIN_BRIDGE_CONFIG):
                with self.assertRaises(ToolError) as plugin:
                    device_module._load_config()
            self.assertIn("/opt/hermes-go/phone/bridge.json", plugin.exception.message)

    def test_abstract_socket_uses_kernel_uid_under_proot_zero(self) -> None:
        unix_name = "hermes-lifecycle-" + os.urandom(6).hex()
        with bridge_env(ok_handler, unix=unix_name) as (bridge, _):
            lifecycle = PhoneLifecycle()
            try:
                with mock.patch("hermes_mcp.device.os.getuid", return_value=0):
                    data, _ = lifecycle.call(
                        "screen", {"display": "main"}, session_id="su", turn_id="tu", tool_call_id="cu"
                    )
                self.assertEqual(data["observation"], "s3")
                self.assertEqual(meta_of(calls_of(bridge)[0])["sessionId"], "su")
            finally:
                lifecycle.close()


if __name__ == "__main__":
    unittest.main()
