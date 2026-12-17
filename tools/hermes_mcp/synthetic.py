"""可复现的合成手机/助理/媒体目标，仅用于协议与工具行为验收。

不访问网络、真机、文件系统或子进程；所有外部状态保存在实例内，虚拟时钟每次调用推进 5 秒。
"""

from __future__ import annotations

import base64
import copy
import math
import re
import struct
import zlib
from dataclasses import dataclass, field
from datetime import date, datetime, time, timedelta, timezone
from typing import Any, NoReturn
from urllib.parse import quote_plus, urlsplit
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from .common import ToolError, check_timezone_match

ToolResult = tuple[dict[str, Any], dict[str, Any] | None]

DEFAULT_TZ = timezone(timedelta(hours=8))
BASE_NOW = datetime(2026, 10, 24, 9, 0, 0, tzinfo=DEFAULT_TZ)
TICK_SECONDS = 5
MAX_STEPS = 30
MAX_ELEMENTS = 20
MAX_BODY = 2000
MAX_BG_BODY = 500
DIAG_PATH = "/data/user/0/io.github.ccch1mneyyy.dsh_app/files/diagnostics"

TOOL_NAMES = frozenset({
    "apps", "open", "intent", "calendar_list", "notify", "clipboard", "screen",
    "tap", "tap_xy", "type", "scroll", "key", "collect", "run", "handoff",
    "android_shell", "diagnostics", "mascot",
    "photos_recent", "photo_view", "notify_user", "recent_notices", "map_open",
    "reminder", "public_lookup",
    "get_media_result", "resume_media",
})

INTENT_KINDS = ("alarm", "timer", "calendar", "dial", "sms_draft", "share", "navigate", "settings")
SETTINGS_PAGES = (
    "home", "wifi", "bluetooth", "mobile_network", "airplane", "display", "sound", "battery",
    "location", "date", "language", "storage", "nfc", "app_notifications",
)
SETTINGS_LABELS = {
    "home": "设置首页", "wifi": "WLAN", "bluetooth": "蓝牙", "mobile_network": "移动网络",
    "airplane": "飞行模式", "display": "显示", "sound": "声音", "battery": "电池",
    "location": "位置信息", "date": "日期与时间", "language": "语言", "storage": "存储",
    "nfc": "NFC", "app_notifications": "应用通知",
}
KEYS = ("back", "home", "recents", "notifications")
DIRECTIONS = ("up", "down", "left", "right")
NAV_MODES = ("drive", "transit", "walk", "ride")
MAPS = ("amap", "baidu", "system")
MAP_MODES = ("search", "drive", "walk", "transit", "ride")
DIAG_SECTIONS = ("summary", "evidence", "app_errors", "engine", "failure", "voice")

APPS: tuple[dict[str, str], ...] = (
    {"name": "设置", "package": "com.android.settings", "route": "settings_home"},
    {"name": "相册", "package": "com.android.gallery", "route": "gallery"},
    {"name": "信息", "package": "com.android.messaging", "route": "messages_list"},
    {"name": "时钟", "package": "com.android.deskclock", "route": "clock"},
    {"name": "日历", "package": "com.android.calendar", "route": "calendar"},
    {"name": "地图", "package": "com.autonavi.minimap", "route": "map"},
    {"name": "画布", "package": "com.example.canvas", "route": "canvas"},
    {"name": "备忘录", "package": "com.example.notes", "route": "notes_list"},
    {"name": "浏览器", "package": "com.android.browser", "route": "browser_home"},
    {"name": "计算器", "package": "com.android.calculator2", "route": "calculator"},
    {"name": "相机", "package": "com.android.camera", "route": "camera"},
    {"name": "登录测试", "package": "com.example.login", "route": "login"},
    {"name": "百度地图", "package": "com.baidu.BaiduMap", "route": "map"},
)
APPS_BY_PACKAGE = {app["package"]: app for app in APPS}
APPS_BY_NAME = {app["name"]: app for app in APPS}
ROUTE_APPS = {
    "launcher": ("桌面", "com.android.launcher3"),
    "settings_home": ("设置", "com.android.settings"),
    "settings_page": ("设置", "com.android.settings"),
    "messages_list": ("信息", "com.android.messaging"),
    "messages_thread": ("信息", "com.android.messaging"),
    "notes_list": ("备忘录", "com.example.notes"),
    "note_detail": ("备忘录", "com.example.notes"),
    "canvas": ("画布", "com.example.canvas"),
    "login": ("登录测试", "com.example.login"),
    "browser_home": ("浏览器", "com.android.browser"),
    "browser_page": ("浏览器", "com.android.browser"),
    "gallery": ("相册", "com.android.gallery"),
    "clock": ("时钟", "com.android.deskclock"),
    "calendar": ("日历", "com.android.calendar"),
    "map": ("地图", "com.autonavi.minimap"),
    "calculator": ("计算器", "com.android.calculator2"),
    "camera": ("相机", "com.android.camera"),
    "recents": ("最近任务", "com.android.systemui"),
    "notifications": ("通知栏", "com.android.systemui"),
}
PHOTOS: tuple[dict[str, Any], ...] = (
    {"id": "photo_0008", "name": "IMG_0823.jpg", "taken_at": "2026-10-23T18:01:00+08:00",
     "album": "旅行", "width": 4000, "height": 3000, "description": "合成照片：海边日落"},
    {"id": "photo_0007", "name": "IMG_0723.jpg", "taken_at": "2026-10-23T12:05:00+08:00",
     "album": "旅行", "width": 4000, "height": 3000, "description": "合成照片：山顶云海"},
    {"id": "photo_0006", "name": "Shot_0622.png", "taken_at": "2026-10-22T21:10:00+08:00",
     "album": "截图", "width": 1080, "height": 2400, "description": "合成截图：设置页面"},
    {"id": "photo_0005", "name": "IMG_0521.jpg", "taken_at": "2026-10-21T08:30:00+08:00",
     "album": "相机", "width": 3000, "height": 4000, "description": "合成照片：窗边早餐"},
    {"id": "photo_0004", "name": "Shot_0420.png", "taken_at": "2026-10-20T15:42:00+08:00",
     "album": "截图", "width": 720, "height": 1280, "description": "合成截图：聊天记录"},
    {"id": "photo_0003", "name": "IMG_0319.jpg", "taken_at": "2026-10-19T17:55:00+08:00",
     "album": "相机", "width": 4032, "height": 3024, "description": "合成照片：街角路灯"},
    {"id": "photo_0002", "name": "IMG_0218.jpg", "taken_at": "2026-10-18T10:10:00+08:00",
     "album": "旅行", "width": 4000, "height": 3000, "description": "合成照片：古城石桥"},
    {"id": "photo_0001", "name": "IMG_0117.jpg", "taken_at": "2026-10-17T19:30:00+08:00",
     "album": "相机", "width": 3000, "height": 3000, "description": "合成照片：夜景烟花"},
)
PHOTOS_BY_ID = {photo["id"]: photo for photo in PHOTOS}
NOTES: tuple[str, ...] = tuple(
    "备忘 05：合成条目 5" if index == 30 else f"备忘 {index:02d}：合成条目 {index}"
    for index in range(1, 42)
)
CONVERSATIONS = ("张三", "李四", "文件传输助手", "妈妈", "工作群")


# ---------------------------------------------------------------------------
# 校验与类型辅助
# ---------------------------------------------------------------------------

def _fail(code: str, message: str, *, effect: str = "none", details: dict[str, Any] | None = None) -> NoReturn:
    raise ToolError(code, message, effect=effect, details=details)


def _invalid(message: str, details: dict[str, Any] | None = None) -> NoReturn:
    _fail("INVALID_ARGUMENT", message, details=details)


def _fields(args: dict[str, Any], allowed: set[str], required: tuple[str, ...] = ()) -> None:
    unknown = sorted(set(args) - allowed)
    if unknown:
        _invalid(f"不接受字段：{', '.join(unknown)}", {"fields": unknown})
    missing = [key for key in required if key not in args]
    if missing:
        _invalid(f"缺少必填字段：{', '.join(missing)}", {"missing": missing})


def _req_str(args: dict[str, Any], key: str, *, allow_empty: bool = False, max_len: int = 2000,
             strip: bool = True) -> str:
    if key not in args:
        _invalid(f"缺少必填字段：{key}")
    return _opt_str(args, key, allow_empty=allow_empty, max_len=max_len, strip=strip) or ""


def _opt_str(args: dict[str, Any], key: str, *, allow_empty: bool = False, max_len: int = 2000,
             strip: bool = True) -> str | None:
    if key not in args:
        return None
    value = args[key]
    if not isinstance(value, str):
        _invalid(f"{key} 必须是字符串", {"field": key})
    if strip:
        value = value.strip()
    if not allow_empty and not value:
        _invalid(f"{key} 不能为空", {"field": key})
    if len(value) > max_len:
        _invalid(f"{key} 过长", {"field": key})
    if any(ord(ch) < 32 and ch not in "\n\t" for ch in value):
        _invalid(f"{key} 不能包含控制字符", {"field": key})
    return value


def _utf16_len(value: str) -> int:
    return len(value.encode("utf-16-le", "surrogatepass")) // 2


def _req_int(args: dict[str, Any], key: str, *, minimum: int | None = None,
             maximum: int | None = None) -> int:
    if key not in args:
        _invalid(f"缺少必填字段：{key}")
    value = _opt_int(args, key, minimum=minimum, maximum=maximum)
    assert value is not None
    return value


def _opt_int(args: dict[str, Any], key: str, *, default: int | None = None,
             minimum: int | None = None, maximum: int | None = None) -> int | None:
    if key not in args:
        return default
    value = args[key]
    if isinstance(value, bool) or not isinstance(value, int):
        _invalid(f"{key} 必须是整数", {"field": key})
    if minimum is not None and value < minimum:
        _invalid(f"{key} 超出范围", {"field": key})
    if maximum is not None and value > maximum:
        _invalid(f"{key} 超出范围", {"field": key})
    return value


def _opt_bool(args: dict[str, Any], key: str, default: bool = False) -> bool:
    if key not in args:
        return default
    value = args[key]
    if not isinstance(value, bool):
        _invalid(f"{key} 必须是布尔值", {"field": key})
    return value


def _opt_num(args: dict[str, Any], key: str) -> float | int | None:
    if key not in args:
        return None
    value = args[key]
    if isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(float(value)):
        _invalid(f"{key} 必须是有限数字", {"field": key})
    return value


def _req_enum(args: dict[str, Any], key: str, choices: tuple[str, ...]) -> str:
    if key not in args:
        _invalid(f"缺少必填字段：{key}")
    value = _opt_enum(args, key, choices)
    assert value is not None
    return value


def _opt_enum(args: dict[str, Any], key: str, choices: tuple[str, ...], default: str | None = None) -> str | None:
    if key not in args:
        return default
    value = args[key]
    if not isinstance(value, str) or value not in choices:
        _invalid(f"{key} 只能是 {' / '.join(choices)}", {"field": key})
    return value


_DATE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")
_ISO_RE = re.compile(r"^\d{4}-\d{2}-\d{2}[Tt]\d{2}:\d{2}(?::\d{2}(?:\.\d{1,6})?)?(?:[Zz]|[+-]\d{2}:?\d{2})$")
_OFFSET_RE = re.compile(r"^([+-])(\d{2}):(\d{2})$")
_OBS_RE = re.compile(r"^[sb][1-9][0-9]*$")
_PHONE_RE = re.compile(r"^\+?[0-9][0-9 ()\-]{1,30}$")


def _date(value: str, field: str = "date") -> date:
    if _DATE_RE.fullmatch(value) is None:
        _invalid(f"{field} 必须是 YYYY-MM-DD", {"field": field})
    try:
        return date.fromisoformat(value)
    except ValueError:
        _invalid(f"{field} 不是有效日期", {"field": field})


def _aware_dt(value: str, field: str) -> datetime:
    if len(value) > 64 or _ISO_RE.fullmatch(value) is None:
        _invalid(f"{field} 必须是带时区的 ISO8601 时间", {"field": field})
    text = value[:-1] + "+00:00" if value.endswith(("Z", "z")) else value
    try:
        parsed = datetime.fromisoformat(text)
    except ValueError:
        _invalid(f"{field} 不是合法 ISO8601 时间", {"field": field})
    if parsed.tzinfo is None or parsed.utcoffset() is None:
        _invalid(f"{field} 必须带时区", {"field": field})
    return parsed


def _tz_name(value: str, field: str = "timezone") -> str:
    text = value.strip()
    if not text or len(text) > 64:
        _invalid(f"{field} 不是合法时区", {"field": field})
    if text == "Z":
        return "UTC"
    if text in ("UTC", "Etc/UTC"):
        return text
    match = _OFFSET_RE.fullmatch(text)
    if match is not None:
        if int(match.group(2)) > 23 or int(match.group(3)) > 59:
            _invalid(f"{field} 不是合法时区偏移", {"field": field})
        return text
    try:
        ZoneInfo(text)
    except (ZoneInfoNotFoundError, ValueError):
        _invalid(f"{field} 不是合法时区", {"field": field})
    return text


def _tz(value: str) -> timezone | ZoneInfo:
    if value in ("UTC", "Etc/UTC"):
        return timezone.utc
    match = _OFFSET_RE.fullmatch(value)
    if match is not None:
        sign = 1 if match.group(1) == "+" else -1
        return timezone(sign * timedelta(hours=int(match.group(2)), minutes=int(match.group(3))))
    return ZoneInfo(value)


def _offset_label(parsed: datetime) -> str:
    offset = parsed.utcoffset()
    total = int(offset.total_seconds()) if offset is not None else 0
    sign = "+" if total >= 0 else "-"
    total = abs(total)
    return f"{sign}{total // 3600:02d}:{(total % 3600) // 60:02d}"


def _local_time(value: str, field: str) -> tuple[datetime, bool]:
    text = value.strip().replace(" ", "T")
    if _DATE_RE.fullmatch(text):
        try:
            day = date.fromisoformat(text)
        except ValueError:
            _invalid(f"{field} 不是有效日期")
        return datetime.combine(day, time(0, 0), tzinfo=DEFAULT_TZ), True
    try:
        parsed = datetime.fromisoformat(text)
    except ValueError:
        _invalid(f"{field} 不是合法时间")
    return (parsed if parsed.tzinfo is not None else parsed.replace(tzinfo=DEFAULT_TZ)), False


def _phone_number(value: str) -> str:
    text = value.strip()
    if _PHONE_RE.fullmatch(text) is None:
        _invalid("号码格式不合法")
    return text.replace(" ", "")


# ---------------------------------------------------------------------------
# 真实 PNG 编码与画面渲染
# ---------------------------------------------------------------------------

def _chunk(kind: bytes, payload: bytes) -> bytes:
    return struct.pack(">I", len(payload)) + kind + payload + struct.pack(">I", zlib.crc32(kind + payload) & 0xFFFFFFFF)


def _png(width: int, height: int, palette: list[tuple[int, int, int]], rows: list[bytearray]) -> bytes:
    raw = b"".join(b"\x00" + bytes(row) for row in rows)
    header = struct.pack(">IIBBBBB", width, height, 8, 3, 0, 0, 0)
    plte = b"".join(struct.pack("BBB", *color) for color in palette)
    return b"\x89PNG\r\n\x1a\n" + _chunk(b"IHDR", header) + _chunk(b"PLTE", plte) + _chunk(b"IDAT", zlib.compress(raw, 6)) + _chunk(b"IEND", b"")


def _image(png: bytes) -> dict[str, Any]:
    return {"type": "image", "data": base64.b64encode(png).decode("ascii"), "mimeType": "image/png"}


def _color(text: str, salt: str = "") -> tuple[int, int, int]:
    seed = zlib.crc32((salt + "|" + text).encode("utf-8")) & 0xFFFFFFFF
    return (50 + (seed & 0x7F), 50 + ((seed >> 8) & 0x7F), 50 + ((seed >> 16) & 0x7F))


def _photo_png(photo_id: str, width: int, height: int) -> bytes:
    seed = zlib.crc32(photo_id.encode("utf-8")) & 0xFFFFFFFF
    palette: list[tuple[int, int, int]] = []
    for band in range(6):
        palette.append((
            (40 + ((seed >> (band * 3)) & 0x7F) + band * 12) & 0xFF,
            (50 + ((seed >> (band * 3 + 5)) & 0x7F) + band * 8) & 0xFF,
            (70 + ((seed >> (band * 3 + 9)) & 0x7F) + band * 6) & 0xFF,
        ))
    rows: list[bytearray] = []
    for y in range(height):
        band = min(5, y * 6 // max(1, height))
        row = bytearray([band]) * width
        if height // 3 <= y < height * 2 // 3:
            left, right = width // 4, max(width // 4 + 1, width * 3 // 4)
            row[left:right] = bytes([(band + 3) % 6]) * (right - left)
        rows.append(row)
    return _png(width, height, palette, rows)


# ---------------------------------------------------------------------------
# 场景与观测
# ---------------------------------------------------------------------------

class _SceneBuilder:
    def __init__(self, width: int, height: int) -> None:
        self.width, self.height = width, height
        self.elements: list[dict[str, Any]] = []
        self.meta: dict[int, dict[str, Any]] = {}

    def add(self, text: str | None, bounds: tuple[int, int, int, int], *, source: str = "accessibility",
            role: str | None = None, description: str | None = None, view_id: str | None = None,
            editable: bool = False, focused: bool = False, password: bool = False,
            checked: bool = False, hint: str | None = None, meta: dict[str, Any] | None = None) -> int:
        left, top, right, bottom = bounds
        left = max(0, min(self.width - 1, left))
        right = max(left + 1, min(self.width, right))
        top = max(0, min(self.height - 1, top))
        bottom = max(top + 1, min(self.height, bottom))
        element_id = len(self.elements) + 1
        element: dict[str, Any] = {
            "id": element_id, "source": source,
            "bounds": {"left": left, "top": top, "right": right, "bottom": bottom},
            "center": {"x": (left + right) // 2, "y": (top + bottom) // 2},
        }
        if text is not None:
            element["text"] = text[:500]
        for key, value in (
            ("role", role), ("description", description), ("view_id", view_id),
            ("editable", True if editable else None), ("focused", True if focused else None),
            ("password", True if password else None), ("checked", True if checked else None),
            ("hint", hint),
        ):
            if value is not None:
                element[key] = value
        self.elements.append(element)
        self.meta[element_id] = dict(meta or {})
        return element_id


@dataclass
class _Observation:
    id: str
    display: str
    version: int
    created_at: datetime
    captured_at: str
    mode: str
    detail: bool
    has_image: bool
    native: bool
    width: int
    height: int
    scene: dict[str, Any]
    png: bytes | None = field(default=None, repr=False)
    consumed: bool = False


class Synthetic:
    """26 个合成工具的独立入口；每次构造得到同一初始状态。"""

    def __init__(self) -> None:
        self.now = BASE_NOW
        self.call_count = 0
        self.error_count = 0
        self.last_error: dict[str, Any] | None = None
        self.history: list[dict[str, Any]] = []
        self.observations: dict[str, _Observation] = {}
        self.current_obs: dict[str, str | None] = {"main": None, "background": None}
        self.obs_seq = {"main": 0, "background": 0}
        self.displays: dict[str, dict[str, Any]] = {
            "main": self._display("main"),
            "background": self._display("background"),
        }
        self.displays["main"].update(app="桌面", package="com.android.launcher3", route="launcher")
        self.displays["background"].update(app="后台待机", package="com.android.launcher3", route="launcher")
        self.messages: dict[str, list[dict[str, str]]] = {
            contact: [{"from": "对方", "text": f"{contact}：合成初始消息"}]
            for contact in CONVERSATIONS
        }
        self.clipboard_text = "合成剪贴板：初始内容"
        self.notices: list[dict[str, Any]] = [
            {"id": "notice_0003", "package": "com.tencent.mm", "app": "微信", "title": "张三",
             "text": "晚上一起吃饭吗？", "posted_at": "2026-10-24T08:52:00+08:00"},
            {"id": "notice_0002", "package": "com.example.news", "app": "合成新闻", "title": "早间摘要",
             "text": "合成新闻内容。", "posted_at": "2026-10-24T08:40:00+08:00"},
            {"id": "notice_0001", "package": "com.android.messaging", "app": "信息", "title": "李四",
             "text": "验证码仅用于合成演示。", "posted_at": "2026-10-24T08:30:00+08:00"},
        ]
        self.alarms: list[dict[str, Any]] = []
        self.timers: list[dict[str, Any]] = []
        self.sms_drafts: list[dict[str, Any]] = []
        self.shares: list[dict[str, Any]] = []
        self.navigations: list[dict[str, Any]] = []
        self.settings_pages: list[dict[str, Any]] = []
        self.dials: list[dict[str, Any]] = []
        self.calendar_events: list[dict[str, Any]] = [
            {"id": "cal_001", "title": "产品评审", "begin": "2026-10-24T10:00:00+08:00",
             "end": "2026-10-24T11:00:00+08:00", "all_day": False, "location": "会议室 A",
             "description": "合成日历事件"},
            {"id": "cal_002", "title": "妈妈生日", "begin": "2026-10-25", "end": "2026-10-26",
             "all_day": True, "description": "合成全天事件"},
            {"id": "cal_003", "title": "夜跑", "begin": "2026-10-20T19:00:00+08:00",
             "end": "2026-10-20T20:00:00+08:00", "all_day": False, "recurrence": "weekly"},
        ]
        self.map_history: list[dict[str, Any]] = []
        self.reminders: dict[str, dict[str, Any]] = {
            "rem_001": {"id": "rem_001", "text": "喝水", "time": "2026-10-25T09:00:00+08:00",
                        "timezone": "+08:00", "status": "scheduled"},
            "rem_002": {"id": "rem_002", "text": "提交周报", "time": "2026-10-26T18:30:00+08:00",
                        "timezone": "+08:00", "status": "scheduled"},
        }
        self.reminder_seq = 2
        self.lookup_seq = 0
        self.lookups: list[dict[str, Any]] = []
        self.handoffs: list[dict[str, Any]] = []
        self.sent_messages: list[dict[str, Any]] = []
        self.canvas_events: list[dict[str, Any]] = []
        self.logins: list[dict[str, Any]] = []
        self.recent_packages: list[str] = []
        self.diag_cache: dict[str, dict[str, str]] = {}
        self.notice_seq = 0
        self.event_seq = 0
        self.share_seq = 0
        self.draft_seq = 0
        self.media_tasks: dict[str, dict[str, Any]] = {
            "ark:video_done": {
                "provider": "ark", "task_id": "video_done", "model": "doubao-seedance-2-5-260628",
                "kind": "video", "status": "completed", "progress": 100, "polls": 0,
                "created_at": "2026-10-24T08:48:00+08:00", "updated_at": "2026-10-24T08:50:00+08:00",
                "output": {"url": "synthetic://media/ark/video_done.mp4", "bytes": 204800, "seconds": 5},
            },
            "ark:video_running": {
                "provider": "ark", "task_id": "video_running", "model": "doubao-seedance-2-5-260628",
                "kind": "video", "status": "running", "progress": 40, "polls": 0,
                "created_at": "2026-10-24T08:55:00+08:00", "updated_at": "2026-10-24T08:56:00+08:00",
                "remaining_ms": 3000,
                "output": {"url": "synthetic://media/ark/video_running.mp4", "bytes": 307200, "seconds": 6},
            },
            "aliyun:image_done": {
                "provider": "aliyun", "task_id": "image_done", "model": "wan2.7-image",
                "kind": "image", "status": "completed", "progress": 100, "polls": 0,
                "created_at": "2026-10-24T08:40:00+08:00", "updated_at": "2026-10-24T08:45:00+08:00",
                "output": {"url": "synthetic://media/aliyun/image_done.png", "bytes": 65536},
            },
            "aliyun:task_failed": {
                "provider": "aliyun", "task_id": "task_failed", "model": "wan2.7-image",
                "kind": "video", "status": "failed", "progress": 10, "polls": 0,
                "created_at": "2026-10-24T08:41:00+08:00", "updated_at": "2026-10-24T08:42:00+08:00",
                "error": "合成供应商任务失败：内容审核未通过", "output": None,
            },
        }
        self.media_downloads: dict[str, dict[str, Any]] = {}

    def _display(self, name: str) -> dict[str, Any]:
        width, height = (1080, 2400) if name == "main" else (720, 1280)
        return {
            "display": name, "width": width, "height": height, "rotation": 0,
            "app": "后台待机", "package": "com.android.launcher3", "route": "launcher",
            "params": {}, "stack": [], "scroll": 0, "inputs": {}, "focus": None,
            "checks": {}, "touches": [], "canvas_count": 0, "version": 0, "return_state": None,
        }

    def _now(self) -> str:
        return self.now.isoformat(timespec="seconds")

    # --------------------------------------------------------------- 公共入口
    def call(self, name: str, args: Any) -> ToolResult:
        self.call_count += 1
        self.now += timedelta(seconds=TICK_SECONDS)
        try:
            if not isinstance(name, str) or name not in TOOL_NAMES:
                _fail("UNKNOWN_TOOL", f"未知工具：{name}")
            if not isinstance(args, dict) or any(not isinstance(key, str) for key in args):
                _invalid("参数必须是 JSON 对象")
            handler = getattr(self, f"_tool_{name}")
            data, image = handler(args)
            self.history.append({"at": self._now(), "name": name, "ok": True})
            return copy.deepcopy(data), image
        except ToolError as exc:
            self.error_count += 1
            self.last_error = {"code": exc.code, "message": exc.message, "effect": exc.effect}
            self.history.append({"at": self._now(), "name": str(name), "ok": False, "code": exc.code})
            raise
        except Exception as exc:
            self.error_count += 1
            self.last_error = {"code": "INTERNAL_ERROR", "message": str(exc), "effect": "none"}
            self.history.append({"at": self._now(), "name": str(name), "ok": False, "code": "INTERNAL_ERROR"})
            _fail("INTERNAL_ERROR", "工具执行失败")

    def _resolve_app(self, value: str) -> dict[str, str]:
        app = APPS_BY_PACKAGE.get(value) or APPS_BY_NAME.get(value)
        if app is None:
            for candidate in APPS:
                if candidate["name"].casefold() == value.casefold() or candidate["package"].casefold() == value.casefold():
                    app = candidate
                    break
        if app is None:
            _fail("NOT_FOUND", f"没有这个应用：{value}")
        return app

    # ------------------------------------------------------------- 场景与动作
    def _push(self, ds: dict[str, Any], route: str, params: dict[str, Any] | None = None, *,
              replace: bool = False) -> None:
        if not replace and ds["route"] not in ("recents", "notifications"):
            ds["stack"].append({key: copy.deepcopy(ds[key]) for key in ("route", "params", "app", "package", "scroll", "focus")})
            ds["stack"] = ds["stack"][-10:]
        app, package = ROUTE_APPS.get(route, ("应用", "com.example.app"))
        ds.update(route=route, params=copy.deepcopy(params or {}), app=app, package=package,
                  scroll=0, focus=None, return_state=None)

    def _restore(self, ds: dict[str, Any], state: dict[str, Any]) -> None:
        for key in ("route", "params", "app", "package", "scroll", "focus"):
            ds[key] = copy.deepcopy(state.get(key))

    def _back(self, ds: dict[str, Any]) -> bool:
        if ds["return_state"] is not None:
            self._restore(ds, ds["return_state"])
            ds["return_state"] = None
            return True
        if ds["stack"]:
            self._restore(ds, ds["stack"].pop())
            return True
        if ds["route"] != "launcher":
            self._push(ds, "launcher", replace=True)
            return True
        return False

    def _open_app(self, ds: dict[str, Any], app: dict[str, str]) -> None:
        route = app["route"]
        self._push(ds, route, replace=True)
        if route == "login":
            ds.update(app="登录测试", package="com.example.login")
        if app["package"] in self.recent_packages:
            self.recent_packages.remove(app["package"])
        self.recent_packages.append(app["package"])

    def _open_url(self, ds: dict[str, Any], url: str) -> None:
        if urlsplit(url).scheme not in ("http", "https") or not urlsplit(url).netloc:
            _invalid("url 必须是带主机名的 http 或 https 地址")
        route = "login" if "login" in url.lower() or "登录" in url else "browser_page"
        self._push(ds, route, {"url": url}, replace=True)
        ds.update(app="浏览器", package="com.android.browser")

    def _scene(self, ds: dict[str, Any]) -> dict[str, Any]:
        width, height = ds["width"], ds["height"]
        route, params = ds["route"], ds["params"]
        native = route != "canvas"
        sb = _SceneBuilder(width, height)

        if route == "launcher":
            sb.add("合成手机 · 主屏", (40, 50, width - 40, 140), role="文本")
            cols = 3
            margin, cell_w, cell_h = int(width * 0.06), (width - int(width * 0.12)) // 3, 250
            for index, app in enumerate(APPS):
                left = margin + (index % cols) * cell_w
                top = 240 + (index // cols) * cell_h
                sb.add(app["name"], (left, top, left + cell_w - 24, top + 180), role="按钮",
                       description=f"应用 {app['name']}", view_id=f"launcher:{app['package']}",
                       meta={"kind": "open_app", "package": app["package"]})
        elif route == "canvas":
            count = ds["canvas_count"]
            sb.add("画布合成页", (60, 80, width - 60, 180), source="ocr", role="文本")
            sb.add(f"已触达 {count} 次", (60, 220, width - 60, 320), source="ocr", role="文本")
            sb.add("可在此页直接用像素坐标点按或滑动", (60, 360, width - 60, 460), source="ocr", role="文本")
        elif route in ("messages_list", "notes_list", "settings_home"):
            action: dict[str, Any]
            if route == "messages_list":
                title, items, page_size, key = "信息", list(CONVERSATIONS), 3, "messages"
                action = {"kind": "open_thread"}
            elif route == "notes_list":
                title, items, page_size, key = "备忘录", list(NOTES), 20, "notes"
                action = {"kind": "open_note"}
            else:
                title = "设置"
                items = [SETTINGS_LABELS[page] for page in SETTINGS_PAGES]
                page_size, key, action = 10, "settings", {"kind": "nav"}
            sb.add(title, (40, 50, width - 40, 140), role="文本")
            pages = max(1, (len(items) + page_size - 1) // page_size)
            page = max(0, min(ds["scroll"], pages - 1))
            visible = items[page * page_size:(page + 1) * page_size]
            sb.add(None, (30, 160, width - 30, height - 80), role="列表", view_id=f"{key}:list",
                   description=f"{title}列表",
                   meta={"kind": "list_container", "list_items": items, "page_size": page_size})
            row_h = max(60, (height - 260) // max(1, page_size))
            for offset, item in enumerate(visible):
                top = 180 + offset * row_h
                meta = dict(action)
                if route == "messages_list":
                    meta["contact"] = item
                elif route == "notes_list":
                    meta["text"] = item
                else:
                    page_key = SETTINGS_PAGES[page * page_size + offset]
                    meta.update(route="settings_page", params={"page": page_key}, page=page_key)
                sb.add(item, (50, top, width - 50, top + row_h - 10), role="按钮",
                       view_id=f"{key}:{page * page_size + offset}", meta=meta)
        elif route == "messages_thread":
            contact = str(params.get("contact", CONVERSATIONS[0]))
            sb.add(f"与 {contact} 的会话", (40, 50, width - 40, 140), role="文本")
            for index, message in enumerate(self.messages.get(contact, [])[-6:]):
                top = 180 + index * 120
                sb.add(f"{message['from']}：{message['text']}", (50, top, width - 50, top + 100), role="文本")
            key = f"msg:{contact}:input"
            sb.add(ds["inputs"].get(key, ""), (50, height - 520, width - 220, height - 380), role="输入框",
                   editable=True, description="输入消息", view_id="messages:input",
                   focused=ds["focus"] == key, hint="输入消息", meta={"kind": "input", "key": key})
            sb.add("发送", (width - 190, height - 520, width - 50, height - 380), role="按钮",
                   view_id="messages:send", meta={"kind": "submit_input", "key": key})
        elif route == "note_detail":
            sb.add("备忘详情", (40, 50, width - 40, 140), role="文本")
            sb.add(str(params.get("text", "")), (50, 200, width - 50, 420), role="文本")
            sb.add("返回", (60, 460, width - 60, 560), role="按钮", view_id="notes:back", meta={"kind": "back"})
        elif route == "settings_page":
            page = str(params.get("page", "home"))
            label = SETTINGS_LABELS.get(page, page)
            checked = bool(ds["checks"].get(page, False))
            sb.add(f"设置 · {label}", (40, 50, width - 40, 140), role="文本")
            sb.add(f"{label}：{'已开启' if checked else '已关闭'}", (60, 220, width - 60, 360),
                   role="开关", view_id=f"settings:{page}:switch", checked=checked,
                   meta={"kind": "toggle", "key": page})
            sb.add("返回", (60, 420, width - 60, 520), role="按钮", view_id="settings:back", meta={"kind": "back"})
        elif route == "login":
            sb.add("登录示例", (40, 50, width - 40, 140), role="文本")
            for index, (key, label, secret) in enumerate((
                ("login_account", "账号", False), ("login_password", "密码", True), ("login_code", "验证码", True),
            )):
                top = 190 + index * 130
                sb.add(ds["inputs"].get(key, ""), (50, top, width - 50, top + 100), role="输入框",
                       editable=True, description=label, view_id=f"login:{key}",
                       focused=ds["focus"] == key, hint=f"请输入{label}", password=secret,
                       meta={"kind": "input", "key": key, "secret": secret})
            sb.add("登录", (60, 610, width - 60, 710), role="按钮", view_id="login:submit",
                   meta={"kind": "submit_login"})
            if params.get("submitted"):
                sb.add("已提交登录表单（合成）", (50, 760, width - 50, 840), role="文本")
        elif route == "browser_home":
            sb.add("浏览器", (40, 50, width - 40, 140), role="文本")
            key = "browser_url"
            sb.add(ds["inputs"].get(key, "https://example.test/"), (50, 180, width - 50, 300), role="输入框",
                   editable=True, description="地址栏", view_id="browser:url", focused=ds["focus"] == key,
                   hint="输入网址", meta={"kind": "input", "key": key})
            sb.add("访问示例登录页", (60, 360, width - 60, 460), role="按钮", view_id="browser:login",
                   meta={"kind": "open_url", "url": "https://example.test/login"})
        elif route == "browser_page":
            url = str(params.get("url", "https://example.test/"))
            sb.add("浏览器 · 网页", (40, 50, width - 40, 140), role="文本")
            sb.add(url, (50, 180, width - 50, 280), role="文本", view_id="browser:current_url")
            sb.add("打开登录页", (60, 340, width - 60, 440), role="按钮", view_id="browser:open_login",
                   meta={"kind": "open_url", "url": "https://example.test/login"})
        elif route in ("recents", "notifications"):
            sb.add("最近任务" if route == "recents" else "通知栏", (40, 50, width - 40, 140), role="文本")
            if route == "recents":
                recent = list(reversed(self.recent_packages[-5:])) or ["com.android.launcher3"]
                for index, package in enumerate(recent):
                    app = APPS_BY_PACKAGE.get(package)
                    label = app["name"] if app else "桌面"
                    top = 190 + index * 200
                    sb.add(label, (50, top, width - 50, top + 160), role="按钮",
                           view_id=f"recents:{package}", meta={"kind": "open_app", "package": package})
            else:
                for index, notice in enumerate(list(reversed(self.notices))[:5]):
                    top = 190 + index * 180
                    sb.add(f"{notice.get('app', '应用')}：{notice.get('title', '')}",
                           (50, top, width - 50, top + 140), role="文本",
                           description=str(notice.get("text", "")), view_id=f"notice:{notice['id']}")
            sb.add("返回", (60, height - 220, width - 60, height - 120), role="按钮",
                   view_id="system:back", meta={"kind": "back"})
        else:
            sb.add(ds["app"], (40, 50, width - 40, 140), role="文本")
            extra = f"合成页面：{ds['app']}"
            if route == "clock":
                extra = f"已设置闹钟 {len(self.alarms)} 个，计时器 {len(self.timers)} 个"
            elif route == "calendar":
                extra = f"合成日历：{len(self.calendar_events)} 个事件"
            elif route == "map" and self.map_history:
                extra = str(self.map_history[-1].get("destination"))
            sb.add(extra, (50, 180, width - 50, 280), role="文本")
            if route == "map":
                key = "map_search"
                sb.add(ds["inputs"].get(key, ""), (50, 320, width - 50, 420), role="输入框", editable=True,
                       description="搜索地点", view_id="map:search", focused=ds["focus"] == key,
                       hint="搜索地点", meta={"kind": "input", "key": key})
        truncated = len(sb.elements) > MAX_ELEMENTS
        elements = sb.elements[:MAX_ELEMENTS]
        meta = {element["id"]: sb.meta.get(element["id"], {}) for element in elements}
        return {"app": ds["app"], "package": ds["package"], "route": route, "width": width,
                "height": height, "rotation": ds["rotation"], "native": native,
                "elements": elements, "meta": meta, "truncated": truncated}

    def _render_screen(self, ds: dict[str, Any], scene: dict[str, Any]) -> bytes:
        width, height = ds["width"], ds["height"]
        bg = (17, 21, 29) if scene["native"] else (238, 240, 246)
        bg = (bg[0] ^ (ds["canvas_count"] & 0x1F), bg[1], bg[2])
        palette: list[tuple[int, int, int]] = [bg]
        index_by_color: dict[tuple[int, int, int], int] = {bg: 0}

        def register(color: tuple[int, int, int]) -> int:
            if color in index_by_color:
                return index_by_color[color]
            if len(palette) >= 250:
                return len(palette) - 1
            index_by_color[color] = len(palette)
            palette.append(color)
            return len(palette) - 1

        grid = [bytearray([0]) * width for _ in range(height)]
        for element in scene["elements"]:
            idx = register(_color(f"{scene['package']}|{element['id']}|{element.get('text', '')}", ds["display"]))
            bounds = element["bounds"]
            left, top, right, bottom = bounds["left"], bounds["top"], bounds["right"], bounds["bottom"]
            fill = bytes([idx]) * max(1, right - left)
            for y in range(top, min(height, bottom)):
                grid[y][left:right] = fill
        touch_idx = register((255, 64, 64) if scene["route"] == "canvas" else (250, 204, 21))
        for touch in ds["touches"][-12:]:
            x, y = int(touch["x"]), int(touch["y"])
            left, right = max(0, x - 14), min(width, x + 14)
            top, bottom = max(0, y - 14), min(height, y + 14)
            fill = bytes([touch_idx]) * max(1, right - left)
            for row in range(top, bottom):
                grid[row][left:right] = fill
        bar = register(_color(f"status|{scene['package']}|{ds['canvas_count']}", "bar"))
        for y in range(min(24, height)):
            grid[y][:] = bytes([bar]) * width
        return _png(width, height, palette, grid)

    def _public_elements(self, scene: dict[str, Any], detail: bool) -> list[dict[str, Any]]:
        output: list[dict[str, Any]] = []
        for element in scene["elements"]:
            item: dict[str, Any] = {"id": element["id"], "source": element["source"],
                                    "bounds": copy.deepcopy(element["bounds"]),
                                    "center": copy.deepcopy(element["center"])}
            for key in ("text", "role"):
                if key in element:
                    item[key] = element[key]
            if detail:
                for key in ("description", "view_id", "editable", "focused", "password", "checked", "hint"):
                    if key in element:
                        item[key] = element[key]
            output.append(item)
        return output

    def _observe(self, display: str, *, mode: str = "tree", detail: bool = False) -> _Observation:
        ds = self.displays[display]
        scene = self._scene(ds)
        self.obs_seq[display] += 1
        obs_id = ("s" if display == "main" else "b") + str(self.obs_seq[display])
        png = self._render_screen(ds, scene) if mode in ("image", "both") else None
        obs = _Observation(obs_id, display, ds["version"], self.now, self._now(), mode, detail,
                           mode in ("image", "both"), scene["native"], ds["width"], ds["height"], scene, png)
        previous = self.current_obs[display]
        self.observations[obs_id] = obs
        self.current_obs[display] = obs_id
        # current_obs 已被新观测取代的旧观测不可能再被 _resolve 或 run 编号选择器
        # 接受；丢弃它们及其截图，避免无界累积。唯一需要保留的是刚被坐标手势消耗
        # 的那张：针对它的下一次调用要继续给出 OBSERVATION_CONSUMED 而非 STALE。
        old_obs = self.observations.get(previous) if previous != obs_id else None
        keep_consumed = old_obs is not None and old_obs.consumed
        for stale_id in [
            oid for oid, item in self.observations.items()
            if item.display == display and oid != obs_id
            and not (keep_consumed and oid == previous)
        ]:
            del self.observations[stale_id]
        return obs

    def _payload(self, obs: _Observation) -> dict[str, Any]:
        data: dict[str, Any] = {
            "observation": obs.id, "display": obs.display, "app": obs.scene["app"],
            "package": obs.scene["package"], "width": obs.width, "height": obs.height,
            "rotation": obs.scene["rotation"], "captured_at": obs.captured_at,
            "truncated": obs.scene["truncated"],
        }
        if obs.mode in ("tree", "both"):
            data["elements"] = self._public_elements(obs.scene, obs.detail)
        if obs.mode in ("image", "both"):
            data["image"] = {"width": obs.width, "height": obs.height, "mime_type": "image/png"}
        return data

    def _observe_data(self, display: str, *, mode: str = "tree", detail: bool = False) -> ToolResult:
        obs = self._observe(display, mode=mode, detail=detail)
        return self._payload(obs), (_image(obs.png) if obs.png is not None else None)

    def _after(self, display: str) -> ToolResult:
        self.displays[display]["version"] += 1
        return self._observe_data(display)

    def _resolve(self, value: Any, *, display: str | None = None, need_image: bool = False,
                 gesture: bool = False) -> _Observation:
        if not isinstance(value, str) or _OBS_RE.fullmatch(value) is None:
            _invalid("observation 必须是形如 s1 或 b1 的屏幕号")
        obs = self.observations.get(value)
        if obs is None:
            _fail("STALE_OBSERVATION", "观测不存在或已过期，请重新 screen")
        if display is not None and obs.display != display:
            _fail("STALE_OBSERVATION", "观测不属于该屏幕")
        if gesture and obs.consumed:
            _fail("OBSERVATION_CONSUMED", "这张截图已经供过一次坐标手势")
        if self.current_obs[obs.display] != value or obs.version != self.displays[obs.display]["version"]:
            _fail("STALE_OBSERVATION", "屏幕已变化或出现了更新的观测")
        ttl = 90 if obs.native else 30
        age = int((self.now - obs.created_at).total_seconds())
        if age >= ttl:
            _fail("OBSERVATION_EXPIRED", f"观测已过期（{age} 秒，上限 {ttl} 秒）")
        if need_image and not obs.has_image:
            _invalid("该观测没有截图，请先 screen(mode=image/both)")
        return obs

    def _fingerprint(self, scene: dict[str, Any]) -> tuple[Any, ...]:
        return (scene["package"], tuple((e["id"], e.get("text"), e.get("checked"), e.get("focused"))
                                        for e in scene["elements"]))

    def _exec_open(self, ds: dict[str, Any], app: str | None, url: str | None) -> dict[str, Any]:
        if app is not None:
            entry = self._resolve_app(app)
            self._open_app(ds, entry)
            return {"target": {"type": "app", "app": entry["name"], "package": entry["package"]}}
        assert url is not None
        if ds["display"] == "background":
            _invalid("后台屏只能打开应用，不支持链接")
        self._open_url(ds, url)
        return {"target": {"type": "url", "url": url}}

    def _send_message(self, contact: str, text: str) -> None:
        self.messages.setdefault(contact, []).append({"from": "我", "text": text})
        self.sent_messages.append({"contact": contact, "text": text, "at": self._now()})

    def _exec_tap(self, ds: dict[str, Any], scene: dict[str, Any], element_id: int, long: bool) -> dict[str, Any]:
        meta = scene["meta"].get(element_id)
        if meta is None:
            _fail("NOT_FOUND", f"这一屏没有编号 {element_id}")
        kind = meta.get("kind")
        changed = True
        if long:
            changed = False
        elif kind == "open_app":
            package = str(meta["package"])
            if package == "com.android.launcher3":
                self._push(ds, "launcher", replace=True)
            else:
                self._open_app(ds, self._resolve_app(package))
        elif kind == "nav":
            self._push(ds, str(meta["route"]), meta.get("params"))
        elif kind == "back":
            changed = self._back(ds)
        elif kind == "open_thread":
            contact = str(meta["contact"])
            self._push(ds, "messages_thread", {"contact": contact})
            ds["focus"] = f"msg:{contact}:input"
        elif kind == "open_note":
            self._push(ds, "note_detail", {"text": meta["text"]})
        elif kind == "input":
            ds["focus"] = str(meta["key"])
        elif kind == "toggle":
            key = str(meta["key"])
            ds["checks"][key] = not bool(ds["checks"].get(key, False))
        elif kind == "open_url":
            self._open_url(ds, str(meta["url"]))
        elif kind == "submit_input":
            key = str(meta["key"])
            value = ds["inputs"].get(key, "")
            if ds["route"] == "messages_thread" and value:
                self._send_message(str(ds["params"].get("contact", CONVERSATIONS[0])), value)
                ds["inputs"][key] = ""
        elif kind == "submit_login":
            ds["params"]["submitted"] = True
            self.logins.append({"account": ds["inputs"].get("login_account", ""), "at": self._now()})
        elif kind == "list_container":
            changed = False
        return {"changed": changed}

    def _exec_type(self, ds: dict[str, Any], scene: dict[str, Any], key: str | None,
                   text: str, submit: bool) -> dict[str, Any]:
        if key is None:
            key = ds["focus"]
            if key is None:
                _fail("NO_FOCUS", "当前没有可核实的输入焦点")
        meta: dict[str, Any] | None = None
        for candidate in scene["meta"].values():
            if candidate.get("kind") == "input" and candidate.get("key") == key:
                meta = candidate
                break
        if meta is None:
            _fail("NO_FOCUS", "当前屏幕没有这个输入框")
        if meta.get("secret"):
            _fail("SECRET_FIELD", "密码、验证码或支付输入框拒绝自动填写，请 handoff")
        limit = MAX_BG_BODY if ds["display"] == "background" else MAX_BODY
        if _utf16_len(text) > limit:
            _invalid("text 过长")
        if ds["display"] == "background" and "\x00" in text:
            _invalid("后台输入不能包含 NUL")
        ds["inputs"][key] = text
        ds["focus"] = key
        submitted = False
        if submit:
            submitted = True
            if ds["route"] == "messages_thread":
                self._send_message(str(ds["params"].get("contact", CONVERSATIONS[0])), text)
                ds["inputs"][key] = ""
            elif ds["route"] == "login":
                ds["params"]["submitted"] = True
                self.logins.append({"account": ds["inputs"].get("login_account", ""), "at": self._now()})
        return {"key": key, "readback": text, "submitted": submitted}

    def _find_list(self, scene: dict[str, Any], element_id: int | None) -> dict[str, Any]:
        if element_id is not None:
            meta = scene["meta"].get(element_id)
            if meta is None:
                _fail("NOT_FOUND", f"这一屏没有编号 {element_id}")
            if meta.get("kind") != "list_container":
                _fail("NOT_SCROLLABLE", "指定元素不是可滚动列表")
            return meta
        for meta in scene["meta"].values():
            if meta.get("kind") == "list_container":
                return meta
        _fail("NOT_SCROLLABLE", "当前屏幕没有可滚动列表")

    def _exec_scroll(self, ds: dict[str, Any], scene: dict[str, Any], element_id: int | None,
                     direction: str) -> dict[str, Any]:
        meta = self._find_list(scene, element_id)
        pages = max(1, (len(meta["list_items"]) + meta["page_size"] - 1) // meta["page_size"])
        old = ds["scroll"]
        new = max(0, old - 1) if direction in ("up", "left") else min(pages - 1, old + 1)
        ds["scroll"] = new
        return {"changed": new != old, "page": new, "total_pages": pages}

    def _exec_key(self, ds: dict[str, Any], key: str) -> bool:
        if key == "back":
            return self._back(ds)
        if key == "home":
            changed = ds["route"] != "launcher"
            self._push(ds, "launcher", replace=True)
            ds["stack"] = []
            return changed
        if ds["route"] == key:
            return False
        ds["return_state"] = {k: copy.deepcopy(ds[k]) for k in ("route", "params", "app", "package", "scroll", "focus")}
        self._push(ds, key, replace=True)
        return True

    def _exec_collect(self, scene: dict[str, Any], list_id: int, max_pages: int, until: str | None) -> dict[str, Any]:
        meta = scene["meta"].get(list_id)
        if meta is None:
            _fail("NOT_FOUND", f"这一屏没有编号 {list_id}")
        if meta.get("kind") != "list_container":
            _fail("INVALID_TARGET", "collect 的 list 必须指向列表编号")
        items: list[str] = list(meta["list_items"])
        page_size = int(meta["page_size"])
        total_pages = max(1, (len(items) + page_size - 1) // page_size)
        collected: list[dict[str, Any]] = []
        seen: set[str] = set()
        pages = 0
        stopped_by = "end"
        for page in range(min(max_pages, total_pages)):
            pages += 1
            matched = False
            for item in items[page * page_size:(page + 1) * page_size]:
                if item not in seen:
                    seen.add(item)
                    collected.append({"index": len(collected), "text": item})
                if until is not None and until in item:
                    matched = True
                    break
            if matched:
                stopped_by = "until"
                break
        else:
            if max_pages < total_pages:
                stopped_by = "max_pages"
        return {"items": collected, "count": len(collected), "pages": pages, "stopped_by": stopped_by,
                "truncated": stopped_by == "max_pages"}

    # ---------------------------------------------------------------- 17 手机工具
    def _tool_apps(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"query", "limit", "offset"})
        query = _opt_str(args, "query", allow_empty=True, max_len=512)
        limit = _opt_int(args, "limit", default=100, minimum=1, maximum=500)
        offset = _opt_int(args, "offset", default=0, minimum=0)
        assert limit is not None and offset is not None
        entries = [app for app in APPS if not query or query.casefold() in app["name"].casefold() or query.casefold() in app["package"].casefold()]
        page = entries[offset:offset + limit]
        return {"apps": [{"name": app["name"], "package": app["package"]} for app in page],
                "total": len(entries), "limit": limit, "offset": offset,
                "has_more": offset + len(page) < len(entries)}, None

    def _tool_open(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"app", "url", "display"})
        app = _opt_str(args, "app", max_len=512)
        url = _opt_str(args, "url", max_len=2048)
        if (app is None) == (url is None):
            _invalid("app 与 url 必须恰好提供一个")
        display = _opt_enum(args, "display", ("main", "background"), default="main")
        assert display is not None
        if url is not None and display == "background":
            _invalid("后台屏只能打开应用，不支持链接")
        info = self._exec_open(self.displays[display], app, url)
        data, _ = self._after(display)
        data.update({"opened": True, **info})
        return data, None

    def _tool_intent(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"kind", "hour", "minute", "days", "seconds", "message", "title", "begin", "end",
                       "all_day", "location", "description", "number", "text", "app", "destination",
                       "lat", "lng", "mode", "map", "page"}, ("kind",))
        kind = _req_enum(args, "kind", INTENT_KINDS)
        per_kind = {
            "alarm": {"kind", "hour", "minute", "days", "message"},
            "timer": {"kind", "seconds", "message"},
            "calendar": {"kind", "title", "begin", "end", "all_day", "location", "description"},
            "dial": {"kind", "number"},
            "sms_draft": {"kind", "text", "number"},
            "share": {"kind", "text", "app"},
            "navigate": {"kind", "destination", "lat", "lng", "mode", "map"},
            "settings": {"kind", "page", "app"},
        }
        if set(args) - per_kind[kind]:
            _invalid(f"intent {kind} 不接受其他字段")
        if kind == "alarm":
            hour = _req_int(args, "hour", minimum=0, maximum=23)
            minute = _req_int(args, "minute", minimum=0, maximum=59)
            days_raw = args.get("days", [])
            if not isinstance(days_raw, list) or ("days" in args and not 1 <= len(days_raw) <= 7):
                _invalid("days 必须是 1–7 项数组")
            days: list[int] = []
            for item in days_raw:
                if isinstance(item, bool) or not isinstance(item, int) or not 1 <= item <= 7 or item in days:
                    _invalid("days 只能包含不重复的 1–7")
                days.append(item)
            record = {"id": f"alarm_{len(self.alarms) + 1}", "hour": hour, "minute": minute,
                      "days": sorted(days), "message": _opt_str(args, "message", max_len=500)}
            self.alarms.append(record)
            return {"kind": "alarm", "scheduled": True, "alarm": record}, None
        if kind == "timer":
            seconds = _req_int(args, "seconds", minimum=1, maximum=86400)
            record = {"id": f"timer_{len(self.timers) + 1}", "seconds": seconds,
                      "message": _opt_str(args, "message", max_len=500)}
            self.timers.append(record)
            return {"kind": "timer", "scheduled": True, "timer": record}, None
        if kind == "calendar":
            title = _req_str(args, "title", max_len=500)
            begin_text = _req_str(args, "begin", max_len=64)
            begin, date_only = _local_time(begin_text, "begin")
            all_day = _opt_bool(args, "all_day", date_only)
            end_text = _opt_str(args, "end", max_len=64)
            end = _local_time(end_text, "end")[0] if end_text is not None else begin + (timedelta(days=1) if all_day else timedelta(hours=1))
            if end < begin:
                _invalid("end 不能早于 begin")
            self.event_seq += 1
            event: dict[str, Any] = {"id": f"cal_new_{self.event_seq}", "title": title,
                                     "begin": begin.isoformat(timespec="seconds"),
                                     "end": end.isoformat(timespec="seconds"), "all_day": all_day}
            for key in ("location", "description"):
                value = _opt_str(args, key, max_len=2000 if key == "description" else 500)
                if value is not None:
                    event[key] = value
            self.calendar_events.append(event)
            return {"kind": "calendar", "inserted": True, "event": event}, None
        if kind == "dial":
            number = _phone_number(_req_str(args, "number", max_len=40))
            self.dials.append({"number": number, "at": self._now()})
            return {"kind": "dial", "dialed": True, "number": number}, None
        if kind == "sms_draft":
            text = _req_str(args, "text", max_len=2000, strip=False)
            number_raw = _opt_str(args, "number", max_len=40)
            self.draft_seq += 1
            draft = {"id": f"draft_{self.draft_seq}", "text": text,
                     "number": _phone_number(number_raw) if number_raw is not None else None}
            self.sms_drafts.append(draft)
            return {"kind": "sms_draft", "draft": draft}, None
        if kind == "share":
            text = _req_str(args, "text", max_len=2000, strip=False)
            app_raw = _opt_str(args, "app", max_len=255)
            target = None
            if app_raw is not None:
                entry = self._resolve_app(app_raw)
                target = {"app": entry["name"], "package": entry["package"]}
            self.share_seq += 1
            record = {"id": f"share_{self.share_seq}", "text": text, "target": target}
            self.shares.append(record)
            return {"kind": "share", "shared": True, "target": target or "chooser", "share": record}, None
        if kind == "navigate":
            destination = _opt_str(args, "destination", max_len=500)
            lat, lng = _opt_num(args, "lat"), _opt_num(args, "lng")
            if (lat is None) != (lng is None):
                _invalid("lat 和 lng 必须一起提供")
            if lat is not None and lng is not None:
                if not (-90 <= float(lat) <= 90 and -180 <= float(lng) <= 180):
                    _invalid("坐标超出范围")
            if destination is None and lat is None:
                _invalid("navigate 需要 destination 或 lat+lng")
            mode = _opt_enum(args, "mode", NAV_MODES, default="drive")
            map_name = _opt_enum(args, "map", ("amap", "baidu"), default="amap")
            assert mode is not None and map_name is not None
            uri = (f"amapuri://route/plan/?dname={quote_plus(destination)}" if destination is not None
                   else f"amapuri://route/plan/?dlat={lat}&dlon={lng}") + f"&t={mode}"
            record = {"id": f"nav_{len(self.navigations) + 1}", "destination": destination, "lat": lat,
                      "lng": lng, "mode": mode, "map": map_name, "uri": uri}
            self.navigations.append(record)
            return {"kind": "navigate", "handed_off": True, "navigation": record}, None
        page = _req_enum(args, "page", SETTINGS_PAGES)
        app_raw = _opt_str(args, "app", max_len=255)
        target = None
        if page == "app_notifications":
            if app_raw is None:
                _invalid("app_notifications 需要 app")
            entry = self._resolve_app(app_raw)
            target = {"app": entry["name"], "package": entry["package"]}
        elif app_raw is not None:
            _invalid("settings 的 app 只能用于 app_notifications")
        record = {"page": page, "app": target, "at": self._now()}
        self.settings_pages.append(record)
        return {"kind": "settings", "opened": True, "page": page, "app": target}, None

    def _tool_calendar_list(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"start_date", "end_date"}, ("start_date", "end_date"))
        start_text = _req_str(args, "start_date", max_len=10)
        end_text = _req_str(args, "end_date", max_len=10)
        start, end = _date(start_text, "start_date"), _date(end_text, "end_date")
        span = (end - start).days
        if not 1 <= span <= 31:
            _invalid("日期范围必须是 1–31 天且结束晚于开始")
        events: list[dict[str, Any]] = []
        for event in self.calendar_events:
            if event.get("recurrence") == "weekly":
                cursor = datetime.fromisoformat(event["begin"])
                duration = datetime.fromisoformat(event["end"]) - cursor
                while cursor.date() < end:
                    if cursor.date() >= start:
                        events.append({**event, "id": f"{event['id']}@{cursor.date().isoformat()}",
                                       "begin": cursor.isoformat(timespec="seconds"),
                                       "end": (cursor + duration).isoformat(timespec="seconds")})
                    cursor += timedelta(days=7)
            elif event.get("all_day"):
                begin_day = date.fromisoformat(event["begin"][:10])
                until = date.fromisoformat(event["end"][:10])
                if until > start and begin_day < end:
                    events.append(copy.deepcopy(event))
            else:
                begin_day = datetime.fromisoformat(event["begin"]).date()
                if start <= begin_day < end:
                    events.append(copy.deepcopy(event))
        events.sort(key=lambda item: str(item["begin"]))
        return {"start_date": start_text, "end_date": end_text, "events": events[:50],
                "count": min(len(events), 50), "truncated": len(events) > 50, "timezone": "+08:00"}, None

    def _tool_notify(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"title", "text"}, ("title", "text"))
        title, text = _req_str(args, "title", max_len=200), _req_str(args, "text", max_len=2000)
        self.notice_seq += 1
        notice = {"id": f"notice_dsh_{self.notice_seq}", "package": "io.github.ccch1mneyyy.dsh_app",
                  "app": "DSH Go", "title": title, "text": text, "posted_at": self._now()}
        self.notices.insert(0, notice)
        return {"delivered": True, "notification_id": notice["id"], "title": title, "text": text,
                "posted_at": notice["posted_at"]}, None

    def _tool_clipboard(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"action", "text"}, ("action",))
        action = _req_enum(args, "action", ("read", "write"))
        if action == "read":
            if "text" in args:
                _invalid("read 不接受 text")
            return {"action": "read", "text": self.clipboard_text, "length": len(self.clipboard_text)}, None
        text = _req_str(args, "text", allow_empty=True, max_len=100000, strip=False)
        self.clipboard_text = text
        return {"action": "write", "written": True, "length": len(text)}, None

    def _tool_screen(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"display", "mode", "detail"})
        display = _opt_enum(args, "display", ("main", "background"), default="main")
        mode = _opt_enum(args, "mode", ("tree", "image", "both"), default="tree")
        assert display is not None and mode is not None
        return self._observe_data(display, mode=mode, detail=_opt_bool(args, "detail"))

    def _tool_tap(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"observation", "id", "long"}, ("observation", "id"))
        element_id = _req_int(args, "id", minimum=1)
        long_value = _opt_bool(args, "long")
        obs = self._resolve(args["observation"])
        if obs.mode == "image":
            _invalid("该图片观测没有元素编号，请用 tap_xy 或 screen(mode=tree/both)")
        scene = obs.scene
        if element_id not in scene["meta"]:
            _fail("NOT_FOUND", f"这一屏没有编号 {element_id}")
        info = self._exec_tap(self.displays[obs.display], scene, element_id, long_value)
        data, _ = self._after(obs.display)
        element = next(el for el in scene["elements"] if el["id"] == element_id)
        data.update({"action": "long" if long_value else "tap", "dispatched": True,
                     "source": element["source"], "point": copy.deepcopy(element["center"]),
                     "changed": info["changed"], "tapped": {"id": element_id, "long": long_value,
                                                            "text": element.get("text")}})
        return data, None

    def _tool_tap_xy(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"observation", "x", "y", "action", "x2", "y2", "duration_ms"},
                ("observation", "x", "y"))
        x, y = _req_int(args, "x", minimum=0), _req_int(args, "y", minimum=0)
        action = _req_enum(args, "action", ("tap", "long", "swipe")) if "action" in args else \
            (_opt_enum(args, "action", ("tap", "long", "swipe"), default="tap") or "tap")
        if action == "swipe":
            if "x2" not in args or "y2" not in args:
                _invalid("swipe 需要 x2 和 y2")
            x2, y2 = _req_int(args, "x2", minimum=0), _req_int(args, "y2", minimum=0)
            duration = _opt_int(args, "duration_ms", default=400, minimum=100, maximum=2000)
            assert duration is not None
        else:
            if any(key in args for key in ("x2", "y2", "duration_ms")):
                _invalid("只有 swipe 可以带 x2、y2 或 duration_ms")
            x2 = y2 = None
            duration = None
        obs = self._resolve(args["observation"], need_image=True, gesture=True)
        if x >= obs.width or y >= obs.height:
            _invalid("坐标不在截图内")
        if action == "swipe":
            assert x2 is not None and y2 is not None
            if x2 >= obs.width or y2 >= obs.height:
                _invalid("滑动终点不在截图内")
        ds = self.displays[obs.display]
        obs.consumed = True
        touch: dict[str, Any] = {"action": action, "x": x, "y": y}
        if action == "swipe":
            touch.update({"x2": x2, "y2": y2, "duration_ms": duration})
        ds["touches"].append(touch)
        if ds["route"] == "canvas":
            ds["canvas_count"] += 1 if action == "tap" else 2 if action == "long" else 3
        self.canvas_events.append({"observation": obs.id, **touch})
        data, _ = self._after(obs.display)
        data.update({"action": action, "dispatched": True, "display": obs.display,
                     "start": {"x": x, "y": y}, "source_observation": obs.id,
                     "changed": True, "used_original_pixels": True, "relocated": False})
        if action == "swipe":
            data.update({"end": {"x": x2, "y": y2}, "duration_ms": duration})
        return data, None

    def _tool_type(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"observation", "id", "text", "submit", "display"}, ("text",))
        has_obs, has_id = "observation" in args, "id" in args
        if has_obs != has_id:
            _invalid("observation 与 id 必须成对提供，或都省略使用当前焦点")
        text = args["text"]
        if not isinstance(text, str):
            _invalid("text 必须是字符串")
        submit = _opt_bool(args, "submit")
        display_arg = _opt_enum(args, "display", ("main", "background"))
        if has_obs:
            obs = self._resolve(args["observation"])
            if display_arg is not None and display_arg != obs.display:
                _invalid("display 与 observation 的屏幕不一致")
            element_id = _req_int(args, "id", minimum=1)
            if obs.mode == "image":
                _invalid("该观测没有元素编号")
            meta = obs.scene["meta"].get(element_id)
            if meta is None:
                _fail("NOT_FOUND", f"这一屏没有编号 {element_id}")
            if meta.get("kind") != "input":
                _fail("NOT_EDITABLE", "指定元素不是输入框")
            display = obs.display
            info = self._exec_type(self.displays[display], obs.scene, str(meta["key"]), text, submit)
        else:
            display = display_arg or "main"
            # 与 V1 一致：省略 observation/id 时使用当前焦点，并保留 submit；生产
            # device.py 把这一路径映射为 run 的 type 步骤。无焦点、敏感字段与后台
            # 无焦点的拒绝仍由 _exec_type 负责，不在此无条件收紧参数。
            if not text or _utf16_len(text) > MAX_BODY:
                _invalid("当前焦点输入需要 1–2000 个 UTF-16 单元")
            ds = self.displays[display]
            info = self._exec_type(ds, self._scene(ds), None, text, submit)
        # 输入改变了屏幕内容：让输入前的观测失效，但不生成新屏、不回传原文或截图。
        # 只递增版本号，_resolve 的 version 检查会拒绝旧观测，调用方需重新 screen。
        self.displays[display]["version"] += 1
        return {"entered": True, "submitted": info["submitted"], "length": len(text)}, None

    def _tool_scroll(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"direction", "display", "observation", "id"}, ("direction",))
        direction = _req_enum(args, "direction", DIRECTIONS)
        has_obs, has_id = "observation" in args, "id" in args
        if has_obs != has_id:
            _invalid("observation 与 id 必须成对提供，或都省略")
        display_arg = _opt_enum(args, "display", ("main", "background"))
        if has_obs:
            obs = self._resolve(args["observation"])
            if display_arg is not None and display_arg != obs.display:
                _invalid("display 与 observation 的屏幕不一致")
            display = obs.display
            info = self._exec_scroll(self.displays[display], obs.scene, _req_int(args, "id", minimum=1), direction)
        else:
            display = display_arg or "main"
            ds = self.displays[display]
            info = self._exec_scroll(ds, self._scene(ds), None, direction)
        data, _ = self._after(display)
        data.update({"direction": direction, "dispatched": True, "moved": info["changed"],
                     "reached_end": info["page"] >= info["total_pages"] - 1, "changed": info["changed"],
                     "scrolled": {"page": info["page"], "total_pages": info["total_pages"]}})
        return data, None

    def _tool_key(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"key", "display"}, ("key",))
        key = _req_enum(args, "key", KEYS)
        display = _opt_enum(args, "display", ("main", "background"), default="main")
        assert display is not None
        changed = self._exec_key(self.displays[display], key)
        data, _ = self._after(display)
        data.update({"key": key, "dispatched": True, "changed": changed})
        return data, None

    def _tool_collect(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"observation", "list", "max_pages", "until"}, ("observation", "list"))
        obs = self._resolve(args["observation"])
        list_id = _req_int(args, "list", minimum=1)
        max_pages = _opt_int(args, "max_pages", default=10, minimum=1, maximum=30)
        assert max_pages is not None
        until = _opt_str(args, "until", max_len=2000)
        if obs.mode == "image":
            _invalid("该观测没有列表编号")
        result = self._exec_collect(obs.scene, list_id, max_pages, until)
        return {**result, "observation": obs.id, "display": obs.display}, None

    def _tool_run(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"display", "steps", "timeout_ms"}, ("steps",))
        display = _opt_enum(args, "display", ("main", "background"), default="main")
        assert display is not None
        _opt_int(args, "timeout_ms", default=30000, minimum=1, maximum=600000)
        raw_steps = args["steps"]
        if not isinstance(raw_steps, list) or not 1 <= len(raw_steps) <= MAX_STEPS:
            _invalid("steps 需要 1–30 步")
        prefix = "s" if display == "main" else "b"

        def selector(value: Any, path: str, depth: int = 1) -> dict[str, Any]:
            if not isinstance(value, dict):
                _invalid(f"{path} 必须是对象")
            if depth > 8:
                _invalid(f"{path} 选择器嵌套过深")
            allowed_num, allowed_lit = {"observation", "id"}, {"text", "description", "view_id", "role", "in", "index"}
            if "observation" in value or "id" in value:
                if set(value) != allowed_num or not isinstance(value.get("observation"), str):
                    _invalid(f"{path} 编号选择器需要 observation 和 id")
                sid = value["observation"]
                if _OBS_RE.fullmatch(sid) is None or sid[0] != prefix:
                    _invalid(f"{path}.observation 不属于该屏幕")
                return {"kind": "id", "observation": sid, "id": _req_int(value, "id", minimum=1)}
            if set(value) - allowed_lit or not any(k in value for k in ("text", "description", "view_id", "role")):
                _invalid(f"{path} 选择器字段不合法")
            result: dict[str, Any] = {"kind": "literal"}
            for key in ("text", "description", "view_id"):
                if key in value:
                    raw = value[key]
                    if not isinstance(raw, str) or not 1 <= len(raw) <= 300:
                        _invalid(f"{path}.{key} 必须是 1–300 字符字符串")
                    result[key] = raw
            if "role" in value:
                if not isinstance(value["role"], str) or not value["role"]:
                    _invalid(f"{path}.role 不合法")
                result["role"] = value["role"]
            if "index" in value:
                result["index"] = _req_int(value, "index", minimum=0)
            if "in" in value:
                result["in"] = selector(value["in"], f"{path}.in", depth + 1)
            return result

        def condition(value: Any, path: str, depth: int = 1) -> dict[str, Any]:
            if not isinstance(value, dict) or len(value) != 1 or depth > 8:
                _invalid(f"{path} 条件必须是单个操作符")
            op, arg = next(iter(value.items()))
            if op in ("exists", "gone"):
                return {"op": op, "selector": selector(arg, f"{path}.{op}")}
            if op == "app":
                if not isinstance(arg, str) or not arg:
                    _invalid(f"{path}.app 不合法")
                return {"op": op, "app": arg}
            if op == "changed":
                if arg is not True:
                    _invalid(f"{path}.changed 必须是 true")
                return {"op": op}
            if op == "text_equals":
                if not isinstance(arg, dict) or set(arg) != {"on", "text"} or not isinstance(arg["text"], str):
                    _invalid(f"{path}.text_equals 需要 on 和 text")
                return {"op": op, "selector": selector(arg["on"], f"{path}.text_equals.on"), "text": arg["text"]}
            if op in ("any", "all"):
                if not isinstance(arg, list) or not 1 <= len(arg) <= 30:
                    _invalid(f"{path}.{op} 需要 1–30 项条件")
                return {"op": op, "items": [condition(item, f"{path}.{op}[{i}]", depth + 1) for i, item in enumerate(arg)]}
            _invalid(f"{path} 不支持条件：{op}")

        action_fields = {"open": {"app", "url"}, "tap": {"on", "long"}, "type": {"on", "text", "submit"},
                         "scroll": {"on", "direction"}, "key": {"key"}, "wait": {"until"},
                         "collect": {"on", "max_pages", "until"}, "read": set()}
        steps: list[dict[str, Any]] = []
        for index, raw in enumerate(raw_steps):
            path = f"steps[{index}]"
            if not isinstance(raw, dict):
                _invalid(f"{path} 必须是对象")
            name = raw.get("do")
            if not isinstance(name, str) or name not in action_fields:
                _invalid(f"{path}.do 不支持")
            if set(raw) - {"do", "expect", "optional", "timeout_ms"} - action_fields[name]:
                _invalid(f"{path} 包含未知字段")
            step: dict[str, Any] = {"do": name, "index": index,
                                    "optional": _opt_bool(raw, "optional")}
            if "expect" in raw:
                step["expect"] = condition(raw["expect"], f"{path}.expect")
            if "timeout_ms" in raw:
                _opt_int(raw, "timeout_ms", minimum=1, maximum=60000)
            if name == "open":
                if ("app" in raw) == ("url" in raw):
                    _invalid(f"{path} open 需要恰好一个 app 或 url")
                step["app"] = _opt_str(raw, "app", max_len=512)
                step["url"] = _opt_str(raw, "url", max_len=2048)
            elif name == "tap":
                if "on" not in raw:
                    _invalid(f"{path}.tap 需要 on")
                step["on"] = selector(raw["on"], f"{path}.on")
                step["long"] = _opt_bool(raw, "long")
            elif name == "type":
                if "text" not in raw or not isinstance(raw["text"], str):
                    _invalid(f"{path}.type 需要 text")
                if _utf16_len(raw["text"]) > (MAX_BG_BODY if display == "background" else MAX_BODY):
                    _invalid(f"{path}.text 过长")
                step["text"] = raw["text"]
                step["on"] = selector(raw["on"], f"{path}.on") if "on" in raw else None
                step["submit"] = _opt_bool(raw, "submit")
            elif name == "scroll":
                if "direction" not in raw:
                    _invalid(f"{path}.scroll 需要 direction")
                step["direction"] = _req_enum(raw, "direction", DIRECTIONS)
                step["on"] = selector(raw["on"], f"{path}.on") if "on" in raw else None
            elif name == "key":
                step["key"] = _req_enum(raw, "key", KEYS)
            elif name == "wait":
                if "until" not in raw:
                    _invalid(f"{path}.wait 需要 until")
                step["until"] = condition(raw["until"], f"{path}.until")
            elif name == "collect":
                if "on" not in raw:
                    _invalid(f"{path}.collect 需要 on")
                step["on"] = selector(raw["on"], f"{path}.on")
                pages = _opt_int(raw, "max_pages", default=10, minimum=1, maximum=30)
                assert pages is not None
                step["max_pages"] = pages
                step["until"] = _opt_str(raw, "until", max_len=2000)
            steps.append(step)

        ds = self.displays[display]

        def matches(scene: dict[str, Any], sel: dict[str, Any]) -> list[dict[str, Any]]:
            if sel["kind"] == "id":
                obs = self.observations.get(sel["observation"])
                if obs is None or self.current_obs[display] != obs.id or obs.mode == "image":
                    _fail("STALE_OBSERVATION", "编号选择器引用的观测不可用")
                return [e for e in scene["elements"] if e["id"] == sel["id"]]
            candidates = list(scene["elements"])
            if "in" in sel:
                parents = matches(scene, sel["in"])
                def inside(element: dict[str, Any]) -> bool:
                    b = element["bounds"]
                    return any(b["left"] >= p["bounds"]["left"] and b["right"] <= p["bounds"]["right"]
                               and b["top"] >= p["bounds"]["top"] and b["bottom"] <= p["bounds"]["bottom"]
                               for p in parents)
                candidates = [e for e in candidates if inside(e) and e not in parents]
            aliases = {"button": "按钮", "input": "输入框", "list": "列表", "switch": "开关", "text": "文本"}
            for key in ("text", "description", "view_id", "role"):
                if key in sel:
                    wanted = aliases.get(sel[key], sel[key]) if key == "role" else sel[key]
                    candidates = [e for e in candidates if e.get(key) == wanted]
            return candidates

        def resolve(scene: dict[str, Any], sel: dict[str, Any], path: str) -> dict[str, Any] | None:
            found = matches(scene, sel)
            if not found:
                return None
            if sel["kind"] == "literal":
                if len(found) > 1 and "index" not in sel:
                    _fail("AMBIGUOUS_SELECTOR", f"{path} 匹配到多个元素")
                index = int(sel.get("index", 0))
                if index >= len(found):
                    return None
                found = [found[index]]
            element = found[0]
            return {"id": element["id"], "element": element, "meta": scene["meta"].get(element["id"], {})}

        def evaluate(cond: dict[str, Any], scene: dict[str, Any], before: tuple[Any, ...] | None) -> bool:
            op = cond["op"]
            if op in ("exists", "gone"):
                yes = bool(matches(scene, cond["selector"]))
                return yes if op == "exists" else not yes
            if op == "app":
                return cond["app"] in (scene["package"], scene["app"])
            if op == "changed":
                return before is not None and self._fingerprint(scene) != before
            if op == "text_equals":
                found = matches(scene, cond["selector"])
                return len(found) == 1 and found[0].get("text") == cond["text"]
            if op == "any":
                return any(evaluate(c, scene, before) for c in cond["items"])
            return all(evaluate(c, scene, before) for c in cond["items"])

        records: list[dict[str, Any]] = []
        applied = 0
        try:
            for step in steps:
                before_scene = self._scene(ds)
                before_fp = self._fingerprint(before_scene)
                try:
                    do = step["do"]
                    if do == "open":
                        self._exec_open(ds, step["app"], step["url"])
                        applied += 1
                    elif do == "tap":
                        resolved = resolve(before_scene, step["on"], f"steps[{step['index']}].on")
                        if resolved is None:
                            _fail("NOT_FOUND", "找不到点击目标")
                        self._exec_tap(ds, before_scene, resolved["id"], step["long"])
                        applied += 1
                    elif do == "type":
                        scene_now = before_scene
                        key = None
                        if step["on"] is not None:
                            resolved = resolve(scene_now, step["on"], f"steps[{step['index']}].on")
                            if resolved is None:
                                _fail("NOT_FOUND", "找不到输入框")
                            if resolved["meta"].get("kind") != "input":
                                _fail("NOT_EDITABLE", "目标不是输入框")
                            key = str(resolved["meta"]["key"])
                        self._exec_type(ds, scene_now, key, step["text"], step["submit"])
                        applied += 1
                    elif do == "scroll":
                        list_id = None
                        if step["on"] is not None:
                            resolved = resolve(before_scene, step["on"], f"steps[{step['index']}].on")
                            if resolved is None:
                                _fail("NOT_FOUND", "找不到列表")
                            list_id = resolved["id"]
                        self._exec_scroll(ds, before_scene, list_id, step["direction"])
                        applied += 1
                    elif do == "key":
                        self._exec_key(ds, step["key"])
                        applied += 1
                    elif do == "wait":
                        if not evaluate(step["until"], self._scene(ds), before_fp):
                            _fail("TIMEOUT", "wait 条件未满足")
                    elif do == "collect":
                        resolved = resolve(before_scene, step["on"], f"steps[{step['index']}].on")
                        if resolved is None:
                            _fail("NOT_FOUND", "找不到列表")
                        self._exec_collect(before_scene, resolved["id"], step["max_pages"], step["until"])
                except ToolError as exc:
                    if step["optional"] and exc.code in ("NOT_FOUND", "NOT_EDITABLE", "NOT_SCROLLABLE", "AMBIGUOUS_SELECTOR"):
                        records.append({"index": step["index"], "do": step["do"], "ok": True, "skipped": True})
                        continue
                    raise
                if "expect" in step and not evaluate(step["expect"], self._scene(ds), before_fp):
                    _fail("EXPECT_FAILED", f"steps[{step['index']}] expect 条件未满足")
                records.append({"index": step["index"], "do": step["do"], "ok": True, "skipped": False})
        except ToolError as exc:
            details = {"step_index": len(records), "completed": records}
            raise ToolError(exc.code, exc.message, "possible" if applied else "none", details) from None
        obs = self._observe(display)
        data = self._payload(obs)
        data.update({"steps": records, "completed": len(records), "warnings": [], "changed": applied > 0})
        return data, None

    def _tool_handoff(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"reason", "display", "timeout_ms"}, ("reason",))
        reason = _req_str(args, "reason", max_len=2000)
        display = _opt_enum(args, "display", ("main", "background"), default="main")
        assert display is not None
        timeout = _opt_int(args, "timeout_ms", default=600000, minimum=1, maximum=600000)
        assert timeout is not None
        if timeout <= 100:
            status = "timeout"
        elif "停止" in reason or "stop" in reason.casefold():
            status = "stop"
        else:
            status = "continue"
        record = {"id": f"handoff_{len(self.handoffs) + 1}", "reason": reason, "display": display,
                  "timeout_ms": timeout, "status": status}
        self.handoffs.append(record)
        return {**record, "handoff_id": record["id"], "continued": status == "continue",
                "stopped": status == "stop", "timed_out": status == "timeout"}, None

    def _tool_android_shell(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"command", "timeout_ms"}, ("command",))
        command = args["command"]
        if not isinstance(command, str) or not command.strip():
            _invalid("command 必须是非空字符串")
        if len(command.encode("utf-8")) > 2048 or "\x00" in command:
            _invalid("command 长度或字符不合法")
        timeout = _opt_int(args, "timeout_ms", default=30000, minimum=100, maximum=60000)
        assert timeout is not None
        if "\n" in command or "\r" in command:
            _fail("UNSUPPORTED_COMMAND", "不支持交互式多行脚本")
        stripped = command.strip()
        lowered = stripped.lower()
        if re.match(r"^(top|vim?|nano|less|more|watch|ping)\b", lowered):
            _fail("UNSUPPORTED_COMMAND", "不支持交互式命令")
        sleep = re.fullmatch(r"sleep\s+(\d+(?:\.\d+)?)", stripped)
        if sleep is not None and float(sleep.group(1)) * 1000 > timeout:
            _fail("TIMEOUT", "命令在超时时间内未完成")
        if re.match(r"^(reboot|shutdown|su|rm\s+-rf\s+/|mkfs|dd\s+if=)", lowered):
            _fail("UNAVAILABLE", "合成设备禁止破坏性或提权命令")
        exit_code, stdout, stderr = 0, "", ""
        if stripped == "id":
            stdout = "uid=2000(shell) gid=2000(shell) context=u:r:shell:s0\n"
        elif stripped == "whoami":
            stdout = "shell\n"
        elif stripped == "pwd":
            stdout = "/\n"
        elif stripped.startswith("echo "):
            stdout = stripped[5:] + "\n"
        elif stripped in ("uname", "uname -a"):
            stdout = "Linux localhost 6.1.0-synthetic aarch64 Android\n"
        elif stripped.startswith("getprop"):
            pair = stripped.split(maxsplit=1)
            stdout = "Hermes Synthetic Phone\n" if len(pair) == 2 and pair[1] == "ro.product.model" else ""
        elif stripped.startswith("pm list packages"):
            stdout = "".join(f"package:{app['package']}\n" for app in APPS)
        elif stripped == "date":
            stdout = self._now() + "\n"
        elif stripped in ("true", ":") or sleep is not None:
            pass
        elif stripped == "false":
            exit_code = 1
        elif re.fullmatch(r"exit\s+\d+", stripped):
            exit_code = max(0, min(255, int(stripped.split()[1])))
        else:
            exit_code = 127
            stderr = f"sh: {stripped.split()[0]}: not found\n"
        return {"command": stripped, "identity": {"uid": 2000, "user": "shell"},
                "exit_code": exit_code, "stdout": stdout, "stderr": stderr,
                "truncated": False, "timed_out": False}, None

    def _tool_mascot(self, args: dict[str, Any]) -> ToolResult:
        """合成吉祥物：只验证动作与字段，不触及真实悬浮层。"""
        action = args.get("action")
        if action not in ("show", "hide", "say", "live", "ask", "status", "collapse"):
            _invalid("mascot 需要有效 action")
        fields = {
            "show": {"action", "mood", "text"},
            "hide": {"action"},
            "say": {"action", "mood", "text"},
            "live": {"action", "mood", "text", "percent"},
            "ask": {"action", "question", "choices", "free_form", "multi_select", "timeout_ms"},
            "status": {"action"},
            "collapse": {"action"},
        }[str(action)]
        _fields(args, fields, ("action",) if action != "ask" else ("action", "question"))
        if action == "ask":
            return {"ok": True, "answered": False, "reason": "unavailable"}, None
        if action in ("say", "live") and not isinstance(args.get("text"), str):
            _invalid("mascot 需要 text")
        ok = action not in ("hide",)
        return {"ok": True, "visible": ok, "action": action}, None

    def _diag_text(self, section: str) -> str:
        if section == "summary":
            return (f"合成诊断摘要\n调用次数：{self.call_count}\n失败次数：{self.error_count}\n"
                    f"主屏：{self.displays['main']['app']}\n后台屏：{self.displays['background']['app']}\n")
        if section == "app_errors":
            failed = [row for row in self.history if not row["ok"]][-5:]
            return "最近应用错误：\n" + "\n".join(f"{row['name']} -> {row.get('code')}" for row in failed) if failed else "应用错误：无\n"
        if section == "failure":
            return (f"最近失败：{self.last_error['code']} {self.last_error['message']}\n"
                    if self.last_error is not None else "失败记录：暂无\n")
        if section == "evidence":
            return f"观测数量：{len(self.observations)}\n剪贴板长度：{len(self.clipboard_text)}\n"
        if section == "engine":
            return f"合成引擎正常\n虚拟时间：{self._now()}\n媒体任务：{len(self.media_tasks)}\n"
        return f"语音证据（合成）：未访问真实麦克风，时间 {self._now()}\n"

    def _tool_diagnostics(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"section", "refresh"})
        section = _opt_enum(args, "section", DIAG_SECTIONS, default="summary")
        assert section is not None
        refresh = _opt_bool(args, "refresh", True)
        if refresh:
            cached = {"text": self._diag_text(section), "captured_at": self._now()}
            self.diag_cache[section] = cached
        else:
            found = self.diag_cache.get(section)
            if found is None:
                _fail("UNAVAILABLE", f"尚未刷新诊断段 {section}")
            cached = found
        return {"section": section, "text": cached["text"], "captured_at": cached["captured_at"],
                "report_path": f"{DIAG_PATH}/{section}.txt", "from_cache": not refresh,
                "refreshed": refresh}, None

    # ------------------------------------------------------------ 7 个人助理工具
    def _tool_photos_recent(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"limit", "offset", "album"})
        limit = _opt_int(args, "limit", default=20, minimum=1, maximum=50)
        offset = _opt_int(args, "offset", default=0, minimum=0)
        assert limit is not None and offset is not None
        album = _opt_str(args, "album", max_len=200)
        entries = [photo for photo in PHOTOS if album is None or photo["album"] == album]
        page = entries[offset:offset + limit]
        rows = [{
            "id": photo["id"], "name": photo["name"], "taken_at": photo["taken_at"],
            "album": photo["album"], "width": photo["width"], "height": photo["height"],
            "mime_type": "image/png" if str(photo["name"]).lower().endswith(".png") else "image/jpeg",
        } for photo in page]
        return {"photos": rows, "total": len(entries), "limit": limit, "offset": offset,
                "has_more": offset + len(page) < len(entries)}, None

    def _tool_photo_view(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"id", "max_edge"}, ("id",))
        photo_id = _req_str(args, "id", max_len=256)
        max_edge = _opt_int(args, "max_edge", default=1280, minimum=64, maximum=2048)
        assert max_edge is not None
        photo = PHOTOS_BY_ID.get(photo_id)
        if photo is None:
            _fail("NOT_FOUND", "相册里没有这张照片")
        original_w, original_h = int(photo["width"]), int(photo["height"])
        scale = min(1.0, max_edge / max(original_w, original_h))
        width, height = max(1, round(original_w * scale)), max(1, round(original_h * scale))
        png = _photo_png(photo_id, width, height)
        return {"id": photo_id, "name": photo["name"], "taken_at": photo["taken_at"],
                "album": photo["album"], "width": original_w, "height": original_h,
                "mime_type": "image/png" if str(photo["name"]).lower().endswith(".png") else "image/jpeg",
                "max_edge": max_edge, "image": {"width": width, "height": height, "mime_type": "image/png"},
                "description": photo["description"]}, _image(png)

    def _tool_notify_user(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"text", "title"}, ("text",))
        text = _req_str(args, "text", max_len=2000)
        title = _opt_str(args, "title", max_len=100) or "DSH 伙伴"
        self.notice_seq += 1
        record = {"id": f"notice_user_{self.notice_seq}",
                  "package": "io.github.ccch1mneyyy.dsh_app.companion", "app": "DSH 伙伴",
                  "title": title, "text": text, "posted_at": self._now()}
        self.notices.insert(0, record)
        return {"delivered": True, "posted": True, "notification_id": record["id"],
                "title": title, "text": text, "posted_at": record["posted_at"]}, None

    def _tool_recent_notices(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"package", "limit", "include_content"})
        package = _opt_str(args, "package", max_len=255)
        if package is not None and re.fullmatch(r"^[A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)*$", package) is None:
            _invalid("package 必须是合法包名")
        limit = _opt_int(args, "limit", default=20, minimum=1, maximum=50)
        assert limit is not None
        include = _opt_bool(args, "include_content")
        entries = [row for row in self.notices if package is None or row["package"] == package]
        entries.sort(key=lambda row: str(row["posted_at"]), reverse=True)
        rows: list[dict[str, Any]] = []
        for notice in entries[:limit]:
            row: dict[str, Any] = {"id": notice["id"], "package": notice["package"], "app": notice["app"],
                                   "posted_at": notice["posted_at"], "ongoing": True}
            if include:
                row.update(title=notice["title"], text=notice["text"])
            rows.append(row)
        return {"notices": rows, "count": len(rows), "total": len(entries), "limit": limit,
                "truncated": len(entries) > limit}, None

    def _tool_map_open(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"address", "lat", "lng", "map", "mode"})
        has_address, has_lat, has_lng = "address" in args, "lat" in args, "lng" in args
        if has_address and (has_lat or has_lng):
            _invalid("address 与 lat/lng 只能二选一")
        if has_lat != has_lng or (not has_address and not (has_lat and has_lng)):
            _invalid("需要 address，或者同时提供 lat 和 lng")
        if has_address:
            destination: dict[str, Any] = {"address": _req_str(args, "address", max_len=500)}
        else:
            lat, lng = _opt_num(args, "lat"), _opt_num(args, "lng")
            assert lat is not None and lng is not None
            if not (-90 <= float(lat) <= 90 and -180 <= float(lng) <= 180):
                _invalid("经纬度超出范围")
            destination = {"lat": lat, "lng": lng}
        map_name = _opt_enum(args, "map", MAPS, default="system")
        mode = _opt_enum(args, "mode", MAP_MODES, default="search")
        assert map_name is not None and mode is not None
        if map_name in ("amap", "baidu") and mode == "search":
            _fail("UNAVAILABLE", "原生 Device 不支持指定地图的搜索模式")
        package = {"amap": "com.autonavi.minimap", "baidu": "com.baidu.BaiduMap",
                   "system": "com.android.intentresolver"}[map_name]
        uri = (f"geo:0,0?q={quote_plus(str(destination['address']))}" if map_name == "system" and "address" in destination
               else f"geo:{destination.get('lat', 0)},{destination.get('lng', 0)}")
        record = {"id": f"map_{len(self.map_history) + 1}", "map": map_name, "mode": mode,
                  "destination": destination, "uri": uri, "package": package, "opened_at": self._now()}
        self.map_history.append(record)
        return {"opened": True, "launched": True, **record}, None

    def _reminder_view(self, record: dict[str, Any]) -> dict[str, Any]:
        return {key: record[key] for key in ("id", "text", "time", "timezone", "status")}

    def _sync_reminders(self) -> None:
        for record in self.reminders.values():
            if record["status"] == "scheduled" and _aware_dt(str(record["time"]), "time") <= self.now:
                record["status"] = "fired"

    def _duplicate_reminder(self, exclude: str | None, text: str, when: datetime) -> None:
        for rid, record in self.reminders.items():
            if rid != exclude and record["status"] == "scheduled" and record["text"] == text and \
                    _aware_dt(str(record["time"]), "time") == when:
                _fail("DUPLICATE", "已存在相同的提醒，未重复创建")

    def _tool_reminder(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"action", "id", "text", "time", "timezone", "start", "end", "limit"}, ("action",))
        action = _req_enum(args, "action", ("create", "list", "update", "cancel"))
        self._sync_reminders()
        if action == "create":
            _fields(args, {"action", "text", "time", "timezone"}, ("text", "time"))
            text = _req_str(args, "text", max_len=1000)
            parsed = _aware_dt(_req_str(args, "time", max_len=64), "time")
            tz_raw = _opt_str(args, "timezone", max_len=64)
            tz_name = _tz_name(tz_raw) if tz_raw is not None else _offset_label(parsed)
            if tz_raw is not None:
                check_timezone_match(parsed, tz_name)
            self._duplicate_reminder(None, text, parsed)
            self.reminder_seq += 1
            record = {"id": f"rem_{self.reminder_seq:03d}", "text": text,
                      "time": parsed.isoformat(timespec="seconds"), "timezone": tz_name,
                      "status": "scheduled" if parsed > self.now else "fired"}
            self.reminders[record["id"]] = record
            return {"reminder": self._reminder_view(record)}, None
        if action == "list":
            _fields(args, {"action", "start", "end", "limit"})
            start = _aware_dt(_req_str(args, "start", max_len=64), "start") if "start" in args else None
            end = _aware_dt(_req_str(args, "end", max_len=64), "end") if "end" in args else None
            if start is not None and end is not None and start > end:
                _invalid("start 不能晚于 end")
            limit = _opt_int(args, "limit", default=50, minimum=1, maximum=100)
            assert limit is not None
            rows = [record for record in self.reminders.values() if record["status"] == "scheduled"]
            if start is not None:
                rows = [row for row in rows if _aware_dt(str(row["time"]), "time") >= start]
            if end is not None:
                rows = [row for row in rows if _aware_dt(str(row["time"]), "time") <= end]
            rows.sort(key=lambda row: _aware_dt(str(row["time"]), "time"))
            return {"reminders": [self._reminder_view(row) for row in rows[:limit]],
                    "truncated": len(rows) > limit}, None
        rid = _req_str(args, "id", max_len=128)
        record = self.reminders.get(rid)
        if action == "update":
            _fields(args, {"action", "id", "text", "time", "timezone"})
            if not any(key in args for key in ("text", "time", "timezone")):
                _invalid("update 至少需要 text、time 或 timezone 中的一项")
            if record is None:
                _fail("NOT_FOUND", f"没有这个提醒：{rid}")
            if record["status"] == "fired":
                _fail("ALREADY_FIRED", f"提醒已经触发，不能{action}")
            if record["status"] == "cancelled":
                _fail("ALREADY_CANCELLED", "这条提醒已经取消")
            new_text = _req_str(args, "text", max_len=1000) if "text" in args else str(record["text"])
            current = _aware_dt(str(record["time"]), "time")
            new_time = _aware_dt(_req_str(args, "time", max_len=64), "time") if "time" in args else current
            tz_raw = _opt_str(args, "timezone", max_len=64)
            if tz_raw is not None:
                tz_name = _tz_name(tz_raw)
                if "time" in args:
                    check_timezone_match(new_time, tz_name)
                else:
                    new_time = current.astimezone(_tz(tz_name))
            else:
                tz_name = _offset_label(new_time) if "time" in args else str(record["timezone"])
            self._duplicate_reminder(rid, new_text, new_time)
            record.update(text=new_text, time=new_time.isoformat(timespec="seconds"), timezone=tz_name,
                          status="scheduled" if new_time > self.now else "fired")
            return {"reminder": self._reminder_view(record)}, None
        _fields(args, {"action", "id"})
        if record is None:
            _fail("NOT_FOUND", f"没有这个提醒：{rid}")
        if record["status"] == "fired":
            _fail("ALREADY_FIRED", f"提醒已经触发，不能{action}")
        if record["status"] == "cancelled":
            _fail("ALREADY_CANCELLED", "这条提醒已经取消")
        record["status"] = "cancelled"
        return {"reminder": self._reminder_view(record)}, None

    def _tool_public_lookup(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"question", "place", "city", "date", "timezone"}, ("question",))
        question = _req_str(args, "question", max_len=1000)
        place = _opt_str(args, "place", max_len=200)
        city = _opt_str(args, "city", max_len=100)
        date_text = _opt_str(args, "date", max_len=10)
        day = _date(date_text, "date") if date_text is not None else self.now.date()
        date_text = day.isoformat()
        tz_raw = _opt_str(args, "timezone", max_len=64)
        tz_name = _tz_name(tz_raw) if tz_raw is not None else None
        subject = place or question
        evidence: list[dict[str, Any]] = []
        checked_at = self._now()
        if any(word in subject for word in ("博物馆", "美术馆", "展览馆")):
            if day.weekday() == 0:
                conclusion, quote = f"{subject} 在 {date_text}（周一）闭馆。", "每周一闭馆，法定节假日除外。"
            else:
                conclusion, quote = f"{subject} 在 {date_text} 开放，09:00–17:00。", "周二至周日 09:00–17:00 开放。"
            evidence.append({"title": "合成场馆公告", "url": "https://synthetic.invalid/venue", "quote": quote, "fetched_at": checked_at})
            status = "verified"
        elif "图书馆" in subject:
            conclusion = f"{subject} 在 {date_text} 开放，08:30–21:00。"
            evidence.append({"title": "合成图书馆公告", "url": "https://synthetic.invalid/library",
                             "quote": "开放时间 08:30–21:00。", "fetched_at": checked_at})
            status = "verified"
        else:
            status = "partial"
            conclusion = f"未能核实「{subject}」在 {date_text} 的公开开放安排。"
        self.lookup_seq += 1
        record = {"lookup_id": f"lookup_{self.lookup_seq:03d}", "question": question, "place": place,
                  "city": city, "date": date_text, "timezone": tz_name, "status": status,
                  "conclusion": conclusion, "applicable_date": date_text, "evidence": evidence,
                  "checked_at": checked_at, "network_used": False}
        self.lookups.append(copy.deepcopy(record))
        return record, None

    # -------------------------------------------------------------- 2 媒体工具
    def _provider(self, value: str) -> str:
        aliases = {"ark": "ark", "ark-video": "ark", "volcengine": "ark",
                   "aliyun": "aliyun", "ali-video": "aliyun", "dashscope": "aliyun"}
        provider = aliases.get(value.casefold())
        if provider is None:
            _fail("UNSUPPORTED_PROVIDER", f"不支持的媒体供应商：{value}")
        return provider

    def _media_task(self, provider_arg: str, task_id: str, model: str | None) -> dict[str, Any]:
        provider = self._provider(provider_arg)
        task = self.media_tasks.get(f"{provider}:{task_id}")
        if task is None:
            _fail("NOT_FOUND", f"没有这个媒体任务：{task_id}")
        if model is not None and task["model"] != model:
            _invalid("model 与任务记录不一致")
        return task

    def _media_view(self, task: dict[str, Any], reused: bool = False) -> dict[str, Any]:
        view: dict[str, Any] = {"provider": task["provider"], "task_id": task["task_id"],
                                "model": task["model"], "status": task["status"]}
        for key in ("created_at", "updated_at"):
            if task.get(key):
                view[key] = task[key]
        if task["status"] == "completed":
            view.update(already_ready=True, reused_result=reused)
        elif task["status"] == "failed":
            view["failure"] = {"code": "provider_failed", "message": task.get("error") or "媒体任务失败"}
        elif task["status"] == "running":
            view.update(progress=task.get("progress", 0), remaining_ms=task.get("remaining_ms", 0))
        return view

    def _media_files(self, task: dict[str, Any], download: bool) -> list[dict[str, Any]]:
        output = task.get("output") or {}
        is_image = task["kind"] == "image"
        info: dict[str, Any] = {"type": "image" if is_image else "video",
                                "mime_type": "image/png" if is_image else "video/mp4"}
        if "seconds" in output:
            info["duration_ms"] = int(output["seconds"]) * 1000
        if not download:
            info["url"] = output.get("url")
            return [info]
        key = f"{task['provider']}:{task['task_id']}"
        saved = self.media_downloads.get(key)
        created = saved is None
        if saved is None:
            saved = {"path": f"/synthetic/download/{task['provider']}-{task['task_id']}." + ("png" if is_image else "mp4"),
                     "bytes": int(output.get("bytes") or 0), "downloads": 0}
            self.media_downloads[key] = saved
        saved["downloads"] = int(saved["downloads"]) + 1
        info.update(path=saved["path"], size=saved["bytes"], reused=not created)
        return [info]

    def _media_image(self, task: dict[str, Any]) -> tuple[dict[str, Any], dict[str, Any]]:
        png = _photo_png(f"media:{task['provider']}:{task['task_id']}", 512, 512)
        return {"width": 512, "height": 512, "mime_type": "image/png"}, _image(png)

    def _tool_get_media_result(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"provider", "task_id", "model", "download"}, ("provider", "task_id"))
        provider = _req_str(args, "provider", max_len=64)
        task_id = _req_str(args, "task_id", max_len=256)
        model = _opt_str(args, "model", max_len=128)
        download = _opt_bool(args, "download")
        task = self._media_task(provider, task_id, model)
        task["polls"] = int(task.get("polls", 0)) + 1
        reused = task["status"] == "completed" and task["polls"] > 1
        if task["status"] == "running":
            if task["polls"] == 1:
                task["progress"] = 70
                task["remaining_ms"] = max(0, int(task.get("remaining_ms", 0)) // 2)
            else:
                task.update(status="completed", progress=100, remaining_ms=0, updated_at=self._now())
        view = self._media_view(task, reused)
        image = None
        if task["status"] == "completed":
            view["files"] = self._media_files(task, download)
            if task["kind"] == "image":
                view["image"], image = self._media_image(task)
        return view, image

    def _tool_resume_media(self, args: dict[str, Any]) -> ToolResult:
        _fields(args, {"provider", "task_id", "model", "download", "timeout_ms", "poll_interval_ms"},
                ("provider", "task_id"))
        provider = _req_str(args, "provider", max_len=64)
        task_id = _req_str(args, "task_id", max_len=256)
        model = _opt_str(args, "model", max_len=128)
        download = _opt_bool(args, "download", True)
        timeout = _opt_int(args, "timeout_ms", default=120000, minimum=1, maximum=1800000)
        interval = _opt_int(args, "poll_interval_ms", default=5000, minimum=1, maximum=300000)
        assert timeout is not None and interval is not None
        task = self._media_task(provider, task_id, model)
        timed_out, waited = False, 0
        if task["status"] == "running":
            remaining = int(task.get("remaining_ms", 0))
            if timeout < remaining:
                timed_out, waited = True, timeout
                task["progress"] = min(95, int(task.get("progress", 0)) + 10)
            else:
                waited = remaining
                task.update(status="completed", progress=100, remaining_ms=0, updated_at=self._now())
        task["polls"] = int(task.get("polls", 0)) + 1
        view = self._media_view(task, task["status"] == "completed" and task["polls"] > 1)
        image = None
        if task["status"] == "completed":
            view["files"] = self._media_files(task, download)
            if task["kind"] == "image":
                view["image"], image = self._media_image(task)
        view.update(waited_ms=waited, timed_out=timed_out)
        return view, image


__all__ = ["Synthetic", "TOOL_NAMES"]
