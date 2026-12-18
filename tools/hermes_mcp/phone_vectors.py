"""向量存储分组（M03）操作声明与严格参数校验。"""

from __future__ import annotations

from typing import Any

from .phone_group_common import (
    RESOURCE_SCHEMA,
    VECTOR_VALUE_SCHEMA,
    action_spec,
    check_time_range,
    integer,
    make_spec,
    number,
    object_schema,
    require,
    string,
    string_array,
    validate,
)

GROUP = "vectors"
TOOL_NAME = "vectors"
NAMESPACE = "vectors"
NATIVE_NAME = "vectors"
ACTIONS = ("get", "search", "count", "stats", "sync")
DESCRIPTION = (
    "本机向量索引：get 读取向量引用，search 按 vector 做同空间相似检索，count/stats 读取统计，"
    "sync 按来源分批补充建库/同步索引。批处理由设备侧维护，结果保持顺序。"
)

PARAMETERS = object_schema(
    {
        "action": {"type": "string", "enum": list(ACTIONS), "description": "向量索引操作"},
        "resource": RESOURCE_SCHEMA,
        "vector": VECTOR_VALUE_SCHEMA,
        "limit": integer(minimum=1, maximum=500, description="返回/批处理上限"),
        "min_score": number(minimum=-1.0, maximum=1.0, description="最低余弦相似度"),
        "space_id": string(description="向量空间 ID", max_length=256),
        "sources": string_array(description="来源类型筛选/同步来源", max_items=32, item_max_length=64),
        "source_types": string_array(description="来源类型筛选", max_items=32, item_max_length=64),
        "source_ids": string_array(description="来源 ID 筛选", max_items=200, item_max_length=512),
        "modalities": string_array(description="模态筛选", max_items=16, item_max_length=32),
        "exclude_ids": string_array(description="排除的资源 ID", max_items=200, item_max_length=512),
        "cursor": string(description="同步/分页游标", max_length=2048),
        "from_time": integer(description="起始时间（含，Unix 毫秒）"),
        "to_time": integer(description="结束时间（不含，Unix 毫秒）"),
    },
    description="向量存储分组操作参数",
)
PARAMETERS["required"] = ["action"]

_ACTION_SPECS = {
    "get": action_spec(
        name="get", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource"), returns="Embedding",
        accepts=("Embedding",), side_effect="read", required=("resource",),
    ),
    "search": action_spec(
        name="search", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "vector", "limit", "min_score", "space_id", "sources",
                    "source_types", "source_ids", "modalities", "exclude_ids"),
        returns="SearchHit[]", accepts=("Embedding", "Vector", "Image", "Audio"),
        side_effect="read", required=("vector",),
    ),
    "count": action_spec(
        name="count", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "sources", "source_types", "modalities", "space_id",
                    "from_time", "to_time"),
        returns="VectorCount", accepts=(), side_effect="read",
    ),
    "stats": action_spec(
        name="stats", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action",), returns="VectorStats", accepts=(), side_effect="read",
    ),
    "sync": action_spec(
        name="sync", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "sources", "limit", "cursor", "from_time", "to_time", "modalities"),
        returns="SyncReceipt", accepts=(), side_effect="write",
    ),
}
SPEC = make_spec(
    tool=TOOL_NAME, namespace=NAMESPACE, native=NATIVE_NAME,
    description=DESCRIPTION, parameters=PARAMETERS, actions=_ACTION_SPECS,
)


def validate_group(args: Any) -> dict[str, Any]:
    result = validate(args, PARAMETERS)
    action = result["action"]
    if action == "get":
        require(result, ("resource",), "vectors get")
    elif action == "search":
        require(result, ("vector",), "vectors search")
        if isinstance(result["vector"], list):
            if not result["vector"]:
                from .phone_group_common import invalid

                raise invalid("vector 不能为空数组")
    check_time_range(result)
    return result
