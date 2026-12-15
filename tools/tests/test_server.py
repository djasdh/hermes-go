"""Hermes Go stdio MCP 协议与校验器测试。

仅使用标准库 unittest；不依赖尚未完成的 phone/media/synthetic 模块，
通过注入假工具组与假后端覆盖协议、错误处理与 CLI 入口。
"""

from __future__ import annotations

import base64
import io
import json
import os
import random
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parents[1]
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

from hermes_mcp.common import ToolError, validate_schema  # noqa: E402
from hermes_mcp.server import (  # noqa: E402
    LATEST_PROTOCOL_VERSION,
    HermesMcpServer,
    serve,
)

ECHO_SCHEMA = {
    "type": "object",
    "properties": {
        "text": {"type": "string", "minLength": 1, "maxLength": 40},
        "count": {"type": "integer", "minimum": 1, "maximum": 5},
    },
    "required": ["text"],
    "additionalProperties": False,
}

FAKE_TOOLS = {
    "echo": ("回显工具", ECHO_SCHEMA),
    "with_image": (
        "返回图片的工具",
        {
            "type": "object",
            "properties": {"label": {"type": "string"}},
            "additionalProperties": False,
        },
    ),
}


class FakeBackend:
    def __init__(self, outcome=None, error: BaseException | None = None):
        self.outcome = outcome if outcome is not None else ({"ok": True}, None)
        self.error = error
        self.calls: list[tuple[str, dict]] = []

    def call(self, name, args):
        self.calls.append((name, args))
        if self.error is not None:
            raise self.error
        if callable(self.outcome):
            return self.outcome(name, args)
        return self.outcome


class RecordingValidator:
    def __init__(self, behavior=None):
        self.behavior = behavior
        self.calls: list[tuple[str, dict]] = []

    def __call__(self, name, args):
        self.calls.append((name, args))
        if self.behavior is not None:
            return self.behavior(name, args)
        return None


class SchemaValidator(RecordingValidator):
    """模拟真实分组 validate：先校验 schema，再执行额外语义。"""

    def __init__(self, tools=FAKE_TOOLS, behavior=None):
        super().__init__(behavior)
        self.tools = tools

    def __call__(self, name, args):
        self.calls.append((name, args))
        validate_schema(args, self.tools[name][1])
        if self.behavior is not None:
            return self.behavior(name, args)
        return None


def rpc(method: str, params=None, *, request_id=1, include_id=True):
    message = {"jsonrpc": "2.0", "method": method}
    if include_id:
        message["id"] = request_id
    if params is not None:
        message["params"] = params
    return message


def decode_tool_response(response):
    result = response["result"]
    content = result["content"]
    payload = json.loads(content[0]["text"])
    return payload, result


class TestToolError(unittest.TestCase):
    def test_attributes_and_defaults(self):
        error = ToolError("boom", "出错了")
        self.assertEqual(error.code, "boom")
        self.assertEqual(error.message, "出错了")
        self.assertEqual(error.effect, "none")
        self.assertIsNone(error.details)
        self.assertEqual(str(error), "出错了")

    def test_explicit_fields(self):
        details = {"field": "x"}
        error = ToolError("code", "msg", "applied", details)
        self.assertEqual(error.effect, "applied")
        self.assertIs(error.details, details)


class TestValidateSchema(unittest.TestCase):
    def assertInvalid(self, value, schema):
        with self.assertRaises(ToolError) as caught:
            validate_schema(value, schema)
        self.assertIn(caught.exception.code, ("INVALID_ARGUMENT", "INTERNAL_ERROR"))
        self.assertEqual(caught.exception.effect, "none")
        return caught.exception

    def test_basic_types(self):
        cases = [
            ("x", {"type": "string"}),
            (3, {"type": "integer"}),
            (3, {"type": "number"}),
            (3.5, {"type": "number"}),
            ([1, 2], {"type": "array"}),
            ({"a": 1}, {"type": "object"}),
            (True, {"type": "boolean"}),
            (False, {"type": "boolean"}),
            (None, {"type": "null"}),
            ({"x": "y", "n": 1}, {"type": "object", "properties": {"x": {"type": "string"}, "n": {"type": "integer"}}}),
        ]
        for value, schema in cases:
            with self.subTest(value=value, schema=schema):
                validate_schema(value, schema)

    def test_type_rejections_and_bool_int_mixing(self):
        invalid = [
            (True, {"type": "integer"}),
            (False, {"type": "number"}),
            (1, {"type": "boolean"}),
            (1.0, {"type": "integer"}),
            ("1", {"type": "integer"}),
            (None, {"type": "string"}),
            ([], {"type": "object"}),
            ({}, {"type": "array"}),
        ]
        for value, schema in invalid:
            with self.subTest(value=value, schema=schema):
                self.assertInvalid(value, schema)

    def test_enum_const_bool_not_equal_int(self):
        validate_schema(1, {"enum": [1, 2]})
        validate_schema("a", {"enum": ["a"]})
        self.assertInvalid(True, {"enum": [1]})
        self.assertInvalid(1, {"enum": [True]})
        validate_schema(True, {"const": True})
        self.assertInvalid(1, {"const": True})
        self.assertInvalid(False, {"const": 0})

    def test_string_limits_and_pattern(self):
        schema = {"type": "string", "minLength": 2, "maxLength": 4, "pattern": "^[a-z]+$"}
        validate_schema("abc", schema)
        self.assertInvalid("a", schema)
        self.assertInvalid("abcde", schema)
        self.assertInvalid("ab1", schema)
        self.assertInvalid("aBc", schema)

    def test_numeric_limits(self):
        schema = {"type": "number", "minimum": 1, "maximum": 2.5}
        validate_schema(1, schema)
        validate_schema(2.5, schema)
        self.assertInvalid(0.5, schema)
        self.assertInvalid(2.6, schema)
        self.assertInvalid(True, schema)

    def test_array_items_limits_and_unique(self):
        schema = {
            "type": "array",
            "items": {"type": "integer"},
            "minItems": 1,
            "maxItems": 3,
            "uniqueItems": True,
        }
        validate_schema([1, 2], schema)
        validate_schema(
            [True, 1],
            {
                "type": "array",
                "items": {},
                "minItems": 1,
                "maxItems": 3,
                "uniqueItems": True,
            },
        )
        self.assertInvalid([], schema)
        self.assertInvalid([1, 2, 3, 4], schema)
        self.assertInvalid([1, 1], schema)
        self.assertInvalid([1, "2"], schema)
        self.assertInvalid([1, 1.0], schema)
        self.assertInvalid(
            [{"a": 1, "b": 2}, {"b": 2, "a": 1}],
            {"type": "array", "uniqueItems": True},
        )
        validate_schema(
            [True, 1],
            {"type": "array", "items": {}, "uniqueItems": True},
        )

    def test_object_required_properties_additional(self):
        schema = {
            "type": "object",
            "properties": {
                "name": {"type": "string"},
                "nested": {
                    "type": "object",
                    "properties": {"n": {"type": "integer"}},
                    "additionalProperties": False,
                },
            },
            "required": ["name"],
            "additionalProperties": False,
        }
        validate_schema({"name": "a", "nested": {"n": 1}}, schema)
        self.assertInvalid({}, schema)
        self.assertInvalid({"name": "a", "extra": 1}, schema)
        self.assertInvalid({"name": "a", "nested": {"n": 1, "x": 2}}, schema)
        self.assertInvalid({"name": 1}, schema)
        self.assertInvalid({"name": None}, schema)

    def test_one_of_and_any_of(self):
        one = {"oneOf": [{"type": "integer"}, {"type": "string"}]}
        validate_schema(1, one)
        validate_schema("x", one)
        self.assertInvalid(1.5, one)
        self.assertInvalid(None, one)
        self.assertInvalid(1, {"oneOf": [{"type": "integer"}, {"type": "number"}]})
        any_schema = {"anyOf": [{"type": "integer"}, {"type": "boolean"}]}
        validate_schema(1, any_schema)
        validate_schema(True, any_schema)
        self.assertInvalid("x", any_schema)
        self.assertInvalid(1, {"anyOf": [{"type": "string"}, {"type": "boolean"}]})
        validate_schema(1, {"oneOf": [{"const": 1}, {"const": 2}]})

    def test_nan_infinity_and_unsupported_values(self):
        self.assertInvalid(float("nan"), {"type": "number"})
        self.assertInvalid(float("inf"), {"type": "number"})
        self.assertInvalid({"x": float("-inf")}, {"type": "object"})
        self.assertInvalid((1, 2), {"type": "array"})
        self.assertInvalid(b"abc", {"type": "string"})
        self.assertInvalid({1: "a"}, {"type": "object"})
        self.assertInvalid(object(), {})
        with self.assertRaises(ToolError):
            validate_schema(1, {"type": "unknown"})
        with self.assertRaises(ToolError):
            validate_schema(1, {"type": "integer", "minimum": True})
        with self.assertRaises(ToolError):
            validate_schema("a", {"type": "string", "pattern": "("})

    def test_bad_unicode_rejected(self):
        bad_values = [
            "\ud800",
            "a\udfffb",
            "\x00",
            "\x01",
            "\x7f",
            "\u0085",
            "\ufdd0",
            "\uffff",
            "\u202e",
            "\u2066",
            {"\ud800": "x"},
            {"ok": "\ud800"},
            ["\x00"],
        ]
        for value in bad_values:
            with self.subTest(value=repr(value)):
                self.assertInvalid(value, {})
        validate_schema("正常文本\n\t^_^ 😀", {"type": "string"})

    def test_depth_and_cycles(self):
        deep = {"v": 1}
        for _ in range(40):
            deep = {"next": deep}
        self.assertInvalid(deep, {"type": "object"})
        cyclic: dict = {}
        cyclic["self"] = cyclic
        self.assertInvalid(cyclic, {"type": "object"})
        nested_schema: dict = {"type": "object"}
        for _ in range(40):
            nested_schema = {"type": "object", "properties": {"x": nested_schema}}
        with self.assertRaises(ToolError) as caught:
            validate_schema({}, nested_schema)
        self.assertEqual(caught.exception.code, "INTERNAL_ERROR")
        schema_cycle: dict = {}
        schema_cycle["items"] = schema_cycle
        with self.assertRaises(ToolError):
            validate_schema([], schema_cycle)


class TestProtocol(unittest.TestCase):
    def build(self, *, backend=None, tools=None, validators=None):
        backend = backend if backend is not None else FakeBackend()
        tools = tools if tools is not None else FAKE_TOOLS
        if validators is None:
            validator = SchemaValidator(tools)
            validators = {name: validator for name in tools}
        server = HermesMcpServer(backend, tools, validators)
        return server, backend, validators

    def send(self, server, message):
        line = json.dumps(message, ensure_ascii=False).encode("utf-8")
        return server.handle_line(line)

    def test_initialize_and_lifecycle(self):
        server, _backend, _validators = self.build()
        response = self.send(
            server,
            rpc(
                "initialize",
                {
                    "protocolVersion": LATEST_PROTOCOL_VERSION,
                    "capabilities": {},
                    "clientInfo": {"name": "test", "version": "1"},
                },
            ),
        )
        result = response["result"]
        self.assertEqual(result["protocolVersion"], LATEST_PROTOCOL_VERSION)
        self.assertIn("tools", result["capabilities"])
        self.assertIsInstance(result["serverInfo"]["name"], str)
        self.assertIsInstance(result["serverInfo"]["version"], str)

        self.assertIsNone(
            self.send(
                server,
                rpc("notifications/initialized", include_id=False),
            )
        )
        ping = self.send(server, rpc("ping", request_id="p1"))
        self.assertEqual(ping, {"jsonrpc": "2.0", "id": "p1", "result": {}})

    def test_initialize_version_negotiation(self):
        server, _backend, _validators = self.build()
        old = self.send(
            server,
            rpc("initialize", {"protocolVersion": "2025-06-18", "capabilities": {}}),
        )
        self.assertEqual(old["result"]["protocolVersion"], "2025-06-18")
        future = self.send(
            server,
            rpc("initialize", {"protocolVersion": "2099-01-01", "capabilities": {}}),
        )
        self.assertEqual(future["result"]["protocolVersion"], LATEST_PROTOCOL_VERSION)
        bad = self.send(
            server,
            rpc("initialize", {"protocolVersion": 123}),
        )
        self.assertEqual(bad["error"]["code"], -32602)

    def test_tools_list(self):
        server, _backend, _validators = self.build()
        response = self.send(server, rpc("tools/list", {}))
        listed = {item["name"]: item for item in response["result"]["tools"]}
        self.assertEqual(set(listed), set(FAKE_TOOLS))
        self.assertEqual(listed["echo"]["description"], "回显工具")
        self.assertEqual(listed["echo"]["inputSchema"], ECHO_SCHEMA)

    def test_invalid_tool_schema_rejected_at_load(self):
        with self.assertRaises(ValueError):
            HermesMcpServer(
                FakeBackend(),
                {"bad": ("坏工具", {"type": "unsupported"})},
                None,
            )

    def test_tools_call_success_without_and_with_image(self):
        backend = FakeBackend(
            lambda name, args: (
                {"echo": args},
                (
                    {"type": "image", "data": "aGVsbG8=", "mimeType": "image/png"}
                    if name == "with_image"
                    else None
                ),
            )
        )
        validator = RecordingValidator()
        server, _backend, _validators = self.build(
            backend=backend,
            validators={name: validator for name in FAKE_TOOLS},
        )
        response = self.send(
            server,
            rpc("tools/call", {"name": "echo", "arguments": {"text": "hi", "count": 2}}),
        )
        payload, result = decode_tool_response(response)
        self.assertFalse(result["isError"])
        self.assertEqual(payload, {"success": True, "data": {"echo": {"text": "hi", "count": 2}}})
        self.assertEqual(len(result["content"]), 1)
        self.assertEqual(validator.calls, [("echo", {"text": "hi", "count": 2})])

        response = self.send(
            server,
            rpc("tools/call", {"name": "with_image", "arguments": {"label": "x"}}),
        )
        payload, result = decode_tool_response(response)
        self.assertFalse(result["isError"])
        self.assertTrue(payload["success"])
        self.assertEqual(len(result["content"]), 2)
        self.assertEqual(
            result["content"][1],
            {"type": "image", "data": "aGVsbG8=", "mimeType": "image/png"},
        )

    def test_schema_rejection_stops_before_backend(self):
        backend = FakeBackend()
        validator = SchemaValidator(FAKE_TOOLS)
        server = HermesMcpServer(
            backend,
            FAKE_TOOLS,
            {name: validator for name in FAKE_TOOLS},
        )
        bad_cases = [
            {"text": "hi", "extra": 1},
            {"text": "hi", "count": True},
            {"text": "hi", "count": 99},
            {"text": ""},
            {"count": 1},
            {"text": 123},
        ]
        for arguments in bad_cases:
            with self.subTest(arguments=arguments):
                response = self.send(
                    server,
                    rpc("tools/call", {"name": "echo", "arguments": arguments}),
                )
                payload, result = decode_tool_response(response)
                self.assertTrue(result["isError"])
                self.assertFalse(payload["success"])
                self.assertEqual(payload["error"]["code"], "INVALID_ARGUMENT")
                self.assertEqual(payload["error"]["effect"], "none")
        self.assertEqual(backend.calls, [])

        # 没有分组校验器时，服务端按已校验/缓存的 schema 兜底拦截。
        fallback_backend = FakeBackend()
        fallback_server = HermesMcpServer(fallback_backend, FAKE_TOOLS, None)
        for arguments in bad_cases:
            response = self.send(
                fallback_server,
                rpc("tools/call", {"name": "echo", "arguments": arguments}),
            )
            payload, result = decode_tool_response(response)
            self.assertTrue(result["isError"])
            self.assertEqual(payload["error"]["code"], "INVALID_ARGUMENT")
        self.assertEqual(fallback_backend.calls, [])

    def test_validator_normalized_dict_is_passed_to_backend(self):
        backend = FakeBackend(lambda name, args: ({"received": args}, None))
        seen: list[tuple[str, dict]] = []

        def validator(name, args):
            seen.append((name, dict(args)))
            if name == "echo":
                return {"text": "normalized"}
            return None

        server = HermesMcpServer(
            backend,
            FAKE_TOOLS,
            {name: validator for name in FAKE_TOOLS},
        )
        response = self.send(
            server,
            rpc("tools/call", {"name": "echo", "arguments": {"text": "orig"}}),
        )
        payload, result = decode_tool_response(response)
        self.assertFalse(result["isError"])
        self.assertEqual(payload["data"]["received"], {"text": "normalized"})
        self.assertEqual(backend.calls, [("echo", {"text": "normalized"})])
        self.assertEqual(seen, [("echo", {"text": "orig"})])

        response = self.send(
            server,
            rpc("tools/call", {"name": "with_image", "arguments": {"label": "orig"}}),
        )
        payload, result = decode_tool_response(response)
        self.assertFalse(result["isError"])
        self.assertEqual(backend.calls[-1], ("with_image", {"label": "orig"}))
        self.assertEqual(payload["data"]["received"], {"label": "orig"})

    def test_unknown_tool_is_tool_error(self):
        server, backend, _validators = self.build()
        response = self.send(
            server,
            rpc("tools/call", {"name": "does_not_exist", "arguments": {}}),
        )
        payload, result = decode_tool_response(response)
        self.assertTrue(result["isError"])
        self.assertFalse(payload["success"])
        self.assertEqual(payload["error"]["code"], "UNKNOWN_TOOL")
        self.assertEqual(payload["error"]["effect"], "none")
        self.assertEqual(backend.calls, [])

    def test_group_validator_tool_error_and_other_error(self):
        backend = FakeBackend()

        def validator(name, args):
            if name == "echo":
                if args["text"] == "trusted":
                    raise ToolError("BAD_TEXT", "文本不允许", "none", {"k": "v"})
                if args["text"] == "false":
                    return False
            if name == "with_image":
                raise RuntimeError("secret-validator-token")
            return None

        server = HermesMcpServer(
            backend,
            FAKE_TOOLS,
            {name: validator for name in FAKE_TOOLS},
        )
        response = self.send(
            server,
            rpc("tools/call", {"name": "echo", "arguments": {"text": "trusted"}}),
        )
        payload, result = decode_tool_response(response)
        self.assertTrue(result["isError"])
        self.assertEqual(
            payload["error"],
            {
                "code": "BAD_TEXT",
                "message": "文本不允许",
                "effect": "none",
                "details": {"k": "v"},
            },
        )
        self.assertEqual(backend.calls, [])

        response = self.send(
            server,
            rpc("tools/call", {"name": "echo", "arguments": {"text": "false"}}),
        )
        payload, result = decode_tool_response(response)
        self.assertTrue(result["isError"])
        self.assertEqual(payload["error"]["code"], "INVALID_ARGUMENT")

        response = self.send(
            server,
            rpc("tools/call", {"name": "with_image", "arguments": {}}),
        )
        payload, result = decode_tool_response(response)
        self.assertTrue(result["isError"])
        self.assertEqual(payload["error"]["code"], "INTERNAL_ERROR")
        self.assertEqual(payload["error"]["effect"], "none")
        self.assertNotIn("secret-validator-token", json.dumps(response, ensure_ascii=False))
        self.assertEqual(backend.calls, [])

    def test_backend_tool_error_passthrough_and_generic_error_sanitized(self):
        backend = FakeBackend(error=ToolError("E_CODE", "受信错误", "applied", {"n": 1}))
        server = HermesMcpServer(
            backend,
            FAKE_TOOLS,
            {name: RecordingValidator() for name in FAKE_TOOLS},
        )
        response = self.send(
            server,
            rpc("tools/call", {"name": "echo", "arguments": {"text": "hi"}}),
        )
        payload, result = decode_tool_response(response)
        self.assertTrue(result["isError"])
        self.assertEqual(
            payload["error"],
            {"code": "E_CODE", "message": "受信错误", "effect": "applied", "details": {"n": 1}},
        )

        backend = FakeBackend(error=RuntimeError("super-secret-password"))
        server = HermesMcpServer(
            backend,
            FAKE_TOOLS,
            {name: RecordingValidator() for name in FAKE_TOOLS},
        )
        response = self.send(
            server,
            rpc("tools/call", {"name": "echo", "arguments": {"text": "hi"}}),
        )
        payload, result = decode_tool_response(response)
        self.assertTrue(result["isError"])
        self.assertEqual(payload["error"]["code"], "INTERNAL_ERROR")
        self.assertEqual(payload["error"]["effect"], "possible")
        dumped = json.dumps(response, ensure_ascii=False)
        self.assertNotIn("super-secret-password", dumped)
        self.assertNotIn("RuntimeError", dumped)

    def test_backend_malformed_result_sanitized(self):
        bad_outcomes = [
            (["not", "dict"], None),
            ({"secret": "BIG_SECRET"}, {"type": "text", "text": "x"}),
            ({"secret": "BIG_SECRET"}, {"type": "image", "data": "", "mimeType": "image/png"}),
            ({"secret": "BIG_SECRET"}, {"type": "image", "data": "x", "mimeType": ""}),
            ({"secret": "BIG_SECRET", "n": float("nan")}, None),
            ({"secret": "BIG_SECRET", "s": "\ud800"}, None),
            "not-a-tuple",
        ]
        for outcome in bad_outcomes:
            with self.subTest(outcome=repr(outcome)):
                backend = FakeBackend(outcome=outcome)
                server = HermesMcpServer(
                    backend,
                    FAKE_TOOLS,
                    {name: RecordingValidator() for name in FAKE_TOOLS},
                )
                response = self.send(
                    server,
                    rpc("tools/call", {"name": "echo", "arguments": {"text": "hi"}}),
                )
                payload, result = decode_tool_response(response)
                self.assertTrue(result["isError"])
                self.assertFalse(payload["success"])
                self.assertEqual(payload["error"]["code"], "INTERNAL_ERROR")
                self.assertEqual(payload["error"]["effect"], "possible")
                dumped = json.dumps(response, ensure_ascii=False)
                self.assertNotIn("BIG_SECRET", dumped)

    def test_protocol_errors(self):
        server, _backend, _validators = self.build()
        cases = [
            (b"{not json", -32700, None),
            (b"\xff\xfe\n", -32700, None),
            (b"\n", None, None),
            (b"[]", -32600, None),
            (json.dumps({"jsonrpc": "2.0", "id": 1}).encode(), -32600, 1),
            (json.dumps({"id": 1, "method": "ping"}).encode(), -32600, 1),
            (
                json.dumps({"jsonrpc": "2.0", "id": True, "method": "ping"}).encode(),
                -32600,
                None,
            ),
            (
                json.dumps({"jsonrpc": "2.0", "id": [], "method": "ping"}).encode(),
                -32600,
                None,
            ),
            (self.send(server, rpc("unknown/method")), -32601, 1),
            (self.send(server, rpc("ping", ["bad"])), -32602, 1),
            (
                self.send(server, rpc("tools/call", {"arguments": {}})),
                -32602,
                1,
            ),
            (
                self.send(server, rpc("tools/call", {"name": "echo", "arguments": []})),
                -32602,
                1,
            ),
            (
                self.send(server, rpc("tools/call", {"name": "echo", "arguments": None})),
                -32602,
                1,
            ),
        ]
        for payload, code, expected_id in cases:
            with self.subTest(payload=payload):
                if isinstance(payload, dict):
                    response = payload
                else:
                    response = server.handle_line(payload)
                if code is None:
                    self.assertIsNone(response)
                else:
                    self.assertEqual(response["error"]["code"], code)
                    self.assertEqual(response["id"], expected_id)
                    self.assertEqual(response["jsonrpc"], "2.0")

        # 客户端响应对象直接忽略。
        self.assertIsNone(
            server.handle_line(
                json.dumps({"jsonrpc": "2.0", "id": 9, "result": {}}).encode()
            )
        )
        # 未知通知不回复。
        self.assertIsNone(
            server.handle_line(
                json.dumps({"jsonrpc": "2.0", "method": "notifications/whatever"}).encode()
            )
        )

    def test_json_nonfinite_and_bad_unicode_args(self):
        server, backend, _validators = self.build()
        for raw in (
            b'{"jsonrpc":"2.0","id":1,"method":"ping","params":{"x":NaN}}\n',
            b'{"jsonrpc":"2.0","id":1,"method":"ping","params":{"x":Infinity}}\n',
            b'{"jsonrpc":"2.0","id":1,"method":"ping","params":{"x":1e999}}\n',
        ):
            response = server.handle_line(raw)
            self.assertEqual(response["error"]["code"], -32700)
            self.assertIsNone(response["id"])

        raw = (
            b'{"jsonrpc":"2.0","id":2,"method":"tools/call",'
            b'"params":{"name":"echo","arguments":{"text":"\\ud800"}}}\n'
        )
        response = server.handle_line(raw)
        payload, result = decode_tool_response(response)
        self.assertTrue(result["isError"])
        self.assertEqual(payload["error"]["code"], "INVALID_ARGUMENT")
        self.assertEqual(backend.calls, [])

    def test_duplicate_json_fields_rejected_without_dispatch(self):
        server, backend, validators = self.build()
        validator = validators["echo"]
        raw_cases = [
            (
                b'{"jsonrpc":"2.0","id":1,"method":"ping","method":"tools/call",'
                b'"params":{"name":"echo","arguments":{"text":"x"}}}'
            ),
            (
                b'{"jsonrpc":"2.0","id":1,"method":"tools/call",'
                b'"params":{"name":"echo","name":"with_image","arguments":{"text":"x"}}}'
            ),
            (
                b'{"jsonrpc":"2.0","id":1,"method":"tools/call",'
                b'"params":{"name":"echo","arguments":{"text":"x","text":"y"}}}'
            ),
            (
                b'{"jsonrpc":"2.0","id":1,"method":"tools/call",'
                b'"params":{"name":"echo","arguments":{"nested":{"a":1,"a":2}}}}'
            ),
        ]
        for raw in raw_cases:
            with self.subTest(raw=raw):
                response = server.handle_line(raw)
                self.assertEqual(response["error"]["code"], -32700)
                self.assertIsNone(response["id"])
        self.assertEqual(backend.calls, [])
        self.assertEqual(validator.calls, [])
        # 之后的合法消息仍可处理。
        self.assertEqual(
            server.handle_line(b'{"jsonrpc":"2.0","id":9,"method":"ping"}')["result"], {}
        )

    def test_invalid_id_never_dispatches(self):
        server, backend, validators = self.build()
        validator = validators["echo"]
        invalid_messages = [
            {"jsonrpc": "2.0", "id": None, "method": "tools/call",
             "params": {"name": "echo", "arguments": {"text": "x"}}},
            {"jsonrpc": "2.0", "id": 1.0, "method": "tools/call",
             "params": {"name": "echo", "arguments": {"text": "x"}}},
            {"jsonrpc": "2.0", "id": 1.5, "method": "ping"},
            {"jsonrpc": "2.0", "id": True, "method": "tools/call",
             "params": {"name": "echo", "arguments": {"text": "x"}}},
            {"jsonrpc": "2.0", "id": [], "method": "ping"},
            {"jsonrpc": "2.0", "id": {}, "method": "ping"},
        ]
        for message in invalid_messages:
            with self.subTest(message=message):
                response = server.handle_line(json.dumps(message).encode())
                self.assertEqual(response["error"]["code"], -32600)
                self.assertIsNone(response["id"])
        self.assertEqual(backend.calls, [])
        self.assertEqual(validator.calls, [])
        # 合法整数和字符串 id 仍然可用。
        self.assertEqual(
            server.handle_line(
                json.dumps(rpc("ping", request_id=2)).encode()
            )["id"],
            2,
        )
        self.assertEqual(
            server.handle_line(
                json.dumps(rpc("ping", request_id="abc")).encode()
            )["id"],
            "abc",
        )

    def test_deep_nesting_line_recovers(self):
        validator = SchemaValidator(FAKE_TOOLS)
        server = HermesMcpServer(
            FakeBackend(),
            FAKE_TOOLS,
            {name: validator for name in FAKE_TOOLS},
        )
        depth = 120
        deep_value = "[" * depth + "0" + "]" * depth
        line = (
            '{"jsonrpc":"2.0","id":1,"method":"tools/call",'
            '"params":{"name":"echo","arguments":{"text":'
            + deep_value
            + "}}}"
        ).encode()
        response = server.handle_line(line)
        self.assertIsNotNone(response)
        assert response is not None
        self.assertIn("result", response)
        payload, result = decode_tool_response(response)
        self.assertTrue(result["isError"])
        self.assertEqual(payload["error"]["code"], "INVALID_ARGUMENT")
        ping_response = server.handle_line(b'{"jsonrpc":"2.0","id":2,"method":"ping"}')
        self.assertIsNotNone(ping_response)
        assert ping_response is not None
        self.assertEqual(ping_response["result"], {})


class TestServe(unittest.TestCase):
    def build_server(self):
        backend = FakeBackend(
            lambda name, args: ({"name": name, "args": args}, None)
        )
        validator = SchemaValidator(FAKE_TOOLS)
        return HermesMcpServer(
            backend,
            FAKE_TOOLS,
            {name: validator for name in FAKE_TOOLS},
        )

    def test_stdio_line_loop_recovery_and_no_extra_stdout(self):
        server = self.build_server()
        messages = [
            json.dumps(
                rpc(
                    "initialize",
                    {
                        "protocolVersion": LATEST_PROTOCOL_VERSION,
                        "capabilities": {},
                        "clientInfo": {"name": "t", "version": "1"},
                    },
                )
            ).encode(),
            json.dumps(rpc("notifications/initialized", include_id=False)).encode(),
            b"",
            b"{broken",
            b"\xff\xfe",
            json.dumps(rpc("ping", request_id=2)).encode(),
            json.dumps(
                rpc("tools/call", {"name": "echo", "arguments": {"text": "ok"}}, request_id=3)
            ).encode(),
            json.dumps(rpc("ping", request_id=4)).encode(),
        ]
        # 最后一条故意不带换行，验证 EOF 前最后一行仍会被处理。
        wire = b"\n".join(messages)
        output = io.BytesIO()
        serve(server, io.BytesIO(wire), output)
        lines = output.getvalue().decode("utf-8").splitlines()
        self.assertEqual(len(lines), 6)
        parsed = [json.loads(line) for line in lines]
        for response in parsed:
            self.assertEqual(response["jsonrpc"], "2.0")
            self.assertIn(("result" in response) ^ ("error" in response), (True,))
        self.assertEqual(parsed[0]["id"], 1)
        self.assertEqual(parsed[1]["error"]["code"], -32700)
        self.assertIsNone(parsed[1]["id"])
        self.assertEqual(parsed[2]["error"]["code"], -32700)
        self.assertIsNone(parsed[2]["id"])
        # 按 id 映射检查，避免依赖错误行与正常响应的排列细节。
        by_id = {item.get("id"): item for item in parsed if item.get("id") is not None}
        self.assertEqual(by_id[2]["result"], {})
        self.assertEqual(by_id[3]["result"]["isError"], False)
        self.assertEqual(by_id[4]["result"], {})
        self.assertEqual(
            json.loads(by_id[3]["result"]["content"][0]["text"]),
            {"success": True, "data": {"name": "echo", "args": {"text": "ok"}}},
        )

    def test_bounded_line_overlong_recovery(self):
        server = self.build_server()
        limit = 64
        long_line = json.dumps(
            rpc("ping", {"padding": "x" * 200}, request_id=1)
        ).encode()
        # 构造一条 payload 恰好为 limit+1 字节的行，使换行落在首个读取块内。
        prefix = b'{"jsonrpc":"2.0","id":2,"method":"ping","params":{"p":"'
        suffix = b'"}}'
        padding_len = limit + 1 - len(prefix) - len(suffix)
        exact_newline_line = prefix + b"y" * padding_len + suffix
        self.assertEqual(len(exact_newline_line), limit + 1)
        ping = json.dumps(rpc("ping", request_id=3)).encode()
        self.assertLessEqual(len(ping), limit)
        wire = long_line + b"\n" + exact_newline_line + b"\n" + ping + b"\n"
        output = io.BytesIO()
        serve(server, io.BytesIO(wire), output, max_line_bytes=limit)
        lines = [json.loads(line) for line in output.getvalue().decode().splitlines()]
        self.assertEqual(len(lines), 3)
        self.assertEqual(lines[0]["error"]["code"], -32700)
        self.assertIsNone(lines[0]["id"])
        self.assertEqual(lines[1]["error"]["code"], -32700)
        self.assertIsNone(lines[1]["id"])
        self.assertEqual(lines[2]["id"], 3)
        self.assertEqual(lines[2]["result"], {})

    def test_broken_pipe_exits_cleanly(self):
        class BrokenWriter(io.BytesIO):
            def write(self, _data):
                raise BrokenPipeError()

        server = self.build_server()
        wire = json.dumps(rpc("ping")).encode() + b"\n"
        serve(server, io.BytesIO(wire), BrokenWriter())

    def test_eof_closes_backend_once(self):
        class ClosingBackend(FakeBackend):
            def __init__(self):
                super().__init__(outcome=({"ok": True}, None))
                self.closed = 0

            def close(self):
                self.closed += 1

        backend = ClosingBackend()
        server = HermesMcpServer(
            backend,
            FAKE_TOOLS,
            {name: SchemaValidator(FAKE_TOOLS) for name in FAKE_TOOLS},
        )
        output = io.BytesIO()
        serve(server, io.BytesIO(b""), output)
        self.assertEqual(backend.closed, 1)
        self.assertEqual(output.getvalue(), b"")

    def test_large_base64_output_not_scanned_as_text(self):
        # 1 MiB 合法 base64，验证图片与大段数据均能快速返回。
        encoded = base64.b64encode(b"A" * (768 * 1024)).decode("ascii")
        image = {"type": "image", "data": encoded, "mimeType": "image/png"}
        backend = FakeBackend(outcome=({"ok": True}, image))
        validator = SchemaValidator(FAKE_TOOLS)
        server = HermesMcpServer(
            backend,
            FAKE_TOOLS,
            {name: validator for name in FAKE_TOOLS},
        )
        start = time.perf_counter()
        response = server.handle_line(
            json.dumps(
                rpc("tools/call", {"name": "with_image", "arguments": {}})
            ).encode()
        )
        elapsed = time.perf_counter() - start
        self.assertIsNotNone(response)
        assert response is not None
        result = response["result"]
        self.assertFalse(result["isError"])
        self.assertEqual(len(result["content"]), 2)
        self.assertEqual(result["content"][1]["data"], encoded)
        self.assertLess(elapsed, 2.0)

        # 大段 base64 放在普通 data 字段中也应直接序列化而非逐字符检查。
        backend = FakeBackend(outcome=({"blob": encoded}, None))
        server = HermesMcpServer(
            backend,
            FAKE_TOOLS,
            {name: SchemaValidator(FAKE_TOOLS) for name in FAKE_TOOLS},
        )
        start = time.perf_counter()
        response = server.handle_line(
            json.dumps(
                rpc("tools/call", {"name": "with_image", "arguments": {}})
            ).encode()
        )
        elapsed = time.perf_counter() - start
        payload, result = decode_tool_response(response)
        self.assertFalse(result["isError"])
        self.assertEqual(payload["data"]["blob"], encoded)
        self.assertLess(elapsed, 2.0)

    def test_fuzz_lines_keep_server_alive(self):
        server = self.build_server()
        rng = random.Random(20261215)
        lines: list[bytes] = [
            b"null\n",
            b"true\n",
            b"123\n",
            b'"text"\n',
            b"{}\n",
            b"[]\n",
            b'{"jsonrpc":"2.0","id":1,"method":123}\n',
            b'{"jsonrpc":"2.0","id":1,"method":"tools/call","params":null}\n',
            b'{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"echo","arguments":{"text":"\\ud800"}}}\n',
            b'{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"echo","arguments":{"text":"x","count":true}}}\n',
            b'{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"echo","arguments":{"text":"x","extra":1}}}\n',
            b'{"jsonrpc":"2.0","id":1,"method":"ping","params":{"x":NaN}}\n',
            b"\xff\x00\xfe\n",
            b"{" + b"[" * 200 + b"0" + b"]" * 200 + b"}\n",
            b"not json at all\r\n",
        ]
        primitives = [None, True, False, 0, 1, -1, 1.5, "", "x", [], {}, [1, 2], {"a": 1}]
        for i in range(120):
            kind = rng.randrange(6)
            if kind == 0:
                raw = bytes(rng.randrange(256) for _ in range(rng.randrange(0, 64)))
                lines.append(raw + b"\n")
            elif kind == 1:
                obj = {
                    "jsonrpc": rng.choice(["2.0", "1.0", None]),
                    "id": rng.choice([None, 1, "a", True, [], {}, 1.5]),
                    "method": rng.choice(
                        ["ping", "tools/list", "tools/call", "initialize", 123, None]
                    ),
                    "params": rng.choice(
                        [None, [], {}, {"name": "echo", "arguments": rng.choice(primitives)}, {"protocolVersion": 1}]
                    ),
                }
                lines.append(json.dumps(obj, ensure_ascii=False).encode() + b"\n")
            else:
                message = rpc(
                    rng.choice(["ping", "tools/list", "tools/call", "nope"]),
                    rng.choice(
                        [
                            {},
                            {"name": "echo", "arguments": {"text": rng.choice(["ok", "", 1, None]), "count": rng.choice([1, True, 99])}},
                            {"name": rng.choice(["echo", "missing", 1]), "arguments": rng.choice([{}, {"text": "x"}, []])},
                        ]
                    ),
                    request_id=i,
                )
                lines.append(json.dumps(message, ensure_ascii=False).encode() + b"\n")
        lines.append(json.dumps(rpc("ping", request_id="final")).encode() + b"\n")
        output = io.BytesIO()
        serve(server, io.BytesIO(b"".join(lines)), output)
        responses = []
        for raw_line in output.getvalue().splitlines():
            response = json.loads(raw_line.decode("utf-8"))
            responses.append(response)
            self.assertEqual(response.get("jsonrpc"), "2.0")
            if "error" in response:
                self.assertIsInstance(response["error"]["code"], int)
                self.assertIsInstance(response["error"]["message"], str)
            if "result" in response and isinstance(response["result"], dict):
                result = response["result"]
                if "content" in result:
                    payload = json.loads(result["content"][0]["text"])
                    self.assertEqual(result["isError"], not payload["success"])
                    if payload["success"]:
                        self.assertIn("data", payload)
                    else:
                        error = payload["error"]
                        self.assertTrue(all(key in error for key in ("code", "message", "effect")))
        final = [item for item in responses if item.get("id") == "final"]
        self.assertEqual(len(final), 1)
        self.assertEqual(final[0]["result"], {})


class TestEntryAndLazyImports(unittest.TestCase):
    def test_import_does_not_load_backend_or_groups(self):
        script = (
            "import sys\n"
            "import hermes_mcp\n"
            "import hermes_mcp.server\n"
            "import hermes_mcp.__main__\n"
            "for name in ('backend','synthetic','phone','personal','media'):\n"
            "    assert 'hermes_mcp.' + name not in sys.modules, name\n"
            "print('ok')\n"
        )
        result = subprocess.run(
            [sys.executable, "-c", script],
            cwd=str(TOOLS_DIR),
            capture_output=True,
            text=True,
            timeout=15,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), "ok")

    def _sitecustomize(self) -> str:
        return """
import os, sys, types
tools_dir = os.environ.get("HERMES_TEST_TOOLS_DIR")
if tools_dir and tools_dir not in sys.path:
    sys.path.insert(0, tools_dir)
import hermes_mcp

def _install(name, **attrs):
    module = types.ModuleType("hermes_mcp." + name)
    for key, value in attrs.items():
        setattr(module, key, value)
    sys.modules["hermes_mcp." + name] = module
    setattr(hermes_mcp, name, module)

class FakeBackend:
    def call(self, name, args):
        return {"backend": "prod", "name": name, "args": args}, None

class FakeSynthetic:
    def call(self, name, args):
        return {"backend": "synthetic", "name": name, "args": args}, None

def validate(name, args):
    return None

schema = {
    "type": "object",
    "properties": {"text": {"type": "string"}},
    "required": ["text"],
    "additionalProperties": False,
}
tools = {"echo": ("回显测试", schema)}
_install("phone", TOOLS=tools, validate=validate)
_install("personal", TOOLS={}, validate=validate)
_install("media", TOOLS={}, validate=validate)
_install("backend", Backend=FakeBackend)
_install("synthetic", Synthetic=FakeSynthetic)
"""

    def _run_module(self, args: list[str], stdin_text: str) -> subprocess.CompletedProcess:
        with tempfile.TemporaryDirectory() as tempdir:
            Path(tempdir, "sitecustomize.py").write_text(
                self._sitecustomize(), encoding="utf-8"
            )
            env = os.environ.copy()
            old_pythonpath = env.get("PYTHONPATH", "")
            pieces = [tempdir, str(TOOLS_DIR)]
            if old_pythonpath:
                pieces.append(old_pythonpath)
            env["PYTHONPATH"] = os.pathsep.join(pieces)
            env["HERMES_TEST_TOOLS_DIR"] = str(TOOLS_DIR)
            return subprocess.run(
                [sys.executable, "-m", "hermes_mcp", *args],
                cwd=str(TOOLS_DIR),
                env=env,
                input=stdin_text.encode("utf-8"),
                capture_output=True,
                timeout=15,
            )

    def test_python_m_entry_synthetic_and_production(self):
        messages = [
            rpc(
                "initialize",
                {
                    "protocolVersion": LATEST_PROTOCOL_VERSION,
                    "capabilities": {},
                    "clientInfo": {"name": "cli", "version": "1"},
                },
                request_id=1,
            ),
            rpc("notifications/initialized", include_id=False),
            rpc("tools/list", request_id=2),
            rpc(
                "tools/call",
                {"name": "echo", "arguments": {"text": "hi"}},
                request_id=3,
            ),
        ]
        stdin_text = "\n".join(json.dumps(item, ensure_ascii=False) for item in messages) + "\n"
        for args, expected_backend in ((["--synthetic"], "synthetic"), ([], "prod")):
            with self.subTest(args=args):
                result = self._run_module(args, stdin_text)
                self.assertEqual(result.returncode, 0, result.stderr.decode())
                lines = result.stdout.decode("utf-8").splitlines()
                self.assertEqual(len(lines), 3)
                responses = [json.loads(line) for line in lines]
                self.assertEqual(responses[0]["id"], 1)
                self.assertEqual(responses[1]["id"], 2)
                self.assertEqual(
                    [tool["name"] for tool in responses[1]["result"]["tools"]],
                    ["echo"],
                )
                payload, tool_result = decode_tool_response(responses[2])
                self.assertFalse(tool_result["isError"])
                self.assertEqual(payload["data"]["backend"], expected_backend)
                self.assertEqual(payload["data"]["args"], {"text": "hi"})


if __name__ == "__main__":
    unittest.main()
