"""固定种子的 stdio MCP 畸形输入与工具参数 fuzz。

次数固定：畸形帧 40 例、畸形 tools/call 协议参数 20 例、非法工具参数 160 例。
每一例都断言被拒绝，并通过后续 ping 确认进程存活。
"""

from __future__ import annotations

import json
import random
import unittest
from typing import Any

from tests.test_acceptance import McpProcess

SEED = 20261215
MALFORMED_FRAME_COUNT = 40
MALFORMED_CALL_COUNT = 20
INVALID_ARGS_COUNT = 160


def _malformed_frames() -> list[str]:
    frames: list[str] = [
        "{", "}", "[1,2,3", '{"jsonrpc":"2.0","id":1', '{"jsonrpc":"2.0","id":1,}',
        "not json", "'single'", '{"jsonrpc":"2.0","id":1,"method":}', "NaN",
        '{"jsonrpc":"2.0","id":1,"method":"ping","params":NaN}',
        "[]", "[1,2]", '"hello"', "123", "false", "null", "3.14",
        "{}", '{"id":1}', '{"jsonrpc":"1.0","id":2,"method":"ping"}',
        '{"jsonrpc":"2.0","id":3,"method":123}', '{"jsonrpc":"2.0","id":4,"method":""}',
        '{"jsonrpc":"2.0","id":true,"method":"ping"}',
        '{"jsonrpc":"2.0","id":["x"],"method":"ping"}',
        '{"jsonrpc":"2.0","id":{"x":1},"method":"ping"}',
        '{"jsonrpc":"2.0","id":1.5,"method":"ping"}',
        '{"jsonrpc":"2.0","method":""}', '{"jsonrpc":"2.0","id":5,"method":"no/such"}',
        '{"jsonrpc":"2.0","id":6,"method":"tools/list","params":[]}',
        '{"jsonrpc":"2.0","id":7,"method":"tools/call","params":[]}',
        '{"jsonrpc":"2.0","id":8,"method":"tools/call","params":"x"}',
        '{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{}}',
        '{"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":""}}',
        '{"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":123}}',
        '{"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"apps","arguments":[]}}',
        '{"jsonrpc":"2.0","id":13,"method":"tools/call","params":{"name":"apps","arguments":"x"}}',
        '{"jsonrpc":"2.0","id":14,"method":"tools/call","params":{"name":"apps","arguments":123}}',
        '{"jsonrpc":"2.0","id":15,"method":"tools/call","params":{"name":"apps","arguments":true}}',
        '{"jsonrpc":"2.0","id":16,"method":"tools/call","params":{"name":"apps","arguments":null}}',
        '{"jsonrpc":"2.0","id":17,"method":"initialize","params":{"protocolVersion":42}}',
    ]
    assert len(frames) == MALFORMED_FRAME_COUNT
    return frames


def _is_rejected(response: dict[str, Any]) -> bool:
    if isinstance(response.get("error"), dict):
        return True
    result = response.get("result")
    if not isinstance(result, dict) or result.get("isError") is not True:
        return False
    content = result.get("content")
    if not isinstance(content, list) or not content or not isinstance(content[0], dict):
        return False
    text = content[0].get("text")
    if not isinstance(text, str):
        return False
    try:
        payload: Any = json.loads(text)
    except ValueError:
        return False
    return isinstance(payload, dict) and payload.get("success") is False


class FuzzTests(unittest.TestCase):
    def spawn(self) -> McpProcess:
        client = McpProcess()
        self.addCleanup(client.close)
        client.initialize()
        return client

    def test_fuzz_malformed_frames(self) -> None:
        client = self.spawn()
        frames = _malformed_frames()
        self.assertEqual(len(frames), MALFORMED_FRAME_COUNT)
        for frame in frames:
            client.send_raw(frame + "\n")
            response = client.read_json()
            error = response.get("error")
            self.assertIsInstance(error, dict, f"畸形帧未被拒绝：{frame!r} -> {response}")
            assert isinstance(error, dict)
            self.assertIsInstance(error.get("code"), int)
            self.assertLess(int(error["code"]), 0)
            client.ping()
        self.assertEqual(MALFORMED_FRAME_COUNT, 40)
        data, _ = client.ok("apps")
        self.assertEqual(data["total"], 13)

    def test_fuzz_malformed_tool_call_params(self) -> None:
        client = self.spawn()
        cases: list[dict[str, Any]] = [
            {"jsonrpc": "2.0", "id": 0, "method": "tools/call"},
            {"jsonrpc": "2.0", "id": 0, "method": "tools/call", "params": None},
            {"jsonrpc": "2.0", "id": 0, "method": "tools/call", "params": []},
            {"jsonrpc": "2.0", "id": 0, "method": "tools/call", "params": "bad"},
            {"jsonrpc": "2.0", "id": 0, "method": "tools/call", "params": 42},
            {"jsonrpc": "2.0", "id": 0, "method": "tools/call", "params": {}},
            {"jsonrpc": "2.0", "id": 0, "method": "tools/call", "params": {"name": None}},
            {"jsonrpc": "2.0", "id": 0, "method": "tools/call", "params": {"name": 123}},
            {"jsonrpc": "2.0", "id": 0, "method": "tools/call", "params": {"name": ""}},
            {"jsonrpc": "2.0", "id": 0, "method": "tools/call", "params": {"name": "apps", "arguments": []}},
            {"jsonrpc": "2.0", "id": 0, "method": "tools/call", "params": {"name": "apps", "arguments": "x"}},
            {"jsonrpc": "2.0", "id": 0, "method": "tools/call", "params": {"name": "apps", "arguments": 7}},
            {"jsonrpc": "2.0", "id": 0, "method": "tools/call", "params": {"name": "apps", "arguments": None}},
            {"jsonrpc": "2.0", "id": 0, "method": "tools/call", "params": {"name": "apps", "arguments": True}},
            {"jsonrpc": "2.0", "id": 0, "method": "tools/call", "params": {"name": "unknown_a", "arguments": {}}},
            {"jsonrpc": "2.0", "id": 0, "method": "tools/call", "params": {"name": "unknown_b", "arguments": {"x": 1}}},
            {"jsonrpc": "2.0", "id": 0, "method": "tools/call", "params": {"name": "unknown_c", "arguments": []}},
            {"jsonrpc": "2.0", "id": 0, "method": "tools/call", "params": {"name": "unknown_d", "arguments": "x"}},
            {"jsonrpc": "2.0", "id": 0, "method": "tools/call", "params": {"name": "unknown_e"}},
            {"jsonrpc": "2.0", "id": 0, "method": "tools/call", "params": {"name": "task", "arguments": {"goal": "x"}}},
        ]
        self.assertEqual(len(cases), MALFORMED_CALL_COUNT)
        for index, template in enumerate(cases):
            request_id = index + 1000
            message = {**template, "id": request_id}
            client.send_json(message)
            response = client.read_json()
            self.assertEqual(response.get("id"), request_id)
            self.assertTrue(_is_rejected(response), f"畸形 tools/call 未被拒绝（{index}）：{response}")
            client.ping()

    def test_fuzz_tool_arguments(self) -> None:
        client = self.spawn()
        response = client.request("tools/list", {})
        result = response.get("result")
        self.assertIsInstance(result, dict)
        assert isinstance(result, dict)
        tools = result.get("tools")
        self.assertIsInstance(tools, list)
        assert isinstance(tools, list)
        schemas: dict[str, dict[str, Any]] = {}
        for tool in tools:
            if isinstance(tool, dict) and isinstance(tool.get("name"), str) and isinstance(tool.get("inputSchema"), dict):
                schemas[tool["name"]] = tool["inputSchema"]
        names = sorted(schemas)
        self.assertEqual(len(names), 27)
        rng = random.Random(SEED)
        handled = 0
        for index in range(INVALID_ARGS_COUNT):
            name = names[index % len(names)]
            schema = schemas[name]
            properties: dict[str, Any] = schema.get("properties", {}) if isinstance(schema.get("properties"), dict) else {}
            required: list[Any] = schema.get("required", []) if isinstance(schema.get("required"), list) else []
            strategy = index % 3
            arguments: dict[str, Any]
            if strategy == 0:
                arguments = {"__fuzz_unknown_field__": {str(index): True}}
            elif strategy == 1 and properties:
                prop_name = rng.choice(sorted(properties))
                prop_schema = properties[prop_name] if isinstance(properties[prop_name], dict) else {}
                expected = prop_schema.get("type")
                if isinstance(expected, list):
                    expected = expected[0] if expected else "string"
                wrong: dict[str, Any] = {
                    "string": 98765, "integer": "not-an-integer", "number": [1, 2],
                    "boolean": "yes", "array": {"not": "array"}, "object": ["not", "object"],
                    "null": {"not": "null"},
                }
                arguments = {prop_name: wrong.get(str(expected), {})}
            else:
                arguments = {}
                if properties:
                    prop_name = rng.choice(sorted(properties))
                    prop_schema = properties[prop_name] if isinstance(properties[prop_name], dict) else {}
                    if "enum" in prop_schema:
                        arguments = {prop_name: "__fuzz_invalid_enum__"}
                    elif isinstance(prop_schema.get("minimum"), (int, float)):
                        arguments = {prop_name: prop_schema["minimum"] - 1}
                    elif isinstance(prop_schema.get("maximum"), (int, float)):
                        arguments = {prop_name: prop_schema["maximum"] + 1}
                    elif isinstance(prop_schema.get("minLength"), int) and prop_schema["minLength"] > 0:
                        arguments = {prop_name: ""}
                    elif "pattern" in prop_schema:
                        arguments = {prop_name: "!!!invalid!!!"}
                if not arguments:
                    arguments = {"__fuzz_unknown_field__": index} if not required else {}
            response = client.request("tools/call", {"name": name, "arguments": arguments})
            if "error" in response:
                handled += 1
                client.ping()
                continue
            self.assertTrue(_is_rejected(response), f"非法参数未被拒绝：{name} {arguments}")
            result = response.get("result")
            assert isinstance(result, dict)
            content = result.get("content")
            assert isinstance(content, list) and content
            first = content[0]
            assert isinstance(first, dict)
            text = first.get("text")
            assert isinstance(text, str)
            payload: Any = json.loads(text)
            assert isinstance(payload, dict)
            error = payload.get("error")
            assert isinstance(error, dict)
            code = error.get("code")
            self.assertIsInstance(code, str)
            assert isinstance(code, str)
            self.assertTrue(code.isupper(), f"错误码应为大写：{error}")
            self.assertIsInstance(error.get("message"), str)
            self.assertIn(error.get("effect"), ("none", "possible", "applied"))
            handled += 1
            client.ping()
        self.assertEqual(handled, INVALID_ARGS_COUNT)
        self.assertEqual(INVALID_ARGS_COUNT, 160)


if __name__ == "__main__":
    unittest.main()
