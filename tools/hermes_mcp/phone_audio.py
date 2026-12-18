"""音频分组（M06）操作声明与严格参数校验。"""

from __future__ import annotations

from typing import Any

from .phone_group_common import (
    INT_MAX,
    RESOURCE_SCHEMA,
    action_spec,
    enum,
    integer,
    invalid,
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
    "读取视频音轨并抽取片段：tracks 分页列出音轨，extract 抽取 [start_ms,end_ms) 音频片段，"
    "segments 分页分块读取音频。返回可继续读取和向量化的音频引用。"
)

_MAX_AUDIO_RANGE_MS = 120000
_DEFAULT_CHUNK_MS = 30000

PARAMETERS = object_schema(
    {
        "action": enum(ACTIONS, description="音频操作"),
        "resource": RESOURCE_SCHEMA,
        "track_index": integer(maximum=INT_MAX, description="音轨序号，从 0 开始"),
        "start_ms": integer(description="片段起点（含，毫秒）"),
        "end_ms": integer(description="片段终点（不含，毫秒）"),
        "sample_rate": integer(minimum=8000, maximum=384000, description="采样率，默认 16000，最大 384000"),
        "channels": integer(minimum=1, maximum=8, description="声道数，默认 1"),
        "encoding": enum(["PCM_S16LE"], description="PCM 编码，仅支持 PCM_S16LE"),
        "chunk_duration_ms": integer(
            minimum=100,
            maximum=_MAX_AUDIO_RANGE_MS,
            description="分块时长，默认 30000，范围 100..120000",
        ),
        "overlap_ms": integer(
            minimum=0,
            maximum=_MAX_AUDIO_RANGE_MS - 1,
            description="分块重叠，必须小于 chunk_duration_ms",
        ),
        "cursor": string(description="分页游标", max_length=2048),
        "limit": integer(minimum=1, maximum=200, description="页大小，默认 50，最大 200"),
    },
    description="音频分组操作参数",
)
PARAMETERS["required"] = ["action"]

_ACTION_SPECS = {
    "tracks": action_spec(
        name="tracks", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "limit", "cursor"), returns="Page[AudioTrack]",
        accepts=("Video",), side_effect="read", required=("resource",),
    ),
    "extract": action_spec(
        name="extract", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "track_index", "start_ms", "end_ms",
                    "sample_rate", "channels", "encoding"),
        returns="Audio", accepts=("Video",), side_effect="read",
        required=("resource", "start_ms"),
    ),
    "segments": action_spec(
        name="segments", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "resource", "track_index", "start_ms", "end_ms",
                    "sample_rate", "channels", "encoding", "chunk_duration_ms", "overlap_ms",
                    "limit", "cursor"),
        returns="Page[Audio]", accepts=("Video",), side_effect="read",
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
    if "start_ms" in result and "end_ms" in result:
        if result["end_ms"] <= result["start_ms"]:
            raise invalid("end_ms 必须大于 start_ms")
        if result["end_ms"] - result["start_ms"] > _MAX_AUDIO_RANGE_MS:
            raise invalid(f"音频区间不能超过 {_MAX_AUDIO_RANGE_MS} 毫秒")
    chunk_ms = result.get("chunk_duration_ms", _DEFAULT_CHUNK_MS)
    overlap_ms = result.get("overlap_ms", 0)
    if overlap_ms >= chunk_ms:
        raise invalid("overlap_ms 必须小于 chunk_duration_ms")
    return result
