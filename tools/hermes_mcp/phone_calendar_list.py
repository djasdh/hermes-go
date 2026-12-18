"""日历分组与旧 calendar_list 兼容声明。

新操作为 action=events/get/attendees/reminders；省略 action 时保持旧
``calendar_list(start_date=..., end_date=...)`` 的参数和输出不变。
"""

from __future__ import annotations

from datetime import date
from typing import Any

from .phone_group_common import (
    INT_MAX,
    RESOURCE_SCHEMA,
    action_spec,
    boolean,
    check_time_range,
    enum,
    integer,
    invalid,
    make_spec,
    object_schema,
    require,
    string,
    validate,
)

GROUP = "calendar_list"
TOOL_NAME = "calendar_list"
NAMESPACE = "calendar"
NATIVE_NAME = "calendar_list"
ACTIONS = ("events", "get", "attendees", "reminders")
DESCRIPTION = (
    "读取 Android 日历：events 按日期/时间查询事件实例，get 读取事件，attendees 读取参与者，"
    "reminders 读取提醒。兼容旧 phone_calendar_list(start_date, end_date) 参数与输出。"
)

_DATE = {
    "type": "string",
    "minLength": 10,
    "maxLength": 10,
    "pattern": r"^\d{4}-\d{2}-\d{2}$",
}

PARAMETERS = object_schema(
    {
        "action": enum(ACTIONS, description="日历操作；省略时兼容旧 calendar_list 查询"),
        "resource": RESOURCE_SCHEMA,
        "start_date": {**_DATE, "description": "开始日期（含），YYYY-MM-DD"},
        "end_date": {**_DATE, "description": "结束日期（不含），YYYY-MM-DD"},
        "from_time": integer(description="起始时间（含，Unix 毫秒）"),
        "to_time": integer(description="结束时间（不含，Unix 毫秒）"),
        "calendar_ids": {
            "type": "array",
            "minItems": 1,
            "maxItems": 50,
            "uniqueItems": True,
            "items": integer(maximum=INT_MAX),
            "description": "限定日历 ID",
        },
        "keyword": string(description="事件关键词", max_length=500),
        "include_all_day": boolean(description="包含全天事件"),
        "include_canceled": boolean(description="包含已取消事件"),
        "visible_only": boolean(description="只查询可见日历"),
        "limit": integer(minimum=1, maximum=200, description="返回上限"),
        "cursor": string(description="分页游标", max_length=2048),
    },
    description="日历分组操作参数",
)

_ACTION_SPECS = {
    "events": action_spec(
        name="events", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "start_date", "end_date", "from_time", "to_time", "calendar_ids",
                    "keyword", "include_all_day", "include_canceled", "visible_only",
                    "limit", "cursor"),
        returns="Page[Event]", accepts=(), side_effect="read",
    ),
    "get": action_spec(
        name="get", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource"), returns="Event",
        accepts=("Event",), side_effect="read", required=("resource",),
    ),
    "attendees": action_spec(
        name="attendees", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "limit", "cursor"), returns="Page[Attendee]",
        accepts=("Event",), side_effect="read", required=("resource",),
    ),
    "reminders": action_spec(
        name="reminders", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "limit", "cursor"), returns="Page[Reminder]",
        accepts=("Event",), side_effect="read", required=("resource",),
    ),
}
SPEC = make_spec(
    tool=TOOL_NAME, namespace=NAMESPACE, native=NATIVE_NAME,
    description=DESCRIPTION, parameters=PARAMETERS, actions=_ACTION_SPECS,
)


def _date_pair(args: dict[str, Any], *, required: bool) -> None:
    has_start, has_end = "start_date" in args, "end_date" in args
    if has_start != has_end:
        raise invalid("start_date 与 end_date 必须成对提供")
    if not has_start:
        if required:
            raise invalid("calendar_list 需要 start_date 和 end_date")
        return
    try:
        start = date.fromisoformat(args["start_date"])
        end = date.fromisoformat(args["end_date"])
    except ValueError:
        raise invalid("日期必须是有效的 YYYY-MM-DD") from None
    delta = (end - start).days
    if not 1 <= delta <= 31:
        raise invalid("日期范围需要 1–31 天（end_date 不包含）")


def validate_group(args: Any) -> dict[str, Any]:
    if not isinstance(args, dict):
        validate(args, PARAMETERS)
    # 旧调用没有 action，严格保留原字段与输出。
    if "action" not in args:
        unknown = sorted(set(args) - {"start_date", "end_date"})
        if unknown:
            raise invalid(f"calendar_list 不接受字段：{', '.join(unknown)}")
        if "start_date" not in args or "end_date" not in args:
            raise invalid("calendar_list 需要 start_date 和 end_date")
        validate(args, PARAMETERS)
        _date_pair(args, required=True)
        return {"start_date": args["start_date"], "end_date": args["end_date"]}

    result = validate(args, PARAMETERS)
    action = result["action"]
    if action == "events":
        has_dates = "start_date" in result or "end_date" in result
        has_times = "from_time" in result or "to_time" in result
        if has_dates and has_times:
            raise invalid("events 的日期范围与 from_time/to_time 只能二选一")
        if not has_dates and not has_times:
            raise invalid("events 需要 start_date/end_date 或 from_time/to_time")
        if has_dates:
            _date_pair(result, required=True)
        else:
            if "from_time" not in result or "to_time" not in result:
                raise invalid("from_time 与 to_time 必须成对提供")
            check_time_range(result)
            if result["to_time"] <= result["from_time"]:
                raise invalid("to_time 必须大于 from_time")
    elif action in ("get", "attendees", "reminders"):
        require(result, ("resource",), f"calendar_list {action}")
    return result
