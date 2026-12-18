"""视频分组（M05）操作声明与严格参数校验。"""

from __future__ import annotations

from typing import Any

from .phone_group_common import (
    INT_MAX,
    RESOURCE_SCHEMA,
    action_spec,
    boolean,
    enum,
    integer,
    invalid,
    make_spec,
    object_schema,
    require,
    validate,
)

GROUP = "video"
TOOL_NAME = "video"
NAMESPACE = "video"
NATIVE_NAME = "video"
ACTIONS = ("info", "frame", "frames", "segment", "audio")
DESCRIPTION = (
    "读取视频信息与画面：info 返回时长/尺寸/音轨数，frame 按 position_ms 抽取实际时间帧，"
    "frames 按区间逐帧读取，segment 生成相对位置可继续读取的视频片段引用，"
    "audio 从视频抽取声音片段。返回可继续读取的图片/视频/音频引用。"
)

_MAX_SEGMENT_MS = 120000
_MAX_AUDIO_RANGE_MS = 120000
_FRAME_MIME_TYPES = ("image/jpeg", "image/png", "image/webp")

PARAMETERS = object_schema(
    {
        "action": enum(ACTIONS, description="视频操作"),
        "resource": RESOURCE_SCHEMA,
        "position_ms": integer(minimum=0, description="指定帧位置（相对资源起点，毫秒）"),
        "start_ms": integer(minimum=0, description="区间起点（含，毫秒）"),
        "end_ms": integer(minimum=0, description="区间终点（不含，毫秒）"),
        "duration_ms": integer(
            minimum=1,
            maximum=_MAX_SEGMENT_MS,
            description="片段时长（segment 的 end_ms 替代参数，毫秒）",
        ),
        "interval_ms": integer(minimum=1, description="抽帧间隔（毫秒）"),
        "max_frames": integer(minimum=1, maximum=50, description="最多返回帧数，默认 10，最大 50"),
        "limit": integer(minimum=1, maximum=50, description="max_frames 的别名，最大 50"),
        "max_width": integer(minimum=1, description="最大宽度"),
        "max_height": integer(minimum=1, description="最大高度"),
        "quality": integer(minimum=0, maximum=100, description="编码质量 0..100"),
        "mime_type": enum(_FRAME_MIME_TYPES, description="输出图片 MIME 类型"),
        "key_frame_only": boolean(description="只返回关键帧"),
        "apply_rotation": boolean(description="应用旋转信息"),
        "track_index": integer(maximum=INT_MAX, description="音轨序号，从 0 开始"),
        "sample_rate": integer(minimum=8000, maximum=384000, description="采样率，默认 16000"),
        "channels": integer(minimum=1, maximum=8, description="声道数，默认 1"),
        "encoding": enum(["PCM_S16LE"], description="PCM 编码，仅支持 PCM_S16LE"),
    },
    description="视频分组操作参数",
)
PARAMETERS["required"] = ["action"]

_ACTION_SPECS = {
    "info": action_spec(
        name="info", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource"), returns="VideoInfo",
        accepts=("Video",), side_effect="read", required=("resource",),
    ),
    "frame": action_spec(
        name="frame", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "position_ms", "max_width", "max_height",
                    "quality", "mime_type", "apply_rotation"),
        returns="Image", accepts=("Video",), side_effect="read",
        required=("resource", "position_ms"),
    ),
    "frames": action_spec(
        name="frames", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "start_ms", "end_ms", "interval_ms", "max_frames",
                    "limit", "max_width", "max_height", "quality", "mime_type",
                    "key_frame_only", "apply_rotation"),
        returns="Page[Image]", accepts=("Video",), side_effect="read",
        required=("resource", "interval_ms"),
    ),
    "segment": action_spec(
        name="segment", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "start_ms", "end_ms", "duration_ms"),
        returns="Video", accepts=("Video",), side_effect="read",
        required=("resource",),
    ),
    "audio": action_spec(
        name="audio", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "track_index", "start_ms", "end_ms",
                    "sample_rate", "channels", "encoding"),
        returns="Audio", accepts=("Video",), side_effect="read",
        required=("resource", "start_ms"),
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
    elif action == "frames":
        require(result, ("resource", "interval_ms"), "video frames")
    elif action == "audio":
        require(result, ("resource", "start_ms"), "video audio")

    start_ms = result.get("start_ms", 0)
    if "end_ms" in result:
        if result["end_ms"] <= start_ms:
            raise invalid("end_ms 必须大于 start_ms")
        if action in ("segment", "audio") and result["end_ms"] - start_ms > _MAX_AUDIO_RANGE_MS:
            raise invalid(f"区间不能超过 {_MAX_AUDIO_RANGE_MS} 毫秒")

    if action == "segment":
        has_end = "end_ms" in result
        has_duration = "duration_ms" in result
        if not has_end and not has_duration:
            raise invalid("video segment 需要 end_ms 或 duration_ms")
        if has_end:
            if result["end_ms"] - start_ms > _MAX_SEGMENT_MS:
                raise invalid(f"视频片段不能超过 {_MAX_SEGMENT_MS} 毫秒")
        elif result["duration_ms"] > _MAX_SEGMENT_MS:
            raise invalid(f"视频片段不能超过 {_MAX_SEGMENT_MS} 毫秒")
    return result
