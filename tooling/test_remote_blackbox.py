"""远端 Hermes Webapp 的手动黑盒测试。

默认跳过，不进入 CI、常规测试或构建。设置 ``HERMES_REMOTE_BLACKBOX=1`` 后，
测试通过仓库内真实的 Node Bridge（JSON Lines 公共协议）连接远端 Webapp，检查
Hermes Go 本机行为的远端对齐情况：

* phone 工具定义注入、模型调用和真实手机回执；
* 官方 ``execute_code`` 通过 ``hermes_phone`` 模块往返手机回执，以及禁用 phone 后无法获得回执；
* ``tools.configure`` 对 phone 工具集的开关读写；
* Live 设置持久化/脱敏，以及通过远端会话的语音委托；
* 连接中断后自动重连、会话恢复和配置保留。

远端尚未适配时这些断言会真实失败（RED），测试不伪造失败，也不使用 xfail /
expectedFailure。需要真机回执时请先按 ``docs/design/remote-blackbox-test.md``
准备设备；离线可复现验证可使用本文件的 ``--fake-phone-host`` 夹具，但那只能
验证链路和断言，不能替代真机验收。
"""

from __future__ import annotations

import json
import os
import secrets
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Callable
from urllib.parse import parse_qsl, urlencode, urlsplit, urlunsplit

ROOT = Path(__file__).resolve().parent.parent
PLUGIN_MANIFEST = ROOT / "tools" / "hermes_plugin" / "plugin.yaml"
DEFAULT_BRIDGE = ROOT / "bridge" / "dist" / "bridge.cjs"


def _flag(name: str) -> bool:
    return os.environ.get(name, "").strip().lower() in {"1", "true", "yes", "on"}


OPT_IN = _flag("HERMES_REMOTE_BLACKBOX")


class Redactor:
    """只用于测试日志和错误文本；不修改真实请求内容。"""

    def __init__(self) -> None:
        self._values: list[str] = []

    def add(self, value: str | None) -> None:
        if value and value not in self._values:
            self._values.append(value)

    def text(self, value: str) -> str:
        out = value
        for secret in self._values:
            if secret:
                out = out.replace(secret, "[REDACTED]")
        return out

    def value(self, value: Any) -> Any:
        if isinstance(value, str):
            return self.text(value)
        if isinstance(value, list):
            return [self.value(item) for item in value]
        if isinstance(value, dict):
            return {key: self.value(item) for key, item in value.items()}
        return value


def _build_ws_url(base: str, token: str) -> str:
    """与 App 的 remote 连接一致：http(s)->ws(s)，补 /api/ws，token 放 query。"""
    parsed = urlsplit(base.strip())
    scheme = {"http": "ws", "https": "wss", "ws": "ws", "wss": "wss"}.get(parsed.scheme.lower())
    if scheme is None or not parsed.hostname:
        raise RuntimeError("HERMES_REMOTE_URL 必须是 http(s) 或 ws(s) 地址")
    path = parsed.path
    if not path or path == "/":
        path = "/api/ws"
    elif not path.endswith("/api/ws"):
        path = (path.rstrip("/") + "/api/ws")
    query = parse_qsl(parsed.query, keep_blank_values=True)
    if token and not any(key == "token" for key, _ in query):
        query.append(("token", token))
    return urlunsplit((scheme, parsed.netloc, path, urlencode(query), ""))


def _read_manifest_tools(manifest: Path | None = None) -> set[str]:
    """与 APK 安装时生成的实际清单比对；空清单或缺 phone_apps 直接失败。"""
    path = manifest or PLUGIN_MANIFEST
    try:
        text = path.read_text(encoding="utf-8")
        if manifest is None:
            sys.path.insert(0, str(ROOT / 'tools'))
            try:
                from hermes_plugin import render_manifest
                text = render_manifest(text)
            finally:
                sys.path.pop(0)
        lines = text.splitlines()
    except OSError as error:
        raise AssertionError(f"无法读取工具清单 {path}：{error}") from None
    start = next((index for index, line in enumerate(lines) if line.strip() == "provides_tools:"), None)
    if start is None:
        raise AssertionError(f"{path} 缺少 provides_tools 列表")
    names: set[str] = set()
    for line in lines[start + 1 :]:
        text = line.strip()
        if not text:
            continue
        if not text.startswith("- "):
            break
        name = text[2:].strip()
        if name:
            names.add(name)
    if not names:
        raise AssertionError(f"{path} 的 provides_tools 解析为空")
    if "phone_apps" not in names:
        raise AssertionError(f"{path} 的 provides_tools 遗漏 phone_apps")
    return names


class BridgeCallError(RuntimeError):
    def __init__(self, code: str, message: str, data: Any = None) -> None:
        super().__init__(f"{code}: {message}")
        self.code = code
        self.message = message
        self.data = data


class BridgeProcess:
    """驱动真实 Node Bridge 的 JSON Lines 协议，不绕过公开接口。"""

    def __init__(self, home: Path, extra_env: dict[str, str], redactor: Redactor) -> None:
        entry = Path(os.environ.get("HERMES_BRIDGE_ENTRY", str(DEFAULT_BRIDGE)))
        if not entry.is_file():
            raise RuntimeError(
                f"缺少 Bridge 产物 {entry}；请先执行 "
                "`npm ci --prefix bridge && npm run build --prefix bridge`"
            )
        node = os.environ.get("HERMES_NODE", "node")
        env = dict(os.environ)
        env["HOME"] = str(home)
        env.update(extra_env)
        self._redactor = redactor
        self._proc = subprocess.Popen(
            [node, str(entry)],
            cwd=str(ROOT / "bridge"),
            env=env,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            bufsize=1,
        )
        self._condition = threading.Condition()
        self._messages: list[dict[str, Any]] = []
        self._stderr: list[str] = []
        self._next_id = 0
        self._closed = False
        self._threads = [
            threading.Thread(target=self._read_stdout, daemon=True),
            threading.Thread(target=self._read_stderr, daemon=True),
        ]
        for thread in self._threads:
            thread.start()

    def _read_stdout(self) -> None:
        assert self._proc.stdout is not None
        try:
            for line in self._proc.stdout:
                if not line.strip():
                    continue
                try:
                    message = json.loads(line)
                except json.JSONDecodeError:
                    message = {"type": "error", "error": {"code": "NON_JSON", "message": "bridge stdout 非 JSON"}}
                with self._condition:
                    self._messages.append(message)
                    self._condition.notify_all()
        finally:
            with self._condition:
                self._condition.notify_all()

    def _read_stderr(self) -> None:
        assert self._proc.stderr is not None
        for line in self._proc.stderr:
            with self._condition:
                self._stderr.append(line.rstrip("\r\n"))
                if len(self._stderr) > 400:
                    del self._stderr[:200]
                self._condition.notify_all()

    def alive(self) -> bool:
        return self._proc.poll() is None and not self._closed

    def wait_for(self, predicate: Callable[[dict[str, Any]], bool], *, label: str, since: int = 0,
                 timeout: float = 30.0) -> dict[str, Any]:
        deadline = time.monotonic() + timeout
        with self._condition:
            while True:
                for message in self._messages[since:]:
                    if predicate(message):
                        return message
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    tail = "\n".join(self._redactor.text(line) for line in self._stderr[-30:])
                    raise AssertionError(
                        f"等待 {label} 超时（{timeout:.1f}s）\nbridge stderr 尾部（已脱敏）：\n{tail}"
                    )
                if self._proc.poll() is not None and not self._messages[since:]:
                    tail = "\n".join(self._redactor.text(line) for line in self._stderr[-30:])
                    raise AssertionError(f"Bridge 提前退出（code={self._proc.returncode}）\n{tail}")
                self._condition.wait(min(remaining, 0.25))

    def mark(self) -> int:
        with self._condition:
            return len(self._messages)

    def messages_since(self, mark: int) -> list[dict[str, Any]]:
        with self._condition:
            return list(self._messages[mark:])

    def all_messages(self) -> list[dict[str, Any]]:
        with self._condition:
            return list(self._messages)

    def call(self, method: str, params: dict[str, Any] | None = None, *, timeout: float = 45.0) -> Any:
        with self._condition:
            self._next_id += 1
            request_id = f"remote-blackbox-{self._next_id}"
        frame = {"type": "call", "id": request_id, "method": method, "params": params or {}}
        try:
            assert self._proc.stdin is not None
            self._proc.stdin.write(json.dumps(frame, ensure_ascii=False, separators=(",", ":")) + "\n")
            self._proc.stdin.flush()
        except (BrokenPipeError, OSError) as error:
            raise AssertionError(f"Bridge 管道不可用：{self._redactor.text(str(error))}") from None
        message = self.wait_for(
            lambda item: item.get("id") == request_id and item.get("type") in {"result", "error"},
            label=f"{method} 响应",
            timeout=timeout,
        )
        if message.get("type") == "error":
            error = message.get("error") or {}
            raise BridgeCallError(
                str(error.get("code") or "ERROR"),
                self._redactor.text(str(error.get("message") or "")),
                self._redactor.value(error.get("data")),
            )
        return message.get("result")

    def wait_event(self, event: str, predicate: Callable[[dict[str, Any]], bool] | None = None, *,
                   since: int = 0, timeout: float = 30.0, label: str | None = None) -> dict[str, Any]:
        def matches(message: dict[str, Any]) -> bool:
            if message.get("type") != "event" or message.get("event") != event:
                return False
            if predicate is None:
                return True
            data = message.get("data")
            return isinstance(data, dict) and predicate(data)

        message = self.wait_for(matches, label=label or f"事件 {event}", since=since, timeout=timeout)
        return message.get("data") or {}

    def assert_no_secret(self, secret: str) -> None:
        if not secret:
            return
        with self._condition:
            raw_out = json.dumps(self._messages, ensure_ascii=False)
            raw_err = "\n".join(self._stderr)
        # 断言消息里绝不带出密钥原文。
        if secret in raw_out or secret in raw_err:
            raise AssertionError("凭据泄露到 Bridge 输出/事件中（原文已隐藏）")

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        try:
            if self._proc.stdin is not None:
                self._proc.stdin.close()
        except OSError:
            pass
        try:
            self._proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            self._proc.kill()
            try:
                self._proc.wait(timeout=2)
            except subprocess.TimeoutExpired:
                pass
        for thread in self._threads:
            thread.join(timeout=1)
        for stream in (self._proc.stdin, self._proc.stdout, self._proc.stderr):
            if stream is not None:
                try:
                    stream.close()
                except OSError:
                    pass


class FakeRealtimeServer:
    """离线验证 Live 配置/委托的最小 OpenAI 兼容 Realtime HTTP 端点。"""

    def __init__(self) -> None:
        self.requests: list[dict[str, Any]] = []
        self._lock = threading.Lock()
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
                return

            def do_POST(self) -> None:  # noqa: N802
                length = int(self.headers.get("Content-Length") or "0")
                body = self.rfile.read(length).decode("utf-8", "replace")
                with outer._lock:
                    outer.requests.append({
                        "path": self.path,
                        "headers": {key.lower(): value for key, value in self.headers.items()},
                        "body": body,
                    })
                if self.path == "/v1/realtime/calls":
                    payload = (
                        "v=0\r\n"
                        "o=- 1 1 IN IP4 127.0.0.1\r\n"
                        "s=blackbox-answer\r\n"
                    )
                    self.send_response(201)
                    self.send_header("Content-Type", "application/sdp")
                    self.send_header("Location", "/v1/realtime/calls/call_blackbox_1")
                    self.end_headers()
                    self.wfile.write(payload.encode("utf-8"))
                    return
                if self.path == "/v1/realtime/calls/call_blackbox_1/hangup":
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.end_headers()
                    self.wfile.write(b'{"ok":true}')
                    return
                self.send_response(404)
                self.end_headers()

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = int(self.server.server_address[1])
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)

    def start(self) -> None:
        self.thread.start()

    def close(self) -> None:
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2)


class FakePhoneBridgeServer:
    """离线验证用手机桥接协议对端；不用于真机回执结论。"""

    def __init__(self) -> None:
        self.token = secrets.token_hex(16)
        self.requests: list[dict[str, Any]] = []
        self._stop = threading.Event()
        self._server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self._server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self._server.bind(("127.0.0.1", 0))
        self.port = int(self._server.getsockname()[1])
        self._server.listen(4)
        self._server.settimeout(0.2)
        self._thread = threading.Thread(target=self._accept_loop, daemon=True)
        self._thread.start()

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
                self.requests.append(request)
                method = request.get("method")
                if method == "hermes-go/phone-run-end":
                    result: Any = {}
                elif method == "tools/call":
                    name = (request.get("params") or {}).get("name")
                    if name != "apps":
                        result = {
                            "content": [{"type": "text", "text": "离线夹具未实现该工具"}],
                            "isError": True,
                        }
                    else:
                        result = {
                            "content": [{
                                "type": "text",
                                "text": (
                                    "共 2 个应用（名称 · 包名）：\n"
                                    "设置 · com.android.settings\n"
                                    "示例 · com.example.fixture"
                                ),
                            }],
                            "isError": False,
                        }
                else:
                    result = {}
                response = {"jsonrpc": "2.0", "id": request.get("id"), "result": result}
                conn.sendall((json.dumps(response, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8"))
        except OSError:
            pass
        finally:
            try:
                reader.close()
                conn.close()
            except OSError:
                pass

    def close(self) -> None:
        self._stop.set()
        try:
            self._server.close()
        except OSError:
            pass
        self._thread.join(timeout=2)


class TcpDropProxy:
    """把 Bridge 的明文 ws/http 隧道到远端，并可按需断开以验证重连。

    只转发 TCP 字节，不解析、不记录请求；如果远端是 https/wss，上游使用 TLS。
    """

    def __init__(self, target_ws_url: str, redactor: Redactor) -> None:
        self.redactor = redactor
        self._target = urlsplit(target_ws_url)
        tls = self._target.scheme == "wss"
        port = self._target.port or (443 if tls else 80)
        self._tls = tls
        self._host = self._target.hostname or ""
        self._port = port
        self._stop = threading.Event()
        self._lock = threading.Lock()
        self._sockets: list[socket.socket] = []
        self._server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self._server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self._server.bind(("127.0.0.1", 0))
        self._listen_port = int(self._server.getsockname()[1])
        self._server.listen(8)
        self._server.settimeout(0.2)
        self._accept_thread = threading.Thread(target=self._accept_loop, daemon=True)
        self._accept_thread.start()

    def local_ws_url(self) -> str:
        query = self._target.query
        path = self._target.path or "/"
        return urlunsplit(("ws", f"127.0.0.1:{self._listen_port}", path, query, ""))

    def _track(self, sock: socket.socket) -> None:
        with self._lock:
            self._sockets.append(sock)

    def _accept_loop(self) -> None:
        while not self._stop.is_set():
            try:
                client, _ = self._server.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            try:
                raw = socket.create_connection((self._host, self._port), timeout=8)
                if self._tls:
                    context = ssl.create_default_context()
                    upstream = context.wrap_socket(raw, server_hostname=self._host)
                else:
                    upstream = raw
            except OSError:
                try:
                    client.close()
                except OSError:
                    pass
                continue
            self._track(client)
            self._track(upstream)
            threading.Thread(target=self._pipe, args=(client, upstream), daemon=True).start()
            threading.Thread(target=self._pipe, args=(upstream, client), daemon=True).start()

    @staticmethod
    def _pipe(source: socket.socket, dest: socket.socket) -> None:
        try:
            while True:
                chunk = source.recv(65536)
                if not chunk:
                    break
                dest.sendall(chunk)
        except OSError:
            pass
        finally:
            for sock in (source, dest):
                try:
                    sock.close()
                except OSError:
                    pass

    def drop_all(self) -> None:
        with self._lock:
            sockets = list(self._sockets)
            self._sockets.clear()
        for sock in sockets:
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                sock.close()
            except OSError:
                pass

    def close(self) -> None:
        self._stop.set()
        self.drop_all()
        try:
            self._server.close()
        except OSError:
            pass
        self._accept_thread.join(timeout=2)


def _fixture_apps_text() -> str:
    return (
        "共 2 个应用（名称 · 包名）：\n"
        "设置 · com.android.settings\n"
        "示例 · com.example.fixture"
    )


def _fake_phone_host() -> int:
    """HERMES_DEVICE_COMMAND 模式的离线 Flutter/手机夹具宿主。"""
    line = sys.stdin.readline()
    try:
        request = json.loads(line)
    except json.JSONDecodeError:
        return 2
    name = request.get("name")
    if name == "apps":
        payload = {
            "success": True,
            "data": {
                "text": _fixture_apps_text(),
                "apps": [
                    {"name": "设置", "package": "com.android.settings"},
                    {"name": "示例", "package": "com.example.fixture"},
                ],
                "total": 2,
                "limit": 100,
                "offset": 0,
                "has_more": False,
            },
        }
    else:
        payload = {
            "success": False,
            "error": {
                "code": "UNSUPPORTED",
                "message": "离线手机夹具只实现 apps",
                "effect": "none",
            },
        }
    print(json.dumps(payload, ensure_ascii=False, separators=(",", ":")), flush=True)
    return 0


@unittest.skipUnless(
    OPT_IN,
    "手动远端黑盒测试默认跳过：需要设置 HERMES_REMOTE_BLACKBOX=1、"
    "HERMES_REMOTE_URL、HERMES_REMOTE_TOKEN，说明见 docs/design/remote-blackbox-test.md",
)
class RemoteBlackboxTests(unittest.TestCase):
    maxDiff = None

    def setUp(self) -> None:
        self.redactor = Redactor()
        self.base_url = os.environ.get("HERMES_REMOTE_URL", "").strip()
        token = os.environ.get("HERMES_REMOTE_TOKEN", "").strip()
        if not self.base_url:
            raise RuntimeError("缺少 HERMES_REMOTE_URL")
        parsed = urlsplit(self.base_url)
        url_token = dict(parse_qsl(parsed.query, keep_blank_values=True)).get("token")
        if url_token:
            self.redactor.add(url_token)
        if token:
            self.redactor.add(token)
        elif url_token:
            token = url_token
        else:
            raise RuntimeError("缺少 HERMES_REMOTE_TOKEN")
        self.token = token
        self.ws_url = _build_ws_url(self.base_url, token)
        self.redactor.add(dict(parse_qsl(urlsplit(self.ws_url).query)).get("token"))
        self.profile = os.environ.get("HERMES_REMOTE_PROFILE", "default").strip() or "default"
        self.rpc_timeout = float(os.environ.get("HERMES_REMOTE_RPC_TIMEOUT", "45") or "45")
        self.prompt_timeout = float(os.environ.get("HERMES_REMOTE_PROMPT_TIMEOUT", "180") or "180")
        self.phone_prompt = os.environ.get(
            "HERMES_REMOTE_PROMPT",
            "请只调用 phone_apps 工具查询手机应用列表，不要打开任何应用，不要直接回答或编造结果。",
        )
        self.execute_code_prompt = os.environ.get(
            "HERMES_REMOTE_EXECUTE_CODE_PROMPT",
            "请只调用 execute_code 工具运行以下 Python 代码，并把工具回执原样返回，不要直接回答或编造结果：\n"
            "from hermes_phone import phone; print(phone.apps())",
        )
        self.home = Path(tempfile.mkdtemp(prefix="hermes-remote-blackbox-"))
        self.addCleanup(shutil.rmtree, self.home, True)

        extra_env = {"PYTHONPATH": os.pathsep.join(filter(None, [str(ROOT / 'tools'), os.getenv('PYTHONPATH')]))}
        if _flag("HERMES_REMOTE_PHONE_FIXTURE"):
            # 只有客户端可以读到假桥的令牌；必须经过真实的反向 RPC。
            self._fake_phone_bridge = FakePhoneBridgeServer()
            self.addCleanup(self._fake_phone_bridge.close)
            config = self.home / "phone-bridge.json"
            config.write_text(
                json.dumps(
                    {
                        "v": 1,
                        "tcpPort": self._fake_phone_bridge.port,
                        "token": self._fake_phone_bridge.token,
                    },
                    separators=(",", ":"),
                ),
                encoding="utf-8",
            )
            extra_env["HERMES_PHONE_BRIDGE_CONFIG"] = str(config)
            extra_env["HERMES_DEVICE_COMMAND"] = ""
            self.redactor.add(self._fake_phone_bridge.token)

        self.bridge = BridgeProcess(self.home, extra_env, self.redactor)
        self.addCleanup(self._close_bridge)
        self.bridge.wait_for(
            lambda item: item.get("type") == "event" and item.get("event") == "bridge.ready",
            label="bridge.ready",
            timeout=15,
        )
        self._connect()
        try:
            created = self.desktop_request("session.create", {"source": "gui"})
            session_id = created.get("session_id")
            if not session_id:
                session_id = ((created.get("desktopState") or {}).get("session_id"))
            if not isinstance(session_id, str) or not session_id:
                raise AssertionError("session.create 未返回 session_id")
            self.session_id = session_id
        except Exception:
            self._close_bridge()
            raise

    def tearDown(self) -> None:
        session_id = getattr(self, "session_id", None)
        if session_id and self.bridge.alive():
            try:
                self.desktop_request("session.close", {"session_id": session_id}, timeout=8)
            except Exception:
                pass
            try:
                self.desktop_request("session.delete", {"session_id": session_id}, timeout=8)
            except Exception:
                pass

    def _close_bridge(self) -> None:
        bridge = getattr(self, "bridge", None)
        if bridge is not None:
            try:
                bridge.close()
            finally:
                self.bridge = None

    def _connect_params(self, url: str | None = None) -> dict[str, Any]:
        return {
            "mode": "direct",
            "url": url or self.ws_url,
            "protocols": [],
            "profileId": self.profile,
            "instanceId": "hermes-go-remote-blackbox",
            "timeoutMs": int(max(5.0, self.rpc_timeout) * 1000),
        }

    def _connect(self, url: str | None = None) -> dict[str, Any]:
        result = self.bridge.call("connect", self._connect_params(url), timeout=self.rpc_timeout + 10)
        if not isinstance(result, dict) or result.get("connected") is not True:
            raise AssertionError(f"远端连接失败：{self.redactor.value(result)}")
        if result.get("canonical") is not True:
            raise AssertionError("远端连接不是 canonical Gateway")
        return result

    def desktop_request(self, method: str, params: dict[str, Any] | None = None, *,
                        timeout: float | None = None) -> Any:
        return self.bridge.call(
            "desktop.request",
            {"method": method, "params": params or {}},
            timeout=timeout if timeout is not None else self.rpc_timeout,
        )

    def state(self, session_id: str | None = None) -> dict[str, Any] | None:
        result = self.bridge.call("desktop.state", {"session_id": session_id or self.session_id})
        return result if isinstance(result, dict) else None

    def tools(self, session_id: str | None = None) -> list[dict[str, Any]]:
        result = self.desktop_request("tools.list", {"session_id": session_id or self.session_id})
        toolsets = result.get("toolsets") if isinstance(result, dict) else None
        self.assertIsInstance(toolsets, list, "tools.list 缺少 toolsets")
        return toolsets

    def toolset(self, name: str, session_id: str | None = None) -> dict[str, Any] | None:
        for row in self.tools(session_id):
            if isinstance(row, dict) and row.get("name") == name:
                return row
        return None

    def tools_show(self, session_id: str | None = None) -> dict[str, Any]:
        result = self.desktop_request("tools.show", {"session_id": session_id or self.session_id})
        self.assertIsInstance(result, dict, "tools.show 返回无效")
        return result

    def _poll_state(self, predicate: Callable[[dict[str, Any]], bool], *, timeout: float,
                    label: str) -> dict[str, Any]:
        deadline = time.monotonic() + timeout
        last: dict[str, Any] | None = None
        while True:
            try:
                snapshot = self.state()
            except BridgeCallError as error:
                if error.code in {"NOT_CONNECTED", "STALE_CONNECTION", "DISCONNECTED"}:
                    snapshot = None
                else:
                    raise
            if isinstance(snapshot, dict):
                last = snapshot
                if predicate(snapshot):
                    return snapshot
            if time.monotonic() >= deadline:
                state = (last or {}).get("state") if isinstance(last, dict) else None
                summary = {
                    "busy": state.get("busy") if isinstance(state, dict) else None,
                    "messages": len(state.get("messages") or []) if isinstance(state, dict) else None,
                    "error": state.get("error") if isinstance(state, dict) else None,
                }
                raise AssertionError(f"等待 {label} 超时（{timeout:.1f}s），当前状态摘要：{summary}")
            time.sleep(0.4)

    @staticmethod
    def _parts(snapshot: dict[str, Any]) -> list[dict[str, Any]]:
        state = snapshot.get("state") if isinstance(snapshot, dict) else None
        messages = state.get("messages") if isinstance(state, dict) else None
        parts: list[dict[str, Any]] = []
        if isinstance(messages, list):
            for message in messages:
                if isinstance(message, dict) and isinstance(message.get("parts"), list):
                    parts.extend(part for part in message["parts"] if isinstance(part, dict))
        return parts

    @staticmethod
    def _assistant_texts(snapshot: dict[str, Any]) -> list[str]:
        state = snapshot.get("state") if isinstance(snapshot, dict) else None
        messages = state.get("messages") if isinstance(state, dict) else None
        texts: list[str] = []
        if not isinstance(messages, list):
            return texts
        for message in messages:
            if not isinstance(message, dict) or message.get("role") != "assistant":
                continue
            for part in message.get("parts") or []:
                if isinstance(part, dict) and part.get("type") == "text" and isinstance(part.get("text"), str):
                    texts.append(part["text"])
        return texts

    def _require_phone_tools(self, session_id: str | None = None) -> dict[str, Any]:
        _read_manifest_tools()
        phone = self.toolset("phone", session_id)
        self.assertIsNotNone(
            phone,
            "TODO(远端适配): 远端 tools.list 未注入 phone 工具集；"
            "远端 Webapp 尚未接入 Hermes Go 手机工具，按本机行为应提供 plugin.yaml 声明的 phone_* 工具。",
        )
        assert phone is not None
        self.assertTrue(phone.get("enabled"), "phone 工具集应默认启用")
        return phone

    def _assert_phone_apps_receipt(self, raw_result: Any) -> dict[str, Any]:
        if isinstance(raw_result, str):
            try:
                payload = json.loads(raw_result)
            except json.JSONDecodeError:
                self.fail("TODO(远端适配): phone_apps 工具结果不是 Hermes 工具 JSON 回执")
        elif isinstance(raw_result, dict):
            payload = raw_result
        else:
            self.fail(f"phone_apps 工具结果类型异常：{type(raw_result).__name__}")
        self.assertIsInstance(payload, dict)
        assert isinstance(payload, dict)
        self.assertIs(payload.get("success"), True, "phone_apps 工具调用未成功，未拿到真实手机回执")
        data = payload.get("data")
        self.assertIsInstance(data, dict, "phone_apps 回执缺少 data 对象")
        assert isinstance(data, dict)
        text = data.get("text")
        self.assertIsInstance(text, str)
        self.assertTrue(str(text).strip(), "phone_apps 回执缺少设备原文")
        apps = data.get("apps")
        self.assertIsInstance(apps, list, "phone_apps 回执缺少解析后的应用列表")
        self.assertTrue(apps, "phone_apps 回执为空，不能证明读到了真实手机")
        for item in apps:
            self.assertIsInstance(item, dict)
            self.assertTrue(str(item.get("name") or "").strip())
            package = str(item.get("package") or "").strip()
            self.assertIn(".", package, "应用包名不像真实 Android 包名")
        if _flag("HERMES_REMOTE_PHONE_FIXTURE"):
            self.assertIn("com.example.fixture", {item["package"] for item in apps})
            calls = [r for r in self._fake_phone_bridge.requests if r.get("method") == "tools/call"]
            self.assertEqual([r["params"]["name"] for r in calls], ["apps"])
            self.assertEqual(calls[0]["params"]["_meta"]["hermes-go/phone-caller"]["sessionId"], self.session_id)
            self.bridge.assert_no_secret(self._fake_phone_bridge.token)
        else:
            self.assertNotIn(
                "com.example.fixture",
                {str(item.get("package")) for item in apps if isinstance(item, dict)},
                "收到离线夹具包名；真机模式没有连到真实手机",
            )
        return data

    def _start_fake_live(self) -> dict[str, Any]:
        """复用同一套自定义 Realtime 建连、SDP 与 multipart 校验。"""
        fake_realtime = FakeRealtimeServer()
        fake_realtime.start()
        self.addCleanup(fake_realtime.close)
        secret = f"sk-remote-live-{secrets.token_hex(12)}"
        self.redactor.add(secret)
        self.bridge.call(
            "desktop.live.settings.set",
            {
                "provider": "openai",
                "baseUrl": f"http://127.0.0.1:{fake_realtime.port}/v1",
                "model": "remote-blackbox-model",
                "voice": "remote-blackbox-voice",
                "apiKey": secret,
            },
        )
        mark = self.bridge.mark()
        start = self.bridge.call("desktop.live.start", {"session_id": self.session_id})
        self.assertIsInstance(start, dict)
        call_id = str(start.get("callId") or "")
        self.assertTrue(call_id)

        opened = self.bridge.wait_event(
            "desktop.live.media",
            lambda data: data.get("callId") == call_id and data.get("op") == "open",
            since=mark,
        )
        self.assertEqual(opened.get("callId"), call_id)
        self.bridge.call(
            "desktop.live.signal",
            {
                "type": "offer",
                "callId": call_id,
                "sdp": "v=0\r\no=offer\r\ns=blackbox\r\n",
            },
        )
        answer = self.bridge.wait_event(
            "desktop.live.media",
            lambda data: data.get("callId") == call_id and data.get("op") == "answer",
            since=mark,
        )
        self.assertTrue(str(answer.get("sdp") or "").endswith("\r\n"), "Live SDP answer 需保留尾部 CRLF")
        self.assertEqual(len(fake_realtime.requests), 1)
        request = fake_realtime.requests[0]
        self.assertEqual(request["path"], "/v1/realtime/calls")
        self.assertTrue(
            request["headers"].get("authorization") == f"Bearer {secret}",
            "Live 建连请求未携带 Bearer 密钥",
        )
        self.assertRegex(
            request["headers"].get("content-type", ""),
            r"^multipart/form-data; boundary=",
            "Live 建连请求必须是 typed multipart",
        )
        body = request["body"]
        self.assertIn("v=0\r\no=offer\r\ns=blackbox\r\n", body)
        self.assertIn('name="session"', body)
        session_part = body.split('name="session"', 1)[1]
        session_start = session_part.find("{")
        self.assertGreaterEqual(session_start, 0, "session multipart 字段缺少 JSON")
        try:
            session, _ = json.JSONDecoder().raw_decode(session_part[session_start:])
        except json.JSONDecodeError:
            self.fail("session multipart 字段不是有效 JSON")
        self.assertIsInstance(session, dict)
        assert isinstance(session, dict)
        self.assertEqual(session.get("type"), "realtime")
        self.assertEqual(session.get("model"), "remote-blackbox-model")
        audio = session.get("audio")
        self.assertIsInstance(audio, dict)
        assert isinstance(audio, dict)
        output_config = audio.get("output")
        self.assertIsInstance(output_config, dict)
        assert isinstance(output_config, dict)
        self.assertEqual(output_config.get("voice"), "remote-blackbox-voice")
        tools = session.get("tools")
        self.assertIsInstance(tools, list)
        delegate_tool = next(
            (item for item in tools or [] if isinstance(item, dict) and item.get("name") == "hermes_delegate"),
            None,
        )
        self.assertIsNotNone(delegate_tool, "Live session tools 缺少 hermes_delegate")
        assert delegate_tool is not None
        self.assertEqual((delegate_tool.get("parameters") or {}).get("required"), ["request"])
        self.assertIn("hermes_delegate", body)
        self.assertFalse(secret in body, "Live 建连请求体泄露了密钥")

        self.bridge.call("desktop.live.signal", {"type": "answered", "callId": call_id})
        self.bridge.call("desktop.live.signal", {"type": "open", "callId": call_id})

        def signal_message(frame: dict[str, Any]) -> Any:
            return self.bridge.call(
                "desktop.live.signal",
                {
                    "type": "message",
                    "callId": call_id,
                    "text": json.dumps(frame, ensure_ascii=False, separators=(",", ":")),
                },
            )

        return {
            "fake_realtime": fake_realtime,
            "secret": secret,
            "call_id": call_id,
            "mark": mark,
            "signal_message": signal_message,
        }

    # ------------------------------------------------------------------ tests

    def test_01_phone_tool_definitions_injected_on_remote(self) -> None:
        expected = _read_manifest_tools()
        phone = self._require_phone_tools()
        listed = set(phone.get("tools") or [])
        self.assertEqual(
            listed,
            expected,
            "TODO(远端适配): 远端 phone 工具定义与 Hermes Go 本机插件不一致",
        )
        show = self.tools_show()
        sections = show.get("sections") or []
        phone_section = next(
            (row for row in sections if isinstance(row, dict) and row.get("name") == "phone"),
            None,
        )
        self.assertIsNotNone(phone_section, "tools.show 缺少 phone 分组")
        assert phone_section is not None
        shown = {item.get("name") for item in phone_section.get("tools") or [] if isinstance(item, dict)}
        self.assertEqual(shown, expected)
        self.assertNotIn("phone_diagnostics", shown)

    @unittest.skipUnless(_flag('HERMES_ISOLATED_CATALOG_TEST'), '仅临时 Gateway 可替换工具清单')
    def test_08_catalog_refresh_without_redeploy(self) -> None:
        original = self._require_phone_tools()
        expected = set(original['tools'])
        probe = {'name': 'phone_catalog_probe', 'description': '测试新增工具',
                 'parameters': {'type': 'object', 'properties': {}}}
        def sync(tools):
            return self.desktop_request('plugin.hermes-phone.catalog', {'tools': tools})

        self.assertNotIn(probe['name'], expected)
        self.assertEqual(sync([probe])['count'], 1)
        self.assertEqual(self._require_phone_tools()['tools'], [probe['name']])
        # 新会话取得当前工具集，随后同一个会话应能读到描述更新。
        self.session_id = self.desktop_request('session.create', {'source': 'gui'})['session_id']
        initial = next(group for group in self.tools_show()['sections'] if group['name'] == 'phone')
        self.assertEqual(initial['tools'][0]['description'], probe['description'])
        updated = {**probe, 'description': '测试更新工具描述'}
        self.assertEqual(sync([updated])['count'], 1)
        group = next(group for group in self.tools_show()['sections'] if group['name'] == 'phone')
        self.assertEqual(group['tools'][0]['description'], updated['description'])
        with self.assertRaises(BridgeCallError):
            sync([{**probe, 'name': 'terminal'}])
        with self.assertRaises(BridgeCallError):
            sync([probe, probe])
        self.assertEqual(self._require_phone_tools()['tools'], [probe['name']])
        self.assertEqual(sync([])['count'], 0)
        self.assertFalse((self.toolset('phone') or {}).get('tools'))
        self.bridge.call('disconnect', {})
        # 下一次连接必须从客户端注册表恢复真实清单。
        self._connect()
        self.session_id = self.desktop_request('session.create', {'source': 'gui'})['session_id']
        self.assertEqual(set(self._require_phone_tools()['tools']), expected)

    def test_02_phone_tool_call_returns_real_device_receipt(self) -> None:
        self._check_phone_prompt()

    def _check_phone_prompt(self) -> None:
        expected = _read_manifest_tools()
        self.assertIn("phone_apps", expected)
        phone = self._require_phone_tools()
        self.assertIn("phone_apps", set(phone.get("tools") or []))
        submission_id = f"remote-blackbox-{uuid.uuid4()}"
        self.desktop_request(
            "prompt.submit",
            {
                "session_id": self.session_id,
                "submission_id": submission_id,
                "text": self.phone_prompt,
            },
            timeout=self.prompt_timeout,
        )

        mark_seen_busy = {"value": False}
        deadline = time.monotonic() + self.prompt_timeout
        tool_part: dict[str, Any] | None = None
        last_snapshot: dict[str, Any] | None = None
        while time.monotonic() < deadline:
            snapshot = self.state()
            if not isinstance(snapshot, dict):
                time.sleep(0.4)
                continue
            last_snapshot = snapshot
            state = snapshot.get("state") or {}
            if isinstance(state, dict) and state.get("busy") is True:
                mark_seen_busy["value"] = True
            for part in self._parts(snapshot):
                if part.get("type") != "tool-call" or part.get("toolName") != "phone_apps":
                    continue
                if part.get("result") is not None:
                    tool_part = part
                    break
            if tool_part is not None:
                break
            if mark_seen_busy["value"] and isinstance(state, dict) and state.get("busy") is False:
                # 回合已结束但没有任何 phone_apps 结果，给最终事件一点落盘时间。
                time.sleep(0.6)
                snapshot = self.state()
                if isinstance(snapshot, dict):
                    last_snapshot = snapshot
                    for part in self._parts(snapshot):
                        if part.get("type") == "tool-call" and part.get("toolName") == "phone_apps" \
                                and part.get("result") is not None:
                            tool_part = part
                            break
                if tool_part is not None:
                    break
                observed = sorted({
                    str(part.get("toolName"))
                    for part in self._parts(snapshot or {})
                    if part.get("type") == "tool-call"
                })
                raise AssertionError(
                    "TODO(远端适配): 远端模型回合已结束，但没有 phone_apps 工具调用/回执；"
                    f"观察到的工具调用={observed}。"
                    "请确认远端模型会调用工具，并确认远端已注入手机工具。"
                )
            time.sleep(0.4)
        if tool_part is None:
            observed = sorted({
                str(part.get("toolName"))
                for part in self._parts(last_snapshot or {})
                if part.get("type") == "tool-call"
            })
            raise AssertionError(
                f"等待 phone_apps 工具调用回执超时（{self.prompt_timeout:.1f}s），"
                f"观察到的工具调用={observed}"
            )

        self._assert_phone_apps_receipt(tool_part.get("result"))

    def _wait_for_tool_result(self, tool_name: str, prompt: str) -> Any:
        submission_id = f"remote-blackbox-{uuid.uuid4()}"
        self.desktop_request(
            "prompt.submit",
            {
                "session_id": self.session_id,
                "submission_id": submission_id,
                "text": prompt,
            },
            timeout=self.prompt_timeout,
        )
        deadline = time.monotonic() + self.prompt_timeout
        saw_busy = False
        last_snapshot: dict[str, Any] | None = None
        while time.monotonic() < deadline:
            snapshot = self.state()
            if not isinstance(snapshot, dict):
                time.sleep(0.4)
                continue
            last_snapshot = snapshot
            state = snapshot.get("state") or {}
            if isinstance(state, dict) and state.get("busy") is True:
                saw_busy = True
            for part in self._parts(snapshot):
                if part.get("type") == "tool-call" and part.get("toolName") == tool_name \
                        and part.get("result") is not None:
                    return part.get("result")
            if saw_busy and isinstance(state, dict) and state.get("busy") is False:
                time.sleep(0.6)
                snapshot = self.state()
                if isinstance(snapshot, dict):
                    last_snapshot = snapshot
                    for part in self._parts(snapshot):
                        if part.get("type") == "tool-call" and part.get("toolName") == tool_name \
                                and part.get("result") is not None:
                            return part.get("result")
                observed = sorted({
                    str(part.get("toolName"))
                    for part in self._parts(snapshot or {})
                    if part.get("type") == "tool-call"
                })
                raise AssertionError(
                    f"远端模型回合已结束，但没有 {tool_name} 工具调用/回执；观察到的工具调用={observed}"
                )
            time.sleep(0.4)
        observed = sorted({
            str(part.get("toolName"))
            for part in self._parts(last_snapshot or {})
            if part.get("type") == "tool-call"
        })
        raise AssertionError(
            f"等待 {tool_name} 工具调用回执超时（{self.prompt_timeout:.1f}s），观察到的工具调用={observed}"
        )

    def _execute_code_result(self, raw_result: Any) -> tuple[dict[str, Any], str]:
        payload: Any = raw_result
        if isinstance(raw_result, str):
            try:
                payload = json.loads(raw_result)
            except json.JSONDecodeError:
                self.fail("execute_code 工具结果不是 Hermes execute_code JSON 回执")
        self.assertIsInstance(payload, dict, "execute_code 工具结果缺少结构化回执")
        assert isinstance(payload, dict)
        output = payload.get("output")
        text = output if isinstance(output, str) else ""
        extra = payload.get("error")
        if isinstance(extra, str):
            text = f"{text}\n{extra}" if text else extra
        hint = payload.get("hint")
        if isinstance(hint, str):
            text = f"{text}\n{hint}" if text else hint
        return payload, text

    def _assert_execute_code_phone_receipt(self, raw_result: Any) -> dict[str, Any]:
        payload, text = self._execute_code_result(raw_result)
        if payload.get("status") == "error" or payload.get("exit_code") not in (None, 0):
            self.fail(
                "TODO(远端适配): execute_code 执行 hermes_phone 脚本失败，未拿到手机回执："
                + self.redactor.text(text[-2000:])
            )
        self.assertTrue(text.strip(), "execute_code 的 hermes_phone 脚本没有打印手机回执")
        self.assertEqual(payload.get('tool_calls_made'), 1, '应通过官方 RPC 分发一次手机调用')
        for name in ("设置", "示例", "com.android.settings", "com.example.fixture"):
            if _flag("HERMES_REMOTE_PHONE_FIXTURE"):
                self.assertIn(
                    name,
                    text,
                    "TODO(远端适配): execute_code 内 from hermes_phone import phone; print(phone.apps()) "
                    "未往返合成手机回执",
                )
        if _flag("HERMES_REMOTE_PHONE_FIXTURE"):
            calls = [r for r in self._fake_phone_bridge.requests if r.get("method") == "tools/call"]
            self.assertEqual(
                [r["params"]["name"] for r in calls],
                ["apps"],
                "execute_code 的 hermes_phone 调用未往返合成手机桥",
            )
            self.assertEqual(
                calls[0]["params"].get("_meta", {}).get("hermes-go/phone-caller", {}).get("sessionId"),
                self.session_id,
                "execute_code 手机回执缺少当前远端会话身份",
            )
            self.bridge.assert_no_secret(self._fake_phone_bridge.token)
        else:
            self.assertRegex(text, r"[a-zA-Z][\w]*(?:\.[\w]+){2,}", "缺少手机应用包名")
            self.assertNotIn(
                "com.example.fixture",
                text,
                "execute_code 收到离线夹具包名；真机模式没有连到真实手机",
            )
        return payload

    def test_09_execute_code_hermes_phone_returns_phone_apps_receipt(self) -> None:
        """工作流 P0.1：官方 execute_code 内 hermes_phone 往返真实手机回执。"""
        self._require_phone_tools()
        raw_result = self._wait_for_tool_result("execute_code", self.execute_code_prompt)
        self._assert_execute_code_phone_receipt(raw_result)

    def test_10_execute_code_hermes_phone_disabled_no_receipt(self) -> None:
        """工作流 P0.2：禁用 phone 工具集后，execute_code 无法获得手机回执。"""
        self._require_phone_tools()
        disabled = self.desktop_request(
            "tools.configure",
            {"action": "disable", "names": ["phone"], "session_id": self.session_id},
        )
        self.assertIn("phone", disabled.get("changed") or [], "禁用 phone 未被远端接受")
        baseline = len(self._fake_phone_bridge.requests) if _flag("HERMES_REMOTE_PHONE_FIXTURE") else 0
        try:
            raw_result = self._wait_for_tool_result("execute_code", self.execute_code_prompt)
        finally:
            restored = self.desktop_request(
                "tools.configure",
                {"action": "enable", "names": ["phone"], "session_id": self.session_id},
            )
        self.assertIn("phone", restored.get("changed") or [], "测试后重新启用 phone 失败")
        payload, text = self._execute_code_result(raw_result)
        self.assertEqual(payload.get("status"), "error")
        self.assertRegex(text, r"hermes_phone|DISABLED|手机工具已关闭")
        self.assertTrue(text.strip() or payload.get("error"), "禁用 phone 后 execute_code 没有产生可判定回执")
        for forbidden in (
            "com.android.settings",
            "com.example.fixture",
            "共 2 个应用（名称 · 包名）",
        ):
            self.assertNotIn(
                forbidden,
                text,
                "禁用 phone 后 execute_code 仍获得了手机应用回执",
            )
        if _flag("HERMES_REMOTE_PHONE_FIXTURE"):
            calls = [
                r for r in self._fake_phone_bridge.requests[baseline:]
                if r.get("method") == "tools/call"
            ]
            self.assertEqual(calls, [], "禁用 phone 后 execute_code 仍经手机桥调用了工具")
            self.bridge.assert_no_secret(self._fake_phone_bridge.token)

    def test_03_phone_tool_switch_configuration(self) -> None:
        expected = _read_manifest_tools()
        self._require_phone_tools()
        enable_result: dict[str, Any] | None = None
        try:
            disable = self.desktop_request(
                "tools.configure",
                {"action": "disable", "names": ["phone"], "session_id": self.session_id},
            )
            self.assertIn("phone", disable.get("changed") or [], "禁用 phone 未被远端接受")
            self.assertNotIn("phone", disable.get("unknown") or [])
            after_disable = self.toolset("phone")
            self.assertIsNotNone(after_disable)
            assert after_disable is not None
            self.assertFalse(after_disable.get("enabled"), "TODO(远端适配): 禁用后 phone 工具集仍显示启用")
            shown = self.tools_show()
            shown_names = {
                item.get("name")
                for section in shown.get("sections") or [] if isinstance(section, dict)
                for item in section.get("tools") or [] if isinstance(item, dict)
            }
            self.assertFalse(
                any(name in shown_names for name in expected),
                "TODO(远端适配): 禁用 phone 后 tools.show 仍暴露手机工具",
            )
        finally:
            enable_result = self.desktop_request(
                "tools.configure",
                {"action": "enable", "names": ["phone"], "session_id": self.session_id},
            )
        self.assertIsInstance(enable_result, dict)
        assert isinstance(enable_result, dict)
        self.assertIn("phone", enable_result.get("changed") or [], "重新启用 phone 失败")
        after_enable = self.toolset("phone")
        self.assertIsNotNone(after_enable)
        assert after_enable is not None
        self.assertTrue(after_enable.get("enabled"))
        self.assertEqual(set(after_enable.get("tools") or []), expected)
        restored = self.tools_show()
        self.assertEqual({tool['name'] for group in restored['sections'] if group['name'] == 'phone'
                          for tool in group['tools']}, expected)

    def test_04_live_settings_persist_and_redact_secret(self) -> None:
        initial = self.bridge.call("desktop.live.settings.get", {})
        self.assertIsInstance(initial, dict)
        self.assertEqual(initial.get("provider"), "gateway")
        self.assertEqual(initial.get("hasApiKey"), False)
        self.assertNotIn("apiKey", initial)

        secret = f"sk-remote-blackbox-{secrets.token_hex(12)}"
        self.redactor.add(secret)
        saved = self.bridge.call(
            "desktop.live.settings.set",
            {
                "provider": "openai",
                "baseUrl": "https://realtime.example.test/v1/",
                "model": "remote-blackbox-model",
                "voice": "remote-blackbox-voice",
                "apiKey": secret,
            },
        )
        self.assertIsInstance(saved, dict)
        self.assertEqual(saved.get("provider"), "openai")
        self.assertEqual(saved.get("baseUrl"), "https://realtime.example.test/v1")
        self.assertEqual(saved.get("model"), "remote-blackbox-model")
        self.assertEqual(saved.get("voice"), "remote-blackbox-voice")
        self.assertIs(saved.get("hasApiKey"), True)
        self.assertNotIn("apiKey", saved)
        self.assertFalse(secret in json.dumps(saved, ensure_ascii=False), "Live 设置响应泄露了密钥")
        self.bridge.assert_no_secret(secret)

        settings_file = self.home / ".hermes-go" / "desktop" / "live-settings.json"
        self.assertTrue(settings_file.is_file(), "Live 设置未写入 Bridge 私有数据目录")
        stored = json.loads(settings_file.read_text(encoding="utf-8"))
        self.assertTrue(stored.get("apiKey") == secret, "Live 密钥应只保存在私有文件（原文已隐藏）")
        if os.name == "posix":
            self.assertEqual(settings_file.stat().st_mode & 0o777, 0o600)

        # 重启 Bridge 验证配置持久化且仍然不回传密钥。
        restarted_home = self.home
        restarted = BridgeProcess(restarted_home, {}, self.redactor)
        try:
            restarted.wait_for(
                lambda item: item.get("type") == "event" and item.get("event") == "bridge.ready",
                label="重启后的 bridge.ready",
                timeout=15,
            )
            loaded = restarted.call("desktop.live.settings.get", {})
            self.assertEqual(loaded, saved)
            self.assertFalse(secret in json.dumps(loaded, ensure_ascii=False), "重启后 Live 设置泄露了密钥")
            restarted.assert_no_secret(secret)
        finally:
            restarted.close()

    def test_05_live_delegation_reaches_remote_session(self) -> None:
        live = self._start_fake_live()
        fake_realtime = live["fake_realtime"]
        secret = live["secret"]
        call_id = live["call_id"]
        mark = live["mark"]
        signal_message = live["signal_message"]

        signal_message({"type": "session.created", "session": {"id": "sess_blackbox"}})
        marker = f"remote-live-{uuid.uuid4()}"
        request_text = f"请只回复“远端委托已收到”。编号：{marker}"
        signal_message({
            "type": "response.function_call_arguments.done",
            "item_id": "fc_blackbox",
            "call_id": "call_blackbox",
            "name": "hermes_delegate",
            "arguments": json.dumps({"request": request_text}, ensure_ascii=False),
        })

        deadline = time.monotonic() + self.prompt_timeout
        reply_seen = False
        while time.monotonic() < deadline:
            snapshot = self.state()
            if snapshot is not None:
                texts = self._assistant_texts(snapshot)
                if any(text.strip() for text in texts):
                    reply_seen = True
                    break
            time.sleep(0.4)
        self.assertTrue(reply_seen, "TODO(远端适配): Live 委托没有在远端会话产生助手回复")
        snapshot = self.state()
        self.assertIsNotNone(snapshot)
        assert snapshot is not None
        parts = self._parts(snapshot)
        self.assertTrue(
            any(
                isinstance(part.get("text"), str) and marker in part["text"]
                for part in parts
            ),
            "TODO(远端适配): Live 委托请求未写入远端会话记录",
        )

        try:
            output = self.bridge.wait_event(
                "desktop.live.media",
                lambda data: data.get("callId") == call_id and data.get("op") == "send"
                and "function_call_output" in str(data.get("text") or ""),
                since=mark,
                timeout=30,
            )
            self.assertIn("function_call_output", str(output.get("text") or ""))
        finally:
            self.bridge.call("desktop.live.end", {"session_id": self.session_id})
        self.bridge.wait_event(
            "desktop.live.media",
            lambda data: data.get("callId") == call_id and data.get("op") == "close",
            since=mark,
        )
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline and len(fake_realtime.requests) < 2:
            time.sleep(0.1)
        self.assertGreaterEqual(len(fake_realtime.requests), 2, "Live 挂断未通知自定义 Realtime 端点")
        self.assertTrue(fake_realtime.requests[-1]["path"].endswith("/hangup"))
        self.assertTrue(
            fake_realtime.requests[-1]["headers"].get("authorization") == f"Bearer {secret}",
            "Live 挂断请求未携带 Bearer 密钥",
        )
        self.bridge.assert_no_secret(secret)

    def test_07_live_delegation_phone_apps_receipt(self) -> None:
        expected = _read_manifest_tools()
        self.assertIn("phone_apps", expected)
        live = self._start_fake_live()
        fake_realtime = live["fake_realtime"]
        secret = live["secret"]
        call_id = live["call_id"]
        mark = live["mark"]
        signal_message = live["signal_message"]

        signal_message({"type": "session.created", "session": {"id": "sess_blackbox_phone"}})
        marker = f"remote-live-phone-{uuid.uuid4()}"
        request_text = f"{self.phone_prompt} 编号：{marker}"
        signal_message({
            "type": "response.function_call_arguments.done",
            "item_id": "fc_blackbox_phone",
            "call_id": "call_blackbox_phone",
            "name": "hermes_delegate",
            "arguments": json.dumps({"request": request_text}, ensure_ascii=False),
        })
        initial = self.state() or {}
        initial_assistant = len(self._assistant_texts(initial))
        deadline = time.monotonic() + self.prompt_timeout
        tool_part: dict[str, Any] | None = None
        marker_seen = False
        last_snapshot: dict[str, Any] | None = None
        ended = False
        try:
            while time.monotonic() < deadline:
                snapshot = self.state()
                if not isinstance(snapshot, dict):
                    time.sleep(0.4)
                    continue
                last_snapshot = snapshot
                parts = self._parts(snapshot)
                if any(isinstance(part.get("text"), str) and marker in part["text"] for part in parts):
                    marker_seen = True
                for part in parts:
                    if part.get("type") == "tool-call" and part.get("toolName") == "phone_apps" \
                            and part.get("result") is not None:
                        tool_part = part
                        break
                if tool_part is not None:
                    break
                state = snapshot.get("state") or {}
                assistant_texts = self._assistant_texts(snapshot)
                if (
                    marker_seen
                    and len(assistant_texts) > initial_assistant
                    and isinstance(state, dict)
                    and state.get("busy") is False
                ):
                    time.sleep(0.6)
                    snapshot = self.state()
                    if isinstance(snapshot, dict):
                        last_snapshot = snapshot
                        for part in self._parts(snapshot):
                            if part.get("type") == "tool-call" and part.get("toolName") == "phone_apps" \
                                    and part.get("result") is not None:
                                tool_part = part
                                break
                    if tool_part is not None:
                        break
                    observed = sorted({
                        str(part.get("toolName"))
                        for part in self._parts(snapshot or {})
                        if part.get("type") == "tool-call"
                    })
                    raise AssertionError(
                        "TODO(远端适配): Live 委托回合已结束，但没有 phone_apps 工具调用/回执；"
                        f"观察到的工具调用={observed}。"
                        "请确认远端模型会调用工具，并确认远端已注入手机工具。"
                    )
                time.sleep(0.4)
            if tool_part is None:
                observed = sorted({
                    str(part.get("toolName"))
                    for part in self._parts(last_snapshot or {})
                    if part.get("type") == "tool-call"
                })
                raise AssertionError(
                    f"等待 Live 委托 phone_apps 工具调用回执超时（{self.prompt_timeout:.1f}s），"
                    f"marker_seen={marker_seen}，观察到的工具调用={observed}"
                )
            self._assert_phone_apps_receipt(tool_part.get("result"))

            output = self.bridge.wait_event(
                "desktop.live.media",
                lambda data: data.get("callId") == call_id and data.get("op") == "send"
                and "function_call_output" in str(data.get("text") or ""),
                since=mark,
                timeout=30,
            )
            try:
                frame = json.loads(str(output.get("text") or ""))
            except json.JSONDecodeError:
                self.fail("Live 委托结果帧不是有效 JSON")
            self.assertIsInstance(frame, dict)
            assert isinstance(frame, dict)
            self.assertEqual(frame.get("type"), "conversation.item.create")
            item = frame.get("item")
            self.assertIsInstance(item, dict)
            assert isinstance(item, dict)
            self.assertEqual(item.get("type"), "function_call_output")
            self.assertTrue(str(item.get("output") or "").strip(), "Live 委托回执未回传助手输出")
        finally:
            try:
                ended = bool(self.bridge.call("desktop.live.end", {"session_id": self.session_id}))
            except Exception:
                ended = False
        if ended:
            self.bridge.wait_event(
                "desktop.live.media",
                lambda data: data.get("callId") == call_id and data.get("op") == "close",
                since=mark,
            )
            deadline = time.monotonic() + 5
            while time.monotonic() < deadline and len(fake_realtime.requests) < 2:
                time.sleep(0.1)
            self.assertGreaterEqual(len(fake_realtime.requests), 2, "Live 挂断未通知自定义 Realtime 端点")
            self.assertTrue(
                fake_realtime.requests[-1]["headers"].get("authorization") == f"Bearer {secret}",
                "Live 挂断请求未携带 Bearer 密钥",
            )
        self.bridge.assert_no_secret(secret)

    def test_06_reconnect_restores_remote_session_and_configuration(self) -> None:
        secret = f"sk-remote-reconnect-{secrets.token_hex(12)}"
        self.redactor.add(secret)
        self.bridge.call(
            "desktop.live.settings.set",
            {
                "provider": "openai",
                "baseUrl": "https://reconnect.example.test/v1",
                "model": "reconnect-model",
                "voice": "reconnect-voice",
                "apiKey": secret,
            },
        )
        self.bridge.call("disconnect")
        proxy = TcpDropProxy(self.ws_url, self.redactor)
        self.addCleanup(proxy.close)
        first = self._connect(proxy.local_ws_url())
        first_epoch = str(first.get("epoch") or "")
        self.assertTrue(first_epoch)
        resumed = self.desktop_request("session.resume", {"session_id": self.session_id})
        self.assertIsInstance(resumed, dict, "重连前恢复会话失败")

        mark = self.bridge.mark()
        proxy.drop_all()
        self.bridge.wait_event(
            "connection.state",
            lambda data: data.get("state") == "reconnecting",
            since=mark,
            timeout=30,
            label="重连状态 reconnecting",
        )
        connected = self.bridge.wait_event(
            "connection.state",
            lambda data: data.get("state") == "connected" and data.get("epoch") != first_epoch,
            since=mark,
            timeout=60,
            label="重连后 connection.state connected",
        )
        self.assertTrue(connected.get("epoch"))
        restored = self._poll_state(
            lambda snapshot: (
                snapshot.get("session_id") == self.session_id
                and snapshot.get("epoch") != first_epoch
            ),
            timeout=30,
            label="重连后自动恢复会话",
        )
        self.assertEqual(restored.get("session_id"), self.session_id)
        loaded = self.bridge.call("desktop.live.settings.get", {})
        self.assertEqual(loaded.get("provider"), "openai")
        self.assertIs(loaded.get("hasApiKey"), True)
        self.assertFalse(secret in json.dumps(loaded, ensure_ascii=False), "重连后 Live 设置泄露了密钥")
        phone = self._require_phone_tools()
        self.assertEqual(set(phone.get("tools") or []), _read_manifest_tools())
        if _flag('HERMES_REMOTE_PHONE_FIXTURE'):
            self._check_phone_prompt()
        self.bridge.assert_no_secret(secret)


if __name__ == "__main__":
    if "--fake-phone-host" in sys.argv[1:]:
        raise SystemExit(_fake_phone_host())
    unittest.main()
