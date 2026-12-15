"""Hermes Go 独立 stdio MCP 服务端。

协议约定：
- UTF-8、每行一条 JSON-RPC 2.0 消息，stdout 只写协议响应；
- 支持 initialize、notifications/initialized、ping、tools/list、tools/call；
- 工具失败以 MCP tool result（首个文本块为 JSON、isError 一致）返回；
- JSON-RPC 协议错误使用标准 error 对象返回。
"""

from __future__ import annotations

import argparse
import base64
import importlib
import json
import math
import sys
from collections.abc import Callable, Mapping, Sequence
from typing import Any, BinaryIO

from . import __version__
from .common import ToolError, prepare_schema, validate_schema

__all__ = [
    "GROUP_NAMES",
    "LATEST_PROTOCOL_VERSION",
    "MAX_LINE_BYTES",
    "PROTOCOL_VERSIONS",
    "HermesMcpServer",
    "create_server",
    "load_tool_groups",
    "main",
    "serve",
]

PROTOCOL_VERSIONS = ("2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25")
LATEST_PROTOCOL_VERSION = "2025-11-25"
SERVER_NAME = "hermes-mcp"
SERVER_VERSION = __version__
GROUP_NAMES = ("phone", "personal", "media")

# 单行输入上限（字节）。超长行丢弃并向 JSON-RPC 报解析错误，不拖垮进程。
MAX_LINE_BYTES = 1024 * 1024

# JSON-RPC 2.0 标准错误码。
PARSE_ERROR = -32700
INVALID_REQUEST = -32600
METHOD_NOT_FOUND = -32601
INVALID_PARAMS = -32602
INTERNAL_ERROR = -32603


class _InvalidParams(Exception):
    """内部使用：交给 JSON-RPC 层返回 -32602。"""


class _DuplicateKeyError(ValueError):
    """JSON 对象中出现重复字段。"""


def _reject_constant(token: str) -> None:
    raise ValueError(f"不允许的 JSON 常量：{token}")


def _parse_float(token: str) -> float:
    value = float(token)
    if not math.isfinite(value):
        raise ValueError("不允许非有限的 JSON 数字")
    return value


def _reject_duplicate_keys(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise _DuplicateKeyError(key)
        result[key] = value
    return result


def _loads_json(text: str) -> Any:
    return json.loads(
        text,
        parse_constant=_reject_constant,
        parse_float=_parse_float,
        object_pairs_hook=_reject_duplicate_keys,
    )


def _encode_payload(payload: Mapping[str, Any]) -> str:
    """序列化工具结果 JSON 文本，并确保可编码为 UTF-8。"""
    text = json.dumps(
        payload,
        ensure_ascii=False,
        allow_nan=False,
        separators=(",", ":"),
    )
    text.encode("utf-8", "strict")
    return text


def _rpc_error(request_id: Any, code: int, message: str) -> dict[str, Any]:
    return {
        "jsonrpc": "2.0",
        "id": request_id,
        "error": {"code": code, "message": message},
    }


def _rpc_result(request_id: Any, result: Any) -> dict[str, Any]:
    return {"jsonrpc": "2.0", "id": request_id, "result": result}


def _valid_id(value: Any) -> bool:
    if isinstance(value, bool):
        return False
    if isinstance(value, int):
        return True
    if isinstance(value, str):
        try:
            value.encode("utf-8", "strict")
        except UnicodeEncodeError:
            return False
        return True
    return False


def _error_text_result(error: ToolError) -> dict[str, Any]:
    """把受信 ToolError 转为 MCP tool result；异常数据回退为通用错误。"""
    code = error.code if isinstance(error.code, str) and error.code else "INTERNAL_ERROR"
    message = (
        error.message
        if isinstance(error.message, str) and error.message
        else "工具执行失败"
    )
    effect = (
        error.effect if isinstance(error.effect, str) and error.effect else "none"
    )
    base = {"code": code, "message": message, "effect": effect}
    candidates = []
    if error.details is not None:
        candidates.append({**base, "details": error.details})
    candidates.append(base)
    for error_obj in candidates:
        try:
            text = _encode_payload({"success": False, "error": error_obj})
            return {
                "content": [{"type": "text", "text": text}],
                "isError": True,
            }
        except Exception:
            continue

    # 连基础错误字段都无法编码时，输出不含任何后端详情的固定错误。
    fallback = {
        "success": False,
        "error": {
            "code": "INTERNAL_ERROR",
            "message": "工具执行失败",
            "effect": "possible",
        },
    }
    return {
        "content": [
            {
                "type": "text",
                "text": json.dumps(
                    fallback,
                    ensure_ascii=False,
                    allow_nan=False,
                    separators=(",", ":"),
                ),
            }
        ],
        "isError": True,
    }


def _internal_error_result(effect: str) -> dict[str, Any]:
    return _error_text_result(
        ToolError("INTERNAL_ERROR", "工具执行失败", effect)
    )


def _image_content(image: Any) -> dict[str, str]:
    """校验并规范化标准 MCP ImageContent；base64 走 C 实现校验，不逐字符扫描。"""
    if not isinstance(image, dict) or image.get("type") != "image":
        raise ValueError("image 必须是标准 MCP ImageContent")
    data = image.get("data")
    mime_type = image.get("mimeType")
    if not isinstance(data, str) or not data or not data.isascii():
        raise ValueError("image.data 必须是非空 base64 字符串")
    try:
        base64.b64decode(data.encode("ascii"), validate=True)
    except Exception:
        raise ValueError("image.data 不是合法 base64") from None
    if (
        not isinstance(mime_type, str)
        or not mime_type
        or not mime_type.isascii()
        or not mime_type.startswith("image/")
        or any(ord(char) < 0x21 or ord(char) == 0x7F for char in mime_type)
    ):
        raise ValueError("image.mimeType 必须是合法图片 MIME 类型")
    return {"type": "image", "data": data, "mimeType": mime_type}


def load_tool_groups(
    group_names: Sequence[str] = GROUP_NAMES,
) -> tuple[dict[str, tuple[str, dict[str, Any]]], dict[str, Callable[[str, dict[str, Any]], Any]]]:
    """延迟导入工具分组模块，合并工具定义与额外校验函数。"""
    tools: dict[str, tuple[str, dict[str, Any]]] = {}
    validators: dict[str, Callable[[str, dict[str, Any]], Any]] = {}

    for group_name in group_names:
        module = importlib.import_module(f".{group_name}", __package__)
        group_tools = getattr(module, "TOOLS", None)
        validate = getattr(module, "validate", None)
        if not isinstance(group_tools, dict):
            raise RuntimeError(f"工具组 {group_name} 缺少 TOOLS 映射")
        if not callable(validate):
            raise RuntimeError(f"工具组 {group_name} 缺少 validate 函数")
        for tool_name, entry in group_tools.items():
            if not isinstance(tool_name, str) or not tool_name:
                raise RuntimeError(f"工具组 {group_name} 含无效工具名")
            if tool_name in tools:
                raise RuntimeError(f"工具名重复：{tool_name}")
            if not isinstance(entry, (tuple, list)) or len(entry) != 2:
                raise RuntimeError(f"工具 {tool_name} 定义格式无效")
            description, schema = entry
            if not isinstance(description, str) or not isinstance(schema, dict):
                raise RuntimeError(f"工具 {tool_name} 描述或 schema 无效")
            try:
                prepare_schema(schema)
            except ToolError:
                raise RuntimeError(f"工具 {tool_name} schema 无效") from None
            tools[tool_name] = (description, schema)
            validators[tool_name] = validate
    return tools, validators


class HermesMcpServer:
    """无状态单进程 MCP 协议处理器。"""

    def __init__(
        self,
        backend: Any,
        tools: Mapping[str, tuple[str, dict[str, Any]] | Sequence[Any]],
        validators: Mapping[str, Callable[[str, dict[str, Any]], Any]]
        | Callable[[str, dict[str, Any]], Any]
        | None = None,
    ) -> None:
        if not callable(getattr(backend, "call", None)):
            raise TypeError("backend 必须提供可调用的 call(name, args)")
        self._backend = backend
        self._closed = False
        self._tools: dict[str, tuple[str, dict[str, Any]]] = {}
        for name, entry in tools.items():
            if not isinstance(name, str) or not name:
                raise ValueError("工具名必须是非空字符串")
            if not isinstance(entry, (tuple, list)) or len(entry) != 2:
                raise ValueError(f"工具 {name} 定义格式无效")
            description, schema = entry
            if not isinstance(description, str) or not isinstance(schema, dict):
                raise ValueError(f"工具 {name} 描述或 schema 无效")
            try:
                prepare_schema(schema)
            except ToolError:
                raise ValueError(f"工具 {name} schema 无效") from None
            self._tools[name] = (description, schema)

        if validators is None:
            self._validators: dict[str, Callable[[str, dict[str, Any]], Any]] = {}
        elif callable(validators):
            self._validators = {name: validators for name in self._tools}
        else:
            self._validators = {
                name: validator
                for name, validator in validators.items()
                if callable(validator)
            }

    @property
    def tools(self) -> dict[str, tuple[str, dict[str, Any]]]:
        return dict(self._tools)

    def close(self) -> None:
        """关闭后端（若其实现了 close）；重复调用或关闭异常均不传播。"""
        if self._closed:
            return
        self._closed = True
        close = getattr(self._backend, "close", None)
        if callable(close):
            try:
                close()
            except Exception:
                pass

    def handle_line(self, line: bytes | bytearray | str) -> dict[str, Any] | None:
        """处理一行 JSON-RPC 消息，返回响应对象或 None。"""
        if isinstance(line, (bytes, bytearray)):
            try:
                text = bytes(line).decode("utf-8", "strict")
            except UnicodeDecodeError:
                return _rpc_error(None, PARSE_ERROR, "Parse error")
        elif isinstance(line, str):
            text = line
            try:
                text.encode("utf-8", "strict")
            except UnicodeEncodeError:
                return _rpc_error(None, PARSE_ERROR, "Parse error")
        else:
            return _rpc_error(None, INVALID_REQUEST, "Invalid Request")

        if not text.strip():
            return None

        try:
            message = _loads_json(text)
        except (ValueError, RecursionError, OverflowError):
            return _rpc_error(None, PARSE_ERROR, "Parse error")

        if not isinstance(message, dict):
            return _rpc_error(None, INVALID_REQUEST, "Invalid Request")

        try:
            return self._handle_message(message)
        except _InvalidParams:
            return _rpc_error(self._response_id(message), INVALID_PARAMS, "Invalid params")
        except Exception:
            # 不向客户端泄露任何内部异常信息。
            return _rpc_error(self._response_id(message), INTERNAL_ERROR, "Internal error")

    @staticmethod
    def _response_id(message: Mapping[str, Any]) -> Any:
        if "id" not in message:
            return None
        raw_id = message.get("id")
        return raw_id if _valid_id(raw_id) else None

    def _handle_message(self, message: Mapping[str, Any]) -> dict[str, Any] | None:
        has_method = "method" in message
        if not has_method:
            # 服务端不会主动发请求；收到响应或未知对象时直接忽略。
            if "result" in message or "error" in message:
                return None
            return _rpc_error(self._response_id(message), INVALID_REQUEST, "Invalid Request")

        has_id = "id" in message
        raw_id = message.get("id")
        if has_id and not _valid_id(raw_id):
            # id 为 null、小数、布尔或容器时不得派发请求。
            return _rpc_error(None, INVALID_REQUEST, "Invalid Request")
        response_id = raw_id if has_id else None

        method = message.get("method")
        if message.get("jsonrpc") != "2.0" or not isinstance(method, str) or not method:
            return _rpc_error(response_id, INVALID_REQUEST, "Invalid Request")

        if not has_id:
            # 通知不回复，也不执行可能有副作用的 tools/call。
            return None

        if "params" in message and message["params"] is not None:
            params = message["params"]
            if not isinstance(params, dict):
                raise _InvalidParams()
        else:
            params = {}

        if method == "notifications/initialized":
            # 规范中是通知；若客户端误带 id，也给它一个空结果避免挂起。
            return _rpc_result(response_id, {})
        if method == "initialize":
            return _rpc_result(response_id, self._initialize(params))
        if method == "ping":
            return _rpc_result(response_id, {})
        if method == "tools/list":
            return _rpc_result(response_id, {"tools": self._list_tools()})
        if method == "tools/call":
            return _rpc_result(response_id, self._tools_call(params))
        return _rpc_error(response_id, METHOD_NOT_FOUND, "Method not found")

    def _initialize(self, params: Mapping[str, Any]) -> dict[str, Any]:
        requested = params.get("protocolVersion")
        if requested is not None and not isinstance(requested, str):
            raise _InvalidParams()
        if isinstance(requested, str) and requested in PROTOCOL_VERSIONS:
            version = requested
        else:
            version = LATEST_PROTOCOL_VERSION
        return {
            "protocolVersion": version,
            "capabilities": {"tools": {"listChanged": False}},
            "serverInfo": {"name": SERVER_NAME, "version": SERVER_VERSION},
        }

    def _list_tools(self) -> list[dict[str, Any]]:
        listed: list[dict[str, Any]] = []
        for name, (description, schema) in self._tools.items():
            listed.append(
                {
                    "name": name,
                    "description": description,
                    "inputSchema": schema,
                }
            )
        return listed

    def _tools_call(self, params: Mapping[str, Any]) -> dict[str, Any]:
        name = params.get("name")
        if not isinstance(name, str) or not name:
            raise _InvalidParams()
        if "arguments" in params:
            arguments = params["arguments"]
            if not isinstance(arguments, dict):
                raise _InvalidParams()
        else:
            arguments = {}
        return self._call_tool(name, arguments)

    def _call_tool(self, name: str, arguments: dict[str, Any]) -> dict[str, Any]:
        entry = self._tools.get(name)
        if entry is None:
            return _error_text_result(ToolError("UNKNOWN_TOOL", "未知工具", "none"))

        _description, schema = entry
        validator = self._validators.get(name)
        call_args = arguments
        if validator is None:
            # 没有分组校验器时由服务端兜底校验 schema。
            try:
                validate_schema(arguments, schema)
            except ToolError as exc:
                return _error_text_result(exc)
            except Exception:
                return _internal_error_result("none")
        else:
            try:
                verdict = validator(name, arguments)
            except ToolError as exc:
                return _error_text_result(exc)
            except Exception:
                return _internal_error_result("none")
            if isinstance(verdict, dict):
                call_args = verdict
            elif verdict is False:
                return _error_text_result(
                    ToolError("INVALID_ARGUMENT", "参数不符合工具约束", "none")
                )
            # verdict 为 None 时保持原参数。

        try:
            outcome = self._backend.call(name, call_args)
        except ToolError as exc:
            return _error_text_result(exc)
        except Exception:
            # 后端可能在抛错前已经产生副作用，不能宣称无副作用。
            return _internal_error_result("possible")

        try:
            if not isinstance(outcome, tuple) or len(outcome) != 2:
                raise ValueError("后端必须返回 (data, image)")
            data, image = outcome
            if not isinstance(data, dict):
                raise ValueError("data 必须是对象")
            content = [{"type": "text", "text": _encode_payload({"success": True, "data": data})}]
            if image is not None:
                content.append(_image_content(image))
            return {"content": content, "isError": False}
        except Exception:
            return _internal_error_result("possible")


def create_server(
    backend: Any = None,
    *,
    synthetic: bool = False,
    group_names: Sequence[str] = GROUP_NAMES,
) -> HermesMcpServer:
    """构建服务端；后端模块仅在需要时延迟导入。"""
    if backend is None:
        backend = _load_backend(synthetic)
    tools, validators = load_tool_groups(group_names)
    return HermesMcpServer(backend, tools, validators)


def _read_bounded_line(
    stream: BinaryIO, limit: int
) -> tuple[bytes | None, bool]:
    """读取一行有界字节；返回 (内容, 是否超长)。

    读到 EOF 且无内容时返回 (None, False)。超长行会被完整消耗到换行，
    保证后续消息仍能对齐新行继续处理。
    """

    def read_chunk() -> bytes:
        raw = stream.readline(limit + 2)
        if isinstance(raw, str):
            try:
                return raw.encode("utf-8", "strict")
            except UnicodeEncodeError:
                return b"\xff"
        return raw

    chunk = read_chunk()
    if not chunk:
        return None, False
    if chunk.endswith(b"\n"):
        payload = chunk[:-1]
        if payload.endswith(b"\r"):
            payload = payload[:-1]
        if len(payload) <= limit:
            return payload, False
        # 该行已经在本块中读到换行并完整消耗，直接丢弃即可。
        return None, True
    if len(chunk) <= limit:
        # 文件末尾没有换行的最后一行。
        return chunk, False
    # 无换行且超过上限。
    while True:
        rest = read_chunk()
        if not rest or rest.endswith(b"\n"):
            break
    return None, True


def _encode_wire(response: dict[str, Any]) -> bytes:
    try:
        wire = json.dumps(
            response,
            ensure_ascii=False,
            allow_nan=False,
            separators=(",", ":"),
        )
        return (wire + "\n").encode("utf-8", "strict")
    except Exception:
        fallback = {
            "jsonrpc": "2.0",
            "id": None,
            "error": {"code": INTERNAL_ERROR, "message": "Internal error"},
        }
        return (
            json.dumps(fallback, ensure_ascii=True, separators=(",", ":")) + "\n"
        ).encode("ascii")


def _write_wire(stream_out: Any, wire: bytes) -> None:
    try:
        stream_out.write(wire)
    except TypeError:
        # 兼容测试中传入的文本流。
        stream_out.write(wire.decode("utf-8"))
    stream_out.flush()


def serve(
    server: HermesMcpServer,
    stream_in: BinaryIO | None = None,
    stream_out: BinaryIO | None = None,
    *,
    max_line_bytes: int = MAX_LINE_BYTES,
) -> None:
    """从二进制输入流逐行处理 MCP 消息，只向输出流写协议响应。"""
    if stream_in is None:
        stream_in = sys.stdin.buffer
    if stream_out is None:
        stream_out = sys.stdout.buffer
    if max_line_bytes <= 0:
        raise ValueError("max_line_bytes 必须大于 0")

    try:
        while True:
            try:
                line, too_long = _read_bounded_line(stream_in, max_line_bytes)
            except (BrokenPipeError, OSError, ValueError):
                return
            if line is None and not too_long:
                return
            if too_long:
                response = _rpc_error(None, PARSE_ERROR, "Parse error")
            elif not line or not line.strip():
                continue
            else:
                try:
                    response = server.handle_line(line)
                except Exception:
                    response = _rpc_error(None, INTERNAL_ERROR, "Internal error")
            if response is None:
                continue
            try:
                _write_wire(stream_out, _encode_wire(response))
            except (BrokenPipeError, OSError, ValueError):
                return
    finally:
        close = getattr(server, "close", None)
        if callable(close):
            try:
                close()
            except Exception:
                pass


def _load_backend(synthetic: bool) -> Any:
    if synthetic:
        # 延迟导入合成后端，单测/未安装设备时不会触碰生产模块。
        from .synthetic import Synthetic

        return Synthetic()
    from .backend import Backend

    return Backend()


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="hermes_mcp",
        description="Hermes Go 独立 stdio MCP 服务端",
    )
    parser.add_argument(
        "--synthetic",
        action="store_true",
        help="使用无副作用的进程内合成后端",
    )
    args = parser.parse_args(argv)

    try:
        backend = _load_backend(args.synthetic)
        tools, validators = load_tool_groups()
        server = HermesMcpServer(backend, tools, validators)
    except SystemExit:
        raise
    except Exception as exc:
        # 启动失败只写 stderr，不污染 stdout 协议通道。
        sys.stderr.write(f"hermes_mcp 启动失败：{type(exc).__name__}\n")
        return 1

    serve(server)
    return 0


if __name__ == "__main__":  # pragma: no cover
    raise SystemExit(main())
