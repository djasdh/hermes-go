"""向量存储分组（M03 + VectorActionCore）操作声明与严格参数校验。"""

from __future__ import annotations

import copy
import math
from typing import Any

from .common import ToolError, validate_schema
from .phone_group_common import (
    action_spec,
    boolean,
    check_time_range,
    integer,
    make_spec,
    object_schema,
    string,
    string_array,
)

GROUP = "vectors"
TOOL_NAME = "vectors"
NAMESPACE = "vectors"
NATIVE_NAME = "vectors"
ACTIONS = ("get", "search", "count", "stats", "upsert", "upsert_batch", "delete",
           "delete_batch", "sync")
DESCRIPTION = (
    "本机向量索引与自定义集合：get 读取向量引用（可含 include_values），search 按 vector 做同空间"
    "相似检索，count/stats 读取统计；upsert/upsert_batch/delete/delete_batch 维护显式命名的自定义集合，"
    "系统索引只读；sync 按来源分批补充建库/同步索引（保留动作）。"
)

MAX_VECTOR_DIMENSIONS = 65_536
MAX_BATCH_INPUTS = 128
MAX_COLLECTION_LENGTH = 128
MAX_SPACE_ID_LENGTH = 2_048
MAX_REF_LENGTH = 4_096
MAX_RECORD_ID_LENGTH = 8_192
MAX_INT64 = (1 << 63) - 1
MIN_INT64 = -(1 << 63)
FLOAT32_MAX = 3.4028234663852886e38
_IMAGE_KINDS = frozenset({"image", "frame", "video_frame", "photo", "screenshot"})
_AUDIO_KINDS = frozenset({"audio", "audio_clip", "audio_segment", "track"})


def _invalid(message: str) -> ToolError:
    return ToolError("INVALID_ARGUMENT", message, effect="none")


def _int64(description: str = "") -> dict[str, Any]:
    schema: dict[str, Any] = {
        "type": "integer",
        "minimum": MIN_INT64,
        "maximum": MAX_INT64,
    }
    if description:
        schema["description"] = description
    return schema


def _number(description: str = "") -> dict[str, Any]:
    schema: dict[str, Any] = {"type": "number"}
    if description:
        schema["description"] = description
    return schema


_REF_SCHEMA = {
    "type": "string",
    "minLength": 1,
    "maxLength": MAX_REF_LENGTH,
    "description": "手机签发的不透明引用，不能是路径或 URI",
}
_VECTOR_SCHEMA = {
    "description": "embedding 引用对象、vector 对象或数值数组",
    "anyOf": [
        _REF_SCHEMA,
        {"type": "object", "minProperties": 1},
        {
            "type": "array",
            "minItems": 1,
            "maxItems": MAX_VECTOR_DIMENSIONS,
            "items": {"type": "number"},
        },
    ],
}
_RESOURCE_SCHEMA = {
    "description": "embedding 引用字符串或对象",
    "anyOf": [
        {"type": "string", "minLength": 1, "maxLength": MAX_REF_LENGTH},
        {"type": "object", "minProperties": 1},
    ],
}
_INPUT_SCHEMA = {
    "description": "待嵌入文本或资源对象",
    "anyOf": [
        {"type": "string", "minLength": 1, "maxLength": 100000},
        {"type": "object", "minProperties": 1},
    ],
}
_ITEMS_SCHEMA = {
    "type": "array",
    "minItems": 0,
    "maxItems": MAX_BATCH_INPUTS,
    "items": {},
    "description": "批量操作项；逐项校验与错误隔离由设备侧完成",
}

PARAMETERS = object_schema(
    {
        "action": {"type": "string", "enum": list(ACTIONS), "description": "向量索引操作"},
        "collection": string(description="集合名称：system 为只读系统索引，写操作需显式自定义集合",
                             max_length=MAX_COLLECTION_LENGTH),
        "include_values": boolean(description="get 时是否读取有界数值"),
        "ref": _REF_SCHEMA,
        "vector": _VECTOR_SCHEMA,
        "resource": _RESOURCE_SCHEMA,
        "limit": integer(minimum=1, maximum=500, description="返回/批处理上限"),
        "top_k": integer(minimum=1, maximum=500, description="search 返回上限别名（优先 limit）"),
        "exclude_ids": string_array(description="排除的向量记录 ID", min_items=0, max_items=1000,
                                    item_max_length=MAX_RECORD_ID_LENGTH),
        "min_score": _number("最低余弦相似度（有限数值）"),
        "source_types": string_array(description="来源类型筛选", min_items=0, max_items=1000,
                                     item_max_length=4096),
        "sources": string_array(description="来源类型筛选/同步来源", min_items=0, max_items=1000,
                                item_max_length=4096),
        "source_ids": string_array(description="来源 ID 筛选", min_items=0, max_items=1000,
                                   item_max_length=8192),
        "modalities": string_array(description="模态筛选", min_items=0, max_items=1000,
                                   item_max_length=4096),
        "from_time": _int64("起始时间（含，Unix 毫秒）"),
        "to_time": _int64("结束时间（不含，Unix 毫秒）"),
        "space_id": string(description="向量空间 ID", max_length=MAX_SPACE_ID_LENGTH),
        "input": _INPUT_SCHEMA,
        "items": _ITEMS_SCHEMA,
        "id": string(description="逻辑记录 ID", max_length=MAX_REF_LENGTH),
        "record_id": string(description="设备内部记录 ID", max_length=MAX_RECORD_ID_LENGTH),
        "source_type": string(description="显式来源类型", max_length=4096),
        "source_id": string(description="显式来源 ID", max_length=8192),
        "source_version": string(description="来源版本（可为空字符串）", min_length=0, max_length=4096),
        "modality": string(description="显式模态", max_length=4096),
        "start_ms": _int64("片段起点（含，毫秒）"),
        "end_ms": _int64("片段终点（不含，毫秒）"),
        "source_time": _int64("来源时间（Unix 毫秒）"),
        "cursor": string(description="同步/分页游标", max_length=8192),
        "batch_size": integer(minimum=1, maximum=200, description="本次最多扫描的来源条数"),
        "start_date": string(description="日历开始日期 YYYY-MM-DD", max_length=10),
        "end_date": string(description="日历结束日期（不含）YYYY-MM-DD", max_length=10),
        "interval_ms": integer(minimum=1, description="视频帧采样间隔"),
        "frames_limit": integer(minimum=1, maximum=50, description="每个视频的最大采样帧数"),
        "duration_ms": integer(minimum=100, maximum=120000, description="音轨分片长度"),
        "segments_limit": integer(minimum=1, maximum=200, description="每个视频的最大音轨采样片段数"),
    },
    description="向量存储分组操作参数",
)
PARAMETERS["required"] = ["action"]

_ALLOWED_ARGS = {
    "get": {"ref", "vector", "resource", "include_values"},
    "search": {"vector", "limit", "top_k", "collection", "exclude_ids", "min_score",
               "source_types", "source_ids", "modalities", "from_time", "to_time",
               "space_id", "sources"},
    "count": {"collection", "space_id", "source_types", "source_ids", "modalities",
              "from_time", "to_time", "sources"},
    "stats": set(),
    "upsert": {"collection", "input", "vector", "id", "source_type", "source_id",
               "modality", "source_version", "space_id", "start_ms", "end_ms",
               "source_time"},
    "upsert_batch": {"collection", "items"},
    "delete": {"collection", "id", "record_id"},
    "delete_batch": {"collection", "items"},
    "sync": {"sources", "limit", "cursor", "from_time", "to_time", "modalities", "batch_size",
             "start_date", "end_date", "interval_ms", "frames_limit", "duration_ms", "segments_limit"},
}

_ACTION_SPECS = {
    "get": action_spec(
        name="get", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "ref", "vector", "resource", "include_values"),
        returns="Embedding", accepts=("Embedding",), side_effect="read",
    ),
    "search": action_spec(
        name="search", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "vector", "limit", "top_k", "collection", "exclude_ids",
                    "min_score", "source_types", "source_ids", "modalities", "from_time",
                    "to_time", "space_id", "sources"),
        returns="SearchHit[]", accepts=("Embedding", "Vector"), side_effect="read",
        required=("vector",),
    ),
    "count": action_spec(
        name="count", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "collection", "space_id", "source_types", "source_ids",
                    "modalities", "from_time", "to_time", "sources"),
        returns="VectorCount", accepts=(), side_effect="read",
    ),
    "stats": action_spec(
        name="stats", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action",), returns="VectorStats", accepts=(), side_effect="read",
    ),
    "upsert": action_spec(
        name="upsert", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "collection", "input", "vector", "id", "source_type",
                    "source_id", "modality", "source_version", "space_id", "start_ms",
                    "end_ms", "source_time"),
        returns="VectorUpsertResult", accepts=("Embedding", "Image", "Audio", "Vector"),
        side_effect="write", required=("collection",),
    ),
    "upsert_batch": action_spec(
        name="upsert_batch", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "collection", "items"), returns="BatchResult[]",
        accepts=("Embedding", "Image", "Audio", "Vector"), side_effect="write",
        required=("collection", "items"),
    ),
    "delete": action_spec(
        name="delete", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "collection", "id", "record_id"),
        returns="VectorDeleteReceipt", accepts=(), side_effect="write",
        required=("collection",),
    ),
    "delete_batch": action_spec(
        name="delete_batch", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "collection", "items"), returns="BatchResult[]",
        accepts=(), side_effect="write", required=("collection", "items"),
    ),
    "sync": action_spec(
        name="sync", tool=TOOL_NAME, native=NATIVE_NAME,
        parameters=("action", "sources", "limit", "cursor", "from_time", "to_time",
                    "modalities", "batch_size", "start_date", "end_date", "interval_ms", "frames_limit",
                    "duration_ms", "segments_limit"),
        returns="SyncReceipt", accepts=(), side_effect="write",
    ),
}
SPEC = make_spec(
    tool=TOOL_NAME, namespace=NAMESPACE, native=NATIVE_NAME,
    description=DESCRIPTION, parameters=PARAMETERS, actions=_ACTION_SPECS,
)


def _validate_schema(args: Any) -> dict[str, Any]:
    validate_schema(args, PARAMETERS)
    if not isinstance(args, dict):
        raise _invalid("参数必须是对象")
    return copy.deepcopy(args)


def _has_iso_control(text: str) -> bool:
    return any(ord(ch) <= 0x1F or 0x7F <= ord(ch) <= 0x9F for ch in text)


def _validate_reference(value: Any, label: str) -> None:
    if not isinstance(value, str):
        raise _invalid(f"{label} 必须为字符串")
    if not value.strip():
        raise _invalid(f"{label} 不能为空白")
    if len(value) > MAX_REF_LENGTH:
        raise _invalid(f"{label} 过长")
    if any(ch.isspace() or _has_iso_control(ch) for ch in value):
        raise _invalid(f"{label} 包含无效字符")
    if ("://" in value or value.startswith("/") or value.startswith("\\")
            or ".." in value or "\\" in value):
        raise _invalid(f"{label} 必须是手机签发的引用，不能是路径或 URI")


def _validate_collection_value(value: Any, label: str = "collection") -> None:
    if not isinstance(value, str):
        raise _invalid(f"{label} 必须为字符串")
    if not value.strip():
        raise _invalid(f"{label} 不能为空白")
    if len(value) > MAX_COLLECTION_LENGTH:
        raise _invalid(f"{label} 名称过长")
    if _has_iso_control(value):
        raise _invalid(f"{label} 名称包含控制字符")


def _validate_space_id(value: Any, label: str = "space_id") -> None:
    if not isinstance(value, str):
        raise _invalid(f"{label} 必须为字符串")
    if not value.strip():
        raise _invalid(f"{label} 不能为空白")
    if len(value) > MAX_SPACE_ID_LENGTH:
        raise _invalid(f"{label} 过长")
    if _has_iso_control(value):
        raise _invalid(f"{label} 包含控制字符")


def _validate_string_list(result: dict[str, Any], fields: tuple[str, ...]) -> None:
    for field in fields:
        if field not in result or result[field] is None:
            continue
        value = result[field]
        if not isinstance(value, list):
            raise _invalid(f"{field} 必须为字符串数组")
        for index, item in enumerate(value):
            if not isinstance(item, str) or not item.strip():
                raise _invalid(f"{field}[{index}] 不能为空白")


def _validate_time_range(result: dict[str, Any]) -> None:
    try:
        check_time_range(result)
    except ToolError as exc:
        raise _invalid(exc.message) from None


def _validate_numeric_vector(value: Any, label: str) -> None:
    if not isinstance(value, list):
        raise _invalid(f"{label} 必须为数值数组")
    if not 1 <= len(value) <= MAX_VECTOR_DIMENSIONS:
        raise _invalid(f"{label} 长度必须在 1..{MAX_VECTOR_DIMENSIONS} 范围内")
    has_nonzero = False
    for index, item in enumerate(value):
        if isinstance(item, bool) or not isinstance(item, (int, float)):
            raise _invalid(f"{label}[{index}] 必须为数字")
        number = float(item)
        if not math.isfinite(number) or abs(number) > FLOAT32_MAX:
            raise _invalid(f"{label}[{index}] 不是有限值")
        if number != 0.0:
            has_nonzero = True
    if not has_nonzero:
        raise _invalid(f"{label} 不能为零向量")


def _validate_embedding_ref(value: Any, label: str) -> None:
    if not isinstance(value, dict):
        raise _invalid(f"{label} 必须为 embedding 引用对象")
    if value.get("kind") != "embedding":
        raise _invalid(f"{label}.kind 必须为 embedding")
    ref = value.get("ref")
    version = value.get("version")
    if not isinstance(ref, str) or not isinstance(version, str):
        raise _invalid(f"{label}.ref 与 {label}.version 必须为字符串")
    if not ref.strip() or not version.strip():
        raise _invalid(f"{label}.ref 与 {label}.version 不能为空白")
    _validate_reference(ref, f"{label}.ref")
    if "space_id" in value and value["space_id"] is not None:
        _validate_space_id(value["space_id"], f"{label}.space_id")
    if "dimensions" in value and value["dimensions"] is not None:
        dimensions = value["dimensions"]
        if isinstance(dimensions, bool) or not isinstance(dimensions, int):
            raise _invalid(f"{label}.dimensions 必须为整数")


def _validate_vector_map(value: Any, label: str) -> None:
    if not isinstance(value, dict):
        raise _invalid(f"{label} 必须为 embedding 或 vector 对象")
    kind = value.get("kind")
    if kind == "embedding":
        _validate_embedding_ref(value, label)
        return
    if kind != "vector":
        raise _invalid(f"{label} 必须为 embedding 对象、数值数组或 vector 对象")
    vector = value.get("values")
    if vector is None:
        vector = value.get("vector")
    if vector is None:
        raise _invalid(f"{label} 缺少 values")
    _validate_numeric_vector(vector, label)
    if "space_id" in value and value["space_id"] is not None:
        _validate_space_id(value["space_id"], f"{label}.space_id")
    if "dimensions" in value and value["dimensions"] is not None:
        dimensions = value["dimensions"]
        if isinstance(dimensions, bool) or not isinstance(dimensions, int):
            raise _invalid(f"{label}.dimensions 必须为整数")


def _validate_vector_arg(value: Any, label: str) -> None:
    if isinstance(value, list):
        _validate_numeric_vector(value, label)
    elif isinstance(value, dict):
        _validate_vector_map(value, label)
    elif isinstance(value, str):
        raise _invalid(f"{label} 必须为 embedding 对象、vector 对象或数值数组")
    else:
        raise _invalid(f"{label} 必须为 embedding 对象或数值数组")


def _validate_get_reference(value: Any, label: str) -> None:
    if isinstance(value, str):
        _validate_reference(value, label)
    elif isinstance(value, dict):
        _validate_embedding_ref(value, label)
    else:
        raise _invalid(f"{label} 必须为 embedding 引用对象或字符串引用")


def _validate_input_value(value: Any, label: str) -> None:
    if isinstance(value, str):
        if not value.strip():
            raise _invalid(f"{label} 不能为空白")
        return
    if not isinstance(value, dict):
        raise _invalid(f"{label} 必须为文本或资源对象")
    kind = value.get("kind")
    if not isinstance(kind, str) or not kind.strip():
        raise _invalid(f"{label}.kind 必须为非空字符串")
    if kind == "embedding":
        _validate_embedding_ref(value, label)
        return
    if kind not in _IMAGE_KINDS and kind not in _AUDIO_KINDS:
        raise _invalid(f"不支持的资源类型：{kind}")
    ref = value.get("ref")
    if not isinstance(ref, str):
        raise _invalid(f"{label}.ref 必须为字符串")
    _validate_reference(ref, f"{label}.ref")
    if "version" in value and value["version"] is not None and not isinstance(value["version"], str):
        raise _invalid(f"{label}.version 必须为字符串或 null")
    times = {}
    for field in ("start_ms", "end_ms", "source_time"):
        if field in value and value[field] is not None:
            item = value[field]
            if isinstance(item, bool) or not isinstance(item, int):
                raise _invalid(f"{label}.{field} 必须为整数")
            times[field] = item
    start = times.get("start_ms")
    end = times.get("end_ms")
    if start is not None and start < 0:
        raise _invalid(f"{label}.start_ms 不能为负数")
    if end is not None:
        if end < 0:
            raise _invalid(f"{label}.end_ms 不能为负数")
        if start is None:
            raise _invalid(f"{label}.end_ms 需要同时提供 start_ms")
        if end < start:
            raise _invalid(f"{label}.end_ms 不能小于 start_ms")


def _validate_start_end(result: dict[str, Any]) -> None:
    start = result.get("start_ms")
    end = result.get("end_ms")
    if start is not None and start < 0:
        raise _invalid("start_ms 不能为负数")
    if end is None:
        return
    if end < 0:
        raise _invalid("end_ms 不能为负数")
    input_value = result.get("input")
    effective_start = start
    if effective_start is None and isinstance(input_value, dict):
        raw_start = input_value.get("start_ms")
        if isinstance(raw_start, int) and not isinstance(raw_start, bool):
            effective_start = raw_start
    if effective_start is not None:
        if end < effective_start:
            raise _invalid("end_ms 不能小于 start_ms")
        return
    is_embedding_ref = isinstance(input_value, dict) and input_value.get("kind") == "embedding"
    if not is_embedding_ref:
        raise _invalid("提供 end_ms 时必须同时提供 start_ms")


def _validate_collection_required(result: dict[str, Any], action: str) -> None:
    if "collection" not in result:
        raise _invalid(f"vectors.{action} 需要显式 collection")
    _validate_collection_value(result["collection"])


def _validate_collection_optional(result: dict[str, Any]) -> None:
    if "collection" in result and result["collection"] is not None:
        _validate_collection_value(result["collection"])


def validate_group(args: Any) -> dict[str, Any]:
    result = _validate_schema(args)
    action = result["action"]
    unknown = sorted(set(result) - {"action"} - _ALLOWED_ARGS[action])
    if unknown:
        raise _invalid(f"vectors.{action} 不支持参数：{', '.join(unknown)}")

    if action == "get":
        present = [key for key in ("ref", "vector", "resource")
                   if key in result and result[key] is not None]
        if len(present) != 1:
            raise _invalid("vectors.get 需要且只能提供 ref、vector、resource 之一")
        if "ref" in result and result["ref"] is not None:
            _validate_reference(result["ref"], "ref")
        elif "vector" in result and result["vector"] is not None:
            _validate_get_reference(result["vector"], "vector")
        else:
            _validate_get_reference(result["resource"], "resource")
        return result

    if action == "search":
        if "vector" not in result or result["vector"] is None:
            raise _invalid("缺少参数 vector")
        if isinstance(result["vector"], str) and result["vector"].startswith("embedding:"):
            _validate_reference(result["vector"], "vector")
        else:
            _validate_vector_arg(result["vector"], "vector")
        _validate_collection_optional(result)
        if "space_id" in result and result["space_id"] is not None:
            _validate_space_id(result["space_id"])
        _validate_string_list(result, ("exclude_ids", "source_types", "sources",
                                       "source_ids", "modalities"))
        _validate_time_range(result)
        if "limit" in result and result["limit"] is not None:
            if not 1 <= result["limit"] <= 100:
                raise _invalid("limit 必须在 1..100 范围内")
        elif "top_k" in result and result["top_k"] is not None:
            if not 1 <= result["top_k"] <= 100:
                raise _invalid("top_k 必须在 1..100 范围内")
        return result

    if action == "count":
        _validate_collection_optional(result)
        if "space_id" in result and result["space_id"] is not None:
            _validate_space_id(result["space_id"])
        _validate_string_list(result, ("source_types", "sources", "source_ids", "modalities"))
        _validate_time_range(result)
        return result

    if action == "stats":
        return result

    if action == "upsert":
        _validate_collection_required(result, action)
        has_input = "input" in result and result["input"] is not None
        has_vector = "vector" in result and result["vector"] is not None
        if has_input == has_vector:
            raise _invalid("自定义集合 upsert 需要且只能提供 input 或 vector 之一")
        if has_input:
            _validate_input_value(result["input"], "input")
        else:
            _validate_vector_arg(result["vector"], "vector")
        for field in ("id", "source_type", "source_id", "modality"):
            if field in result and result[field] is not None:
                value = result[field]
                if not isinstance(value, str) or not value.strip():
                    raise _invalid(f"{field} 不能为空白")
        if "space_id" in result and result["space_id"] is not None:
            _validate_space_id(result["space_id"])
        _validate_start_end(result)
        return result

    if action == "upsert_batch":
        _validate_collection_required(result, action)
        if "items" not in result or not isinstance(result["items"], list):
            raise _invalid("items 必须为数组")
        return result

    if action == "delete":
        _validate_collection_required(result, action)
        has_id = "id" in result and result["id"] is not None
        has_record = "record_id" in result and result["record_id"] is not None
        if has_id == has_record:
            raise _invalid("删除需要且只能提供 id 或 record_id 之一")
        if has_id:
            value = result["id"]
            if not isinstance(value, str) or not value.strip():
                raise _invalid("id 不能为空白")
            if _has_iso_control(value):
                raise _invalid("id 无效")
            if len(value) > MAX_REF_LENGTH:
                raise _invalid("id 过长")
        else:
            value = result["record_id"]
            if not isinstance(value, str) or not value.strip():
                raise _invalid("record_id 不能为空白")
            if _has_iso_control(value):
                raise _invalid("record_id 无效")
            if len(value) > MAX_RECORD_ID_LENGTH:
                raise _invalid("record_id 过长")
        return result

    if action == "delete_batch":
        _validate_collection_required(result, action)
        if "items" not in result or not isinstance(result["items"], list):
            raise _invalid("items 必须为数组")
        return result

    if action == "sync":
        if result.get("limit", 1) > 200:
            raise _invalid("同步批次不能超过 200 条")
        _validate_string_list(result, ("sources", "modalities"))
        if "sources" in result and result["sources"] is not None:
            if len(result["sources"]) > 32 or any(len(item) > 64 for item in result["sources"]):
                raise _invalid("sources 超过同步上限")
        if "modalities" in result and result["modalities"] is not None:
            if len(result["modalities"]) > 16 or any(len(item) > 32 for item in result["modalities"]):
                raise _invalid("modalities 超过同步上限")
        for field in ("from_time", "to_time"):
            if field in result and result[field] is not None and result[field] < 0:
                raise _invalid(f"{field} 不能为负数")
        _validate_time_range(result)
        return result

    raise _invalid(f"未知 vectors 动作：{action}")
