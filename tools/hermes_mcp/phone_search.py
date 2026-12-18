"""统一搜索分组操作声明与严格参数校验（无 action）。"""

from __future__ import annotations

from typing import Any

from .phone_group_common import (
    action_spec,
    check_time_range,
    invalid,
    integer,
    make_spec,
    number,
    object_schema,
    require,
    string,
    string_array,
    validate,
)

GROUP = "search"
TOOL_NAME = "search"
NAMESPACE = "search"
NATIVE_NAME = "search"
ACTIONS = ()
DESCRIPTION = (
    "跨来源统一检索：输入文字、图片/视频/音频引用或向量 query，按 sources/modalities 过滤，"
    "返回可继续读取与调用的对象及匹配依据；可在来源范围、版本和权限变化后补足结果。"
)

_QUERY = {
    "description": "查询：文字、资源引用（字符串/快照）、向量或媒体对象",
    "anyOf": [
        {"type": "string", "minLength": 1, "maxLength": 10000},
        {"type": "array", "minItems": 1, "maxItems": 8192, "items": {"type": "number"}},
        {"type": "object", "minProperties": 1},
    ],
}

PARAMETERS = object_schema(
    {
        "query": _QUERY,
        "sources": string_array(description="来源范围，例如 image/video/audio/annotation", max_items=32,
                                item_max_length=64),
        "modalities": string_array(description="模态筛选", max_items=16, item_max_length=32),
        "limit": integer(minimum=1, maximum=100, description="返回条数"),
        "exclude_ids": string_array(description="排除已有结果 ID", max_items=200, item_max_length=512),
        "cursor": string(description="分页/断点游标", max_length=2048),
        "space_id": string(description="向量空间 ID", max_length=256),
        "min_score": number(minimum=-1.0, maximum=1.0, description="最低相似度"),
        "from_time": integer(description="起始时间（含，Unix 毫秒）"),
        "to_time": integer(description="结束时间（不含，Unix 毫秒）"),
    },
    description="统一搜索参数",
)
PARAMETERS["required"] = ["query"]

_ACTION_SPECS = {}
SPEC = make_spec(
    tool=TOOL_NAME, namespace=NAMESPACE, native=NATIVE_NAME,
    description=DESCRIPTION, parameters=PARAMETERS, actions=None,
)
SPEC["action_spec"] = action_spec(
    name="search", tool=TOOL_NAME, native=NATIVE_NAME,
    parameters=tuple(PARAMETERS["properties"]), returns="SearchPage",
    accepts=("Text", "Image", "Video", "Audio", "Embedding", "Annotation"),
    side_effect="read", required=("query",),
)
# 便于统一检查声明元数据的键存在（search 没有 action 枚举）。
SPEC["actions"] = {"search": SPEC["action_spec"]}


def validate_group(args: Any) -> dict[str, Any]:
    result = validate(args, PARAMETERS)
    require(result, ("query",), "search")
    query = result["query"]
    if isinstance(query, str) and not query.strip():
        raise invalid("search query 不能为空")
    if isinstance(query, list) and not query:
        raise invalid("search query 向量不能为空")
    if isinstance(query, dict) and not query:
        raise invalid("search query 对象不能为空")
    check_time_range(result)
    return result
