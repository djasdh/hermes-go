"""资源有效性分组（M10）操作声明与严格参数校验。"""

from __future__ import annotations

from typing import Any

from .phone_group_common import (
    RESOURCE_SCHEMA,
    action_spec,
    make_spec,
    object_schema,
    require,
    validate,
)

GROUP = "resources"
TOOL_NAME = "resources"
NAMESPACE = "resources"
NATIVE_NAME = "resources"
ACTIONS = ("validate", "exists", "can_read", "resolve", "validate_batch", "resolve_batch")
DESCRIPTION = (
    "校验资源引用与版本：validate 返回有效性，exists 检查存在，can_read 检查可读，resolve 解析引用；"
    "validate_batch/resolve_batch 按 resources 顺序逐项返回结果并隔离单项错误。"
)

PARAMETERS = object_schema(
    {
        "action": {"type": "string", "enum": list(ACTIONS), "description": "资源校验操作"},
        "resource": RESOURCE_SCHEMA,
        "resources": {
            "type": "array",
            "minItems": 1,
            "maxItems": 100,
            "items": RESOURCE_SCHEMA,
            "description": "批量资源引用，保持输入顺序",
        },
    },
    description="资源分组操作参数",
)
PARAMETERS["required"] = ["action"]

_ACTION_SPECS = {
    "validate": action_spec(
        name="validate", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource"), returns="ResourceValidation",
        accepts=("Resource",), side_effect="read", required=("resource",),
    ),
    "exists": action_spec(
        name="exists", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource"), returns="ResourceExists",
        accepts=("Resource",), side_effect="read", required=("resource",),
    ),
    "can_read": action_spec(
        name="can_read", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource"), returns="ResourceReadable",
        accepts=("Resource",), side_effect="read", required=("resource",),
    ),
    "resolve": action_spec(
        name="resolve", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource"), returns="Resource",
        accepts=("Resource",), side_effect="read", required=("resource",),
    ),
    "validate_batch": action_spec(
        name="validate_batch", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resources"), returns="BatchResult[]",
        accepts=("Resource",), side_effect="read", required=("resources",),
    ),
    "resolve_batch": action_spec(
        name="resolve_batch", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resources"), returns="BatchResult[]",
        accepts=("Resource",), side_effect="read", required=("resources",),
    ),
}
SPEC = make_spec(
    tool=TOOL_NAME, namespace=NAMESPACE, native=NATIVE_NAME,
    description=DESCRIPTION, parameters=PARAMETERS, actions=_ACTION_SPECS,
)


def validate_group(args: Any) -> dict[str, Any]:
    result = validate(args, PARAMETERS)
    action = result["action"]
    if action in ("validate_batch", "resolve_batch"):
        require(result, ("resources",), f"resources {action}", forbid=("resource",))
    else:
        require(result, ("resource",), f"resources {action}", forbid=("resources",))
    return result
