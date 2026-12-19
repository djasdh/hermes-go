"""权限状态分组操作声明与严格参数校验。"""

from __future__ import annotations

from typing import Any

from .phone_group_common import (
    action_spec,
    enum,
    make_spec,
    object_schema,
    validate,
)

GROUP = "permissions"
TOOL_NAME = "permissions"
NAMESPACE = "permissions"
NATIVE_NAME = "permissions"
ACTIONS = ("list",)
DESCRIPTION = (
    "查询手机工具相关权限状态：list 分页列出各项权限 id 与 granted/partial/denied 状态；"
    "读取状态不代表已获得系统授权。"
)

PARAMETERS = object_schema(
    {
        "action": enum(ACTIONS, description="权限操作"),
    },
    description="权限状态分组操作参数",
)
PARAMETERS["required"] = ["action"]

_ACTION_SPECS = {
    "list": action_spec(
        name="list", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action",), returns="Page[Permission]", accepts=(), side_effect="read",
    ),
}
SPEC = make_spec(
    tool=TOOL_NAME, namespace=NAMESPACE, native=NATIVE_NAME,
    description=DESCRIPTION, parameters=PARAMETERS, actions=_ACTION_SPECS,
)


def validate_group(args: Any) -> dict[str, Any]:
    return validate(args, PARAMETERS)
