"""真实 Android instrumentation 用例运行器（仅使用 ``adb -s <serial>``）。

只把有端到端设备证据的 CH 映射到真实设备测试；其余情况明确返回
BLOCKED。设备前置检查与测试执行都通过可注入的 runner 完成，便于白盒
测试不占用真实模拟器。
"""

from __future__ import annotations

import re
import subprocess
from typing import Any, Callable, Iterable

TEST_PACKAGE = "io.github.djasdh.hermes_go.test"
TEST_RUNNER = "android.test.InstrumentationTestRunner"
INSTRUMENTATION_COMPONENT = f"{TEST_PACKAGE}/{TEST_RUNNER}"

TEST_CLASS = "io.github.djasdh.hermes_go.phone.PhoneObjectEndpointDeviceTest"
CASE_TESTS: dict[str, tuple[str, str]] = {
    "CH10": (TEST_CLASS, "testMediaRoundTrip"),
    "CH11": (TEST_CLASS, "testMediaPaging"),
    "CH15": (TEST_CLASS, "testBatch"),
}

ADB_TIMEOUT = 30.0
INSTRUMENT_TIMEOUT = 180.0

Runner = Callable[[str, list[str]], tuple[int, str, str]]
RunResult = dict[str, dict[str, Any]]


def _result(status: str, reason: str, actual: Any = None) -> dict[str, Any]:
    return {"status": status, "reason": reason, "actual": actual}


def _default_runner(serial: str, args: list[str], *, timeout: float) -> tuple[int, str, str]:
    """默认 runner：所有命令都显式带 ``-s <serial>``，不经 shell。"""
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


def _call(
    serial: str,
    args: list[str],
    *,
    runner: Runner | None,
    timeout: float,
) -> tuple[int, str, str]:
    if runner is None:
        return _default_runner(serial, args, timeout=timeout)
    try:
        outcome = runner(serial, list(args))
    except Exception as exc:  # noqa: BLE001 - 注入 runner 异常统一转为 blocked/fail 证据
        return 127, "", str(exc)
    if isinstance(outcome, tuple) and len(outcome) == 3:
        code, out, err = outcome
        return int(code), str(out or ""), str(err or "")
    if isinstance(outcome, subprocess.CompletedProcess):
        return int(outcome.returncode), str(outcome.stdout or ""), str(outcome.stderr or "")
    return 127, "", f"invalid runner result: {type(outcome).__name__}"


def _combined(stdout: str, stderr: str) -> str:
    return (stdout + (("\n" + stderr) if stdout and stderr else stderr)).strip()


def _normalize_ids(ids: Any) -> list[str]:
    if isinstance(ids, str):
        raw_items: Iterable[Any] = ids.split(",")
    elif isinstance(ids, Iterable):
        raw_items = ids
    else:
        return []
    normalized: list[str] = []
    for item in raw_items:
        if not isinstance(item, str):
            text = str(item)
        else:
            text = item
        value = text.strip()
        if value and value not in normalized:
            normalized.append(value)
    return normalized


def _check_emulator(serial: str, runner: Runner | None) -> tuple[bool, str, str]:
    code, stdout, stderr = _call(
        serial,
        ["shell", "getprop", "ro.kernel.qemu"],
        runner=runner,
        timeout=ADB_TIMEOUT,
    )
    output = _combined(stdout, stderr)
    if code != 0:
        return False, f"device unavailable: adb getprop exited {code}", output
    value = stdout.strip()
    if value != "1":
        return False, "device is not an emulator", output
    return True, "", output


def _check_test_installed(serial: str, runner: Runner | None) -> tuple[bool, str, str]:
    code, stdout, stderr = _call(
        serial,
        ["shell", "pm", "path", TEST_PACKAGE],
        runner=runner,
        timeout=ADB_TIMEOUT,
    )
    output = _combined(stdout, stderr)
    if code != 0:
        return False, f"test package check failed: adb pm path exited {code}", output
    lines = [line.strip() for line in stdout.splitlines() if line.strip()]
    installed = any(line.startswith("package:") for line in lines)
    if not installed:
        return False, f"test package not installed: {TEST_PACKAGE}", output
    return True, "", output


def _evaluate_instrumentation(returncode: int, stdout: str, stderr: str) -> tuple[str, str, str]:
    output = _combined(stdout, stderr)
    if returncode != 0:
        return "FAIL", f"instrumentation exited {returncode}", output

    tests_run = re.search(r"Tests run:\s*(\d+)\s*,\s*Failures:\s*(\d+)", output)
    failure_markers = (
        "FAILURES!!!",
        "INSTRUMENTATION_FAILED",
        "Process crashed",
        "Test run failed",
        "AssertionFailedError",
    )
    failures_reported = bool(tests_run and int(tests_run.group(2)) > 0)
    if failures_reported or any(marker in output for marker in failure_markers):
        if tests_run:
            return (
                "FAIL",
                f"tests failed: ran {tests_run.group(1)}, failures {tests_run.group(2)}",
                output,
            )
        return "FAIL", "tests failed", output

    ok_match = re.search(r"\bOK\s*\(\s*(\d+)\s+tests?\s*\)", output)
    if ok_match is not None:
        count = int(ok_match.group(1))
        if count <= 0:
            return "FAIL", "0 tests executed", output
        if tests_run and int(tests_run.group(1)) == 0:
            return "FAIL", "0 tests executed", output
        return "PASS", f"OK ({count} test{'s' if count != 1 else ''})", output

    if tests_run is not None:
        ran = int(tests_run.group(1))
        if ran <= 0:
            return "FAIL", "0 tests executed", output
        return "FAIL", "instrumentation did not report passing tests", output
    return "FAIL", "instrumentation output missing passing test result", output


def run_device(
    serial: str,
    ids: Any,
    *,
    runner: Runner | None = None,
) -> RunResult:
    """运行指定 CH 的真实 Android instrumentation 用例并返回逐项回执。

    返回 ``{case_id: {"status": "PASS" | "BLOCKED" | "FAIL", "reason": ...,
    "actual": ...}}``。只执行有真实端到端测试映射的 CH10/CH11/CH15；
    其他 CH 逐项 BLOCKED。缺少设备、非模拟器或测试未安装时明确 BLOCKED。
    """
    case_ids = _normalize_ids(ids)
    if not case_ids:
        return {}

    results: RunResult = {}
    supported: list[tuple[str, str, str]] = []
    for case_id in case_ids:
        mapping = CASE_TESTS.get(case_id.upper())
        if mapping is None:
            results[case_id] = _result(
                "BLOCKED",
                f"no real device end-to-end evidence for {case_id}",
            )
        else:
            supported.append((case_id, mapping[0], mapping[1]))

    if not supported:
        return {case_id: results[case_id] for case_id in case_ids}

    blocked_reason: str | None = None
    blocked_actual: str = ""
    if not isinstance(serial, str) or not serial.strip() or any(
        char.isspace() for char in serial.strip()
    ):
        blocked_reason = "invalid device serial"
    else:
        serial = serial.strip()
        emulator, reason, actual = _check_emulator(serial, runner)
        if not emulator:
            blocked_reason, blocked_actual = reason, actual
        else:
            installed, reason, actual = _check_test_installed(serial, runner)
            if not installed:
                blocked_reason, blocked_actual = reason, actual

    if blocked_reason is not None:
        for case_id, _, _ in supported:
            results[case_id] = _result("BLOCKED", blocked_reason, blocked_actual or None)
        return {case_id: results[case_id] for case_id in case_ids}

    for case_id, class_name, method_name in supported:
        selector = f"{class_name}#{method_name}"
        code, stdout, stderr = _call(
            serial,
            [
                "shell",
                "am",
                "instrument",
                "-w",
                "-e",
                "class",
                selector,
                INSTRUMENTATION_COMPONENT,
            ],
            runner=runner,
            timeout=INSTRUMENT_TIMEOUT,
        )
        status, reason, actual = _evaluate_instrumentation(code, stdout, stderr)
        results[case_id] = _result(status, reason, actual or None)

    return {case_id: results[case_id] for case_id in case_ids}


__all__ = ["CASE_TESTS", "INSTRUMENTATION_COMPONENT", "TEST_PACKAGE", "run_device"]
