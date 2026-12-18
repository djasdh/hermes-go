"""客户端每回合一个工作进程，复用本机校验、设备连接和回执格式。"""

import argparse
from importlib import import_module
from importlib.util import find_spec
import json
import signal
import sys


def _plugin():
    # APK 的 zip 内目录与开发目录名称不同。
    package = 'hermes-phone' if find_spec('hermes-phone') else 'hermes_plugin'
    return import_module(f'{package}.phone_tools')


def _catalog(plugin):
    payload = {
        'tools': [
            plugin.hermes_schema(name, description, parameters)
            for _raw, name, description, parameters in plugin.iter_phone_tools()
        ],
        'platforms': list(plugin.DEFAULT_PLATFORMS),
    }
    getter = getattr(plugin, 'sdk_catalog', None)
    if callable(getter):
        try:
            sdk = getter()
        except Exception:
            sdk = None
        if (
            isinstance(sdk, dict)
            and sdk.get('version') == 1
            and isinstance(sdk.get('groups'), dict)
            and sdk['groups']
        ):
            payload['sdk'] = sdk
    return payload


def main():
    parser = argparse.ArgumentParser(prog='hermes_mcp.remote_worker')
    parser.add_argument('--catalog', action='store_true', help='输出手机工具目录后退出，不连接设备')
    args = parser.parse_args()
    plugin = _plugin()
    if args.catalog:
        print(json.dumps(_catalog(plugin), ensure_ascii=False, allow_nan=False, separators=(',', ':')),
              flush=True)
        return

    from .lifecycle import PhoneLifecycle

    lifecycle = PhoneLifecycle()
    # 断链时中断阻塞的设备读，并通过 finally 发出回合结束围栏。
    def stop(*_):
        raise SystemExit(0)

    signal.signal(signal.SIGTERM, stop)
    handlers = {name: plugin.make_handler(lifecycle, raw) for raw, name, *_ in plugin.iter_phone_tools()}
    try:
        for line in sys.stdin:
            request = json.loads(line)
            handler = handlers.get(request['name'])
            if handler is None:
                reply = {'ok': False, 'error': '未开放该手机工具'}
            else:
                result = handler(request['args'], session_id=request['session'], turn_id=request['turn'],
                                 tool_call_id=request['call'])
                reply = {'ok': True, 'value': result}
            print(json.dumps(reply, ensure_ascii=False, allow_nan=False), flush=True)
    finally:
        lifecycle.close()


if __name__ == '__main__':
    main()
