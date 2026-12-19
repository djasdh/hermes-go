#!/usr/bin/env python3
"""离线索引通知行为验收的独立探针入口（仅隔离模拟器 emulator-5582）。

只执行新增的 OfflineIndexNotificationDeviceTest 两项设备行为测试，不运行旧测试。
复用 real_model_probe.py 的真机拒绝守卫、真实权重校验/部署与权限快照能力；
运行前备份并按需临时授予 READ_MEDIA_IMAGES / POST_NOTIFICATIONS，结束后恢复原状态。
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

NOTIFY_TEST_CLASS = "io.github.djasdh.hermes_go.offline.OfflineIndexNotificationDeviceTest"
TEST_METHODS = (
    ("manual_sync", "testManualSyncForegroundNotification", "manual-result.txt", 900.0),
    ("auto_recovery_job", "testAutomaticAndRecoveryJobNotification", "job-result.txt", 900.0),
)
POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"
PERMISSIONS = (base.READ_MEDIA_IMAGES, POST_NOTIFICATIONS)


def _now_iso() -> str:
    return _dt.datetime.now(_dt.timezone.utc).replace(microsecond=0).isoformat()


def run_notify_method(
    device: base.Device,
    method: str,
    diagnostic_file: str,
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
        f"{NOTIFY_TEST_CLASS}#{method}",
        "-e",
        "offline_token",
        secrets.token_hex(8),
        "-e",
        "offline_expect_model_sha256",
        base.MODEL_SHA256,
        base.INSTRUMENTATION_COMPONENT,
    ]
    code, stdout, stderr = device.run(args, timeout=timeout, label=method)
    status, reason = base.evaluate_instrumentation(code, stdout, stderr)
    combined = stdout + ("\n" + stderr if stderr else "")
    text = base.read_app_file(device, f"files/offline-index-notification/{diagnostic_file}")
    return {
        "method": method,
        "test_class": NOTIFY_TEST_CLASS,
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
        "schema": "offline-acceptance-index-notification/v1",
        "generated_at": _now_iso(),
        "serial": args.serial,
        "expected_model": {
            "source_path": str(Path(args.model)),
            "sha256": base.MODEL_SHA256,
            "size_bytes": base.MODEL_SIZE,
        },
        "preflight": {},
        "model": {},
        "permission": {},
        "manual_sync": {"status": "NOT_RUN", "reason": "", "diagnostic": {}},
        "auto_recovery_job": {"status": "NOT_RUN", "reason": "", "diagnostic": {}},
        "all_passed": False,
    }
    device = base.Device(args.serial)
    original_permissions: dict[str, bool] = {}
    changed_permissions: list[str] = []
    restore_error: str | None = None
    exit_code = 1
    try:
        report["preflight"] = base.preflight(device)
        report["model"] = base.ensure_model(device, Path(args.model))

        for permission in PERMISSIONS:
            state = base.permission_state(device, permission)
            if state is None:
                raise base.AdbError(f"无法读取 {permission} 原状态，拒绝猜测")
            original_permissions[permission] = state
            if not state:
                base.set_permission(device, permission, True)
                changed_permissions.append(permission)
        report["permission"] = {
            "original": dict(original_permissions),
            "granted_for_test": list(changed_permissions),
            "restored": None,
        }

        for report_key, method, diagnostic_file, timeout in TEST_METHODS:
            result = run_notify_method(
                device,
                method,
                diagnostic_file,
                timeout=timeout,
            )
            report[report_key] = result

        report["all_passed"] = all(
            report[report_key]["status"] == "PASS"
            for report_key, _, _, _ in TEST_METHODS
        )
        exit_code = 0 if report["all_passed"] else 1
    except Exception as exc:  # noqa: BLE001 - 环境/前置失败明确记录
        report["error"] = f"{type(exc).__name__}: {exc}"
        exit_code = 2
    finally:
        restore_failed: list[str] = []
        for permission in changed_permissions:
            original = original_permissions.get(permission)
            if original is None:
                continue
            try:
                base.set_permission(device, permission, original)
            except Exception as exc:  # noqa: BLE001
                restore_failed.append(f"{permission}: {type(exc).__name__}: {exc}")
        if restore_failed:
            restore_error = "; ".join(restore_failed)
        report.setdefault("permission", {})["restored"] = not restore_failed
        if restore_error:
            report["permission"]["restore_error"] = restore_error
        report["permission"]["after_restore"] = {
            permission: base.permission_state(device, permission)
            for permission in PERMISSIONS
        }
        report["commands"] = device.commands
        report["finished_at"] = _now_iso()
        if args.report:
            path = Path(args.report)
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    print(f"serial: {args.serial}")
    print(f"model: {report.get('model', {}).get('app_private_sha256')}")
    print(f"permission: {json.dumps(report.get('permission', {}), ensure_ascii=False)}")
    for report_key, _, _, _ in TEST_METHODS:
        result = report.get(report_key, {})
        diagnostic = result.get("diagnostic") or {}
        print(
            f"{report_key}: {result.get('status')} - {result.get('reason')} "
            f"(red_missing_management={result.get('red_missing_management')})"
        )
        if diagnostic:
            summary = {
                key: diagnostic.get(key)
                for key in ("status", "error", "notification_found", "notification_never_observed")
                if key in diagnostic
            }
            if result.get("diagnostic_text"):
                print(f"{report_key}_diagnostic_status: {summary}")
                print(f"{report_key}_diagnostic: {result.get('diagnostic_text')}")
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
