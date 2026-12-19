#!/usr/bin/env python3
"""本轮可运行的 RED 预检：确认生产实现 OfflineManagement 尚不存在。

这不是设备证据，只在静态代码层面确认后续设备探针将因缺少生产类而 RED。
找到实现时返回 0，否则打印 RED 原因并返回 1。
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
MAIN_KOTLIN = ROOT / "app/android/app/src/main/kotlin"
EXPECTED_PATH = MAIN_KOTLIN / "io/github/djasdh/hermes_go/offline/OfflineManagement.kt"


def find_implementation() -> Path | None:
    if not MAIN_KOTLIN.exists():
        return None
    pattern = re.compile(r"\bclass\s+OfflineManagement\b")
    for path in sorted(MAIN_KOTLIN.rglob("*.kt")):
        try:
            text = path.read_text(encoding="utf-8")
        except OSError:
            continue
        if pattern.search(text):
            return path
    return None


def main() -> int:
    found = find_implementation()
    if found is None:
        print(
            "RED: 缺少生产类 io.github.djasdh.hermes_go.offline.OfflineManagement "
            f"（期望文件 {EXPECTED_PATH.relative_to(ROOT)}）；设备探针会反射失败，"
            "不能伪造 PASS。"
        )
        return 1
    print(f"FOUND: OfflineManagement 实现位于 {found.relative_to(ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
