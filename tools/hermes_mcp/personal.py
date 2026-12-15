"""个人助理工具的定义与参数校验。

只依赖 Python 标准库，供独立 MCP 服务与后端分发层共用。
"""

from __future__ import annotations

import math
import re
from datetime import date, datetime
from typing import Any
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from .common import ToolError, check_timezone_match, validate_schema


_ISO_PATTERN = re.compile(
    r"^\d{4}-\d{2}-\d{2}[Tt]\d{2}:\d{2}"
    r"(?::\d{2}(?:\.\d{1,6})?)?"
    r"(?:[Zz]|[+-]\d{2}:?\d{2})$"
)
_DATE_PATTERN = re.compile(r"^\d{4}-\d{2}-\d{2}$")
_OFFSET_PATTERN = re.compile(r"^([+-])(\d{2}):(\d{2})$")
_PACKAGE_PATTERN = r"^[A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)*$"


def _invalid(message: str, *, details: dict[str, Any] | None = None) -> ToolError:
    return ToolError("INVALID_ARGUMENT", message, effect="none", details=details)


def _trim_string(value: str, field: str, *, max_length: int, allow_newlines: bool = False) -> str:
    text = value.strip()
    if not text:
        raise _invalid(f"{field} 不能为空")
    if len(text) > max_length:
        raise _invalid(f"{field} 过长（最多 {max_length} 个字符）")
    for character in text:
        code = ord(character)
        if code == 127 or (code < 32 and not (allow_newlines and character in "\n\r\t")):
            raise _invalid(f"{field} 不能包含控制字符")
    return text


def _validate_timezone(value: str, field: str = "timezone") -> str:
    text = value.strip()
    if not text:
        raise _invalid(f"{field} 不能为空")
    if len(text) > 64:
        raise _invalid(f"{field} 过长")
    if text in ("UTC", "Z", "Etc/UTC"):
        if text == "Z":
            return "UTC"
        return text
    offset_match = _OFFSET_PATTERN.fullmatch(text)
    if offset_match is not None:
        hours = int(offset_match.group(2))
        minutes = int(offset_match.group(3))
        if hours > 23 or minutes > 59:
            raise _invalid(f"{field} 不是合法时区偏移")
        return text
    try:
        ZoneInfo(text)
    except (ZoneInfoNotFoundError, ValueError):
        raise _invalid(f"{field} 不是合法时区") from None
    return text


def _parse_aware_iso8601(value: str, field: str) -> datetime:
    text = value.strip()
    if not text or len(text) > 64 or _ISO_PATTERN.fullmatch(text) is None:
        raise _invalid(f"{field} 必须是带时区的 ISO8601 时间")
    offset_match = re.search(r"([+-])(\d{2}):?(\d{2})$", text)
    if offset_match is not None:
        hours = int(offset_match.group(2))
        minutes = int(offset_match.group(3))
        if hours > 23 or minutes >= 60:
            raise _invalid(f"{field} 的时区偏移不合法")
    normalized = text
    if normalized.endswith(("Z", "z")):
        normalized = normalized[:-1] + "+00:00"
    try:
        parsed = datetime.fromisoformat(normalized)
    except ValueError:
        raise _invalid(f"{field} 不是合法的 ISO8601 时间") from None
    if parsed.tzinfo is None or parsed.utcoffset() is None:
        raise _invalid(f"{field} 必须带时区")
    return parsed


def _validate_date(value: str, field: str = "date") -> str:
    text = value.strip()
    if _DATE_PATTERN.fullmatch(text) is None:
        raise _invalid(f"{field} 必须是 YYYY-MM-DD 日期")
    try:
        date.fromisoformat(text)
    except ValueError:
        raise _invalid(f"{field} 不是有效日期") from None
    return text


TOOLS: dict[str, tuple[str, dict[str, Any]]] = {
    "photos_recent": (
        "列出手机相册里最近的照片（新的在前），可按相册筛选并分页。",
        {
            "type": "object",
            "properties": {
                "limit": {
                    "type": "integer",
                    "minimum": 1,
                    "maximum": 50,
                    "description": "最多返回几张，1–50，默认 20",
                },
                "offset": {
                    "type": "integer",
                    "minimum": 0,
                    "description": "跳过前几张，默认 0",
                },
                "album": {
                    "type": "string",
                    "minLength": 1,
                    "maxLength": 200,
                    "description": "只列出这个相册里的照片",
                },
            },
            "additionalProperties": False,
        },
    ),
    "photo_view": (
        "查看相册里的一张照片。id 取自 photos_recent，返回照片信息与缩小后的图片。",
        {
            "type": "object",
            "properties": {
                "id": {
                    "type": "string",
                    "minLength": 1,
                    "maxLength": 256,
                    "description": "photos_recent 返回的照片编号",
                },
                "max_edge": {
                    "type": "integer",
                    "minimum": 64,
                    "maximum": 2048,
                    "description": "图片长边上限（像素），默认 1280",
                },
            },
            "required": ["id"],
            "additionalProperties": False,
        },
    ),
    "notify_user": (
        "在手机或宿主上给用户发一条本地通知。",
        {
            "type": "object",
            "properties": {
                "text": {
                    "type": "string",
                    "minLength": 1,
                    "maxLength": 2000,
                    "description": "通知正文",
                },
                "title": {
                    "type": "string",
                    "minLength": 1,
                    "maxLength": 100,
                    "description": "通知标题，可省略",
                },
            },
            "required": ["text"],
            "additionalProperties": False,
        },
    ),
    "recent_notices": (
        "读取用户已授权应用的活动通知摘要；只返回有权限且当前仍在通知栏里的通知。",
        {
            "type": "object",
            "properties": {
                "package": {
                    "type": "string",
                    "minLength": 1,
                    "maxLength": 255,
                    "pattern": _PACKAGE_PATTERN,
                    "description": "只看这个 Android 包名的通知",
                },
                "limit": {
                    "type": "integer",
                    "minimum": 1,
                    "maximum": 50,
                    "description": "最多返回几条，1–50，默认 20",
                },
                "include_content": {
                    "type": "boolean",
                    "description": "是否包含通知标题和正文，默认 false",
                },
            },
            "additionalProperties": False,
        },
    ),
    "map_open": (
        "在地图应用里打开一个完整地址或经纬度，可指定地图与出行/搜索方式。",
        {
            "type": "object",
            "properties": {
                "address": {
                    "type": "string",
                    "minLength": 1,
                    "maxLength": 500,
                    "description": "完整地址或地点名称；与 lat+lng 二选一",
                },
                "lat": {
                    "type": "number",
                    "minimum": -90,
                    "maximum": 90,
                    "description": "纬度；与 lng 一起提供",
                },
                "lng": {
                    "type": "number",
                    "minimum": -180,
                    "maximum": 180,
                    "description": "经度；与 lat 一起提供",
                },
                "map": {
                    "type": "string",
                    "enum": ["amap", "baidu", "system"],
                    "description": "使用的地图：amap、baidu 或 system",
                },
                "mode": {
                    "type": "string",
                    "enum": ["search", "drive", "walk", "transit", "ride"],
                    "description": "打开方式：search、drive、walk、transit 或 ride",
                },
            },
            "oneOf": [
                {"required": ["address"]},
                {"required": ["lat", "lng"]},
            ],
            "additionalProperties": False,
        },
    ),
    "reminder": (
        "创建、查看、修改或取消一条本地提醒。时间必须是带时区的 ISO8601 字符串。",
        {
            "type": "object",
            "properties": {
                "action": {
                    "type": "string",
                    "enum": ["create", "list", "update", "cancel"],
                    "description": "操作：create、list、update 或 cancel",
                },
                "id": {
                    "type": "string",
                    "minLength": 1,
                    "maxLength": 128,
                    "description": "提醒编号，update / cancel 必填",
                },
                "text": {
                    "type": "string",
                    "minLength": 1,
                    "maxLength": 1000,
                    "description": "提醒内容",
                },
                "time": {
                    "type": "string",
                    "minLength": 1,
                    "maxLength": 64,
                    "description": "提醒时间，带时区的 ISO8601，例如 2026-12-16T09:00:00+08:00",
                },
                "timezone": {
                    "type": "string",
                    "minLength": 1,
                    "maxLength": 64,
                    "description": "IANA 时区名或时区偏移，可选",
                },
                "start": {
                    "type": "string",
                    "minLength": 1,
                    "maxLength": 64,
                    "description": "list 起始时间，带时区的 ISO8601",
                },
                "end": {
                    "type": "string",
                    "minLength": 1,
                    "maxLength": 64,
                    "description": "list 结束时间，带时区的 ISO8601",
                },
                "limit": {
                    "type": "integer",
                    "minimum": 1,
                    "maximum": 100,
                    "description": "list 最多返回几条",
                },
            },
            "required": ["action"],
            "oneOf": [
                {
                    "required": ["action", "text", "time"],
                    "properties": {"action": {"const": "create"}},
                },
                {
                    "required": ["action"],
                    "properties": {"action": {"const": "list"}},
                },
                {
                    "required": ["action", "id"],
                    "properties": {"action": {"const": "update"}},
                },
                {
                    "required": ["action", "id"],
                    "properties": {"action": {"const": "cancel"}},
                },
            ],
            "additionalProperties": False,
        },
    ),
    "public_lookup": (
        "查证公开信息（如某地某天是否开放），返回带证据链接与原文引用的核实结论；无法核实时不假装已核实。",
        {
            "type": "object",
            "properties": {
                "question": {
                    "type": "string",
                    "minLength": 1,
                    "maxLength": 1000,
                    "description": "要查证的问题",
                },
                "place": {
                    "type": "string",
                    "minLength": 1,
                    "maxLength": 200,
                    "description": "地点名称，可选",
                },
                "city": {
                    "type": "string",
                    "minLength": 1,
                    "maxLength": 100,
                    "description": "城市，可选",
                },
                "date": {
                    "type": "string",
                    "minLength": 10,
                    "maxLength": 10,
                    "pattern": r"^\d{4}-\d{2}-\d{2}$",
                    "description": "所问日期 YYYY-MM-DD，可选",
                },
                "timezone": {
                    "type": "string",
                    "minLength": 1,
                    "maxLength": 64,
                    "description": "所问地点的 IANA 时区，可选",
                },
            },
            "required": ["question"],
            "additionalProperties": False,
        },
    ),
}


def validate(name: str, args: Any) -> dict[str, Any]:
    """校验参数并补充默认值/语义约束，返回新的规范化参数对象。"""

    entry = TOOLS.get(name)
    if entry is None:
        raise ToolError("UNKNOWN_TOOL", f"未知的个人助理工具：{name}", effect="none")
    schema = entry[1]
    try:
        validate_schema(args, schema)
    except ToolError as error:
        if error.code in ("invalid_arguments", "invalid_schema"):
            raise ToolError(
                "INVALID_ARGUMENT",
                error.message,
                effect="none",
                details=error.details if isinstance(error.details, dict) else None,
            ) from None
        raise
    if not isinstance(args, dict):
        raise _invalid("参数必须是对象")

    if name == "photos_recent":
        result: dict[str, Any] = {
            "limit": args.get("limit", 20),
            "offset": args.get("offset", 0),
        }
        if "album" in args:
            album = _trim_string(args["album"], "album", max_length=200)
            result["album"] = album
        return result

    if name == "photo_view":
        photo_id = _trim_string(args["id"], "id", max_length=256)
        return {"id": photo_id, "max_edge": args.get("max_edge", 1280)}

    if name == "notify_user":
        text = _trim_string(args["text"], "text", max_length=2000, allow_newlines=True)
        result = {"text": text}
        if "title" in args:
            result["title"] = _trim_string(args["title"], "title", max_length=100)
        return result

    if name == "recent_notices":
        result = {
            "limit": args.get("limit", 20),
            "include_content": args.get("include_content", False),
        }
        if "package" in args:
            package = args["package"].strip()
            if (
                not package
                or len(package) > 255
                or re.fullmatch(_PACKAGE_PATTERN, package) is None
            ):
                raise _invalid("package 必须是合法的 Android 包名")
            result["package"] = package
        return result

    if name == "map_open":
        has_address = "address" in args
        has_lat = "lat" in args
        has_lng = "lng" in args
        if has_address and (has_lat or has_lng):
            raise _invalid("address 与 lat/lng 只能二选一")
        if has_lat != has_lng:
            raise _invalid("lat 和 lng 必须一起提供")
        if not has_address and not (has_lat and has_lng):
            raise _invalid("需要 address，或者同时提供 lat 和 lng")
        result = {}
        if has_address:
            result["address"] = _trim_string(args["address"], "address", max_length=500)
        if has_lat:
            lat = args["lat"]
            lng = args["lng"]
            if isinstance(lat, bool) or isinstance(lng, bool):
                raise _invalid("lat 和 lng 必须是数字")
            if not isinstance(lat, (int, float)) or not isinstance(lng, (int, float)):
                raise _invalid("lat 和 lng 必须是数字")
            if not math.isfinite(float(lat)) or not math.isfinite(float(lng)):
                raise _invalid("lat 和 lng 必须是有限数字")
            if not (-90 <= lat <= 90) or not (-180 <= lng <= 180):
                raise _invalid("经纬度超出范围")
            result["lat"] = lat
            result["lng"] = lng
        if "map" in args:
            result["map"] = args["map"]
        if "mode" in args:
            result["mode"] = args["mode"]
        return result

    if name == "reminder":
        action = args["action"]
        if action == "create":
            allowed = {"action", "text", "time", "timezone"}
            unknown = set(args) - allowed
            if unknown:
                raise _invalid(f"create 不接受字段：{', '.join(sorted(unknown))}")
            text = _trim_string(args["text"], "text", max_length=1000, allow_newlines=True)
            parsed = _parse_aware_iso8601(args["time"], "time")
            result = {"action": "create", "text": text, "time": args["time"].strip()}
            if "timezone" in args:
                tz_name = _validate_timezone(args["timezone"])
                check_timezone_match(parsed, tz_name)
                result["timezone"] = tz_name
            return result

        if action == "list":
            allowed = {"action", "start", "end", "limit"}
            unknown = set(args) - allowed
            if unknown:
                raise _invalid(f"list 不接受字段：{', '.join(sorted(unknown))}")
            result = {"action": "list"}
            start_dt = None
            end_dt = None
            if "start" in args:
                start_dt = _parse_aware_iso8601(args["start"], "start")
                result["start"] = args["start"].strip()
            if "end" in args:
                end_dt = _parse_aware_iso8601(args["end"], "end")
                result["end"] = args["end"].strip()
            if start_dt is not None and end_dt is not None and start_dt > end_dt:
                raise _invalid("start 不能晚于 end")
            if "limit" in args:
                result["limit"] = args["limit"]
            return result

        if action == "update":
            allowed = {"action", "id", "text", "time", "timezone"}
            unknown = set(args) - allowed
            if unknown:
                raise _invalid(f"update 不接受字段：{', '.join(sorted(unknown))}")
            if not any(key in args for key in ("text", "time", "timezone")):
                raise _invalid("update 至少需要 text、time 或 timezone 中的一项")
            result = {"action": "update", "id": _trim_string(args["id"], "id", max_length=128)}
            if "text" in args:
                result["text"] = _trim_string(args["text"], "text", max_length=1000, allow_newlines=True)
            parsed: datetime | None = None
            if "time" in args:
                parsed = _parse_aware_iso8601(args["time"], "time")
                result["time"] = args["time"].strip()
            tz_name: str | None = None
            if "timezone" in args:
                tz_name = _validate_timezone(args["timezone"])
                result["timezone"] = tz_name
            if parsed is not None and tz_name is not None:
                check_timezone_match(parsed, tz_name)
            return result

        if action == "cancel":
            allowed = {"action", "id"}
            unknown = set(args) - allowed
            if unknown:
                raise _invalid(f"cancel 不接受字段：{', '.join(sorted(unknown))}")
            return {"action": "cancel", "id": _trim_string(args["id"], "id", max_length=128)}

        raise _invalid("不支持的 reminder action")

    if name == "public_lookup":
        result = {
            "question": _trim_string(args["question"], "question", max_length=1000, allow_newlines=True)
        }
        if "place" in args:
            result["place"] = _trim_string(args["place"], "place", max_length=200)
        if "city" in args:
            result["city"] = _trim_string(args["city"], "city", max_length=100)
        if "date" in args:
            result["date"] = _validate_date(args["date"], "date")
        if "timezone" in args:
            result["timezone"] = _validate_timezone(args["timezone"])
        return result

    raise ToolError("UNKNOWN_TOOL", f"未知的个人助理工具：{name}", effect="none")


__all__ = ["TOOLS", "validate"]
