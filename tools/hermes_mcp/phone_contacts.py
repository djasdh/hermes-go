"""联系人分组（M08）操作声明与严格参数校验。"""

from __future__ import annotations

from typing import Any

from .phone_group_common import (
    RESOURCE_SCHEMA,
    action_spec,
    boolean,
    enum,
    integer,
    make_spec,
    object_schema,
    require,
    string,
    validate,
)

GROUP = "contacts"
TOOL_NAME = "contacts"
NAMESPACE = "contacts"
NATIVE_NAME = "contacts"
ACTIONS = ("list", "get", "find_by_email", "find_by_phone", "photo")
DESCRIPTION = (
    "查询本机联系人：list 搜索/分页，get 按引用读取详情，find_by_email 按邮箱精确匹配，"
    "find_by_phone 按号码匹配，photo 读取联系人头像。返回可回查的联系人引用。"
)

PARAMETERS = object_schema(
    {
        "action": enum(ACTIONS, description="联系人操作"),
        "resource": RESOURCE_SCHEMA,
        "email": string(description="邮箱地址", max_length=320),
        "phone": string(description="电话号码", max_length=64),
        "query": string(description="关键词（姓名/单位等）", max_length=256),
        "keyword": string(description="搜索关键词", max_length=256),
        "organization": string(description="单位名称", max_length=256),
        "cursor": string(description="分页游标", max_length=2048),
        "limit": integer(minimum=1, maximum=200, description="页大小"),
        "offset": integer(description="偏移量"),
        "has_phone": boolean(description="只返回有电话的联系人"),
        "starred_only": boolean(description="只返回星标联系人"),
        "modified_after": integer(description="修改时间下限（Unix 毫秒）"),
        "include_details": boolean(description="包含电话、邮箱等详情"),
        "max_edge": integer(minimum=1, maximum=4096, description="头像最大边长"),
    },
    description="联系人分组操作参数",
)
PARAMETERS["required"] = ["action"]

_ACTION_SPECS = {
    "list": action_spec(
        name="list", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "query", "keyword", "organization", "cursor", "limit", "offset",
                    "has_phone", "starred_only", "modified_after"),
        returns="Page[Contact]", accepts=(), side_effect="read",
    ),
    "get": action_spec(
        name="get", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "include_details"), returns="ContactDetail",
        accepts=("Contact",), side_effect="read", required=("resource",),
    ),
    "find_by_email": action_spec(
        name="find_by_email", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "email"), returns="Contact[]",
        accepts=(), side_effect="read", required=("email",),
    ),
    "find_by_phone": action_spec(
        name="find_by_phone", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "phone"), returns="Contact[]",
        accepts=(), side_effect="read", required=("phone",),
    ),
    "photo": action_spec(
        name="photo", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "max_edge"), returns="Image",
        accepts=("Contact",), side_effect="read", required=("resource",),
    ),
}
SPEC = make_spec(
    tool=TOOL_NAME, namespace=NAMESPACE, native=NATIVE_NAME,
    description=DESCRIPTION, parameters=PARAMETERS, actions=_ACTION_SPECS,
)


def validate_group(args: Any) -> dict[str, Any]:
    result = validate(args, PARAMETERS)
    action = result["action"]
    if action == "find_by_email":
        require(result, ("email",), "contacts find_by_email")
        if not result["email"].strip():
            from .phone_group_common import invalid

            raise invalid("contacts find_by_email 的 email 不能为空")
    elif action == "find_by_phone":
        require(result, ("phone",), "contacts find_by_phone")
        if not result["phone"].strip():
            from .phone_group_common import invalid

            raise invalid("contacts find_by_phone 的 phone 不能为空")
    elif action in ("get", "photo"):
        require(result, ("resource",), f"contacts {action}")
    return result
