"""显式标注与修正分组（M02/M03）操作声明与严格参数校验。"""

from __future__ import annotations

from typing import Any

from .phone_group_common import (
    RESOURCE_SCHEMA,
    action_spec,
    integer,
    make_spec,
    object_schema,
    require,
    validate,
)

GROUP = "annotation"
TOOL_NAME = "annotation"
NAMESPACE = "annotation"
NATIVE_NAME = "annotation"
ACTIONS = ("get", "update", "delete", "reset", "rebuild")
DESCRIPTION = (
    "读取与修改显式标注/识别修正：get 读取当前标注与版本，update 按 expected_revision 提交补丁 "
    "changes，delete 删除标注，reset 按版本恢复，rebuild 在模型可用后重建单条索引。版本冲突拒绝写入。"
)

PARAMETERS = object_schema(
    {
        "action": {"type": "string", "enum": list(ACTIONS), "description": "标注操作"},
        "resource": RESOURCE_SCHEMA,
        "expected_revision": integer(description="期望当前版本号，用于乐观并发校验"),
        "changes": {
            "type": "object",
            "description": "显式修改补丁；省略不改，显式空值可清除可空字段",
        },
    },
    description="标注分组操作参数",
)
PARAMETERS["required"] = ["action"]

_ACTION_SPECS = {
    "rebuild": action_spec(
        name="rebuild", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "expected_revision"), returns="Annotation",
        accepts=("Image", "VideoFrame"), side_effect="write", required=("resource",),
    ),
    "get": action_spec(
        name="get", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource"), returns="Annotation",
        accepts=("Image", "VideoFrame"), side_effect="read", required=("resource",),
    ),
    "update": action_spec(
        name="update", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "expected_revision", "changes"),
        returns="Annotation", accepts=("Image", "VideoFrame"),
        side_effect="write", required=("resource", "expected_revision", "changes"),
    ),
    "delete": action_spec(
        name="delete", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "expected_revision"), returns="AnnotationDeleteReceipt",
        accepts=("Image", "VideoFrame"), side_effect="write", required=("resource",),
    ),
    "reset": action_spec(
        name="reset", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "expected_revision"), returns="Annotation",
        accepts=("Image", "VideoFrame"), side_effect="write",
        required=("resource", "expected_revision"),
    ),
}
SPEC = make_spec(
    tool=TOOL_NAME, namespace=NAMESPACE, native=NATIVE_NAME,
    description=DESCRIPTION, parameters=PARAMETERS, actions=_ACTION_SPECS,
)


def validate_group(args: Any) -> dict[str, Any]:
    result = validate(args, PARAMETERS)
    action = result["action"]
    if action == "update":
        require(result, ("resource", "expected_revision", "changes"), "annotation update")
    elif action == "reset":
        require(result, ("resource", "expected_revision"), "annotation reset")
    else:
        require(result, ("resource",), f"annotation {action}")
    return result
