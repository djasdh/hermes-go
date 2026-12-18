#!/usr/bin/env python3
"""手动远端黑盒测试的离线复现入口（不替代真机验收）。

在临时 HOME 中启动官方 Hermes 1.0.4 Gateway/Webapp，安装远端插件，
配置本地合成模型和客户端假手机桥，再运行 ``tooling/test_remote_blackbox.py``。
用 --baseline 跳过插件部署，复现缺少注入时的真实失败。

不会伪造失败、不会写 xfail；退出码直接来自 unittest。需要设备真机回执时
请按 docs/design/remote-blackbox-test.md 在 Android 手机上手动执行。

用法示例：
  python3 tooling/remote_blackbox_offline.py \
    --python /path/to/hermes-venv/bin/python \
    --hermes-source /path/to/hermes-agent
"""

from __future__ import annotations

import argparse
import http.server
import json
import os
import secrets
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


FIXTURE_MARKER = "__hermes_phone_fixture_v1__"
CHAIN_PROMPT_PREFIX = "PHONE_CHAINS: "


class ChainState:
    """远端合成模型当前要执行的手机链脚本源码。"""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._code: str | None = None

    def set(self, code: str | None) -> None:
        with self._lock:
            self._code = code

    def get(self) -> str | None:
        with self._lock:
            return self._code


def _execute_code_tool_call(request: dict, code: str, call_id: str) -> dict | None:
    raw_tools = request.get("tools") or []
    tools = [item.get("function", {}).get("name") for item in raw_tools if isinstance(item, dict)]
    direct = "execute_code" in tools
    bridged = "tool_call" in tools and "execute_code" in json.dumps(raw_tools, ensure_ascii=False)
    if not (direct or bridged):
        return None
    arguments = (
        json.dumps({"code": code}, ensure_ascii=False)
        if direct
        else json.dumps(
            {"calls": [{"name": "execute_code", "arguments": {"code": code}}]},
            ensure_ascii=False,
        )
    )
    return {
        "role": "assistant",
        "tool_calls": [{
            "id": call_id,
            "type": "function",
            "function": {"name": "execute_code" if direct else "tool_call", "arguments": arguments},
        }],
    }


class SyntheticProvider(http.server.BaseHTTPRequestHandler):
    """只实现远端协议验证所需的最小 Chat Completions 行为。"""

    def log_message(self, format: str, *args: object) -> None:  # noqa: A002
        return

    def _reply(self, body: str, *, status: int = 200, mime: str = "application/json") -> None:
        encoded = body.encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(encoded)))
        self.end_headers()
        self.wfile.write(encoded)

    def do_GET(self) -> None:  # noqa: N802
        self._reply(json.dumps({"data": [{"id": "synthetic", "object": "model"}]}))

    def do_POST(self) -> None:  # noqa: N802
        length = int(self.headers.get("Content-Length") or "0")
        request = json.loads(self.rfile.read(length).decode("utf-8"))
        tools = [item.get("function", {}).get("name") for item in request.get("tools") or []]
        messages = request.get("messages") or []
        last_user = ""
        last_user_index = -1
        for index in range(len(messages) - 1, -1, -1):
            message = messages[index]
            if isinstance(message, dict) and message.get("role") == "user" and isinstance(message.get("content"), str):
                last_user = message["content"]
                last_user_index = index
                break
        has_tool_result = any(
            isinstance(message, dict) and message.get("role") == "tool"
            for message in messages[last_user_index + 1:]
        )
        chain = getattr(self.server, "chain_state", None)
        chain_code = chain.get() if isinstance(chain, ChainState) else None
        if has_tool_result:
            if isinstance(last_user, str) and last_user.startswith(CHAIN_PROMPT_PREFIX):
                answer: dict[str, object] = {"role": "assistant", "content": "手机链脚本已执行。"}
            else:
                answer = {"role": "assistant", "content": "手机应用列表已收到。"}
        elif (isinstance(last_user, str) and last_user.startswith(CHAIN_PROMPT_PREFIX)
              and chain_code is not None):
            answer = _execute_code_tool_call(
                request, chain_code, "call_execute_code_chain"
            ) or {"role": "assistant", "content": "execute_code 不可用。"}
        elif "hermes_phone" in last_user and ("execute_code" in tools or (
            "tool_call" in tools and "execute_code" in json.dumps(request.get("tools"))
        )):
            direct = "execute_code" in tools
            code = "from hermes_phone import phone\nprint(phone.apps())"
            answer = {
                "role": "assistant",
                "tool_calls": [{
                    "id": "call_execute_code_phone",
                    "type": "function",
                    "function": {
                        "name": "execute_code" if direct else "tool_call",
                        "arguments": json.dumps({"code": code}) if direct else json.dumps({
                            "calls": [{"name": "execute_code", "arguments": {"code": code}}]
                        }),
                    },
                }],
            }
        elif "phone_apps" in last_user and ("phone_apps" in tools or (
            "tool_call" in tools and "phone_apps" in json.dumps(request.get("tools"))
        )):
            direct = "phone_apps" in tools
            answer = {
                "role": "assistant",
                "tool_calls": [{
                    "id": "call_phone_apps",
                    "type": "function",
                    "function": {"name": "phone_apps" if direct else "tool_call",
                                 "arguments": "{}" if direct else json.dumps({
                                     "calls": [{"name": "phone_apps", "arguments": {}}]})},
                }],
            }
        elif "远端委托已收到" in last_user:
            answer = {"role": "assistant", "content": "远端委托已收到。"}
        else:
            answer = {"role": "assistant", "content": "未调用手机工具。"}
        finish = "tool_calls" if answer.get("tool_calls") else "stop"
        base = {"id": "chatcmpl-blackbox", "model": "synthetic", "created": int(time.time())}
        if not request.get("stream"):
            self._reply(json.dumps({
                **base,
                "object": "chat.completion",
                "choices": [{"index": 0, "message": answer, "finish_reason": finish}],
            }))
            return
        tool_calls = answer.get("tool_calls")
        if isinstance(tool_calls, list):
            for call in tool_calls:
                call["index"] = 0
        frames = []
        for delta, reason in ((answer, None), ({}, finish)):
            chunk = {
                **base,
                "object": "chat.completion.chunk",
                "choices": [{"index": 0, "delta": delta, "finish_reason": reason}],
            }
            frames.append("data: " + json.dumps(chunk) + "\n\n")
        self._reply("".join(frames) + "data: [DONE]\n\n", mime="text/event-stream")


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


def _wait_ready(port: int, token: str, child: subprocess.Popen[bytes], timeout: float = 40.0) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if child.poll() is not None:
            return False
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=0.5) as sock:
                request = (
                    "GET /api/audio/voice-live/status HTTP/1.1\r\n"
                    f"Host: 127.0.0.1:{port}\r\n"
                    f"X-Hermes-Session-Token: {token}\r\n"
                    "Connection: close\r\n\r\n"
                )
                sock.sendall(request.encode("ascii"))
                data = sock.recv(256)
                if b" 200 " in data:
                    return True
        except OSError:
            pass
        time.sleep(0.4)
    return False



class FixturePhoneBridgeServer:
    """远端链验收用的假手机桥：按 Device 真实 JSON-RPC/MCP 协议返回夹具结果。"""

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
            if parsed.get("dshPhone") != 1 or parsed.get("token") != self.token:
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
                if method == "dsh-go/phone-run-end":
                    result: object = {}
                    response = {"jsonrpc": "2.0", "id": request.get("id"), "result": result}
                elif method == "tools/call":
                    name = params.get("name")
                    args = params.get("arguments") if isinstance(params.get("arguments"), dict) else {}
                    meta = params.get("_meta") if isinstance(params.get("_meta"), dict) else {}
                    caller = meta.get("dsh-go/phone-caller")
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
                    (json.dumps(response, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")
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
    def _error_result(code: str, message: str, effect: str = "none", details=None) -> dict:
        error: dict = {"code": code, "message": message, "effect": effect}
        if details is not None:
            error["details"] = details
        payload = {"ok": False, "error": error}
        text = FIXTURE_MARKER + json.dumps(
            payload, ensure_ascii=False, allow_nan=False, separators=(",", ":")
        )
        return {"content": [{"type": "text", "text": text}], "isError": True}

    def _call_backend(self, name: str, args: dict) -> dict:
        with self._lock:
            backend = self._backend
        if backend is None:
            return self._error_result("DEVICE_UNAVAILABLE", "合成手机夹具未准备", "none")
        try:
            data, image = backend.call(name, args)
        except Exception as exc:  # 夹具错误必须原样传回 SDK
            code = getattr(exc, "code", None)
            message = getattr(exc, "message", None)
            effect = getattr(exc, "effect", None)
            details = getattr(exc, "details", None)
            return self._error_result(
                code if isinstance(code, str) and code else "INTERNAL_ERROR",
                message if isinstance(message, str) and message else (str(exc) or "合成手机夹具调用失败"),
                effect if isinstance(effect, str) and effect else "none",
                details,
            )
        if not isinstance(data, dict):
            return self._error_result("INTERNAL_ERROR", "合成手机夹具返回的 data 不是对象", "none")
        try:
            text = FIXTURE_MARKER + json.dumps(
                {"ok": True, "data": data},
                ensure_ascii=False,
                allow_nan=False,
                separators=(",", ":"),
            )
        except (TypeError, ValueError, RecursionError):
            return self._error_result("INTERNAL_ERROR", "合成手机夹具回执无法序列化", "none")
        content: list[dict] = [{"type": "text", "text": text}]
        if image is not None:
            if (
                not isinstance(image, dict)
                or image.get("type") != "image"
                or not isinstance(image.get("data"), str)
                or not isinstance(image.get("mimeType"), str)
            ):
                return self._error_result("INTERNAL_ERROR", "合成手机夹具图片回执格式无效", "none")
            content.append({
                "type": "image",
                "data": image["data"],
                "mimeType": image["mimeType"],
            })
        return {"content": content, "isError": False}

    def close(self) -> None:
        self._stop.set()
        try:
            self._server.close()
        except OSError:
            pass
        self._thread.join(timeout=2)


class ChainGatewaySession:
    """启动官方 Hermes Gateway + 真实 Node Bridge + 假手机桥，运行同一份场景源码。"""

    def __init__(
        self,
        *,
        python: str | Path,
        hermes_source: str | Path,
        bridge_entry: str | Path | None = None,
        timeout: float = 90.0,
    ) -> None:
        self.python = Path(python).expanduser()
        self.source = Path(hermes_source).expanduser().resolve()
        self.bridge_entry = (
            Path(bridge_entry).expanduser().resolve()
            if bridge_entry
            else Path(os.environ.get("HERMES_BRIDGE_ENTRY", str(ROOT / "bridge" / "dist" / "bridge.cjs")))
        )
        self.timeout = float(timeout)
        self._temp_obj = None
        self._provider = None
        self._provider_thread = None
        self._child = None
        self._log_file = None
        self._bridge = None
        self._bridge_server = None
        self._chain_state = ChainState()
        self._redactor = None
        self._bridge_home = None

    def __enter__(self):
        try:
            self._start()
            return self
        except Exception:
            self.close()
            raise

    def _start(self) -> None:
        if not self.python.is_file():
            raise RuntimeError(f"Hermes Python 解释器不存在：{self.python}")
        if not (self.source / "hermes").is_file():
            raise RuntimeError(f"Hermes 源码目录无效：{self.source}")
        if not self.bridge_entry.is_file():
            raise RuntimeError(
                f"缺少 Bridge 产物 {self.bridge_entry}；请先执行 "
                "`npm ci --prefix bridge && npm run build --prefix bridge`"
            )
        if str(ROOT) not in sys.path:
            sys.path.insert(0, str(ROOT))
        if str(ROOT / "tooling") not in sys.path:
            sys.path.insert(0, str(ROOT / "tooling"))
        from test_remote_blackbox import BridgeProcess, Redactor, _build_ws_url

        self._redactor = Redactor()
        self._temp_obj = tempfile.TemporaryDirectory(prefix="phone-chain-remote-")
        temp = Path(self._temp_obj.name)
        gateway_home = temp / "gateway-home"
        profile = gateway_home / ".hermes"
        profile.mkdir(parents=True)
        dist = temp / "webapp-dist"
        dist.mkdir()
        (dist / "index.html").write_text("<html></html>", encoding="utf-8")
        port = _free_port()
        token = secrets.token_urlsafe(32)
        webapp_auth = profile / "webapp"
        webapp_auth.mkdir(mode=0o700)
        token_file = webapp_auth / "session-token"
        token_file.write_text(token + "\n", encoding="utf-8")
        token_file.chmod(0o600)

        self._provider = http.server.ThreadingHTTPServer(("127.0.0.1", 0), SyntheticProvider)
        self._provider.chain_state = self._chain_state
        self._provider_thread = threading.Thread(target=self._provider.serve_forever, daemon=True)
        self._provider_thread.start()

        from package_remote_phone import package

        plugins = profile / "plugins"
        plugins.mkdir(parents=True)
        package(plugins / "hermes-phone")
        config = f"""_config_version: 59
tools:
  tool_search:
    enabled: 'auto'
model:
  provider: custom
  default: synthetic
  api_mode: chat_completions
  base_url: http://127.0.0.1:{self._provider.server_port}/v1
  api_key: synthetic-test-only
  context_length: 131072
security:
  allow_lazy_installs: false
gateway:
  unmanaged_idle_exit_seconds: 30
webapp:
  enabled: true
  host: 127.0.0.1
  port: {port}
plugins:
  enabled: [hermes-phone]
code_execution:
  max_tool_calls: 500
  timeout: 120
"""
        (profile / "config.yaml").write_text(config, encoding="utf-8")

        env = dict(os.environ)
        env.update({
            "HOME": str(gateway_home),
            "HERMES_HOME": str(profile),
            "HERMES_NO_UPDATE_CHECK": "1",
            "PYTHONDONTWRITEBYTECODE": "1",
            "HERMES_DASHBOARD_SESSION_TOKEN": token,
            "HERMES_WEBAPP_DIST": str(dist),
            "NO_PROXY": "127.0.0.1,localhost",
            "no_proxy": "127.0.0.1,localhost",
            "LANG": "C.UTF-8",
        })
        log_path = temp / "gateway.log"
        self._log_file = log_path.open("wb")
        self._child = subprocess.Popen(
            [str(self.python), str(self.source / "hermes"), "gateway", "run", "--no-supervise"],
            cwd=str(self.source),
            env=env,
            stdin=subprocess.DEVNULL,
            stdout=self._log_file,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
        if not _wait_ready(port, token, self._child):
            self._log_file.flush()
            tail = log_path.read_text(encoding="utf-8", errors="replace")[-3000:]
            raise RuntimeError("离线 Hermes Gateway 未就绪：" + self._redactor.text(tail))

        self._bridge_server = FixturePhoneBridgeServer()
        self._redactor.add(self._bridge_server.token)
        bridge_home = temp / "bridge-home"
        bridge_home.mkdir()
        self._bridge_home = bridge_home
        bridge_config = temp / "phone-bridge.json"
        bridge_config.write_text(
            json.dumps({
                "v": 1,
                "tcpPort": self._bridge_server.port,
                "token": self._bridge_server.token,
            }, separators=(",", ":")),
            encoding="utf-8",
        )
        inject_dir = Path(__file__).resolve().parent / "phone_chains" / "_inject"
        py_path = [str(inject_dir), str(ROOT / "tools")]
        existing_py_path = os.environ.get("PYTHONPATH")
        if existing_py_path:
            py_path.append(existing_py_path)
        extra_env = {
            "PYTHONPATH": os.pathsep.join(py_path),
            "HERMES_PHONE_BRIDGE_CONFIG": str(bridge_config),
            "HERMES_DEVICE_COMMAND": "",
            "HERMES_PHONE_CHAINS_FIXTURE": "1",
        }
        bridge_env_old = os.environ.get("HERMES_BRIDGE_ENTRY")
        os.environ["HERMES_BRIDGE_ENTRY"] = str(self.bridge_entry)
        try:
            self._bridge = BridgeProcess(bridge_home, extra_env, self._redactor)
        finally:
            if bridge_env_old is None:
                os.environ.pop("HERMES_BRIDGE_ENTRY", None)
            else:
                os.environ["HERMES_BRIDGE_ENTRY"] = bridge_env_old
        self._bridge.wait_for(
            lambda item: item.get("type") == "event" and item.get("event") == "bridge.ready",
            label="bridge.ready",
            timeout=20,
        )
        self._url = _build_ws_url(f"http://127.0.0.1:{port}", token)
        self._redactor.add(token)
        result = self._bridge.call(
            "connect",
            {
                "mode": "direct",
                "url": self._url,
                "protocols": [],
                "profileId": "default",
                "instanceId": "hermes-go-phone-chains",
                "timeoutMs": 20000,
            },
            timeout=30,
        )
        if not isinstance(result, dict) or result.get("connected") is not True:
            raise RuntimeError("远端连接失败：" + self._redactor.text(json.dumps(result, ensure_ascii=False)))
        if result.get("canonical") is not True:
            raise RuntimeError("远端连接不是 canonical Gateway")

    def set_backend(self, backend) -> None:
        if self._bridge_server is None:
            raise RuntimeError("远端链会话尚未启动")
        self._bridge_server.set_backend(backend)

    def mark_requests(self) -> int:
        if self._bridge_server is None:
            return 0
        return self._bridge_server.mark()

    def requests_since(self, mark: int) -> list[dict]:
        if self._bridge_server is None:
            return []
        return self._bridge_server.requests_since(mark)

    def _desktop_request(self, method: str, params: dict | None = None, *, timeout: float | None = None):
        return self._bridge.call(
            "desktop.request",
            {"method": method, "params": params or {}},
            timeout=timeout if timeout is not None else 45,
        )

    def _create_session(self) -> str:
        created = self._desktop_request("session.create", {"source": "gui"}, timeout=30)
        session_id = created.get("session_id") if isinstance(created, dict) else None
        if not session_id and isinstance(created, dict):
            session_id = (created.get("desktopState") or {}).get("session_id")
        if not isinstance(session_id, str) or not session_id:
            raise RuntimeError("session.create 未返回 session_id")
        return session_id

    def _close_session(self, session_id: str) -> None:
        for method in ("session.close", "session.delete"):
            try:
                self._desktop_request(method, {"session_id": session_id}, timeout=8)
            except Exception:
                pass

    @staticmethod
    def _parts(snapshot: dict) -> list[dict]:
        state = snapshot.get("state") if isinstance(snapshot, dict) else None
        messages = state.get("messages") if isinstance(state, dict) else None
        parts: list[dict] = []
        if isinstance(messages, list):
            for message in messages:
                if isinstance(message, dict) and isinstance(message.get("parts"), list):
                    parts.extend(part for part in message["parts"] if isinstance(part, dict))
        return parts

    def _wait_for_tool_result(self, session_id: str, tool_name: str, prompt: str):
        submission_id = f"phone-chains-{secrets.token_hex(8)}"
        self._desktop_request(
            "prompt.submit",
            {"session_id": session_id, "submission_id": submission_id, "text": prompt},
            timeout=self.timeout,
        )
        deadline = time.monotonic() + self.timeout
        saw_busy = False
        last_snapshot = None
        while time.monotonic() < deadline:
            snapshot = self._bridge.call("desktop.state", {"session_id": session_id})
            if isinstance(snapshot, dict):
                last_snapshot = snapshot
                state = snapshot.get("state") or {}
                if isinstance(state, dict) and state.get("busy") is True:
                    saw_busy = True
                for part in self._parts(snapshot):
                    if (part.get("type") == "tool-call" and part.get("toolName") == tool_name
                            and part.get("result") is not None):
                        return part.get("result")
                if saw_busy and isinstance(state, dict) and state.get("busy") is False:
                    time.sleep(0.5)
                    snapshot = self._bridge.call("desktop.state", {"session_id": session_id})
                    if isinstance(snapshot, dict):
                        last_snapshot = snapshot
                        for part in self._parts(snapshot):
                            if (part.get("type") == "tool-call" and part.get("toolName") == tool_name
                                    and part.get("result") is not None):
                                return part.get("result")
                    observed = sorted({
                        str(part.get("toolName"))
                        for part in self._parts(snapshot or {})
                        if part.get("type") == "tool-call"
                    })
                    raise RuntimeError(
                        f"远端回合已结束但没有 {tool_name} 工具回执；观察到的工具调用={observed}"
                    )
            time.sleep(0.25)
        observed = sorted({
            str(part.get("toolName"))
            for part in self._parts(last_snapshot or {})
            if part.get("type") == "tool-call"
        })
        raise RuntimeError(
            f"等待远端 {tool_name} 工具回执超时（{self.timeout:.1f}s），观察到的工具调用={observed}"
        )

    def _wait_idle(self, session_id: str, timeout: float = 5.0) -> None:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            snapshot = self._bridge.call("desktop.state", {"session_id": session_id})
            state = snapshot.get("state") if isinstance(snapshot, dict) else None
            if isinstance(state, dict) and state.get("busy") is False:
                return
            time.sleep(0.1)

    @staticmethod
    def _parse_execute_result(raw) -> dict:
        payload = raw
        if isinstance(raw, str):
            try:
                payload = json.loads(raw)
            except json.JSONDecodeError:
                return {"status": "error", "error": raw, "output": raw}
        if isinstance(payload, dict):
            return payload
        return {
            "status": "error",
            "error": f"execute_code 回执类型异常：{type(raw).__name__}",
            "output": "",
        }

    def run_code(self, code: str, case_id: str) -> tuple[dict, list[dict]]:
        if self._bridge is None:
            raise RuntimeError("远端链会话尚未启动")
        session_id = self._create_session()
        mark = self.mark_requests()
        self._chain_state.set(code)
        try:
            prompt = (
                f"{CHAIN_PROMPT_PREFIX}case={case_id} "
                "请只调用 execute_code 工具运行手机链验收脚本，不要直接回答或编造结果。"
            )
            raw = self._wait_for_tool_result(session_id, "execute_code", prompt)
            self._wait_idle(session_id, timeout=5.0)
            return self._parse_execute_result(raw), self.requests_since(mark)
        finally:
            self._chain_state.set(None)
            self._close_session(session_id)

    def close(self) -> None:
        self._chain_state.set(None)
        if self._bridge_server is not None:
            self._bridge_server.set_backend(None)
        if self._bridge is not None:
            try:
                self._bridge.close()
            except Exception:
                pass
            self._bridge = None
        if self._child is not None:
            try:
                os.killpg(os.getpgid(self._child.pid), signal.SIGTERM)
            except OSError:
                pass
            try:
                self._child.wait(timeout=8)
            except subprocess.TimeoutExpired:
                try:
                    os.killpg(os.getpgid(self._child.pid), signal.SIGKILL)
                except OSError:
                    pass
                try:
                    self._child.wait(timeout=2)
                except subprocess.TimeoutExpired:
                    pass
            self._child = None
        if self._log_file is not None:
            try:
                self._log_file.close()
            except OSError:
                pass
            self._log_file = None
        if self._provider is not None:
            try:
                self._provider.shutdown()
                self._provider.server_close()
            except Exception:
                pass
            self._provider = None
        if self._provider_thread is not None:
            self._provider_thread.join(timeout=2)
            self._provider_thread = None
        if self._bridge_server is not None:
            self._bridge_server.close()
            self._bridge_server = None
        if self._temp_obj is not None:
            try:
                self._temp_obj.cleanup()
            except Exception:
                pass
            self._temp_obj = None

    def __exit__(self, exc_type, exc, tb):
        self.close()
        return False



def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="离线启动 Hermes Webapp 并运行远端黑盒测试")
    parser.add_argument("--python", default=os.environ.get("HERMES_OFFLINE_PYTHON", ""),
                        help="能运行 Hermes Agent 源码的 Python 解释器")
    parser.add_argument("--hermes-source", default=os.environ.get("HERMES_OFFLINE_SOURCE", ""),
                        help="包含 hermes 与 hermes_cli 的 Hermes Agent 源码目录")
    parser.add_argument("--test", action="append", default=[], dest="tests",
                        help="只运行指定测试方法名，可重复；默认运行全部")
    parser.add_argument("--baseline", action="store_true", help="不安装插件，复现原始失败")
    parser.add_argument('--eager', action='store_true', help='关闭工具延迟加载，验证直接调用')
    args = parser.parse_args(argv)
    python = Path(args.python).expanduser()
    source = Path(args.hermes_source).expanduser()
    launcher = source / "hermes"
    if not python.is_file():
        parser.error("请用 --python 或 HERMES_OFFLINE_PYTHON 指定 Hermes 的 Python 解释器")
    if not launcher.is_file():
        parser.error("请用 --hermes-source 或 HERMES_OFFLINE_SOURCE 指定 Hermes Agent 源码目录")

    temp = Path(tempfile.mkdtemp(prefix="remote-blackbox-offline-"))
    profile = temp / ".hermes"
    profile.mkdir()
    dist = temp / "webapp-dist"
    dist.mkdir()
    (dist / "index.html").write_text("<html></html>", encoding="utf-8")
    port = _free_port()
    # Webapp 监听器用 $HERMES_HOME/webapp/session-token 做鉴权（43 位 urlsafe），
    # 不是仅用 HERMES_DASHBOARD_SESSION_TOKEN。预置同名令牌，确保就绪探针和 Bridge
    # 的 ?token= 连接都被接受；用 token_urlsafe(32) 生成以符合该文件的格式校验。
    token = secrets.token_urlsafe(32)
    webapp_auth = profile / "webapp"
    webapp_auth.mkdir(mode=0o700)
    token_file = webapp_auth / "session-token"
    token_file.write_text(token + "\n", encoding="utf-8")
    token_file.chmod(0o600)
    provider = http.server.ThreadingHTTPServer(("127.0.0.1", 0), SyntheticProvider)
    provider_thread = threading.Thread(target=provider.serve_forever, daemon=True)
    provider_thread.start()
    config = f"""_config_version: 59
tools:
  tool_search:
    enabled: '{"off" if args.eager else "auto"}'
model:
  provider: custom
  default: synthetic
  api_mode: chat_completions
  base_url: http://127.0.0.1:{provider.server_port}/v1
  api_key: synthetic-test-only
  context_length: 131072
security:
  # 离线复现不得联网：禁用 Hermes 对新 profile 的默认插件延迟安装（git clone）。
  allow_lazy_installs: false
gateway:
  unmanaged_idle_exit_seconds: 30
webapp:
  enabled: true
  host: 127.0.0.1
  port: {port}
"""
    if not args.baseline:
        from package_remote_phone import package
        package(profile / "plugins" / "hermes-phone")
        config += "plugins:\n  enabled: [hermes-phone]\n"
    (profile / "config.yaml").write_text(config, encoding="utf-8")
    env = dict(os.environ)
    env.update({
        "HOME": str(temp),
        "HERMES_HOME": str(profile),
        "HERMES_NO_UPDATE_CHECK": "1",
        "PYTHONDONTWRITEBYTECODE": "1",
        "HERMES_DASHBOARD_SESSION_TOKEN": token,
        "HERMES_WEBAPP_DIST": str(dist),
        "NO_PROXY": "127.0.0.1,localhost",
        "no_proxy": "127.0.0.1,localhost",
        "LANG": "C.UTF-8",
    })
    log_path = temp / "gateway.log"
    log_file = log_path.open("wb")
    child = subprocess.Popen(
        [str(python), str(launcher), "gateway", "run", "--no-supervise"],
        cwd=str(source),
        env=env,
        stdin=subprocess.DEVNULL,
        stdout=log_file,
        stderr=subprocess.STDOUT,
        start_new_session=True,
    )
    def redact(text: str) -> str:
        return text.replace(token, "[REDACTED]")

    try:
        if not _wait_ready(port, token, child):
            log_file.flush()
            tail = log_path.read_text(encoding="utf-8", errors="replace")[-3000:]
            print("离线 Hermes Gateway 未就绪：", file=sys.stderr)
            print(redact(tail), file=sys.stderr)
            return 2
        test_env = dict(os.environ)
        test_env.update({
            "HERMES_REMOTE_BLACKBOX": "1",
            "HERMES_REMOTE_PHONE_FIXTURE": "1",
            "HERMES_ISOLATED_CATALOG_TEST": "1",
            "HERMES_REMOTE_URL": f"http://127.0.0.1:{port}",
            "HERMES_REMOTE_TOKEN": token,
            "HERMES_REMOTE_RPC_TIMEOUT": "20",
            "HERMES_REMOTE_PROMPT_TIMEOUT": "30",
            "NO_PROXY": "127.0.0.1,localhost",
            "no_proxy": "127.0.0.1,localhost",
            "PYTHONDONTWRITEBYTECODE": "1",
        })
        selected = args.tests or [
            "test_01_phone_tool_definitions_injected_on_remote",
            "test_02_phone_tool_call_returns_real_device_receipt",
            "test_03_phone_tool_switch_configuration",
            "test_04_live_settings_persist_and_redact_secret",
            "test_05_live_delegation_reaches_remote_session",
            "test_06_reconnect_restores_remote_session_and_configuration",
            "test_07_live_delegation_phone_apps_receipt",
            "test_08_catalog_refresh_without_redeploy",
            "test_09_execute_code_hermes_phone_returns_phone_apps_receipt",
            "test_10_execute_code_hermes_phone_disabled_no_receipt",
        ]
        command = [sys.executable, "-B", "-m", "unittest", "-v"]
        command.extend(
            f"tooling.test_remote_blackbox.RemoteBlackboxTests.{name}"
            if "." not in name else name
            for name in selected
        )
        result = subprocess.run(command, cwd=str(ROOT), env=test_env, check=False)
        return int(result.returncode)
    finally:
        try:
            os.killpg(os.getpgid(child.pid), signal.SIGTERM)
        except OSError:
            pass
        try:
            child.wait(timeout=8)
        except subprocess.TimeoutExpired:
            try:
                os.killpg(os.getpgid(child.pid), signal.SIGKILL)
            except OSError:
                pass
        log_file.close()
        provider.shutdown()
        provider.server_close()
        provider_thread.join(timeout=2)
        shutil.rmtree(temp, ignore_errors=True)


if __name__ == "__main__":
    raise SystemExit(main())
