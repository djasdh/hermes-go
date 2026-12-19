"""models / permissions / index 远端黑盒测试（Gateway + Node Bridge + 官方 execute_code）。"""

from __future__ import annotations

import importlib
import json
import os
import sys
import time
import unittest
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[2]
TOOLING = ROOT / "tooling"
TOOLS_DIR = ROOT / "tools"
for entry in (str(ROOT), str(TOOLING), str(TOOLS_DIR)):
    if entry not in sys.path:
        sys.path.insert(0, entry)

from phone_chains.groups_cases import NEW_GROUP_CASES  # noqa: E402
from phone_chains.groups_fixture import MODEL_IDS, GroupsFixture  # noqa: E402

NEW_TOOL_NAMES = {
    "phone_models",
    "phone_permissions",
    "phone_index",
}
GROUPS_CALL_PREFIX = "GROUPS_CALL "


def _hermes_source() -> Path:
    candidates = [
        os.environ.get("HERMES_OFFLINE_SOURCE"),
        str(ROOT / "runtime" / "out" / "arm64-v8a" / "rootfs" / "opt" / "hermes-go" / "hermes-agent"),
    ]
    for candidate in candidates:
        if candidate:
            path = Path(candidate).expanduser()
            if (path / "hermes").is_file():
                return path.resolve()
    raise AssertionError("缺少 Hermes 1.0.4 源码目录（设置 HERMES_OFFLINE_SOURCE）")


def _python_path() -> Path:
    candidates = [
        os.environ.get("HERMES_OFFLINE_PYTHON"),
        sys.executable,
    ]
    for candidate in candidates:
        if candidate:
            path = Path(candidate).expanduser()
            if path.is_file() and os.access(path, os.X_OK):
                return Path(os.path.abspath(os.fspath(path)))
    raise AssertionError("缺少可运行 Hermes 的 Python 解释器（设置 HERMES_OFFLINE_PYTHON）")


def _bridge_entry() -> Path:
    candidates = [
        os.environ.get("HERMES_BRIDGE_ENTRY"),
        str(ROOT / "bridge" / "dist" / "bridge.cjs"),
    ]
    for candidate in candidates:
        if candidate:
            path = Path(candidate).expanduser().resolve()
            if path.is_file():
                return path
    raise AssertionError(
        "缺少 Bridge 产物（设置 HERMES_BRIDGE_ENTRY 或执行 npm run build --prefix bridge）"
    )


def _make_provider(base: type) -> type:
    """在官方 SyntheticProvider 基础上支持新分组普通工具调用与 execute_code 链。"""

    class GroupsProvider(base):  # type: ignore[misc, valid-type]
        def do_POST(self) -> None:  # noqa: N802
            length = int(self.headers.get("Content-Length") or "0")
            request = json.loads(self.rfile.read(length).decode("utf-8"))
            raw_tools = request.get("tools") or []
            tools = [
                item.get("function", {}).get("name")
                for item in raw_tools
                if isinstance(item, dict)
            ]
            messages = request.get("messages") or []
            last_user = ""
            last_user_index = -1
            for index in range(len(messages) - 1, -1, -1):
                message = messages[index]
                if (
                    isinstance(message, dict)
                    and message.get("role") == "user"
                    and isinstance(message.get("content"), str)
                ):
                    last_user = message["content"]
                    last_user_index = index
                    break
            has_tool_result = any(
                isinstance(message, dict) and message.get("role") == "tool"
                for message in messages[last_user_index + 1:]
            )
            chain = getattr(self.server, "chain_state", None)
            chain_code = chain.get() if hasattr(chain, "get") else None
            answer: dict[str, Any]
            if has_tool_result:
                answer = {"role": "assistant", "content": "手机工具脚本已执行。"}
            elif isinstance(last_user, str) and last_user.startswith(GROUPS_CALL_PREFIX):
                parts = last_user[len(GROUPS_CALL_PREFIX):].split(" ", 1)
                name = parts[0]
                raw_args = parts[1] if len(parts) > 1 else "{}"
                args = json.loads(raw_args)
                direct = name in tools
                bridged = "tool_call" in tools and name in json.dumps(raw_tools, ensure_ascii=False)
                if direct or bridged:
                    answer = {
                        "role": "assistant",
                        "tool_calls": [{
                            "id": "call_groups_tool",
                            "type": "function",
                            "function": {
                                "name": name if direct else "tool_call",
                                "arguments": json.dumps(args, ensure_ascii=False)
                                if direct else json.dumps({
                                    "calls": [{"name": name, "arguments": args}],
                                }, ensure_ascii=False),
                            },
                        }],
                    }
                else:
                    answer = {"role": "assistant", "content": "未调用手机工具。"}
            elif (
                isinstance(last_user, str)
                and last_user.startswith("PHONE_CHAINS: ")
                and chain_code is not None
            ):
                from remote_blackbox_offline import _execute_code_tool_call

                answer = _execute_code_tool_call(
                    request, chain_code, "call_execute_code_chain"
                ) or {"role": "assistant", "content": "execute_code 不可用。"}
            else:
                answer = {"role": "assistant", "content": "未调用手机工具。"}

            finish = "tool_calls" if answer.get("tool_calls") else "stop"
            base_payload = {
                "id": "chatcmpl-groups-chain",
                "model": "synthetic",
                "created": int(time.time()),
            }
            if not request.get("stream"):
                body = json.dumps({
                    **base_payload,
                    "object": "chat.completion",
                    "choices": [{
                        "index": 0,
                        "message": answer,
                        "finish_reason": finish,
                    }],
                }, ensure_ascii=False)
                self._reply(body)
                return
            tool_calls = answer.get("tool_calls")
            if isinstance(tool_calls, list):
                for call in tool_calls:
                    call["index"] = 0
            frames = []
            for delta, reason in ((answer, None), ({}, finish)):
                chunk = {
                    **base_payload,
                    "object": "chat.completion.chunk",
                    "choices": [{"index": 0, "delta": delta, "finish_reason": reason}],
                }
                frames.append("data: " + json.dumps(chunk, ensure_ascii=False) + "\n\n")
            self._reply("".join(frames) + "data: [DONE]\n\n", mime="text/event-stream")

    return GroupsProvider


def _receipt(raw: Any) -> dict[str, Any]:
    if isinstance(raw, dict):
        return raw
    if isinstance(raw, str):
        try:
            payload = json.loads(raw)
        except json.JSONDecodeError as error:
            raise AssertionError(f"远端工具回执不是 JSON：{raw!r}") from error
        if isinstance(payload, dict):
            return payload
    raise AssertionError(f"远端工具回执格式异常：{type(raw).__name__}")


class RemoteNewGroupChainsTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        rbo = importlib.import_module("remote_blackbox_offline")
        base = rbo.SyntheticProvider
        provider_cls = _make_provider(base)
        original = rbo.SyntheticProvider
        rbo.SyntheticProvider = provider_cls
        try:
            cls.session = rbo.ChainGatewaySession(
                python=_python_path(),
                hermes_source=_hermes_source(),
                bridge_entry=_bridge_entry(),
                timeout=60.0,
            )
            cls.session.__enter__()
        finally:
            rbo.SyntheticProvider = original

    @classmethod
    def tearDownClass(cls) -> None:
        cls.session.close()

    def setUp(self) -> None:
        self.fixture = GroupsFixture()
        self.session.set_backend(self.fixture)

    def _desktop(self, method: str, params: dict[str, Any] | None = None) -> Any:
        return self.session._desktop_request(method, params or {})

    def _phone_toolset(self, session_id: str) -> dict[str, Any]:
        result = self._desktop("tools.list", {"session_id": session_id})
        rows = result.get("toolsets") if isinstance(result, dict) else None
        self.assertIsInstance(rows, list, result)
        row = next(
            (item for item in rows if isinstance(item, dict) and item.get("name") == "phone"),
            None,
        )
        self.assertIsNotNone(row, f"远端工具目录缺少 phone 工具集：{result}")
        assert row is not None
        return row

    def _shown_phone_names(self, session_id: str) -> set[str]:
        shown = self._desktop("tools.show", {"session_id": session_id})
        self.assertIsInstance(shown, dict, shown)
        section = next(
            (
                item for item in shown.get("sections") or []
                if isinstance(item, dict) and item.get("name") == "phone"
            ),
            None,
        )
        self.assertIsNotNone(section, f"tools.show 缺少 phone 分组：{shown}")
        assert section is not None
        return {
            item.get("name")
            for item in section.get("tools") or []
            if isinstance(item, dict)
        }

    def _wait_tool_result(self, session_id: str, tool_name: str, prompt: str) -> Any:
        result = self.session._wait_for_tool_result(session_id, tool_name, prompt)
        self.session._wait_idle(session_id, timeout=5.0)
        return result

    def _close_session(self, session_id: str) -> None:
        try:
            self.session._close_session(session_id)
        except Exception:
            pass

    def _run_code_in_session(self, session_id: str, code: str, label: str) -> dict[str, Any]:
        self.session._chain_state.set(code)
        try:
            raw = self._wait_tool_result(
                session_id,
                "execute_code",
                f"PHONE_CHAINS: case={label} 请只调用 execute_code 运行手机链验收脚本。",
            )
            payload = self.session._parse_execute_result(raw)
            self.session._wait_idle(session_id, timeout=5.0)
            return payload
        finally:
            self.session._chain_state.set(None)

    def test_remote_registration_and_authorization_for_new_groups(self) -> None:
        session_id = self.session._create_session()
        try:
            row = self._phone_toolset(session_id)
            self.assertTrue(row.get("enabled"), row)
            self.assertTrue(NEW_TOOL_NAMES <= set(row.get("tools") or []), row)
            self.assertTrue(NEW_TOOL_NAMES <= self._shown_phone_names(session_id))

            disabled = self._desktop("tools.configure", {
                "action": "disable",
                "names": ["phone"],
                "session_id": session_id,
            })
            self.assertIn("phone", disabled.get("changed") or [], disabled)
            try:
                self.assertFalse((self._phone_toolset(session_id) or {}).get("enabled"))
                shown = self._desktop("tools.show", {"session_id": session_id})
                shown_names = {
                    item.get("name")
                    for section in shown.get("sections") or []
                    if isinstance(section, dict)
                    for item in section.get("tools") or []
                    if isinstance(item, dict)
                }
                self.assertFalse(NEW_TOOL_NAMES & shown_names, shown_names)

                before = len(self.fixture.history)
                payload = self._run_code_in_session(
                    session_id,
                    "from hermes_phone import phone\nprint(phone.models.list())\n",
                    "disabled",
                )
                self.assertEqual(payload.get("status"), "error", payload)
                text = str(payload.get("output") or "") + str(payload.get("error") or "")
                self.assertRegex(text, r"hermes_phone|DISABLED|手机工具已关闭")
                self.assertEqual(len(self.fixture.history), before)
            finally:
                enabled = self._desktop("tools.configure", {
                    "action": "enable",
                    "names": ["phone"],
                    "session_id": session_id,
                })
                self.assertIn("phone", enabled.get("changed") or [], enabled)
            self.assertTrue(NEW_TOOL_NAMES <= self._shown_phone_names(session_id))
        finally:
            self._close_session(session_id)

    def test_remote_ordinary_tool_chain_calls_new_groups(self) -> None:
        session_id = self.session._create_session()
        try:
            mark = self.session.mark_requests()
            raw = self._wait_tool_result(
                session_id,
                "phone_models",
                f'{GROUPS_CALL_PREFIX}phone_models {{"action":"list"}}',
            )
            payload = _receipt(raw)
            self.assertIs(payload.get("success"), True, payload)
            data = payload.get("data")
            self.assertIsInstance(data, dict, payload)
            self.assertEqual({item["id"] for item in data["items"]}, set(MODEL_IDS))

            raw = self._wait_tool_result(
                session_id,
                "phone_index",
                f'{GROUPS_CALL_PREFIX}phone_index {{"action":"sync","sources":["image"]}}',
            )
            payload = _receipt(raw)
            self.assertIs(payload.get("success"), True, payload)
            job = payload.get("data")
            self.assertIsInstance(job, dict, payload)
            self.assertEqual(job.get("kind"), "index_job")
            self.assertEqual(job.get("sources"), ["image"])

            self.assertEqual(
                self.fixture.actions(),
                [("models", "list"), ("index", "sync")],
            )
            requests = self.session.requests_since(mark)
            calls = [item for item in requests if item.get("method") == "tools/call"]
            self.assertEqual([item["name"] for item in calls], ["models", "index"])
            self.assertTrue(all(item["caller"].get("sessionId") == session_id for item in calls))
        finally:
            self._close_session(session_id)

    def test_remote_official_execute_code_chain_runs_new_groups(self) -> None:
        payload, bridge_trace = self.session.run_code(
            NEW_GROUP_CASES["NG01"],
            "NG01",
        )
        self.assertEqual(payload.get("status"), "success", payload)
        self.assertEqual(payload.get("exit_code"), 0, payload)
        self.assertIn("PASS NG01", payload.get("output", ""))
        actions = self.fixture.actions()
        for expected in (
            ("models", "list"),
            ("models", "info"),
            ("permissions", "list"),
            ("index", "status"),
            ("index", "sources"),
            ("index", "sync"),
            ("index", "pause"),
            ("index", "resume"),
            ("index", "rebuild"),
            ("index", "failures"),
        ):
            self.assertIn(expected, actions, actions)
        info_calls = [
            entry["args"] for entry in self.fixture.history
            if entry["name"] == "models" and entry["args"].get("action") == "info"
        ]
        self.assertIn({"action": "info", "model": "embedding"}, info_calls)
        calls = [item for item in bridge_trace if item.get("method") == "tools/call"]
        self.assertTrue(calls, bridge_trace)
        self.assertTrue({item["name"] for item in calls} <= {"models", "permissions", "index"})


if __name__ == "__main__":
    unittest.main()
