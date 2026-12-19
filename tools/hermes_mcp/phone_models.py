"""模型目录分组操作声明与严格参数校验。"""

from __future__ import annotations

from typing import Any

from .phone_group_common import (
    action_spec,
    enum,
    make_spec,
    object_schema,
    require,
    validate,
)

GROUP = "models"
TOOL_NAME = "models"
NAMESPACE = "models"
NATIVE_NAME = "models"
ACTIONS = ("list", "info")
MODEL_IDS = ("embedding", "vision")
DESCRIPTION = (
    "查询手机本地模型目录：list 分页列出可用模型，info 按模型 id 读取名称、类型与状态；"
    "模型 id 为 embedding 或 vision。"
)

PARAMETERS = object_schema(
    {
        "action": enum(ACTIONS, description="模型目录操作"),
        "model": enum(MODEL_IDS, description="模型 id（embedding / vision）"),
    },
    description="模型目录分组操作参数",
)
PARAMETERS["required"] = ["action"]

_ACTION_SPECS = {
    "list": action_spec(
        name="list", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action",), returns="Page[Model]", accepts=(), side_effect="read",
    ),
    "info": action_spec(
        name="info", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "model"), returns="Model", accepts=(),
        side_effect="read", required=("model",),
    ),
}
SPEC = make_spec(
    tool=TOOL_NAME, namespace=NAMESPACE, native=NATIVE_NAME,
    description=DESCRIPTION, parameters=PARAMETERS, actions=_ACTION_SPECS,
)


def validate_group(args: Any) -> dict[str, Any]:
    result = validate(args, PARAMETERS)
    action = result["action"]
    if action == "list":
        require(result, (), "models list", forbid=("model",))
    else:
        require(result, ("model",), "models info")
    return result
