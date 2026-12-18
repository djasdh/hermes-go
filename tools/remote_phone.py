"""远端 Hermes 插件：只经当前会话请求手机端执行。"""

from contextvars import ContextVar
import copy
import json
import re
import secrets
from threading import RLock

from hermes_cli.config import read_user_config_raw
from tools.registry import no_cache_check_fn, registry


@no_cache_check_fn
def enabled():
    # Webapp 已创建的会话会保留旧工具集。使用配置文件中的显式选择，
    # 同时约束列表和已缓存的 handler；未配置时遵循插件的 cli 默认值。
    config = read_user_config_raw()
    if 'phone' in ((config.get('agent') or {}).get('disabled_toolsets') or []):
        return False
    known = (config.get('known_plugin_toolsets') or {}).get('cli') or []
    selected = (config.get('platform_toolsets') or {}).get('cli') or []
    return 'phone' not in known or 'phone' in selected


def _validate_sdk(raw):
    if not isinstance(raw, dict) or set(raw) != {'version', 'groups'}:
        raise ValueError('手机工具 sdk 元数据无效')
    if isinstance(raw['version'], bool) or raw['version'] != 1:
        raise ValueError('手机工具 sdk 元数据版本不支持')
    groups = raw['groups']
    if not isinstance(groups, dict) or len(groups) > 256:
        raise ValueError('手机工具 sdk 分组无效')
    result = {}
    for name, item in groups.items():
        if (not isinstance(name, str) or not re.fullmatch(r'phone_[a-z][a-z0-9_]{0,57}', name)
                or name == 'phone_diagnostics'):
            raise ValueError('手机工具 sdk 分组名称无效')
        if not isinstance(item, dict) or set(item) != {'namespace', 'actions'}:
            raise ValueError('手机工具 sdk 分组字段无效')
        namespace = item['namespace']
        if (not isinstance(namespace, str)
                or not re.fullmatch(r'[a-z][a-z0-9_]{0,63}', namespace)):
            raise ValueError('手机工具 sdk 命名空间无效')
        actions = item['actions']
        if not isinstance(actions, (dict, list)) or len(actions) > 256:
            raise ValueError('手机工具 sdk 动作列表无效')
        result[name] = {'namespace': namespace, 'actions': copy.deepcopy(actions)}
    return result


def register(ctx):
    registrations = {}
    sdk_groups = {}
    lock = RLock()
    caller = ContextVar('phone_caller', default=None)

    def middleware(tool_name, args, next_call, session_id='', turn_id='', tool_call_id='', **kwargs):
        token = caller.set((session_id, turn_id, tool_call_id))
        try:
            return next_call(args)
        finally:
            caller.reset(token)

    def handler_for(name, schema):
        def handle(args, **kwargs):
            with lock:
                current = registrations.get(name)
            if not current or current[0] != schema or not enabled():
                return json.dumps({'success': False, 'error': {
                    'code': 'DISABLED', 'message': '手机工具已关闭', 'effect': 'none'}})
            session, turn, call = caller.get() or (kwargs.get('session_id'), None, None)
            if session:
                try:
                    result = ctx.request_client(session, 'phone.call', {
                        'name': name, 'args': args, 'turn': turn or '',
                        'call': call or secrets.token_hex(16),
                    }, timeout=600)
                    if isinstance(result, (str, dict)):
                        return result
                except Exception:
                    # 断链后设备可能已经执行；绝不重发或回退到服务器设备。
                    pass
            return json.dumps({'success': False, 'error': {
                'code': 'DEVICE_UNAVAILABLE', 'message': '未收到当前会话的手机回执', 'effect': 'possible'}})
        return handle

    def install(schema):
        name = schema['name']
        if registry.get_entry(name) is not None:
            raise ValueError('该名称已由其他插件注册')
        handler = handler_for(name, schema)
        handle = ctx.register_tool(name=name, toolset='phone', schema=schema, description=schema['description'],
                                   default_platforms=('cli',), check_fn=enabled, handler=handler)
        if handle is None:
            raise ValueError('手机工具名称冲突')
        registrations[name] = (schema, handle, handler)

    def replace(desired):
        for name, (schema, handle, _) in list(registrations.items()):
            if desired.get(name) != schema:
                handle.dispose()
                del registrations[name]
        for name, schema in desired.items():
            if name not in registrations:
                install(schema)

    def schema_metadata():
        with lock:
            return {
                name: copy.deepcopy(item)
                for name, item in sdk_groups.items()
                if name in registrations
            }

    def sync(params, **kwargs):
        tools = params.get('tools')
        if not isinstance(tools, list) or len(tools) > 256 or len(json.dumps(tools, ensure_ascii=False).encode()) > 524288:
            raise ValueError('手机工具清单无效')
        if isinstance(params, dict) and 'sdk' in params:
            next_sdk = _validate_sdk(params['sdk'])
        else:
            next_sdk = {}
        if len(json.dumps(next_sdk, ensure_ascii=False).encode()) > 524288:
            raise ValueError('手机工具元数据过大')
        desired = {}
        for schema in tools:
            if not isinstance(schema, dict) or set(schema) != {'name', 'description', 'parameters'}:
                raise ValueError('手机工具定义无效')
            name = schema['name']
            if (not isinstance(name, str) or not re.fullmatch(r'phone_[a-z][a-z0-9_]{0,57}', name)
                    or name == 'phone_diagnostics' or name in desired
                    or not isinstance(schema['description'], str) or not schema['description'].strip()
                    or not isinstance(schema['parameters'], dict) or schema['parameters'].get('type') != 'object'
                    or not isinstance(schema['parameters'].get('properties', {}), dict)):
                raise ValueError('手机工具定义无效')
            desired[name] = schema
        with lock:
            previous = {key: entry[0] for key, entry in registrations.items()}
            previous_sdk = copy.deepcopy(sdk_groups)
            try:
                replace(desired)
                sdk_groups.clear()
                sdk_groups.update(next_sdk)
            except Exception:
                replace(previous)
                sdk_groups.clear()
                sdk_groups.update(previous_sdk)
                raise
        return {'count': len(desired)}

    ctx.register_middleware('tool_execution', middleware)
    ctx.register_rpc('catalog', sync)
    if hasattr(ctx, 'register_system_prompt_section'):
        from .code_bridge import register_code

        def handlers():
            with lock:
                return {name: item[2] for name, item in registrations.items()}

        register_code(ctx, handlers, enabled, metadata_provider=schema_metadata)
