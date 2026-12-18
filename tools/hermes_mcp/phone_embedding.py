"""向量化分组（M01）操作声明与严格参数校验。"""

from __future__ import annotations

from typing import Any

from .phone_group_common import (
    RESOURCE_SCHEMA,
    VECTOR_VALUE_SCHEMA,
    action_spec,
    integer,
    invalid,
    make_spec,
    object_schema,
    require,
    string,
    validate,
)

GROUP = "embedding"
TOOL_NAME = "embedding"
NAMESPACE = "embedding"
NATIVE_NAME = "embedding"
ACTIONS = ("info", "text", "image", "audio", "similarity", "batch")
DESCRIPTION = (
    "本地模型向量化：info 查询模型与空间，text/image/audio 生成对应模态向量，"
    "similarity 比较 left/right 相似度，batch 批量向量化并保持顺序。"
)

_BATCH_INPUT = {
    "oneOf": [
        {"type": "string", "minLength": 1, "maxLength": 100000},
        {"type": "object", "minProperties": 1},
    ]
}

PARAMETERS = object_schema(
    {
        "action": {"type": "string", "enum": list(ACTIONS), "description": "向量化操作"},
        "resource": RESOURCE_SCHEMA,
        "text": string(description="待向量化文本", max_length=100000),
        "left": VECTOR_VALUE_SCHEMA,
        "right": VECTOR_VALUE_SCHEMA,
        "inputs": {
            "type": "array",
            "minItems": 1,
            "maxItems": 64,
            "items": _BATCH_INPUT,
            "description": "批量输入：文本或资源/文本对象列表",
        },
    },
    description="向量化分组操作参数",
)
PARAMETERS["required"] = ["action"]

_ACTION_SPECS = {
    "info": action_spec(
        name="info", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action",), returns="EmbeddingModelInfo", accepts=(), side_effect="read",
    ),
    "text": action_spec(
        name="text", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "text"), returns="Embedding",
        accepts=("Text",), side_effect="read", required=("text",),
    ),
    "image": action_spec(
        name="image", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource"), returns="Embedding",
        accepts=("Image",), side_effect="read", required=("resource",),
    ),
    "audio": action_spec(
        name="audio", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource"), returns="Embedding",
        accepts=("Audio",), side_effect="read", required=("resource",),
    ),
    "similarity": action_spec(
        name="similarity", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "left", "right"), returns="Similarity",
        accepts=("Embedding", "Vector"), side_effect="read", required=("left", "right"),
    ),
    "batch": action_spec(
        name="batch", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "inputs"), returns="Embedding[]",
        accepts=("Text", "Image", "Audio"), side_effect="read", required=("inputs",),
    ),
}
SPEC = make_spec(
    tool=TOOL_NAME, namespace=NAMESPACE, native=NATIVE_NAME,
    description=DESCRIPTION, parameters=PARAMETERS, actions=_ACTION_SPECS,
)


def validate_group(args: Any) -> dict[str, Any]:
    result = validate(args, PARAMETERS)
    action = result["action"]
    if action == "text":
        require(result, ("text",), "embedding text")
        if not str(result["text"]).strip():
            raise invalid("embedding text 需要非空文本")
    elif action in ("image", "audio"):
        require(result, ("resource",), f"embedding {action}")
    elif action == "similarity":
        require(result, ("left", "right"), "embedding similarity")
    elif action == "batch":
        require(result, ("inputs",), "embedding batch")
        for index, item in enumerate(result["inputs"]):
            if isinstance(item, str) and not item.strip():
                raise invalid(f"embedding batch inputs[{index}] 不能为空")
            if isinstance(item, dict) and not item:
                raise invalid(f"embedding batch inputs[{index}] 不能为空对象")
    return result
