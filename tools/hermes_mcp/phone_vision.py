"""视觉与标注分组中的模型操作声明（M02/M04/M05）。"""

from __future__ import annotations

from typing import Any

from .phone_group_common import (
    RESOURCE_SCHEMA,
    action_spec,
    boolean,
    integer,
    make_spec,
    object_schema,
    require,
    string,
    validate,
)

GROUP = "vision"
TOOL_NAME = "vision"
NAMESPACE = "vision"
NATIVE_NAME = "vision"
ACTIONS = ("describe", "extract_text", "recognize_meme", "analyze")
DESCRIPTION = (
    "本地视觉模型：describe 描述图片内容，extract_text 提取可见文字，recognize_meme 识别表情包，"
    "analyze 按选项综合分析。输入为图片/视频帧引用，不接收文件路径。"
)

PARAMETERS = object_schema(
    {
        "action": {"type": "string", "enum": list(ACTIONS), "description": "视觉操作"},
        "resource": RESOURCE_SCHEMA,
        "language": string(description="输出语言", max_length=32),
        "prompt": string(description="可选提示", max_length=2000),
        "max_output_tokens": integer(minimum=1, maximum=8192, description="最大输出 token 数"),
        "extract_text": boolean(description="analyze 时提取文字"),
        "describe_image": boolean(description="analyze 时描述画面"),
        "analyze_emotion": boolean(description="analyze 时分析情绪"),
        "analyze_meaning": boolean(description="analyze 时分析含义"),
        "generate_tags": boolean(description="analyze 时生成标签"),
    },
    description="视觉分组操作参数",
)
PARAMETERS["required"] = ["action"]

_ACTION_SPECS = {
    action: action_spec(
        name=action,
        tool=TOOL_NAME,
        native=NATIVE_NAME,
        parameters=("action", "resource", "language", "prompt", "max_output_tokens",
                    "extract_text", "describe_image", "analyze_emotion",
                    "analyze_meaning", "generate_tags"),
        returns="VisionResult",
        accepts=("Image", "VideoFrame"),
        side_effect="read",
        required=("resource",),
    )
    for action in ACTIONS
}
SPEC = make_spec(
    tool=TOOL_NAME, namespace=NAMESPACE, native=NATIVE_NAME,
    description=DESCRIPTION, parameters=PARAMETERS, actions=_ACTION_SPECS,
)


def validate_group(args: Any) -> dict[str, Any]:
    result = validate(args, PARAMETERS)
    require(result, ("resource",), f"vision {result['action']}")
    return result
