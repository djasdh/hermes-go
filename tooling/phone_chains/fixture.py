"""手机对象与调用链黑盒的确定性合成设备夹具。

只模拟 Android 数据来源和可控模型输出，不实现 SDK、注册、权限或分发。
非新增工具名回落 ``hermes_mcp.synthetic.Synthetic``。
"""

from __future__ import annotations

import copy
import hashlib
import math
import re
import sys
from datetime import date
from pathlib import Path
from typing import Any, NoReturn

_ROOT = Path(__file__).resolve().parents[2]
_TOOLS_DIR = str(_ROOT / "tools")
if _TOOLS_DIR not in sys.path:
    sys.path.insert(0, _TOOLS_DIR)

from hermes_mcp.common import ToolError  # noqa: E402
from hermes_mcp.synthetic import Synthetic  # noqa: E402


NOW = "2026-12-19T12:00:00+08:00"
SEED = 42
DIMENSIONS = 768
DEFAULT_SPACE = "clip"
DEFAULT_LIMIT = 20
TEXT_THRESHOLD = 0.35
RESOURCE_THRESHOLD = 0.50

NEW_TOOLS = frozenset({
    "media", "video", "audio", "contacts", "calendar_list", "notifications",
    "embedding", "vectors", "vision", "annotation", "resources", "search",
})


def _invalid(message: str, details: dict[str, Any] | None = None) -> NoReturn:
    raise ToolError("INVALID_ARGUMENT", message, effect="none", details=details)


def _not_found(ref: str, kind: str | None = None) -> NoReturn:
    label = f"{kind}:{ref}" if kind and not ref.startswith(f"{kind}:") else ref
    raise ToolError("NOT_FOUND", f"资源不存在或已失效：{label}", effect="none")


def _req_int(args: dict[str, Any], key: str, *, default: int | None = None,
             minimum: int | None = None, maximum: int | None = None) -> int:
    if key not in args:
        if default is None:
            _invalid(f"缺少整数参数：{key}")
        return default
    value = args[key]
    if isinstance(value, bool) or not isinstance(value, int):
        _invalid(f"{key} 必须是整数")
    if minimum is not None and value < minimum:
        _invalid(f"{key} 不能小于 {minimum}")
    if maximum is not None and value > maximum:
        _invalid(f"{key} 不能大于 {maximum}")
    return value


def _opt_int(args: dict[str, Any], key: str, *, default: int | None = None,
             minimum: int | None = None, maximum: int | None = None) -> int | None:
    if key not in args or args[key] is None:
        return default
    return _req_int(args, key, minimum=minimum, maximum=maximum)


def _req_str(args: dict[str, Any], key: str) -> str:
    value = args.get(key)
    if not isinstance(value, str) or not value.strip():
        _invalid(f"{key} 必须是非空字符串")
    return value.strip()


def _opt_str(args: dict[str, Any], key: str, default: str | None = None) -> str | None:
    if key not in args or args[key] is None:
        return default
    value = args[key]
    if not isinstance(value, str):
        _invalid(f"{key} 必须是字符串")
    return value


def _normalize(vec: list[float]) -> list[float]:
    norm = math.sqrt(sum(value * value for value in vec))
    if norm <= 0.0:
        return [0.0 for _ in vec]
    return [value / norm for value in vec]


def _cosine(left: list[float], right: list[float]) -> float:
    if len(left) != len(right):
        _invalid("向量维度不一致")
    return sum(a * b for a, b in zip(left, right))


class Fixture:
    """确定性合成手机数据与模型来源；每次构造得到相同初始状态。"""

    def __init__(self, seed: int = SEED) -> None:
        self.seed = int(seed)
        self.now = NOW
        self.closed = False
        self.call_count = 0
        self.error_count = 0
        self.last_error: dict[str, Any] | None = None
        self.history: list[dict[str, Any]] = []
        self._synthetic = Synthetic()
        self._objects: dict[str, dict[str, Any]] = {}
        self._private: dict[str, dict[str, Any]] = {}
        self._kinds: dict[str, str] = {}
        self._deleted: set[str] = set()
        self._revoked: set[str] = set()
        self._image_refs: list[str] = []
        self._order: list[str] = []
        self._video_refs: list[str] = []
        self._contact_refs: list[str] = []
        self._event_refs: list[str] = []
        self._notification_refs: list[str] = []
        self._event_attendees: dict[str, list[str]] = {}
        self._annotations: dict[str, dict[str, Any]] = {}
        self._vectors: dict[str, list[float]] = {}
        self._embedding_meta: dict[str, dict[str, Any]] = {}
        self._object_vectors: dict[str, list[float]] = {}
        self._token_vectors: dict[str, list[float]] = {}
        self._build_data()

    # ------------------------------------------------------------- 初始数据
    def _add(self, kind: str, ref: str, version: str, private: dict[str, Any] | None = None,
             **fields: Any) -> dict[str, Any]:
        obj: dict[str, Any] = {"kind": kind, "ref": ref, "version": version}
        obj.update(fields)
        self._objects[ref] = obj
        self._kinds[ref] = kind
        self._private[ref] = private or {}
        self._order.append(ref)
        return obj

    def _build_data(self) -> None:
        images: list[tuple[str, str, list[tuple[str, float]], dict[str, Any]]] = [
            ("image:1", "猫在窗台上晒太阳",
             [("cat", 1.10), ("indoor", 0.10), ("sun", 0.06)],
             {"album": "相机", "width": 640, "height": 480, "mime_type": "image/jpeg"}),
            ("image:2", "猫趴在垫子上",
             [("cat", 1.00), ("indoor", 0.10), ("mat", 0.06)],
             {"album": "相机", "width": 640, "height": 480, "mime_type": "image/jpeg"}),
            ("image:3", "一只狗在草地上奔跑",
             [("dog", 1.00), ("grass", 0.30)],
             {"album": "旅行", "width": 800, "height": 600, "mime_type": "image/jpeg"}),
            ("image:4", "文档截图",
             [("document", 1.00), ("screenshot", 0.35)],
             {"album": "截图", "width": 1080, "height": 2400, "mime_type": "image/png"}),
            ("image:5", "海边日落",
             [("landscape", 1.00), ("sunset", 0.35), ("sea", 0.25)],
             {"album": "旅行", "width": 800, "height": 600, "mime_type": "image/jpeg"}),
        ]
        for ref, description, concepts, extra in images:
            self._add(
                "image", ref, "1",
                private={"concepts": concepts, "description": description},
                description=description,
                taken_at="2026-12-18T09:00:00+08:00",
                content_ref=f"content:{ref}",
                **extra,
            )
            self._image_refs.append(ref)

        self._add(
            "video", "video:1", "1",
            private={"concepts": [("cat", 1.05), ("indoor", 0.30), ("video", 0.20)],
                     "description": "猫在沙发上玩耍"},
            description="猫在沙发上玩耍",
            duration_ms=3000,
            has_audio=True,
            audio_track_count=1,
            width=1280,
            height=720,
            mime_type="video/mp4",
            taken_at="2026-12-18T10:00:00+08:00",
            content_ref="content:video:1",
        )
        self._video_refs.append("video:1")

        contacts = [
            ("contact:1", "张三", "a@example.org", "13800000001"),
            ("contact:2", "李四", "shared@example.org", "13800000002"),
            ("contact:3", "王五", "shared@example.org", "13800000003"),
        ]
        for ref, name, email, phone in contacts:
            self._add(
                "contact", ref, "1",
                display_name=name,
                name=name,
                email=email,
                emails=[{"address": email}],
                phone=phone,
                phones=[{"number": phone}],
                lookup=f"lookup:{ref}",
            )
            self._contact_refs.append(ref)

        self._add(
            "event", "event:1", "1",
            title="产品评审",
            organizer="a@example.org",
            begin="2026-12-19T10:00:00+08:00",
            end="2026-12-19T11:00:00+08:00",
            all_day=False,
            timezone="Asia/Shanghai",
            location="会议室 A",
            recurrence_id=None,
            calendar_ref="calendar:primary",
        )
        self._event_refs.append("event:1")
        self._event_attendees["event:1"] = ["a@example.org", "shared@example.org"]

        notifications = [
            ("notification:1", "相册提醒", "家里的猫又在窗台上晒太阳", "com.android.gallery", "相册",
             "2026-12-19T11:55:00+08:00"),
            ("notification:2", "会议提醒", "下午三点产品评审，请准时参加", "com.android.calendar", "日历",
             "2026-12-19T11:30:00+08:00"),
            ("notification:3", "系统清理", "", "com.android.systemui", "系统界面",
             "2026-12-19T11:00:00+08:00"),
        ]
        for ref, title, text, package, app, posted_at in notifications:
            self._add(
                "notification", ref, "1",
                title=title,
                text=text,
                package=package,
                app=app,
                posted_at=posted_at,
            )
            self._notification_refs.append(ref)

    # --------------------------------------------------------------- 公共入口
    def _record(self, name: str, action: str | None, ok: bool, code: str | None = None) -> None:
        entry: dict[str, Any] = {"at": self.now, "name": name, "action": action, "ok": ok}
        if code is not None:
            entry["code"] = code
        self.history.append(entry)

    def call(self, name: str, args: Any) -> tuple[dict[str, Any], dict[str, Any] | None]:
        self.call_count += 1
        action = args.get("action") if isinstance(args, dict) and isinstance(args.get("action"), str) else None
        try:
            if not isinstance(name, str):
                raise ToolError("UNKNOWN_TOOL", f"未知工具：{name}", effect="none")
            if name not in NEW_TOOLS:
                data, image = self._synthetic.call(name, args)
                self._record(name, action, True)
                return data, image
            if not isinstance(args, dict) or any(not isinstance(key, str) for key in args):
                _invalid("参数必须是 JSON 对象")
            if name == "search":
                data = self._search(args)
                self._record(name, None, True)
                return copy.deepcopy(data), None
            action = args.get("action")
            if name == "calendar_list" and action is None:
                # 保留旧 calendar_list(start_date=..., end_date=...) 的回落行为。
                data, image = self._synthetic.call(name, args)
                self._record(name, None, True)
                return data, image
            if not isinstance(action, str) or not action:
                _invalid("缺少字符串参数：action")
            data = self._dispatch(name, action, args)
            self._record(name, action, True)
            return copy.deepcopy(data), None
        except ToolError as exc:
            self.error_count += 1
            self.last_error = {"code": exc.code, "message": exc.message, "effect": exc.effect}
            self._record(str(name), action, False, exc.code)
            raise

    def close(self) -> None:
        if self.closed:
            return
        self.closed = True
        closer = getattr(self._synthetic, "close", None)
        if callable(closer):
            closer()

    def _dispatch(self, name: str, action: str, args: dict[str, Any]) -> dict[str, Any]:
        handlers = {
            "media": self._media,
            "video": self._video,
            "audio": self._audio,
            "contacts": self._contacts,
            "calendar_list": self._calendar_list,
            "notifications": self._notifications,
            "embedding": self._embedding,
            "vectors": self._vectors_handler,
            "vision": self._vision,
            "annotation": self._annotation,
            "resources": self._resources,
        }
        handler = handlers.get(name)
        if handler is None:
            _invalid(f"未知工具：{name}")
        return handler(action, args)

    # ----------------------------------------------------------- 资源与对象
    @staticmethod
    def _ref_of(value: Any, *, required: bool = True) -> str | None:
        if isinstance(value, str):
            ref = value.strip()
            if ref:
                return ref
        if isinstance(value, dict):
            ref = value.get("ref")
            if isinstance(ref, str) and ref.strip():
                return ref.strip()
        if required:
            _invalid("资源必须是包含 ref 的对象")
        return None

    def _raw_object(self, value: Any, *, kinds: tuple[str, ...] | None = None,
                    check_version: bool = True) -> dict[str, Any]:
        if not isinstance(value, (dict, str)):
            _invalid("资源必须是对象字典")
        ref = self._ref_of(value)
        assert ref is not None
        if isinstance(value, dict):
            supplied_kind = value.get("kind")
            if isinstance(supplied_kind, str) and supplied_kind:
                actual_kind = self._kinds.get(ref)
                if actual_kind is not None and supplied_kind != actual_kind:
                    _invalid(f"资源类型不一致：期望 {supplied_kind}，实际 {actual_kind}")
                if kinds is not None and supplied_kind not in kinds:
                    _invalid(f"不接受的资源类型：{supplied_kind}")
        if kinds is not None:
            actual_kind = self._kinds.get(ref)
            if actual_kind is not None and actual_kind not in kinds:
                _invalid(f"不接受的资源类型：{actual_kind}")
        obj = self._objects.get(ref)
        if obj is None or ref in self._deleted:
            _not_found(ref)
        if ref in self._revoked:
            raise ToolError("PERMISSION_DENIED", f"无权读取资源：{ref}", effect="none")
        if check_version and isinstance(value, dict):
            version = value.get("version")
            if isinstance(version, str) and version and version != obj["version"]:
                raise ToolError("VERSION_CONFLICT", f"资源版本已变化：{ref}", effect="none")
        return obj

    def _require_resource(self, args: dict[str, Any], key: str = "resource",
                          kinds: tuple[str, ...] | None = None) -> dict[str, Any]:
        if key not in args:
            _invalid(f"缺少必填参数：{key}")
        return self._raw_object(args[key], kinds=kinds)

    def _page(self, items: list[Any], args: dict[str, Any], *,
              default_limit: int = DEFAULT_LIMIT) -> dict[str, Any]:
        limit = _opt_int(args, "limit", default=default_limit, minimum=1)
        assert limit is not None
        cursor = args.get("cursor")
        offset = 0
        if cursor is not None:
            if isinstance(cursor, int) and not isinstance(cursor, bool) and cursor >= 0:
                offset = cursor
            elif isinstance(cursor, str) and cursor.isdigit():
                offset = int(cursor)
            else:
                _invalid("cursor 无效")
        if offset > len(items):
            offset = len(items)
        end = offset + limit
        page_items = items[offset:end]
        next_cursor = str(end) if end < len(items) else None
        return {"items": page_items, "next_cursor": next_cursor}

    # -------------------------------------------------------------- 媒体数据
    def _media(self, action: str, args: dict[str, Any]) -> dict[str, Any]:
        if action == "list":
            types = args.get("types", ["image"])
            if isinstance(types, str):
                types = [types]
            if not isinstance(types, list) or not types:
                _invalid("types 必须是 image / video 的非空列表")
            allowed = {"image", "video"}
            if any(not isinstance(item, str) or item not in allowed for item in types):
                _invalid("types 只能包含 image 或 video")
            selected: list[dict[str, Any]] = []
            if "image" in types:
                for ref in self._image_refs:
                    if ref not in self._deleted and ref not in self._revoked:
                        selected.append(copy.deepcopy(self._objects[ref]))
            if "video" in types:
                for ref in self._video_refs:
                    if ref not in self._deleted and ref not in self._revoked:
                        selected.append(copy.deepcopy(self._objects[ref]))
            return self._page(selected, args)
        if action in ("get", "read", "thumbnail"):
            obj = self._require_resource(args)
            if obj["kind"] not in ("image", "video"):
                _invalid("media 操作只接受图片或视频资源")
            result = copy.deepcopy(obj)
            if action == "thumbnail":
                result["thumbnail"] = True
                if isinstance(result.get("width"), int):
                    result["width"] = max(1, result["width"] // 2)
                if isinstance(result.get("height"), int):
                    result["height"] = max(1, result["height"] // 2)
                result["source_ref"] = obj["ref"]
            return result
        if action == "access":
            return {"value": True}
        if action == "albums":
            albums = [
                {"kind": "album", "ref": "album:1", "version": "1", "name": "相机"},
                {"kind": "album", "ref": "album:2", "version": "1", "name": "旅行"},
                {"kind": "album", "ref": "album:3", "version": "1", "name": "截图"},
            ]
            return self._page(albums, args)
        if action == "delete":
            obj = self._require_resource(args)
            self._deleted.add(obj["ref"])
            return obj
        if action == "revoke":
            obj = self._require_resource(args)
            self._revoked.add(obj["ref"])
            return obj
        _invalid(f"media 不支持动作：{action}")

    def _video(self, action: str, args: dict[str, Any]) -> dict[str, Any]:
        if action == "info":
            return copy.deepcopy(self._require_resource(args, kinds=("video",)))
        if action in ("frame", "frames"):
            if action == "frame":
                video = self._require_resource(args, kinds=("video",))
                position = _req_int(args, "position_ms", minimum=0)
                duration = int(video.get("duration_ms", 0))
                if position > duration:
                    _invalid("position_ms 超出视频时长")
                return self._make_frame(video, position)
            video = self._require_resource(args, kinds=("video",))
            positions = args.get("positions_ms")
            if positions is None:
                positions = [0, 1000]
            if not isinstance(positions, list) or any(
                isinstance(pos, bool) or not isinstance(pos, int) or pos < 0 for pos in positions
            ):
                _invalid("positions_ms 必须是非负整数列表")
            duration = int(video.get("duration_ms", 0))
            frames = []
            for position in positions:
                if position > duration:
                    _invalid("position_ms 超出视频时长")
                frames.append(self._make_frame(video, position))
            return self._page(frames, args)
        _invalid(f"video 不支持动作：{action}")

    def _make_frame(self, video: dict[str, Any], position: int) -> dict[str, Any]:
        ref = f"image:frame:{video['ref']}:{position}"
        if ref in self._objects:
            return copy.deepcopy(self._objects[ref])
        private = self._private.get(video["ref"], {})
        concepts = list(private.get("concepts", [("frame", 1.0)]))
        concepts.append((f"frame:{position}", 0.06))
        description = str(private.get("description", video.get("description") or "视频帧"))
        frame = {
            "kind": "image",
            "ref": ref,
            "version": "1",
            "source_ref": video["ref"],
            "timestamp_ms": position,
            "width": int(video.get("width", 0)),
            "height": int(video.get("height", 0)),
            "mime_type": "image/jpeg",
            "description": description,
            "content_ref": f"content:{ref}",
        }
        self._objects[ref] = frame
        self._kinds[ref] = "image"
        self._private[ref] = {"concepts": concepts, "description": description}
        self._order.append(ref)
        return copy.deepcopy(frame)

    def _audio(self, action: str, args: dict[str, Any]) -> dict[str, Any]:
        if action == "extract":
            source = self._require_resource(args)
            if source["kind"] == "video":
                if not source.get("has_audio", False):
                    raise ToolError("NO_AUDIO", f"视频没有可提取的音轨：{source['ref']}", effect="none")
                source_ref = source["ref"]
                duration = int(source.get("duration_ms", 3000))
            elif source["kind"] == "audio":
                source_ref = str(source.get("source_ref") or source["ref"])
                duration = int(source.get("duration_ms", 0))
            else:
                _invalid("audio.extract 需要视频或音频资源")
            start_ms = _opt_int(args, "start_ms", default=0, minimum=0)
            end_ms = _opt_int(args, "end_ms", default=duration, minimum=1)
            assert start_ms is not None and end_ms is not None
            if end_ms <= start_ms or end_ms > duration:
                _invalid("音频区间 [start_ms, end_ms) 无效")
            track_value = args.get("track_id", args.get("track", "1"))
            if isinstance(track_value, bool) or not isinstance(track_value, (str, int)):
                _invalid("track_id 必须是字符串或整数")
            track_id = str(track_value)
            ref = f"audio:{source_ref}:{track_id}:{start_ms}-{end_ms}"
            if ref not in self._objects:
                audio = {
                    "kind": "audio",
                    "ref": ref,
                    "version": "1",
                    "source_ref": source_ref,
                    "track_id": track_id,
                    "track": track_id,
                    "start_ms": start_ms,
                    "end_ms": end_ms,
                    "duration_ms": end_ms - start_ms,
                    "mime_type": "audio/wav",
                    "has_audio": True,
                    "content_ref": f"content:{ref}",
                }
                self._objects[ref] = audio
                self._kinds[ref] = "audio"
                self._private[ref] = {
                    "concepts": [
                        ("audio", 0.45),
                        ("speech", 0.35),
                        (f"track:{track_id}", 1.10),
                        (f"source:{source_ref}", 0.55),
                        (f"range:{start_ms}:{end_ms}", 0.55),
                    ],
                    "description": "音频片段",
                }
                self._order.append(ref)
            return copy.deepcopy(self._objects[ref])
        if action == "tracks":
            source = self._require_resource(args)
            if source["kind"] != "video":
                _invalid("audio.tracks 需要视频资源")
            items = []
            if source.get("has_audio", False):
                items.append({"kind": "audio_track", "ref": f"track:{source['ref']}:1",
                              "version": "1", "track_id": "1", "channels": 2,
                              "sample_rate": 48000, "has_audio": True})
            return self._page(items, args)
        if action == "segments":
            source = self._require_resource(args)
            if source["kind"] not in ("video", "audio"):
                _invalid("audio.segments 需要视频或音频资源")
            return self._page([], args)
        _invalid(f"audio 不支持动作：{action}")

    # -------------------------------------------------------------- 个人数据
    def _contacts(self, action: str, args: dict[str, Any]) -> dict[str, Any]:
        if action in ("find_by_email", "find_by_phone"):
            key = "email" if action == "find_by_email" else "phone"
            needle = _req_str(args, key)
            matches = []
            for ref in self._contact_refs:
                if ref in self._deleted or ref in self._revoked:
                    continue
                obj = self._objects[ref]
                if action == "find_by_email":
                    value = str(obj.get("email", "")).strip().casefold()
                    matched = value == needle.casefold()
                else:
                    value = re.sub(r"[\s()\-]", "", str(obj.get("phone", "")))
                    target = re.sub(r"[\s()\-]", "", needle)
                    matched = value == target
                if matched:
                    matches.append(copy.deepcopy(obj))
            return self._page(matches, args)
        if action == "list":
            items = [copy.deepcopy(self._objects[ref]) for ref in self._contact_refs
                     if ref not in self._deleted and ref not in self._revoked]
            return self._page(items, args)
        if action == "get":
            return copy.deepcopy(self._require_resource(args, kinds=("contact",)))
        if action == "photo":
            contact = self._require_resource(args, kinds=("contact",))
            return {
                "kind": "image",
                "ref": f"image:contact:{contact['ref'].split(':', 1)[-1]}",
                "version": "1",
                "source_ref": contact["ref"],
                "width": 256,
                "height": 256,
                "mime_type": "image/png",
                "description": f"{contact.get('display_name', '')}的头像",
            }
        _invalid(f"contacts 不支持动作：{action}")

    def _calendar_list(self, action: str, args: dict[str, Any]) -> dict[str, Any]:
        if action == "events":
            start_text = _opt_str(args, "start_date")
            end_text = _opt_str(args, "end_date")
            try:
                start = date.fromisoformat(start_text) if start_text else None
                end = date.fromisoformat(end_text) if end_text else None
            except ValueError:
                _invalid("日期必须是 YYYY-MM-DD")
            if start is not None and end is not None and end <= start:
                _invalid("end_date 必须晚于 start_date")
            selected = []
            for ref in self._event_refs:
                if ref in self._deleted or ref in self._revoked:
                    continue
                obj = self._objects[ref]
                day = date.fromisoformat(str(obj.get("begin", ""))[:10])
                if start is not None and day < start:
                    continue
                if end is not None and day >= end:
                    continue
                selected.append(copy.deepcopy(obj))
            return self._page(selected, args)
        if action == "get":
            return copy.deepcopy(self._require_resource(args, kinds=("event",)))
        if action == "attendees":
            event = self._require_resource(args, kinds=("event",))
            emails = self._event_attendees.get(event["ref"], [])
            items = [{"email": email} for email in emails]
            return self._page(items, args)
        if action == "reminders":
            self._require_resource(args, kinds=("event",))
            return self._page([], args)
        _invalid(f"calendar_list 不支持动作：{action}")

    def _notifications(self, action: str, args: dict[str, Any]) -> dict[str, Any]:
        if action in ("list", "active"):
            items = [copy.deepcopy(self._objects[ref]) for ref in self._notification_refs
                     if ref not in self._deleted and ref not in self._revoked]
            return self._page(items, args)
        if action == "get":
            return copy.deepcopy(self._require_resource(args, kinds=("notification",)))
        if action == "delete":
            obj = self._require_resource(args, kinds=("notification",))
            self._deleted.add(obj["ref"])
            return copy.deepcopy(obj)
        if action == "prune":
            removed = []
            for ref in list(self._notification_refs):
                if ref in self._deleted:
                    removed.append(ref)
            return {"value": len(removed)}
        if action == "status":
            return {"value": {"enabled": True, "permission": "granted"}}
        if action == "stats":
            active = [ref for ref in self._notification_refs
                      if ref not in self._deleted and ref not in self._revoked]
            return {"total": len(active), "active": len(active)}
        _invalid(f"notifications 不支持动作：{action}")

    # ----------------------------------------------------------- 向量与模型
    def _token_vector(self, token: str) -> list[float]:
        cached = self._token_vectors.get(token)
        if cached is not None:
            return cached
        seed_bytes = f"{self.seed}:{token}".encode("utf-8")
        values: list[float] = []
        counter = 0
        while len(values) < DIMENSIONS:
            digest = hashlib.sha256(seed_bytes + counter.to_bytes(4, "big")).digest()
            for offset in range(0, 32, 4):
                raw = int.from_bytes(digest[offset:offset + 4], "big")
                values.append(raw / 0xFFFFFFFF * 2.0 - 1.0)
            counter += 1
        vector = _normalize(values[:DIMENSIONS])
        self._token_vectors[token] = vector
        return vector

    @staticmethod
    def _tokenize(text: str) -> list[tuple[str, float]]:
        lowered = text.casefold()
        tokens: list[tuple[str, float]] = []
        keyword_map = {
            "小猫": "cat", "猫咪": "cat", "猫": "cat", "cat": "cat",
            "小狗": "dog", "狗": "dog", "dog": "dog",
            "文档": "document", "截图": "screenshot", "document": "document",
            "screenshot": "screenshot", "日落": "sunset", "sunset": "sunset",
            "海边": "landscape", "sea": "landscape", "landscape": "landscape",
            "草地": "grass", "grass": "grass", "室内": "indoor", "indoor": "indoor",
            "音频": "audio", "audio": "audio",
        }
        for keyword, token in keyword_map.items():
            if keyword in lowered:
                tokens.append((token, 1.0))
        for word in re.findall(r"[a-z0-9_]+", lowered):
            if word in ("cat", "dog", "document", "screenshot", "sunset", "landscape",
                        "grass", "indoor", "audio", "sea"):
                continue
            tokens.append((f"word:{word}", 0.5))
        if not tokens:
            tokens.append((f"text:{text.strip()}", 1.0))
        return tokens

    def _vector_for_text(self, text: str) -> list[float]:
        total = [0.0] * DIMENSIONS
        for token, weight in self._tokenize(text):
            base = self._token_vector(token)
            for index, value in enumerate(base):
                total[index] += value * weight
        return _normalize(total)

    def _vector_for_ref(self, ref: str) -> list[float]:
        cached = self._object_vectors.get(ref)
        if cached is not None:
            return cached
        private = self._private.get(ref, {})
        concepts = list(private.get("concepts", []))
        if not concepts:
            concepts = [(f"ref:{ref}", 1.0)]
        total = [0.0] * DIMENSIONS
        for token, weight in concepts:
            base = self._token_vector(token)
            for index, value in enumerate(base):
                total[index] += value * weight
        noise = self._token_vector(f"unique:{ref}")
        for index, value in enumerate(noise):
            total[index] += value * 0.04
        vector = _normalize(total)
        self._object_vectors[ref] = vector
        return vector

    def _space(self, args: dict[str, Any]) -> str:
        value = args.get("space_id", DEFAULT_SPACE)
        if not isinstance(value, str) or not value.strip():
            _invalid("space_id 必须是非空字符串")
        return value.strip()

    def _make_embedding(self, modality: str, key: str, vector: list[float],
                        space_id: str) -> dict[str, Any]:
        ref = f"embedding:{space_id}:{modality}:{key}"
        self._vectors[ref] = _normalize(vector)
        meta = {"modality": modality, "space_id": space_id, "dimensions": DIMENSIONS}
        self._embedding_meta[ref] = meta
        obj = {
            "kind": "embedding",
            "ref": ref,
            "version": "1",
            "dimensions": DIMENSIONS,
            "space_id": space_id,
        }
        self._objects[ref] = obj
        self._kinds[ref] = "embedding"
        self._private.setdefault(ref, {})
        if modality == "text":
            self._private[ref]["text"] = key
        return copy.deepcopy(obj)

    def _embedding_for_text(self, text: str, space_id: str) -> dict[str, Any]:
        key = hashlib.sha256(text.encode("utf-8")).hexdigest()[:16]
        return self._make_embedding("text", key, self._vector_for_text(text), space_id)

    def _embedding_for_ref(self, obj: dict[str, Any], modality: str, space_id: str) -> dict[str, Any]:
        return self._make_embedding(modality, obj["ref"], self._vector_for_ref(obj["ref"]), space_id)

    def _embedding_vector(self, value: Any) -> tuple[list[float], dict[str, Any]]:
        if not isinstance(value, dict):
            _invalid("需要 embedding 对象")
        ref = self._ref_of(value)
        assert ref is not None
        if ref not in self._vectors:
            if value.get("kind") == "embedding" and value.get("ref") in self._vectors:
                pass
            else:
                _not_found(ref, "embedding")
        vector = self._vectors[ref]
        meta = self._embedding_meta.get(ref, {
            "modality": "unknown",
            "space_id": str(value.get("space_id", DEFAULT_SPACE)),
            "dimensions": len(vector),
        })
        if "dimensions" in value and value["dimensions"] != len(vector):
            _invalid("embedding 维度不一致")
        return vector, meta

    def _embedding(self, action: str, args: dict[str, Any]) -> dict[str, Any]:
        space_id = self._space(args)
        if action == "text":
            text = args.get("text")
            if not isinstance(text, str):
                _invalid("embedding.text 需要字符串 text")
            return self._embedding_for_text(text, space_id)
        if action == "image":
            resource = self._require_resource(args)
            if resource["kind"] != "image":
                _invalid("embedding.image 需要图片资源")
            return self._embedding_for_ref(resource, "image", space_id)
        if action == "audio":
            resource = self._require_resource(args)
            if resource["kind"] != "audio":
                _invalid("embedding.audio 需要音频资源")
            return self._embedding_for_ref(resource, "audio", space_id)
        if action == "info":
            if "resource" in args:
                emb = self._require_resource(args)
                if emb["kind"] != "embedding":
                    _invalid("embedding.info 需要 embedding 资源")
                return copy.deepcopy(emb)
            return {"dimensions": DIMENSIONS, "space_id": space_id}
        if action == "similarity":
            if "left" not in args or "right" not in args:
                _invalid("embedding.similarity 需要 left 和 right")
            left_vec, left_meta = self._embedding_vector(args["left"])
            right_vec, right_meta = self._embedding_vector(args["right"])
            if left_meta.get("space_id") != right_meta.get("space_id"):
                _invalid("embedding 空间不一致，不能比较")
            if len(left_vec) != len(right_vec):
                _invalid("embedding 维度不一致，不能比较")
            return {"value": round(_cosine(left_vec, right_vec), 6)}
        if action == "batch":
            inputs = args.get("inputs")
            if not isinstance(inputs, list):
                _invalid("embedding.batch 需要列表 inputs")
            items: list[dict[str, Any]] = []
            for item in inputs:
                if isinstance(item, str):
                    items.append(self._embedding_for_text(item, space_id))
                elif isinstance(item, dict):
                    if "text" in item and isinstance(item["text"], str):
                        items.append(self._embedding_for_text(item["text"], space_id))
                    elif "resource" in item:
                        resource = self._raw_object(item["resource"])
                        if resource["kind"] == "image":
                            items.append(self._embedding_for_ref(resource, "image", space_id))
                        elif resource["kind"] == "audio":
                            items.append(self._embedding_for_ref(resource, "audio", space_id))
                        else:
                            _invalid("embedding.batch 不支持该资源类型")
                    elif item.get("kind") in ("image", "audio"):
                        resource = self._raw_object(item)
                        modality = "image" if resource["kind"] == "image" else "audio"
                        items.append(self._embedding_for_ref(resource, modality, space_id))
                    elif isinstance(item.get("text"), str):
                        items.append(self._embedding_for_text(item["text"], space_id))
                    else:
                        _invalid("embedding.batch 输入项无效")
                else:
                    _invalid("embedding.batch 输入项必须是文本或对象")
            return self._page(items, args)
        _invalid(f"embedding 不支持动作：{action}")

    def _vector_operand(self, value: Any) -> tuple[list[float], dict[str, Any]]:
        if value is None:
            vector = self._vector_for_text("猫")
            return vector, {"space_id": DEFAULT_SPACE, "dimensions": DIMENSIONS, "modality": "text"}
        if isinstance(value, str):
            vector = self._vector_for_text(value)
            return vector, {"space_id": DEFAULT_SPACE, "dimensions": DIMENSIONS, "modality": "text"}
        if isinstance(value, dict):
            kind = value.get("kind")
            if kind == "embedding":
                return self._embedding_vector(value)
            ref = self._ref_of(value)
            assert ref is not None
            if ref in self._vectors:
                return self._embedding_vector(value)
            obj = self._raw_object(value)
            if obj["kind"] == "image":
                emb = self._embedding_for_ref(obj, "image", DEFAULT_SPACE)
                return self._embedding_vector(emb)
            if obj["kind"] == "audio":
                emb = self._embedding_for_ref(obj, "audio", DEFAULT_SPACE)
                return self._embedding_vector(emb)
            _invalid("vectors 需要 embedding 或媒体资源")
        _invalid("vectors 需要 embedding 或媒体资源")

    def _vectors_handler(self, action: str, args: dict[str, Any]) -> dict[str, Any]:
        if action == "search":
            if "vector" not in args:
                vector, meta = self._vector_operand(None)
            else:
                vector, meta = self._vector_operand(args["vector"])
            if meta.get("space_id") != DEFAULT_SPACE or len(vector) != DIMENSIONS:
                return self._page([], args)
            exclude = self._exclude_set(args)
            ranked: list[tuple[float, int, str]] = []
            for index, ref in enumerate(self._image_refs):
                if ref in self._deleted or ref in self._revoked or ref in exclude:
                    continue
                score = _cosine(vector, self._vector_for_ref(ref))
                if score >= RESOURCE_THRESHOLD:
                    ranked.append((score, index, ref))
            ranked.sort(key=lambda item: (-item[0], item[1]))
            return self._page([self._search_item(ref, score, "vector") for score, _, ref in ranked], args)
        if action == "get":
            value = args.get("vector", args.get("resource"))
            if value is None:
                ref = args.get("ref")
                if not isinstance(ref, str):
                    _invalid("vectors.get 需要 vector、resource 或 ref")
                value = {"kind": "embedding", "ref": ref}
            if isinstance(value, dict) and value.get("kind") == "embedding":
                self._embedding_vector(value)
                return copy.deepcopy(value)
            if isinstance(value, dict) and value.get("ref") in self._objects:
                return copy.deepcopy(self._objects[value["ref"]])
            _not_found(str(value))
        if action == "count":
            space_id = args.get("space_id", DEFAULT_SPACE)
            if space_id == DEFAULT_SPACE:
                count = sum(1 for ref in self._image_refs
                            if ref not in self._deleted and ref not in self._revoked)
            else:
                count = 0
            return {"value": count}
        if action == "stats":
            space_id = args.get("space_id", DEFAULT_SPACE)
            return {"space_id": space_id, "dimensions": DIMENSIONS,
                    "count": len(self._image_refs) if space_id == DEFAULT_SPACE else 0}
        _invalid(f"vectors 不支持动作：{action}")

    # --------------------------------------------------------------- 搜索
    def _exclude_set(self, args: dict[str, Any]) -> set[str]:
        raw = args.get("exclude_ids", [])
        if raw is None:
            return set()
        if isinstance(raw, (str, dict)):
            raw = [raw]
        if not isinstance(raw, list):
            _invalid("exclude_ids 必须是引用列表")
        result: set[str] = set()
        for item in raw:
            ref = self._ref_of(item, required=False)
            if ref is None:
                _invalid("exclude_ids 包含无效引用")
            result.add(ref)
        return result

    def _matching_aliases(self, query: str) -> list[str]:
        needle = query.strip().casefold()
        if not needle:
            return []
        matches: list[str] = []
        for ref, state in self._annotations.items():
            if ref in self._deleted or ref in self._revoked:
                continue
            aliases = state.get("aliases", [])
            if not isinstance(aliases, list):
                continue
            for alias in aliases:
                text = str(alias).strip().casefold()
                if text and (needle == text or text in needle):
                    if ref not in matches:
                        matches.append(ref)
                    break
        return matches

    def _search_item(self, ref: str, score: float, modality: str) -> dict[str, Any]:
        item = copy.deepcopy(self._objects[ref])
        item["score"] = round(float(score), 6)
        item["match_modality"] = modality
        return item

    def _ranked_text_search(self, text: str, exclude: set[str]) -> list[tuple[float, int, str, str]]:
        alias_refs = self._matching_aliases(text)
        if alias_refs:
            ranked: list[tuple[float, int, str, str]] = []
            for ref in alias_refs:
                if ref in exclude or ref in self._deleted or ref in self._revoked:
                    continue
                try:
                    index = self._image_refs.index(ref)
                except ValueError:
                    index = len(self._image_refs)
                ranked.append((1.0, index, ref, "annotation"))
            ranked.sort(key=lambda item: (-item[0], item[1]))
            return ranked
        query_vector = self._vector_for_text(text)
        ranked = []
        for index, ref in enumerate(self._image_refs):
            if ref in exclude or ref in self._deleted or ref in self._revoked:
                continue
            score = _cosine(query_vector, self._vector_for_ref(ref))
            if score >= TEXT_THRESHOLD:
                ranked.append((score, index, ref, "text"))
        ranked.sort(key=lambda item: (-item[0], item[1]))
        return ranked

    def _search(self, args: dict[str, Any]) -> dict[str, Any]:
        query = args.get("query")
        if query is None:
            query = "猫"
        exclude = self._exclude_set(args)
        if isinstance(query, str):
            ranked = self._ranked_text_search(query, exclude)
            items = [self._search_item(ref, score, modality)
                     for score, _, ref, modality in ranked]
            return self._page(items, args)
        if isinstance(query, dict):
            kind = query.get("kind")
            if kind == "embedding":
                vector, meta = self._embedding_vector(query)
                if meta.get("space_id") != DEFAULT_SPACE:
                    return self._page([], args)
            elif kind in ("image", "audio", "video"):
                vector, meta = self._vector_operand(query)
                if query.get("ref") and query["ref"] not in self._vectors:
                    vector = self._vector_for_ref(query["ref"])
                    meta = {"space_id": DEFAULT_SPACE}
            else:
                obj = self._raw_object(query)
                if obj["kind"] != "image":
                    _invalid("search 只接受文本、图片或 embedding 引用")
                vector = self._vector_for_ref(obj["ref"])
                meta = {"space_id": DEFAULT_SPACE}
            ranked: list[tuple[float, int, str, str]] = []
            for index, ref in enumerate(self._image_refs):
                if ref in exclude or ref in self._deleted or ref in self._revoked:
                    continue
                score = _cosine(vector, self._vector_for_ref(ref))
                if score >= RESOURCE_THRESHOLD:
                    ranked.append((score, index, ref, "image"))
            ranked.sort(key=lambda item: (-item[0], item[1]))
            items = [self._search_item(ref, score, modality)
                     for score, _, ref, modality in ranked]
            return self._page(items, args)
        _invalid("search 的 query 必须是文本或资源对象")

    # ----------------------------------------------------------- 标注与资源
    def _annotation_state(self, ref: str) -> dict[str, Any]:
        state = self._annotations.get(ref)
        if state is None:
            state = {
                "revision": 0,
                "aliases": [],
                "changes": {},
                "updated_at": NOW,
            }
            self._annotations[ref] = state
        return state

    def _annotation_view(self, ref: str) -> dict[str, Any]:
        state = self._annotation_state(ref)
        return {
            "kind": "annotation",
            "ref": f"annotation:{ref}",
            "version": str(state["revision"]),
            "revision": state["revision"],
            "resource_ref": ref,
            "aliases": list(state["aliases"]),
            "changes": copy.deepcopy(state["changes"]),
            "updated_at": state["updated_at"],
        }

    @staticmethod
    def _extract_aliases(changes: Any) -> list[str]:
        aliases: list[str] = []

        def add(value: Any) -> None:
            if isinstance(value, str) and value.strip():
                if value.strip() not in aliases:
                    aliases.append(value.strip())
            elif isinstance(value, list):
                for item in value:
                    add(item)
            elif isinstance(value, dict):
                for key in ("aliases", "alias", "tags", "keywords", "terms", "add", "add_aliases"):
                    if key in value:
                        add(value[key])

        alias_keys = (
            "aliases", "alias", "tags", "keywords", "terms", "add", "add_aliases",
            "label", "labels", "annotation", "annotations", "name", "value",
        )
        if isinstance(changes, dict):
            for key in alias_keys:
                if key in changes:
                    add(changes[key])
            for nested_key in ("set", "patch", "changes"):
                if nested_key in changes and isinstance(changes[nested_key], dict):
                    add(changes[nested_key])
        elif isinstance(changes, list) and all(isinstance(item, str) for item in changes):
            add(changes)
        elif isinstance(changes, str):
            add(changes)
        return aliases

    def _annotation_target(self, args: dict[str, Any], changes: Any) -> tuple[str, Any]:
        if "resource" in args:
            obj = self._raw_object(args["resource"])
            return obj["ref"], changes
        if isinstance(changes, dict):
            if "resource" in changes:
                obj = self._raw_object(changes["resource"])
                patch = {key: value for key, value in changes.items() if key != "resource"}
                return obj["ref"], patch
            if isinstance(changes.get("ref"), str):
                obj = self._raw_object({"ref": changes["ref"]})
                patch = {key: value for key, value in changes.items() if key != "ref"}
                return obj["ref"], patch
            for key in changes:
                if isinstance(key, str) and key in self._kinds and isinstance(changes[key], dict):
                    obj = self._raw_object({"ref": key})
                    return obj["ref"], changes[key]
        if isinstance(changes, list):
            for entry in changes:
                if isinstance(entry, dict) and ("resource" in entry or "ref" in entry):
                    return self._annotation_target({}, entry)
        _invalid("annotation 更新需要 resource 指定目标资源")

    def _annotation(self, action: str, args: dict[str, Any]) -> dict[str, Any]:
        if action == "get":
            obj = self._require_resource(args)
            return self._annotation_view(obj["ref"])
        if action == "update":
            if "changes" not in args:
                _invalid("annotation.update 需要 changes")
            target, patch = self._annotation_target(args, args["changes"])
            self._raw_object({"ref": target})
            state = self._annotation_state(target)
            expected = _req_int(args, "expected_revision", default=0, minimum=0)
            if expected != state["revision"]:
                raise ToolError(
                    "VERSION_CONFLICT",
                    f"标注版本冲突：期望 {expected}，当前 {state['revision']}",
                    effect="none",
                )
            extracted = self._extract_aliases(patch)
            for alias in extracted:
                if alias not in state["aliases"]:
                    state["aliases"].append(alias)
            merge = state["changes"]
            if isinstance(patch, dict):
                merge.update(copy.deepcopy(patch))
            else:
                merge["value"] = copy.deepcopy(patch)
            state["revision"] += 1
            state["updated_at"] = NOW
            return self._annotation_view(target)
        if action == "reset":
            if "resource" in args:
                obj = self._raw_object(args["resource"])
                target = obj["ref"]
                state = self._annotation_state(target)
                state.update(revision=0, aliases=[], changes={}, updated_at=NOW)
                return self._annotation_view(target)
            for ref in list(self._annotations):
                self._annotations[ref] = {
                    "revision": 0, "aliases": [], "changes": {}, "updated_at": NOW,
                }
            return {"value": True}
        if action == "delete":
            obj = self._require_resource(args)
            ref = obj["ref"]
            if ref in self._annotations:
                state = self._annotation_state(ref)
                state.update(revision=0, aliases=[], changes={}, updated_at=NOW)
            return {"value": True}
        _invalid(f"annotation 不支持动作：{action}")

    def _vision(self, action: str, args: dict[str, Any]) -> dict[str, Any]:
        obj = self._require_resource(args)
        if obj["kind"] not in ("image", "video"):
            _invalid("vision 需要图片或视频帧资源")
        description = str(self._private.get(obj["ref"], {}).get("description")
                          or obj.get("description") or "")
        if not description:
            description = "无法识别的画面"
        if action == "describe":
            return {"description": description}
        if action == "analyze":
            return {"description": description, "labels": self._labels_for(obj["ref"])}
        if action == "extract_text":
            return {"text": "", "blocks": []}
        if action == "recognize_meme":
            return {"description": description, "matched": False, "labels": self._labels_for(obj["ref"])}
        _invalid(f"vision 不支持动作：{action}")

    def _labels_for(self, ref: str) -> list[str]:
        concepts = self._private.get(ref, {}).get("concepts", [])
        return [str(token) for token, _ in concepts if ":" not in str(token)]

    def _resources(self, action: str, args: dict[str, Any]) -> dict[str, Any]:
        if action == "resolve":
            return copy.deepcopy(self._require_resource(args))
        if action == "validate":
            obj = self._require_resource(args)
            return {"valid": bool(obj), "status": "VALID", "exists": True}
        if action == "exists":
            ref = self._ref_of(args.get("resource"))
            assert ref is not None
            return {"value": ref in self._objects and ref not in self._deleted}
        if action == "can_read":
            ref = self._ref_of(args.get("resource"))
            assert ref is not None
            return {"value": ref in self._objects and ref not in self._deleted and ref not in self._revoked}
        if action in ("resolve_batch", "validate_batch"):
            key = "resources" if action == "resolve_batch" else "resources"
            values = args.get(key, args.get("inputs"))
            if not isinstance(values, list):
                _invalid("batch 需要列表参数 resources")
            items: list[dict[str, Any]] = []
            for value in values:
                try:
                    obj = self._raw_object(value)
                    if action == "resolve_batch":
                        items.append({"ok": True, "resource": copy.deepcopy(obj)})
                    else:
                        items.append({"ok": True, "valid": True})
                except ToolError as exc:
                    items.append({
                        "ok": False,
                        "error": {
                            "code": exc.code,
                            "message": exc.message,
                            "effect": exc.effect,
                        },
                    })
            return {"items": items}
        _invalid(f"resources 不支持动作：{action}")


# ---------------------------------------------------------------------- 自测
def self_test() -> None:
    fx = Fixture()
    try:
        # 分页与媒体数据
        refs: list[str] = []
        cursor = None
        pages = 0
        while True:
            args: dict[str, Any] = {"action": "list", "types": ["image"], "limit": 2}
            if cursor is not None:
                args["cursor"] = cursor
            page, image = fx.call("media", args)
            assert image is None
            pages += 1
            refs.extend(item["ref"] for item in page["items"])
            cursor = page["next_cursor"]
            if cursor is None:
                break
        assert pages == 3, pages
        assert refs == [f"image:{index}" for index in range(1, 6)], refs
        video_page, _ = fx.call("media", {"action": "list", "types": ["video"]})
        assert video_page["items"][0]["ref"] == "video:1"
        assert video_page["items"][0]["has_audio"] is True

        # 视频帧、音频与视觉
        frame, _ = fx.call("video", {
            "action": "frame",
            "resource": {"kind": "video", "ref": "video:1", "version": "1"},
            "position_ms": 1000,
        })
        assert frame["kind"] == "image" and frame["timestamp_ms"] == 1000
        described, _ = fx.call("vision", {"action": "describe", "resource": frame})
        assert described["description"].startswith("猫"), described
        audio, _ = fx.call("audio", {
            "action": "extract",
            "resource": {"kind": "video", "ref": "video:1", "version": "1"},
        })
        assert audio["kind"] == "audio"
        assert audio["source_ref"] == "video:1"
        assert audio["start_ms"] == 0 and audio["end_ms"] == 3000

        # 嵌入、相似度与向量检索
        image1, _ = fx.call("resources", {
            "action": "resolve",
            "resource": {"kind": "image", "ref": "image:1", "version": "1"},
        })
        image2, _ = fx.call("resources", {
            "action": "resolve",
            "resource": {"kind": "image", "ref": "image:2", "version": "1"},
        })
        emb1, _ = fx.call("embedding", {"action": "image", "resource": image1})
        emb2, _ = fx.call("embedding", {"action": "image", "resource": image2})
        assert emb1["kind"] == "embedding"
        assert emb1["dimensions"] == 768 and emb1["space_id"] == DEFAULT_SPACE
        same, _ = fx.call("embedding", {"action": "similarity", "left": emb1, "right": emb1})
        assert abs(same["value"] - 1.0) < 1e-9, same
        near, _ = fx.call("embedding", {"action": "similarity", "left": emb1, "right": emb2})
        image3, _ = fx.call("media", {
            "action": "get",
            "resource": {"kind": "image", "ref": "image:3", "version": "1"},
        })
        emb3, _ = fx.call("embedding", {"action": "image", "resource": image3})
        far, _ = fx.call("embedding", {"action": "similarity", "left": emb1, "right": emb3})
        assert near["value"] > 0.9 and near["value"] > far["value"], (near, far)

        result, _ = fx.call("vectors", {"action": "search", "vector": emb1})
        result_refs = [item["ref"] for item in result["items"]]
        assert result_refs[0] == "image:1" and result_refs[1] == "image:2", result_refs
        excluded, _ = fx.call("vectors", {
            "action": "search", "vector": emb1, "exclude_ids": [image1["ref"]],
        })
        assert excluded["items"][0]["ref"] == "image:2", excluded
        text_emb, _ = fx.call("embedding", {"action": "text", "text": "猫"})
        text_result, _ = fx.call("vectors", {"action": "search", "vector": text_emb})
        assert text_result["items"][0]["ref"] == "image:1", text_result
        wrong_space, _ = fx.call("embedding", {"action": "text", "text": "猫", "space_id": "other"})
        empty, _ = fx.call("vectors", {"action": "search", "vector": wrong_space})
        assert empty["items"] == [], empty
        try:
            fx.call("embedding", {"action": "similarity", "left": emb1, "right": wrong_space})
        except ToolError as exc:
            assert exc.code == "INVALID_ARGUMENT"
        else:
            raise AssertionError("跨空间相似度未失败")
        batch, _ = fx.call("embedding", {"action": "batch", "inputs": ["猫", image2]})
        assert len(batch["items"]) == 2 and batch["items"][1]["kind"] == "embedding"

        # 搜索与标注别名
        default_result, _ = fx.call("search", {})
        assert default_result["items"][0]["ref"] == "image:1", default_result
        text_search, _ = fx.call("search", {"query": "猫"})
        assert text_search["items"][0]["ref"] == "image:1", text_search
        assert text_search["items"][1]["ref"] == "image:2", text_search
        by_image, _ = fx.call("search", {"query": image1})
        assert by_image["items"][0]["ref"] == "image:1", by_image
        excluded_search, _ = fx.call("search", {"query": image1, "exclude_ids": [image1]})
        assert excluded_search["items"][0]["ref"] == "image:2", excluded_search
        no_alias, _ = fx.call("search", {"query": "测试别名"})
        assert no_alias["items"] == [], no_alias
        updated, _ = fx.call("annotation", {
            "action": "update", "resource": image2,
            "changes": {"aliases": ["测试别名"]}, "expected_revision": 0,
        })
        assert updated["revision"] == 1
        alias_result, _ = fx.call("search", {"query": "测试别名"})
        assert [item["ref"] for item in alias_result["items"]] == ["image:2"], alias_result
        try:
            fx.call("annotation", {
                "action": "update", "resource": image2,
                "changes": {"aliases": ["另一个"]}, "expected_revision": 0,
            })
        except ToolError as exc:
            assert exc.code == "VERSION_CONFLICT"
        else:
            raise AssertionError("旧标注版本未冲突")
        fx.call("annotation", {"action": "reset"})
        reset_result, _ = fx.call("search", {"query": "测试别名"})
        assert reset_result["items"] == [], reset_result

        # 资源失效与批处理
        deleted = {"kind": "image", "ref": "image:deleted", "version": "1"}
        try:
            fx.call("resources", {"action": "resolve", "resource": deleted})
        except ToolError as exc:
            assert exc.code == "NOT_FOUND", exc.code
        else:
            raise AssertionError("已删除资源未报错")
        batch_result, _ = fx.call("resources", {
            "action": "resolve_batch", "resources": [image1, deleted, image1],
        })
        assert batch_result["items"][0]["ok"] is True
        assert batch_result["items"][1]["ok"] is False
        assert batch_result["items"][1]["error"]["code"] == "NOT_FOUND"
        assert batch_result["items"][2]["ok"] is True
        assert len(batch_result["items"]) == 3

        # 联系人、日程、通知
        unique, _ = fx.call("contacts", {"action": "find_by_email", "email": "a@example.org"})
        assert len(unique["items"]) == 1 and unique["items"][0]["display_name"] == "张三"
        assert unique["items"][0]["phone"] == "13800000001"
        shared, _ = fx.call("contacts", {"action": "find_by_email", "email": "shared@example.org"})
        assert len(shared["items"]) == 2, shared
        by_phone, _ = fx.call("contacts", {"action": "find_by_phone", "phone": "13800000001"})
        assert len(by_phone["items"]) == 1 and by_phone["items"][0]["display_name"] == "张三"
        unknown, _ = fx.call("contacts", {"action": "find_by_email", "email": "none@example.org"})
        assert unknown["items"] == []
        events, _ = fx.call("calendar_list", {
            "action": "events", "start_date": "2026-12-19", "end_date": "2026-12-20",
        })
        assert events["items"][0]["ref"] == "event:1"
        assert events["items"][0]["organizer"] == "a@example.org"
        attendees, _ = fx.call("calendar_list", {
            "action": "attendees", "resource": events["items"][0],
        })
        assert [item["email"] for item in attendees["items"]] == [
            "a@example.org", "shared@example.org",
        ], attendees
        notices, _ = fx.call("notifications", {"action": "list"})
        assert "猫" in notices["items"][0]["text"], notices
        assert notices["items"][0]["kind"] == "notification"

        # 旧工具回落 Synthetic
        legacy, _ = fx.call("apps", {})
        assert legacy["apps"]
        assert fx.call_count > 0 and all(entry["name"] for entry in fx.history)
        fx.close()
        fx.close()
    finally:
        fx.close()

    # 确定性：两个实例同样输入得到同样结果
    first, second = Fixture(), Fixture()
    assert first.call("search", {"query": "猫"})[0] == second.call("search", {"query": "猫"})[0]
    first.close()
    second.close()
    print("fixture self-test ok")


if __name__ == "__main__":
    self_test()
