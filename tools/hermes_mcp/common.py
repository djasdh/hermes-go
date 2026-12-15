"""公共类型与参数校验工具。

本模块只依赖 Python 标准库，供各工具分组、后端与 stdio 服务端共用。
"""

from __future__ import annotations

import json
import math
import re
from datetime import datetime, timedelta, timezone
from functools import lru_cache
from typing import Any
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

__all__ = ["ToolError", "check_timezone_match", "prepare_schema", "validate_schema"]

_TZ_OFFSET_RE = re.compile(r"^([+-])(\d{2}):(\d{2})$")

# 参数与 schema 允许的最大嵌套深度，避免递归过深或循环结构拖垮进程。
MAX_DEPTH = 32

# 缓存已校验的 schema 定义：同一 schema 对象只完整遍历检查一次。
_SCHEMA_CACHE: dict[int, Any] = {}
_SCHEMA_CACHE_LIMIT = 256

# 一次性正则匹配危险控制字符、非字符与双向控制符，避免逐字符 Python 循环。
_BAD_UNICODE_RE = re.compile(
    "["
    "\x00-\x08\x0b\x0c\x0e-\x1f\x7f-\x9f"
    "\ufdd0-\ufdef\ufffe\uffff"
    "\U0001fffe\U0001ffff\U0002fffe\U0002ffff"
    "\U0003fffe\U0003ffff\U0004fffe\U0004ffff"
    "\U0005fffe\U0005ffff\U0006fffe\U0006ffff"
    "\U0007fffe\U0007ffff\U0008fffe\U0008ffff"
    "\U0009fffe\U0009ffff\U000afffe\U000affff"
    "\U000bfffe\U000bffff\U000cfffe\U000cffff"
    "\U000dfffe\U000dffff\U000efffe\U000effff"
    "\U000ffffe\U000fffff\U0010fffe\U0010ffff"
    "\u202a-\u202e\u2066-\u2069"
    "]"
)


class ToolError(Exception):
    """可透传给 MCP 调用方的受信工具错误。"""

    def __init__(
        self,
        code: str,
        message: str,
        effect: str = "none",
        details: dict[str, Any] | None = None,
    ) -> None:
        super().__init__(message)
        self.code = code
        self.message = message
        self.effect = effect
        self.details = details


def _invalid_arguments(reason: str, path: str = "$") -> ToolError:
    message = f"参数校验失败：{reason}"
    if path and path != "$":
        message += f"（位置：{path}）"
    return ToolError(
        "INVALID_ARGUMENT",
        message,
        "none",
        {"path": path, "reason": reason},
    )


def _invalid_schema(reason: str = "工具参数模式无效") -> ToolError:
    return ToolError("INTERNAL_ERROR", reason, "none")


def check_timezone_match(parsed: datetime, tz_name: str) -> None:
    """校验带时区 time 的 UTC 偏移与 timezone 在该时刻的偏移一致。

    按真实 instant 用 ``astimezone`` 转换：IANA 夏令时、春季不存在的时间、
    秋季重复的 1:30（fold）都能按 UTC 时刻正确判定；直接对本地表示取
    ``ZoneInfo.utcoffset`` 会把这两种 DST 边界判反。边界日期转换溢出时
    统一转为 INVALID_ARGUMENT，不让内部异常泄露为 INTERNAL_ERROR。
    """
    if tz_name in ("UTC", "Etc/UTC", "Z"):
        target: timezone | ZoneInfo = timezone.utc
    else:
        match = _TZ_OFFSET_RE.fullmatch(tz_name)
        if match is not None:
            sign = 1 if match.group(1) == "+" else -1
            target = timezone(
                sign * timedelta(hours=int(match.group(2)), minutes=int(match.group(3)))
            )
        else:
            try:
                target = ZoneInfo(tz_name)
            except (ZoneInfoNotFoundError, ValueError):
                raise _invalid_arguments("timezone 不是合法时区") from None
    try:
        expected = parsed.astimezone(target).utcoffset()
    except (OverflowError, ValueError, OSError):
        raise _invalid_arguments("timezone 与 time 的组合超出可校验的时间范围") from None
    if parsed.utcoffset() != expected:
        raise _invalid_arguments("timezone 与 time 的时区偏移不一致")


def _bad_unicode_reason(text: str) -> str | None:
    """检查不适合进入工具参数的 Unicode 文本。

    JSON 文本可以携带转义的孤立代理项、非字符或控制字符；这些内容无法安全
    编码为 UTF-8，或可能造成终端/界面控制字符注入。这里统一拒绝。
    """
    try:
        text.encode("utf-8", "strict")
    except UnicodeEncodeError:
        return "包含未配对的代理项或非法 Unicode"
    if _BAD_UNICODE_RE.search(text) is not None:
        return "包含不允许的控制字符或非法 Unicode"
    return None


def _safe_path_key(path: str, key: str) -> str:
    """生成不包含原始危险字符的字段路径。"""
    if re.fullmatch(r"[A-Za-z_][A-Za-z0-9_-]{0,63}", key):
        return f"{path}.{key}"
    escaped = json.dumps(key, ensure_ascii=True)
    if len(escaped) > 82:
        escaped = escaped[:79] + '..."'
    return f"{path}[{escaped}]"


def _check_value(value: Any, path: str, depth: int) -> None:
    """递归检查 JSON 值本身的结构安全性（不依赖 schema）。"""
    if depth > MAX_DEPTH:
        raise _invalid_arguments("参数嵌套层级过深", path)

    if value is None or isinstance(value, bool):
        return
    if isinstance(value, str):
        reason = _bad_unicode_reason(value)
        if reason is not None:
            raise _invalid_arguments(reason, path)
        return
    if isinstance(value, int):
        return
    if isinstance(value, float):
        if not math.isfinite(value):
            raise _invalid_arguments("不允许 NaN 或无穷大", path)
        return
    if isinstance(value, list):
        for index, item in enumerate(value):
            _check_value(item, f"{path}[{index}]", depth + 1)
        return
    if isinstance(value, dict):
        for key, item in value.items():
            if not isinstance(key, str):
                raise _invalid_arguments("对象的字段名必须是字符串", path)
            reason = _bad_unicode_reason(key)
            if reason is not None:
                # 不把问题字段名拼入错误消息，避免再次产生非法 Unicode。
                raise _invalid_arguments(f"字段名{reason}", path)
            _check_value(item, _safe_path_key(path, key), depth + 1)
        return
    raise _invalid_arguments("包含不支持的 JSON 值类型", path)


def _check_schema(schema: Any, path: str, depth: int) -> None:
    """检查本校验器支持的 schema 关键字结构是否合法。"""
    if depth > MAX_DEPTH:
        raise _invalid_schema("工具参数模式嵌套层级过深")
    if isinstance(schema, bool):
        return
    if not isinstance(schema, dict):
        raise _invalid_schema()

    # schema 整体的 JSON 安全性与 Unicode 合法性由 validate_schema 根级统一检查；
    # 递归这里只检查关键字结构，避免对大 schema 反复扫描子树。
    if "type" in schema:
        schema_type = schema["type"]
        if isinstance(schema_type, str):
            type_names = [schema_type]
        elif isinstance(schema_type, list) and schema_type and all(
            isinstance(item, str) for item in schema_type
        ):
            type_names = schema_type
        else:
            raise _invalid_schema()
        for type_name in type_names:
            if type_name not in {
                "string",
                "integer",
                "number",
                "array",
                "object",
                "boolean",
                "null",
            }:
                raise _invalid_schema()

    if "enum" in schema and not isinstance(schema["enum"], list):
        raise _invalid_schema()

    if "required" in schema:
        required = schema["required"]
        if not isinstance(required, list) or not all(isinstance(item, str) for item in required):
            raise _invalid_schema()

    if "properties" in schema:
        properties = schema["properties"]
        if not isinstance(properties, dict):
            raise _invalid_schema()
        for key, sub_schema in properties.items():
            if not isinstance(key, str):
                raise _invalid_schema()
            _check_schema(sub_schema, f"{path}.properties", depth + 1)

    if "additionalProperties" in schema:
        additional = schema["additionalProperties"]
        if not isinstance(additional, bool):
            _check_schema(additional, f"{path}.additionalProperties", depth + 1)

    if "items" in schema:
        items = schema["items"]
        if isinstance(items, bool):
            pass
        elif isinstance(items, dict):
            _check_schema(items, f"{path}.items", depth + 1)
        elif isinstance(items, list):
            for sub_schema in items:
                _check_schema(sub_schema, f"{path}.items", depth + 1)
        else:
            raise _invalid_schema()

    for keyword in ("minItems", "maxItems", "minLength", "maxLength"):
        if keyword in schema:
            bound = schema[keyword]
            if isinstance(bound, bool) or not isinstance(bound, int) or bound < 0:
                raise _invalid_schema()

    for keyword in ("minimum", "maximum"):
        if keyword in schema:
            bound = schema[keyword]
            if (
                isinstance(bound, bool)
                or not isinstance(bound, (int, float))
                or not math.isfinite(bound)
            ):
                raise _invalid_schema()

    if "pattern" in schema:
        pattern = schema["pattern"]
        if not isinstance(pattern, str):
            raise _invalid_schema()
        try:
            _compiled_pattern(pattern)
        except re.error:
            raise _invalid_schema() from None

    if "uniqueItems" in schema and not isinstance(schema["uniqueItems"], bool):
        raise _invalid_schema()

    for keyword in ("oneOf", "anyOf"):
        if keyword in schema:
            branches = schema[keyword]
            if not isinstance(branches, list) or not branches:
                raise _invalid_schema()
            for branch in branches:
                _check_schema(branch, f"{path}.{keyword}", depth + 1)


@lru_cache(maxsize=256)
def _compiled_pattern(pattern: str) -> re.Pattern[str]:
    return re.compile(pattern)


def _type_matches(value: Any, type_name: str) -> bool:
    if type_name == "null":
        return value is None
    if type_name == "boolean":
        return isinstance(value, bool)
    if type_name == "string":
        return isinstance(value, str)
    if type_name == "integer":
        return isinstance(value, int) and not isinstance(value, bool)
    if type_name == "number":
        return (
            isinstance(value, (int, float))
            and not isinstance(value, bool)
            and (not isinstance(value, float) or math.isfinite(value))
        )
    if type_name == "array":
        return isinstance(value, list)
    if type_name == "object":
        return isinstance(value, dict)
    return False


def _json_equal(left: Any, right: Any) -> bool:
    """按 JSON 语义比较，显式区分布尔与数字。"""
    if isinstance(left, bool) or isinstance(right, bool):
        return isinstance(left, bool) and isinstance(right, bool) and left == right
    if isinstance(left, (int, float)) and isinstance(right, (int, float)):
        return left == right
    if left is None or right is None:
        return left is None and right is None
    if isinstance(left, str) and isinstance(right, str):
        return left == right
    if isinstance(left, list) and isinstance(right, list):
        return len(left) == len(right) and all(
            _json_equal(a, b) for a, b in zip(left, right)
        )
    if isinstance(left, dict) and isinstance(right, dict):
        if len(left) != len(right) or left.keys() != right.keys():
            return False
        return all(_json_equal(left[key], right[key]) for key in left)
    return False


def _canonical_json(value: Any) -> tuple[Any, ...]:
    """生成可哈希的规范化表示，用于 uniqueItems 去重。"""
    if value is None:
        return ("null",)
    if isinstance(value, bool):
        return ("boolean", value)
    if isinstance(value, (int, float)):
        return ("number", value)
    if isinstance(value, str):
        return ("string", value)
    if isinstance(value, list):
        return ("array", tuple(_canonical_json(item) for item in value))
    if isinstance(value, dict):
        return (
            "object",
            tuple((key, _canonical_json(value[key])) for key in sorted(value)),
        )
    raise _invalid_arguments("包含不支持的 JSON 值类型")


def _match(value: Any, schema: Any, path: str, depth: int) -> tuple[str, str] | None:
    """返回 (位置, 原因)；匹配时返回 None。schema 已预先检查。"""
    if depth > MAX_DEPTH:
        return path, "参数嵌套层级过深"
    if isinstance(schema, bool):
        return None if schema else (path, "不允许此值")

    if "type" in schema:
        schema_type = schema["type"]
        type_names = [schema_type] if isinstance(schema_type, str) else schema_type
        if not any(_type_matches(value, type_name) for type_name in type_names):
            return path, "类型不匹配（应为 " + "/".join(type_names) + "）"

    if "enum" in schema:
        if not any(_json_equal(value, candidate) for candidate in schema["enum"]):
            return path, "值不在允许的枚举范围内"

    if "const" in schema and not _json_equal(value, schema["const"]):
        return path, "值不符合常量约束"

    if isinstance(value, str):
        if "minLength" in schema and len(value) < schema["minLength"]:
            return path, f"文本长度不能小于 {schema['minLength']}"
        if "maxLength" in schema and len(value) > schema["maxLength"]:
            return path, f"文本长度不能大于 {schema['maxLength']}"
        if "pattern" in schema:
            if _compiled_pattern(schema["pattern"]).search(value) is None:
                return path, "文本格式不符合要求"

    if (
        isinstance(value, (int, float))
        and not isinstance(value, bool)
        and math.isfinite(value)
    ):
        if "minimum" in schema and value < schema["minimum"]:
            return path, f"数值不能小于 {schema['minimum']}"
        if "maximum" in schema and value > schema["maximum"]:
            return path, f"数值不能大于 {schema['maximum']}"

    if isinstance(value, list):
        if "minItems" in schema and len(value) < schema["minItems"]:
            return path, f"数组元素不能少于 {schema['minItems']} 个"
        if "maxItems" in schema and len(value) > schema["maxItems"]:
            return path, f"数组元素不能多于 {schema['maxItems']} 个"
        if "items" in schema:
            items_schema = schema["items"]
            if isinstance(items_schema, dict) or isinstance(items_schema, bool):
                for index, item in enumerate(value):
                    failure = _match(
                        item, items_schema, f"{path}[{index}]", depth + 1
                    )
                    if failure is not None:
                        return failure
            else:
                # 元组形式（items 为列表）虽非本任务重点，也按 JSON Schema 基础语义处理。
                for index, item in enumerate(value):
                    if index < len(items_schema):
                        failure = _match(
                            item, items_schema[index], f"{path}[{index}]", depth + 1
                        )
                        if failure is not None:
                            return failure
        if schema.get("uniqueItems") is True:
            seen: set[tuple[Any, ...]] = set()
            for index, item in enumerate(value):
                canonical = _canonical_json(item)
                if canonical in seen:
                    return f"{path}[{index}]", "数组元素必须唯一"
                seen.add(canonical)

    if isinstance(value, dict):
        if "required" in schema:
            for key in schema["required"]:
                if key not in value:
                    child_path = _safe_path_key(path, key)
                    safe_key = key.encode("unicode_escape").decode("ascii")[:80]
                    return child_path, f"缺少必填字段：{safe_key}"

        properties = schema.get("properties", {})
        if isinstance(properties, dict):
            for key, sub_schema in properties.items():
                if key in value:
                    failure = _match(
                        value[key], sub_schema, _safe_path_key(path, key), depth + 1
                    )
                    if failure is not None:
                        return failure

        if "additionalProperties" in schema:
            additional = schema["additionalProperties"]
            known = set(properties) if isinstance(properties, dict) else set()
            extras = [key for key in value if key not in known]
            if additional is False and extras:
                child_path = _safe_path_key(path, extras[0])
                safe_key = extras[0].encode("unicode_escape").decode("ascii")[:80]
                return child_path, f"包含未知字段：{safe_key}"
            if isinstance(additional, dict):
                for key in extras:
                    failure = _match(
                        value[key],
                        additional,
                        _safe_path_key(path, key),
                        depth + 1,
                    )
                    if failure is not None:
                        return failure

    if "oneOf" in schema:
        matches = sum(
            1
            for branch in schema["oneOf"]
            if _match(value, branch, path, depth + 1) is None
        )
        if matches != 1:
            return path, "必须且只能匹配 oneOf 中的一个模式"

    if "anyOf" in schema:
        if not any(
            _match(value, branch, path, depth + 1) is None
            for branch in schema["anyOf"]
        ):
            return path, "不匹配 anyOf 中的任一模式"

    return None


def prepare_schema(schema: Any) -> Any:
    """校验并缓存 schema 定义；同一 schema 对象只完整遍历一次。"""
    key = id(schema)
    if _SCHEMA_CACHE.get(key) is schema:
        return schema
    try:
        _check_value(schema, "$", 0)
        _check_schema(schema, "$", 0)
    except ToolError:
        raise _invalid_schema() from None
    if len(_SCHEMA_CACHE) >= _SCHEMA_CACHE_LIMIT:
        _SCHEMA_CACHE.clear()
    _SCHEMA_CACHE[key] = schema
    return schema


def validate_schema(value: Any, schema: Any) -> None:
    """按支持的 JSON Schema 子集校验参数。

    校验失败抛出 ToolError（code 为 INVALID_ARGUMENT 或 INTERNAL_ERROR）。
    支持的关键字：type、enum、const、required、additionalProperties、
    properties、items、minItems、maxItems、minLength、maxLength、minimum、
    maximum、oneOf、anyOf、pattern、uniqueItems。
    """
    prepare_schema(schema)
    _check_value(value, "$", 0)
    failure = _match(value, schema, "$", 0)
    if failure is not None:
        path, reason = failure
        raise _invalid_arguments(reason, path)
