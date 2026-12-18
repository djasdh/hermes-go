"""Hermes 1.0.4 的 execute_code 适配。授权按执行上下文隔离，不改全局工具白名单。"""

from contextlib import contextmanager
from contextvars import ContextVar
from functools import wraps
import json
from pathlib import Path
from threading import RLock


@contextmanager
def phone_scope(host, registry, entries, fallback=None):
    scope = host._hermes_phone_scope
    token = scope.set((registry, entries, fallback))
    try:
        yield
    finally:
        scope.reset(token)


def _granted(host, names):
    active = host._hermes_phone_scope.get()
    if not active or not names:
        return {}
    registry, entries, fallback = active
    if names is fallback:
        return {}
    return {name: entry for name, entry in entries.items()
            if name in names and entry.toolset == 'phone' and name != 'phone_diagnostics'
            and name.startswith('phone_') and registry.get_entry(name) is entry}


def install_adapter(host):
    lock = vars(host).setdefault('_hermes_phone_lock', RLock())
    with lock:
        _install_once(host)


def _install_once(host):
    # 同一进程可同时加载多个 Profile，各插件副本共享宿主上的 ContextVar。
    if hasattr(host, '_hermes_phone_scope'):
        return
    resolve = host._sandbox_tools_for
    generate = host.generate_hermes_tools_module

    @wraps(resolve)
    def sandbox_tools(enabled_tools):
        allowed = resolve(enabled_tools)
        return allowed.union(_granted(host, enabled_tools))

    @wraps(generate)
    def module(enabled_tools, transport='uds'):
        source = generate(enabled_tools, transport=transport)
        entries = _granted(host, enabled_tools)
        if not entries:
            return source
        # 官方持久连接断开时会自动重试一次。手机操作可能已生效，不能重发。
        if transport == 'uds':
            retry = '_attempts = 2 if os.environ.get("HERMES_RPC_PERSISTENT") == "1" else 1'
            if retry not in source:
                raise RuntimeError('无法确认 Hermes RPC 重发策略，请检查执行环境版本')
            source = source.replace(retry, retry.replace('2 if ', '2 if not tool_name.startswith("phone_") and '))
        sdk = Path(__file__).with_name('phone_sdk.py').read_text(encoding='utf-8')
        schemas = [entry.schema for entry in entries.values()]
        # 模型和手机提供的描述只作为 JSON 数据，不拼接成可执行源码。
        return source + f'''
import sys as _sys, types as _types
_phone_module = _types.ModuleType('hermes_phone')
_sys.modules['hermes_phone'] = _phone_module
exec({sdk!r}, _phone_module.__dict__)
_phone_module.phone = _phone_module.Phone(json.loads({json.dumps(schemas, ensure_ascii=False)!r}), _call)
'''

    host._hermes_phone_scope = ContextVar('hermes_phone_scope', default=None)
    host.generate_hermes_tools_module = module
    host._sandbox_tools_for = sandbox_tools


def register_code(ctx, handlers, enabled=lambda: True):
    """只把本插件拥有且当前会话可调用的工具交给官方内核。"""
    def middleware(tool_name, args, next_call, session_id='', **kwargs):
        if tool_name != 'execute_code' and not tool_name.startswith('phone_'):
            return next_call(args)
        # 导入执行器会触发工具发现，不能在插件发现线程里递归加载。
        from tools import code_execution_tool as host, schemas
        from tools.registry import registry

        if tool_name != 'execute_code':
            # 官方 RPC 返回单行 JSON；普通多模态工具调用仍保留原始 envelope。
            result = next_call(args)
            if (isinstance(result, dict) and tool_name.startswith('phone_')
                    and hasattr(host, '_hermes_phone_scope') and host._hermes_phone_scope.get()):
                return json.dumps(result, ensure_ascii=False)
            return result
        code = args.get('code')
        if not session_id or not isinstance(code, str) or not code.strip() or not enabled():
            return next_call(args)
        entries = {}
        for name, handler in handlers().items():
            entry = registry.get_entry(name)
            if entry and entry.handler is handler:
                entries[name] = entry
        if not entries:
            return next_call(args)
        install_adapter(host)
        # 加载本次内核生成的 RPC 模块。无授权时该模块不会创建 hermes_phone。
        if 'hermes_phone' in code:
            code = _bootstrap(code)
        with phone_scope(host, registry, entries, schemas._last_resolved_tool_names):
            return next_call({**args, 'code': code})

    ctx.register_middleware('tool_execution', middleware)
    ctx.register_system_prompt_section('hermes-phone-python',
        '手机工具启用时，execute_code 中可用 from hermes_phone import phone；'
        'phone.tools() 列出当前方法，phone.describe("apps") 查看参数，phone.apps() 返回数据字典。')


def _bootstrap(code):
    """保留模块文档和 future 导入的位置，避免影响普通脚本。"""
    import ast
    try:
        tree = ast.parse(code)
    except SyntaxError:
        return code
    line = 0
    for index, node in enumerate(tree.body):
        if (isinstance(node, ast.ImportFrom) and node.module == '__future__') or (
                not index and isinstance(node, ast.Expr) and isinstance(node.value, ast.Constant)
                and isinstance(node.value.value, str)):
            line = node.end_lineno
        else:
            break
    lines = code.splitlines(keepends=True)
    lines.insert(line, 'import hermes_tools as _hermes_phone_rpc\n')
    return ''.join(lines)
