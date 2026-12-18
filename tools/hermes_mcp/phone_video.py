"""视频分组（M05）操作声明与严格参数校验。"""

from __future__ import annotations

from typing import Any

from .phone_group_common import (
    RESOURCE_SCHEMA,
    action_spec,
    boolean,
    check_range,
    enum,
    integer,
    make_spec,
    object_schema,
    require,
    string,
    validate,
)

GROUP = "video"
TOOL_NAME = "video"
NAMESPACE = "video"
NATIVE_NAME = "video"
ACTIONS = ("info", "frame", "frames", "segment")
DESCRIPTION = (
    "读取视频信息与画面：info 返回时长/尺寸/音轨数，frame 按 position_ms 抽取实际时间帧，"
    "frames 按区间逐帧读取。返回可继续读取的图片帧引用。"
)

PARAMETERS = object_schema(
    {
        "action": enum(ACTIONS, description="视频操作"),
        "resource": RESOURCE_SCHEMA,
        "position_ms": integer(description="指定帧位置（相对视频起点，毫秒）"),
        "start_ms": integer(description="区间起点（含，毫秒）"),
        "end_ms": integer(description="区间终点（不含，毫秒）"),
        "interval_ms": integer(minimum=1, maximum=3_600_000, description="抽帧间隔（毫秒）"),
        "max_frames": integer(minimum=1, maximum=50, description="最多返回帧数"),
        "max_width": integer(minimum=1, maximum=16384, description="最大宽度"),
        "max_height": integer(minimum=1, maximum=16384, description="最大高度"),
        "width": integer(minimum=1, maximum=16384, description="目标宽度"),
        "height": integer(minimum=1, maximum=16384, description="目标高度"),
        "quality": integer(minimum=1, maximum=100, description="编码质量"),
        "mime_type": string(max_length=128, description="输出图片 MIME 类型"),
        "key_frame_only": boolean(description="只返回关键帧"),
        "apply_rotation": boolean(description="应用旋转信息"),
    },
    description="视频分组操作参数",
)
PARAMETERS["required"] = ["action"]

_ACTION_SPECS = {
    "segment": action_spec(
        name="segment", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "start_ms", "end_ms"), returns="Video",
        accepts=("Video",), required=("resource", "start_ms", "end_ms"),
    ),
    "info": action_spec(
        name="info", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource"), returns="VideoInfo",
        accepts=("Video",), side_effect="read", required=("resource",),
    ),
    "frame": action_spec(
        name="frame", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "position_ms", "max_width", "max_height",
                    "width", "height", "quality", "mime_type", "apply_rotation"),
        returns="Image", accepts=("Video",), side_effect="read",
        required=("resource", "position_ms"),
    ),
    "frames": action_spec(
        name="frames", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "start_ms", "end_ms", "interval_ms", "max_frames",
                    "max_width", "max_height", "quality", "mime_type", "key_frame_only",
                    "apply_rotation"),
        returns="FramePage", accepts=("Video",), side_effect="read", required=("resource",),
    ),
}
SPEC = make_spec(
    tool=TOOL_NAME, namespace=NAMESPACE, native=NATIVE_NAME,
    description=DESCRIPTION, parameters=PARAMETERS, actions=_ACTION_SPECS,
)


def validate_group(args: Any) -> dict[str, Any]:
    result = validate(args, PARAMETERS)
    action = result["action"]
    require(result, ("resource",), f"video {action}")
    if action == "frame":
        require(result, ("resource", "position_ms"), "video frame")
    if action == "segment":
        require(result, ("resource", "start_ms", "end_ms"), "video segment")
    check_range(result)
    return result
