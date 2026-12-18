"""隔离运行官方 Hermes execute_code；仅将 Android 设备替换成合成目标。"""

import json
import os
from pathlib import Path
import shutil
import sys
import tempfile


def main():
    root = Path(__file__).resolve().parents[1]
    source = Path(os.environ['HERMES_OFFLINE_SOURCE']).resolve()
    sys.path[:0] = [str(source), str(root / 'tools')]
    with tempfile.TemporaryDirectory(prefix='phone-code-') as temp:
        home = Path(temp) / '.hermes'
        os.environ.update(HOME=temp, HERMES_HOME=str(home), HERMES_NO_UPDATE_CHECK='1')
        os.chdir(temp)
        plugin = home / 'plugins' / 'hermes-phone'
        shutil.copytree(root / 'tools/hermes_plugin', plugin)
        from hermes_plugin import render_manifest
        from hermes_mcp.synthetic import Synthetic
        from hermes_mcp import lifecycle

        manifest = plugin / 'plugin.yaml'
        manifest.write_text(render_manifest(manifest.read_text()))
        (home / 'config.yaml').write_text('plugins:\n  enabled: [hermes-phone]\nsecurity:\n  allow_lazy_installs: false\ncode_execution:\n  max_tool_calls: 2\n')
        device = Synthetic()
        class Fixture:
            def call(self, name, args):
                return device.call(name, args)

            def close(self):
                pass

        lifecycle.Backend = Fixture
        from hermes_cli.plugins import discover_plugins
        from tools.calls import handle_function_call
        from tools.code_kernel import shutdown_all_kernels
        discover_plugins()

        def run(code, tools):
            raw = handle_function_call('execute_code', {'code': code}, task_id='phone-test',
                                       session_id='session-1', turn_id='turn-1',
                                       enabled_tools=['execute_code', *tools])
            result = json.loads(raw)
            assert result.get('status') == 'success', result
            return result

        try:
            result = run('''from hermes_phone import phone
import inspect
assert set(phone.tools()) == {"apps"}
assert "query" in inspect.signature(phone.apps).parameters
assert "query" in phone.describe("apps")["parameters"]["properties"]
for name in ["设置", "not-a-real-package"]:
    print([app["package"] for app in phone.apps(query=name)["apps"]])
''', ['phone_apps'])
            assert result['output'].strip().splitlines() == ["['com.android.settings']", '[]'], result
            assert device.call_count == 2, device.history
            assert result['tool_calls_made'] == 2, result
            reused = run('''from hermes_phone import PhoneError
for _ in range(3):
    try:
        phone.apps()
    except PhoneError as exc:
        print(exc.code, exc.message)
''', ['phone_apps'])
            assert reused['kernel']['reused'] and 'limit reached' in reused['output'], reused
            assert device.call_count == 4, device.history
            screen = run('''from __future__ import annotations
from hermes_phone import phone
import hermes_tools
assert not hasattr(phone, 'apps')
assert 'error' in hermes_tools._call('phone_apps', {})
print(phone.screen(mode="image")["image"]["mimeType"])
''', ['phone_screen'])
            assert 'image/png' in screen['output'], screen
            assert device.call_count == 5, device.history
            denied = run('''try:
    from hermes_phone import phone
    phone.apps()
except (ImportError, AttributeError, PermissionError):
    print("denied")
''', [])
            assert denied['output'].strip() == 'denied', denied
            assert device.call_count == 5, device.history
            print('本机 execute_code：合成手机、Python 循环、工具发现、会话禁用通过')
        finally:
            shutdown_all_kernels()


if __name__ == '__main__':
    main()
