"""媒体分组（M04）操作声明与严格参数校验。"""

from __future__ import annotations

from typing import Any

from .phone_group_common import (
    INT_MAX,
    RESOURCE_SCHEMA,
    action_spec,
    boolean,
    enum,
    integer,
    make_spec,
    object_schema,
    require,
    string,
    string_array,
    validate,
)

GROUP = "media"
TOOL_NAME = "media"
NAMESPACE = "media"
NATIVE_NAME = "media"
ACTIONS = ("access", "albums", "list", "get", "thumbnail", "read")
DESCRIPTION = (
    "访问手机相册与媒体：access 查询读取授权，albums 列出相册，list 分页查询图片/视频，"
    "get 读取媒体信息，thumbnail 读取缩略图，read 读取授权原件。返回手机媒体引用对象。"
)

_PARAMETERS = object_schema(
    {
        "action": enum(ACTIONS, description="媒体操作"),
        "resource": RESOURCE_SCHEMA,
        "types": {
            "type": "array",
            "minItems": 1,
            "maxItems": 2,
            "uniqueItems": True,
            "items": enum(["image", "video"]),
            "description": "媒体类型筛选（image/video）",
        },
        "mime_types": string_array(description="MIME 类型筛选", max_items=32, item_max_length=128),
        "album_id": string(description="相册 ID", max_length=512),
        "cursor": string(description="分页游标", max_length=2048),
        "from_time": integer(description="起始时间（含，Unix 毫秒）"),
        "to_time": integer(description="结束时间（不含，Unix 毫秒）"),
        "modified_after": integer(description="修改时间下限（Unix 毫秒）"),
        "limit": integer(minimum=1, maximum=100, description="页大小，默认由设备决定"),
        "sort": string(description="排序方式", max_length=64),
        "max_width": integer(minimum=1, maximum=16384, description="缩略图最大宽度"),
        "max_height": integer(minimum=1, maximum=16384, description="缩略图最大高度"),
        "width": integer(minimum=1, maximum=16384, description="缩略图宽度"),
        "height": integer(minimum=1, maximum=16384, description="缩略图高度"),
        "quality": integer(minimum=1, maximum=100, description="缩略图质量"),
    },
    description="媒体分组操作参数",
)
PARAMETERS = _PARAMETERS
PARAMETERS["required"] = ["action"]

_ACTION_SPECS = {
    "access": action_spec(
        name="access", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action",), returns="AccessStatus", accepts=(), side_effect="read",
    ),
    "albums": action_spec(
        name="albums", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "types", "limit", "cursor"), returns="Page[Album]",
        accepts=(), side_effect="read",
    ),
    "list": action_spec(
        name="list", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "types", "mime_types", "album_id", "cursor", "from_time",
                    "to_time", "modified_after", "limit", "sort"),
        returns="Page[Image|Video]", accepts=(), side_effect="read",
    ),
    "get": action_spec(
        name="get", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource"), returns="Image|Video",
        accepts=("Image", "Video"), side_effect="read", required=("resource",),
    ),
    "thumbnail": action_spec(
        name="thumbnail", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "max_width", "max_height", "width", "height", "quality"),
        returns="ImageThumbnail", accepts=("Image", "Video"), side_effect="read",
        required=("resource",),
    ),
    "read": action_spec(
        name="read", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource"), returns="MediaContent",
        accepts=("Image", "Video", "Audio"), side_effect="read", required=("resource",),
    ),
}
SPEC = make_spec(
    tool=TOOL_NAME, namespace=NAMESPACE, native=NATIVE_NAME,
    description=DESCRIPTION, parameters=PARAMETERS, actions=_ACTION_SPECS,
)


def validate_group(args: Any) -> dict[str, Any]:
    result = validate(args, PARAMETERS)
    action = result["action"]
    if action in ("get", "thumbnail", "read"):
        require(result, ("resource",), f"media {action}")
    elif action in ("access", "albums", "list"):
        require(result, (), f"media {action}", forbid=("resource",))
    return result
