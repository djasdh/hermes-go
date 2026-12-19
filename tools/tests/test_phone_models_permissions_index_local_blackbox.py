"""models / permissions / index 本机黑盒测试（注册、普通调用、官方 execute_code 与授权）。"""

from __future__ import annotations

import json
import os
import sys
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
from phone_code_blackbox import LocalPhoneHarness  # noqa: E402

NEW_TOOL_NAMES = {
    "phone_models": ["list", "info"],
    "phone_permissions": ["list"],
    "phone_index": ["status", "sources", "sync", "pause", "resume", "rebuild", "failures"],
}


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


def _receipt(raw: Any) -> dict[str, Any]:
    if isinstance(raw, dict):
        return raw
    if isinstance(raw, str):
        try:
            payload = json.loads(raw)
        except json.JSONDecodeError as error:
            raise AssertionError(f"工具回执不是 JSON：{raw!r}") from error
        if isinstance(payload, dict):
            return payload
    raise AssertionError(f"手机工具回执格式异常：{type(raw).__name__}")


class LocalNewGroupChainsTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.harness = LocalPhoneHarness(
            source=_hermes_source(),
            root=ROOT,
            max_tool_calls=80,
            timeout=30,
        )
        cls.harness.__enter__()

    @classmethod
    def tearDownClass(cls) -> None:
        cls.harness.close()

    def _fixture(self) -> GroupsFixture:
        fixture = GroupsFixture()
        self.harness.set_backend(fixture)
        return fixture

    def test_local_registration_exposes_new_phone_tools_and_schemas(self) -> None:
        for name in NEW_TOOL_NAMES:
            with self.subTest(name=name):
                self.assertIn(name, self.harness.phone_tool_names,
                              f"本机插件未注册 {name}")
        from tools.registry import registry

        for name, expected_enum in NEW_TOOL_NAMES.items():
            with self.subTest(name=name):
                entry = registry.get_entry(name)
                self.assertIsNotNone(entry)
                assert entry is not None
                self.assertEqual(entry.toolset, "phone")
                schema = entry.schema
                self.assertEqual(
                    schema["parameters"]["properties"]["action"]["enum"],
                    expected_enum,
                )
                self.assertTrue((schema.get("description") or "").strip())

    def test_local_ordinary_tool_call_chain_reaches_device(self) -> None:
        fixture = self._fixture()

        def call(name: str, args: dict[str, Any]) -> dict[str, Any]:
            raw = self.harness._handle_function_call(
                name,
                args,
                task_id="task-local-ordinary",
                session_id="session-local-ordinary",
                turn_id="turn-local-ordinary",
                tool_call_id=f"call-{name}",
                enabled_tools=["phone_models", "phone_permissions", "phone_index"],
            )
            payload = _receipt(raw)
            self.assertIs(payload.get("success"), True, payload)
            data = payload.get("data")
            self.assertIsInstance(data, dict, payload)
            return data

        models = call("phone_models", {"action": "list"})
        self.assertEqual({item["id"] for item in models["items"]}, set(MODEL_IDS))
        self.assertEqual(fixture.history[-1]["name"], "models")

        permissions = call("phone_permissions", {"action": "list"})
        self.assertIsInstance(permissions["items"], list)
        self.assertTrue(permissions["items"])

        job = call("phone_index", {"action": "sync", "sources": ["image"]})
        self.assertEqual(job["kind"], "index_job")
        self.assertEqual(job["sources"], ["image"])
        paused = call("phone_index", {"action": "pause", "resource": job})
        self.assertEqual(paused["state"], "paused")
        resumed = call("phone_index", {"action": "resume", "resource": paused})
        self.assertEqual(resumed["state"], "running")
        self.assertEqual(
            fixture.actions(),
            [
                ("models", "list"),
                ("permissions", "list"),
                ("index", "sync"),
                ("index", "pause"),
                ("index", "resume"),
            ],
        )

    def test_local_official_execute_code_chain_runs_new_groups(self) -> None:
        fixture = self._fixture()
        payload = self.harness.run_code(
            NEW_GROUP_CASES["NG01"],
            backend=fixture,
            task_id="task-local-ng01",
            session_id="session-local-ng01",
            turn_id="turn-local-ng01",
        )
        self.assertEqual(payload.get("status"), "success", payload)
        self.assertEqual(payload.get("exit_code"), 0, payload)
        self.assertIn("PASS NG01", payload.get("output", ""))
        actions = fixture.actions()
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
            entry["args"] for entry in fixture.history
            if entry["name"] == "models" and entry["args"].get("action") == "info"
        ]
        self.assertIn({"action": "info", "model": "embedding"}, info_calls)

    def test_local_execute_code_grants_only_enabled_new_groups(self) -> None:
        fixture = self._fixture()
        payload = self.harness.run_code(
            NEW_GROUP_CASES["NG02"],
            backend=fixture,
            task_id="task-local-ng02",
            session_id="session-local-ng02",
            turn_id="turn-local-ng02",
            enabled_tools=["execute_code", "phone_models"],
        )
        self.assertEqual(payload.get("status"), "success", payload)
        self.assertIn("PASS NG02", payload.get("output", ""))
        self.assertEqual(
            fixture.actions(),
            [("models", "list"), ("models", "info")],
        )

        # index 单独授权时 models/permissions 不可见，且不会触达设备。
        index_fixture = self._fixture()
        payload = self.harness.run_code(
            NEW_GROUP_CASES["NG03"],
            backend=index_fixture,
            task_id="task-local-ng03",
            session_id="session-local-ng03",
            turn_id="turn-local-ng03",
            enabled_tools=["execute_code", "phone_index"],
        )
        self.assertEqual(payload.get("status"), "success", payload)
        self.assertIn("PASS NG03", payload.get("output", ""))
        self.assertEqual(
            index_fixture.actions(),
            [("index", "sources"), ("index", "sync"), ("index", "pause")],
        )

        denied_fixture = self._fixture()
        payload = self.harness.run_code(
            NEW_GROUP_CASES["NG_DENIED"],
            backend=denied_fixture,
            task_id="task-local-denied",
            session_id="session-local-denied",
            turn_id="turn-local-denied",
            enabled_tools=["execute_code"],
        )
        self.assertEqual(payload.get("status"), "success", payload)
        self.assertIn("PASS NG_DENIED", payload.get("output", ""))
        self.assertEqual(denied_fixture.history, [])


if __name__ == "__main__":
    unittest.main()
