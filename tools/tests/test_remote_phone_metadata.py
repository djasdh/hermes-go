"""远端 catalog sdk 元数据校验、旧版兼容与本地同源提供器测试。"""

from __future__ import annotations

import copy
import importlib
import sys
import types
import unittest
from types import SimpleNamespace
from unittest import mock

TOOLS_DIR = __import__("pathlib").Path(__file__).resolve().parents[1]
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))


class _FakeRegistry:
    def __init__(self) -> None:
        self.entries: dict[str, object] = {}

    def get_entry(self, name: str):
        return self.entries.get(name)


class _Handle:
    def __init__(self, registry: _FakeRegistry, name: str) -> None:
        self.registry = registry
        self.name = name
        self.disposed = False

    def dispose(self) -> None:
        self.disposed = True
        self.registry.entries.pop(self.name, None)


def _load_remote_phone():
    registry = _FakeRegistry()

    class FakeCtx:
        def __init__(self) -> None:
            self.rpcs: dict[str, object] = {}
            self.tools: dict[str, object] = {}
            self.captured_register_code: dict[str, object] = {}

        def register_middleware(self, name, handler):
            pass

        def register_rpc(self, name, handler):
            self.rpcs[name] = handler

        def register_system_prompt_section(self, name, text):
            pass

        def register_tool(self, *, name, toolset, schema, description, default_platforms, check_fn, handler):
            entry = SimpleNamespace(toolset=toolset, schema=schema, handler=handler)
            registry.entries[name] = entry
            handle = _Handle(registry, name)
            self.tools[name] = handle
            return handle

        def request_client(self, *args, **kwargs):
            raise AssertionError("不应发起设备请求")

    tools = types.ModuleType("tools")
    registry_module = types.ModuleType("tools.registry")
    registry_module.registry = registry
    registry_module.no_cache_check_fn = lambda fn: fn
    tools.registry = registry_module
    hermes_cli = types.ModuleType("hermes_cli")
    config = types.ModuleType("hermes_cli.config")
    config.read_user_config_raw = lambda: {}
    hermes_cli.config = config
    import importlib.util

    package_name = "remote_phone_under_test"
    module_path = TOOLS_DIR / "remote_phone.py"
    with mock.patch.dict(sys.modules, {
        "tools": tools,
        "tools.registry": registry_module,
        "hermes_cli": hermes_cli,
        "hermes_cli.config": config,
    }):
        sys.modules.pop(package_name, None)
        spec = importlib.util.spec_from_file_location(
            package_name,
            module_path,
            submodule_search_locations=[str(TOOLS_DIR / "hermes_plugin")],
        )
        assert spec is not None and spec.loader is not None
        module = importlib.util.module_from_spec(spec)
        sys.modules[package_name] = module
        spec.loader.exec_module(module)
    # patch.dict 退出会恢复旧 sys.modules，重新保留测试包以便读取同级 code_bridge。
    sys.modules[package_name] = module

    def captured_register_code(ctx, handlers, enabled=None, metadata_provider=None):
        ctx.captured_register_code["provider"] = metadata_provider

    return module, registry, FakeCtx(), captured_register_code


TOOL = {
    "name": "phone_media",
    "description": "媒体",
    "parameters": {"type": "object", "properties": {"action": {"type": "string"}}},
}
SDK = {
    "version": 1,
    "groups": {
        "phone_media": {
            "namespace": "media",
            "actions": {"list": {"name": "list", "native": "media"}},
        },
    },
}


class RemotePhoneSdkMetadataTests(unittest.TestCase):
    def setUp(self) -> None:
        self.module, self.registry, self.ctx, self.register_code = _load_remote_phone()
        with mock.patch.object(importlib.import_module("remote_phone_under_test.code_bridge"), "register_code", self.register_code):
            self.module.register(self.ctx)
        self.provider = self.ctx.captured_register_code.get("provider")
        self.assertIsNotNone(self.provider)
        self.sync = self.ctx.rpcs["catalog"]

    def test_catalog_without_sdk_keeps_legacy_compatibility(self) -> None:
        self.assertEqual(self.sync({"tools": [copy.deepcopy(TOOL)]}), {"count": 1})
        self.assertEqual(self.provider(), {})
        entry = self.registry.get_entry("phone_media")
        self.assertIsNotNone(entry)
        self.assertEqual(entry.schema, TOOL)
        self.assertNotIn("sdk", entry.schema)

    def test_sdk_metadata_is_stored_separately_and_filtered_to_registered_tools(self) -> None:
        sdk = copy.deepcopy(SDK)
        sdk["groups"]["phone_vectors"] = {
            "namespace": "vectors",
            "actions": {"search": {"name": "search", "native": "vectors"}},
        }
        self.assertEqual(self.sync({"tools": [copy.deepcopy(TOOL)], "sdk": sdk}), {"count": 1})
        self.assertEqual(self.provider(), {"phone_media": SDK["groups"]["phone_media"]})
        entry = self.registry.get_entry("phone_media")
        self.assertIsNotNone(entry)
        self.assertEqual(entry.schema, TOOL)
        self.assertNotIn("sdk", entry.schema)
        self.assertNotIn("sdk", self.provider()["phone_media"])
        # 元数据不注册工具，也不改变已注册工具 schema。
        self.assertIsNone(self.registry.get_entry("phone_vectors"))

    def test_invalid_sdk_rolls_back_without_changing_registration(self) -> None:
        self.sync({"tools": [copy.deepcopy(TOOL)], "sdk": copy.deepcopy(SDK)})
        bad_values = [
            {"version": 2, "groups": {}},
            {"version": True, "groups": {}},
            {"version": 1, "groups": []},
            {"version": 1, "groups": {"bad": {"namespace": "media", "actions": {}}}},
            {"version": 1, "groups": {"phone_media": {"namespace": "", "actions": {}}}},
            {"version": 1, "groups": {"phone_media": {"namespace": "media", "actions": "list"}}},
            {"version": 1, "groups": {"phone_media": {"namespace": "media", "actions": {}, "extra": 1}}},
            {"version": 1, "groups": {}, "extra": 1},
        ]
        for bad in bad_values:
            with self.subTest(bad=bad):
                with self.assertRaises(ValueError):
                    self.sync({"tools": [copy.deepcopy(TOOL)], "sdk": bad})
                self.assertEqual(self.provider(), {"phone_media": SDK["groups"]["phone_media"]})
                self.assertIsNotNone(self.registry.get_entry("phone_media"))
        # 工具 schema 中夹带 sdk 或额外字段仍被拒绝。
        polluted = {**TOOL, "sdk": {"namespace": "media", "actions": {}}}
        with self.assertRaises(ValueError):
            self.sync({"tools": [polluted], "sdk": copy.deepcopy(SDK)})
        self.assertEqual(self.provider(), {"phone_media": SDK["groups"]["phone_media"]})

    def test_sdk_removal_clears_metadata_and_tool_refresh_updates_schema(self) -> None:
        self.sync({"tools": [copy.deepcopy(TOOL)], "sdk": copy.deepcopy(SDK)})
        self.assertEqual(self.provider(), {"phone_media": SDK["groups"]["phone_media"]})
        updated = {**copy.deepcopy(TOOL), "description": "媒体 v2"}
        self.assertEqual(self.sync({"tools": [updated]}), {"count": 1})
        self.assertEqual(self.provider(), {})
        self.assertEqual(self.registry.get_entry("phone_media").schema, updated)


class LocalSdkCatalogTests(unittest.TestCase):
    def test_local_catalog_and_provider_share_same_source(self) -> None:
        from hermes_mcp import phone
        from hermes_plugin import phone_tools

        catalog = phone_tools.sdk_catalog()
        self.assertEqual(catalog["version"], 1)
        self.assertEqual(catalog["groups"], phone_tools.schema_metadata())
        self.assertEqual(
            catalog["groups"],
            {
                f"phone_{raw}": {
                    "namespace": spec["namespace"],
                    "actions": phone_tools.sdk_groups()[f"phone_{raw}"]["actions"],
                }
                for raw, spec in phone.GROUP_SPECS.items()
            },
        )
        for name, item in catalog["groups"].items():
            self.assertTrue(name.startswith("phone_"))
            self.assertEqual(set(item), {"namespace", "actions"})
            self.assertTrue(item["namespace"])

    def test_local_register_passes_metadata_provider(self) -> None:
        import hermes_plugin

        captured = {}

        class FakeCtx:
            def register_tool(self, **kwargs):
                return None

            def register_system_prompt_section(self, *args):
                pass

        def fake_register_code(ctx, handlers, enabled=None, metadata_provider=None):
            captured["provider"] = metadata_provider

        with mock.patch("hermes_plugin.code_bridge.register_code", fake_register_code):
            hermes_plugin.register(FakeCtx(), lifecycle=SimpleNamespace(register=lambda ctx: None))
        self.assertTrue(callable(captured.get("provider")))
        groups = captured["provider"]()
        self.assertIn("phone_media", groups)
        self.assertEqual(groups["phone_media"]["namespace"], "media")


if __name__ == "__main__":
    unittest.main()
