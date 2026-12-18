"""隔离运行官方 Hermes execute_code；仅将 Android 设备替换成合成目标。

既有 ``main()`` 是无参数基线。``LocalPhoneHarness`` 供
``tooling/phone_chains/run.py`` 复用同一套临时 HOME、插件打包和官方
execute_code 内核，按场景切换独立合成后端并收集实际调用轨迹。
"""

import json
import os
from pathlib import Path
import shutil
import sys
import tempfile


class LocalPhoneHarness:
    """在隔离 HOME 中加载真实插件和官方 execute_code 内核。

    只替换 ``hermes_mcp.lifecycle.Backend`` 的构造入口，其余注册、SDK 注入、
    Hermes 内核、工具白名单、RPC 预算与回执包装全部使用生产代码。
    """

    def __init__(self, *, source=None, root=None, max_tool_calls=2, timeout=None):
        root = Path(root or Path(__file__).resolve().parents[1]).resolve()
        raw_source = source or os.environ.get('HERMES_OFFLINE_SOURCE')
        if not raw_source:
            raise RuntimeError('缺少 HERMES_OFFLINE_SOURCE 或 --hermes-source')
        self.root = root
        self.source = Path(raw_source).expanduser().resolve()
        if not (self.source / 'hermes').is_file():
            raise RuntimeError(f'Hermes 源码目录无效：{self.source}')
        self.max_tool_calls = int(max_tool_calls)
        self.timeout = timeout
        self._temp = None
        self._old_cwd = None
        self._old_env = {}
        self._active_backend = None
        self._handle_function_call = None
        self._shutdown = None
        self.phone_tool_names = []

    def __enter__(self):
        self._old_cwd = os.getcwd()
        keys = (
            'HOME', 'HERMES_HOME', 'HERMES_NO_UPDATE_CHECK', 'PYTHONDONTWRITEBYTECODE',
            'HERMES_DEVICE_COMMAND', 'HERMES_PHONE_BRIDGE_CONFIG',
        )
        self._old_env = {key: os.environ.get(key) for key in keys}
        try:
            sys.path[:0] = [str(self.source), str(self.root / 'tools')]
            os.environ['PYTHONDONTWRITEBYTECODE'] = '1'
            os.environ['HERMES_DEVICE_COMMAND'] = ''
            os.environ.pop('HERMES_PHONE_BRIDGE_CONFIG', None)
            self._temp = tempfile.TemporaryDirectory(prefix='phone-code-')
            temp = Path(self._temp.name)
            home = temp / '.hermes'
            os.environ.update(HOME=str(temp), HERMES_HOME=str(home), HERMES_NO_UPDATE_CHECK='1')
            os.chdir(temp)
            plugin = home / 'plugins' / 'hermes-phone'
            shutil.copytree(self.root / 'tools' / 'hermes_plugin', plugin)
            from hermes_plugin import render_manifest
            from hermes_mcp import backend as backend_module
            from hermes_mcp import lifecycle as lifecycle_module
            from hermes_mcp.backend import Backend as RealBackend

            manifest = plugin / 'plugin.yaml'
            manifest.write_text(render_manifest(manifest.read_text()))
            config = (
                'plugins:\n  enabled: [hermes-phone]\n'
                'security:\n  allow_lazy_installs: false\n'
                'code_execution:\n'
                f'  max_tool_calls: {self.max_tool_calls}\n'
            )
            if self.timeout is not None:
                config += f'  timeout: {int(self.timeout)}\n'
            (home / 'config.yaml').write_text(config)

            harness = self

            class ActiveDevice:
                """只替换设备数据源；Backend.call、校验包装、生命周期与插件仍走生产代码。"""

                def call(self, name, args):
                    device_backend = harness._active_backend
                    if device_backend is None:
                        raise RuntimeError('当前场景未注入合成后端')
                    return device_backend.call(name, args)

                def close(self):
                    device_backend = harness._active_backend
                    close = getattr(device_backend, 'close', None)
                    if callable(close):
                        close()

                def abort(self):
                    device_backend = harness._active_backend
                    abort = getattr(device_backend, 'abort', None)
                    if callable(abort):
                        abort()

            # PhoneLifecycle 保持生产 Backend；仅把设备适配器替换为当前场景夹具。
            lifecycle_module.Backend = RealBackend
            backend_module.Device = lambda: ActiveDevice()
            from hermes_cli.plugins import discover_plugins
            from tools.calls import handle_function_call
            from tools.code_kernel import shutdown_all_kernels

            discover_plugins()
            self._handle_function_call = handle_function_call
            self._shutdown = shutdown_all_kernels
            from tools.registry import registry

            self.phone_tool_names = sorted(
                entry.name
                for entry in registry.get_all_entries()
                if getattr(entry, 'toolset', None) == 'phone'
                and entry.name.startswith('phone_')
                and entry.name != 'phone_diagnostics'
            )
            return self
        except Exception:
            self.close()
            raise

    def set_backend(self, backend):
        self._active_backend = backend

    def run_code(self, code, *, backend=None, task_id='phone-test', session_id='session-1',
                 turn_id='turn-1', enabled_tools=None):
        if backend is not None:
            self._active_backend = backend
        if self._handle_function_call is None:
            raise RuntimeError('LocalPhoneHarness 尚未启动')
        if enabled_tools is None:
            enabled_tools = ['execute_code', *self.phone_tool_names]
        raw = self._handle_function_call(
            'execute_code',
            {'code': code},
            task_id=task_id,
            session_id=session_id,
            turn_id=turn_id,
            enabled_tools=list(enabled_tools),
        )
        if isinstance(raw, dict):
            return raw
        try:
            parsed = json.loads(raw)
        except (TypeError, ValueError):
            return {'status': 'error', 'error': str(raw), 'output': str(raw)}
        if not isinstance(parsed, dict):
            return {'status': 'error', 'error': 'execute_code 回执不是对象', 'output': ''}
        return parsed

    def close(self):
        if self._shutdown is not None:
            try:
                self._shutdown()
            except Exception:
                pass
            self._shutdown = None
        if self._old_cwd is not None:
            try:
                os.chdir(self._old_cwd)
            except OSError:
                pass
            self._old_cwd = None
        for key, value in getattr(self, '_old_env', {}).items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value
        if self._temp is not None:
            try:
                self._temp.cleanup()
            except Exception:
                pass
            self._temp = None

    def __exit__(self, exc_type, exc, tb):
        self.close()
        return False


def main():
    root = Path(__file__).resolve().parents[1]
    with LocalPhoneHarness(source=os.environ['HERMES_OFFLINE_SOURCE'], root=root, max_tool_calls=2) as harness:
        from hermes_mcp.synthetic import Synthetic
        device = Synthetic()

        class Fixture:
            def call(self, name, args):
                return device.call(name, args)

            def close(self):
                pass

        harness.set_backend(Fixture())

        def run(code, tools):
            result = harness.run_code(
                code,
                task_id='phone-test',
                session_id='session-1',
                turn_id='turn-1',
                enabled_tools=['execute_code', *tools],
            )
            assert result.get('status') == 'success', result
            return result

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


if __name__ == '__main__':
    main()
