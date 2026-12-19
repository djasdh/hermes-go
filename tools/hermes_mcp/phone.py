"""Android 手机工具（V1）的定义与严格参数校验。

只依赖 Python 标准库；真实生产适配在 :mod:`hermes_mcp.device`。
"""

from __future__ import annotations

import copy
import re
from datetime import date, datetime
from typing import Any

from . import (
    phone_annotation,
    phone_audio,
    phone_calendar_list,
    phone_contacts,
    phone_embedding,
    phone_index,
    phone_media,
    phone_models,
    phone_notifications,
    phone_permissions,
    phone_resources,
    phone_search,
    phone_vectors,
    phone_video,
    phone_vision,
)
from .common import ToolError, validate_schema

_GROUP_MODULES = (
    phone_media,
    phone_video,
    phone_audio,
    phone_contacts,
    phone_calendar_list,
    phone_notifications,
    phone_embedding,
    phone_vectors,
    phone_vision,
    phone_annotation,
    phone_resources,
    phone_search,
    phone_models,
    phone_permissions,
    phone_index,
)

_DISPLAYS = ("main", "background")
_DIRECTIONS = ("up", "down", "left", "right")
_KEYS = ("back", "home", "recents", "notifications")
_NAV_MODES = ("drive", "transit", "walk", "ride")
_SETTINGS_PAGES = (
    "home",
    "wifi",
    "bluetooth",
    "mobile_network",
    "airplane",
    "display",
    "sound",
    "battery",
    "location",
    "date",
    "language",
    "storage",
    "nfc",
    "app_notifications",
)
_INTENT_KINDS = (
    "alarm",
    "timer",
    "calendar",
    "dial",
    "sms_draft",
    "share",
    "navigate",
    "settings",
)
_MASCOT_ACTIONS = ("show", "hide", "live", "ask", "status", "collapse")
_MASCOT_MOODS = ("idle", "working", "thinking", "waiting", "happy")
_MASCOT_MAX_CHOICES = 12
_MASCOT_CHOICE_MAX = 120
_DIAGNOSTIC_SECTIONS = ("summary", "evidence", "app_errors", "engine", "failure", "voice")
_OBSERVATION_PATTERN = r"^[sb][1-9][0-9]*$"
_DATE_PATTERN = r"^\d{4}-\d{2}-\d{2}$"
_PHONE_RE = re.compile(r"^\+?[0-9][0-9 ()\-]{1,30}$")
_INT_MAX = 2147483647
_MAX_STEPS = 30
_MAX_TEXT = 2000
_MAX_BG_TEXT = 500
_MAX_TOTAL_TEXT = 65536
_MAX_DEPTH = 8
_MAX_COND_ITEMS = 30
_MAX_CONDITIONS = 256
_MAX_TIMEOUT = 60000


def _invalid(message: str) -> ToolError:
    return ToolError("INVALID_ARGUMENT", message, effect="none")


def _schema(value: Any, schema: dict[str, Any]) -> None:
    try:
        validate_schema(value, schema)
    except ToolError as exc:
        if exc.code == "invalid_schema":
            raise
        raise ToolError("INVALID_ARGUMENT", exc.message, effect="none", details=exc.details) from None


def _utf16_len(value: str) -> int:
    return len(value.encode("utf-16-le", "surrogatepass")) // 2


def _non_blank(value: Any, field: str) -> str:
    if not isinstance(value, str):
        raise _invalid(f"{field} 必须是字符串")
    text = value.strip()
    if not text:
        raise _invalid(f"{field} 不能为空")
    return text


def _text(value: Any, field: str) -> str:
    if not isinstance(value, str):
        raise _invalid(f"{field} 必须是字符串")
    return value


_OBS: dict[str, Any] = {
    "type": "string",
    "minLength": 2,
    "maxLength": 64,
    "pattern": _OBSERVATION_PATTERN,
    "description": "观测编号 sN/bN",
}
# 单层 schema：递归子节点只声明为 object/描述，实际结构由 validate 递归严格校验。
_SELECTOR: dict[str, Any] = {
    "type": "object",
    "description": "选择器：observation+id，或 text/description/view_id/role/index（可带 in）",
    "properties": {
        "observation": _OBS,
        "id": {"type": "integer", "minimum": 1, "maximum": _INT_MAX},
        "text": {"type": "string", "minLength": 1, "maxLength": 300},
        "description": {"type": "string", "minLength": 1, "maxLength": 300},
        "view_id": {"type": "string", "minLength": 1, "maxLength": 300},
        "role": {"type": "string", "minLength": 1, "maxLength": 64},
        "index": {"type": "integer", "minimum": 0, "maximum": _INT_MAX},
        "in": {"type": "object", "description": "嵌套选择器"},
    },
    "additionalProperties": False,
}
_CONDITION: dict[str, Any] = {
    "type": "object",
    "description": "条件：exists/gone/app/changed/text_equals/any/all 中恰好一个",
    "properties": {
        "exists": {"type": "object", "description": "选择器"},
        "gone": {"type": "object", "description": "选择器"},
        "app": {"type": "string", "minLength": 1, "maxLength": 512},
        "changed": {"const": True},
        "text_equals": {
            "type": "object",
            "properties": {
                "on": {"type": "object", "description": "选择器"},
                "text": {"type": "string", "maxLength": _MAX_TEXT},
            },
            "required": ["on", "text"],
            "additionalProperties": False,
        },
        "any": {
            "type": "array",
            "minItems": 1,
            "maxItems": _MAX_COND_ITEMS,
            "items": {"type": "object", "description": "嵌套条件"},
        },
        "all": {
            "type": "array",
            "minItems": 1,
            "maxItems": _MAX_COND_ITEMS,
            "items": {"type": "object", "description": "嵌套条件"},
        },
    },
    "oneOf": [
        {"required": ["exists"]},
        {"required": ["gone"]},
        {"required": ["app"]},
        {"required": ["changed"]},
        {"required": ["text_equals"]},
        {"required": ["any"]},
        {"required": ["all"]},
    ],
    "additionalProperties": False,
}
_STEP: dict[str, Any] = {
    "type": "object",
    "description": "步骤；按 do 选择字段，详细语义由 validate 严格校验",
    "properties": {
        "do": {
            "type": "string",
            "enum": ["open", "tap", "type", "scroll", "key", "wait", "collect", "read"],
        },
        "on": _SELECTOR,
        "app": {"type": "string", "minLength": 1, "maxLength": 512},
        "url": {"type": "string", "minLength": 1, "maxLength": 2048},
        "text": {"type": "string", "maxLength": _MAX_TEXT},
        "long": {"type": "boolean"},
        "submit": {"type": "boolean"},
        "direction": {"type": "string", "enum": list(_DIRECTIONS)},
        "key": {"type": "string", "enum": list(_KEYS)},
        "until": {
            "anyOf": [
                {"type": "string", "maxLength": _MAX_TEXT},
                {"type": "object", "description": "wait 条件"},
            ]
        },
        "max_pages": {"type": "integer", "minimum": 1, "maximum": 30},
        "expect": _CONDITION,
        "optional": {"type": "boolean"},
        "timeout_ms": {"type": "integer", "minimum": 1, "maximum": _MAX_TIMEOUT},
    },
    "required": ["do"],
    "additionalProperties": False,
}
_RUN_SCHEMA: dict[str, Any] = {
    "type": "object",
    "properties": {
        "display": {"type": "string", "enum": list(_DISPLAYS), "description": "默认 main"},
        "steps": {
            "type": "array",
            "minItems": 1,
            "maxItems": _MAX_STEPS,
            "items": _STEP,
            "description": "最多 30 步",
        },
        "timeout_ms": {"type": "integer", "minimum": 1, "maximum": _MAX_TIMEOUT},
    },
    "required": ["steps"],
    "additionalProperties": False,
}


def _tool(description: str, properties: dict[str, Any], required: list[str] | None = None, **extra: Any) -> tuple[str, dict[str, Any]]:
    schema: dict[str, Any] = {
        "type": "object",
        "properties": properties,
        "additionalProperties": False,
    }
    if required:
        schema["required"] = required
    schema.update(extra)
    return description, schema


_DISPLAY = {"type": "string", "enum": list(_DISPLAYS)}
_DIRECTION = {"type": "string", "enum": list(_DIRECTIONS)}

TOOLS: dict[str, tuple[str, dict[str, Any]]] = {
    "apps": _tool(
        "列出这台手机上能打开的应用（名称与包名），可按名称或包名筛选并分页。",
        {
            "query": {"type": "string", "minLength": 1, "maxLength": 512, "description": "按名称或包名筛选"},
            "limit": {"type": "integer", "minimum": 1, "maximum": 500, "description": "默认 100"},
            "offset": {"type": "integer", "minimum": 0, "description": "默认 0"},
        },
    ),
    "open": _tool(
        "尝试打开应用或链接（app 与 url 二选一），保留原生确认与限制。",
        {
            "app": {"type": "string", "minLength": 1, "maxLength": 512},
            "url": {"type": "string", "minLength": 1, "maxLength": 2048},
            "display": _DISPLAY,
        },
        oneOf=[{"required": ["app"]}, {"required": ["url"]}],
    ),
    "intent": _tool(
        "用系统意图处理 alarm/timer/calendar/dial/sms_draft/share/navigate/settings；禁止跨 kind 字段。",
        {
            "kind": {"type": "string", "enum": list(_INTENT_KINDS)},
            "hour": {"type": "integer", "minimum": 0, "maximum": 23},
            "minute": {"type": "integer", "minimum": 0, "maximum": 59},
            "days": {
                "type": "array",
                "minItems": 1,
                "maxItems": 7,
                "uniqueItems": True,
                "items": {"type": "integer", "minimum": 1, "maximum": 7},
            },
            "seconds": {"type": "integer", "minimum": 1, "maximum": 86400},
            "message": {"type": "string", "minLength": 1, "maxLength": 500},
            "title": {"type": "string", "minLength": 1, "maxLength": 500},
            "begin": {"type": "string", "minLength": 1, "maxLength": 64},
            "end": {"type": "string", "minLength": 1, "maxLength": 64},
            "all_day": {"type": "boolean"},
            "location": {"type": "string", "minLength": 1, "maxLength": 500},
            "description": {"type": "string", "minLength": 1, "maxLength": 2000},
            "number": {"type": "string", "minLength": 2, "maxLength": 32},
            "text": {"type": "string", "minLength": 1, "maxLength": 2000},
            "app": {"type": "string", "minLength": 1, "maxLength": 255},
            "destination": {"type": "string", "minLength": 1, "maxLength": 500},
            "lat": {"type": "number", "minimum": -90, "maximum": 90},
            "lng": {"type": "number", "minimum": -180, "maximum": 180},
            "mode": {"type": "string", "enum": list(_NAV_MODES)},
            "map": {"type": "string", "enum": ["amap", "baidu"]},
            "page": {"type": "string", "enum": list(_SETTINGS_PAGES)},
        },
        ["kind"],
        oneOf=[
            {"properties": {"kind": {"const": "alarm"}}, "required": ["kind", "hour", "minute"]},
            {"properties": {"kind": {"const": "timer"}}, "required": ["kind", "seconds"]},
            {"properties": {"kind": {"const": "calendar"}}, "required": ["kind", "title", "begin"]},
            {"properties": {"kind": {"const": "dial"}}, "required": ["kind", "number"]},
            {"properties": {"kind": {"const": "sms_draft"}}, "required": ["kind", "text"]},
            {"properties": {"kind": {"const": "share"}}, "required": ["kind", "text"]},
            {"properties": {"kind": {"const": "navigate"}}, "required": ["kind"]},
            {"properties": {"kind": {"const": "settings"}}, "required": ["kind", "page"]},
        ],
    ),
    "calendar_list": _tool(
        "按手机时区只读查询 Android 日历，最多 31 天、50 条；需要原生日历读取权限。",
        {
            "start_date": {"type": "string", "minLength": 10, "maxLength": 10, "pattern": _DATE_PATTERN},
            "end_date": {"type": "string", "minLength": 10, "maxLength": 10, "pattern": _DATE_PATTERN},
        },
        ["start_date", "end_date"],
    ),
    "mascot": _tool(
        "本机 Hermes 吉祥物：show 显示/召唤，hide 隐藏，正文自动同步，live 更新实时文本与进度，"
        "ask 反问用户并等待选项/输入/多选回答，status 查询，collapse 收起气泡。"
        "无手机操控任务时也可主动召唤；授权与反问优先保持。只能展示本机固定文案与结构，不执行任意命令。",
        {
            "action": {"type": "string", "enum": list(_MASCOT_ACTIONS)},
            "text": {"type": "string", "maxLength": 2000, "description": "show/live 的正文"},
            "mood": {"type": "string", "enum": list(_MASCOT_MOODS)},
            "percent": {"type": "integer", "minimum": 0, "maximum": 100},
            "question": {"type": "string", "maxLength": 500},
            "choices": {
                "type": "array",
                "minItems": 1,
                "maxItems": _MASCOT_MAX_CHOICES,
                "uniqueItems": True,
                "items": {"type": "string", "minLength": 1, "maxLength": _MASCOT_CHOICE_MAX},
            },
            "free_form": {"type": "boolean"},
            "multi_select": {"type": "boolean"},
            "timeout_ms": {"type": "integer", "minimum": 1000, "maximum": 600000},
        },
        ["action"],
    ),
    "notify": _tool(
        "给用户发一条手机通知。",
        {
            "title": {"type": "string", "minLength": 1, "maxLength": 200},
            "text": {"type": "string", "minLength": 1, "maxLength": 2000},
        },
        ["title", "text"],
    ),
    "clipboard": _tool(
        "读写系统剪贴板：read 读取；write 并带 text 写入；一次只能做一项。",
        {
            "action": {"type": "string", "enum": ["read", "write"]},
            "text": {"type": "string", "maxLength": 100000},
        },
        ["action"],
    ),
    "screen": _tool(
        "读屏幕：mode=tree（默认）/image/both，detail 附坐标；后台屏用 display=background。",
        {
            "display": _DISPLAY,
            "mode": {"type": "string", "enum": ["tree", "image", "both"]},
            "detail": {"type": "boolean"},
        },
    ),
    "tap": _tool(
        "点击或长按指定观测里的元素编号；过期与确认由原生执行。",
        {
            "observation": _OBS,
            "id": {"type": "integer", "minimum": 1, "maximum": _INT_MAX},
            "long": {"type": "boolean"},
        },
        ["observation", "id"],
    ),
    "tap_xy": _tool(
        "按实际返回截图像素坐标操作（tap/long/swipe），不重新读屏定位。",
        {
            "observation": _OBS,
            "x": {"type": "integer", "minimum": 0},
            "y": {"type": "integer", "minimum": 0},
            "action": {"type": "string", "enum": ["tap", "long", "swipe"]},
            "x2": {"type": "integer", "minimum": 0},
            "y2": {"type": "integer", "minimum": 0},
            "duration_ms": {"type": "integer", "minimum": 100, "maximum": 2000},
        },
        ["observation", "x", "y"],
    ),
    "type": _tool(
        "输入文字（替换原内容）。observation 与 id 配对定位输入框，或都省略输入当前焦点；submit 提交。",
        {
            "observation": _OBS,
            "id": {"type": "integer", "minimum": 1, "maximum": _INT_MAX},
            "text": {"type": "string", "maxLength": _MAX_TEXT},
            "submit": {"type": "boolean"},
            "display": _DISPLAY,
        },
        ["text"],
    ),
    "scroll": _tool(
        "滚动屏幕。observation 与 id 配对滚动列表；都省略时按 display 滚动主列表。",
        {
            "direction": _DIRECTION,
            "display": _DISPLAY,
            "observation": _OBS,
            "id": {"type": "integer", "minimum": 1, "maximum": _INT_MAX},
        },
        ["direction"],
    ),
    "key": _tool(
        "按系统键（back/home/recents/notifications）。",
        {
            "key": {"type": "string", "enum": list(_KEYS)},
            "display": _DISPLAY,
        },
        ["key"],
    ),
    "collect": _tool(
        "只读自动滚动列表收集条目（按文字去重），最多 30 页。",
        {
            "observation": _OBS,
            "list": {"type": "integer", "minimum": 1, "maximum": _INT_MAX},
            "max_pages": {"type": "integer", "minimum": 1, "maximum": 30},
            "until": {"type": "string", "minLength": 1, "maxLength": _MAX_TEXT},
        },
        ["observation", "list"],
    ),
    "run": (
        "执行最多 30 步计划。每步 do=open/tap/type/scroll/key/wait/collect/read；"
        "selector 用 observation+id 或 text/description/view_id/role/in/index，scroll 用 direction，"
        "条件用 exists/gone/app/changed/text_equals/any/all；未知结果不自动重试。",
        _RUN_SCHEMA,
    ),
    "handoff": _tool(
        "把手机交给用户处理验证、支付或没把握的步骤；原生等待与确认保持权威。",
        {
            "reason": {"type": "string", "minLength": 1, "maxLength": 2000},
            "display": _DISPLAY,
            "timeout_ms": {"type": "integer", "minimum": 1, "maximum": 600000},
        },
        ["reason"],
    ),
    "android_shell": _tool(
        "执行一次本机 Android sh 命令（需独立开启 Shizuku/ADB，每条原生确认）。",
        {
            "command": {"type": "string", "minLength": 1, "maxLength": 2048},
            "timeout_ms": {"type": "integer", "minimum": 100, "maximum": 60000},
        },
        ["command"],
    ),
    "diagnostics": _tool(
        "读取本机 App 白名单诊断段，每次一段、最多 16KiB。",
        {
            "section": {"type": "string", "enum": list(_DIAGNOSTIC_SECTIONS)},
            "refresh": {"type": "boolean"},
        },
    ),
}


for _group_module in _GROUP_MODULES:
    TOOLS[_group_module.TOOL_NAME] = (
        _group_module.DESCRIPTION,
        _group_module.PARAMETERS,
    )

GROUP_SPECS: dict[str, dict[str, Any]] = {
    _module.TOOL_NAME: _module.SPEC for _module in _GROUP_MODULES
}
GROUP_TOOLS = frozenset(GROUP_SPECS)
GROUP_NAMESPACES = {
    _module.TOOL_NAME: _module.NAMESPACE for _module in _GROUP_MODULES
}
GROUP_ACTIONS = {
    _module.TOOL_NAME: tuple(_module.ACTIONS) if _module.ACTIONS else ("search",)
    for _module in _GROUP_MODULES
}
_GROUP_VALIDATORS = {
    _module.TOOL_NAME: _module.validate_group for _module in _GROUP_MODULES
}


def action_side_effect(name: str, args: Any) -> str | None:
    """返回新分组动作的副作用类别：read/write；旧工具返回 None。"""
    spec = GROUP_SPECS.get(name)
    if spec is None:
        return None
    if name == "search":
        return "read"
    action = args.get("action") if isinstance(args, dict) else None
    if name == "calendar_list" and action is None:
        return "read"
    actions = spec.get("actions") or {}
    item = actions.get(action)
    if not isinstance(item, dict):
        return None
    side_effect = item.get("side_effect")
    return side_effect if side_effect in ("read", "write") else None


def is_write_action(name: str, args: Any) -> bool:
    return action_side_effect(name, args) == "write"


def _check_selector(value: Any, prefix: str, depth: int = 1) -> None:
    if not isinstance(value, dict):
        raise _invalid("selector 必须是对象")
    if depth > _MAX_DEPTH:
        raise _invalid("selector 嵌套过深")
    _schema(value, _SELECTOR)
    has_numbered = "observation" in value or "id" in value
    if has_numbered:
        if set(value) - {"observation", "id"} or not {"observation", "id"} <= set(value):
            raise _invalid("observation 与 id 必须成对且不能与字面选择器混用")
        if not str(value["observation"]).startswith(prefix):
            raise _invalid("selector 的 observation 不属于 run 的 display 屏幕")
        return
    if not any(key in value for key in ("text", "description", "view_id", "role")):
        raise _invalid("selector 至少需要 text、description、view_id、role 之一")
    if "in" in value:
        child = value["in"]
        if not isinstance(child, dict):
            raise _invalid("selector.in 必须是对象")
        _check_selector(child, prefix, depth + 1)


def _check_condition(value: Any, prefix: str, depth: int, counter: list[int], path: str) -> None:
    if not isinstance(value, dict):
        raise _invalid(f"{path} 必须是对象")
    if depth > _MAX_DEPTH:
        raise _invalid(f"{path} 嵌套过深")
    counter[0] += 1
    if counter[0] > _MAX_CONDITIONS:
        raise _invalid("条件数量超过上限")
    _schema(value, _CONDITION)
    operator = next(iter(value))
    argument = value[operator]
    if operator in ("exists", "gone"):
        _check_selector(argument, prefix)
    elif operator == "text_equals":
        _check_selector(argument["on"], prefix)
    elif operator in ("any", "all"):
        for index, child in enumerate(argument):
            _check_condition(child, prefix, depth + 1, counter, f"{path}.{operator}[{index}]")


def _validate_run(args: dict[str, Any]) -> dict[str, Any]:
    display = args.get("display", "main")
    steps = args["steps"]
    result = copy.deepcopy(args)
    result["display"] = display
    prefix = "b" if display == "background" else "s"
    conditions = [0]
    total_text = [0]

    def count_text(value: Any) -> None:
        if isinstance(value, str):
            total_text[0] += _utf16_len(value)
        elif isinstance(value, list):
            for item in value:
                count_text(item)
        elif isinstance(value, dict):
            for item in value.values():
                count_text(item)

    for index, step in enumerate(steps):
        path = f"steps[{index}]"
        action = step["do"]
        allowed = {"do", "expect", "optional", "timeout_ms"}
        if action == "open":
            allowed |= {"app", "url"}
            if ("app" in step) == ("url" in step):
                raise _invalid(f"{path}.open 需要 app 或 url 二选一")
        elif action == "tap":
            allowed |= {"on", "long"}
            if "on" not in step:
                raise _invalid(f"{path}.tap 需要 on")
            _check_selector(step["on"], prefix)
        elif action == "type":
            allowed |= {"on", "text", "submit"}
            if "text" not in step:
                raise _invalid(f"{path}.type 需要 text")
            if "on" in step:
                _check_selector(step["on"], prefix)
            text = step["text"]
            if display == "background":
                if _utf16_len(text) > _MAX_BG_TEXT:
                    raise _invalid(f"{path}.text 超过后台屏 500 字符上限")
            elif _utf16_len(text) > _MAX_TEXT:
                raise _invalid(f"{path}.text 超过 2000 字符上限")
        elif action == "scroll":
            allowed |= {"on", "direction"}
            if "direction" not in step:
                raise _invalid(f"{path}.scroll 需要 direction")
            if "on" in step:
                _check_selector(step["on"], prefix)
        elif action == "key":
            allowed |= {"key"}
            if "key" not in step:
                raise _invalid(f"{path}.key 需要 key")
        elif action == "wait":
            allowed |= {"until"}
            if not isinstance(step.get("until"), dict):
                raise _invalid(f"{path}.wait 需要条件对象")
            _check_condition(step["until"], prefix, 1, conditions, f"{path}.until")
        elif action == "collect":
            allowed |= {"on", "max_pages", "until"}
            if "on" not in step:
                raise _invalid(f"{path}.collect 需要 on")
            _check_selector(step["on"], prefix)
            if "until" in step and not isinstance(step["until"], str):
                raise _invalid(f"{path}.collect.until 必须是字符串")
        elif action == "read":
            pass
        else:
            raise _invalid(f"{path}.do 不支持：{action}")
        unknown = set(step) - allowed
        if unknown:
            raise _invalid(f"{path} 不接受字段：{', '.join(sorted(unknown))}")
        if "expect" in step:
            _check_condition(step["expect"], prefix, 1, conditions, f"{path}.expect")
        count_text(step)
    if total_text[0] > _MAX_TOTAL_TEXT:
        raise _invalid("run 总文字量超过上限")
    return result


def _parse_phone(value: Any, field: str) -> str:
    if not isinstance(value, str):
        raise _invalid(f"{field} 必须是字符串")
    text = value.strip()
    if not _PHONE_RE.fullmatch(text):
        raise _invalid(f"{field} 只能包含数字、+、-、空格和括号且长度有效")
    return text.replace(" ", "")


def _parse_time(value: str) -> tuple[str, datetime]:
    text = value.strip()
    if not text:
        raise _invalid("时间不能为空")
    try:
        parsed = datetime.fromisoformat(text.replace(" ", "T"))
    except ValueError:
        try:
            day = date.fromisoformat(text)
        except ValueError:
            raise _invalid(f"无法解析时间：{value}") from None
        parsed = datetime(day.year, day.month, day.day)
    return ("aware" if parsed.tzinfo is not None else "local", parsed)


_INTENT_ALLOWED = {
    "alarm": {"kind", "hour", "minute", "days", "message"},
    "timer": {"kind", "seconds", "message"},
    "calendar": {"kind", "title", "begin", "end", "all_day", "location", "description"},
    "dial": {"kind", "number"},
    "sms_draft": {"kind", "text", "number"},
    "share": {"kind", "text", "app"},
    "navigate": {"kind", "destination", "lat", "lng", "mode", "map"},
    "settings": {"kind", "page", "app"},
}


def _validate_intent(args: dict[str, Any]) -> dict[str, Any]:
    kind = args["kind"]
    unknown = sorted(set(args) - _INTENT_ALLOWED[kind])
    if unknown:
        raise _invalid(f"intent {kind} 不接受字段：{', '.join(unknown)}")
    result: dict[str, Any] = {"kind": kind}
    if kind == "alarm":
        if "hour" not in args or "minute" not in args:
            raise _invalid("alarm 需要 hour 和 minute")
        result["hour"] = args["hour"]
        result["minute"] = args["minute"]
        if "days" in args:
            result["days"] = list(args["days"])
        if "message" in args:
            result["message"] = _non_blank(args["message"], "message")
    elif kind == "timer":
        result["seconds"] = args["seconds"]
        if "message" in args:
            result["message"] = _non_blank(args["message"], "message")
    elif kind == "calendar":
        result["title"] = _non_blank(args["title"], "title")
        begin = _non_blank(args["begin"], "begin")
        begin_kind, begin_value = _parse_time(begin)
        result["begin"] = begin
        if "end" in args:
            end = _non_blank(args["end"], "end")
            end_kind, end_value = _parse_time(end)
            if begin_kind != end_kind:
                raise _invalid("begin 与 end 的时区格式不兼容")
            if end_value <= begin_value:
                raise _invalid("end 必须晚于 begin")
            result["end"] = end
        for field in ("all_day", "location", "description"):
            if field in args:
                result[field] = args[field] if field == "all_day" else _non_blank(args[field], field)
    elif kind == "dial":
        result["number"] = _parse_phone(args["number"], "number")
    elif kind == "sms_draft":
        result["text"] = _non_blank(args["text"], "text")
        if "number" in args:
            result["number"] = _parse_phone(args["number"], "number")
    elif kind == "share":
        result["text"] = _non_blank(args["text"], "text")
        if "app" in args:
            result["app"] = _non_blank(args["app"], "app")
    elif kind == "navigate":
        has_dest = "destination" in args
        has_lat = "lat" in args
        has_lng = "lng" in args
        if has_lat != has_lng:
            raise _invalid("lat 和 lng 必须一起提供")
        if has_dest and has_lat:
            raise _invalid("navigate 的 destination 与 lat/lng 只能二选一")
        if not has_dest and not (has_lat and has_lng):
            raise _invalid("navigate 需要 destination，或者 lat+lng")
        if has_dest:
            result["destination"] = _non_blank(args["destination"], "destination")
        if has_lat:
            result["lat"] = args["lat"]
            result["lng"] = args["lng"]
        result["mode"] = args.get("mode", "drive")
        if "map" in args:
            result["map"] = args["map"]
    else:
        result["page"] = args["page"]
        if result["page"] == "app_notifications":
            result["app"] = _non_blank(args.get("app"), "app")
        elif "app" in args:
            raise _invalid("settings 的 app 只能用于 app_notifications")
    return result


def _mascot(args: dict[str, Any]) -> dict[str, Any]:
    """校验 phone_mascot 的按动作字段、文本上限与选项/输入/多选组合。"""
    action = args["action"]
    allowed = {
        "show": {"action", "text", "mood"},
        "hide": {"action"},
        "live": {"action", "text", "mood", "percent"},
        "ask": {"action", "question", "choices", "free_form", "multi_select", "timeout_ms"},
        "status": {"action"},
        "collapse": {"action"},
    }[action]
    unknown = sorted(set(args) - allowed)
    if unknown:
        raise _invalid(f"mascot {action} 不接受字段：{', '.join(unknown)}")
    result: dict[str, Any] = {"action": action}

    def bounded_text(field: str, limit: int, *, allow_newline: bool) -> str:
        value = args[field]
        if not isinstance(value, str):
            raise _invalid(f"{field} 必须是字符串")
        text = value.strip()
        if not text:
            raise _invalid(f"{field} 不能为空")
        if "\x00" in text:
            raise _invalid(f"{field} 不能包含 NUL")
        if not allow_newline and any(char in "\r\n" for char in text):
            raise _invalid(f"{field} 必须是单行文本")
        if _utf16_len(text) > limit:
            raise _invalid(f"{field} 超过 {limit} 字符上限")
        return text

    if "mood" in args:
        if args["mood"] not in _MASCOT_MOODS:
            raise _invalid("mood 只能是 idle/working/thinking/waiting/happy")
        result["mood"] = args["mood"]
    if action in ("show", "live"):
        if action != "show" and "text" not in args:
            raise _invalid(f"mascot {action} 需要 text")
        if "text" in args:
            result["text"] = bounded_text("text", 2000, allow_newline=True)
        if action == "live" and "percent" in args:
            percent = args["percent"]
            if isinstance(percent, bool) or not isinstance(percent, int) or not 0 <= percent <= 100:
                raise _invalid("percent 必须是 0–100 的整数")
            result["percent"] = percent
        return result
    if action == "ask":
        question = bounded_text("question", 500, allow_newline=True)
        result["question"] = question
        raw_choices = args.get("choices")
        choices: list[str] = []
        if raw_choices is not None:
            if not isinstance(raw_choices, list) or not (1 <= len(raw_choices) <= _MASCOT_MAX_CHOICES):
                raise _invalid(f"choices 需要 1–{_MASCOT_MAX_CHOICES} 个选项")
            for item in raw_choices:
                if not isinstance(item, str):
                    raise _invalid("choices 的每一项必须是字符串")
                choice = item.strip()
                if not choice or "\x00" in choice or any(char in "\r\n" for char in choice):
                    raise _invalid("choices 的每一项必须是非空单行字符串")
                if _utf16_len(choice) > _MASCOT_CHOICE_MAX:
                    raise _invalid(f"choices 的每一项最多 {_MASCOT_CHOICE_MAX} 字符")
                if choice in choices:
                    raise _invalid("choices 不能有重复选项")
                choices.append(choice)
        multi = args.get("multi_select", False)
        if not isinstance(multi, bool):
            raise _invalid("multi_select 必须是布尔值")
        free_form = args.get("free_form", not choices)
        if not isinstance(free_form, bool):
            raise _invalid("free_form 必须是布尔值")
        if not choices and not free_form:
            raise _invalid("没有选项时必须允许输入（free_form 不能为 false）")
        if multi and not choices:
            raise _invalid("multi_select 需要 choices")
        if multi and free_form:
            raise _invalid("multi_select 不能与 free_form 同时开启")
        timeout = args.get("timeout_ms", 120000)
        if isinstance(timeout, bool) or not isinstance(timeout, int) or not 1000 <= timeout <= 600000:
            raise _invalid("timeout_ms 必须是 1000–600000 的整数")
        if choices:
            result["choices"] = choices
        result["free_form"] = free_form
        result["multi_select"] = multi
        result["timeout_ms"] = timeout
        return result
    return result


def validate(name: str, args: Any) -> dict[str, Any]:
    """按严格单层 schema 与递归语义校验返回规范化参数。"""

    entry = TOOLS.get(name)
    if entry is None:
        raise ToolError("UNKNOWN_TOOL", f"未知的手机工具：{name}", effect="none")
    _schema(args, entry[1])
    if not isinstance(args, dict):
        raise _invalid("参数必须是对象")

    group_validator = _GROUP_VALIDATORS.get(name)
    if group_validator is not None:
        return group_validator(args)
    if name == "apps":
        result = {"limit": args.get("limit", 100), "offset": args.get("offset", 0)}
        if "query" in args:
            result["query"] = _non_blank(args["query"], "query")
        return result
    if name == "open":
        display = args.get("display", "main")
        if "app" in args:
            return {"app": _non_blank(args["app"], "app"), "display": display}
        if display == "background":
            raise _invalid("后台屏只能用 app 打开应用")
        return {"url": _non_blank(args["url"], "url"), "display": display}
    if name == "mascot":
        return _mascot(args)
    if name == "intent":
        return _validate_intent(args)
    if name == "calendar_list":
        try:
            start = date.fromisoformat(args["start_date"])
            end = date.fromisoformat(args["end_date"])
        except ValueError:
            raise _invalid("日期必须是有效的 YYYY-MM-DD") from None
        delta = (end - start).days
        if not 1 <= delta <= 31:
            raise _invalid("日期范围需要 1–31 天（end_date 不包含）")
        return {"start_date": args["start_date"], "end_date": args["end_date"]}
    if name == "notify":
        return {
            "title": _non_blank(args["title"], "title"),
            "text": _non_blank(args["text"], "text"),
        }
    if name == "clipboard":
        if args["action"] == "read":
            if "text" in args:
                raise _invalid("clipboard read 不接受 text")
            return {"action": "read"}
        if "text" not in args:
            raise _invalid("clipboard write 需要 text")
        return {"action": "write", "text": _text(args["text"], "text")}
    if name == "screen":
        return {
            "display": args.get("display", "main"),
            "mode": args.get("mode", "tree"),
            "detail": bool(args.get("detail", False)),
        }
    if name == "tap":
        return {
            "observation": args["observation"],
            "id": args["id"],
            "long": bool(args.get("long", False)),
        }
    if name == "tap_xy":
        action = args.get("action", "tap")
        if action == "swipe":
            if "x2" not in args or "y2" not in args:
                raise _invalid("swipe 需要 x2 和 y2")
            return {
                "observation": args["observation"],
                "x": args["x"],
                "y": args["y"],
                "action": action,
                "x2": args["x2"],
                "y2": args["y2"],
                "duration_ms": args.get("duration_ms", 400),
            }
        if any(key in args for key in ("x2", "y2", "duration_ms")):
            raise _invalid("x2、y2 与 duration_ms 只用于 swipe")
        return {
            "observation": args["observation"],
            "x": args["x"],
            "y": args["y"],
            "action": action,
        }
    if name == "type":
        observation = args.get("observation")
        element_id = args.get("id")
        if (observation is None) != (element_id is None):
            raise _invalid("observation 与 id 必须成对提供，或都省略")
        text = _text(args["text"], "text")
        submit = bool(args.get("submit", False))
        if observation is not None:
            prefix = "background" if str(observation).startswith("b") else "main"
            if "display" in args and args["display"] != prefix:
                raise _invalid("display 与 observation 的屏幕前缀不一致")
        else:
            prefix = args.get("display", "main")
        limit = _MAX_BG_TEXT if prefix == "background" else _MAX_TEXT
        if _utf16_len(text) > limit:
            if prefix == "background":
                raise _invalid("后台屏输入文字最多 500 个 UTF-16 单元")
            raise _invalid("输入文字最多 2000 个 UTF-16 单元")
        result = {"text": text, "submit": submit, "display": prefix}
        if observation is not None:
            result.update({"observation": observation, "id": element_id})
        return result
    if name == "scroll":
        has_obs = "observation" in args
        has_id = "id" in args
        if has_obs != has_id:
            raise _invalid("observation 与 id 必须成对提供，或都省略")
        display = args.get("display", "main")
        if has_obs:
            prefix = "background" if str(args["observation"]).startswith("b") else "main"
            if "display" in args and display != prefix:
                raise _invalid("display 与 observation 的屏幕前缀不一致")
            display = prefix
        result = {"direction": args["direction"], "display": display}
        if has_obs:
            result["observation"] = args["observation"]
            result["id"] = args["id"]
        return result
    if name == "key":
        return {"key": args["key"], "display": args.get("display", "main")}
    if name == "collect":
        result = {
            "observation": args["observation"],
            "list": args["list"],
            "max_pages": args.get("max_pages", 10),
        }
        if "until" in args:
            result["until"] = _non_blank(args["until"], "until")
        return result
    if name == "run":
        return _validate_run(args)
    if name == "handoff":
        result = {"reason": _non_blank(args["reason"], "reason"), "display": args.get("display", "main")}
        if "timeout_ms" in args:
            result["timeout_ms"] = args["timeout_ms"]
        return result
    if name == "android_shell":
        command = _text(args["command"], "command")
        if not command.strip():
            raise _invalid("command 不能为空")
        if len(command.encode("utf-8")) > 2048:
            raise _invalid("command 的 UTF-8 长度不能超过 2048 字节")
        for char in command:
            code = ord(char)
            if (
                (code < 32 and char not in "\n\r\t")
                or 0x7F <= code <= 0x9F
                or code == 0x061C
                or 0x200E <= code <= 0x200F
                or 0x202A <= code <= 0x202E
                or 0x2066 <= code <= 0x2069
            ):
                raise _invalid("command 包含不允许的控制或双向格式字符")
        return {"command": command, "timeout_ms": args.get("timeout_ms", 30000)}
    if name == "diagnostics":
        return {"section": args.get("section", "summary"), "refresh": bool(args.get("refresh", True))}
    raise ToolError("UNKNOWN_TOOL", f"未知的手机工具：{name}", effect="none")


__all__ = [
    "TOOLS",
    "GROUP_SPECS",
    "GROUP_TOOLS",
    "GROUP_NAMESPACES",
    "GROUP_ACTIONS",
    "action_side_effect",
    "is_write_action",
    "validate",
]
