"""手机对象分组声明的公共 schema 构造与严格校验辅助。

本模块只依赖 Python 标准库与 :mod:`hermes_mcp.common`，供各分组声明和
``phone.py`` 共用，不持有运行时状态。
"""

from __future__ import annotations

import copy
from typing import Any, Iterable, Mapping

from .common import ToolError, validate_schema

INT_MAX = 2_147_483_647


def invalid(message: str) -> ToolError:
    return ToolError("INVALID_ARGUMENT", message, effect="none")


def string(*, description: str = "", min_length: int = 1, max_length: int = 4096) -> dict[str, Any]:
    schema: dict[str, Any] = {
        "type": "string",
        "minLength": min_length,
        "maxLength": max_length,
    }
    if description:
        schema["description"] = description
    return schema


def enum(values: Iterable[str], *, description: str = "") -> dict[str, Any]:
    schema: dict[str, Any] = {"type": "string", "enum": list(values)}
    if description:
        schema["description"] = description
    return schema


def integer(*, minimum: int = 0, maximum: int = INT_MAX, description: str = "") -> dict[str, Any]:
    schema: dict[str, Any] = {"type": "integer", "minimum": minimum, "maximum": maximum}
    if description:
        schema["description"] = description
    return schema


def number(*, minimum: float = -1.0, maximum: float = 1.0, description: str = "") -> dict[str, Any]:
    schema: dict[str, Any] = {"type": "number", "minimum": minimum, "maximum": maximum}
    if description:
        schema["description"] = description
    return schema


def boolean(*, description: str = "") -> dict[str, Any]:
    schema: dict[str, Any] = {"type": "boolean"}
    if description:
        schema["description"] = description
    return schema


def string_array(
    *,
    description: str = "",
    min_items: int = 0,
    max_items: int = 100,
    item_max_length: int = 512,
    unique: bool = False,
) -> dict[str, Any]:
    schema: dict[str, Any] = {
        "type": "array",
        "minItems": min_items,
        "maxItems": max_items,
        "items": string(max_length=item_max_length),
    }
    if unique:
        schema["uniqueItems"] = True
    if description:
        schema["description"] = description
    return schema


# 手机资源快照：字符串 ref，或 {kind, ref, version} 对象；允许附带已读取元数据。
RESOURCE_SCHEMA: dict[str, Any] = {
    "description": "资源引用：字符串 ref，或 {kind, ref, version} 快照对象（可附带已读取元数据）",
    "oneOf": [
        {"type": "string", "minLength": 1, "maxLength": 1024},
        {
            "type": "object",
            "properties": {
                "kind": {"type": "string", "minLength": 1, "maxLength": 64},
                "ref": {"type": "string", "minLength": 1, "maxLength": 1024},
                "version": {"type": ["string", "null"], "maxLength": 1024},
            },
            "required": ["kind", "ref"],
        },
    ],
}

# 向量查询可以是资源引用、数值数组或快照对象。
VECTOR_VALUE_SCHEMA: dict[str, Any] = {
    "description": "向量引用（资源字符串/对象）或有界数值数组",
    "anyOf": [
        {"type": "string", "minLength": 1, "maxLength": 1024},
        {
            "type": "object",
            "minProperties": 1,
        },
        {
            "type": "array",
            "minItems": 1,
            "maxItems": 8192,
            "items": {"type": "number", "minimum": -1e9, "maximum": 1e9},
        },
    ],
}


def object_schema(properties: Mapping[str, Any], *, description: str = "") -> dict[str, Any]:
    schema: dict[str, Any] = {
        "type": "object",
        "properties": dict(properties),
        "additionalProperties": False,
    }
    if description:
        schema["description"] = description
    return schema


def validate(args: Any, schema: dict[str, Any]) -> dict[str, Any]:
    """按声明 schema 严格校验参数并返回原结构的深拷贝。"""
    validate_schema(args, schema)
    if not isinstance(args, dict):
        raise invalid("参数必须是对象")
    result = copy.deepcopy(args)
    _check_resource_values(result)
    return result


def _check_resource_value(value: Any, field: str) -> None:
    if isinstance(value, str):
        if not value.strip():
            raise invalid(f"{field} 不能为空")
        return
    if isinstance(value, dict):
        for key in ("kind", "ref"):
            item = value.get(key)
            if not isinstance(item, str) or not item.strip():
                raise invalid(f"{field}.{key} 不能为空")
        if "version" in value:
            version = value["version"]
            if version is not None and (not isinstance(version, str) or len(version) > 1024):
                raise invalid(f"{field}.version 必须是字符串或 null")
        return
    raise invalid(f"{field} 必须是字符串引用或快照对象")


def _check_resource_values(value: Any, path: str = "$", depth: int = 0) -> None:
    """补充检查资源字符串/快照中的空白引用与嵌套资源。"""
    if depth > 16:
        raise invalid("参数嵌套过深")
    if isinstance(value, dict):
        for key, item in value.items():
            if key in ("resource", "left", "right", "query", "vector"):
                if _looks_like_resource(item):
                    _check_resource_value(item, f"{path}.{key}")
            if key == "resources" and isinstance(item, list):
                for index, resource in enumerate(item):
                    _check_resource_value(resource, f"{path}.resources[{index}]")
            elif key == "inputs" and isinstance(item, list):
                for index, entry in enumerate(item):
                    if isinstance(entry, str) and not entry.strip():
                        raise invalid(f"{path}.inputs[{index}] 不能为空")
                    if isinstance(entry, dict):
                        if not entry:
                            raise invalid(f"{path}.inputs[{index}] 不能为空对象")
                        if "resource" in entry:
                            _check_resource_value(entry["resource"], f"{path}.inputs[{index}].resource")
                        if "kind" in entry or "ref" in entry:
                            _check_resource_value(entry, f"{path}.inputs[{index}]")
            _check_resource_values(item, f"{path}.{key}", depth + 1)
    elif isinstance(value, list):
        for index, item in enumerate(value):
            _check_resource_values(item, f"{path}[{index}]", depth + 1)


def _looks_like_resource(value: Any) -> bool:
    if isinstance(value, str):
        return True
    if isinstance(value, dict):
        return "kind" in value or "ref" in value
    return False


def require(
    args: dict[str, Any],
    fields: Iterable[str],
    action: str,
    *,
    forbid: Iterable[str] = (),
) -> None:
    missing = [field for field in fields if field not in args]
    if missing:
        raise invalid(f"{action} 需要字段：{', '.join(missing)}")
    extra = [field for field in forbid if field in args]
    if extra:
        raise invalid(f"{action} 不接受字段：{', '.join(extra)}")


def check_range(args: dict[str, Any], start: str = "start_ms", end: str = "end_ms") -> None:
    if start in args and end in args and args[end] <= args[start]:
        raise invalid(f"{end} 必须大于 {start}")


def check_time_range(args: dict[str, Any], start: str = "from_time", end: str = "to_time") -> None:
    if start in args and end in args and args[end] < args[start]:
        raise invalid(f"{end} 不能早于 {start}")


def action_spec(
    *,
    name: str,
    tool: str,
    native: str,
    parameters: Iterable[str],
    returns: str,
    accepts: Iterable[str] = (),
    side_effect: str = "read",
    required: Iterable[str] = (),
) -> dict[str, Any]:
    return {
        "name": name,
        "tool": tool,
        "native": native,
        "parameters": tuple(parameters),
        "required": tuple(required),
        "returns": returns,
        "accepts": tuple(accepts),
        "side_effect": side_effect,
    }


def make_spec(
    *,
    tool: str,
    namespace: str,
    native: str,
    description: str,
    parameters: dict[str, Any],
    actions: Mapping[str, dict[str, Any]] | None,
) -> dict[str, Any]:
    return {
        "group": tool,
        "tool": tool,
        "name": tool,
        "namespace": namespace,
        "native": native,
        "description": description,
        "parameters": parameters,
        "actions": actions,
    }
