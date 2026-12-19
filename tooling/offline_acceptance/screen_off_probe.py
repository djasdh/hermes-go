#!/usr/bin/env python3
"""息屏建库独立真实模型验收的可单独运行入口。

只操作隔离模拟器 emulator-5582；只执行
OfflineScreenOffIndexingDeviceTest#testRealModelIndexesAtLeastTwoImagesWhileScreenOff，
不运行旧 CH41–52 或旧真实模型断言。权重与依赖沿用 real_model_probe.py 的守卫。
"""

from __future__ import annotations

import argparse
import datetime as _dt
import json
import secrets
import sys
from pathlib import Path
from typing import Any

try:
    from . import real_model_probe as base
except ImportError:  # 直接执行入口时
    import real_model_probe as base  # type: ignore[no-redef]

SCREEN_TEST_CLASS = "io.github.djasdh.hermes_go.offline.OfflineScreenOffIndexingDeviceTest"
SCREEN_TEST_METHOD = "testRealModelIndexesAtLeastTwoImagesWhileScreenOff"
SCREEN_TIMEOUT = 600.0


def _now_iso() -> str:
    return _dt.datetime.now(_dt.timezone.utc).replace(microsecond=0).isoformat()


def run_screen_off_method(
    device: base.Device,
    *,
    timeout: float = SCREEN_TIMEOUT,
) -> dict[str, Any]:
    args = [
        "shell",
        "am",
        "instrument",
        "-w",
        "-e",
        "class",
        f"{SCREEN_TEST_CLASS}#{SCREEN_TEST_METHOD}",
        "-e",
        "offline_token",
        secrets.token_hex(8),
        "-e",
        "offline_expect_model_sha256",
        base.MODEL_SHA256,
        base.INSTRUMENTATION_COMPONENT,
    ]
    code, stdout, stderr = device.run(args, timeout=timeout, label=SCREEN_TEST_METHOD)
    status, reason = base.evaluate_instrumentation(code, stdout, stderr)
    combined = stdout + ("\n" + stderr if stderr else "")
    text = base.read_app_file(device, "files/offline-real-model/screen-off-result.txt")
    return {
        "method": SCREEN_TEST_METHOD,
        "status": status,
        "reason": reason,
        "returncode": code,
        "stdout": stdout,
        "stderr": stderr,
        "diagnostic_text": text,
        "diagnostic": base.parse_kv(text or ""),
        "red_missing_management": (
            "ClassNotFoundException" in combined
            and "io.github.djasdh.hermes_go.offline.OfflineManagement" in combined
        ),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=base.ALLOWED_SERIAL, help=f"固定只允许 {base.ALLOWED_SERIAL}")
    parser.add_argument("--model", default=str(base.MODEL_HOST), help="本机真实权重路径")
    parser.add_argument("--report", help="JSON 报告输出路径")
    args = parser.parse_args(argv)

    if args.serial != base.ALLOWED_SERIAL:
        print(f"BLOCKED: 只允许隔离模拟器 {base.ALLOWED_SERIAL}，拒绝 {args.serial!r}", file=sys.stderr)
        return 2

    report: dict[str, Any] = {
        "schema": "offline-acceptance-screen-off/v1",
        "generated_at": _now_iso(),
        "serial": args.serial,
        "expected_model": {
            "source_path": str(Path(args.model)),
            "sha256": base.MODEL_SHA256,
            "size_bytes": base.MODEL_SIZE,
        },
        "preflight": {},
        "cpu": {},
        "model": {},
        "screen_off": {"status": "NOT_RUN", "reason": "", "diagnostic": {}},
        "all_passed": False,
    }
    device = base.Device(args.serial)
    original_permission: bool | None = None
    permission_changed = False
    restore_error: str | None = None
    exit_code = 1
    try:
        report["preflight"] = base.preflight(device)
        report["cpu"] = base.collect_cpu(device)
        report["model"] = base.ensure_model(device, Path(args.model))

        original_permission = base.permission_state(device, base.READ_MEDIA_IMAGES)
        if original_permission is None:
            raise base.AdbError("无法读取 READ_MEDIA_IMAGES 原状态，拒绝猜测")
        if not original_permission:
            base.set_permission(device, base.READ_MEDIA_IMAGES, True)
            permission_changed = True
        report["permission"] = {
            "read_media_images_original": original_permission,
            "granted_for_test": True,
        }

        screen_off = run_screen_off_method(device)
        report["screen_off"] = screen_off
        report["all_passed"] = screen_off["status"] == "PASS"
        exit_code = 0 if report["all_passed"] else 1
    except Exception as exc:  # noqa: BLE001
        report["error"] = f"{type(exc).__name__}: {exc}"
        exit_code = 2
    finally:
        if permission_changed and original_permission is not None:
            try:
                base.set_permission(device, base.READ_MEDIA_IMAGES, original_permission)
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
    result = report.get("screen_off", {})
    print(
        f"screen_off: {result.get('status')} - {result.get('reason')} "
        f"(red_missing_management={result.get('red_missing_management')})"
    )
    if result.get("diagnostic"):
        print(f"screen_off_diagnostic: {result.get('diagnostic')}")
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
