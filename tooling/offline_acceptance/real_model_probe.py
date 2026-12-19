#!/usr/bin/env python3
"""真实 embedding 权重 + 6 张合成系统图片的独立设备验收脚本。

只允许操作隔离模拟器 ``emulator-5582``；所有 adb 命令都显式带 ``-s emulator-5582``。
本轮只验证 RED 与记录模拟器 CPU 是否支持真实模型，不修改生产代码、不向仓库加入模型。
权重会被推入并保留在模拟器上供集成后复测。
"""

from __future__ import annotations

import argparse
import datetime as _dt
import hashlib
import json
import re
import secrets
import subprocess
import sys
import time
from pathlib import Path
from typing import Any

ALLOWED_SERIAL = "emulator-5582"
MODEL_HOST = Path("/home/umr/.cache/embeddinggemma-2-740m.litertlm")
MODEL_SHA256 = "e7a8a2204b91e0f96e92960e84a09a89212e1633dcb7575a9bf3378b4df77f4c"
MODEL_SIZE = 484622336
MODEL_TMP_PATH = "/data/local/tmp/embeddinggemma-2-740m.litertlm"
MODEL_APP_NAME = "embeddinggemma-2-740m-litert-lm.litertlm"
MODEL_APP_RELATIVE = f"files/models/{MODEL_APP_NAME}"
TARGET_PACKAGE = "io.github.djasdh.hermes_go"
TEST_PACKAGE = "io.github.djasdh.hermes_go.test"
TEST_CLASS = "io.github.djasdh.hermes_go.offline.OfflineRealModelDeviceTest"
INSTRUMENTATION_COMPONENT = f"{TEST_PACKAGE}/android.test.InstrumentationTestRunner"
CAPABILITY_METHOD = "testCpuModelCapability"
BLACKBOX_METHOD = "testRealModelHomeIndexPauseResumeIncremental"
READ_MEDIA_IMAGES = "android.permission.READ_MEDIA_IMAGES"

ADB_TIMEOUT = 60.0
PUSH_TIMEOUT = 1200.0
HASH_TIMEOUT = 300.0
CAPABILITY_TIMEOUT = 600.0
BLACKBOX_TIMEOUT = 900.0


def _now_iso() -> str:
    return _dt.datetime.now(_dt.timezone.utc).replace(microsecond=0).isoformat()


class AdbError(RuntimeError):
    pass


class Device:
    def __init__(self, serial: str) -> None:
        if serial != ALLOWED_SERIAL:
            raise ValueError(f"只允许 {ALLOWED_SERIAL}，拒绝 serial={serial!r}")
        self.serial = serial
        self.commands: list[dict[str, Any]] = []

    def run(
        self,
        args: list[str],
        *,
        timeout: float = ADB_TIMEOUT,
        check: bool = False,
        label: str | None = None,
    ) -> tuple[int, str, str]:
        if self.serial != ALLOWED_SERIAL:
            raise AdbError("serial guard failed")
        argv = ["adb", "-s", self.serial, *args]
        try:
            completed = subprocess.run(
                argv,
                capture_output=True,
                text=True,
                timeout=timeout,
                check=False,
            )
            code, stdout, stderr = completed.returncode, completed.stdout or "", completed.stderr or ""
        except subprocess.TimeoutExpired as exc:
            code = 124
            stdout = exc.stdout if isinstance(exc.stdout, str) else ""
            stderr = f"timeout after {timeout:g}s"
        except OSError as exc:
            code, stdout, stderr = 127, "", str(exc)
        self.commands.append({
            "serial": self.serial,
            "args": list(args),
            "label": label,
            "timeout": timeout,
            "returncode": code,
            "stdout": stdout,
            "stderr": stderr,
        })
        if check and code != 0:
            raise AdbError(f"adb {' '.join(args[:4])} 退出 {code}: {(stdout + stderr).strip()}")
        return code, stdout, stderr

    def shell(self, command: str, *, timeout: float = ADB_TIMEOUT, check: bool = True,
              label: str | None = None) -> str:
        code, stdout, stderr = self.run(["shell", command], timeout=timeout, label=label)
        if check and code != 0:
            raise AdbError(f"adb shell {command!r} 退出 {code}: {(stdout + stderr).strip()}")
        return stdout


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def parse_sha256_output(text: str) -> str | None:
    for line in text.splitlines():
        match = re.match(r"\s*([0-9a-fA-F]{64})\b", line)
        if match:
            return match.group(1).lower()
    return None


def parse_kv(text: str) -> dict[str, str]:
    result: dict[str, str] = {}
    for line in text.splitlines():
        if "=" in line:
            key, value = line.split("=", 1)
            result[key.strip()] = value.strip()
    return result


def evaluate_instrumentation(returncode: int, stdout: str, stderr: str) -> tuple[str, str]:
    output = (stdout.rstrip("\n") + ("\n" + stderr.rstrip("\n") if stderr else "")).strip()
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
    if (tests_run and (failures > 0 or errors > 0)) or any(marker in output for marker in failure_markers):
        if tests_run:
            detail = f"ran {tests_run.group(1)}, failures {failures}"
            if tests_run.group(3) is not None:
                detail += f", errors {errors}"
            return "FAIL", f"tests failed: {detail}"
        return "FAIL", "tests failed"
    ok = re.search(r"\bOK\s*\(\s*(\d+)\s+tests?\s*\)", output)
    if ok and int(ok.group(1)) > 0:
        return "PASS", f"OK ({ok.group(1)} test{'s' if int(ok.group(1)) != 1 else ''})"
    return "FAIL", "instrumentation output missing passing test result"


def instrument(
    device: Device,
    method: str,
    extras: dict[str, str],
    *,
    timeout: float,
) -> dict[str, Any]:
    args = [
        "shell",
        "am",
        "instrument",
        "-w",
        "-e",
        "class",
        f"{TEST_CLASS}#{method}",
    ]
    for key, value in extras.items():
        args.extend(["-e", key, value])
    args.append(INSTRUMENTATION_COMPONENT)
    code, stdout, stderr = device.run(args, timeout=timeout, label=method)
    status, reason = evaluate_instrumentation(code, stdout, stderr)
    combined = stdout + ("\n" + stderr if stderr else "")
    result: dict[str, Any] = {
        "method": method,
        "status": status,
        "reason": reason,
        "returncode": code,
        "stdout": stdout,
        "stderr": stderr,
        "red_missing_management": (
            "ClassNotFoundException" in combined and "io.github.djasdh.hermes_go.offline.OfflineManagement" in combined
        ),
    }
    return result


def read_app_file(device: Device, relative_path: str) -> str | None:
    code, stdout, stderr = device.run(
        ["shell", f"run-as {TARGET_PACKAGE} cat {relative_path}"],
        check=False,
        label=f"read-{relative_path}",
    )
    if code != 0:
        return None
    return stdout


def permission_state(device: Device, permission: str) -> bool | None:
    code, stdout, stderr = device.run(
        ["shell", "dumpsys", "package", TARGET_PACKAGE],
        check=False,
        label="permission-snapshot",
    )
    if code != 0:
        return None
    match = re.search(rf"(?m)^\s*{re.escape(permission)}:\s+granted=(true|false)\b", stdout)
    return None if match is None else match.group(1) == "true"


def set_permission(device: Device, permission: str, granted: bool) -> None:
    verb = "grant" if granted else "revoke"
    code, stdout, stderr = device.run(
        ["shell", "pm", verb, TARGET_PACKAGE, permission],
        check=False,
        label=f"permission-{verb}",
    )
    text = (stdout + stderr).strip()
    if code != 0 or re.search(r"(?i)\b(error|exception)\b", text):
        raise AdbError(f"pm {verb} {permission} 失败（退出 {code}）：{text}")


def ensure_model(device: Device, local_model: Path) -> dict[str, Any]:
    if not local_model.is_file():
        raise AdbError(f"本地权重不存在：{local_model}")
    local_size = local_model.stat().st_size
    if local_size != MODEL_SIZE:
        raise AdbError(f"本地权重大小不符：{local_size} != {MODEL_SIZE}")
    local_hash = sha256_file(local_model)
    if local_hash != MODEL_SHA256:
        raise AdbError(f"本地权重 SHA-256 不符：{local_hash} != {MODEL_SHA256}")

    tmp_hash: str | None = None
    code, stdout, _ = device.run(
        ["shell", f"sha256sum {MODEL_TMP_PATH}"],
        timeout=HASH_TIMEOUT,
        check=False,
        label="model-tmp-hash-before",
    )
    if code == 0:
        tmp_hash = parse_sha256_output(stdout)
    if tmp_hash != local_hash:
        code, stdout, stderr = device.run(
            ["push", str(local_model), MODEL_TMP_PATH],
            timeout=PUSH_TIMEOUT,
            label="model-push",
        )
        if code != 0:
            raise AdbError(f"adb push 权重失败（退出 {code}）：{(stdout + stderr).strip()}")
    code, stdout, stderr = device.run(
        ["shell", f"sha256sum {MODEL_TMP_PATH}"],
        timeout=HASH_TIMEOUT,
        check=False,
        label="model-tmp-hash-after",
    )
    if code != 0:
        raise AdbError(f"设备端权重哈希失败（退出 {code}）：{(stdout + stderr).strip()}")
    tmp_hash = parse_sha256_output(stdout)
    if tmp_hash != local_hash:
        raise AdbError(f"设备端 /data/local/tmp 权重 SHA-256 不符：{tmp_hash} != {local_hash}")

    deploy_command = (
        f"run-as {TARGET_PACKAGE} sh -c 'mkdir -p files/models && "
        f"cp {MODEL_TMP_PATH} {MODEL_APP_RELATIVE} && chmod 644 {MODEL_APP_RELATIVE}'"
    )
    code, stdout, stderr = device.run(
        ["shell", deploy_command],
        timeout=HASH_TIMEOUT,
        check=False,
        label="model-deploy-app",
    )
    if code != 0:
        raise AdbError(f"复制权重到应用私有目录失败（退出 {code}）：{(stdout + stderr).strip()}")
    code, stdout, stderr = device.run(
        ["shell", f"run-as {TARGET_PACKAGE} /system/bin/sha256sum {MODEL_APP_RELATIVE}"],
        timeout=HASH_TIMEOUT,
        check=False,
        label="model-app-hash",
    )
    if code != 0:
        raise AdbError(f"应用私有权重哈希失败（退出 {code}）：{(stdout + stderr).strip()}")
    app_hash = parse_sha256_output(stdout)
    if app_hash != local_hash:
        raise AdbError(f"应用私有权重 SHA-256 不符：{app_hash} != {local_hash}")
    return {
        "source_path": str(local_model),
        "sha256": local_hash,
        "size_bytes": local_size,
        "device_tmp_path": MODEL_TMP_PATH,
        "device_tmp_sha256": tmp_hash,
        "app_private_relative_path": MODEL_APP_RELATIVE,
        "app_private_sha256": app_hash,
    }


def collect_cpu(device: Device) -> dict[str, Any]:
    abi = device.shell("getprop ro.product.cpu.abi").strip()
    abilist = device.shell("getprop ro.product.cpu.abilist").strip()
    cpuinfo = device.shell("cat /proc/cpuinfo")
    meminfo = device.shell("cat /proc/meminfo")
    model_line = next((line.split(":", 1)[1].strip() for line in cpuinfo.splitlines() if line.startswith("model name")), "")
    flags: set[str] = set()
    for line in cpuinfo.splitlines():
        if line.startswith("flags"):
            flags.update(line.split(":", 1)[1].strip().split())
    mem_total = next((line.split()[1] for line in meminfo.splitlines() if line.startswith("MemTotal:")), None)
    return {
        "abi": abi,
        "abilist": abilist,
        "cpu_model": model_line,
        "cpu_flags": sorted(flags),
        "has_avx": "avx" in flags,
        "has_f16c": "f16c" in flags,
        "has_avx2": "avx2" in flags,
        "mem_total_kb": int(mem_total) if mem_total and mem_total.isdigit() else None,
    }


def preflight(device: Device) -> dict[str, Any]:
    qemu = device.shell("getprop ro.kernel.qemu").strip()
    if qemu != "1":
        raise AdbError(f"目标不是隔离模拟器：ro.kernel.qemu={qemu!r}")
    boot = device.shell("getprop sys.boot_completed").strip()
    if boot != "1":
        raise AdbError(f"模拟器尚未启动完成：sys.boot_completed={boot!r}")
    sdk = device.shell("getprop ro.build.version.sdk").strip()
    release = device.shell("getprop ro.build.version.release").strip()
    fingerprint = device.shell("getprop ro.build.fingerprint").strip()
    for package, role in ((TARGET_PACKAGE, "target"), (TEST_PACKAGE, "test")):
        output = device.shell(f"pm path {package}")
        if "package:" not in output:
            raise AdbError(f"{role} 包未安装：{package}")
    return {"sdk": sdk, "release": release, "fingerprint": fingerprint, "qemu": qemu}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=ALLOWED_SERIAL, help=f"固定只允许 {ALLOWED_SERIAL}")
    parser.add_argument("--model", default=str(MODEL_HOST), help="本机真实权重路径")
    parser.add_argument("--report", help="JSON 报告输出路径")
    args = parser.parse_args(argv)

    if args.serial != ALLOWED_SERIAL:
        print(f"BLOCKED: 只允许隔离模拟器 {ALLOWED_SERIAL}，拒绝 {args.serial!r}", file=sys.stderr)
        return 2

    report: dict[str, Any] = {
        "schema": "offline-acceptance-real-model/v1",
        "generated_at": _now_iso(),
        "serial": args.serial,
        "expected_model": {
            "source_path": str(Path(args.model)),
            "sha256": MODEL_SHA256,
            "size_bytes": MODEL_SIZE,
        },
        "preflight": {},
        "cpu": {},
        "model": {},
        "capability": {"status": "NOT_RUN", "reason": "", "diagnostic": {}},
        "cpu_model_supported": False,
        "blackbox": {"status": "NOT_RUN", "reason": "", "diagnostic": {}, "red_missing_management": False},
        "all_passed": False,
    }
    device = Device(args.serial)
    original_permission: bool | None = None
    permission_changed = False
    restore_error: str | None = None
    exit_code = 1
    try:
        report["preflight"] = preflight(device)
        report["cpu"] = collect_cpu(device)
        report["model"] = ensure_model(device, Path(args.model))

        original_permission = permission_state(device, READ_MEDIA_IMAGES)
        if original_permission is None:
            raise AdbError("无法读取 READ_MEDIA_IMAGES 原状态，拒绝猜测")
        if not original_permission:
            set_permission(device, READ_MEDIA_IMAGES, True)
            permission_changed = True
        report["permission"] = {
            "read_media_images_original": original_permission,
            "granted_for_test": True,
        }

        capability = instrument(
            device,
            CAPABILITY_METHOD,
            {"offline_expect_model_sha256": MODEL_SHA256},
            timeout=CAPABILITY_TIMEOUT,
        )
        capability_text = read_app_file(device, "files/offline-real-model/cpu-capability.txt")
        capability["diagnostic_text"] = capability_text
        capability["diagnostic"] = parse_kv(capability_text or "")
        report["capability"] = capability
        report["cpu_model_supported"] = (
            capability["status"] == "PASS" and capability["diagnostic"].get("status") == "ok"
        )

        blackbox = instrument(
            device,
            BLACKBOX_METHOD,
            {
                "offline_token": secrets.token_hex(8),
                "offline_expect_model_sha256": MODEL_SHA256,
            },
            timeout=BLACKBOX_TIMEOUT,
        )
        blackbox_text = read_app_file(device, "files/offline-real-model/blackbox-result.txt")
        blackbox["diagnostic_text"] = blackbox_text
        blackbox["diagnostic"] = parse_kv(blackbox_text or "")
        if blackbox["red_missing_management"] and blackbox["diagnostic"].get("error"):
            blackbox["red_missing_management"] = "OfflineManagement" in blackbox["diagnostic"]["error"]
        report["blackbox"] = blackbox

        report["all_passed"] = bool(
            report["cpu_model_supported"] and blackbox["status"] == "PASS"
        )
        exit_code = 0 if report["all_passed"] else 1
    except Exception as exc:  # noqa: BLE001 - 环境/前置失败明确记录
        report["error"] = f"{type(exc).__name__}: {exc}"
        exit_code = 2
    finally:
        if permission_changed and original_permission is not None:
            try:
                set_permission(device, READ_MEDIA_IMAGES, original_permission)
                report.setdefault("permission", {})["restored"] = True
            except Exception as exc:  # noqa: BLE001
                restore_error = f"{type(exc).__name__}: {exc}"
                report.setdefault("permission", {})["restored"] = False
                report.setdefault("permission", {})["restore_error"] = restore_error
        report["commands"] = device.commands
        report["finished_at"] = _now_iso()
        if args.report:
            path = Path(args.report)
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    print(f"serial: {args.serial}")
    print(f"cpu: {report.get('cpu', {})}")
    print(f"model: {report.get('model', {})}")
    cpu_support = "SUPPORTED" if report.get("cpu_model_supported") else "UNSUPPORTED_OR_NOT_VERIFIED"
    print(f"cpu_model_supported: {cpu_support}")
    cap = report.get("capability", {})
    print(f"capability: {cap.get('status')} - {cap.get('reason')}")
    if cap.get("diagnostic"):
        print(f"capability_diagnostic: {cap.get('diagnostic')}")
    blackbox = report.get("blackbox", {})
    print(
        f"blackbox: {blackbox.get('status')} - {blackbox.get('reason')} "
        f"(red_missing_management={blackbox.get('red_missing_management')})"
    )
    if blackbox.get("diagnostic"):
        print(f"blackbox_diagnostic: {blackbox.get('diagnostic')}")
    if report.get("error"):
        print(f"error: {report['error']}")
    if restore_error:
        print(f"permission_restore_error: {restore_error}")
    if args.report:
        print(f"report: {args.report}")
    else:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    return exit_code


if __name__ == "__main__":
    raise SystemExit(main())
