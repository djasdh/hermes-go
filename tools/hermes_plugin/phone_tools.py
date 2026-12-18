"""Hermes 原生手机插件的工具桥接。

只复用 ``hermes_mcp.phone.TOOLS`` 的描述与严格 schema，不重写工具定义，
不经过 MCP，也不启动子进程。每次调用的校验、会话隔离与设备分发由
``PhoneLifecycle.call`` 负责。
"""

from __future__ import annotations

import base64
import binascii
import copy
import json
import logging
import re
from typing import Any, Callable, Iterator, Mapping

from hermes_mcp import phone
from hermes_mcp.common import ToolError

logger = logging.getLogger(__name__)

# Hermes 原生工具集与命名前缀。
TOOLSET = "phone"
TOOL_PREFIX = "phone_"

# diagnostics 仅用于 App 本机排障，不属于对模型开放的手机工具集。
EXCLUDED_TOOLS = frozenset({"diagnostics"})

# 本地 GUI 客户端（Desktop/TUI/CLI）在 Hermes 中统一走配置平台 "cli"：
# TUI gateway 的 _get_platform_tools(cfg, "cli") 与 gateway/session_policy.py
# 的 'acp' if source == 'acp' else 'cli' 都按 cli 解析，source=gui 只是会话来源标签。
# 因此这里只声明 cli，避免工具集默认出现在 Telegram 等消息平台。
DEFAULT_PLATFORMS = ("cli",)

_MIME_RE = re.compile(r"^image/[A-Za-z0-9.+-]+$")


def _encode_payload(payload: Mapping[str, Any]) -> str:
    """序列化为 Hermes 可安全传给模型的紧凑 JSON 文本。"""
    text = json.dumps(
        payload,
        ensure_ascii=False,
        allow_nan=False,
        separators=(",", ":"),
    )
    # 孤立代理项等非法 Unicode 不能进入模型上下文。
    text.encode("utf-8", "strict")
    return text


def _fixed_error(code: str, message: str, effect: str) -> str:
    return _encode_payload(
        {
            "success": False,
            "error": {
                "code": code,
                "message": message,
                "effect": effect,
            },
        }
    )


def _error_result(error: ToolError) -> str:
    """把受信 ToolError 投影为稳定错误回执；异常数据回退为通用错误。"""
    code = error.code if isinstance(error.code, str) and error.code else "INTERNAL_ERROR"
    message = (
        error.message
        if isinstance(error.message, str) and error.message
        else "工具执行失败"
    )
    effect = (
        error.effect
        if isinstance(error.effect, str) and error.effect
        else "none"
    )
    base: dict[str, Any] = {"code": code, "message": message, "effect": effect}
    payloads: list[dict[str, Any]] = []
    if error.details is not None:
        payloads.append(
            {"success": False, "error": {**base, "details": error.details}}
        )
    payloads.append({"success": False, "error": base})
    for payload in payloads:
        try:
            return _encode_payload(payload)
        except (TypeError, ValueError, RecursionError, UnicodeEncodeError):
            continue
    return _fixed_error("INTERNAL_ERROR", "工具执行失败", "possible")


def _image_url(image: Any) -> str:
    """校验 Backend.call 的图片回执并转为 Hermes 多模态 image_url。"""
    if not isinstance(image, Mapping) or image.get("type") != "image":
        raise ValueError("图片回执格式无效")
    data = image.get("data")
    mime_type = image.get("mimeType")
    if not isinstance(data, str) or not data or not data.isascii():
        raise ValueError("图片数据无效")
    if not isinstance(mime_type, str) or _MIME_RE.fullmatch(mime_type) is None:
        raise ValueError("图片 MIME 无效")
    try:
        base64.b64decode(data.encode("ascii"), validate=True)
    except (binascii.Error, ValueError):
        raise ValueError("图片 base64 无效") from None
    return f"data:{mime_type};base64,{data}"


def _multimodal_result(text: str, image: Any) -> dict[str, Any]:
    """构造 Hermes 官方多模态工具结果 envelope（registry 可接受形状）。"""
    return {
        "_multimodal": True,
        "content": [
            {"type": "text", "text": text},
            {"type": "image_url", "image_url": {"url": _image_url(image)}},
        ],
        "text_summary": text,
    }


def make_handler(lifecycle: Any, raw_name: str) -> Callable[..., Any]:
    """为原始无前缀手机工具名生成 Hermes 工具 handler。

    ``args`` 保持未归一化原样交给 lifecycle；``kwargs`` 原样转发，便于生命周期
    层读取会话上下文。任何异常都转为 JSON 错误字符串，不向模型泄露原始异常。
    """

    def handler(args: Any, **kwargs: Any) -> Any:
        try:
            outcome = lifecycle.call(raw_name, args, **kwargs)
        except ToolError as error:
            return _error_result(error)
        except Exception as error:  # noqa: BLE001 - 插件 handler 不得向 Hermes 抛异常
            logger.warning(
                "手机工具 %s 执行异常：%s", raw_name, type(error).__name__
            )
            return _fixed_error("INTERNAL_ERROR", "工具执行失败", "possible")

        try:
            if not isinstance(outcome, tuple) or len(outcome) != 2:
                raise ValueError("后端结果必须为 (data, image)")
            data, image = outcome
            if not isinstance(data, dict):
                raise ValueError("后端 data 必须是对象")
            text = _encode_payload({"success": True, "data": data})
            if image is None:
                return text
            return _multimodal_result(text, image)
        except Exception as error:  # noqa: BLE001 - 畸形回执不得泄露内容
            logger.warning(
                "手机工具 %s 返回结果无效：%s", raw_name, type(error).__name__
            )
            return _fixed_error("INTERNAL_ERROR", "工具执行失败", "possible")

    handler.__name__ = f"{TOOL_PREFIX}{raw_name}_handler"
    handler.__qualname__ = handler.__name__
    return handler


def iter_phone_tools() -> Iterator[tuple[str, str, str, dict[str, Any]]]:
    """动态产出 ``(原始名, 注册名, 描述, 参数 schema)``，复用现有工具定义。"""
    for raw_name, entry in phone.TOOLS.items():
        if raw_name in EXCLUDED_TOOLS:
            continue
        description, parameters = entry
        yield raw_name, f"{TOOL_PREFIX}{raw_name}", description, _copy_parameters(parameters)


def _copy_parameters(parameters: dict[str, Any]) -> dict[str, Any]:
    """复制参数 schema，防止注册表或调用方回写共享定义。"""
    return copy.deepcopy(parameters)


SDK_METADATA_VERSION = 1


def sdk_groups() -> dict[str, dict[str, Any]]:
    """从统一手机声明生成顶层 sdk.groups；不含权限或执行逻辑。"""
    from hermes_mcp import phone

    specs = getattr(phone, "GROUP_SPECS", None)
    if not isinstance(specs, dict):
        return {}
    groups: dict[str, dict[str, Any]] = {}
    for raw_name, spec in specs.items():
        if not isinstance(raw_name, str) or not isinstance(spec, dict):
            continue
        namespace = spec.get("namespace")
        actions = spec.get("actions")
        if not isinstance(namespace, str) or not namespace.strip():
            continue
        if not isinstance(actions, dict):
            continue
        try:
            normalized = json.loads(
                json.dumps(actions, ensure_ascii=False, allow_nan=False)
            )
        except (TypeError, ValueError):
            continue
        groups[f"{TOOL_PREFIX}{raw_name}"] = {
            "namespace": namespace,
            "actions": normalized,
        }
    return groups


def sdk_catalog() -> dict[str, Any] | None:
    """可选版本化目录元数据；没有分组声明时返回 None。"""
    groups = sdk_groups()
    if not groups:
        return None
    return {"version": SDK_METADATA_VERSION, "groups": groups}


def schema_metadata() -> dict[str, dict[str, Any]]:
    """供 code_bridge 使用的每工具 sdk:{namespace,actions} 映射。"""
    catalog = sdk_catalog()
    return copy.deepcopy(catalog["groups"]) if catalog is not None else {}


def hermes_schema(
    registered_name: str,
    description: str,
    parameters: dict[str, Any],
) -> dict[str, Any]:
    """转换成 Hermes ``ctx.register_tool(schema=...)`` 需要的结构。"""
    return {
        "name": registered_name,
        "description": description,
        "parameters": parameters,
    }
