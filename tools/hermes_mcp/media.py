"""独立 MCP 视频任务只读查询与续查（火山 Ark / 阿里云百炼）。

只做供应商任务查询与可选下载；没有任何提交生成/取消路径，不会重新计费。
仅使用 Python 3.11+ 标准库，不依赖 DSH。
"""

from __future__ import annotations

import datetime as dt
import http.client
import ipaddress
import json
import math
import os
import re
import socket
import ssl
import stat
import time
import urllib.parse
import uuid
from dataclasses import dataclass, field
from typing import Any, Callable, Mapping, NoReturn

from .common import ToolError, validate_schema

# 工具定义与严格 JSON Schema -------------------------------------------------

_TASK_ID = r"^[A-Za-z0-9][A-Za-z0-9_-]{0,199}$"
_MODEL = r"^[A-Za-z0-9][A-Za-z0-9._:-]{0,159}$"
_PROPERTIES: dict[str, Any] = {
    "provider": {"type": "string", "enum": ["ark", "aliyun"]},
    "task_id": {"type": "string", "pattern": _TASK_ID, "minLength": 1, "maxLength": 200},
    "model": {"type": "string", "pattern": _MODEL, "minLength": 1, "maxLength": 160},
    "download": {"type": "boolean"},
}
TOOLS: dict[str, tuple[str, dict[str, Any]]] = {
    "get_media_result": (
        "查询已提交的视频生成任务状态，可选下载完成的结果视频。只读查询，不会重新提交"
        "生成或再次计费。provider 为 ark 或 aliyun；download 默认 false。",
        {
            "type": "object",
            "additionalProperties": False,
            "properties": _PROPERTIES,
            "required": ["provider", "task_id"],
        },
    ),
    "resume_media": (
        "轮询已提交的视频生成任务直到终态或超时，可选下载结果视频。只读查询，绝不重新"
        "提交生成或再次计费。timeout_ms 默认 120000，poll_interval_ms 默认 5000，"
        "download 默认 true；超时返回最近已知状态并置 timed_out=true。",
        {
            "type": "object",
            "additionalProperties": False,
            "properties": {
                **_PROPERTIES,
                "timeout_ms": {"type": "integer", "minimum": 1, "maximum": 1_800_000},
                "poll_interval_ms": {"type": "integer", "minimum": 1, "maximum": 300_000},
            },
            "required": ["provider", "task_id"],
        },
    ),
}


def validate(name: str, args: Any) -> dict[str, Any]:
    """按公共 Schema 校验并返回补齐默认值的规范化参数。"""
    entry = TOOLS.get(name)
    if entry is None:
        raise ToolError("UNKNOWN_TOOL", f"未知的媒体工具：{name}")
    validate_schema(args, entry[1])
    if not isinstance(args, dict):
        raise ToolError("INVALID_ARGUMENT", "参数无效：工具参数必须是对象。")
    result: dict[str, Any] = {"provider": args["provider"], "task_id": args["task_id"]}
    if "model" in args:
        result["model"] = args["model"]
    if name == "get_media_result":
        result["download"] = args.get("download", False)
    else:
        result.update(
            download=args.get("download", True),
            timeout_ms=args.get("timeout_ms", 120_000),
            poll_interval_ms=args.get("poll_interval_ms", 5_000),
        )
    return result


# 常量与宿主配置 -------------------------------------------------------------

_ENV_KEYS = {"ark": "HERMES_MEDIA_ARK_API_KEY", "aliyun": "HERMES_MEDIA_ALIYUN_API_KEY"}
_ENV_BASE = {"ark": "HERMES_MEDIA_ARK_BASE_URL", "aliyun": "HERMES_MEDIA_ALIYUN_BASE_URL"}
_DEFAULT_BASE = {
    "ark": "https://ark.cn-beijing.volces.com",
    "aliyun": "https://dashscope.aliyuncs.com",
}
_ARK_HOST = "ark.cn-beijing.volces.com"
_ALI_HOST_RE = re.compile(
    r"^(?:dashscope\.aliyuncs\.com|[a-z0-9-]+\.(?:cn-beijing|ap-southeast-1)\.maas\.aliyuncs\.com)$"
)
_ALLOWED_RE = re.compile(r"^(ark|aliyun):([A-Za-z0-9][A-Za-z0-9_-]{0,199})$")

_QUERY_TIMEOUT_MS = 30_000
_DOWNLOAD_TIMEOUT_MS = 120_000
_MAX_RESPONSE_BYTES = 1024 * 1024
_MAX_DOWNLOAD_BYTES = 300 * 1024 * 1024
_MAX_URL_LENGTH = 8192
_REDIRECTS = frozenset({301, 302, 303, 307, 308})

_ARK_STATUS = {
    "queued": "queued",
    "running": "running",
    "succeeded": "completed",
    "failed": "failed",
    "cancelled": "cancelled",
    "expired": "expired",
}
_ALI_STATUS = {
    "PENDING": "queued",
    "RUNNING": "running",
    "SUCCEEDED": "completed",
    "FAILED": "failed",
    "CANCELED": "cancelled",
    "UNKNOWN": "unknown",
}
_TERMINAL = frozenset({"completed", "failed", "cancelled", "expired", "unknown"})
_DOMAIN_RE = re.compile(
    r"^(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$"
)
_CODE_RE = re.compile(r"^[A-Za-z0-9_.:-]{1,128}$")
_DENIED_V4 = tuple(
    ipaddress.ip_network(n)
    for n in (
        "0.0.0.0/8",
        "100.64.0.0/10",
        "127.0.0.0/8",
        "169.254.0.0/16",
        "192.0.0.0/24",
        "198.18.0.0/15",
        "224.0.0.0/4",
        "240.0.0.0/4",
    )
)


def _fail(code: str, message: str, details: Any = None) -> NoReturn:
    raise ToolError(code, message, "none", details)


class _HostConfig:
    """惰性读取宿主环境；错误信息不回显配置值。"""

    def __init__(self, env: Mapping[str, str]):
        self._env = env
        self._allowed: set[tuple[str, str]] | None = None

    def _allowed_tasks(self) -> set[tuple[str, str]]:
        if self._allowed is not None:
            return self._allowed
        raw = self._env.get("HERMES_MEDIA_ALLOWED_TASKS")
        if not isinstance(raw, str) or not raw.strip():
            _fail("UNAVAILABLE", "未配置允许访问的任务列表（HERMES_MEDIA_ALLOWED_TASKS）。")
        allowed: set[tuple[str, str]] = set()
        for item in raw.split(","):
            match = _ALLOWED_RE.fullmatch(item.strip())
            if match is None:
                _fail(
                    "UNAVAILABLE", "HERMES_MEDIA_ALLOWED_TASKS 格式无效（应为 provider:task_id 逗号列表）。"
                )
            allowed.add((match.group(1), match.group(2)))
        self._allowed = allowed
        return allowed

    def assert_allowed(self, provider: str, task_id: str) -> None:
        if (provider, task_id) not in self._allowed_tasks():
            _fail("PERMISSION_DENIED", "该任务不在宿主允许访问的任务列表中。")

    def api_key(self, provider: str) -> str:
        env_name = _ENV_KEYS[provider]
        raw = self._env.get(env_name)
        if raw is None or raw == "":
            _fail("UNAVAILABLE", f"未配置供应商 API Key（{env_name}）。")
        if len(raw) > 8192 or any(ord(ch) < 0x20 or ord(ch) == 0x7F for ch in raw):
            _fail("UNAVAILABLE", f"宿主配置 {env_name} 无效。")
        return raw

    def base_url(self, provider: str) -> str:
        raw = self._env.get(_ENV_BASE[provider])
        candidate = _DEFAULT_BASE[provider] if raw in (None, "") else raw
        if len(candidate) > 2048:
            _fail("UNAVAILABLE", "供应商基础地址配置无效。")
        try:
            parts = urllib.parse.urlsplit(candidate)
            port = parts.port
        except ValueError:
            _fail("UNAVAILABLE", "供应商基础地址配置无效。")
        if (
            parts.scheme.lower() != "https"
            or parts.username is not None
            or parts.password is not None
            or "@" in parts.netloc
            or parts.query
            or parts.fragment
            or port not in (None, 443)
            or parts.path not in ("", "/")
        ):
            _fail("UNAVAILABLE", "供应商基础地址配置无效。")
        host = (parts.hostname or "").lower()
        ok = host == _ARK_HOST if provider == "ark" else _ALI_HOST_RE.fullmatch(host) is not None
        if not ok:
            _fail("UNAVAILABLE", "供应商基础地址主机不受支持。")
        return f"https://{host}"

    def download_dir(self) -> str:
        raw = self._env.get("HERMES_MEDIA_DOWNLOAD_DIR")
        if not isinstance(raw, str) or not raw or len(raw) > 4096 or "\x00" in raw or not os.path.isabs(raw):
            _fail("UNAVAILABLE", "未配置有效的媒体下载目录（HERMES_MEDIA_DOWNLOAD_DIR 必须为绝对路径）。")
        return raw

    def max_download_bytes(self) -> int:
        raw = self._env.get("HERMES_MEDIA_MAX_DOWNLOAD_BYTES")
        if raw is None or raw == "":
            return _MAX_DOWNLOAD_BYTES
        if not raw.isascii() or not raw.isdigit():
            _fail("UNAVAILABLE", "HERMES_MEDIA_MAX_DOWNLOAD_BYTES 无效。")
        try:
            value = int(raw)
        except ValueError:
            # 超长数字串会触发 Python 3.11+ 的全局位数限制，就地拒绝。
            _fail("UNAVAILABLE", "HERMES_MEDIA_MAX_DOWNLOAD_BYTES 无效。")
        if not 1 <= value <= _MAX_DOWNLOAD_BYTES:
            _fail("UNAVAILABLE", "HERMES_MEDIA_MAX_DOWNLOAD_BYTES 超出允许范围。")
        return value


# 安全与归一化辅助 -----------------------------------------------------------


def _is_public_ip(value: str) -> bool:
    try:
        ip = ipaddress.ip_address(value)
    except ValueError:
        return False
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
        ip = ip.ipv4_mapped
    if (
        ip.is_private
        or ip.is_loopback
        or ip.is_link_local
        or ip.is_multicast
        or ip.is_reserved
        or ip.is_unspecified
        or not ip.is_global
    ):
        return False
    if isinstance(ip, ipaddress.IPv4Address) and any(ip in n for n in _DENIED_V4):
        return False
    return True


def _validate_url(value: Any, secret: str | None = None) -> str:
    """仅允许公网 HTTPS、默认 443 端口，禁止凭据、片段和受保护地址。"""
    if not isinstance(value, str) or not value or len(value) > _MAX_URL_LENGTH:
        _fail("UNSAFE_URL", "视频地址不安全或格式无效，已拒绝。")
    if any(ord(ch) <= 0x20 or ord(ch) == 0x7F for ch in value):
        _fail("UNSAFE_URL", "视频地址不安全或格式无效，已拒绝。")
    if secret and secret in value:
        _fail("UNSAFE_URL", "视频地址包含敏感凭据，已拒绝。")
    try:
        parts = urllib.parse.urlsplit(value)
        port = parts.port
    except ValueError:
        _fail("UNSAFE_URL", "视频地址不安全或格式无效，已拒绝。")
    if (
        parts.scheme.lower() != "https"
        or parts.username is not None
        or parts.password is not None
        or "@" in parts.netloc
        or parts.fragment
        or "#" in value
        or port not in (None, 443)
    ):
        _fail("UNSAFE_URL", "视频地址不安全或格式无效，已拒绝。")
    host = (parts.hostname or "").strip().lower()
    if not host:
        _fail("UNSAFE_URL", "视频地址缺少主机名。")
    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        ip = None
    if ip is not None:
        if not _is_public_ip(str(ip)):
            _fail("UNSAFE_URL", "视频地址指向非公网地址，已拒绝。")
    elif (
        host == "localhost"
        or host.endswith((".localhost", ".local", ".internal", ".home.arpa"))
        or _DOMAIN_RE.fullmatch(host) is None
    ):
        _fail("UNSAFE_URL", "视频地址主机名不受支持。")
    return value


def _redact(text: str, secret: str) -> str:
    value = "".join(ch if 0x20 <= ord(ch) < 0x7F or ord(ch) >= 0xA0 else " " for ch in text)
    value = value.replace(secret, "[已隐藏]")
    value = re.sub(r"(?i)bearer\s+\S+", "Bearer [已隐藏]", value)
    value = re.sub(r"https?://\S+", "[链接已省略]", value)
    value = re.sub(r"\bsk-[A-Za-z0-9_-]{4,}\b", "[已隐藏]", value)
    value = re.sub(r"\s+", " ", value).strip()
    return value[:500] + "…" if len(value) > 500 else value


def _failure(error_obj: Any, secret: str) -> dict[str, str]:
    obj = error_obj if isinstance(error_obj, dict) else {}
    raw_code = obj.get("code")
    code = (
        raw_code
        if isinstance(raw_code, str) and _CODE_RE.fullmatch(raw_code) and secret not in raw_code
        else "provider_failed"
    )
    raw_message = obj.get("message")
    message = (
        _redact(raw_message, secret)
        if isinstance(raw_message, str) and raw_message.strip()
        else "供应商报告视频任务失败。"
    )
    return {"code": code, "message": message}


def _timestamp(value: Any, *, unix: bool) -> str | None:
    if unix:
        if (
            isinstance(value, (int, float))
            and not isinstance(value, bool)
            and math.isfinite(value)
            and 0 <= value <= 4_102_444_800
        ):
            try:
                return dt.datetime.fromtimestamp(float(value), tz=dt.timezone.utc).strftime(
                    "%Y-%m-%dT%H:%M:%SZ"
                )
            except (OverflowError, OSError, ValueError):
                return None
        return None
    if not isinstance(value, str):
        return None
    text = value.strip()
    if not text or len(text) > 64 or any(ord(ch) < 0x20 or ord(ch) == 0x7F for ch in text):
        return None
    return (
        text.replace(" ", "T", 1)
        if re.fullmatch(r"\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}(?:\.\d{1,9})?", text)
        else None
    )


def _duration_ms(value: Any) -> int | None:
    if (
        isinstance(value, (int, float))
        and not isinstance(value, bool)
        and math.isfinite(value)
        and 0 < value <= 86_400
    ):
        return int(round(float(value) * 1000))
    return None


def _check_video_header(head: bytes, total: int) -> None:
    """至少校验 ISO BMFF ftyp 头部，避免把错误页或任意字节当成视频。"""
    if len(head) < 16:
        _fail("PROVIDER_ERROR", "下载内容不是有效的视频文件。")
    size = int.from_bytes(head[:4], "big")
    if head[4:8] != b"ftyp" or not 16 <= size <= 4096 or size > total:
        _fail("PROVIDER_ERROR", "下载内容不是有效的视频文件。")
    if not all(0x20 <= byte <= 0x7E for byte in head[8:12]):
        _fail("PROVIDER_ERROR", "下载内容不是有效的视频文件。")


# HTTP 适配层：生产实现校验公网地址、固定 DNS、拒绝重定向、有界流式读取 -------


@dataclass(frozen=True)
class HttpResponse:
    status: int
    headers: dict[str, str] = field(default_factory=dict)
    body: bytes = b""


Sink = Callable[[bytes], None]
Transport = Callable[..., HttpResponse]


class _PinnedHTTPSConnection(http.client.HTTPSConnection):
    def __init__(self, host: str, port: int, *, pinned_ip: str, timeout: float, context: ssl.SSLContext):
        super().__init__(host, port, timeout=timeout, context=context)
        self._pinned_ip = pinned_ip
        self._tls_context = context

    def connect(self) -> None:
        raw = socket.create_connection((self._pinned_ip, self.port), self.timeout)
        try:
            self.sock = self._tls_context.wrap_socket(raw, server_hostname=self.host)
        except Exception:
            raw.close()
            raise


class _HttpsTransport:
    def __call__(
        self,
        method: str,
        url: str,
        *,
        headers: Mapping[str, str],
        body: bytes | None,
        timeout_ms: int,
        max_bytes: int,
        sink: Sink | None = None,
    ) -> HttpResponse:
        if method != "GET" or body is not None:
            _fail("INVALID_ARGUMENT", "仅允许只读 GET 查询与下载。")
        _validate_url(url)
        parts = urllib.parse.urlsplit(url)
        host = (parts.hostname or "").lower()
        port = parts.port or 443
        deadline = time.monotonic() + timeout_ms / 1000.0
        try:
            infos = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
        except OSError:
            _fail("NETWORK_ERROR", "无法解析供应商或下载地址。")
        pinned: str | None = None
        for family, _type, _proto, _canon, sockaddr in infos:
            address = sockaddr[0]
            if not isinstance(address, str) or not _is_public_ip(address):
                _fail("UNSAFE_URL", "目标地址解析到非公网 IP，已拒绝连接。")
            if pinned is None and family in (socket.AF_INET, socket.AF_INET6):
                pinned = address
        if pinned is None:
            _fail("UNSAFE_URL", "目标地址解析失败，已拒绝连接。")
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("请求超时")
        conn = _PinnedHTTPSConnection(
            host, port, pinned_ip=pinned, timeout=remaining, context=ssl.create_default_context()
        )
        try:
            target = (parts.path or "/") + (("?" + parts.query) if parts.query else "")
            conn.request("GET", target, headers=dict(headers))
            response = conn.getresponse()
            response_headers: dict[str, str] = {}
            for key, value in response.getheaders():
                lower = key.lower()
                if lower in response_headers:
                    if lower in ("content-length", "content-encoding", "content-type"):
                        _fail("PROVIDER_ERROR", "供应商响应头无效。")
                    continue
                response_headers[lower] = value
            encoding = response_headers.get("content-encoding")
            if encoding is not None and encoding.strip().lower() != "identity":
                _fail("PROVIDER_ERROR", "供应商返回了不支持的压缩响应。")
            declared = response_headers.get("content-length")
            declared_length: int | None = None
            if declared is not None:
                length_text = declared.strip()
                if not length_text.isascii() or not length_text.isdigit():
                    _fail("PROVIDER_ERROR", "供应商响应长度无效。")
                try:
                    declared_length = int(length_text)
                except ValueError:
                    _fail("PROVIDER_ERROR", "供应商响应长度无效。")
                if declared_length > max_bytes:
                    _fail("TOO_LARGE", "供应商响应超过大小上限。")
            if sink is not None and response.status != 200:
                return HttpResponse(response.status, response_headers, b"")
            chunks: list[bytes] = []
            total = 0
            while True:
                if time.monotonic() > deadline:
                    raise TimeoutError("请求超时")
                chunk = response.read(65536)
                if not chunk:
                    break
                total += len(chunk)
                if total > max_bytes:
                    _fail("TOO_LARGE", "供应商响应超过大小上限。")
                if sink is not None:
                    sink(chunk)
                else:
                    chunks.append(chunk)
            if declared_length is not None and total != declared_length:
                _fail("PROVIDER_ERROR", "供应商响应长度与声明不一致。")
            return HttpResponse(response.status, response_headers, b"".join(chunks))
        except ToolError:
            raise
        except TimeoutError:
            raise
        except (OSError, ssl.SSLError, http.client.HTTPException):
            _fail("NETWORK_ERROR", "无法连接供应商或下载地址。")
        finally:
            try:
                conn.close()
            except OSError:
                pass


# 媒体任务查询、下载与续查 ---------------------------------------------------


class Media:
    """独立媒体任务适配器；无参构造即使用宿主环境与生产 HTTPS 传输。"""

    def __init__(
        self,
        *,
        env: Mapping[str, str] | None = None,
        transport: Transport | None = None,
        clock: Callable[[], float] | None = None,
        sleep: Callable[[float], None] | None = None,
    ):
        self._config = _HostConfig(os.environ if env is None else env)
        self._transport: Transport = transport or _HttpsTransport()
        self._clock = clock or time.monotonic
        self._sleep = sleep or time.sleep

    def call(self, name: str, args: Any) -> tuple[dict[str, Any], None]:
        checked = validate(name, args)
        provider, task_id, model = checked["provider"], checked["task_id"], checked.get("model")
        download = bool(checked["download"])
        self._config.assert_allowed(provider, task_id)
        max_download_bytes: int | None = None
        if download:
            self._config.download_dir()
            max_download_bytes = self._config.max_download_bytes()
        if name == "get_media_result":
            return self._query_once(
                provider, task_id, model, download=download, max_download_bytes=max_download_bytes
            ), None
        return self._resume(
            provider,
            task_id,
            model,
            timeout_ms=int(checked["timeout_ms"]),
            poll_interval_ms=int(checked["poll_interval_ms"]),
            download=download,
            max_download_bytes=max_download_bytes,
        ), None

    def _query_once(
        self,
        provider: str,
        task_id: str,
        model: str | None,
        *,
        download: bool,
        max_download_bytes: int | None,
        request_timeout_ms: int | None = None,
    ) -> dict[str, Any]:
        api_key = self._config.api_key(provider)
        base = self._config.base_url(provider)
        timeout = _QUERY_TIMEOUT_MS if request_timeout_ms is None else request_timeout_ms
        timeout = max(1, min(timeout, _QUERY_TIMEOUT_MS))
        encoded = urllib.parse.quote(task_id, safe="")
        path = (
            f"/api/v3/contents/generations/tasks/{encoded}"
            if provider == "ark"
            else f"/api/v1/tasks/{encoded}"
        )
        response = self._request(
            "GET",
            base + path,
            headers={
                "Authorization": f"Bearer {api_key}",
                "Accept": "application/json",
                "Accept-Encoding": "identity",
            },
            body=None,
            timeout_ms=timeout,
            max_bytes=_MAX_RESPONSE_BYTES,
            sink=None,
        )
        if response.status in _REDIRECTS:
            _fail("UNSAFE_URL", "供应商接口返回重定向，已拒绝跟随。")
        if not 200 <= response.status < 300:
            _fail("PROVIDER_ERROR", "供应商任务查询失败。", {"http_status": response.status})
        if response.headers.get("content-encoding", "").strip().lower() not in ("", "identity"):
            _fail("PROVIDER_ERROR", "供应商返回了不支持的压缩响应。")
        if len(response.body) > _MAX_RESPONSE_BYTES:
            _fail("TOO_LARGE", "供应商响应超过大小上限。")
        try:
            payload = json.loads(
                response.body.decode("utf-8", "strict"),
                parse_constant=lambda _v: (_ for _ in ()).throw(ValueError()),
            )
        except (UnicodeDecodeError, ValueError, TypeError):
            _fail("PROVIDER_ERROR", "供应商返回了无法识别的结果。")
        if not isinstance(payload, dict):
            _fail("PROVIDER_ERROR", "供应商返回了无法识别的结果。")
        normalize = self._normalize_ark if provider == "ark" else self._normalize_ali
        return normalize(
            payload, task_id, model, api_key, download=download, max_download_bytes=max_download_bytes
        )

    def _result(
        self,
        provider: str,
        task_id: str,
        status: str,
        *,
        model: str | None,
        created_at: str | None,
        updated_at: str | None,
        failure: dict[str, str] | None,
        video_url: str | None,
        mime_type: str = "video/mp4",
        extension: str = "mp4",
        duration_ms: int | None = None,
        download: bool = False,
        max_download_bytes: int | None = None,
    ) -> dict[str, Any]:
        result: dict[str, Any] = {"provider": provider, "task_id": task_id}
        if model is not None:
            result["model"] = model
        result["status"] = status
        if created_at is not None:
            result["created_at"] = created_at
        if updated_at is not None:
            result["updated_at"] = updated_at
        if failure is not None:
            result["failure"] = failure
        if status == "completed" and video_url is not None:
            result["files"] = [
                self._build_file(
                    video_url,
                    provider=provider,
                    task_id=task_id,
                    mime_type=mime_type,
                    extension=extension,
                    duration_ms=duration_ms,
                    download=download,
                    max_download_bytes=max_download_bytes,
                )
            ]
        return result

    def _normalize_ark(
        self,
        payload: dict[str, Any],
        task_id: str,
        model: str | None,
        api_key: str,
        *,
        download: bool,
        max_download_bytes: int | None,
    ) -> dict[str, Any]:
        actual_id, raw_status = payload.get("id"), payload.get("status")
        if not isinstance(actual_id, str) or not isinstance(raw_status, str):
            _fail("PROVIDER_ERROR", "供应商返回了错误响应或无法识别的任务结果。")
        if actual_id != task_id:
            _fail("PROVIDER_ERROR", "供应商返回的任务标识与请求不一致。")
        status = _ARK_STATUS.get(raw_status)
        if status is None:
            _fail("PROVIDER_ERROR", "供应商返回了无法识别的任务状态。")
        output_model = model
        response_model = payload.get("model")
        if response_model is not None:
            if (
                not isinstance(response_model, str)
                or not response_model
                or len(response_model) > 160
                or any(ord(ch) < 0x20 or ord(ch) == 0x7F for ch in response_model)
                or api_key in response_model
            ):
                _fail("PROVIDER_ERROR", "供应商返回了无法识别的模型标识。")
            if model is not None and response_model != model:
                _fail("PERMISSION_DENIED", "任务使用的模型与 model 参数不一致。")
            output_model = response_model
        error_obj = payload.get("error")
        failure = _failure(error_obj, api_key) if status == "failed" else None
        if status == "completed" and error_obj:
            _fail("PROVIDER_ERROR", "供应商成功结果包含意外错误信息。")
        video_url: str | None = None
        mime_type, extension, duration_ms = "video/mp4", "mp4", None
        if status == "completed":
            content = payload.get("content")
            raw_url = content.get("video_url") if isinstance(content, dict) else None
            if not isinstance(raw_url, str) or not raw_url:
                _fail("PROVIDER_ERROR", "供应商成功结果缺少视频地址。")
            video_url = _validate_url(raw_url, api_key)
            if payload.get("output_format") == "mov":
                mime_type, extension = "video/quicktime", "mov"
            duration_ms = _duration_ms(payload.get("duration"))
        return self._result(
            "ark",
            task_id,
            status,
            model=output_model,
            created_at=_timestamp(payload.get("created_at"), unix=True),
            updated_at=_timestamp(payload.get("updated_at"), unix=True),
            failure=failure,
            video_url=video_url,
            mime_type=mime_type,
            extension=extension,
            duration_ms=duration_ms,
            download=download,
            max_download_bytes=max_download_bytes,
        )

    def _normalize_ali(
        self,
        payload: dict[str, Any],
        task_id: str,
        model: str | None,
        api_key: str,
        *,
        download: bool,
        max_download_bytes: int | None,
    ) -> dict[str, Any]:
        if payload.get("code"):
            _fail("PROVIDER_ERROR", "供应商返回了错误响应。")
        output = payload.get("output")
        if not isinstance(output, dict):
            _fail("PROVIDER_ERROR", "供应商返回了无法识别的任务结果。")
        actual_id, raw_status = output.get("task_id"), output.get("task_status")
        if not isinstance(actual_id, str) or not isinstance(raw_status, str):
            _fail("PROVIDER_ERROR", "供应商返回了无法识别的任务结果。")
        if actual_id != task_id:
            _fail("PROVIDER_ERROR", "供应商返回的任务标识与请求不一致。")
        status = _ALI_STATUS.get(raw_status)
        if status is None:
            _fail("PROVIDER_ERROR", "供应商返回了无法识别的任务状态。")
        failure = _failure(output, api_key) if status == "failed" else None
        video_url: str | None = None
        duration_ms: int | None = None
        if status == "completed":
            raw_url = output.get("video_url")
            if not isinstance(raw_url, str) or not raw_url:
                _fail("PROVIDER_ERROR", "供应商成功结果缺少视频地址。")
            video_url = _validate_url(raw_url, api_key)
            usage = payload.get("usage")
            if isinstance(usage, dict):
                duration_ms = _duration_ms(usage.get("output_video_duration", usage.get("duration")))
        updated = _timestamp(output.get("end_time"), unix=False)
        if updated is None and status in ("queued", "running"):
            updated = _timestamp(output.get("scheduled_time"), unix=False)
        return self._result(
            "aliyun",
            task_id,
            status,
            model=model,
            created_at=_timestamp(output.get("submit_time"), unix=False),
            updated_at=updated,
            failure=failure,
            video_url=video_url,
            duration_ms=duration_ms,
            download=download,
            max_download_bytes=max_download_bytes,
        )

    def _request(
        self,
        method: str,
        url: str,
        *,
        headers: Mapping[str, str],
        body: bytes | None,
        timeout_ms: int,
        max_bytes: int,
        sink: Sink | None,
    ) -> HttpResponse:
        try:
            response = self._transport(
                method,
                url,
                headers=dict(headers),
                body=body,
                timeout_ms=timeout_ms,
                max_bytes=max_bytes,
                sink=sink,
            )
        except ToolError:
            raise
        except TimeoutError:
            _fail("TIMEOUT", "请求供应商或下载地址超时。")
        except Exception:
            _fail("NETWORK_ERROR", "无法连接供应商或下载地址。")
        if (
            not hasattr(response, "status")
            or not hasattr(response, "headers")
            or not hasattr(response, "body")
            or isinstance(response.status, bool)
            or not isinstance(response.status, int)
        ):
            _fail("PROVIDER_ERROR", "传输层返回了无法识别的响应。")
        raw_headers = response.headers if isinstance(response.headers, dict) else {}
        headers_out = {str(k).lower(): str(v) for k, v in raw_headers.items()}
        raw_body = response.body if isinstance(response.body, bytes) else b""
        return HttpResponse(response.status, headers_out, raw_body)

    def _build_file(
        self,
        video_url: str,
        *,
        provider: str,
        task_id: str,
        mime_type: str,
        extension: str,
        duration_ms: int | None,
        download: bool,
        max_download_bytes: int | None,
    ) -> dict[str, Any]:
        if download:
            if max_download_bytes is None:
                _fail("UNAVAILABLE", "未配置媒体下载上限。")
            path, size, actual_mime = self._download_video(
                video_url,
                provider=provider,
                task_id=task_id,
                fallback_mime=mime_type,
                extension=extension,
                max_bytes=max_download_bytes,
            )
            item: dict[str, Any] = {"type": "video", "path": path, "mime_type": actual_mime, "size": size}
        else:
            item = {"type": "video", "url": video_url, "mime_type": mime_type}
        if duration_ms is not None:
            item["duration_ms"] = duration_ms
        return item

    def _download_video(
        self,
        video_url: str,
        *,
        provider: str,
        task_id: str,
        fallback_mime: str,
        extension: str,
        max_bytes: int,
    ) -> tuple[str, int, str]:
        _validate_url(video_url)
        directory = os.path.abspath(self._config.download_dir())
        if "\x00" in directory or directory == os.sep:
            _fail("UNAVAILABLE", "媒体下载目录配置无效。")
        try:
            os.makedirs(directory, mode=0o700, exist_ok=True)
            if os.path.islink(directory) or not stat.S_ISDIR(
                os.stat(directory, follow_symlinks=False).st_mode
            ):
                _fail("PERMISSION_DENIED", "媒体下载目录不得是符号链接或无效。")
        except ToolError:
            raise
        except OSError:
            _fail("STORAGE_ERROR", "无法创建或访问媒体下载目录。")
        if os.path.realpath(directory) != directory:
            _fail("PERMISSION_DENIED", "媒体下载目录包含符号链接，已拒绝。")
        final_name = f"{provider}-{task_id}.{extension}"
        temp_name = f".{final_name}.{uuid.uuid4().hex}.part"
        final_path = os.path.join(directory, final_name)
        dir_fd: int | None = None
        temp_fd: int | None = None
        try:
            try:
                dir_fd = os.open(
                    directory, os.O_RDONLY | getattr(os, "O_DIRECTORY", 0) | getattr(os, "O_NOFOLLOW", 0)
                )
            except OSError:
                _fail("PERMISSION_DENIED", "媒体下载目录不可用或包含符号链接。")
            try:
                os.stat(final_name, dir_fd=dir_fd, follow_symlinks=False)
            except FileNotFoundError:
                pass
            except OSError:
                _fail("STORAGE_ERROR", "无法检查媒体下载目标文件。")
            else:
                _fail("STORAGE_ERROR", "目标媒体文件已存在，未覆盖。")
            try:
                temp_fd = os.open(
                    temp_name,
                    os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_NOFOLLOW", 0),
                    0o600,
                    dir_fd=dir_fd,
                )
            except OSError:
                _fail("STORAGE_ERROR", "无法在下载目录创建临时文件。")
            write_fd = temp_fd
            written = 0
            head = bytearray()

            def sink(chunk: bytes) -> None:
                nonlocal written
                if not chunk:
                    return
                if written + len(chunk) > max_bytes:
                    _fail("TOO_LARGE", "下载视频超过大小上限。")
                if len(head) < 64:
                    head.extend(chunk[: 64 - len(head)])
                view, offset = memoryview(chunk), 0
                while offset < len(view):
                    try:
                        count = os.write(write_fd, view[offset:])
                    except OSError:
                        _fail("STORAGE_ERROR", "写入下载文件失败。")
                    if count <= 0:
                        _fail("STORAGE_ERROR", "写入下载文件失败。")
                    offset += count
                written += len(chunk)

            response = self._request(
                "GET",
                video_url,
                headers={"Accept": "video/*", "Accept-Encoding": "identity"},
                body=None,
                timeout_ms=_DOWNLOAD_TIMEOUT_MS,
                max_bytes=max_bytes,
                sink=sink,
            )
            if response.status in _REDIRECTS:
                _fail("UNSAFE_URL", "下载地址返回重定向，已拒绝跟随。")
            if response.status != 200:
                _fail("PROVIDER_ERROR", "视频下载地址不可用或已过期。", {"http_status": response.status})
            if response.headers.get("content-encoding", "").strip().lower() not in ("", "identity"):
                _fail("PROVIDER_ERROR", "下载响应包含不支持的压缩编码。")
            declared = response.headers.get("content-length")
            if declared is not None:
                stripped = declared.strip()
                if not stripped.isascii() or not stripped.isdigit():
                    _fail("PROVIDER_ERROR", "视频下载响应长度无效。")
                try:
                    declared_length = int(stripped)
                except ValueError:
                    _fail("PROVIDER_ERROR", "视频下载响应长度无效。")
                if declared_length > max_bytes:
                    _fail("TOO_LARGE", "下载视频超过大小上限。")
                if declared_length != written:
                    _fail("PROVIDER_ERROR", "视频下载内容长度与声明不一致。")
            if written == 0:
                _fail("PROVIDER_ERROR", "下载的视频内容为空。")
            header_mime = response.headers.get("content-type", "").split(";", 1)[0].strip().lower()
            if header_mime and not (
                header_mime.startswith("video/")
                or header_mime in ("application/octet-stream", "binary/octet-stream")
            ):
                _fail("PROVIDER_ERROR", "服务器返回的内容类型不是视频。")
            _check_video_header(bytes(head), written)
            actual_mime = fallback_mime
            if header_mime in ("video/mp4", "video/quicktime", "video/webm"):
                actual_mime = header_mime
            try:
                os.fsync(temp_fd)
                os.close(temp_fd)
                temp_fd = None
            except OSError:
                _fail("STORAGE_ERROR", "保存下载文件失败。")
            try:
                os.link(temp_name, final_name, src_dir_fd=dir_fd, dst_dir_fd=dir_fd, follow_symlinks=False)
                os.unlink(temp_name, dir_fd=dir_fd)
                try:
                    os.fsync(dir_fd)
                except OSError:
                    pass
            except FileExistsError:
                _fail("STORAGE_ERROR", "目标媒体文件已存在，未覆盖。")
            except OSError:
                _fail("STORAGE_ERROR", "保存媒体文件失败。")
            return final_path, written, actual_mime
        finally:
            if temp_fd is not None:
                try:
                    os.close(temp_fd)
                except OSError:
                    pass
            if dir_fd is not None:
                try:
                    os.unlink(temp_name, dir_fd=dir_fd)
                except OSError:
                    pass
                try:
                    os.close(dir_fd)
                except OSError:
                    pass

    def _elapsed_ms(self, start: float) -> int:
        return max(0, int(round((self._clock() - start) * 1000)))

    def _with_resume_fields(self, data: dict[str, Any], start: float, *, timed_out: bool) -> dict[str, Any]:
        result = dict(data)
        result["waited_ms"] = self._elapsed_ms(start)
        result["timed_out"] = timed_out
        return result

    def _resume(
        self,
        provider: str,
        task_id: str,
        model: str | None,
        *,
        timeout_ms: int,
        poll_interval_ms: int,
        download: bool,
        max_download_bytes: int | None,
    ) -> dict[str, Any]:
        start = self._clock()
        last: dict[str, Any] | None = None
        while True:
            remaining = timeout_ms - self._elapsed_ms(start)
            if last is not None and remaining <= 0:
                return self._with_resume_fields(last, start, timed_out=True)
            request_timeout = max(1, min(_QUERY_TIMEOUT_MS, remaining if remaining > 0 else 1))
            try:
                data = self._query_once(
                    provider,
                    task_id,
                    model,
                    download=download,
                    max_download_bytes=max_download_bytes,
                    request_timeout_ms=request_timeout,
                )
            except ToolError as exc:
                if exc.code == "TIMEOUT" and self._elapsed_ms(start) >= timeout_ms:
                    if last is not None:
                        return self._with_resume_fields(last, start, timed_out=True)
                    unknown: dict[str, Any] = {"provider": provider, "task_id": task_id, "status": "unknown"}
                    if model is not None:
                        unknown["model"] = model
                    return self._with_resume_fields(unknown, start, timed_out=True)
                raise
            last = data
            if data["status"] in _TERMINAL:
                return self._with_resume_fields(data, start, timed_out=False)
            remaining = timeout_ms - self._elapsed_ms(start)
            if remaining <= 0:
                return self._with_resume_fields(last, start, timed_out=True)
            pause = min(poll_interval_ms, remaining)
            if pause > 0:
                self._sleep(pause / 1000.0)
