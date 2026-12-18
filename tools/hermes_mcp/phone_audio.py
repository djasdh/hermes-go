"""音频分组（M06）操作声明与严格参数校验。"""

from __future__ import annotations

from typing import Any

from .phone_group_common import (
    INT_MAX,
    RESOURCE_SCHEMA,
    action_spec,
    check_range,
    enum,
    integer,
    make_spec,
    object_schema,
    require,
    string,
    validate,
)

GROUP = "audio"
TOOL_NAME = "audio"
NAMESPACE = "audio"
NATIVE_NAME = "audio"
ACTIONS = ("tracks", "extract", "segments")
DESCRIPTION = (
    "读取视频/音频音轨并抽取片段：tracks 列出音轨，extract 抽取 [start_ms,end_ms) 音频片段，"
    "segments 分块读取音频。返回可继续读取和向量化的音频引用。"
)

PARAMETERS = object_schema(
    {
        "action": enum(ACTIONS, description="音频操作"),
        "resource": RESOURCE_SCHEMA,
        "track_index": integer(maximum=INT_MAX, description="音轨序号，从 0 开始"),
        "start_ms": integer(description="片段起点（含，毫秒）"),
        "end_ms": integer(description="片段终点（不含，毫秒）"),
        "sample_rate": integer(minimum=8000, maximum=192000, description="采样率，默认 16000"),
        "channels": integer(minimum=1, maximum=8, description="声道数，默认 1"),
        "encoding": string(max_length=64, description="PCM 编码，默认 PCM_S16LE"),
        "chunk_duration_ms": integer(minimum=1, maximum=600000, description="分块时长"),
        "overlap_ms": integer(minimum=0, maximum=600000, description="分块重叠"),
    },
    description="音频分组操作参数",
)
PARAMETERS["required"] = ["action"]

_ACTION_SPECS = {
    "tracks": action_spec(
        name="tracks", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource"), returns="AudioTrack[]",
        accepts=("Video", "Audio"), side_effect="read", required=("resource",),
    ),
    "extract": action_spec(
        name="extract", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "track_index", "start_ms", "end_ms",
                    "sample_rate", "channels", "encoding"),
        returns="Audio", accepts=("Video", "Audio"), side_effect="read",
        required=("resource", "start_ms"),
    ),
    "segments": action_spec(
        name="segments", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "track_index", "start_ms", "end_ms",
                    "sample_rate", "channels", "encoding", "chunk_duration_ms", "overlap_ms"),
        returns="AudioSegmentPage", accepts=("Video", "Audio"), side_effect="read",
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
    if action == "tracks":
        require(result, ("resource",), "audio tracks")
    else:
        require(result, ("resource", "start_ms"), f"audio {action}")
    check_range(result)
    if "chunk_duration_ms" in result and "overlap_ms" in result:
        if result["overlap_ms"] >= result["chunk_duration_ms"]:
            from .phone_group_common import invalid

            raise invalid("overlap_ms 必须小于 chunk_duration_ms")
    return result
