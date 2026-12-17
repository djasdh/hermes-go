#!/usr/bin/env python3
"""Synchronize the headless runtime before an ARM64 APK build.

Order matters: bundle the current bridge/src into bridge/dist/bridge.cjs, then
run build_runtime.py against that exact bundle. build_runtime.py refuses a
bundle whose sidecar does not match bridge/src, and --reuse-if-current only
skips runtime/out when its build stamp proves it was generated from the same
bridge source, bundle, builder and lock files.
"""

from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]


def log(message: str) -> None:
    print(f"[build-runtime-assets] {message}", flush=True)


def fail(message: str) -> int:
    print(f"[build-runtime-assets] error: {message}", file=sys.stderr, flush=True)
    return 1


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--abi", default="arm64-v8a", choices=["arm64-v8a"])
    args = parser.parse_args()

    build_script = REPO / "bridge" / "scripts" / "build.mjs"
    bridge_src = REPO / "bridge" / "src"
    bridge_package = REPO / "bridge" / "package.json"
    if not build_script.is_file() or not bridge_src.is_dir() or not bridge_package.is_file():
        return fail(f"missing bridge build prerequisites under {REPO / 'bridge'}")

    node = os.environ.get("HERMES_NODE") or shutil.which("node")
    if not node:
        return fail("Node.js >= 24 is required to build bridge/dist/bridge.cjs but `node` was not found on PATH")
    if not Path(node).is_file() and shutil.which(node) is None:
        return fail(f"cannot execute Node.js: {node}")

    log("building bridge/dist/bridge.cjs from bridge/src")
    bridge_result = subprocess.run([node, str(build_script)], cwd=REPO)
    if bridge_result.returncode != 0:
        return fail(
            "bridge build failed; install bridge dependencies with `cd bridge && npm ci` and retry"
        )

    dist = REPO / "bridge" / "dist" / "bridge.cjs"
    sidecar = REPO / "bridge" / "dist" / "bridge.meta.json"
    if not dist.is_file() or not sidecar.is_file():
        return fail(f"bridge build did not produce {dist} and its bridge.meta.json proof")

    runtime_builder = REPO / "runtime" / "hermes" / "build_runtime.py"
    if not runtime_builder.is_file():
        return fail(f"missing runtime builder: {runtime_builder}")
    log(f"ensuring runtime archive + manifest for {args.abi}")
    runtime_result = subprocess.run(
        [
            sys.executable,
            str(runtime_builder),
            "--abi",
            args.abi,
            "--bridge",
            str(dist),
            "--reuse-if-current",
        ],
        cwd=REPO,
    )
    if runtime_result.returncode != 0:
        return fail(
            f"runtime build for {args.abi} failed (see [hermes-runtime] output above; "
            "uv, runtime/hermes/locks and bridge metadata are required prerequisites)"
        )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
