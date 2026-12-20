"""独立 MCP 生产分发层。"""

from __future__ import annotations

import base64
import binascii
import json
import math
import os
import re
import select
import signal
import sqlite3
import subprocess
import sys
import threading
import time
import uuid
from contextlib import contextmanager
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Generator
from urllib.parse import quote, urlsplit
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from . import media, personal, phone
from .common import ToolError
from .device import Device
from .media import Media

COMMAND_TIMEOUT = 660.0
MAX_REQUEST_BYTES = 64 * 1024
MAX_RESPONSE_BYTES = 8 * 1024 * 1024
MAX_ARGV_BYTES = 64 * 1024
_MIME_RE = re.compile(r"^image/[A-Za-z0-9.+-]+$")
_PACKAGE_RE = re.compile(r"^[A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)*$")
_STATUSES = ("scheduled", "fired", "cancelled")
_INVALID = "INVALID_ARGUMENT"


def _config_error(message: str) -> ToolError:
    return ToolError("INVALID_CONFIG", message, effect="none")


def _command() -> list[str] | None:
    raw = os.environ.get("HERMES_DEVICE_COMMAND")
    if raw is None or not raw.strip():
        return None
    try:
        argv = json.loads(raw)
    except (ValueError, RecursionError):
        raise _config_error("HERMES_DEVICE_COMMAND 必须是 JSON argv 数组") from None
    if not isinstance(argv, list) or not argv or len(argv) > 256:
        raise _config_error("HERMES_DEVICE_COMMAND 必须是非空 JSON argv 数组")
    total = 0
    for item in argv:
        if not isinstance(item, str) or not item or "\x00" in item:
            raise _config_error("HERMES_DEVICE_COMMAND 参数必须是非空字符串")
        total += len(item.encode("utf-8"))
    if total > MAX_ARGV_BYTES:
        raise _config_error("HERMES_DEVICE_COMMAND 过长")
    return argv


def _timeout() -> float:
    raw = os.environ.get("HERMES_DEVICE_TIMEOUT")
    if raw is None or not raw.strip():
        return COMMAND_TIMEOUT
    try:
        value = float(raw)
    except ValueError:
        raise _config_error("HERMES_DEVICE_TIMEOUT 必须是正数") from None
    if not math.isfinite(value) or value <= 0 or value > 3600:
        raise _config_error("HERMES_DEVICE_TIMEOUT 超出范围")
    return value


def _limit(name: str, default: int, maximum: int) -> int:
    raw = os.environ.get(name)
    if raw is None or not raw.strip():
        return default
    if not raw.isascii() or not raw.isdigit():
        raise _config_error(f"{name} 超出范围")
    try:
        value = int(raw)
    except ValueError:
        # Python 3.11+ 对超长数字串抛 ValueError（全局整数字符串位数限制）；
        # 就地拒绝，不放宽全局限制，也不让异常逃逸成 INTERNAL_ERROR。
        raise _config_error(f"{name} 超出范围") from None
    if not 0 < value <= maximum:
        raise _config_error(f"{name} 超出范围")
    return value


def _kill(process: subprocess.Popen[bytes]) -> None:
    if process.poll() is None:
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except (ProcessLookupError, PermissionError, OSError):
            try:
                process.kill()
            except OSError:
                pass
    try:
        process.wait(timeout=1.0)
    except (subprocess.TimeoutExpired, OSError):
        pass
    for stream in (process.stdin, process.stdout):
        if stream is not None:
            try:
                stream.close()
            except OSError:
                pass


def _bad_response() -> ToolError:
    return ToolError("INVALID_RESPONSE", "外部宿主返回结果无效", effect="possible")


def _image(value: Any) -> dict[str, Any]:
    if not isinstance(value, dict) or value.get("type") != "image":
        raise _bad_response()
    data = value.get("data")
    mime = value.get("mimeType", value.get("mime_type"))
    if not isinstance(data, str) or not data or not isinstance(mime, str) or not _MIME_RE.fullmatch(mime):
        raise _bad_response()
    try:
        decoded = base64.b64decode(data, validate=True)
    except (binascii.Error, ValueError):
        raise _bad_response() from None
    if not decoded:
        raise _bad_response()
    return {"type": "image", "data": data, "mimeType": mime}


def _parse_response(raw: bytes) -> tuple[dict[str, Any], dict[str, Any] | None]:
    try:
        text = raw.decode("utf-8").strip()
    except UnicodeDecodeError:
        raise _bad_response() from None
    if not text or "\n" in text or "\r" in text:
        raise _bad_response()

    def reject(_token: str) -> Any:
        raise ValueError("constant")

    def finite_float(token: str) -> float:
        value = float(token)
        if not math.isfinite(value):
            raise ValueError("non-finite number")
        return value

    try:
        parsed = json.loads(text, parse_constant=reject, parse_float=finite_float)
    except (ValueError, RecursionError):
        raise _bad_response() from None
    if not isinstance(parsed, dict) or not isinstance(parsed.get("success"), bool):
        raise _bad_response()
    if parsed["success"]:
        data = parsed.get("data")
        if not isinstance(data, dict):
            raise _bad_response()
        image = parsed.get("image")
        return data, _image(image) if image is not None else None
    error = parsed.get("error")
    if not isinstance(error, dict):
        raise _bad_response()
    code, message, effect = error.get("code"), error.get("message"), error.get("effect", "none")
    if not isinstance(code, str) or not code.strip() or len(code) > 128:
        raise _bad_response()
    if not isinstance(message, str) or not message.strip() or len(message) > 2000:
        raise _bad_response()
    if effect not in ("none", "possible", "applied"):
        raise _bad_response()
    details = error.get("details")
    raise ToolError(code.strip(), message.strip(), effect=effect, details=details if isinstance(details, dict) else None)


def _run_host(argv: list[str], name: str, args: dict[str, Any]) -> tuple[dict[str, Any], dict[str, Any] | None]:
    timeout = _timeout()
    max_request = _limit("HERMES_DEVICE_MAX_REQUEST", MAX_REQUEST_BYTES, 8 * 1024 * 1024)
    max_response = _limit("HERMES_DEVICE_MAX_RESPONSE", MAX_RESPONSE_BYTES, 64 * 1024 * 1024)
    try:
        request = (json.dumps({"name": name, "arguments": args}, ensure_ascii=False, separators=(",", ":"), allow_nan=False) + "\n").encode("utf-8")
    except (TypeError, ValueError, RecursionError, UnicodeEncodeError):
        raise ToolError(_INVALID, "参数无法序列化", effect="none") from None
    if len(request) > max_request:
        raise ToolError("REQUEST_TOO_LARGE", "外部宿主请求超过长度上限", effect="none")
    try:
        child_env = {
            key: value for key, value in os.environ.items()
            if not key.startswith("HERMES_MEDIA_") and "_PHONE_" not in key and key != "PHONE_BRIDGE_CONFIG"
        }
        process = subprocess.Popen(argv, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, env=child_env, shell=False, start_new_session=True, close_fds=True)
    except (OSError, ValueError):
        raise ToolError("UNAVAILABLE", "外部宿主命令无法启动", effect="none") from None

    def writer() -> None:
        stdin = process.stdin
        try:
            if stdin is not None:
                stdin.write(request)
        except (OSError, ValueError):
            pass
        finally:
            if stdin is not None:
                try:
                    stdin.close()
                except (OSError, ValueError):
                    pass

    threading.Thread(target=writer, daemon=True).start()
    assert process.stdout is not None
    fd = process.stdout.fileno()
    os.set_blocking(fd, False)
    output = bytearray()
    deadline = time.monotonic() + timeout
    returncode: int | None = None
    try:
        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise ToolError("TIMEOUT", "外部宿主命令超时", effect="possible")
            ready, _, _ = select.select([fd], [], [], min(remaining, 0.2))
            if not ready:
                continue
            try:
                chunk = os.read(fd, 65536)
            except BlockingIOError:
                continue
            if not chunk:
                break
            output.extend(chunk)
            if len(output) > max_response:
                raise ToolError("RESPONSE_TOO_LARGE", "外部宿主返回超过长度上限", effect="possible")
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise ToolError("TIMEOUT", "外部宿主命令超时", effect="possible")
        try:
            returncode = process.wait(timeout=remaining)
        except subprocess.TimeoutExpired:
            raise ToolError("TIMEOUT", "外部宿主命令超时", effect="possible") from None
    except ToolError:
        _kill(process)
        raise
    except Exception:
        _kill(process)
        raise ToolError("INVALID_RESPONSE", "外部宿主响应读取失败", effect="possible") from None
    finally:
        if process.poll() is None:
            _kill(process)
        for stream in (process.stdin, process.stdout):
            if stream is not None:
                try:
                    stream.close()
                except OSError:
                    pass
    if returncode != 0:
        raise ToolError("HOST_FAILED", "外部宿主命令执行失败", effect="possible")
    return _parse_response(bytes(output))


def _param_error(error: ToolError) -> ToolError:
    if error.code in ("invalid_arguments", "invalid_request"):
        return ToolError(_INVALID, error.message, effect="none", details=error.details if isinstance(error.details, dict) else None)
    return error


def _parse_time(text: str) -> datetime:
    normalized = text.strip()
    if normalized.endswith(("Z", "z")):
        normalized = normalized[:-1] + "+00:00"
    try:
        parsed = datetime.fromisoformat(normalized)
    except ValueError:
        raise ToolError("STORE_ERROR", "提醒时间损坏", effect="none") from None
    if parsed.tzinfo is None or parsed.utcoffset() is None:
        raise ToolError("STORE_ERROR", "提醒时间缺少时区", effect="none")
    return parsed


def _offset_label(parsed: datetime) -> str:
    total = int((parsed.utcoffset() or timedelta(0)).total_seconds())
    sign = "+" if total >= 0 else "-"
    total = abs(total)
    return f"{sign}{total // 3600:02d}:{(total % 3600) // 60:02d}"


def _zone(text: str) -> timezone | ZoneInfo:
    if text in ("UTC", "Etc/UTC"):
        return timezone.utc
    match = re.fullmatch(r"([+-])(\d{2}):(\d{2})", text)
    if match is not None:
        sign = 1 if match.group(1) == "+" else -1
        return timezone(sign * timedelta(hours=int(match.group(2)), minutes=int(match.group(3))))
    try:
        return ZoneInfo(text)
    except (ZoneInfoNotFoundError, ValueError):
        raise ToolError(_INVALID, "时区无效", effect="none") from None


def _store_path() -> Path:
    override = os.environ.get("HERMES_REMINDER_STORE")
    if override and override.strip():
        return Path(override).expanduser()
    state = os.environ.get("XDG_STATE_HOME") or str(Path.home() / ".local" / "state")
    return Path(state) / "hermes-mcp" / "reminders.sqlite3"


@contextmanager
def _db(immediate: bool = False) -> Generator[sqlite3.Connection, None, None]:
    path = _store_path()
    try:
        path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        conn = sqlite3.connect(path, timeout=30.0)
    except (OSError, sqlite3.Error):
        raise ToolError("STORE_ERROR", "提醒存储不可用", effect="none") from None
    conn.row_factory = sqlite3.Row
    conn.isolation_level = None
    try:
        conn.execute("CREATE TABLE IF NOT EXISTS reminders (id TEXT PRIMARY KEY, text TEXT NOT NULL, time TEXT NOT NULL, timezone TEXT NOT NULL, status TEXT NOT NULL)")
        conn.execute("BEGIN IMMEDIATE" if immediate else "BEGIN")
        yield conn
        conn.execute("COMMIT")
    except ToolError:
        try:
            conn.execute("ROLLBACK")
        except sqlite3.Error:
            pass
        raise
    except sqlite3.Error:
        try:
            conn.execute("ROLLBACK")
        except sqlite3.Error:
            pass
        raise ToolError("STORE_ERROR", "提醒存储操作失败", effect="none") from None
    finally:
        conn.close()


def _reminder_obj(value: Any) -> dict[str, Any]:
    if not isinstance(value, dict):
        raise _bad_response()
    result: dict[str, Any] = {}
    for key in ("id", "text", "time", "timezone"):
        item = value.get(key)
        if not isinstance(item, str) or not item:
            raise _bad_response()
        result[key] = item
    status = value.get("status")
    if status not in _STATUSES:
        raise _bad_response()
    result["status"] = status
    return result


def _receipt(action: str, data: dict[str, Any]) -> dict[str, Any]:
    if action == "list":
        reminders, truncated = data.get("reminders"), data.get("truncated")
        if not isinstance(reminders, list) or not isinstance(truncated, bool):
            raise _bad_response()
        return {"reminders": [_reminder_obj(item) for item in reminders], "truncated": truncated}
    return {"reminder": _reminder_obj(data.get("reminder"))}


def _valid_url(value: Any) -> bool:
    if not isinstance(value, str) or not value or len(value) > 8192 or any(ch.isspace() or ord(ch) < 32 for ch in value):
        return False
    try:
        parts = urlsplit(value)
    except ValueError:
        return False
    return parts.scheme in ("http", "https") and bool(parts.hostname) and parts.username is None and parts.password is None


def _notices_receipt(args: dict[str, Any], data: dict[str, Any]) -> dict[str, Any]:
    notices, count, truncated = data.get("notices"), data.get("count"), data.get("truncated")
    if not isinstance(notices, list) or not isinstance(truncated, bool) or isinstance(count, bool) or not isinstance(count, int) or count < 0:
        raise _bad_response()
    if len(notices) > args["limit"] or count < len(notices) or (not truncated and count != len(notices)):
        raise _bad_response()
    include = bool(args.get("include_content", False))
    projected: list[dict[str, Any]] = []
    for item in notices:
        if not isinstance(item, dict):
            raise _bad_response()
        package = item.get("package")
        if not isinstance(package, str) or not _PACKAGE_RE.fullmatch(package) or (args.get("package") is not None and package != args["package"]):
            raise _bad_response()
        for key in ("id", "app", "posted_at"):
            if not isinstance(item.get(key), str) or not item[key].strip():
                raise _bad_response()
        if not isinstance(item.get("ongoing"), bool):
            raise _bad_response()
        row: dict[str, Any] = {"id": item["id"], "app": item["app"], "package": package, "posted_at": item["posted_at"], "ongoing": item["ongoing"]}
        if include:
            for key in ("title", "text"):
                if key in item and item[key] is not None:
                    if not isinstance(item[key], str):
                        raise _bad_response()
                    row[key] = item[key]
        projected.append(row)
    return {"notices": projected, "count": count, "truncated": truncated}


def _lookup_receipt(args: dict[str, Any], data: dict[str, Any]) -> dict[str, Any]:
    status, conclusion, checked = data.get("status"), data.get("conclusion"), data.get("checked_at")
    if status not in ("verified", "partial", "unverified") or not isinstance(conclusion, str) or not conclusion.strip() or not isinstance(checked, str) or not checked.strip():
        raise _bad_response()
    evidence = data.get("evidence")
    if not isinstance(evidence, list):
        raise _bad_response()
    projected: list[dict[str, Any]] = []
    for item in evidence:
        if not isinstance(item, dict):
            raise _bad_response()
        for key in ("title", "quote", "fetched_at"):
            if not isinstance(item.get(key), str) or not item[key].strip():
                raise _bad_response()
        if not _valid_url(item.get("url")):
            raise _bad_response()
        projected.append({"title": item["title"], "url": item["url"], "quote": item["quote"], "fetched_at": item["fetched_at"]})
    if status == "verified" and not projected:
        raise ToolError("INVALID_RESPONSE", "verified 结论必须带引用证据", effect="possible")
    result: dict[str, Any] = {"status": status, "conclusion": conclusion, "evidence": projected, "checked_at": checked}
    if "applicable_date" in data:
        value = data["applicable_date"]
        if not isinstance(value, str) or re.fullmatch(r"\d{4}-\d{2}-\d{2}", value) is None:
            raise _bad_response()
        try:
            date.fromisoformat(value)
        except ValueError:
            raise _bad_response() from None
        if args.get("date") is not None and value != args["date"]:
            raise ToolError("INVALID_RESPONSE", "applicable_date 与请求日期不一致", effect="possible")
        result["applicable_date"] = value
    return result


def _photo_receipt(args: dict[str, Any], data: dict[str, Any], image: dict[str, Any] | None) -> tuple[dict[str, Any], dict[str, Any] | None]:
    if data.get("id") != args["id"]:
        raise ToolError("INVALID_RESPONSE", "photo_view 返回 id 与请求不一致", effect="possible")
    name, mime = data.get("name"), data.get("mime_type")
    if not isinstance(name, str) or not name.strip() or not isinstance(mime, str) or not _MIME_RE.fullmatch(mime):
        raise _bad_response()
    for key in ("width", "height"):
        value = data.get(key)
        if isinstance(value, bool) or not isinstance(value, int) or value <= 0:
            raise _bad_response()
    if image is None:
        raise ToolError("INVALID_RESPONSE", "photo_view 必须返回图片", effect="possible")
    return {"id": data["id"], "name": name, "width": data["width"], "height": data["height"], "mime_type": mime}, image


class Backend:
    def __init__(self) -> None:
        self._device: Device | None = None
        self._media = Media()

    def close(self) -> None:
        if self._device is not None:
            self._device.close()
            self._device = None

    def abort(self) -> None:
        """不等待设备调用锁，立即中断可能阻塞中的底层手机连接。"""
        if self._device is not None:
            self._device.abort()

    def call(self, name: str, args: Any) -> tuple[dict[str, Any], dict[str, Any] | None]:
        if not isinstance(args, dict):
            raise ToolError(_INVALID, "参数必须是对象", effect="none")
        if name in personal.TOOLS:
            normalized = personal.validate(name, args)
            argv = _command()
            if argv is not None:
                data, image = _run_host(argv, name, normalized)
                if name == "photo_view":
                    data, image = _photo_receipt(normalized, data, image)
                else:
                    if image is not None:
                        raise _bad_response()
                    if name == "reminder":
                        data = _receipt(normalized["action"], data)
                    elif name == "recent_notices":
                        data = _notices_receipt(normalized, data)
                    elif name == "public_lookup":
                        data = _lookup_receipt(normalized, data)
                return data, image
            return self._personal(name, normalized), None
        if name in phone.TOOLS:
            argv = _command()
            if argv is not None:
                try:
                    normalized = phone.validate(name, args)
                except ToolError as error:
                    raise _param_error(error) from None
                if name == "type":
                    try:
                        data, _image = _run_host(argv, name, normalized)
                    except ToolError as error:
                        raise self._type_error(error) from None
                    return self._type_host_receipt(data)
                return _run_host(argv, name, normalized)
            if name == "type":
                try:
                    normalized = phone.validate(name, args)
                except ToolError as error:
                    raise _param_error(error) from None
                try:
                    data, _image = self._device_call(name, args)
                except ToolError as error:
                    raise self._type_error(error) from None
                return self._type_device_receipt(data, normalized)
            return self._device_call(name, args)
        if name in media.TOOLS:
            try:
                return self._media.call(name, args)
            except ToolError as error:
                raise _param_error(error) from None
        raise ToolError("UNKNOWN_TOOL", f"未知工具：{name}", effect="none")

    @staticmethod
    def _type_error(error: ToolError) -> ToolError:
        """底层错误只保留安全的 code/effect，固定文案避免回显原文。"""
        return ToolError(error.code, "type 工具执行失败", effect=error.effect)

    @staticmethod
    def _bad_type_receipt() -> ToolError:
        return ToolError("INVALID_RESPONSE", "type 工具回执无效", effect="possible")

    @staticmethod
    def _type_host_receipt(data: Any) -> tuple[dict[str, Any], None]:
        """外部宿主必须给出严格的 V1 三字段并原样投影，不按请求参数补写。"""
        if not isinstance(data, dict) or set(data) != {"entered", "submitted", "length"}:
            raise Backend._bad_type_receipt()
        entered, submitted, length = data["entered"], data["submitted"], data["length"]
        if type(entered) is not bool or type(submitted) is not bool:
            raise Backend._bad_type_receipt()
        if isinstance(length, bool) or not isinstance(length, int) or length < 0:
            raise Backend._bad_type_receipt()
        if not entered and submitted:
            raise Backend._bad_type_receipt()
        return {"entered": entered, "submitted": submitted, "length": length}, None

    @staticmethod
    def _type_device_receipt(data: Any, normalized: dict[str, Any]) -> tuple[dict[str, Any], None]:
        """兼容桥只依据明确的普通原生成功回执投影；空/未知回执不伪报成功。"""
        if not isinstance(data, dict):
            raise Backend._bad_type_receipt()
        observation, text = data.get("observation"), data.get("text")
        if not isinstance(observation, str) or not observation:
            raise Backend._bad_type_receipt()
        if not isinstance(text, str) or not text.strip():
            raise Backend._bad_type_receipt()
        submitted = data.get("submitted", False)
        if type(submitted) is not bool:
            raise Backend._bad_type_receipt()
        return (
            {"entered": True, "submitted": submitted, "length": len(normalized["text"])},
            None,
        )

    def _device_call(self, name: str, args: dict[str, Any]) -> tuple[dict[str, Any], dict[str, Any] | None]:
        device = self._device
        if device is None:
            device = Device()
            self._device = device
        try:
            return device.call(name, args)
        except ToolError as error:
            raise _param_error(error) from None

    def _personal(self, name: str, args: dict[str, Any]) -> dict[str, Any]:
        if name == "notify_user":
            data, _image = self._device_call("notify", {"title": args.get("title") or "通知", "text": args["text"]})
            result: dict[str, Any] = {"posted": True}
            notification_id = data.get("notification_id")
            if isinstance(notification_id, str) and notification_id:
                result["notification_id"] = notification_id
            return result
        if name == "map_open":
            return self._map_open(args)
        if name == "reminder":
            return self._reminder(args)
        raise ToolError("UNAVAILABLE", f"{name} 需要配置 HERMES_DEVICE_COMMAND 授权宿主", effect="none")

    def _map_open(self, args: dict[str, Any]) -> dict[str, Any]:
        choice, mode = args.get("map", "system"), args.get("mode", "search")
        if choice in ("amap", "baidu"):
            if mode == "search":
                raise ToolError("UNAVAILABLE", "原生 Device 不支持指定地图的搜索模式", effect="none")
            payload: dict[str, Any] = {"kind": "navigate", "mode": mode, "map": choice}
            if "address" in args:
                payload["destination"] = args["address"]
            else:
                payload["lat"], payload["lng"] = args["lat"], args["lng"]
            self._device_call("intent", payload)
        elif mode == "search":
            url = "geo:0,0?q=" + quote(args["address"], safe="") if "address" in args else f"geo:{args['lat']},{args['lng']}?q={args['lat']},{args['lng']}"
            self._device_call("open", {"url": url})
        else:
            payload = {"kind": "navigate", "mode": mode}
            if "address" in args:
                payload["destination"] = args["address"]
            else:
                payload["lat"], payload["lng"] = args["lat"], args["lng"]
            self._device_call("intent", payload)
        return {"launched": True, "mode": mode}

    def _reminder(self, args: dict[str, Any]) -> dict[str, Any]:
        action = args["action"]
        with _db(immediate=action in ("create", "update", "cancel")) as conn:
            if action == "create":
                parsed = _parse_time(args["time"])
                record = {"id": "rem_" + uuid.uuid4().hex[:12], "text": args["text"], "time": args["time"].strip(), "timezone": args.get("timezone") or _offset_label(parsed), "status": "scheduled"}
                conn.execute("INSERT INTO reminders (id, text, time, timezone, status) VALUES (?, ?, ?, ?, ?)", (record["id"], record["text"], record["time"], record["timezone"], record["status"]))
                return {"reminder": record}
            if action == "list":
                rows = [dict(row) for row in conn.execute("SELECT id, text, time, timezone, status FROM reminders WHERE status = 'scheduled'")]
                start, end = (_parse_time(args[key]) if key in args else None for key in ("start", "end"))
                selected = [(when, row) for row in rows if (when := _parse_time(row["time"])) and (start is None or when >= start) and (end is None or when <= end)]
                selected.sort(key=lambda item: item[0])
                limit = args.get("limit", 50)
                return {"reminders": [_reminder_obj(row) for _when, row in selected[:limit]], "truncated": len(selected) > limit}
            row = conn.execute("SELECT id, text, time, timezone, status FROM reminders WHERE id = ?", (args["id"],)).fetchone()
            if row is None:
                raise ToolError("NOT_FOUND", f"没有这个提醒：{args['id']}", effect="none")
            current = _reminder_obj(dict(row))
            if current["status"] == "cancelled":
                raise ToolError("ALREADY_CANCELLED", "这条提醒已经取消", effect="none")
            if current["status"] == "fired":
                raise ToolError("ALREADY_FIRED", f"提醒已经触发，不能{action}", effect="none")
            if action == "cancel":
                conn.execute("UPDATE reminders SET status = 'cancelled' WHERE id = ?", (args["id"],))
                return {"reminder": {**current, "status": "cancelled"}}
            text = args.get("text", current["text"])
            time_text = args.get("time", current["time"])
            timezone_name = args.get("timezone", current["timezone"])
            if "time" in args and "timezone" not in args:
                timezone_name = _offset_label(_parse_time(time_text))
            elif "timezone" in args and "time" not in args:
                time_text = _parse_time(time_text).astimezone(_zone(timezone_name)).isoformat(timespec="seconds")
            conn.execute("UPDATE reminders SET text = ?, time = ?, timezone = ?, status = 'scheduled' WHERE id = ?", (text, time_text, timezone_name, args["id"]))
            return {"reminder": {"id": current["id"], "text": text, "time": time_text, "timezone": timezone_name, "status": "scheduled"}}

    def deliver_due_reminders(self, now: datetime | str | None = None) -> list[dict[str, Any]]:
        if now is None:
            current = datetime.now(timezone.utc)
        elif isinstance(now, str):
            try:
                current = _parse_time(now)
            except ToolError:
                raise ToolError(_INVALID, "now 必须是带时区时间", effect="none") from None
        elif isinstance(now, datetime) and now.tzinfo is not None:
            current = now
        else:
            raise ToolError(_INVALID, "now 必须是带时区时间", effect="none")
        with _db() as conn:
            rows = [dict(row) for row in conn.execute("SELECT id, text, time, timezone, status FROM reminders WHERE status = 'scheduled'")]
        candidates = [row["id"] for row in sorted(rows, key=lambda row: _parse_time(row["time"])) if _parse_time(row["time"]) <= current]
        argv = _command() if candidates else None
        delivered: list[dict[str, Any]] = []
        for reminder_id in candidates:
            with _db(immediate=True) as conn:
                row = conn.execute("SELECT id, text, time, timezone, status FROM reminders WHERE id = ?", (reminder_id,)).fetchone()
                if row is None or row["status"] != "scheduled" or _parse_time(row["time"]) > current:
                    continue
                record = dict(row)
                if argv is not None:
                    data, _image = _run_host(argv, "notify_user", {"title": "提醒", "text": record["text"]})
                    if data.get("posted") is not True:
                        raise ToolError("NOTIFY_FAILED", "外部宿主未确认通知", effect="possible")
                else:
                    self._device_call("notify", {"title": "提醒", "text": record["text"]})
                conn.execute("UPDATE reminders SET status = 'fired' WHERE id = ? AND status = 'scheduled'", (reminder_id,))
                delivered.append({**record, "status": "fired"})
        return delivered


def _main(argv: list[str]) -> int:
    if argv != ["--deliver-reminders"]:
        return 2
    try:
        print(json.dumps(Backend().deliver_due_reminders(), ensure_ascii=False))
    except ToolError as error:
        print(json.dumps({"error": error.code, "message": error.message}, ensure_ascii=False))
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(_main(sys.argv[1:]))
