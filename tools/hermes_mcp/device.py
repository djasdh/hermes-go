"""真实 Android 手机桥接适配器（Python 标准库）。

通过私有 bridge.json 连接已认证的原生 PhoneBridge（抽象 Unix socket 优先，
回环 TCP 兜底），使用 MCP 逐行 JSON-RPC 转发原生 tools/call。
原生审批、观测归属、过期检查和设备权限保持权威；不伪造成功，超时不重放。
"""

from __future__ import annotations

import atexit
import contextvars
import itertools
import json
import os
import re
import secrets
import select
import socket
import struct
import threading
import time
from contextlib import contextmanager
from typing import Any, Iterator

from . import phone
from .common import ToolError

_CONFIG_ENV = "HERMES_PHONE_BRIDGE_CONFIG"
_TIMEOUT_ENV = "HERMES_PHONE_TIMEOUT_MS"
_CONNECT_TIMEOUT_ENV = "HERMES_PHONE_CONNECT_TIMEOUT_MS"
_DEFAULT_CONFIG = "/opt/hermes-go/phone/bridge.json"
_DEFAULT_TIMEOUT_MS = 660_000
_DEFAULT_CONNECT_TIMEOUT_MS = 3_000
_MAX_LINE = 4 * 1024 * 1024
_MAX_CONFIG_BYTES = 64 * 1024

_PROCESS_SESSION_ID = f"hermes-{os.getpid()}-{secrets.token_hex(8)}"
_PROCESS_RUN_ID = f"run-{secrets.token_hex(12)}"
_CALL_IDS = itertools.count(1)
_USED_BRIDGE = False
# 进程内插件传递的可信调用身份；None 表示独立 stdio/Device 调用，沿用进程级身份。
_CALLER_CONTEXT: contextvars.ContextVar[tuple[str, str, str, str | None] | None] = contextvars.ContextVar(
    "hermes_phone_caller_context", default=None
)

_SECTION_TO_NATIVE = {
    "summary": "summary",
    "evidence": "evidence",
    "app_errors": "appErrors",
    "engine": "engine",
    "failure": "failure",
    "voice": "voice",
}
_SECTION_FROM_NATIVE = {value: key for key, value in _SECTION_TO_NATIVE.items()}
_SCREEN_TOOLS = frozenset(
    {"screen", "open", "intent", "tap", "tap_xy", "type", "scroll", "key", "collect", "run", "handoff"}
)
_OBSERVATION_RE = re.compile(
    r"屏幕\s+([sb][1-9][0-9]*)(?=\s*(?:·|\\n|\\r|\"|\n|\r|$))"
)
_APP_LINE_RE = re.compile(r"^(.*)\s+·\s+(\S+)$")


def _error(code: str, message: str, effect: str = "none", details: dict[str, Any] | None = None) -> ToolError:
    return ToolError(code, message, effect=effect, details=details)


def _env_ms(name: str, default: int) -> int:
    raw = os.environ.get(name)
    if not raw or not raw.strip():
        return default
    try:
        value = int(raw)
    except ValueError:
        return default
    return value if value > 0 else default


def _load_config(default_path: str | None = None) -> dict[str, Any]:
    path = os.environ.get(_CONFIG_ENV, "").strip()
    if not path:
        if default_path is None:
            context = _CALLER_CONTEXT.get()
            default_path = context[3] if context is not None else None
        path = default_path or _DEFAULT_CONFIG
    path = os.path.expanduser(path)
    try:
        with open(path, "rb") as handle:
            raw = handle.read(_MAX_CONFIG_BYTES + 1)
    except OSError as exc:
        raise _error(
            "DEVICE_UNAVAILABLE",
            f"找不到手机桥接配置：{path}（{exc.strerror or exc}）；"
            f"请确认手机桥接已启动并挂载私有配置，或用 {_CONFIG_ENV} 指定 bridge.json",
        ) from None
    if len(raw) > _MAX_CONFIG_BYTES:
        raise _error("DEVICE_UNAVAILABLE", "手机桥接配置过大")
    try:
        parsed = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError):
        raise _error("DEVICE_UNAVAILABLE", "手机桥接配置不是有效 JSON") from None
    if not isinstance(parsed, dict):
        raise _error("DEVICE_UNAVAILABLE", "手机桥接配置必须是对象")
    if "v" in parsed and parsed["v"] != 1:
        raise _error("DEVICE_UNAVAILABLE", "不支持的手机桥接配置版本")
    token = parsed.get("token")
    if not isinstance(token, str) or not token:
        raise _error("DEVICE_UNAVAILABLE", "手机桥接配置缺少 token")
    abstract = parsed.get("abstract")
    if abstract is not None and (not isinstance(abstract, str) or not abstract or "\x00" in abstract):
        raise _error("DEVICE_UNAVAILABLE", "手机桥接配置的 abstract socket 无效")
    port = parsed.get("tcpPort")
    if port is not None and (isinstance(port, bool) or not isinstance(port, int) or not 1 <= port <= 65535):
        raise _error("DEVICE_UNAVAILABLE", "手机桥接配置的 tcpPort 无效")
    if not abstract and port is None:
        raise _error("DEVICE_UNAVAILABLE", "手机桥接配置缺少可用端点")
    return {"abstract": abstract or None, "tcpPort": port, "token": token}


def _kernel_uid() -> int:
    """读取自身内核真实 UID；PRoot -0 下避免使用被虚拟化的 os.getuid()。"""
    if hasattr(socket, "socketpair") and hasattr(socket, "AF_UNIX") and hasattr(socket, "SO_PEERCRED"):
        left = right = None
        try:
            left, right = socket.socketpair(socket.AF_UNIX, socket.SOCK_STREAM)
            raw = left.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, struct.calcsize("3i"))
            return int(struct.unpack("3i", raw)[1])
        except OSError:
            pass
        finally:
            for item in (left, right):
                if item is not None:
                    item.close()
    return os.getuid()


def _check_peer(sock: socket.socket, kind: str) -> None:
    """校验 socket 对端身份，拒绝连接到其他 UID 或非本机回环端点。"""
    if kind == "abstract":
        if not hasattr(socket, "SO_PEERCRED"):
            raise OSError("当前平台不支持 Unix socket 对端凭据校验")
        raw = sock.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, struct.calcsize("3i"))
        _pid, uid, _gid = struct.unpack("3i", raw)
        expected = _kernel_uid()
        if uid != expected:
            raise OSError(f"Unix socket 对端 UID {uid} 与当前进程内核 UID {expected} 不一致")
        return
    peer = sock.getpeername()
    if peer[0] not in ("127.0.0.1", "::1"):
        raise OSError("TCP socket 对端不是本机回环地址")
    local = sock.getsockname()
    uid = _tcp_server_uid(int(peer[1]), int(local[1]))
    if uid is not None:
        expected = _kernel_uid()
        if uid != expected:
            raise OSError(f"TCP socket 对端 UID {uid} 与当前进程内核 UID {expected} 不一致")


def _tcp_server_uid(server_port: int, client_port: int) -> int | None:
    listening: int | None = None
    for path in ("/proc/net/tcp", "/proc/net/tcp6"):
        try:
            with open(path, "r", encoding="ascii") as handle:
                lines = handle.read().splitlines()
        except OSError:
            continue
        for line in lines[1:]:
            fields = line.split()
            if len(fields) < 8:
                continue
            try:
                local_port = int(fields[1].rsplit(":", 1)[1], 16)
                remote_port = int(fields[2].rsplit(":", 1)[1], 16)
                uid = int(fields[7])
            except (ValueError, IndexError):
                continue
            if local_port != server_port:
                continue
            if remote_port == client_port:
                return uid
            if remote_port == 0:
                listening = uid
    return listening


def _connect_raw(config: dict[str, Any], timeout_s: float) -> socket.socket:
    targets: list[tuple[str, Any]] = []
    if config.get("abstract"):
        targets.append(("abstract", config["abstract"]))
    if config.get("tcpPort"):
        targets.append(("tcp", int(config["tcpPort"])))
    hello = (
        json.dumps({"hermesPhone": 1, "token": config["token"]}, ensure_ascii=False, separators=(",", ":")) + "\n"
    ).encode("utf-8")
    errors: list[str] = []
    for kind, target in targets:
        sock: socket.socket | None = None
        try:
            if kind == "abstract":
                if not hasattr(socket, "AF_UNIX"):
                    raise OSError("当前平台不支持 Unix socket")
                sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
                sock.settimeout(timeout_s)
                sock.connect(b"\x00" + str(target).encode("utf-8"))
            else:
                sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                sock.settimeout(timeout_s)
                sock.connect(("127.0.0.1", int(target)))
            _check_peer(sock, kind)
            sock.sendall(hello)
            return sock
        except OSError as exc:
            errors.append(f"{kind}: {exc.strerror or exc}")
            if sock is not None:
                try:
                    sock.close()
                except OSError:
                    pass
    raise _error("DEVICE_UNAVAILABLE", "无法连接手机桥接：" + "；".join(errors))


@contextmanager
def caller_context(session_id: str, run_id: str, call_id: str, *, config_path: str | None = None) -> Iterator[None]:
    """为当前调用绑定可信身份及可选插件配置路径。"""
    token = _CALLER_CONTEXT.set((session_id, run_id, call_id, config_path))
    try:
        yield
    finally:
        _CALLER_CONTEXT.reset(token)


def _caller_meta() -> dict[str, Any]:
    context = _CALLER_CONTEXT.get()
    session_id, run_id, call_id = context[:3] if context else (
        _PROCESS_SESSION_ID, _PROCESS_RUN_ID, f"call-{next(_CALL_IDS)}"
    )
    return {
        "hermes-go/phone-caller": {
            "v": 1,
            "sessionId": session_id,
            "runId": run_id,
            "callId": call_id,
            "runLifecycle": 1,
        }
    }


def send_run_end(
    session_id: str,
    run_id: str,
    completion: str = "unknown",
    *,
    config_path: str | None = None,
    timeout_s: float = 0.5,
) -> bool:
    """尽力发送一次 hermes-go/phone-run-end，使用独立短连接且不抛出。"""
    sock: socket.socket | None = None
    try:
        sock = _connect_raw(_load_config(config_path), timeout_s)
        sock.settimeout(timeout_s)
        request = {
            "jsonrpc": "2.0",
            "id": next(_CALL_IDS),
            "method": "hermes-go/phone-run-end",
            "params": {"v": 1, "sessionId": session_id, "runId": run_id, "completion": completion},
        }
        sock.sendall((json.dumps(request, separators=(",", ":")) + "\n").encode("utf-8"))
        try:
            sock.recv(4096)
        except OSError:
            pass
        return True
    except Exception:
        return False
    finally:
        if sock is not None:
            try:
                sock.close()
            except OSError:
                pass


def _send_run_end_best_effort() -> None:
    if not _USED_BRIDGE:
        return
    send_run_end(_PROCESS_SESSION_ID, _PROCESS_RUN_ID, "unknown")


atexit.register(_send_run_end_best_effort)


def _extract_observation(text: str) -> str | None:
    matches = _OBSERVATION_RE.findall(text)
    return matches[-1] if matches else None


class Device:
    """真实手机设备适配器；无参构造，使用 ``Device().call(name, args)``。"""

    def __init__(self) -> None:
        self._lock = threading.RLock()
        self._sock: socket.socket | None = None
        self._buffer = bytearray()
        self._signature: tuple[Any, ...] | None = None
        self._next_id = 1
        self._closed = False
        self._last_observation: dict[str, str] = {}

    def close(self) -> None:
        with self._lock:
            self._close_locked()
            self._closed = True

    def abort(self) -> None:
        """不等待调用锁，关闭底层 socket 以尽快中断阻塞中的请求。"""
        sock = self._sock
        if sock is None:
            return
        try:
            sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            sock.close()
        except OSError:
            pass

    def __del__(self) -> None:
        try:
            self._close_locked()
        except Exception:
            pass

    def _close_locked(self) -> None:
        sock = self._sock
        self._sock = None
        self._buffer.clear()
        self._signature = None
        if sock is not None:
            try:
                sock.close()
            except OSError:
                pass

    def _socket_open(self) -> bool:
        sock = self._sock
        if sock is None or sock.fileno() < 0:
            return False
        try:
            readable, _, _ = select.select([sock], [], [], 0)
            if readable and not sock.recv(1, socket.MSG_PEEK):
                return False
        except (OSError, ValueError):
            return False
        return True

    def _ensure_connected(self) -> None:
        if self._closed:
            raise _error("DEVICE_UNAVAILABLE", "手机设备适配器已关闭")
        config = _load_config()
        signature = (config["abstract"], config["tcpPort"], config["token"])
        if self._sock is not None and (signature != self._signature or not self._socket_open()):
            self._close_locked()
        if self._sock is None:
            sock = _connect_raw(config, _env_ms(_CONNECT_TIMEOUT_ENV, _DEFAULT_CONNECT_TIMEOUT_MS) / 1000.0)
            self._sock = sock
            self._buffer.clear()
            self._signature = signature

    def _read_line(self, deadline: float) -> bytes | None:
        while True:
            index = self._buffer.find(b"\n")
            if index >= 0:
                if index > _MAX_LINE:
                    self._close_locked()
                    raise _error("BRIDGE_ERROR", "手机桥接响应超过长度上限")
                line = bytes(self._buffer[:index])
                del self._buffer[:index + 1]
                return line
            if len(self._buffer) > _MAX_LINE:
                self._close_locked()
                raise _error("BRIDGE_ERROR", "手机桥接响应超过长度上限")
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise socket.timeout("timeout")
            assert self._sock is not None
            self._sock.settimeout(remaining)
            chunk = self._sock.recv(65536)
            if not chunk:
                return None
            self._buffer.extend(chunk)

    def _request(
        self,
        native_name: str,
        native_args: dict[str, Any],
        *,
        tool_name: str,
        uncertain: bool,
        timeout_ms: int | None = None,
    ) -> dict[str, Any]:
        global _USED_BRIDGE
        effective = _env_ms(_TIMEOUT_ENV, _DEFAULT_TIMEOUT_MS)
        if timeout_ms is not None:
            effective = min(effective, max(1, int(timeout_ms)))
        self._ensure_connected()
        request_id = self._next_id
        self._next_id += 1
        payload = {
            "jsonrpc": "2.0",
            "id": request_id,
            "method": "tools/call",
            "params": {"name": native_name, "arguments": native_args, "_meta": _caller_meta()},
        }
        encoded = (json.dumps(payload, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")
        deadline = time.monotonic() + effective / 1000.0
        dispatched = False
        try:
            assert self._sock is not None
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise socket.timeout("timeout")
            self._sock.settimeout(remaining)
            if _CALLER_CONTEXT.get() is None:
                _USED_BRIDGE = True
            dispatched = True
            self._sock.sendall(encoded)
            while True:
                line = self._read_line(deadline)
                if line is None:
                    self._close_locked()
                    raise _error(
                        "BRIDGE_ERROR",
                        f"手机桥接在调用 {tool_name} 时关闭连接，结果未知；未自动重放。",
                        "possible" if uncertain else "none",
                        {"tool": tool_name},
                    )
                if not line.strip():
                    continue
                try:
                    message = json.loads(line.decode("utf-8"))
                except (UnicodeDecodeError, json.JSONDecodeError):
                    self._close_locked()
                    raise _error("BRIDGE_ERROR", "手机桥接返回了无效 JSON") from None
                if not isinstance(message, dict):
                    self._close_locked()
                    raise _error("BRIDGE_ERROR", "手机桥接返回了非对象响应")
                if "method" in message and "id" not in message:
                    continue
                if message.get("id") != request_id:
                    continue
                if "error" in message:
                    error = message["error"]
                    detail = error.get("message") if isinstance(error, dict) else error
                    raise _error("BRIDGE_ERROR", f"手机桥接返回协议错误：{detail or '未知错误'}")
                result = message.get("result")
                if not isinstance(result, dict):
                    raise _error("BRIDGE_ERROR", "手机桥接响应缺少 result 对象")
                return result
        except socket.timeout:
            self._close_locked()
            suffix = "已发出的动作可能已有部分效果，请先核对手机状态。" if uncertain else "只读请求可以重新查询。"
            raise _error(
                "TIMEOUT",
                f"手机桥接调用 {tool_name} 超时（{effective} ms），未自动重放；{suffix}",
                "possible" if uncertain and dispatched else "none",
                {"tool": tool_name, "timeout_ms": effective},
            ) from None
        except ToolError as exc:
            self._close_locked()
            if uncertain and dispatched and exc.effect == "none":
                raise ToolError(exc.code, exc.message, effect="possible", details=exc.details) from None
            raise
        except OSError as exc:
            self._close_locked()
            raise _error(
                "BRIDGE_ERROR",
                f"手机桥接连接出错：{exc}；未自动重放。",
                "possible" if uncertain and dispatched else "none",
                {"tool": tool_name},
            ) from None

    @staticmethod
    def _content(result: dict[str, Any]) -> tuple[str, dict[str, Any] | None, bool]:
        content = result.get("content")
        if not isinstance(content, list) or not content:
            raise _error("BRIDGE_ERROR", "手机桥接返回无效或空 content")
        texts: list[str] = []
        image: dict[str, Any] | None = None
        for block in content:
            if not isinstance(block, dict):
                raise _error("BRIDGE_ERROR", "手机桥接 content 块不是对象")
            block_type = block.get("type")
            if block_type == "text":
                value = block.get("text")
                if not isinstance(value, str):
                    raise _error("BRIDGE_ERROR", "手机桥接 text 块无效")
                texts.append(value)
            elif block_type == "image":
                data = block.get("data")
                mime = block.get("mimeType")
                if not isinstance(data, str) or not data or not isinstance(mime, str) or not mime:
                    raise _error("BRIDGE_ERROR", "手机桥接 image 块无效")
                if image is None:
                    image = {"type": "image", "data": data, "mimeType": mime}
            else:
                raise _error("BRIDGE_ERROR", "手机桥接 content 包含未知类型")
        text = "\n".join(texts)
        if not text.strip() and image is None:
            raise _error("BRIDGE_ERROR", "手机桥接返回空结果")
        return text, image, bool(result.get("isError"))

    @staticmethod
    def _native_error(text: str, tool_name: str, uncertain: bool) -> ToolError:
        parsed: dict[str, Any] | None = None
        stripped = text.strip()
        if stripped.startswith("{"):
            try:
                value = json.loads(stripped)
                if isinstance(value, dict):
                    parsed = value
            except json.JSONDecodeError:
                pass
        code = "NATIVE_ERROR"
        message = text or "原生手机工具失败"
        if parsed is not None:
            nested = parsed.get("error") if isinstance(parsed.get("error"), dict) else None
            source = nested if nested is not None else parsed
            raw_code = source.get("code") or source.get("errorCode")
            if isinstance(raw_code, str) and raw_code.strip():
                code = raw_code.strip().upper()
            parsed_message = source.get("message")
            if isinstance(parsed_message, str) and parsed_message.strip():
                message = parsed_message.strip()
        effect = "none"
        if uncertain:
            lowered = text.lower()
            if any(marker in lowered for marker in ("超时", "可能", "部分效果", "已开始", "未获完整回执", "不确定", "已提交", "已派发", "timeout")):
                effect = "possible"
            if parsed is not None and (
                parsed.get("started") is True
                or parsed.get("timedOut") is True
                or parsed.get("cancelled") is True
                or parsed.get("exitCode") not in (None, 0)
            ):
                effect = "possible"
        details: dict[str, Any] = {"tool": tool_name, "native_text": text}
        if parsed is not None:
            details["native"] = parsed
        return ToolError(code, message, effect=effect, details=details)

    @staticmethod
    def _parse_apps(raw: str, data: dict[str, Any], normalized: dict[str, Any]) -> None:
        items: list[dict[str, str]] = []
        for line in raw.splitlines()[1:]:
            stripped = line.strip()
            if not stripped or stripped.startswith("…"):
                continue
            match = _APP_LINE_RE.match(stripped)
            if match:
                name, package = match.group(1).strip(), match.group(2).strip()
                if name and package:
                    items.append({"name": name, "package": package})
        if not items and "应用" not in raw:
            return
        offset = int(normalized.get("offset", 0))
        limit = int(normalized.get("limit", 100))
        page = items[offset:offset + limit]
        data.update(
            {
                "apps": page,
                "total": len(items),
                "limit": limit,
                "offset": offset,
                "has_more": offset + len(page) < len(items),
            }
        )

    def _finish(
        self,
        tool_name: str,
        normalized: dict[str, Any],
        result: dict[str, Any],
        *,
        uncertain: bool,
    ) -> tuple[dict[str, Any], dict[str, Any] | None]:
        try:
            text, image, is_error = self._content(result)
        except ToolError as exc:
            self._close_locked()
            if uncertain and exc.effect == "none":
                raise ToolError(exc.code, exc.message, effect="possible", details=exc.details) from None
            raise
        if is_error:
            raise self._native_error(text, tool_name, uncertain)
        data: dict[str, Any] = {"text": text}
        if tool_name == "android_shell":
            try:
                parsed = json.loads(text)
            except (TypeError, json.JSONDecodeError):
                parsed = None
            if isinstance(parsed, dict):
                data = dict(parsed)
                data.setdefault("text", text)
        elif tool_name == "diagnostics":
            try:
                parsed = json.loads(text)
            except (TypeError, json.JSONDecodeError):
                parsed = None
            if isinstance(parsed, dict):
                data = dict(parsed)
                section = data.get("section")
                if isinstance(section, str) and section in _SECTION_FROM_NATIVE:
                    data["section"] = _SECTION_FROM_NATIVE[section]
                data.setdefault("text", text)
        elif tool_name == "mascot":
            try:
                parsed = json.loads(text)
            except (TypeError, json.JSONDecodeError):
                parsed = None
            if isinstance(parsed, dict):
                data = {"text": text, **parsed}
        elif tool_name == "run" and text.lstrip().startswith("{"):
            try:
                parsed = json.loads(text)
            except json.JSONDecodeError:
                parsed = None
            if isinstance(parsed, dict):
                data = {"text": text, **parsed}
        elif tool_name == "apps":
            self._parse_apps(text, data, normalized)
        elif tool_name == 'intent' and normalized.get('kind') == 'dial':
            # 保留系统回执；number 是此次调用的目标，并不表示电话已接通。
            data.update(kind='dial', number=normalized['number'])
        elif tool_name in phone.GROUP_TOOLS:
            data = self._group_receipt(tool_name, text, normalized, uncertain)
        if tool_name in _SCREEN_TOOLS:
            observation = _extract_observation(text)
            if observation is not None:
                data["observation"] = observation
                self._last_observation["background" if observation.startswith("b") else "main"] = observation
        return data, image

    @staticmethod
    def _group_receipt(
        tool_name: str,
        text: str,
        normalized: dict[str, Any],
        uncertain: bool,
    ) -> dict[str, Any]:
        """解析对象分组工具的 JSON 回执并原样透传 data。"""
        try:
            parsed = json.loads(text)
        except (TypeError, ValueError):
            if tool_name == "calendar_list" and "action" not in normalized:
                # 旧原生 calendar_list 仍可能返回普通文本，保留原回执形状。
                return {"text": text}
            raise _error(
                "BRIDGE_ERROR",
                f"手机桥接返回的 {tool_name} 回执不是有效 JSON",
                "possible" if uncertain else "none",
                {"tool": tool_name},
            ) from None
        if not isinstance(parsed, dict):
            raise _error(
                "BRIDGE_ERROR",
                f"手机桥接返回的 {tool_name} 回执不是对象",
                "possible" if uncertain else "none",
                {"tool": tool_name},
            )
        if "success" in parsed:
            if parsed.get("success") is True:
                data = parsed.get("data")
                if not isinstance(data, dict):
                    raise _error(
                        "BRIDGE_ERROR",
                        f"手机桥接返回的 {tool_name} 回执缺少 data 对象",
                        "possible" if uncertain else "none",
                        {"tool": tool_name},
                    )
                return data
            error = parsed.get("error")
            if isinstance(error, dict):
                code = error.get("code")
                message = error.get("message")
                effect = error.get("effect", "none")
                if (
                    isinstance(code, str) and code.strip()
                    and isinstance(message, str) and message.strip()
                    and effect in ("none", "possible", "applied")
                ):
                    if uncertain and effect == "none":
                        effect = "possible"
                    raise ToolError(
                        code.strip(),
                        message.strip(),
                        effect=effect,
                        details=error.get("details") if isinstance(error.get("details"), dict) else None,
                    )
            raise _error(
                "BRIDGE_ERROR",
                f"手机桥接返回的 {tool_name} 失败回执无效",
                "possible" if uncertain else "none",
                {"tool": tool_name},
            )
        # 原生直接返回数据对象时原样透传，不补写 text 或其他字段。
        return parsed

    def _do(
        self,
        tool_name: str,
        native_name: str,
        native_args: dict[str, Any],
        normalized: dict[str, Any],
        *,
        uncertain: bool,
        timeout_ms: int | None = None,
    ) -> tuple[dict[str, Any], dict[str, Any] | None]:
        result = self._request(
            native_name,
            native_args,
            tool_name=tool_name,
            uncertain=uncertain,
            timeout_ms=timeout_ms,
        )
        return self._finish(tool_name, normalized, result, uncertain=uncertain)

    def _screen_observation(self, display: str) -> str:
        existing = self._last_observation.get(display)
        if existing is not None:
            return existing
        data, _ = self._do(
            "screen",
            "screen",
            {"background": display == "background", "image": False, "detail": False},
            {"display": display, "mode": "tree", "detail": False},
            uncertain=False,
        )
        observation = data.get("observation")
        if not isinstance(observation, str) or not observation:
            raise _error("NO_OBSERVATION", f"未能从 {display} 屏幕读取到可用观测编号，请先 screen。")
        return observation

    def _execute(self, name: str, args: Any) -> tuple[dict[str, Any], dict[str, Any] | None]:
        normalized = phone.validate(name, args)
        if name in phone.GROUP_TOOLS:
            if name == "calendar_list" and "action" not in normalized:
                native_args = {
                    "start_date": normalized["start_date"],
                    "end_date": normalized["end_date"],
                }
                return self._do(name, name, native_args, normalized, uncertain=False)
            return self._do(
                name,
                name,
                dict(normalized),
                normalized,
                uncertain=phone.is_write_action(name, normalized),
            )
        if name == "apps":
            native_args = {"query": normalized["query"]} if "query" in normalized else {}
            return self._do("apps", "apps", native_args, normalized, uncertain=False)
        if name == "open":
            native_args: dict[str, Any] = {"background": normalized["display"] == "background"}
            native_args["app" if "app" in normalized else "url"] = normalized.get("app", normalized.get("url"))
            return self._do("open", "open", native_args, normalized, uncertain=True)
        if name == "intent":
            return self._do("intent", "intent", dict(normalized), normalized, uncertain=True)
        if name == "notify":
            return self._do("notify", "notify", {"title": normalized["title"], "text": normalized["text"]}, normalized, uncertain=True)
        if name == "clipboard":
            native_args = {"get": True} if normalized["action"] == "read" else {"set": normalized["text"]}
            return self._do("clipboard", "clipboard", native_args, normalized, uncertain=normalized["action"] == "write")
        if name == "screen":
            native_args = {
                "background": normalized["display"] == "background",
                "image": normalized["mode"] in ("image", "both"),
                "detail": normalized["detail"],
            }
            return self._do("screen", "screen", native_args, normalized, uncertain=False)
        if name == "tap":
            native_args = {"screen": normalized["observation"], "id": normalized["id"]}
            if normalized["long"]:
                native_args["long"] = True
            return self._do("tap", "tap", native_args, normalized, uncertain=True)
        if name == "tap_xy":
            native_args = {
                "observation": normalized["observation"],
                "x": normalized["x"],
                "y": normalized["y"],
                "action": normalized["action"],
            }
            if normalized["action"] == "swipe":
                native_args.update(
                    {"x2": normalized["x2"], "y2": normalized["y2"], "duration_ms": normalized["duration_ms"]}
                )
            return self._do("tap_xy", "tap_xy", native_args, normalized, uncertain=True)
        if name == "type":
            if "observation" in normalized:
                native_args = {
                    "screen": normalized["observation"],
                    "id": normalized["id"],
                    "text": normalized["text"],
                }
                if normalized["submit"]:
                    native_args["submit"] = True
                return self._do("type", "type", native_args, normalized, uncertain=True)
            step: dict[str, Any] = {"do": "type", "text": normalized["text"]}
            if normalized["submit"]:
                step["submit"] = True
            native_args = {"screen": normalized["display"], "steps": [step]}
            return self._do("run", "run", native_args, normalized, uncertain=True)
        if name == "scroll":
            if "observation" in normalized:
                native_args = {
                    "screen": normalized["observation"],
                    "direction": normalized["direction"],
                    "id": normalized["id"],
                }
            else:
                observation = self._screen_observation(normalized["display"])
                native_args = {"screen": observation, "direction": normalized["direction"]}
            return self._do("scroll", "scroll", native_args, normalized, uncertain=True)
        if name == "key":
            native_args = {"key": normalized["key"]}
            if normalized["display"] == "background":
                native_args["screen"] = "b0"
            return self._do("key", "key", native_args, normalized, uncertain=True)
        if name == "collect":
            native_args = {
                "screen": normalized["observation"],
                "list": normalized["list"],
                "max_pages": normalized["max_pages"],
            }
            if "until" in normalized:
                native_args["until"] = normalized["until"]
            return self._do("collect", "collect", native_args, normalized, uncertain=False)
        if name == "run":
            native_args = {
                "screen": normalized["display"],
                "steps": _convert_steps(normalized["steps"]),
            }
            return self._do(
                "run", "run", native_args, normalized, uncertain=True, timeout_ms=normalized.get("timeout_ms")
            )
        if name == "handoff":
            return self._do(
                "handoff",
                "handoff",
                {"reason": normalized["reason"]},
                normalized,
                uncertain=True,
                timeout_ms=normalized.get("timeout_ms"),
            )
        if name == "android_shell":
            timeout_ms = normalized["timeout_ms"]
            return self._do(
                "android_shell",
                "android_shell",
                {"command": normalized["command"], "timeout_ms": timeout_ms},
                normalized,
                uncertain=True,
                timeout_ms=timeout_ms + 5000,
            )
        if name == "mascot":
            timeout_ms = normalized["timeout_ms"] + 5_000 if normalized["action"] == "ask" else 15_000
            return self._do("mascot", "mascot", dict(normalized), normalized, uncertain=False, timeout_ms=timeout_ms)
        if name == "diagnostics":
            native_args = {
                "section": _SECTION_TO_NATIVE[normalized["section"]],
                "refresh": normalized["refresh"],
            }
            return self._do("diagnostics", "diagnostics", native_args, normalized, uncertain=False)
        raise _error("UNKNOWN_TOOL", f"未知的手机工具：{name}")

    def call(self, name: str, args: Any) -> tuple[dict[str, Any], dict[str, Any] | None]:
        with self._lock:
            if self._closed:
                raise _error("DEVICE_UNAVAILABLE", "手机设备适配器已关闭")
            return self._execute(name, args)


def _convert_selector(selector: dict[str, Any]) -> dict[str, Any]:
    if "observation" in selector:
        return {"screen": selector["observation"], "id": selector["id"]}
    result: dict[str, Any] = {}
    for source, target in (
        ("text", "text"),
        ("description", "desc"),
        ("view_id", "view_id"),
        ("role", "role"),
        ("index", "index"),
    ):
        if source in selector:
            result[target] = selector[source]
    if "in" in selector:
        result["in"] = _convert_selector(selector["in"])
    return result


def _convert_condition(condition: dict[str, Any]) -> dict[str, Any]:
    if "exists" in condition:
        return {"exists": _convert_selector(condition["exists"])}
    if "gone" in condition:
        return {"gone": _convert_selector(condition["gone"])}
    if "app" in condition:
        return {"app": condition["app"]}
    if "changed" in condition:
        return {"changed": True}
    if "text_equals" in condition:
        value = condition["text_equals"]
        return {"text_equals": {"on": _convert_selector(value["on"]), "text": value["text"]}}
    if "any" in condition:
        return {"any": [_convert_condition(item) for item in condition["any"]]}
    return {"all": [_convert_condition(item) for item in condition["all"]]}


def _convert_steps(steps: list[dict[str, Any]]) -> list[dict[str, Any]]:
    converted: list[dict[str, Any]] = []
    for step in steps:
        action = step["do"]
        result: dict[str, Any] = {"do": action}
        if action == "open":
            result["app" if "app" in step else "url"] = step.get("app", step.get("url"))
        elif action == "tap":
            result["on"] = _convert_selector(step["on"])
            if "long" in step:
                result["long"] = step["long"]
        elif action == "type":
            if "on" in step:
                result["on"] = _convert_selector(step["on"])
            result["text"] = step["text"]
            if "submit" in step:
                result["submit"] = step["submit"]
        elif action == "scroll":
            if "on" in step:
                result["on"] = _convert_selector(step["on"])
            result["dir"] = step["direction"]
        elif action == "key":
            result["key"] = step["key"]
        elif action == "wait":
            result["until"] = _convert_condition(step["until"])
        elif action == "collect":
            result["on"] = _convert_selector(step["on"])
            if "max_pages" in step:
                result["max_pages"] = step["max_pages"]
            if "until" in step:
                result["until"] = step["until"]
        if "expect" in step:
            result["expect"] = _convert_condition(step["expect"])
        if "optional" in step:
            result["optional"] = step["optional"]
        if "timeout_ms" in step:
            result["timeout_ms"] = step["timeout_ms"]
        converted.append(result)
    return converted


__all__ = ["Device", "caller_context", "send_run_end"]
