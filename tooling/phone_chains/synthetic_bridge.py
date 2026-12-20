"""本机与远端共用的合成手机桥。

只模拟 Android PhoneBridgeProtocol 的传输与设备数据层：读取真实
Device 的逐行 JSON-RPC/hello/token，调用当前场景 ``Fixture().call(name, args)``，
再把结果编码成 MCP ``content`` 文本/图片块。不运行 SDK、注册、执行器或回执
包装；这些均由生产代码完成。
"""

from __future__ import annotations

import json
import secrets
import socket
import threading
from typing import Any

# 与 hermes_mcp.phone.GROUP_TOOLS 一致的新对象分组工具。
_GROUP_TOOLS = frozenset({
    "media", "video", "audio", "contacts", "calendar_list", "notifications",
    "embedding", "vectors", "vision", "annotation", "resources", "search",
})

_SECTION_FROM_NATIVE = {
    "summary": "summary",
    "evidence": "evidence",
    "appErrors": "app_errors",
    "engine": "engine",
    "failure": "failure",
    "voice": "voice",
}

_INTENT_NOTICE = {
    "alarm": "设置闹钟",
    "timer": "设置计时器",
    "calendar": "新建日程",
    "dial": "打开拨号盘",
    "sms_draft": "写短信",
    "share": "分享",
    "navigate": "导航",
    "settings": "打开设置",
}

_JSON_LEGACY_TOOLS = frozenset({"android_shell", "diagnostics", "mascot", "run"})


def _json_text(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, allow_nan=False, separators=(",", ":"))


def _selector_to_fixture(selector: Any) -> Any:
    if not isinstance(selector, dict):
        return selector
    result: dict[str, Any] = {}
    for key, value in selector.items():
        if key == "screen" and "id" in selector:
            result["observation"] = value
        elif key == "desc":
            result["description"] = value
        elif key == "in":
            result["in"] = _selector_to_fixture(value)
        else:
            result[key] = value
    return result


def _condition_to_fixture(condition: Any) -> Any:
    if not isinstance(condition, dict):
        return condition
    if "exists" in condition:
        return {"exists": _selector_to_fixture(condition["exists"])}
    if "gone" in condition:
        return {"gone": _selector_to_fixture(condition["gone"])}
    if "text_equals" in condition:
        value = condition["text_equals"]
        if isinstance(value, dict):
            return {"text_equals": {"on": _selector_to_fixture(value.get("on")), "text": value.get("text")}}
    if "any" in condition:
        return {"any": [_condition_to_fixture(item) for item in condition["any"]]}
    if "all" in condition:
        return {"all": [_condition_to_fixture(item) for item in condition["all"]]}
    return condition


def _steps_to_fixture(steps: Any) -> Any:
    if not isinstance(steps, list):
        return steps
    converted: list[Any] = []
    for step in steps:
        if not isinstance(step, dict):
            converted.append(step)
            continue
        item = dict(step)
        if isinstance(item.get("on"), dict):
            item["on"] = _selector_to_fixture(item["on"])
        if "direction" not in item and "dir" in item:
            item["direction"] = item.pop("dir")
        if "until" in item and isinstance(item["until"], dict):
            item["until"] = _condition_to_fixture(item["until"])
        if "expect" in item and isinstance(item["expect"], dict):
            item["expect"] = _condition_to_fixture(item["expect"])
        converted.append(item)
    return converted


def legacy_args_for_fixture(name: str, args: dict[str, Any]) -> dict[str, Any]:
    """把 Device 发给旧原生工具的线上参数还原成 Fixture/Synthetic 的工具参数。"""
    if name == "open":
        result = dict(args)
        background = bool(result.pop("background", False))
        result["display"] = "background" if background else "main"
        return result
    if name == "screen":
        background = bool(args.get("background", False))
        image = bool(args.get("image", False))
        return {
            "display": "background" if background else "main",
            "mode": "image" if image else "tree",
            "detail": bool(args.get("detail", False)),
        }
    if name == "tap" and "screen" in args:
        result = dict(args)
        result["observation"] = result.pop("screen")
        return result
    if name == "type" and "screen" in args and "id" in args:
        result = dict(args)
        result["observation"] = result.pop("screen")
        return result
    if name == "scroll" and "screen" in args:
        result = dict(args)
        result["observation"] = result.pop("screen")
        return result
    if name == "collect" and "screen" in args:
        result = dict(args)
        result["observation"] = result.pop("screen")
        return result
    if name == "key":
        result = dict(args)
        screen = result.pop("screen", None)
        if screen == "b0":
            result["display"] = "background"
        return result
    if name == "clipboard":
        if args.get("get") is True:
            return {"action": "read"}
        if isinstance(args.get("set"), str):
            return {"action": "write", "text": args["set"]}
    if name == "diagnostics":
        result = dict(args)
        section = result.get("section")
        if isinstance(section, str) and section in _SECTION_FROM_NATIVE:
            result["section"] = _SECTION_FROM_NATIVE[section]
        return result
    if name == "run":
        result = dict(args)
        screen = result.pop("screen", None)
        if isinstance(screen, str):
            result["display"] = screen
        if "steps" in result:
            result["steps"] = _steps_to_fixture(result["steps"])
        return result
    return dict(args)


def _image_block(image: Any) -> dict[str, Any]:
    if image is None:
        return {}
    if (
        not isinstance(image, dict)
        or image.get("type") != "image"
        or not isinstance(image.get("data"), str)
        or not isinstance(image.get("mimeType"), str)
    ):
        raise ValueError("图片回执格式无效")
    return {"type": "image", "data": image["data"], "mimeType": image["mimeType"]}


def _legacy_text(name: str, args: dict[str, Any], data: dict[str, Any]) -> str:
    if name == "apps":
        apps = data.get("apps") if isinstance(data.get("apps"), list) else []
        lines = [f"共 {data.get('total', len(apps))} 个应用（名称 · 包名）："]
        for item in apps:
            if isinstance(item, dict):
                lines.append(f"{item.get('name', '')} · {item.get('package', '')}")
        return "\n".join(lines)
    if name == "intent":
        kind = args.get("kind") if isinstance(args.get("kind"), str) else str(data.get("kind", ""))
        notice = _INTENT_NOTICE.get(kind, "执行系统操作")
        # PhoneCore.afterSystem 的文本回执；dial 等旧工具不返回结构化 JSON。
        return f"已尝试{notice}。请核对实际界面；系统调用返回不表示操作完成。"
    if name in _JSON_LEGACY_TOOLS:
        return _json_text(data)
    text = data.get("text")
    if isinstance(text, str):
        return text
    observation = data.get("observation")
    if isinstance(observation, str) and observation:
        return f"屏幕 {observation}"
    return _json_text(data)


def _mcp_result(text: str, image: Any = None, *, is_error: bool = False) -> dict[str, Any]:
    content: list[dict[str, Any]] = [{"type": "text", "text": text}]
    block = _image_block(image)
    if block:
        content.append(block)
    return {"content": content, "isError": is_error}


class FixturePhoneBridgeServer:
    """Device 的真实 TCP JSON-RPC 对端；每个场景可切换独立 Fixture。"""

    def __init__(self) -> None:
        self.token = secrets.token_hex(16)
        self._backend = None
        self._lock = threading.Lock()
        self._requests: list[dict] = []
        self._requests_lock = threading.Lock()
        self._stop = threading.Event()
        self._server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self._server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self._server.bind(("127.0.0.1", 0))
        self.port = int(self._server.getsockname()[1])
        self._server.listen(8)
        self._server.settimeout(0.2)
        self._thread = threading.Thread(target=self._accept_loop, daemon=True)
        self._thread.start()

    def set_backend(self, backend) -> None:
        with self._lock:
            self._backend = backend

    def mark(self) -> int:
        with self._requests_lock:
            return len(self._requests)

    def requests_since(self, mark: int) -> list[dict]:
        with self._requests_lock:
            return [dict(item) for item in self._requests[mark:]]

    def _accept_loop(self) -> None:
        while not self._stop.is_set():
            try:
                conn, _ = self._server.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(target=self._serve, args=(conn,), daemon=True).start()

    def _serve(self, conn: socket.socket) -> None:
        reader = conn.makefile("rb")
        try:
            hello = reader.readline()
            if not hello:
                return
            try:
                parsed = json.loads(hello.decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError):
                return
            if parsed.get("hermesPhone") != 1 or parsed.get("token") != self.token:
                return
            for line in reader:
                if not line.strip():
                    continue
                try:
                    request = json.loads(line.decode("utf-8"))
                except (UnicodeDecodeError, json.JSONDecodeError):
                    return
                method = request.get("method")
                params = request.get("params") if isinstance(request.get("params"), dict) else {}
                if method == "hermes-go/phone-run-end":
                    response = {"jsonrpc": "2.0", "id": request.get("id"), "result": {}}
                elif method == "tools/call":
                    name = params.get("name")
                    args = params.get("arguments") if isinstance(params.get("arguments"), dict) else {}
                    meta = params.get("_meta") if isinstance(params.get("_meta"), dict) else {}
                    caller = meta.get("hermes-go/phone-caller")
                    safe_caller = {}
                    if isinstance(caller, dict):
                        for key in ("v", "sessionId", "runId", "callId", "runLifecycle"):
                            if key in caller:
                                safe_caller[key] = caller[key]
                    with self._requests_lock:
                        self._requests.append({
                            "method": "tools/call",
                            "name": name if isinstance(name, str) else None,
                            "caller": safe_caller,
                        })
                    if not isinstance(name, str):
                        response = {
                            "jsonrpc": "2.0",
                            "id": request.get("id"),
                            "error": {"code": -32602, "message": "Invalid phone tool name"},
                        }
                    else:
                        response = {
                            "jsonrpc": "2.0",
                            "id": request.get("id"),
                            "result": self._call_backend(name, args),
                        }
                else:
                    response = {
                        "jsonrpc": "2.0",
                        "id": request.get("id"),
                        "error": {"code": -32601, "message": "Method not found"},
                    }
                conn.sendall(
                    (_json_text(response) + "\n").encode("utf-8")
                )
        except OSError:
            pass
        finally:
            try:
                reader.close()
                conn.close()
            except OSError:
                pass

    @staticmethod
    def _error_details(exc: BaseException) -> dict[str, str]:
        code = getattr(exc, "code", None)
        message = getattr(exc, "message", None)
        return {
            "code": code if isinstance(code, str) and code else "INTERNAL_ERROR",
            "message": message if isinstance(message, str) and message else (str(exc) or "合成手机夹具调用失败"),
        }

    @staticmethod
    def _group_error(code: str, message: str) -> dict[str, Any]:
        # 对齐 PhoneCore.dataAction：isError=true，文本为仅含 code/message 的 JSON。
        return _mcp_result(_json_text({"code": code, "message": message}), is_error=True)

    def _call_backend(self, name: str, args: dict[str, Any]) -> dict[str, Any]:
        with self._lock:
            backend = self._backend
        group_tool = name in _GROUP_TOOLS
        if backend is None:
            message = "合成手机夹具未准备"
            if group_tool:
                return self._group_error("DEVICE_UNAVAILABLE", message)
            return _mcp_result(message, is_error=True)
        call_args = args if group_tool else legacy_args_for_fixture(name, args)
        try:
            data, image = backend.call(name, call_args)
        except Exception as exc:  # 夹具错误按协议回包，由生产 Device 解析
            error = self._error_details(exc)
            if group_tool:
                return self._group_error(error["code"], error["message"])
            return _mcp_result(error["message"], is_error=True)
        if not isinstance(data, dict):
            message = "合成手机夹具返回的 data 不是对象"
            if group_tool:
                return self._group_error("INTERNAL_ERROR", message)
            return _mcp_result(message, is_error=True)
        try:
            if group_tool:
                text = _json_text(data)
            else:
                text = _legacy_text(name, call_args, data)
            return _mcp_result(text, image)
        except (TypeError, ValueError, RecursionError):
            message = "合成手机夹具回执无法序列化"
            if group_tool:
                return self._group_error("INTERNAL_ERROR", message)
            return _mcp_result(message, is_error=True)

    def close(self) -> None:
        self._stop.set()
        try:
            self._server.close()
        except OSError:
            pass
        self._thread.join(timeout=2)
