#!/usr/bin/env python3
"""Android 后台索引 CH41–52 独立设备黑盒运行器。

安全约束：
- 必须显式传入 ``--serial``，且序列号必须以 ``emulator-`` 开头；
- 每条 adb 命令都显式带 ``-s <serial>``，绝不自动发现设备、绝不执行无 -s 命令；
- 执行前再次读取 ``ro.kernel.qemu``，非隔离模拟器一律 BLOCKED 且不安装/不执行测试；
- 不启动、不关闭模拟器；不触碰真机。

只使用 Python 标准库。设备探针通过反射调用未来实现
``io.github.djasdh.hermes_go.offline.OfflineManagement``，本运行器不实现业务逻辑，
也不会为缺失的实现或未执行的步骤生成 PASS 证据。
"""

from __future__ import annotations

import argparse
import datetime as _dt
import json
import re
import secrets
import subprocess
import sys
import time
from pathlib import Path
from typing import Any, Callable

try:  # 支持直接执行脚本与包导入两种方式
    from . import contract as C
except ImportError:  # pragma: no cover - 直接执行入口时走这里
    import contract as C  # type: ignore[no-redef]

Runner = Callable[[str, list[str], float], tuple[int, str, str]]

DEFAULT_ADB_TIMEOUT = 30.0
DEFAULT_INSTRUMENT_TIMEOUT = 180.0
DEFAULT_KILL_TIMEOUT = 6.0

# 需要 READ_MEDIA_IMAGES 才能可靠发现真实 MediaStore 夹具的章节。
_NEEDS_MEDIA = frozenset(C.NEEDS_MEDIA_IMAGES_PERMISSION)

_FIXTURE_PREFIX = "offline-acceptance-"


class SetupBlocked(Exception):
    """环境/前置条件不满足，未执行目标断言（报告 BLOCKED，不伪造结果）。"""


class StepFailure(Exception):
    """宿主步骤或探针步骤失败（报告 FAIL）。"""


def _now_iso() -> str:
    return _dt.datetime.now(_dt.timezone.utc).replace(microsecond=0).isoformat()


def _combined(stdout: str, stderr: str) -> str:
    if stdout and stderr:
        return stdout.rstrip("\n") + "\n" + stderr.rstrip("\n")
    return (stdout or stderr).strip()


def _default_runner(serial: str, args: list[str], timeout: float) -> tuple[int, str, str]:
    argv = ["adb", "-s", serial, *args]
    try:
        completed = subprocess.run(
            argv,
            capture_output=True,
            text=True,
            timeout=timeout,
            check=False,
        )
    except subprocess.TimeoutExpired as exc:
        stdout = exc.stdout if isinstance(exc.stdout, str) else ""
        stderr = exc.stderr if isinstance(exc.stderr, str) else ""
        return 124, stdout, f"{stderr}\ntimeout after {timeout:g}s".strip()
    except OSError as exc:
        return 127, "", str(exc)
    return completed.returncode, completed.stdout or "", completed.stderr or ""


class Device:
    """所有 adb 调用的唯一出口，强制记录证据并带上 -s <serial>。"""

    def __init__(
        self,
        serial: str,
        *,
        runner: Runner | None = None,
        adb_timeout: float = DEFAULT_ADB_TIMEOUT,
        instrument_timeout: float = DEFAULT_INSTRUMENT_TIMEOUT,
    ) -> None:
        self.serial = serial
        self._runner = runner or _default_runner
        self.adb_timeout = adb_timeout
        self.instrument_timeout = instrument_timeout
        self.calls: list[tuple[str, list[str]]] = []

    def run(
        self,
        args: list[str],
        evidence: list[dict[str, Any]] | None = None,
        *,
        timeout: float | None = None,
        kind: str = "adb",
        label: str | None = None,
    ) -> tuple[int, str, str]:
        actual_timeout = self.adb_timeout if timeout is None else float(timeout)
        argv = list(args)
        self.calls.append((self.serial, argv))
        try:
            outcome = self._runner(self.serial, list(argv), actual_timeout)
            if isinstance(outcome, tuple) and len(outcome) == 3:
                code, stdout, stderr = int(outcome[0]), str(outcome[1] or ""), str(outcome[2] or "")
            else:
                code, stdout, stderr = 127, "", f"invalid runner result: {outcome!r}"
        except Exception as exc:  # noqa: BLE001 - 注入 runner 异常转成真实失败证据
            code, stdout, stderr = 127, "", f"{type(exc).__name__}: {exc}"
        if evidence is not None:
            entry: dict[str, Any] = {
                "kind": kind,
                "args": argv,
                "timeout": actual_timeout,
                "returncode": code,
                "stdout": stdout,
                "stderr": stderr,
            }
            if label:
                entry["label"] = label
            evidence.append(entry)
        return code, stdout, stderr


def _shell(
    device: Device,
    command: list[str],
    evidence: list[dict[str, Any]],
    *,
    label: str | None = None,
    required: bool = True,
) -> tuple[int, str, str]:
    code, stdout, stderr = device.run(["shell", *command], evidence, label=label)
    if required and code != 0:
        raise StepFailure(
            f"adb shell {' '.join(command[:3])} 退出 {code}: {_combined(stdout, stderr)}"
        )
    return code, stdout, stderr


def evaluate_instrumentation(returncode: int, stdout: str, stderr: str) -> tuple[str, str]:
    """与 Android instrumentation 输出对齐，拒绝把空跑/崩溃误判为通过。"""
    output = _combined(stdout, stderr)
    if returncode != 0:
        return "FAIL", f"instrumentation exited {returncode}"
    tests_run = re.search(
        r"Tests run:\s*(\d+)\s*,\s*Failures:\s*(\d+)(?:\s*,\s*Errors:\s*(\d+))?",
        output,
    )
    failure_markers = (
        "FAILURES!!!",
        "INSTRUMENTATION_FAILED",
        "Process crashed",
        "Test run failed",
        "AssertionFailedError",
    )
    failures = int(tests_run.group(2)) if tests_run else 0
    errors = int(tests_run.group(3) or 0) if tests_run else 0
    failures_reported = bool(tests_run and (failures > 0 or errors > 0))
    if failures_reported or any(marker in output for marker in failure_markers):
        if tests_run:
            detail = f"ran {tests_run.group(1)}, failures {failures}"
            if tests_run.group(3) is not None:
                detail += f", errors {errors}"
            return "FAIL", f"tests failed: {detail}"
        return "FAIL", "tests failed"
    ok_match = re.search(r"\bOK\s*\(\s*(\d+)\s+tests?\s*\)", output)
    if ok_match is not None:
        count = int(ok_match.group(1))
        if count <= 0:
            return "FAIL", "0 tests executed"
        if tests_run and int(tests_run.group(1)) == 0:
            return "FAIL", "0 tests executed"
        return "PASS", f"OK ({count} test{'s' if count != 1 else ''})"
    if tests_run is not None:
        ran = int(tests_run.group(1))
        if ran <= 0:
            return "FAIL", "0 tests executed"
        return "FAIL", "instrumentation did not report passing tests"
    return "FAIL", "instrumentation output missing passing test result"


def _instrument(
    device: Device,
    method: str,
    extras: dict[str, Any],
    evidence: list[dict[str, Any]],
) -> tuple[str, str, str]:
    selector = f"{C.TEST_CLASS}#{method}"
    args: list[str] = [
        "shell",
        "am",
        "instrument",
        "-w",
        "-e",
        "class",
        selector,
    ]
    for key, value in extras.items():
        args.extend(["-e", key, str(value)])
    args.append(C.INSTRUMENTATION_COMPONENT)
    code, stdout, stderr = device.run(
        args,
        evidence,
        timeout=device.instrument_timeout,
        kind="instrumentation",
        label=method,
    )
    status, reason = evaluate_instrumentation(code, stdout, stderr)
    return status, reason, _combined(stdout, stderr)


def _result(
    status: str,
    reason: str,
    evidence: list[dict[str, Any]],
    actual: Any = None,
) -> dict[str, Any]:
    return {
        "status": status,
        "reason": reason,
        "actual": actual,
        "evidence": evidence,
    }


def _probe_simple(
    device: Device,
    method: str,
    evidence: list[dict[str, Any]],
    *,
    extras: dict[str, Any] | None = None,
) -> dict[str, Any]:
    token = secrets.token_hex(8)
    merged = {"offline_token": token}
    if extras:
        merged.update(extras)
    status, reason, actual = _instrument(device, method, merged, evidence)
    return _result(status, reason, evidence, actual or None)


def _parse_permission_state(dump: str, permission: str) -> bool | None:
    match = re.search(
        rf"(?m)^\s*{re.escape(permission)}:\s+granted=(true|false)\b", dump
    )
    if match is None:
        return None
    return match.group(1) == "true"


def _get_permission_state(
    device: Device,
    permission: str,
    evidence: list[dict[str, Any]],
) -> bool:
    code, stdout, stderr = device.run(
        ["shell", "dumpsys", "package", C.TARGET_PACKAGE],
        evidence,
        label="permission-snapshot",
    )
    if code != 0:
        raise SetupBlocked(
            f"无法读取 {C.TARGET_PACKAGE} 权限状态：dumpsys 退出 {code}: "
            f"{_combined(stdout, stderr)}"
        )
    state = _parse_permission_state(stdout, permission)
    if state is None:
        raise SetupBlocked(
            f"dumpsys package 输出中找不到 {permission} 的 granted 状态（拒绝猜测原状态）"
        )
    return state


def _set_permission(
    device: Device,
    permission: str,
    granted: bool,
    evidence: list[dict[str, Any]],
) -> None:
    verb = "grant" if granted else "revoke"
    code, stdout, stderr = device.run(
        ["shell", "pm", verb, C.TARGET_PACKAGE, permission],
        evidence,
        label=f"permission-{verb}",
    )
    text = _combined(stdout, stderr)
    if code != 0 or re.search(r"(?i)\b(error|exception|securityexception)\b", text):
        raise SetupBlocked(
            f"pm {verb} {permission} 失败（退出 {code}）：{text or '无输出'}"
        )


def _run_with_permission_wrapper(
    device: Device,
    evidence: list[dict[str, Any]],
    inner: Callable[[], dict[str, Any]],
) -> dict[str, Any]:
    permission = C.RUNTIME_PERMISSIONS["images"]
    original: bool | None = None
    changed = False
    try:
        original = _get_permission_state(device, permission, evidence)
        if not original:
            _set_permission(device, permission, True, evidence)
            changed = True
        result = inner()
    except SetupBlocked as exc:
        result = _result("BLOCKED", str(exc), evidence)
    except StepFailure as exc:
        result = _result("FAIL", str(exc), evidence)
    except Exception as exc:  # noqa: BLE001
        result = _result("FAIL", f"runner error: {type(exc).__name__}: {exc}", evidence)
    finally:
        restore_error: str | None = None
        if changed and original is not None:
            try:
                _set_permission(device, permission, original, evidence)
            except Exception as exc:  # noqa: BLE001
                restore_error = f"{type(exc).__name__}: {exc}"
        else:
            restore_error = None
    if restore_error is not None:
        if result.get("status") == "PASS":
            result["status"] = "FAIL"
            result["reason"] = f"权限恢复失败：{restore_error}"
        else:
            result["reason"] = f"{result.get('reason', '')}; 权限恢复失败：{restore_error}".strip("; ")
    return result


def _run_pair(
    device: Device,
    evidence: list[dict[str, Any]],
    *,
    first_method: str,
    last_method: str,
    between: Callable[[], None],
    token: str,
) -> dict[str, Any]:
    extras = {"offline_token": token}
    status1, reason1, actual1 = _instrument(device, first_method, extras, evidence)
    if status1 != "PASS":
        return _result(status1, f"阶段一失败：{reason1}", evidence, actual1 or None)
    try:
        between()
    except StepFailure as exc:
        return _result("FAIL", f"背景切换失败：{exc}", evidence, actual1 or None)
    except SetupBlocked as exc:
        return _result("BLOCKED", str(exc), evidence, actual1 or None)
    status2, reason2, actual2 = _instrument(
        device, last_method, {**extras, "offline_cleanup": "1"}, evidence
    )
    if status2 != "PASS":
        return _result(status2, f"阶段二失败：{reason2}", evidence, actual2 or None)
    return _result(
        "PASS",
        f"两阶段通过：{reason1} / {reason2}",
        evidence,
        f"--- {first_method} ---\n{actual1}\n--- {last_method} ---\n{actual2}",
    )


def _run_home(device: Device, evidence: list[dict[str, Any]], sleep: Callable[[float], None], token: str) -> dict[str, Any]:
    def between() -> None:
        _shell(device, ["input", "keyevent", "KEYCODE_HOME"], evidence, label="home")
        sleep(1.0)
        # 记录当前前台 Activity 供报告核验；不要求特定桌面包名，只拒绝目标页仍在前台。
        _, activities, _ = _shell(
            device, ["dumpsys", "activity", "activities"], evidence, label="home-dumpsys"
        )
        if re.search(r"ResumedActivity:\s*ActivityRecord\{[^}]*\s" + re.escape(C.TARGET_PACKAGE) + r"/", activities):
            raise StepFailure("按 HOME 后目标应用 Activity 仍在 ResumedActivity")

    return _run_pair(
        device,
        evidence,
        first_method="testCh48HomeStart",
        last_method="testCh48HomeVerify",
        between=between,
        token=token,
    )


def _screen_is_off(dump: str) -> bool:
    return bool(
        re.search(
            r"mWakefulness=Asleep|Display Power:\s*state=OFF|mScreenState=OFF|mInteractive=false",
            dump,
        )
    )


def _run_lock(device: Device, evidence: list[dict[str, Any]], sleep: Callable[[float], None], token: str) -> dict[str, Any]:
    def between() -> None:
        _shell(device, ["input", "keyevent", "KEYCODE_SLEEP"], evidence, label="lock")
        asleep = False
        for _ in range(6):
            sleep(0.5)
            _, dump, _ = _shell(device, ["dumpsys", "power"], evidence, label="lock-power")
            if _screen_is_off(dump):
                asleep = True
                break
        if not asleep:
            raise StepFailure("发送 KEYCODE_SLEEP 后未观察到屏幕关闭/休眠状态")
        sleep(1.0)
        _shell(device, ["input", "keyevent", "KEYCODE_WAKEUP"], evidence, label="wake")
        _shell(device, ["wm", "dismiss-keyguard"], evidence, label="unlock")
        sleep(0.5)

    return _run_pair(
        device,
        evidence,
        first_method="testCh49LockStart",
        last_method="testCh49LockVerify",
        between=between,
        token=token,
    )


def _pids(text: str) -> set[str]:
    return {part for part in text.split() if part.isdigit()}


def _run_process_reclaim(
    device: Device,
    evidence: list[dict[str, Any]],
    sleep: Callable[[float], None],
    token: str,
    kill_timeout: float,
) -> dict[str, Any]:
    def between() -> None:
        _shell(device, ["input", "keyevent", "KEYCODE_HOME"], evidence, label="home-before-kill")
        sleep(0.5)
        _, before_text, _ = _shell(device, ["pidof", C.TARGET_PACKAGE], evidence, label="pid-before", required=False)
        before = _pids(before_text)
        killed = False
        if before:
            _shell(device, ["am", "kill", C.TARGET_PACKAGE], evidence, label="am-kill")
            max_polls = max(1, int(kill_timeout / 0.3) + 1)
            for _ in range(max_polls):
                sleep(0.3)
                _, after_text, _ = _shell(device, ["pidof", C.TARGET_PACKAGE], evidence, label="pid-after", required=False)
                after = _pids(after_text)
                if not (before & after):
                    killed = True
                    break
            if not killed:
                # 仅对 debug 包使用 run-as 直接杀进程，避免 force-stop 清除持久任务语义。
                pid = sorted(before)[0]
                _shell(
                    device,
                    ["run-as", C.TARGET_PACKAGE, "sh", "-c", f"kill -9 {pid}"],
                    evidence,
                    label="run-as-kill",
                    required=False,
                )
                for _ in range(max(1, min(3, int(min(2.0, kill_timeout) / 0.3) + 1))):
                    sleep(0.3)
                    _, after_text, _ = _shell(device, ["pidof", C.TARGET_PACKAGE], evidence, label="pid-after", required=False)
                    after = _pids(after_text)
                    if not (before & after):
                        killed = True
                        break
            if not killed:
                raise StepFailure(f"无法回收目标进程（存活 PID {sorted(before)}）")
        else:
            # 不允许把此情形伪装成 am kill；阶段二仍会校验新 PID 与阶段一记录不同。
            evidence.append({
                "kind": "host-note",
                "label": "process-reclaim",
                "stdout": "instrumentation 退出后目标进程已不存在，未重复执行 am kill",
                "returncode": 0,
            })
        sleep(0.3)

    return _run_pair(
        device,
        evidence,
        first_method="testCh50ProcessStart",
        last_method="testCh50ProcessVerify",
        between=between,
        token=token,
    )


def _run_permission_changes(device: Device, evidence: list[dict[str, Any]]) -> dict[str, Any]:
    perms = [
        C.RUNTIME_PERMISSIONS["images"],
        C.RUNTIME_PERMISSIONS["contacts"],
    ]
    originals: dict[str, bool] = {}
    actuals: list[str] = []
    result: dict[str, Any] = _result("FAIL", "权限变化场景未执行", evidence)
    try:
        for perm in perms:
            originals[perm] = _get_permission_state(device, perm, evidence)

        image_token = secrets.token_hex(8)
        contact_token = secrets.token_hex(8)
        steps = [
            ("images", "denied", "baseline", False),
            ("images", "granted", "granted", False),
            ("images", "denied", "revoked", True),
            ("contacts", "denied", "baseline", False),
            ("contacts", "granted", "granted", True),
        ]
        current_perm: str | None = None
        current_granted: bool | None = None
        for permission_id, expected, step, cleanup in steps:
            perm_name = C.RUNTIME_PERMISSIONS[permission_id]
            want_granted = expected == "granted"
            if current_perm != perm_name or current_granted != want_granted:
                _set_permission(device, perm_name, want_granted, evidence)
                current_perm, current_granted = perm_name, want_granted
            token = image_token if permission_id == "images" else contact_token
            status, reason, actual = _instrument(
                device,
                "testCh51PermissionStep",
                {
                    "offline_token": token,
                    "offline_permission": permission_id,
                    "offline_expect": expected,
                    "offline_step": step,
                    "offline_cleanup": "1" if cleanup else "0",
                },
                evidence,
            )
            actuals.append(f"[{permission_id}:{step}] {reason}\n{actual}")
            if status != "PASS":
                result = _result(
                    status,
                    f"权限步骤 {permission_id}:{step} 失败：{reason}",
                    evidence,
                    "\n".join(actuals),
                )
                break
        else:
            result = _result(
                "PASS", "权限拒绝/授予/撤销联动全部通过", evidence, "\n".join(actuals)
            )
    except SetupBlocked as exc:
        result = _result("BLOCKED", str(exc), evidence, "\n".join(actuals) or None)
    except StepFailure as exc:
        result = _result("FAIL", str(exc), evidence, "\n".join(actuals) or None)
    except Exception as exc:  # noqa: BLE001
        result = _result(
            "FAIL", f"runner error: {type(exc).__name__}: {exc}", evidence, "\n".join(actuals) or None
        )
    finally:
        restore_errors: list[str] = []
        for perm, state in originals.items():
            try:
                _set_permission(device, perm, state, evidence)
            except Exception as exc:  # noqa: BLE001
                restore_errors.append(f"{perm}={state}: {exc}")
        if restore_errors:
            msg = "权限恢复失败：" + "; ".join(restore_errors)
            if result.get("status") == "PASS":
                result["status"] = "FAIL"
                result["reason"] = msg
            else:
                result["reason"] = f"{result.get('reason', '')}; {msg}".strip("; ")
    return result


def _run_chapter(
    device: Device,
    chapter: str,
    *,
    sleep: Callable[[float], None],
    kill_timeout: float,
) -> dict[str, Any]:
    evidence: list[dict[str, Any]] = []
    method = C.CHAPTER_METHODS[chapter]

    def simple() -> dict[str, Any]:
        return _probe_simple(device, method, evidence)

    def media_wrapped() -> dict[str, Any]:
        return _run_with_permission_wrapper(device, evidence, simple)

    if chapter == "CH51":
        return _run_permission_changes(device, evidence)
    if chapter == "CH48":
        token = secrets.token_hex(8)
        return _run_with_permission_wrapper(
            device,
            evidence,
            lambda: _run_home(device, evidence, sleep, token),
        )
    if chapter == "CH49":
        token = secrets.token_hex(8)
        return _run_with_permission_wrapper(
            device,
            evidence,
            lambda: _run_lock(device, evidence, sleep, token),
        )
    if chapter == "CH50":
        token = secrets.token_hex(8)
        return _run_with_permission_wrapper(
            device,
            evidence,
            lambda: _run_process_reclaim(device, evidence, sleep, token, kill_timeout),
        )
    if chapter in _NEEDS_MEDIA:
        return _run_with_permission_wrapper(device, evidence, simple)
    return simple()


def _preflight(
    device: Device,
    report: dict[str, Any],
) -> tuple[bool, str]:
    evidence: list[dict[str, Any]] = report["preflight"]["evidence"]
    serial = device.serial
    if not serial or not serial.strip() or any(ch.isspace() for ch in serial.strip()):
        return False, "invalid device serial"
    serial = serial.strip()
    if not serial.startswith("emulator-"):
        return False, "serial is not an explicit emulator serial (must start with 'emulator-')"

    code, stdout, stderr = device.run(
        ["shell", "getprop", "ro.kernel.qemu"], evidence, label="emulator-guard"
    )
    if code != 0:
        return False, f"device unavailable: adb getprop exited {code}: {_combined(stdout, stderr)}"
    if stdout.strip() != "1":
        return False, f"device is not an emulator (ro.kernel.qemu={stdout.strip()!r})"

    for prop in (
        "ro.build.version.release",
        "ro.build.version.sdk",
        "ro.build.fingerprint",
        "ro.product.model",
    ):
        c, o, _ = device.run(["shell", "getprop", prop], evidence, label=f"env-{prop}")
        report["environment"][prop] = o.strip() if c == 0 else None

    for package, role in ((C.TARGET_PACKAGE, "target"), (C.TEST_PACKAGE, "test")):
        c, o, e = device.run(["shell", "pm", "path", package], evidence, label=f"pm-path-{role}")
        lines = [line.strip() for line in o.splitlines() if line.strip()]
        if c != 0 or not any(line.startswith("package:") for line in lines):
            return False, (
                f"{role} package not installed: {package} "
                f"(exit={c}, output={_combined(o, e) or 'empty'})"
            )
    return True, ""


def _normalize_cases(cases: Any) -> list[str]:
    if cases is None:
        raw = ["all"]
    elif isinstance(cases, str):
        raw = [part.strip() for part in cases.split(",") if part.strip()]
    else:
        raw = [str(part).strip() for part in cases if str(part).strip()]
    if not raw or any(part.lower() == "all" for part in raw):
        return list(C.ALL_CHAPTERS)
    result: list[str] = []
    for part in raw:
        upper = part.upper()
        if upper not in result:
            result.append(upper)
    return result


def run_acceptance(
    serial: str,
    cases: Any = "all",
    *,
    runner: Runner | None = None,
    report_path: str | Path | None = None,
    sleep: Callable[[float], None] = time.sleep,
    adb_timeout: float = DEFAULT_ADB_TIMEOUT,
    instrument_timeout: float = DEFAULT_INSTRUMENT_TIMEOUT,
    kill_timeout: float = DEFAULT_KILL_TIMEOUT,
) -> dict[str, Any]:
    case_ids = _normalize_cases(cases)
    device = Device(
        serial,
        runner=runner,
        adb_timeout=adb_timeout,
        instrument_timeout=instrument_timeout,
    )
    report: dict[str, Any] = {
        "schema": "offline-acceptance/v1",
        "generated_at": _now_iso(),
        "serial": serial,
        "cases_order": case_ids,
        "environment": {},
        "contract": {
            "management_class": C.MANAGEMENT_CLASS,
            "methods": list(C.MANAGEMENT_METHODS),
            "model_ids": list(C.MODEL_IDS),
            "permission_ids": list(C.PERMISSION_IDS),
            "source_ids": list(C.SOURCE_IDS),
            "chapters": dict(C.CHAPTER_METHODS),
        },
        "preflight": {"status": "PENDING", "reason": "", "evidence": []},
        "results": {},
    }
    preflight_ok, preflight_reason = _preflight(device, report)
    report["preflight"]["status"] = "PASS" if preflight_ok else "BLOCKED"
    report["preflight"]["reason"] = preflight_reason

    if not preflight_ok:
        for chapter in case_ids:
            report["results"][chapter] = _result(
                "BLOCKED",
                preflight_reason,
                [],
                None,
            )
    else:
        for chapter in case_ids:
            if chapter not in C.CHAPTER_METHODS:
                report["results"][chapter] = _result(
                    "BLOCKED",
                    f"unknown chapter: {chapter}",
                    [],
                    None,
                )
                continue
            try:
                report["results"][chapter] = _run_chapter(
                    device,
                    chapter,
                    sleep=sleep,
                    kill_timeout=kill_timeout,
                )
            except Exception as exc:  # noqa: BLE001 - 未预期异常不能伪装 PASS
                report["results"][chapter] = _result(
                    "FAIL",
                    f"runner error: {type(exc).__name__}: {exc}",
                    [],
                    None,
                )

    report["commands"] = [
        {"serial": s, "args": args} for s, args in device.calls
    ]
    report["all_passed"] = (
        preflight_ok
        and bool(report["results"])
        and all(item.get("status") == "PASS" for item in report["results"].values())
    )
    if report_path is not None:
        path = Path(report_path)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return report


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--serial", required=True, help="明确指定的隔离模拟器序列号（必须形如 emulator-XXXX）")
    parser.add_argument("--cases", default="all", help="all 或逗号分隔 CH41..CH52")
    parser.add_argument("--report", help="JSON 报告输出路径；不指定时打印到 stdout")
    parser.add_argument("--instrument-timeout", type=float, default=DEFAULT_INSTRUMENT_TIMEOUT)
    args = parser.parse_args(argv)

    report = run_acceptance(
        args.serial,
        args.cases,
        report_path=args.report,
        instrument_timeout=args.instrument_timeout,
    )
    preflight = report["preflight"]
    print(f"preflight: {preflight['status']} {preflight['reason']}".rstrip())
    for chapter, result in report["results"].items():
        print(f"{chapter}: {result['status']} - {result['reason']}")
    if args.report:
        print(f"report: {args.report}")
    else:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0 if report["all_passed"] else 1


if __name__ == "__main__":  # pragma: no cover
    raise SystemExit(main())
