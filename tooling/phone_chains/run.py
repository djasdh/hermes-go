#!/usr/bin/env python3
"""手机对象与调用链黑盒运行器（B1 契约冻结入口）。

统一入口按场景运行 ``tooling/phone_chains/cases.py`` 的 Python 场景源码：
- local：真实官方 Hermes execute_code + 生产插件/注册/内核，仅替换手机后端夹具；
- remote：官方 Gateway + 真实 Node Bridge + 假手机桥协议层，执行同一份源码；
- device：检查隔离设备是否准备；未准备时明确输出 BLOCKED（不伪造设备回执）。

报告按计划字段输出到 ``--report``；指定集合缺项、跳过、阻塞或失败时退出非零。
"""

from __future__ import annotations

import argparse
import hashlib
import importlib.util
import json
import os
import platform
import secrets
import shutil
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import Any

HERE = Path(__file__).resolve().parent
TOOLING = HERE.parent
ROOT = TOOLING.parent

for entry in (str(ROOT), str(TOOLING), str(ROOT / "tools")):
    if entry not in sys.path:
        sys.path.insert(0, entry)

_SECRET_KEY_PARTS = (
    "token",
    "secret",
    "password",
    "passwd",
    "apikey",
    "api_key",
    "authorization",
    "cookie",
)
_SENSITIVE_KEYS = {"apiKey", "api_key", "token", "secret", "password", "authorization"}


def _sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _sha256_file(path: Path | None) -> str | None:
    if path is None:
        return None
    try:
        return _sha256_bytes(path.read_bytes())
    except OSError:
        return None


def _git_commit() -> str | None:
    try:
        completed = subprocess.run(
            ["git", "-C", str(ROOT), "rev-parse", "HEAD"],
            capture_output=True,
            text=True,
            timeout=5,
            check=False,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    value = completed.stdout.strip()
    return value if completed.returncode == 0 and value else None


def _sanitize(value: Any, secrets_list: list[str] | None = None, *, depth: int = 0) -> Any:
    secrets_list = secrets_list or []
    if depth > 30:
        return "[TRUNCATED]"
    if isinstance(value, str):
        text = value
        for secret in secrets_list:
            if secret:
                text = text.replace(secret, "[REDACTED]")
        return text
    if isinstance(value, list):
        return [_sanitize(item, secrets_list, depth=depth + 1) for item in value]
    if isinstance(value, tuple):
        return [_sanitize(item, secrets_list, depth=depth + 1) for item in value]
    if isinstance(value, dict):
        result: dict[str, Any] = {}
        for key, item in value.items():
            key_text = str(key)
            lowered = key_text.casefold()
            if key_text in _SENSITIVE_KEYS or any(part in lowered for part in _SECRET_KEY_PARTS):
                result[key_text] = "[REDACTED]"
            else:
                result[key_text] = _sanitize(item, secrets_list, depth=depth + 1)
        return result
    if isinstance(value, (int, float, bool)) or value is None:
        return value
    return _sanitize(str(value), secrets_list, depth=depth + 1)


def _clip(text: Any, limit: int = 4000) -> str:
    value = text if isinstance(text, str) else str(text)
    if len(value) <= limit:
        return value
    return value[: limit - 20] + "\n...[truncated]"


def _load_module(module_name: str, path: Path):
    if not path.is_file():
        raise FileNotFoundError(f"缺少文件：{path}")
    spec = importlib.util.spec_from_file_location(module_name, path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"无法加载模块：{path}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[module_name] = module
    spec.loader.exec_module(module)
    return module


class RecordingBackend:
    """记录每个场景实际经过的手机调用，并转发到独立夹具。"""

    def __init__(self, backend: Any) -> None:
        self.backend = backend
        self.entries: list[dict[str, Any]] = []
        self._lock = threading.Lock()
        self._seq = 0
        self._closed = False

    def call(self, name: str, args: Any):
        with self._lock:
            self._seq += 1
            entry: dict[str, Any] = {
                "seq": self._seq,
                "name": name,
                "args": _sanitize(args),
            }
            self.entries.append(entry)
        try:
            result = self.backend.call(name, args)
        except BaseException as exc:
            entry["ok"] = False
            code = getattr(exc, "code", None)
            entry["error"] = _sanitize(code if isinstance(code, str) and code else type(exc).__name__)
            raise
        entry["ok"] = True
        return result

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        close = getattr(self.backend, "close", None)
        if callable(close):
            close()

    def abort(self) -> None:
        abort = getattr(self.backend, "abort", None)
        if callable(abort):
            abort()


def _resolve_hermes_source(cli_value: str | None) -> Path | None:
    candidates = [
        cli_value,
        os.environ.get("HERMES_OFFLINE_SOURCE"),
        str(ROOT.parent / "hermes-go" / "runtime" / "out" / "arm64-v8a" / "rootfs" / "opt" / "hermes-go" / "hermes-agent"),
        str(ROOT / "runtime" / "out" / "arm64-v8a" / "rootfs" / "opt" / "hermes-go" / "hermes-agent"),
    ]
    for candidate in candidates:
        if not candidate:
            continue
        path = Path(candidate).expanduser()
        if (path / "hermes").is_file():
            return path.resolve()
    return None


def _resolve_python(cli_value: str | None) -> Path | None:
    candidates = [
        cli_value,
        os.environ.get("HERMES_OFFLINE_PYTHON"),
        "/tmp/opencode/hgo-104-venv/bin/python",
        sys.executable,
    ]
    for candidate in candidates:
        if not candidate:
            continue
        path = Path(candidate).expanduser()
        if path.is_file() and os.access(path, os.X_OK):
            # 保留 venv 解释器的符号链接路径，resolve() 会丢失 pyvenv.cfg 定位。
            return Path(os.path.abspath(os.fspath(path)))
    return None


def _resolve_bridge_entry(cli_value: str | None) -> Path:
    if cli_value:
        return Path(cli_value).expanduser().resolve()
    env_value = os.environ.get("HERMES_BRIDGE_ENTRY")
    if env_value:
        return Path(env_value).expanduser().resolve()
    return (ROOT / "bridge" / "dist" / "bridge.cjs").resolve()


def _hermes_runtime_info(source: Path | None) -> dict[str, Any]:
    info: dict[str, Any] = {
        "hermes_version": "1.0.4",
        "python": platform.python_version(),
        "platform": platform.platform(),
    }
    if source is not None:
        info["hermes_source"] = str(source)
    try:
        runtime = json.loads((ROOT / "bridge" / "runtime.json").read_text(encoding="utf-8"))
        upstream = runtime.get("upstream") if isinstance(runtime, dict) else None
        if isinstance(upstream, dict):
            info["hermes_version"] = upstream.get("hermesVersion", info["hermes_version"])
            info["hermes_commit"] = upstream.get("hermesCommit")
        if isinstance(runtime, dict) and runtime.get("node"):
            info["bridge_node_minimum"] = runtime["node"].get("minimumMajor")
    except (OSError, ValueError):
        pass
    return info


def _evaluate_payload(case_id: str, payload: Any, *, secrets_list: list[str]) -> tuple[str, str | None, dict[str, Any]]:
    if not isinstance(payload, dict):
        actual = {"status": None, "output": "", "error": _clip(_sanitize(str(payload), secrets_list))}
        return "FAIL", "execute_code 未返回对象回执", actual
    output = payload.get("output") if isinstance(payload.get("output"), str) else ""
    error = payload.get("error")
    actual: dict[str, Any] = {
        "status": payload.get("status"),
        "output": _clip(_sanitize(output, secrets_list), 20000),
        "exit_code": payload.get("exit_code"),
        "tool_calls_made": payload.get("tool_calls_made"),
        "error": _clip(_sanitize(error, secrets_list)) if error is not None else None,
        "kernel": _sanitize(payload.get("kernel"), secrets_list),
    }
    if payload.get("tool_errors") is not None:
        actual["tool_errors"] = _sanitize(payload.get("tool_errors"), secrets_list)
    marker = f"PASS {case_id}"
    lines = [line.strip() for line in output.splitlines()]
    status = payload.get("status")
    if status == "success" and marker in lines:
        return "PASS", None, actual
    if status != "success":
        reason = _sanitize(error, secrets_list) if isinstance(error, str) and error else f"execute_code 状态为 {status!r}"
        if not error and output.strip():
            reason = f"{reason}: {_clip(_sanitize(output.strip(), secrets_list), 1200)}"
        return "FAIL", _clip(reason, 2000), actual
    return "FAIL", f"脚本未输出 {marker}", actual


def _case_fields(
    *,
    case_id: str,
    source_code: str | None,
    fixture_sha: str | None,
    cases_sha: str | None,
    commit_sha: str | None,
    target: str,
    device_version: str | None,
    model_version: str | None,
    trace: list[dict[str, Any]],
    expected: dict[str, Any],
    actual: dict[str, Any],
    duration_ms: float,
    status: str,
    failure_reason: str | None,
    bridge_trace: list[dict[str, Any]] | None = None,
) -> dict[str, Any]:
    result: dict[str, Any] = {
        "case_id": case_id,
        "source": source_code,
        "source_sha256": _sha256_bytes(source_code.encode("utf-8")) if isinstance(source_code, str) else None,
        "fixture_sha256": fixture_sha,
        "fixture_sha": fixture_sha,
        "cases_sha256": cases_sha,
        "commit_sha": commit_sha,
        "target": target,
        "device_version": device_version,
        "model_version": model_version,
        "trace": trace,
        "expected": expected,
        "actual": actual,
        "duration_ms": round(duration_ms, 2),
        "status": status,
        "failure_reason": failure_reason,
    }
    if bridge_trace is not None:
        result["bridge_trace"] = bridge_trace
    return result


def _blocked_case(
    case_id: str,
    source_code: str | None,
    *,
    reason: str,
    fixture_sha: str | None,
    cases_sha: str | None,
    commit_sha: str | None,
    target: str,
    device_version: str | None,
    model_version: str | None,
    secrets_list: list[str],
) -> dict[str, Any]:
    return _case_fields(
        case_id=case_id,
        source_code=source_code,
        fixture_sha=fixture_sha,
        cases_sha=cases_sha,
        commit_sha=commit_sha,
        target=target,
        device_version=device_version,
        model_version=model_version,
        trace=[],
        expected={"stdout_marker": f"PASS {case_id}", "execute_code_status": "success"},
        actual={"blocked": True, "reason": _clip(_sanitize(reason, secrets_list), 2000)},
        duration_ms=0.0,
        status="BLOCKED",
        failure_reason=_clip(_sanitize(reason, secrets_list), 2000),
    )


def _missing_case(case_id: str, *, reason: str, fixture_sha: str | None, cases_sha: str | None,
                  commit_sha: str | None, target: str) -> dict[str, Any]:
    return _case_fields(
        case_id=case_id,
        source_code=None,
        fixture_sha=fixture_sha,
        cases_sha=cases_sha,
        commit_sha=commit_sha,
        target=target,
        device_version=None,
        model_version=None,
        trace=[],
        expected={"stdout_marker": f"PASS {case_id}", "execute_code_status": "success"},
        actual={"missing": True, "reason": reason},
        duration_ms=0.0,
        status="FAIL",
        failure_reason=reason,
    )


def _device_details(serial: str | None) -> tuple[dict[str, Any], str | None, str | None]:
    """返回设备信息、设备版本串和阻塞原因（None 表示可继续）。"""
    info: dict[str, Any] = {"target": "device", "serial": serial}
    if not serial:
        return info, "device:unprepared", "未提供 --serial，设备目标未准备"
    adb = shutil.which("adb")
    if not adb:
        candidate = Path("/opt/android-sdk/platform-tools/adb")
        if candidate.is_file():
            adb = str(candidate)
    if not adb:
        return info, f"device:{serial}:no-adb", "找不到 adb，设备目标未准备"
    info["adb"] = adb
    try:
        state = subprocess.run(
            [adb, "-s", serial, "get-state"],
            capture_output=True,
            text=True,
            timeout=8,
            check=False,
        )
    except (OSError, subprocess.SubprocessError) as exc:
        info["state"] = "error"
        return info, f"device:{serial}:error", f"无法查询设备 {serial}：{exc}"
    state_text = (state.stdout or "").strip()
    info["state"] = state_text or "unknown"
    info["state_returncode"] = state.returncode
    if state.returncode != 0 or state_text != "device":
        detail = (state.stderr or state.stdout or "").strip()
        return (
            info,
            f"device:{serial}:{info['state']}",
            f"设备 {serial} 未就绪：{info['state']}" + (f"（{detail[:200]}）" if detail else ""),
        )
    props: dict[str, str] = {}
    for prop in ("ro.product.model", "ro.product.cpu.abi", "ro.build.version.release"):
        try:
            completed = subprocess.run(
                [adb, "-s", serial, "shell", "getprop", prop],
                capture_output=True,
                text=True,
                timeout=8,
                check=False,
            )
            props[prop] = (completed.stdout or "").strip()
        except (OSError, subprocess.SubprocessError):
            props[prop] = ""
    info["properties"] = props
    version = "device:" + serial
    if props.get("ro.product.model"):
        version += ":" + props["ro.product.model"]
    return info, version, None


def _write_report(path: Path | None, report: dict[str, Any]) -> None:
    text = json.dumps(report, ensure_ascii=False, indent=2, allow_nan=False) + "\n"
    if path is None:
        print(text, end="")
        return
    path.parent.mkdir(parents=True, exist_ok=True)
    temp = path.with_name(path.name + f".tmp.{os.getpid()}")
    temp.write_text(text, encoding="utf-8")
    temp.replace(path)


def run(args: argparse.Namespace) -> tuple[int, dict[str, Any]]:
    report_path = Path(args.report).expanduser().resolve() if args.report and args.report != "-" else None
    if args.report == "-":
        report_path = None
    os.environ.setdefault("PHONE_CHAINS_SEED", str(args.seed))
    started = time.monotonic()
    commit_sha = _git_commit()
    cases_path = HERE / "cases.py"
    fixture_path = HERE / "fixture.py"
    cases_sha = _sha256_file(cases_path)
    fixture_sha = _sha256_file(fixture_path)
    all_secrets: list[str] = []

    cases: dict[str, str] = {}
    cases_error: str | None = None
    try:
        cases_module = _load_module("phone_chains_cases", cases_path)
        loaded = getattr(cases_module, "CASES", None)
        if not isinstance(loaded, dict):
            raise TypeError("cases.py 必须定义 CASES: dict[str, str]")
        if not all(isinstance(key, str) and isinstance(value, str) for key, value in loaded.items()):
            raise TypeError("CASES 的键和值都必须是字符串")
        cases = loaded
    except Exception as exc:
        cases_error = f"{type(exc).__name__}: {exc}"

    raw_request = (args.cases or "").strip()
    if raw_request.casefold() == "all":
        requested = list(cases.keys()) if cases else []
    else:
        requested = []
        for item in raw_request.split(","):
            name = item.strip()
            if name and name not in requested:
                requested.append(name)
    if not requested:
        cases_error = cases_error or "未指定任何场景（--cases all 或逗号分隔 ID）"
    missing_ids = [case_id for case_id in requested if case_id not in cases]
    existing_ids = [case_id for case_id in requested if case_id in cases]

    fixture_cls = None
    fixture_error: str | None = None
    if args.target in ("local", "remote"):
        try:
            fixture_module = _load_module("phone_chains_fixture", fixture_path)
            fixture_cls = getattr(fixture_module, "Fixture", None)
            if not callable(fixture_cls):
                raise TypeError("fixture.py 必须定义 Fixture")
        except Exception as exc:
            fixture_error = f"{type(exc).__name__}: {exc}"

    source_path = _resolve_hermes_source(args.hermes_source)
    runtime_info = _hermes_runtime_info(source_path)
    device_meta: dict[str, Any]
    device_version: str | None
    model_meta: dict[str, Any]
    model_version: str | None
    blocked_reason: str | None = None
    target = args.target
    entries: list[dict[str, Any]] = []

    if target == "device":
        device_meta, device_version, blocked_reason = _device_details(args.serial)
        model_meta = {"provider": "device", "version": "unprepared"}
        model_version = "device-unprepared"
    else:
        device_meta = {
            "target": target,
            "adapter": "synthetic-fixture" if target == "local" else "fake-phone-bridge",
            "fixture_sha256": fixture_sha,
        }
        if target == "local":
            device_version = "local:synthetic-fixture"
            model_meta = {"provider": "fixture", "version": "controlled"}
            model_version = "fixture-controlled"
        else:
            device_version = "remote:synthetic-fake-bridge"
            model_meta = {"provider": "synthetic", "version": "synthetic"}
            model_version = "synthetic"

    # 缺项直接记 FAIL，任何目标都必须让退出码非零。
    for case_id in missing_ids:
        reason = f"cases.py 未定义场景 {case_id}"
        if cases_error:
            reason += f"（{cases_error}）"
        entries.append(
            _missing_case(
                case_id,
                reason=reason,
                fixture_sha=fixture_sha,
                cases_sha=cases_sha,
                commit_sha=commit_sha,
                target=target,
            )
        )

    def add_blocked(ids: list[str], reason: str) -> None:
        for case_id in ids:
            entries.append(
                _blocked_case(
                    case_id,
                    cases.get(case_id),
                    reason=reason,
                    fixture_sha=fixture_sha,
                    cases_sha=cases_sha,
                    commit_sha=commit_sha,
                    target=target,
                    device_version=device_version,
                    model_version=model_version,
                    secrets_list=all_secrets,
                )
            )

    if target == "device":
        if blocked_reason:
            add_blocked(existing_ids, blocked_reason)
        elif existing_ids:
            from phone_chains.device import run_device
            for case_id in existing_ids:
                start = time.monotonic()
                result = run_device(args.serial, [case_id])[case_id]
                entries.append(_case_fields(
                    case_id=case_id, source_code="", fixture_sha=None, cases_sha=cases_sha,
                    commit_sha=commit_sha, target=target, device_version=device_version,
                    model_version=model_version, trace=[], expected={"instrumentation_tests": 1},
                    actual=_sanitize(result["actual"], all_secrets),
                    duration_ms=(time.monotonic() - start) * 1000,
                    status=result["status"], failure_reason=result["reason"],
                ))
    elif fixture_error is not None:
        if existing_ids:
            add_blocked(existing_ids, f"夹具未准备：{fixture_error}")
    elif source_path is None:
        if existing_ids:
            add_blocked(existing_ids, "缺少可用的 Hermes 源码目录（--hermes-source 或 HERMES_OFFLINE_SOURCE）")
    elif target == "local":
        from phone_code_blackbox import LocalPhoneHarness

        try:
            harness = LocalPhoneHarness(
                source=source_path,
                root=ROOT,
                max_tool_calls=args.max_tool_calls,
                timeout=args.case_timeout,
            )
            harness.__enter__()
        except Exception as exc:
            harness = None
            if existing_ids:
                add_blocked(existing_ids, f"本机 execute_code 环境未准备：{type(exc).__name__}: {exc}")
        if harness is not None:
            try:
                for case_id in existing_ids:
                    code = cases[case_id]
                    recording = None
                    trace: list[dict[str, Any]] = []
                    started_case = time.monotonic()
                    try:
                        fixture = fixture_cls()
                        recording = RecordingBackend(fixture)
                        token = secrets.token_hex(6)
                        payload = harness.run_code(
                            code,
                            backend=recording,
                            task_id=f"phone-chain-{case_id}-{token}",
                            session_id=f"phone-chain-session-{case_id}-{token}",
                            turn_id=f"phone-chain-turn-{case_id}-{token}",
                        )
                        trace = _sanitize(recording.entries, all_secrets)
                        status, reason, actual = _evaluate_payload(case_id, payload, secrets_list=all_secrets)
                    except Exception as exc:
                        status = "FAIL"
                        reason = _clip(_sanitize(f"{type(exc).__name__}: {exc}", all_secrets), 2000)
                        actual = {"error": reason}
                        if recording is not None:
                            trace = _sanitize(recording.entries, all_secrets)
                    finally:
                        if recording is not None:
                            try:
                                recording.close()
                            except Exception:
                                pass
                    entries.append(
                        _case_fields(
                            case_id=case_id,
                            source_code=code,
                            fixture_sha=fixture_sha,
                            cases_sha=cases_sha,
                            commit_sha=commit_sha,
                            target=target,
                            device_version=device_version,
                            model_version=model_version,
                            trace=trace,
                            expected={"stdout_marker": f"PASS {case_id}", "execute_code_status": "success"},
                            actual=actual,
                            duration_ms=(time.monotonic() - started_case) * 1000.0,
                            status=status,
                            failure_reason=reason,
                        )
                    )
            finally:
                harness.close()
    elif target == "remote":
        python_path = _resolve_python(args.python)
        bridge_entry = _resolve_bridge_entry(args.bridge_entry)
        if python_path is None:
            if existing_ids:
                add_blocked(existing_ids, "缺少可用的 Hermes Python 解释器（--python 或 HERMES_OFFLINE_PYTHON）")
        elif not bridge_entry.is_file():
            if existing_ids:
                add_blocked(
                    existing_ids,
                    f"缺少 Bridge 产物 {bridge_entry}；请先执行 npm ci --prefix bridge && npm run build --prefix bridge",
                )
        else:
            from remote_blackbox_offline import ChainGatewaySession

            session = None
            try:
                session = ChainGatewaySession(
                    python=python_path,
                    hermes_source=source_path,
                    bridge_entry=bridge_entry,
                    timeout=args.case_timeout or 90.0,
                )
                session.__enter__()
                if session._redactor is not None:
                    all_secrets.extend(session._redactor._values)
            except Exception as exc:
                if session is not None:
                    redactor = getattr(session, "_redactor", None)
                    if redactor is not None:
                        all_secrets.extend(getattr(redactor, "_values", []))
                    try:
                        session.close()
                    except Exception:
                        pass
                session = None
                if existing_ids:
                    add_blocked(existing_ids, f"远端 execute_code 环境未准备：{type(exc).__name__}: {exc}")
            if session is not None:
                try:
                    for case_id in existing_ids:
                        code = cases[case_id]
                        recording = None
                        trace: list[dict[str, Any]] = []
                        bridge_trace: list[dict[str, Any]] = []
                        started_case = time.monotonic()
                        try:
                            fixture = fixture_cls()
                            recording = RecordingBackend(fixture)
                            session.set_backend(recording)
                            payload, raw_bridge = session.run_code(code, case_id)
                            trace = _sanitize(recording.entries, all_secrets)
                            bridge_trace = _sanitize(raw_bridge, all_secrets)
                            status, reason, actual = _evaluate_payload(case_id, payload, secrets_list=all_secrets)
                        except Exception as exc:
                            status = "FAIL"
                            reason = _clip(_sanitize(f"{type(exc).__name__}: {exc}", all_secrets), 2000)
                            actual = {"error": reason}
                            if recording is not None:
                                trace = _sanitize(recording.entries, all_secrets)
                        finally:
                            try:
                                session.set_backend(None)
                            except Exception:
                                pass
                            if recording is not None:
                                try:
                                    recording.close()
                                except Exception:
                                    pass
                        entries.append(
                            _case_fields(
                                case_id=case_id,
                                source_code=code,
                                fixture_sha=fixture_sha,
                                cases_sha=cases_sha,
                                commit_sha=commit_sha,
                                target=target,
                                device_version=device_version,
                                model_version=model_version,
                                trace=trace,
                                bridge_trace=bridge_trace,
                                expected={"stdout_marker": f"PASS {case_id}", "execute_code_status": "success"},
                                actual=actual,
                                duration_ms=(time.monotonic() - started_case) * 1000.0,
                                status=status,
                                failure_reason=reason,
                            )
                        )
                finally:
                    session.close()

    # 若 cases.py 本体缺失/无效，显式请求的 ID 也必须有可判定状态。
    if cases_error and not entries and requested:
        for case_id in requested:
            entries.append(
                _blocked_case(
                    case_id,
                    None,
                    reason=cases_error,
                    fixture_sha=fixture_sha,
                    cases_sha=cases_sha,
                    commit_sha=commit_sha,
                    target=target,
                    device_version=device_version,
                    model_version=model_version,
                    secrets_list=all_secrets,
                )
            )

    order = {case_id: index for index, case_id in enumerate(requested)}
    entries.sort(key=lambda item: order.get(item["case_id"], len(requested)))
    counts = {"PASS": 0, "FAIL": 0, "BLOCKED": 0}
    for entry in entries:
        counts[entry["status"]] = counts.get(entry["status"], 0) + 1
    ok = bool(entries) and not missing_ids and counts.get("PASS", 0) == len(entries) and counts.get("FAIL", 0) == 0 and counts.get("BLOCKED", 0) == 0 and cases_error is None
    report = {
        "schema": 1,
        "target": target,
        "seed": args.seed,
        "commit_sha": commit_sha,
        "cases_sha256": cases_sha,
        "fixture_sha256": fixture_sha,
        "device": device_meta,
        "model": model_meta,
        "runtime": runtime_info,
        "duration_ms": round((time.monotonic() - started) * 1000.0, 2),
        "summary": {
            "total": len(entries),
            "passed": counts.get("PASS", 0),
            "failed": counts.get("FAIL", 0),
            "blocked": counts.get("BLOCKED", 0),
        },
        "counts": counts,
        "ok": ok,
        "cases": entries,
    }
    if cases_error:
        report["cases_error"] = _sanitize(cases_error, all_secrets)
    if fixture_error:
        report["fixture_error"] = _sanitize(fixture_error, all_secrets)
    _write_report(report_path, report)
    for entry in entries:
        print(f"{entry['case_id']}: {entry['status']}" + (f" — {entry['failure_reason']}" if entry.get("failure_reason") else ""))
    print(
        f"target={target} total={len(entries)} PASS={counts.get('PASS', 0)} "
        f"FAIL={counts.get('FAIL', 0)} BLOCKED={counts.get('BLOCKED', 0)}"
    )
    if report_path is not None:
        print(f"report={report_path}")
    return (0 if ok else 1), report


def _local_interpreter_ready() -> bool:
    try:
        import pydantic  # noqa: F401
        import ruamel.yaml  # noqa: F401
        return True
    except Exception:
        return False


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="运行手机对象与调用链黑盒场景")
    parser.add_argument("--target", choices=("local", "remote", "device"), required=True)
    parser.add_argument("--cases", default="all", help="all 或逗号分隔的 CHxx 集合")
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--report", help="JSON 报告输出路径；- 表示标准输出")
    parser.add_argument("--serial", help="device 目标的隔离设备序列号")
    parser.add_argument("--python", help="Hermes Python 解释器（remote 必用；local 缺依赖时自动切换）")
    parser.add_argument("--hermes-source", help="Hermes Agent 源码目录")
    parser.add_argument("--bridge-entry", help="Bridge 打包产物路径")
    parser.add_argument("--max-tool-calls", type=int, default=500)
    parser.add_argument("--case-timeout", type=float, default=90.0)
    args = parser.parse_args(argv)
    if args.target == "local" and not _local_interpreter_ready():
        python_path = _resolve_python(getattr(args, "python", None))
        if python_path is not None and os.path.abspath(os.fspath(python_path)) != os.path.abspath(sys.executable):
            os.execv(
                str(python_path),
                [str(python_path), "-B", str(Path(__file__).resolve()), *sys.argv[1:]],
            )
    code, _report = run(args)
    return code


if __name__ == "__main__":
    raise SystemExit(main())
