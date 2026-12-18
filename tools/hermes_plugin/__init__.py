"""Hermes 原生手机插件入口。

部署到 ``$HERMES_HOME/plugins/hermes-phone/`` 后由 Hermes 调用 ``register(ctx)``：
先把生命周期钩子交给 ``PhoneLifecycle.register(ctx)``，再从
``hermes_mcp.phone.TOOLS`` 动态注册与 Kotlin 清单一致的 17 个工具（排除
``diagnostics``），统一加 ``phone_`` 前缀并归入 ``phone`` 工具集。
"""

from __future__ import annotations

from typing import Any

from .phone_tools import (
    DEFAULT_PLATFORMS,
    TOOLSET,
    hermes_schema,
    iter_phone_tools,
    make_handler,
    schema_metadata,
)

__all__ = ["register", "render_manifest"]


def render_manifest(template: str) -> str:
    """根据统一注册表向清单模板追加 ``provides_tools`` 列表。

    已有的顶层 ``provides_tools`` 块会被替换，保证重复渲染幂等，并阻止手工清单
    与工具定义漂移。
    """
    if not isinstance(template, str):
        raise TypeError("template 必须是字符串")
    kept: list[str] = []
    skipping = False
    for line in template.splitlines():
        if skipping:
            if not line.strip() or line[:1] in (" ", "\t"):
                continue
            skipping = False
        if line.startswith("provides_tools:"):
            skipping = True
            continue
        kept.append(line)
    while kept and not kept[-1].strip():
        kept.pop()
    kept.append("provides_tools:")
    kept.extend(
        f"  - {registered_name}"
        for _raw_name, registered_name, _description, _parameters in iter_phone_tools()
    )
    return "\n".join(kept) + "\n"


def register(ctx: Any, *, lifecycle: Any = None) -> None:
    """注册手机插件工具；``lifecycle`` 仅供独立测试注入假实现。"""
    if lifecycle is None:
        # 延迟到注册时导入：未部署生命周期层时插件模块本身仍可被检查和单测。
        from hermes_mcp.lifecycle import PhoneLifecycle

        lifecycle = PhoneLifecycle()

    # 生命周期层负责会话/任务归属、清理钩子和设备适配，插件只调用公开接口。
    lifecycle.register(ctx)

    handlers = {}
    for raw_name, registered_name, description, parameters in iter_phone_tools():
        schema = hermes_schema(registered_name, description, parameters)
        handlers[registered_name] = make_handler(lifecycle, raw_name)
        ctx.register_tool(
            name=registered_name,
            toolset=TOOLSET,
            schema=schema,
            handler=handlers[registered_name],
            description=description,
            default_platforms=DEFAULT_PLATFORMS,
        )
    if hasattr(ctx, 'register_system_prompt_section'):
        from .code_bridge import register_code
        register_code(ctx, lambda: handlers, metadata_provider=schema_metadata)
