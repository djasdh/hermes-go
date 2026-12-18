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
        if has_tool_result:
            answer: dict[str, object] = {"role": "assistant", "content": "手机应用列表已收到。"}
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
