"""通知分组（M09）操作声明与严格参数校验。"""

from __future__ import annotations

from typing import Any

from .phone_group_common import (
    RESOURCE_SCHEMA,
    action_spec,
    boolean,
    check_time_range,
    integer,
    make_spec,
    object_schema,
    require,
    string,
    string_array,
    validate,
)

GROUP = "notifications"
TOOL_NAME = "notifications"
NAMESPACE = "notifications"
NATIVE_NAME = "notifications"
ACTIONS = ("status", "active", "list", "get", "delete", "prune", "stats")
DESCRIPTION = (
    "通知监听、历史与权限：status 查询访问/连接状态，active 读取当前活动通知，list 分页查询历史，"
    "get 读取一条历史记录，delete 删除指定记录，prune 清理历史，stats 返回统计；"
    "删除会联动向量索引清理。"
)

_PARAMETERS = object_schema(
    {
        "action": {"type": "string", "enum": list(ACTIONS), "description": "通知操作"},
        "resource": RESOURCE_SCHEMA,
        "limit": integer(minimum=1, maximum=500, description="页大小"),
        "cursor": string(description="分页游标", max_length=2048),
        "sort": string(description="排序方式", max_length=64),
        "package_names": string_array(description="按包名筛选", max_items=100, item_max_length=256),
        "package_name": string(description="单个包名筛选", max_length=256),
        "channel_ids": string_array(description="按频道筛选", max_items=100, item_max_length=256),
        "categories": string_array(description="按分类筛选", max_items=100, item_max_length=128),
        "states": string_array(description="按状态筛选", max_items=20, item_max_length=64),
        "from_time": integer(description="起始时间（含，Unix 毫秒）"),
        "to_time": integer(description="结束时间（不含，Unix 毫秒）"),
        "before_time": integer(description="清理截止时间（Unix 毫秒）"),
        "older_than_ms": integer(description="清理早于此 Unix 毫秒时间戳的记录，等同 before_time"),
        "all": boolean(description="明确指定清空全部通知历史，与筛选条件互斥"),
        "keyword": string(description="关键词", max_length=500),
        "include_ongoing": boolean(description="包含进行中通知"),
        "include_group_summary": boolean(description="包含分组摘要"),
        "include_content": boolean(description="包含正文"),
    },
    description="通知分组操作参数",
)
PARAMETERS = _PARAMETERS
PARAMETERS["required"] = ["action"]

_ACTION_SPECS = {
    "status": action_spec(
        name="status", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action",), returns="NotificationStatus", accepts=(), side_effect="read",
    ),
    "active": action_spec(
        name="active", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "include_content", "package_name", "package_names", "limit"), returns="Page[Notification]",
        accepts=(), side_effect="read",
    ),
    "list": action_spec(
        name="list", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "limit", "cursor", "sort", "package_name", "package_names", "channel_ids",
                    "categories", "states", "from_time", "to_time", "keyword",
                    "include_ongoing", "include_group_summary", "include_content"),
        returns="Page[Notification]", accepts=(), side_effect="read",
    ),
    "get": action_spec(
        name="get", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "include_content"), returns="Notification",
        accepts=("Notification",), side_effect="read", required=("resource",),
    ),
    "delete": action_spec(
        name="delete", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource"), returns="DeleteReceipt",
        accepts=("Notification",), side_effect="write", required=("resource",),
    ),
    "prune": action_spec(
        name="prune", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "from_time", "to_time", "before_time", "older_than_ms",
                    "package_name", "package_names", "channel_ids", "categories", "states", "keyword", "all"),
        returns="PruneReceipt", accepts=(), side_effect="write",
    ),
    "stats": action_spec(
        name="stats", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action",), returns="NotificationStats", accepts=(), side_effect="read",
    ),
}
SPEC = make_spec(
    tool=TOOL_NAME, namespace=NAMESPACE, native=NATIVE_NAME,
    description=DESCRIPTION, parameters=PARAMETERS, actions=_ACTION_SPECS,
)


def validate_group(args: Any) -> dict[str, Any]:
    result = validate(args, PARAMETERS)
    action = result["action"]
    if action in ("get", "delete"):
        require(result, ("resource",), f"notifications {action}")
    check_time_range(result)
    return result
