"""执行环境授权独立于 SDK 暴露的属性。"""
import unittest
from types import SimpleNamespace

from hermes_plugin.code_bridge import install_adapter, phone_scope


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
