"""Hermes 1.0.4 的 execute_code 适配。授权按执行上下文隔离，不改全局工具白名单。"""

from contextlib import contextmanager
from contextvars import ContextVar
import copy
from functools import wraps
import json
from pathlib import Path
from threading import RLock


@contextmanager
def phone_scope(host, registry, entries, fallback=None, metadata_provider=None):
    scope = host._hermes_phone_scope
    token = scope.set((registry, entries, fallback, metadata_provider))
    try:
        yield
    finally:
        scope.reset(token)


def _granted(host, names):
    active = host._hermes_phone_scope.get()
    if not active or not names:
        return {}
    registry, entries, fallback = active[:3]
    if names is fallback:
        return {}
    return {name: entry for name, entry in entries.items()
            if name in names and entry.toolset == 'phone' and name != 'phone_diagnostics'
            and name.startswith('phone_') and registry.get_entry(name) is entry}


def _metadata_groups(metadata_provider):
    """调用元数据提供器并只保留结构安全的 namespace/actions；失败不影响授权。"""
    if not callable(metadata_provider):
        return {}
    try:
        raw = metadata_provider()
    except Exception:
        return {}
    if not isinstance(raw, dict):
        return {}
    if raw.get('version') == 1 and isinstance(raw.get('groups'), dict):
        raw = raw['groups']
    groups = {}
    for name, item in raw.items():
        if not isinstance(name, str) or not isinstance(item, dict):
            continue
        namespace = item.get('namespace')
        actions = item.get('actions')
        if not isinstance(namespace, str) or not namespace.strip():
            continue
        if not isinstance(actions, (dict, list, tuple)):
            continue
        try:
            groups[name] = {
                'namespace': namespace,
                'actions': copy.deepcopy(actions),
            }
        except Exception:
            continue
    return groups


def _schemas_for_entries(entries, metadata):
    """为沙箱复制 schema 并附加每个工具的 sdk 元数据，绝不回写注册表。"""
    schemas = []
    for registered_name, entry in entries.items():
        schema = getattr(entry, 'schema', None)
        if not isinstance(schema, dict):
            continue
        decorated = copy.deepcopy(schema)
        meta = metadata.get(registered_name)
        if meta is None and isinstance(decorated.get('name'), str):
            meta = metadata.get(decorated['name'])
        if meta is not None:
            decorated['sdk'] = {
                'namespace': meta['namespace'],
                'actions': copy.deepcopy(meta['actions']),
            }
        schemas.append(decorated)
    return schemas


def _schema_signature(entries, metadata_provider):
    metadata = _metadata_groups(metadata_provider)
    schemas = _schemas_for_entries(entries, metadata)
    ordered = sorted(schemas, key=lambda item: str(item.get('name', '')))
    return json.dumps(
        ordered,
        ensure_ascii=False,
        sort_keys=True,
        separators=(',', ':'),
        default=str,
    )


def _active_metadata_provider(host):
    active = host._hermes_phone_scope.get()
    if not active or len(active) < 4:
        return None
    return active[3]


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
        metadata = _metadata_groups(_active_metadata_provider(host))
        schemas = _schemas_for_entries(entries, metadata)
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


def register_code(ctx, handlers, enabled=lambda: True, metadata_provider=None, **options):
    """只把本插件拥有且当前会话可调用的工具交给官方内核。"""
    for alias in ('schema_metadata_provider', 'schema_metadata', 'schema_provider'):
        if alias in options:
            if metadata_provider is not None:
                raise TypeError('metadata_provider 重复指定')
            metadata_provider = options.pop(alias)
    if options:
        unexpected = next(iter(options))
        raise TypeError(f'register_code() got an unexpected keyword argument {unexpected!r}')
    signatures = {}
    signature_lock = RLock()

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
        signature = _schema_signature(entries, metadata_provider)
        with signature_lock:
            previous = signatures.get(session_id)
            refresh = previous is not None and previous != signature
        updated_args = {**args, 'code': code}
        if refresh:
            # 同一会话内 phone schema/sdk 元数据变化后不能复用旧内核。
            updated_args['reset'] = True
        with phone_scope(host, registry, entries, schemas._last_resolved_tool_names, metadata_provider):
            result = next_call(updated_args)
        with signature_lock:
            signatures[session_id] = signature
        return result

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
