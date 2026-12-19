"""models / permissions / index 的本地与远端注册、授权白盒测试。"""

from __future__ import annotations

import copy
import importlib
import importlib.util
import json
import os
import subprocess
import sys
import tempfile
import types
import unittest
from pathlib import Path
from types import SimpleNamespace
from typing import Any
from unittest import mock

TOOLS_DIR = Path(__file__).resolve().parents[1]
ROOT_DIR = TOOLS_DIR.parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import hermes_plugin  # noqa: E402
from hermes_mcp import phone  # noqa: E402
from hermes_plugin import phone_tools  # noqa: E402

NEW_TOOL_NAMES = {"phone_models", "phone_permissions", "phone_index"}
ACTION_ENUMS = {
    "phone_models": ["list", "info"],
    "phone_permissions": ["list"],
    "phone_index": ["status", "sources", "sync", "pause", "resume", "rebuild", "failures"],
}


class FakeContext:
    def __init__(self) -> None:
        self.tools: list[dict[str, Any]] = []
        self.handles: list[Any] = []

    def register_tool(self, **kwargs: Any) -> Any:
        self.tools.append(kwargs)
        handle = SimpleNamespace(name=kwargs["name"], disposed=False)

        def dispose() -> None:
            handle.disposed = True

        handle.dispose = dispose
        self.handles.append(handle)
        return handle


class FakeLifecycle:
    def __init__(self) -> None:
        self.registered: list[Any] = []

    def register(self, ctx: Any) -> None:
        self.registered.append(ctx)

    def call(self, name: str, args: Any, **kwargs: Any) -> Any:
        raise AssertionError("注册测试不应调用设备")


class LocalRegistrationTests(unittest.TestCase):
    def test_local_plugin_registers_new_tool_schemas_and_manifest(self) -> None:
        ctx = FakeContext()
        lifecycle = FakeLifecycle()
        with mock.patch(
            "hermes_plugin.code_bridge.register_code",
            lambda *args, **kwargs: None,
        ):
            hermes_plugin.register(ctx, lifecycle=lifecycle)
        tools = {item["name"]: item for item in ctx.tools}
        self.assertTrue(NEW_TOOL_NAMES <= set(tools))
        for name, expected_enum in ACTION_ENUMS.items():
            with self.subTest(name=name):
                item = tools[name]
                self.assertEqual(item["toolset"], "phone")
                self.assertEqual(item["default_platforms"], ("cli",))
                schema = item["schema"]
                self.assertEqual(set(schema), {"name", "description", "parameters"})
                self.assertEqual(schema["name"], name)
                self.assertEqual(schema["parameters"]["properties"]["action"]["enum"], expected_enum)

        rendered = hermes_plugin.render_manifest(
            (TOOLS_DIR / "hermes_plugin" / "plugin.yaml").read_text(encoding="utf-8")
        )
        for name in NEW_TOOL_NAMES:
            self.assertIn(f"- {name}", rendered)

        metadata = phone_tools.schema_metadata()
        self.assertEqual(metadata["phone_models"]["namespace"], "models")
        self.assertEqual(metadata["phone_permissions"]["namespace"], "permissions")
        self.assertEqual(metadata["phone_index"]["namespace"], "index")
        self.assertEqual(set(metadata["phone_index"]["actions"]), set(ACTION_ENUMS["phone_index"]))

    def test_local_sdk_metadata_provider_filters_removed_tools(self) -> None:
        # 远端/本机代码桥使用的元数据必须只包含当前已注册的新分组。
        catalog = phone_tools.sdk_catalog()
        self.assertIsNotNone(catalog)
        assert catalog is not None
        self.assertEqual(catalog["version"], 1)
        for key in ("phone_models", "phone_permissions", "phone_index"):
            self.assertIn(key, catalog["groups"])
            self.assertEqual(
                catalog["groups"][key]["actions"],
                json.loads(json.dumps(phone.GROUP_SPECS[key.removeprefix("phone_")]["actions"],
                                      ensure_ascii=False)),
            )


def _remote_worker_env(tmp: Path, *, marker: Path) -> dict[str, str]:
    env = {
        "PATH": os.environ.get("PATH", ""),
        "HOME": str(tmp),
        "TMPDIR": str(tmp),
        "LANG": "C.UTF-8",
        "LC_ALL": "C.UTF-8",
        "PYTHONPATH": str(TOOLS_DIR),
        "PYTHONDONTWRITEBYTECODE": "1",
        "HERMES_DEVICE_COMMAND": json.dumps([
            sys.executable,
            "-c",
            f"from pathlib import Path; Path({str(marker)!r}).write_text('touched')",
        ]),
    }
    return env


class RemoteCatalogRegistrationTests(unittest.TestCase):
    def test_remote_worker_catalog_exports_new_tools_and_sdk_without_touching_device(self) -> None:
        with tempfile.TemporaryDirectory() as raw:
            tmp = Path(raw)
            marker = tmp / "device-touched"
            proc = subprocess.run(
                [sys.executable, "-B", "-m", "hermes_mcp.remote_worker", "--catalog"],
                cwd=str(tmp),
                env=_remote_worker_env(tmp, marker=marker),
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                timeout=30,
                check=False,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr.decode("utf-8", "replace"))
            lines = proc.stdout.decode("utf-8").splitlines()
            self.assertEqual(len(lines), 1)
            payload = json.loads(lines[0])
            self.assertEqual(payload["platforms"], ["cli"])
            tools = {item["name"]: item for item in payload["tools"]}
            self.assertTrue(NEW_TOOL_NAMES <= set(tools))
            for name, expected_enum in ACTION_ENUMS.items():
                with self.subTest(name=name):
                    self.assertEqual(set(tools[name]), {"name", "description", "parameters"})
                    self.assertNotIn("sdk", tools[name])
                    self.assertEqual(
                        tools[name]["parameters"]["properties"]["action"]["enum"],
                        expected_enum,
                    )
            sdk = payload["sdk"]
            self.assertEqual(sdk["version"], 1)
            for name in ("phone_models", "phone_permissions", "phone_index"):
                self.assertIn(name, sdk["groups"])
            self.assertEqual(sdk["groups"]["phone_models"]["namespace"], "models")
            self.assertEqual(sdk["groups"]["phone_permissions"]["namespace"], "permissions")
            self.assertEqual(sdk["groups"]["phone_index"]["namespace"], "index")
            self.assertEqual(
                set(sdk["groups"]["phone_index"]["actions"]),
                set(ACTION_ENUMS["phone_index"]),
            )
            self.assertNotIn("phone_diagnostics", tools)
            self.assertFalse(marker.exists(), "--catalog 不得触发设备调用")


def _load_remote_phone():

    class Registry:
        def __init__(self) -> None:
            self.entries: dict[str, Any] = {}

        def get_entry(self, name: str) -> Any:
            return self.entries.get(name)

    registry = Registry()
    config_state: dict[str, Any] = {"value": {}}

    class Handle:
        def __init__(self, name: str) -> None:
            self.name = name
            self.disposed = False

        def dispose(self) -> None:
            self.disposed = True
            registry.entries.pop(self.name, None)

    class FakeCtx:
        def __init__(self) -> None:
            self.rpcs: dict[str, Any] = {}
            self.tools: dict[str, Any] = {}
            self.requests: list[tuple[Any, ...]] = []
            self.request_result: Any = None

        def register_middleware(self, name: str, handler: Any) -> None:
            self.middleware = (name, handler)

        def register_rpc(self, name: str, handler: Any) -> None:
            self.rpcs[name] = handler

        def register_system_prompt_section(self, *args: Any, **kwargs: Any) -> None:
            pass

        def register_tool(self, **kwargs: Any) -> Any:
            name = kwargs["name"]
            entry = SimpleNamespace(
                name=name,
                toolset=kwargs["toolset"],
                schema=kwargs["schema"],
                handler=kwargs["handler"],
            )
            registry.entries[name] = entry
            handle = Handle(name)
            self.tools[name] = (entry, handle)
            return handle

        def request_client(self, *args: Any, **kwargs: Any) -> Any:
            self.requests.append((args, kwargs))
            if isinstance(self.request_result, Exception):
                raise self.request_result
            return self.request_result

    tools_module = types.ModuleType("tools")
    registry_module = types.ModuleType("tools.registry")
    registry_module.registry = registry
    registry_module.no_cache_check_fn = lambda fn: fn
    tools_module.registry = registry_module
    hermes_cli = types.ModuleType("hermes_cli")
    config_module = types.ModuleType("hermes_cli.config")
    config_module.read_user_config_raw = lambda: copy.deepcopy(config_state["value"])
    hermes_cli.config = config_module

    package_name = "remote_phone_new_groups_under_test"
    module_path = TOOLS_DIR / "remote_phone.py"
    with mock.patch.dict(sys.modules, {
        "tools": tools_module,
        "tools.registry": registry_module,
        "hermes_cli": hermes_cli,
        "hermes_cli.config": config_module,
    }):
        sys.modules.pop(package_name, None)
        sys.modules.pop(f"{package_name}.code_bridge", None)
        spec = importlib.util.spec_from_file_location(
            package_name,
            module_path,
            submodule_search_locations=[str(TOOLS_DIR / "hermes_plugin")],
        )
        assert spec is not None and spec.loader is not None
        module = importlib.util.module_from_spec(spec)
        sys.modules[package_name] = module
        spec.loader.exec_module(module)
    sys.modules[package_name] = module

    def captured_register_code(ctx, handlers, enabled=None, metadata_provider=None):
        ctx.captured = {"handlers": handlers, "enabled": enabled, "metadata_provider": metadata_provider}

    ctx = FakeCtx()
    with mock.patch.object(
        importlib.import_module(f"{package_name}.code_bridge"),
        "register_code",
        captured_register_code,
    ):
        module.register(ctx)
    return module, registry, ctx, config_state


class RemotePhoneRegistrationAndAuthTests(unittest.TestCase):
    def setUp(self) -> None:
        self.module, self.registry, self.ctx, self.config_state = _load_remote_phone()
        self.sync = self.ctx.rpcs["catalog"]
        self.provider = self.ctx.captured["metadata_provider"]
        self.assertIsNotNone(self.provider)

    def _payload(self) -> dict[str, Any]:
        tools = [
            {
                "name": name,
                "description": description,
                "parameters": copy.deepcopy(parameters),
            }
            for _raw, name, description, parameters in phone_tools.iter_phone_tools()
        ]
        return {"tools": tools, "sdk": copy.deepcopy(phone_tools.sdk_catalog())}

    def test_catalog_sync_registers_new_groups_and_preserves_metadata_separation(self) -> None:
        payload = self._payload()
        self.assertEqual(self.sync(payload), {"count": len(payload["tools"])})
        for name in NEW_TOOL_NAMES:
            with self.subTest(name=name):
                entry = self.registry.get_entry(name)
                self.assertIsNotNone(entry)
                expected = next(item for item in payload["tools"] if item["name"] == name)
                self.assertEqual(entry.schema, expected)
                self.assertNotIn("sdk", entry.schema)
        metadata = self.provider()
        self.assertEqual(metadata["phone_models"]["namespace"], "models")
        self.assertEqual(metadata["phone_permissions"]["namespace"], "permissions")
        self.assertEqual(metadata["phone_index"]["namespace"], "index")
        self.assertEqual(set(metadata["phone_index"]["actions"]), set(ACTION_ENUMS["phone_index"]))

    def test_catalog_rejects_invalid_new_group_sdk_and_rolls_back(self) -> None:
        payload = self._payload()
        self.sync(payload)
        before_provider = self.provider()
        bad_sdk = copy.deepcopy(payload["sdk"])
        bad_sdk["groups"]["phone_index"]["actions"] = "status"
        with self.assertRaises(ValueError):
            self.sync({"tools": payload["tools"], "sdk": bad_sdk})
        self.assertEqual(self.provider(), before_provider)
        for name in NEW_TOOL_NAMES:
            self.assertIsNotNone(self.registry.get_entry(name), name)

    def test_remote_phone_authorization_disabled_blocks_new_groups(self) -> None:
        self.config_state["value"] = {
            "known_plugin_toolsets": {"cli": ["phone"]},
            "platform_toolsets": {"cli": []},
        }
        payload = self._payload()
        self.sync(payload)
        self.assertFalse(self.ctx.captured["enabled"]())
        entry = self.registry.get_entry("phone_index")
        assert entry is not None
        result = entry.handler({"action": "status"})
        self.assertIsInstance(result, str)
        error_payload = json.loads(result)
        self.assertFalse(error_payload["success"])
        self.assertEqual(error_payload["error"]["code"], "DISABLED")
        self.assertEqual(self.ctx.requests, [])

        self.config_state["value"] = {
            "known_plugin_toolsets": {"cli": ["phone"]},
            "platform_toolsets": {"cli": ["phone"]},
        }
        self.assertTrue(self.ctx.captured["enabled"]())
        self.ctx.request_result = {"success": True, "data": {"items": []}}
        result = entry.handler({"action": "sources"}, session_id="session-id")
        self.assertEqual(result, {"success": True, "data": {"items": []}})
        args, _kwargs = self.ctx.requests[-1]
        self.assertEqual(args[0], "session-id")
        self.assertEqual(args[1], "phone.call")
        self.assertEqual(args[2]["name"], "phone_index")
        self.assertEqual(args[2]["args"], {"action": "sources"})


if __name__ == "__main__":
    unittest.main()
