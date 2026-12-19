"""phone_sdk 白盒测试：仅标准库，不依赖沙箱注入与真实设备。"""

from __future__ import annotations

import ast
import copy
import inspect
import io
import json
import pydoc
import sys
import types
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from typing import Any

TOOLS_DIR = Path(__file__).resolve().parents[1]
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

SDK_PATH = TOOLS_DIR / "hermes_plugin" / "phone_sdk.py"

from hermes_mcp import phone as catalog  # noqa: E402


def load_sdk() -> types.ModuleType:
    """像沙箱一样只执行源码，不依赖包导入路径。"""
    source = SDK_PATH.read_text(encoding="utf-8")
    module = types.ModuleType("phone_sdk_under_test")
    module.__file__ = str(SDK_PATH)
    code = compile(source, str(SDK_PATH), "exec")
    exec(code, module.__dict__)
    return module


def real_schemas() -> list[dict[str, Any]]:
    return [
        {
            "name": f"phone_{raw}",
            "description": description,
            "parameters": copy.deepcopy(parameters),
        }
        for raw, (description, parameters) in catalog.TOOLS.items()
        if raw != "diagnostics"
    ]


class FakeCall:
    def __init__(self, response: Any = None) -> None:
        self.response = response if response is not None else {"success": True, "data": {"ok": True}}
        self.calls: list[tuple[str, dict[str, Any]]] = []

    def __call__(self, full_name: str, args: dict[str, Any]) -> Any:
        self.calls.append((full_name, copy.deepcopy(args)))
        if callable(self.response):
            return self.response(full_name, args)
        return copy.deepcopy(self.response)


class PhoneSdkTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.sdk = load_sdk()
        cls.Phone = cls.sdk.Phone
        cls.PhoneError = cls.sdk.PhoneError

    def test_module_is_standalone_stdlib_and_never_executes_schema(self) -> None:
        source = SDK_PATH.read_text(encoding="utf-8")
        tree = ast.parse(source)
        allowed_roots = {"__future__", "copy", "inspect", "json", "keyword"}
        for node in ast.walk(tree):
            if isinstance(node, ast.Import):
                for alias in node.names:
                    self.assertIn(alias.name.split(".")[0], allowed_roots)
            elif isinstance(node, ast.ImportFrom):
                self.assertEqual(node.level, 0)
                self.assertIn((node.module or "").split(".")[0], allowed_roots)
            elif isinstance(node, ast.Call) and isinstance(node.func, ast.Name):
                self.assertNotIn(node.func.id, {"eval", "exec", "compile"})
        self.assertNotIn("eval(", source)
        self.assertNotIn("exec(", source)

    def test_tools_describe_filter_and_return_copies(self) -> None:
        schemas = real_schemas()
        extras = [
            {
                "name": "phone_diagnostics",
                "description": "不应暴露",
                "parameters": {"type": "object", "properties": {}},
            },
            {
                "name": "web_search",
                "description": "非 phone 工具",
                "parameters": {"type": "object", "properties": {"query": {"type": "string"}}},
            },
            {
                "name": "phone_tools",
                "description": "不能覆盖保留方法",
                "parameters": {"type": "object", "properties": {}},
            },
            {
                "name": "phone_bad-name",
                "description": "非法标识符",
                "parameters": {"type": "object", "properties": {}},
            },
            {
                "name": "phone__private",
                "description": "私有属性名",
                "parameters": {"type": "object", "properties": {}},
            },
        ]
        call = FakeCall()
        phone = self.Phone(schemas + extras, call)

        expected = [item["name"].removeprefix("phone_") for item in real_schemas()]
        self.assertEqual(phone.tools(), expected)
        self.assertEqual(len(phone.tools()), len(schemas))
        self.assertNotIn("diagnostics", phone.tools())
        self.assertNotIn("web_search", phone.tools())
        self.assertEqual(set(phone.tools()), {
            "apps", "open", "intent", "calendar_list", "mascot", "notify", "clipboard",
            "screen", "tap", "tap_xy", "type", "scroll", "key", "collect", "run",
            "handoff", "android_shell",
            "media", "video", "audio", "contacts", "notifications", "embedding",
            "vectors", "vision", "annotation", "resources", "search",
            "models", "permissions", "index",
        })

        # 返回列表为副本，调用方修改不会污染内部状态。
        names = phone.tools()
        names.clear()
        self.assertEqual(len(phone.tools()), len(schemas))

        described = phone.describe("apps")
        self.assertEqual(described["name"], "phone_apps")
        self.assertIn("query", described["parameters"]["properties"])
        described["parameters"]["properties"].clear()
        self.assertIn("query", phone.describe("apps")["parameters"]["properties"])

        with self.assertRaises(KeyError):
            phone.describe("diagnostics")
        with self.assertRaises(KeyError):
            phone.describe("web_search")
        with self.assertRaises(KeyError):
            phone.describe("not_a_tool")
        with self.assertRaises(TypeError):
            phone.describe(123)  # type: ignore[arg-type]
        with self.assertRaises(TypeError):
            self.Phone("not-a-list", call)
        with self.assertRaises(TypeError):
            self.Phone([], "not-callable")

    def test_all_signatures_are_keyword_only_and_dispatch(self) -> None:
        schemas = real_schemas()
        call = FakeCall(lambda full_name, args: {"success": True, "data": {"tool": full_name, "args": args}})
        phone = self.Phone(schemas, call)

        for schema in schemas:
            short = schema["name"].removeprefix("phone_")
            parameters = schema["parameters"]
            props = parameters.get("properties", {})
            required = list(parameters.get("required", []))
            with self.subTest(tool=short):
                method = getattr(phone, short)
                self.assertTrue(callable(method))
                self.assertEqual(method.__name__, short)
                signature = inspect.signature(method)
                expected_names = list(props)
                for name in required:
                    if name not in expected_names:
                        expected_names.append(name)
                self.assertEqual(list(signature.parameters), expected_names)
                for name, parameter in signature.parameters.items():
                    self.assertEqual(parameter.kind, inspect.Parameter.KEYWORD_ONLY)
                    if name in required:
                        self.assertIs(parameter.default, inspect.Parameter.empty)
                    else:
                        self.assertIsNone(parameter.default)
                kwargs = {name: f"v-{name}" for name in required}
                result = method(**kwargs)
                self.assertEqual(result["tool"], schema["name"])
                self.assertEqual(result["args"], kwargs)
                self.assertEqual(call.calls[-1], (schema["name"], kwargs))
        self.assertEqual(len(call.calls), len(schemas))

    def test_keyword_only_calls_and_metadata(self) -> None:
        schemas = real_schemas()
        call = FakeCall()
        phone = self.Phone(schemas, call)

        self.assertEqual(phone.apps(), {"ok": True})
        self.assertEqual(call.calls[-1], ("phone_apps", {}))
        phone.apps(query="设置", limit=2, offset=1)
        self.assertEqual(
            call.calls[-1],
            ("phone_apps", {"query": "设置", "limit": 2, "offset": 1}),
        )
        phone.apps(query=None)
        self.assertEqual(call.calls[-1], ("phone_apps", {"query": None}))

        with self.assertRaises(TypeError):
            phone.apps("设置")  # type: ignore[misc]
        with self.assertRaises(TypeError):
            phone.apps(unknown=1)  # type: ignore[call-arg]
        with self.assertRaises(TypeError):
            phone.tap(observation="s1")  # type: ignore[call-arg]
        phone.tap(observation="s1", id=7, long=True)
        self.assertEqual(
            call.calls[-1],
            ("phone_tap", {"observation": "s1", "id": 7, "long": True}),
        )
        self.assertEqual(len(call.calls), 4)

    def test_success_envelope_and_standard_error(self) -> None:
        call = FakeCall({"success": True, "data": {"apps": [{"package": "p"}]}})
        phone = self.Phone(real_schemas(), call)
        self.assertEqual(phone.apps(), {"apps": [{"package": "p"}]})

        error = {
            "code": "INVALID_ARGUMENT",
            "message": "参数校验失败",
            "effect": "none",
            "details": {"path": "$.query", "reason": "too long"},
        }
        call.response = {"success": False, "error": error}
        with self.assertRaises(self.PhoneError) as caught:
            phone.apps(query="x")
        exc = caught.exception
        self.assertIsInstance(exc, Exception)
        self.assertEqual(exc.code, "INVALID_ARGUMENT")
        self.assertEqual(exc.message, "参数校验失败")
        self.assertEqual(exc.effect, "none")
        self.assertEqual(exc.details, {"path": "$.query", "reason": "too long"})
        self.assertEqual(str(exc), "参数校验失败")

        call.response = {
            "success": False,
            "error": {"code": "NATIVE_FAILED", "message": "失败", "effect": "possible"},
        }
        with self.assertRaises(self.PhoneError) as caught:
            phone.apps()
        self.assertIsNone(caught.exception.details)

        call.response = {"success": True, "data": ["not", "dict"]}
        with self.assertRaises(self.PhoneError) as caught:
            phone.apps()
        self.assertEqual(caught.exception.code, "INVALID_RESPONSE")

    def test_rpc_nonstandard_errors_are_normalized(self) -> None:
        call = FakeCall()
        phone = self.Phone(real_schemas(), call)
        cases: list[tuple[Any, str]] = [
            ({"error": "Tool 'phone_apps' is not available in execute_code. Available: none"}, "RPC_ERROR"),
            ({"success": False, "error": "会话已禁用手机工具"}, "RPC_ERROR"),
            ({"success": False}, "RPC_ERROR"),
            ({"weird": "shape"}, "RPC_ERROR"),
            (["not", "a", "dict"], "RPC_ERROR"),
            (None, "RPC_ERROR"),
            ('{"error": "字符串 RPC 错误"}', "RPC_ERROR"),
            ("not-json", "RPC_ERROR"),
        ]
        for response, expected_code in cases:
            with self.subTest(response=response):
                call.response = response
                with self.assertRaises(self.PhoneError) as caught:
                    phone.apps()
                exc = caught.exception
                self.assertEqual(exc.code, expected_code)
                self.assertIsInstance(exc.message, str)
                self.assertTrue(exc.message)
                self.assertIn(exc.effect, {"none", "possible", "applied"})

        def explode(full_name: str, args: dict[str, Any]) -> Any:
            raise RuntimeError("socket closed")

        call.response = explode
        with self.assertRaises(self.PhoneError) as caught:
            phone.apps()
        self.assertEqual(caught.exception.code, "RPC_ERROR")
        self.assertIn("socket closed", caught.exception.message)
        self.assertEqual(caught.exception.effect, "possible")

        # 已经是 PhoneError 的异常原样透传。
        marker = self.PhoneError("E", "m", "none", {"k": 1})

        def raise_phone_error(full_name: str, args: dict[str, Any]) -> Any:
            raise marker

        call.response = raise_phone_error
        with self.assertRaises(self.PhoneError) as caught:
            phone.apps()
        self.assertIs(caught.exception, marker)

    def test_multimodal_envelope_preserves_images(self) -> None:
        data = {
            "text": "屏幕 s1",
            "observation": "s1",
            "image": {"width": 1080, "height": 2400, "mime_type": "image/png"},
        }
        text = json.dumps(
            {"success": True, "data": data},
            ensure_ascii=False,
            allow_nan=False,
            separators=(",", ":"),
        )
        url = "data:image/png;base64,aGVsbG8="
        envelope = {
            "_multimodal": True,
            "content": [
                {"type": "text", "text": text},
                {"type": "image_url", "image_url": {"url": url}},
            ],
            "text_summary": text,
        }

        call = FakeCall(envelope)
        phone = self.Phone(real_schemas(), call)
        result = phone.screen(mode="image")
        self.assertEqual(result["text"], "屏幕 s1")
        self.assertEqual(result["observation"], "s1")
        self.assertEqual(result["image"]["width"], 1080)
        self.assertEqual(result["image"]["height"], 2400)
        self.assertEqual(result["image"]["mime_type"], "image/png")
        self.assertEqual(result["image"]["url"], url)
        self.assertEqual(result["image"]["image_url"]["url"], url)
        self.assertEqual(result["image"]["mimeType"], "image/png")
        self.assertEqual(result["image"]["data"], "aGVsbG8=")
        self.assertEqual(result["image_url"], url)
        self.assertEqual(len(result["images"]), 1)
        self.assertEqual(result["images"][0]["image_url"]["url"], url)
        self.assertIn("aGVsbG8=", json.dumps(result, ensure_ascii=False))

        # 无既有 image 元数据时也保留图像；多图全部保留。
        second = "data:image/jpeg;base64,d29ybGQ="
        envelope2 = {
            "_multimodal": True,
            "content": [
                {"type": "text", "text": json.dumps({"success": True, "data": {"text": "两张"}})},
                {"type": "image_url", "image_url": {"url": url}},
                {"type": "image", "data": "d29ybGQ=", "mimeType": "image/jpeg"},
            ],
            "text_summary": "",
        }
        call.response = envelope2
        result2 = phone.screen(mode="image")
        self.assertEqual(result2["text"], "两张")
        self.assertEqual(result2["image"]["url"], url)
        self.assertEqual(result2["images"][1]["url"], second)
        self.assertEqual(result2["images"][1]["data"], "d29ybGQ=")

        # 多模态文本里的标准错误仍抛 PhoneError，而不是被图像掩盖。
        error_envelope = {
            "_multimodal": True,
            "content": [
                {
                    "type": "text",
                    "text": json.dumps(
                        {
                            "success": False,
                            "error": {"code": "STALE_OBSERVATION", "message": "过期", "effect": "none"},
                        },
                        ensure_ascii=False,
                    ),
                },
                {"type": "image_url", "image_url": {"url": url}},
            ],
        }
        call.response = error_envelope
        with self.assertRaises(self.PhoneError) as caught:
            phone.screen(mode="image")
        self.assertEqual(caught.exception.code, "STALE_OBSERVATION")

        # 图像数据不是标准 JSON 文本时拒绝，不执行其中内容。
        call.response = {
            "_multimodal": True,
            "content": [
                {"type": "text", "text": "__import__('os').system('exit 7')"},
                {"type": "image_url", "image_url": {"url": url}},
            ],
        }
        with self.assertRaises(self.PhoneError):
            phone.screen(mode="image")

    def test_dynamic_docs_and_help_do_not_execute_schema(self) -> None:
        schemas = real_schemas()
        call = FakeCall()
        phone = self.Phone(schemas, call)

        doc = inspect.getdoc(phone.apps)
        self.assertIsNotNone(doc)
        self.assertIn(catalog.TOOLS["apps"][0], doc)
        self.assertIn("按名称或包名筛选", doc)
        self.assertIn("query", doc)
        rendered = pydoc.render_doc(phone.apps)
        self.assertIn("apps", rendered)
        self.assertIn(catalog.TOOLS["apps"][0], rendered)
        self.assertIn("query=None", rendered)

        calendar_doc = inspect.getdoc(phone.calendar_list)
        self.assertIn("start_date", calendar_doc)
        self.assertIn("end_date", calendar_doc)
        self.assertIn("action", calendar_doc)

        # 恶意 schema 文本与参数名只能进入文档/被拒绝，绝不能当代码执行。
        malicious = {
            "name": "phone_apps",
            "description": '""" ); __import__("os").environ["PHONE_SDK_PWNED"]="1"\n',
            "parameters": {
                "type": "object",
                "properties": {
                    "query": {
                        "type": "string",
                        "description": "x'); __import__('os').system('echo pwned') #",
                    },
                    "bad-name'); __import__('os').environ['PHONE_SDK_PWNED']='1' #": {
                        "type": "string",
                    },
                    "class": {"type": "string"},
                },
            },
        }
        call2 = FakeCall()
        malicious_phone = self.Phone([malicious], call2)
        self.assertEqual(malicious_phone.tools(), ["apps"])
        sig = inspect.signature(malicious_phone.apps)
        self.assertIn("query", sig.parameters)
        self.assertNotIn(
            "bad-name'); __import__('os').environ['PHONE_SDK_PWNED']='1' #",
            sig.parameters,
        )
        self.assertNotIn("class", sig.parameters)
        self.assertIn("__import__", inspect.getdoc(malicious_phone.apps) or "")
        self.assertIsNone(__import__("os").environ.get("PHONE_SDK_PWNED"))
        self.assertEqual(malicious_phone.apps(query="ok"), {"ok": True})
        self.assertEqual(call2.calls[-1], ("phone_apps", {"query": "ok"}))

    def test_unauthorized_attributes_and_empty_authorization(self) -> None:
        schemas = real_schemas() + [
            {"name": "phone_diagnostics", "description": "", "parameters": {"type": "object", "properties": {}}},
            {"name": "web_search", "description": "", "parameters": {"type": "object", "properties": {}}},
        ]
        phone = self.Phone(schemas, FakeCall())
        for name in (
            "diagnostics", "web_search", "phone_web_search", "call", "schemas", "_call", "_schemas",
            "_entries", "not_a_tool", "__dict__",
        ):
            with self.subTest(attribute=name):
                with self.assertRaises(AttributeError):
                    getattr(phone, name)
        with self.assertRaises(AttributeError):
            phone.apps = lambda **kwargs: None  # type: ignore[method-assign]
        with self.assertRaises(AttributeError):
            del phone.apps  # type: ignore[attr-defined]
        self.assertIn("apps", dir(phone))
        self.assertNotIn("diagnostics", dir(phone))
        self.assertNotIn("web_search", dir(phone))

        empty = self.Phone([], FakeCall())
        self.assertEqual(empty.tools(), [])
        self.assertFalse(hasattr(empty, "apps"))
        with self.assertRaises(AttributeError):
            empty.apps  # noqa: B018
        with self.assertRaises(KeyError):
            empty.describe("apps")

    def test_call_count_and_arguments_are_not_shared_between_tools(self) -> None:
        schemas = real_schemas()
        call = FakeCall()
        phone = self.Phone(schemas, call)
        first = phone.apps
        second = phone.apps
        self.assertIs(first, second)
        first()
        phone.clipboard(action="read")
        self.assertEqual(call.calls, [("phone_apps", {}), ("phone_clipboard", {"action": "read"})])
        self.assertEqual(phone.tools()[0], "apps")
        self.assertEqual(phone.tools()[6], "clipboard")


if __name__ == "__main__":
    unittest.main()
