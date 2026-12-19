"""离线索引分组操作声明与严格参数校验。"""

from __future__ import annotations

from typing import Any

from .phone_group_common import (
    RESOURCE_SCHEMA,
    action_spec,
    enum,
    invalid,
    make_spec,
    object_schema,
    require,
    validate,
)

GROUP = "index"
TOOL_NAME = "index"
NAMESPACE = "index"
NATIVE_NAME = "index"
ACTIONS = ("status", "sources", "sync", "pause", "resume", "rebuild", "failures")
SOURCE_IDS = ("image", "video", "audio", "contact", "calendar", "notification", "annotation")
DESCRIPTION = (
    "管理离线索引：status 查询状态，sources 列出七种索引来源进度，sync 按来源或单个来源快照启动同步，"
    "pause/resume 暂停或恢复索引任务，rebuild 按来源重建，failures 分页列出失败项。"
)

_SOURCE_PREFIX = "index_source:"
_JOB_PREFIX = "index_job:"

PARAMETERS = object_schema(
    {
        "action": enum(ACTIONS, description="索引操作"),
        "sources": {
            "type": "array",
            "minItems": 1,
            "maxItems": len(SOURCE_IDS),
            "uniqueItems": True,
            "items": enum(SOURCE_IDS, description="索引来源 id"),
            "description": "索引来源 id 列表（image/video/audio/contact/calendar/notification/annotation）",
        },
        "resource": RESOURCE_SCHEMA,
    },
    description="索引分组操作参数",
)
PARAMETERS["required"] = ["action"]

_ACTION_SPECS = {
    "status": action_spec(
        name="status", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action",), returns="IndexStatus", accepts=(), side_effect="read",
    ),
    "sources": action_spec(
        name="sources", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action",), returns="Page[IndexSource]", accepts=(), side_effect="read",
    ),
    "sync": action_spec(
        name="sync", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "sources", "resource"), returns="IndexJob",
        accepts=("IndexSource",), side_effect="write",
    ),
    "pause": action_spec(
        name="pause", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource"), returns="IndexJob",
        accepts=("IndexJob",), side_effect="write", required=("resource",),
    ),
    "resume": action_spec(
        name="resume", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource"), returns="IndexJob",
        accepts=("IndexJob",), side_effect="write", required=("resource",),
    ),
    "rebuild": action_spec(
        name="rebuild", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "sources"), returns="IndexJob",
        accepts=(), side_effect="write",
    ),
    "failures": action_spec(
        name="failures", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action",), returns="Page[IndexFailure]", accepts=(), side_effect="read",
    ),
}
SPEC = make_spec(
    tool=TOOL_NAME, namespace=NAMESPACE, native=NATIVE_NAME,
    description=DESCRIPTION, parameters=PARAMETERS, actions=_ACTION_SPECS,
)


def _check_source_resource(value: Any) -> None:
    if isinstance(value, str):
        ref = value
    elif isinstance(value, dict):
        if value.get("kind") != "index_source":
            raise invalid("index sync 的资源快照 kind 必须是 index_source")
        ref = value.get("ref")
        if not isinstance(ref, str):
            raise invalid("index sync 的资源快照 ref 必须是字符串")
    else:
        raise invalid("index sync 的 resource 必须是索引来源引用或快照")
    if ref != ref.strip() or not ref.startswith(_SOURCE_PREFIX):
        raise invalid("index sync 的 resource 必须是 index_source:<来源> 引用")
    source = ref[len(_SOURCE_PREFIX):]
    if source not in SOURCE_IDS:
        raise invalid(f"index sync 包含未知索引来源：{source!r}")


def _check_job_resource(value: Any) -> None:
    if isinstance(value, str):
        ref = value
    elif isinstance(value, dict):
        if value.get("kind") != "index_job":
            raise invalid("index 的资源快照 kind 必须是 index_job")
        ref = value.get("ref")
        if not isinstance(ref, str):
            raise invalid("index 的资源快照 ref 必须是字符串")
    else:
        raise invalid("index 的 resource 必须是索引任务引用或快照")
    if ref != ref.strip() or not ref.startswith(_JOB_PREFIX):
        raise invalid("index 的 resource 必须是 index_job:<任务> 引用")
    job_id = ref[len(_JOB_PREFIX):]
    if not job_id or any(char.isspace() for char in job_id) or any(ord(char) < 32 for char in job_id):
        raise invalid("index 的索引任务引用缺少有效任务 id")


def validate_group(args: Any) -> dict[str, Any]:
    result = validate(args, PARAMETERS)
    action = result["action"]
    if action == "sync":
        if "sources" in result and "resource" in result:
            raise invalid("index sync 不能同时提供 sources 和 resource")
        if "resource" in result:
            _check_source_resource(result["resource"])
    elif action in ("pause", "resume"):
        require(result, ("resource",), f"index {action}", forbid=("sources",))
        _check_job_resource(result["resource"])
    elif action == "rebuild":
        require(result, (), "index rebuild", forbid=("resource",))
    else:
        require(result, (), f"index {action}", forbid=("sources", "resource"))
    return result
