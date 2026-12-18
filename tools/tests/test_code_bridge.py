"""执行环境授权独立于 SDK 暴露的属性。"""
import contextlib
import json
import sys
import types
import unittest
from types import SimpleNamespace
from unittest import mock

from hermes_plugin.code_bridge import install_adapter, phone_scope, register_code


class CodeBridgeTests(unittest.TestCase):
    def setUp(self):
        self.host = SimpleNamespace(
            _sandbox_tools_for=lambda names: frozenset({'read_file'}),
            generate_hermes_tools_module=lambda names, transport='uds': 'original',
        )
        self.entry = SimpleNamespace(toolset='phone', schema={'name': 'phone_apps'})
        self.registry = SimpleNamespace(get_entry=lambda name: self.entry)
        install_adapter(self.host)

    def test_only_explicit_session_grants(self):
        resolve = self.host._sandbox_tools_for
        self.assertEqual(resolve(['phone_apps']), {'read_file'})
        fallback = ['phone_apps']
        with phone_scope(self.host, self.registry, {'phone_apps': self.entry}, fallback):
            for names in (None, [], fallback, ['phone_diagnostics'], ['phone_other']):
                self.assertEqual(resolve(names), {'read_file'})
            self.assertEqual(resolve(['phone_apps']), {'read_file', 'phone_apps'})
            self.registry.get_entry = lambda name: None
            self.assertEqual(resolve(['phone_apps']), {'read_file'})
        self.assertEqual(resolve(['phone_apps']), {'read_file'})

    def test_no_change_to_normal_code(self):
        before = self.host._sandbox_tools_for
        install_adapter(self.host)
        self.assertIs(before, self.host._sandbox_tools_for)
        self.assertEqual(self.host.generate_hermes_tools_module(['read_file']), 'original')

    def test_metadata_provider_merges_sdk_into_sandbox_schema_only(self):
        schema = {
            'name': 'phone_media',
            'description': '媒体',
            'parameters': {'type': 'object', 'properties': {'action': {'type': 'string'}}},
        }
        entry = SimpleNamespace(toolset='phone', schema=schema)
        metadata = {
            'phone_media': {
                'namespace': 'media',
                'actions': {'list': {'name': 'list', 'native': 'media', 'accepts': ['Image']}},
            },
        }
        registry = SimpleNamespace(get_entry=lambda name: entry)
        retry = '_attempts = 2 if os.environ.get("HERMES_RPC_PERSISTENT") == "1" else 1\n'
        host = SimpleNamespace(
            _sandbox_tools_for=lambda names: frozenset({'read_file'}),
            generate_hermes_tools_module=lambda names, transport='uds': retry,
        )
        install_adapter(host)
        with phone_scope(host, registry, {'phone_media': entry}, ['phone_media'],
                         metadata_provider=lambda: metadata):
            source = host.generate_hermes_tools_module(['phone_media'])
        self.assertNotIn('sdk', entry.schema)
        self.assertEqual(entry.schema, schema)
        self.assertIn('"sdk": {"namespace": "media"', source)
        self.assertIn('"actions": {"list"', source)
        # 老版本没有元数据提供器时不添加 sdk 字段。
        host2 = SimpleNamespace(
            _sandbox_tools_for=lambda names: frozenset(),
            generate_hermes_tools_module=lambda names, transport='uds': retry,
        )
        install_adapter(host2)
        with phone_scope(host2, registry, {'phone_media': entry}, ['phone_media']):
            old_source = host2.generate_hermes_tools_module(['phone_media'])
        self.assertNotIn('"sdk":', old_source)
        self.assertIn('"name": "phone_media"', old_source)

    @contextlib.contextmanager
    def _host_modules(self, host, registry, names):
        tools = types.ModuleType('tools')
        code_execution_tool = types.ModuleType('tools.code_execution_tool')
        schemas = types.ModuleType('tools.schemas')
        schemas._last_resolved_tool_names = list(names)
        registry_module = types.ModuleType('tools.registry')
        registry_module.registry = registry
        tools.code_execution_tool = code_execution_tool
        tools.schemas = schemas
        tools.registry = registry_module
        code_execution_tool._sandbox_tools_for = host._sandbox_tools_for
        code_execution_tool.generate_hermes_tools_module = host.generate_hermes_tools_module
        with mock.patch.dict(sys.modules, {
            'tools': tools,
            'tools.code_execution_tool': code_execution_tool,
            'tools.schemas': schemas,
            'tools.registry': registry_module,
        }):
            yield host

    def test_register_code_metadata_change_forces_kernel_refresh_per_session(self):
        schema = {'name': 'phone_media', 'description': '媒体',
                  'parameters': {'type': 'object', 'properties': {}}}
        handler = object()
        entry = SimpleNamespace(toolset='phone', schema=schema, handler=handler)
        registry = SimpleNamespace(get_entry=lambda name: entry)
        host = SimpleNamespace(
            _sandbox_tools_for=lambda names: frozenset(),
            generate_hermes_tools_module=lambda names, transport='uds': 'base\n',
        )
        metadata = {'phone_media': {'namespace': 'media', 'actions': {'list': {'name': 'list'}}}}
        captured = {}

        class FakeCtx:
            def register_middleware(self, name, handler):
                captured['middleware'] = handler

            def register_system_prompt_section(self, name, text):
                pass

        ctx = FakeCtx()
        with self._host_modules(host, registry, ['phone_media']):
            register_code(ctx, lambda: {'phone_media': handler}, enabled=lambda: True,
                          metadata_provider=lambda: metadata)
            middleware = captured['middleware']
            calls = []

            def next_call(args):
                calls.append(dict(args))
                return 'ok'

            args = {'code': 'from hermes_phone import phone'}
            middleware('execute_code', args, next_call, session_id='s1')
            self.assertNotIn('reset', calls[-1])
            # 相同签名不强制重置，其他会话首次调用也不受影响。
            middleware('execute_code', args, next_call, session_id='s1')
            self.assertNotIn('reset', calls[-1])
            middleware('execute_code', args, next_call, session_id='s2')
            self.assertNotIn('reset', calls[-1])
            # sdk 元数据变化后，同一会话下一次调用必须重建内核。
            metadata['phone_media']['namespace'] = 'media_v2'
            middleware('execute_code', args, next_call, session_id='s1')
            self.assertIs(calls[-1].get('reset'), True)
            middleware('execute_code', args, next_call, session_id='s1')
            self.assertNotIn('reset', calls[-1])
            middleware('execute_code', args, next_call, session_id='s2')
            self.assertIs(calls[-1].get('reset'), True)
