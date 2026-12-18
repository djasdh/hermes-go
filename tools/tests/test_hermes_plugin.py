"""Hermes 原生手机插件注册、调用与错误处理测试（仅标准库、假生命周期）。"""

from __future__ import annotations

import copy
import json
import re
import sys
import types
import unittest
from pathlib import Path
from typing import Any
from unittest import mock

TOOLS_DIR = Path(__file__).resolve().parents[1]
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import hermes_mcp  # noqa: F401
from hermes_mcp import phone  # noqa: E402
from hermes_mcp.common import ToolError  # noqa: E402

import hermes_plugin  # noqa: E402

PLUGIN_DIR = TOOLS_DIR / "hermes_plugin"

# 保留已有能力的回归基线，新增工具不必在测试中再登记一次。
REQUIRED_TOOLS = {
    "apps",
    "open",
    "intent",
    "calendar_list",
    "notify",
    "clipboard",
    "screen",
    "tap",
    "tap_xy",
    "type",
    "scroll",
    "key",
    "collect",
    "run",
    "handoff",
    "android_shell",
    "mascot",
}
RAW_TOOL_NAMES = set(phone.TOOLS) - {'diagnostics'}
EXPECTED_TOOLS = {f"phone_{name}" for name in RAW_TOOL_NAMES}


class FakeContext:
    def __init__(self) -> None:
        self.tools: list[dict[str, Any]] = []
        self.hooks: list[tuple[tuple[Any, ...], dict[str, Any]]] = []

    def register_tool(self, **kwargs: Any) -> str:
        self.tools.append(kwargs)
        return "tool-handle"

    def register_hook(self, *args: Any, **kwargs: Any) -> str:
        self.hooks.append((args, kwargs))
        return "hook-handle"


class FakeLifecycle:
    def __init__(self, outcome: Any = None, error: BaseException | None = None) -> None:
        self.outcome = outcome if outcome is not None else ({"ok": True}, None)
        self.error = error
        self.registered: list[Any] = []
        self.calls: list[tuple[str, Any, dict[str, Any]]] = []

    def register(self, ctx: Any) -> None:
        self.registered.append(ctx)

    def call(self, name: str, args: Any, **kwargs: Any) -> Any:
        self.calls.append((name, args, kwargs))
        if self.error is not None:
            raise self.error
        if callable(self.outcome):
            return self.outcome(name, args, **kwargs)
        return self.outcome


def register_with(lifecycle: FakeLifecycle) -> tuple[FakeContext, dict[str, dict[str, Any]]]:
    ctx = FakeContext()
    hermes_plugin.register(ctx, lifecycle=lifecycle)
    tools = {item["name"]: item for item in ctx.tools}
    return ctx, tools


def parse_json(text: str) -> dict[str, Any]:
    payload = json.loads(text)
    assert isinstance(payload, dict)
    return payload


def parse_manifest_tools(manifest: str) -> list[str]:
    lines = manifest.splitlines()
    start = lines.index("provides_tools:")
    declared: list[str] = []
    for line in lines[start + 1 :]:
        match = re.fullmatch(r"\s+-\s+(\S+)\s*", line)
        if match is None:
            break
        declared.append(match.group(1))
    return declared


class ManifestTests(unittest.TestCase):
    def test_manifest_template_has_no_manual_provides_tools(self) -> None:
        manifest = (PLUGIN_DIR / "plugin.yaml").read_text(encoding="utf-8")
        self.assertRegex(manifest, r"(?m)^name:\s*hermes-phone\s*$")
        self.assertRegex(manifest, r"(?m)^version:\s*\S+")
        self.assertRegex(manifest, r"(?m)^description:\s*\S+")
        self.assertNotIn("provides_tools", manifest)
        self.assertNotIn("phone_diagnostics", manifest)

    def test_render_manifest_appends_all_registered_tools(self) -> None:
        manifest = (PLUGIN_DIR / "plugin.yaml").read_text(encoding="utf-8")
        rendered = hermes_plugin.render_manifest(manifest)
        declared = parse_manifest_tools(rendered)
        self.assertTrue(REQUIRED_TOOLS <= RAW_TOOL_NAMES)
        self.assertEqual(len(declared), len(EXPECTED_TOOLS))
        self.assertEqual(set(declared), EXPECTED_TOOLS)
        self.assertNotIn("phone_diagnostics", rendered)
        self.assertNotIn("diagnostics", declared)
        self.assertTrue(rendered.startswith(manifest))
        # 保留模板中的其他字段与钩子声明。
        self.assertIn("provides_middleware:", rendered)
        self.assertIn("provides_hooks:", rendered)

    def test_render_manifest_is_idempotent_and_replaces_old_list(self) -> None:
        manifest = (PLUGIN_DIR / "plugin.yaml").read_text(encoding="utf-8")
        rendered = hermes_plugin.render_manifest(manifest)
        self.assertEqual(hermes_plugin.render_manifest(rendered), rendered)
        self.assertEqual(rendered.count("provides_tools:"), 1)

        old = (
            "name: hermes-phone\n"
            "provides_tools:\n"
            "  - phone_diagnostics\n"
            "  - stale_tool\n"
            "provides_hooks:\n"
            "  - on_session_end\n"
        )
        migrated = hermes_plugin.render_manifest(old)
        self.assertNotIn("stale_tool", migrated)
        self.assertNotIn("phone_diagnostics", migrated)
        self.assertIn("provides_hooks:\n  - on_session_end", migrated)
        self.assertEqual(set(parse_manifest_tools(migrated)), EXPECTED_TOOLS)
        self.assertEqual(migrated.count("provides_tools:"), 1)


class RegistrationTests(unittest.TestCase):
    def test_register_lifecycle_and_all_tools(self) -> None:
        lifecycle = FakeLifecycle()
        ctx, tools = register_with(lifecycle)

        self.assertEqual(lifecycle.registered, [ctx])
        self.assertEqual(len(ctx.tools), len(EXPECTED_TOOLS))
        self.assertEqual(set(tools), EXPECTED_TOOLS)
        self.assertNotIn("phone_diagnostics", tools)
        self.assertEqual(len(tools), len(ctx.tools))

        manifest = (PLUGIN_DIR / "plugin.yaml").read_text(encoding="utf-8")
        rendered = hermes_plugin.render_manifest(manifest)
        for name in EXPECTED_TOOLS:
            self.assertIn(f"- {name}", rendered)

    def test_registration_reuses_existing_schema_without_rewriting(self) -> None:
        before = copy.deepcopy(phone.TOOLS)
        lifecycle = FakeLifecycle()
        _ctx, tools = register_with(lifecycle)

        for raw_name in RAW_TOOL_NAMES:
            registered_name = f"phone_{raw_name}"
            description, source_schema = before[raw_name]
            item = tools[registered_name]
            self.assertEqual(item["toolset"], "phone")
            self.assertEqual(item["default_platforms"], ("cli",))
            self.assertEqual(item["description"], description)
            self.assertTrue(callable(item["handler"]))
            schema = item["schema"]
            self.assertEqual(
                set(schema),
                {"name", "description", "parameters"},
            )
            self.assertEqual(schema["name"], registered_name)
            self.assertEqual(schema["description"], description)
            self.assertEqual(schema["parameters"], source_schema)

        # 注册过程不得回写共享的现有工具定义。
        self.assertEqual(phone.TOOLS, before)

    def test_default_lifecycle_import_uses_public_interface(self) -> None:
        created: list[Any] = []

        class FakePhoneLifecycle:
            def __init__(self) -> None:
                self.registered: list[Any] = []
                self.calls: list[tuple[str, Any, dict[str, Any]]] = []
                created.append(self)

            def register(self, ctx: Any) -> None:
                self.registered.append(ctx)

            def call(self, name: str, args: Any, **kwargs: Any) -> Any:
                self.calls.append((name, args, kwargs))
                return {"name": name}, None

        module = types.ModuleType("hermes_mcp.lifecycle")
        module.PhoneLifecycle = FakePhoneLifecycle  # type: ignore[attr-defined]

        ctx = FakeContext()
        with mock.patch.dict(sys.modules, {"hermes_mcp.lifecycle": module}):
            hermes_plugin.register(ctx)

        self.assertEqual(len(created), 1)
        lifecycle = created[0]
        self.assertEqual(lifecycle.registered, [ctx])
        self.assertEqual(len(ctx.tools), len(EXPECTED_TOOLS))
        tools = {item["name"]: item for item in ctx.tools}
        result = parse_json(tools["phone_screen"]["handler"]({"mode": "image"}))
        self.assertEqual(result, {"success": True, "data": {"name": "screen"}})
        self.assertEqual(
            lifecycle.calls,
            [("screen", {"mode": "image"}, {})],
        )


class HandlerTests(unittest.TestCase):
    def test_handler_forwards_raw_name_unmodified_args_and_kwargs(self) -> None:
        secret = "super-secret-password"
        receipt = {"entered": True, "submitted": False, "length": len(secret)}
        lifecycle = FakeLifecycle(outcome=(receipt, None))
        _ctx, tools = register_with(lifecycle)
        args = {"text": secret}
        kwargs = {"task_id": "task-1", "session_id": "session-1", "custom": 7}

        result = tools["phone_type"]["handler"](args, **kwargs)

        self.assertIsInstance(result, str)
        self.assertEqual(lifecycle.calls[0][0], "type")
        self.assertIs(lifecycle.calls[0][1], args)
        self.assertEqual(lifecycle.calls[0][1], {"text": secret})
        self.assertEqual(lifecycle.calls[0][2], kwargs)
        payload = parse_json(result)
        self.assertEqual(payload, {"success": True, "data": receipt})
        # 敏感输入不回显，回执只保留 projection 字段。
        self.assertNotIn(secret, result)
        self.assertNotIn("display", lifecycle.calls[0][1])

    def test_success_text_and_official_multimodal_image_envelope(self) -> None:
        data = {"text": "屏幕 s1", "observation": "s1"}
        image = {"type": "image", "data": "aGVsbG8=", "mimeType": "image/png"}
        lifecycle = FakeLifecycle(outcome=(data, image))
        _ctx, tools = register_with(lifecycle)

        result = tools["phone_screen"]["handler"]({"mode": "image"})
        text = json.dumps(
            {"success": True, "data": data},
            ensure_ascii=False,
            allow_nan=False,
            separators=(",", ":"),
        )
        self.assertEqual(
            result,
            {
                "_multimodal": True,
                "content": [
                    {"type": "text", "text": text},
                    {
                        "type": "image_url",
                        "image_url": {
                            "url": "data:image/png;base64,aGVsbG8="
                        },
                    },
                ],
                "text_summary": text,
            },
        )
        json.dumps(result, ensure_ascii=False, allow_nan=False)

        # 无图结果保持普通 JSON 字符串，不包空 envelope。
        lifecycle.outcome = ({"apps": []}, None)
        plain = tools["phone_apps"]["handler"]({})
        self.assertIsInstance(plain, str)
        self.assertEqual(parse_json(plain), {"success": True, "data": {"apps": []}})

    def test_tool_error_and_unexpected_exception(self) -> None:
        error = ToolError("INVALID_ARGUMENT", "参数不符合", "none", {"path": "$"})
        _ctx, tools = register_with(FakeLifecycle(error=error))
        payload = parse_json(tools["phone_apps"]["handler"]({}))
        self.assertEqual(
            payload,
            {
                "success": False,
                "error": {
                    "code": "INVALID_ARGUMENT",
                    "message": "参数不符合",
                    "effect": "none",
                    "details": {"path": "$"},
                },
            },
        )

        # details 不可序列化时丢弃 details，保留受信错误字段。
        bad_details = ToolError("E_CODE", "失败", "applied", {"obj": object()})
        _ctx, tools = register_with(FakeLifecycle(error=bad_details))
        payload = parse_json(tools["phone_apps"]["handler"]({}))
        self.assertEqual(
            payload,
            {
                "success": False,
                "error": {"code": "E_CODE", "message": "失败", "effect": "applied"},
            },
        )

        secret = "runtime-secret-token"
        _ctx, tools = register_with(FakeLifecycle(error=RuntimeError(secret)))
        text = tools["phone_apps"]["handler"]({})
        self.assertIsInstance(text, str)
        payload = parse_json(text)
        self.assertEqual(
            payload,
            {
                "success": False,
                "error": {
                    "code": "INTERNAL_ERROR",
                    "message": "工具执行失败",
                    "effect": "possible",
                },
            },
        )
        self.assertNotIn(secret, text)
        self.assertNotIn("RuntimeError", text)

        # 敏感输入工具错误也不回显请求原文或额外 details。
        typed_secret = "otp-123456"
        _ctx, tools = register_with(
            FakeLifecycle(
                error=ToolError(
                    "NATIVE_FAILED", "type 工具执行失败", "possible"
                )
            )
        )
        text = tools["phone_type"]["handler"]({"text": typed_secret})
        self.assertEqual(
            parse_json(text),
            {
                "success": False,
                "error": {
                    "code": "NATIVE_FAILED",
                    "message": "type 工具执行失败",
                    "effect": "possible",
                },
            },
        )
        self.assertNotIn(typed_secret, text)

    def test_malformed_backend_results_are_rejected_without_leaks(self) -> None:
        huge_secret = "BIG_SECRET_VALUE"
        outcomes: list[Any] = [
            [{"data": huge_secret}, None],
            "not-a-tuple-" + huge_secret,
            (huge_secret, None),
            ({"value": huge_secret}, "bad-image-" + huge_secret),
            (
                {"value": huge_secret},
                {"type": "text", "data": "aGVsbG8=", "mimeType": "image/png"},
            ),
            (
                {"value": huge_secret},
                {"type": "image", "data": "", "mimeType": "image/png"},
            ),
            (
                {"value": huge_secret},
                {"type": "image", "data": "aGVsbG8=", "mimeType": "text/plain"},
            ),
            (
                {"value": huge_secret},
                {"type": "image", "data": "!!!", "mimeType": "image/png"},
            ),
            ({"n": float("nan"), "value": huge_secret}, None),
            ({"s": "\ud800", "value": huge_secret}, None),
            ({"obj": object(), "value": huge_secret}, None),
        ]
        for outcome in outcomes:
            with self.subTest(outcome=repr(outcome)):
                _ctx, tools = register_with(FakeLifecycle(outcome=outcome))
                text = tools["phone_apps"]["handler"]({})
                self.assertIsInstance(text, str)
                payload = parse_json(text)
                self.assertEqual(
                    payload,
                    {
                        "success": False,
                        "error": {
                            "code": "INTERNAL_ERROR",
                            "message": "工具执行失败",
                            "effect": "possible",
                        },
                    },
                )
                self.assertNotIn(huge_secret, text)
                self.assertNotIn("ValueError", text)
                self.assertNotIn("TypeError", text)

    def test_existing_validation_flow_through_lifecycle(self) -> None:
        class ValidatingLifecycle:
            def __init__(self) -> None:
                self.calls: list[tuple[str, Any, dict[str, Any]]] = []

            def register(self, ctx: Any) -> None:
                self.ctx = ctx

            def call(self, name: str, args: Any, **kwargs: Any) -> Any:
                self.calls.append((name, args, kwargs))
                normalized = phone.validate(name, args)
                return {"normalized": normalized, "kwargs": kwargs}, None

        lifecycle = ValidatingLifecycle()
        ctx = FakeContext()
        hermes_plugin.register(ctx, lifecycle=lifecycle)
        tools = {item["name"]: item for item in ctx.tools}

        ok = parse_json(tools["phone_apps"]["handler"]({}, task_id="t1"))
        self.assertEqual(
            ok,
            {
                "success": True,
                "data": {
                    "normalized": {"limit": 100, "offset": 0},
                    "kwargs": {"task_id": "t1"},
                },
            },
        )
        self.assertEqual(lifecycle.calls[0], ("apps", {}, {"task_id": "t1"}))

        failure = parse_json(tools["phone_open"]["handler"]({}))
        self.assertFalse(failure["success"])
        self.assertEqual(failure["error"]["code"], "INVALID_ARGUMENT")
        self.assertEqual(failure["error"]["effect"], "none")
        self.assertIn("参数校验失败", failure["error"]["message"])

        mismatch = parse_json(
            tools["phone_type"]["handler"](
                {
                    "observation": "b3",
                    "id": 1,
                    "text": "x",
                    "display": "main",
                }
            )
        )
        self.assertEqual(mismatch["error"]["code"], "INVALID_ARGUMENT")
        self.assertEqual(mismatch["error"]["effect"], "none")


if __name__ == "__main__":
    unittest.main()
