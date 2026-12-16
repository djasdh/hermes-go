"""Hermes 原生手机插件入口。

部署到 ``$HERMES_HOME/plugins/hermes-phone/`` 后由 Hermes 调用 ``register(ctx)``：
先把生命周期钩子交给 ``PhoneLifecycle.register(ctx)``，再从
``hermes_mcp.phone.TOOLS`` 动态注册与 Kotlin 清单一致的 16 个工具（排除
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
)

__all__ = ["register"]


def register(ctx: Any, *, lifecycle: Any = None) -> None:
    """注册手机插件工具；``lifecycle`` 仅供独立测试注入假实现。"""
    if lifecycle is None:
        # 延迟到注册时导入：未部署生命周期层时插件模块本身仍可被检查和单测。
        from hermes_mcp.lifecycle import PhoneLifecycle

        lifecycle = PhoneLifecycle()

    # 生命周期层负责会话/任务归属、清理钩子和设备适配，插件只调用公开接口。
    lifecycle.register(ctx)

    for raw_name, registered_name, description, parameters in iter_phone_tools():
        schema = hermes_schema(registered_name, description, parameters)
        ctx.register_tool(
            name=registered_name,
            toolset=TOOLSET,
            schema=schema,
            handler=make_handler(lifecycle, raw_name),
            description=description,
            default_platforms=DEFAULT_PLATFORMS,
        )
