"""媒体分组（M04）操作声明与严格参数校验。"""

from __future__ import annotations

from typing import Any

from .phone_group_common import (
    RESOURCE_SCHEMA,
    action_spec,
    boolean,
    check_time_range,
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
ACTIONS = ("access", "albums", "list", "get", "thumbnail", "read", "images", "videos")
DESCRIPTION = (
    "访问手机相册与媒体：access 查询读取授权，albums 列出相册，list 分页查询图片/视频，"
    "images/videos 是类型筛选快捷方式，get 读取媒体或派生素材信息，thumbnail 读取缩略图引用，"
    "read 读取授权原件（默认最多 2 MiB）。返回手机媒体引用对象。"
)

_MEDIA_SORTS = (
    "takenAt_asc", "takenAt_desc",
    "addedAt_asc", "addedAt_desc",
    "modifiedAt_asc", "modifiedAt_desc",
    "displayName_asc", "displayName_desc",
    "sizeBytes_asc", "sizeBytes_desc",
    "durationMs_asc", "durationMs_desc",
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
        "images": boolean(description="快捷筛选图片（可与 videos 组合）"),
        "videos": boolean(description="快捷筛选视频（可与 images 组合）"),
        "mime_types": string_array(description="MIME 类型筛选", max_items=32, item_max_length=128),
        "album_id": string(description="相册 ID", max_length=512),
        "cursor": string(description="分页游标", max_length=2048),
        "from_time": integer(description="起始时间（含，Unix 毫秒）"),
        "to_time": integer(description="结束时间（不含，Unix 毫秒）"),
        "modified_after": integer(description="修改时间下限（Unix 毫秒）"),
        "limit": integer(minimum=1, maximum=200, description="页大小，默认 50，最大 200"),
        "sort": enum(_MEDIA_SORTS, description="排序方式"),
        "max_width": integer(minimum=1, maximum=2048, description="缩略图最大宽度（兼容参数）"),
        "max_height": integer(minimum=1, maximum=2048, description="缩略图最大高度（兼容参数）"),
        "width": integer(minimum=1, maximum=2048, description="缩略图宽度，默认 256"),
        "height": integer(minimum=1, maximum=2048, description="缩略图高度，默认 256"),
        "quality": integer(minimum=1, maximum=100, description="缩略图质量（兼容参数）"),
        "mime_type": enum(["image/jpeg", "image/png"], description="缩略图编码 MIME 类型"),
        "max_bytes": integer(
            minimum=1,
            maximum=2 * 1024 * 1024,
            description="最多读取字节数，默认 2 MiB，避免桥接截断",
        ),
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
        parameters=("action", "limit", "cursor"), returns="Page[Album]",
        accepts=(), side_effect="read",
    ),
    "list": action_spec(
        name="list", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "types", "images", "videos", "mime_types", "album_id", "cursor",
                    "from_time", "to_time", "modified_after", "limit", "sort"),
        returns="Page[Image|Video]", accepts=(), side_effect="read",
    ),
    "images": action_spec(
        name="images", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "mime_types", "album_id", "cursor", "from_time", "to_time",
                    "modified_after", "limit", "sort"),
        returns="Page[Image]", accepts=(), side_effect="read",
    ),
    "videos": action_spec(
        name="videos", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "mime_types", "album_id", "cursor", "from_time", "to_time",
                    "modified_after", "limit", "sort"),
        returns="Page[Video]", accepts=(), side_effect="read",
    ),
    "get": action_spec(
        name="get", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource"), returns="Image|Video|Audio",
        accepts=("Image", "Video", "Audio"), side_effect="read", required=("resource",),
    ),
    "thumbnail": action_spec(
        name="thumbnail", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "width", "height", "mime_type",
                    "max_width", "max_height", "quality"),
        returns="Image", accepts=("Image", "Video"), side_effect="read",
        required=("resource",),
    ),
    "read": action_spec(
        name="read", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "max_bytes"), returns="MediaContent",
        accepts=("Image", "Video"), side_effect="read", required=("resource",),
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
    elif action in ("access", "albums", "list", "images", "videos"):
        require(result, (), f"media {action}", forbid=("resource",))
    if action in ("list", "images", "videos"):
        check_time_range(result)
    return result
