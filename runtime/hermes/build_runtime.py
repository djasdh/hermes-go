#!/usr/bin/env python3
"""Build the Hermes Go ARM64 PRoot runtime.

Cross-platform (Windows/macOS/Linux) builder: it only downloads archives and
extracts/writes files, so no ARM64 code is executed on the build host.

Outputs (consumed by app/android/app/build.gradle.kts):

  runtime/out/<abi>/assets/runtime/hermes-rootfs-<abi>.tar.xz
  runtime/out/<abi>/assets/runtime/hermes-manifest.json
  runtime/out/<abi>/jniLibs/<abi>/lib{proot,proot-loader,talloc,android-shmem}.so

Run from the repository root:

  python runtime/hermes/build_runtime.py --abi arm64-v8a
  python runtime/hermes/build_runtime.py --hermes-source <extracted hermes-agent>
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.request
from pathlib import Path, PurePosixPath
from typing import Any, Mapping

REPO = Path(__file__).resolve().parents[2]
DEFAULT_OUT = REPO / "runtime" / "out"
DEFAULT_CACHE = REPO / "runtime" / ".cache"
RUNTIME_CONTRACT_PATH = REPO / "bridge" / "runtime.json"
VERSION_PATTERN = re.compile(r"\A[A-Za-z0-9][A-Za-z0-9._-]{0,127}\Z")
BRIDGE_SHA_PREFIX_LENGTH = 16


class RuntimeContractError(ValueError):
    """Raised when bridge/runtime.json does not satisfy the build contract."""


def _require_text(value: Any, field: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise RuntimeContractError(f"{field} must be a non-empty string")
    return value


def _require_positive_int(value: Any, field: str) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value <= 0:
        raise RuntimeContractError(f"{field} must be a positive integer")
    return value


def load_runtime_contract(path: Path = RUNTIME_CONTRACT_PATH) -> dict[str, Any]:
    """Load and validate the shared runtime metadata manifest."""
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        raise RuntimeContractError(f"cannot read {path}: {error}") from error
    if not isinstance(data, dict):
        raise RuntimeContractError(f"{path} must contain a JSON object")
    if data.get("schema") != 1:
        raise RuntimeContractError("schema must be 1")
    _require_text(data.get("runtime"), "runtime")
    _require_positive_int(data.get("protocolVersion"), "protocolVersion")
    _require_text(data.get("hostVersion"), "hostVersion")
    _require_text(data.get("pythonVersion"), "pythonVersion")

    upstream = data.get("upstream")
    if not isinstance(upstream, dict):
        raise RuntimeContractError("upstream must be a JSON object")
    for field in ("project", "hermesVersion", "hermesCommit", "sharedCommit", "desktopCommit"):
        _require_text(upstream.get(field), f"upstream.{field}")

    node = data.get("node")
    if not isinstance(node, dict):
        raise RuntimeContractError("node must be a JSON object")
    _require_positive_int(node.get("minimumMajor"), "node.minimumMajor")
    _require_text(node.get("testedVersion"), "node.testedVersion")

    capabilities = data.get("capabilities")
    if not isinstance(capabilities, list) or not capabilities:
        raise RuntimeContractError("capabilities must be a non-empty list")
    seen: set[str] = set()
    for index, capability in enumerate(capabilities):
        text = _require_text(capability, f"capabilities[{index}]")
        if text in seen:
            raise RuntimeContractError(f"duplicate capability: {text}")
        seen.add(text)
    return data


RUNTIME_CONTRACT = load_runtime_contract()
PROTOCOL_VERSION = RUNTIME_CONTRACT["protocolVersion"]
HOST_VERSION = RUNTIME_CONTRACT["hostVersion"]
HERMES_VERSION = RUNTIME_CONTRACT["upstream"]["hermesVersion"]
HERMES_COMMIT = RUNTIME_CONTRACT["upstream"]["hermesCommit"]
SHARED_COMMIT = RUNTIME_CONTRACT["upstream"]["sharedCommit"]
DESKTOP_COMMIT = RUNTIME_CONTRACT["upstream"]["desktopCommit"]
NODE_VERSION = RUNTIME_CONTRACT["node"]["testedVersion"]
NODE_MINIMUM_MAJOR = RUNTIME_CONTRACT["node"]["minimumMajor"]
PYTHON_VERSION = RUNTIME_CONTRACT["pythonVersion"]
CAPABILITIES = tuple(RUNTIME_CONTRACT["capabilities"])
UBUNTU_VERSION = "24.04.5"
PBS_RELEASE = "20261211"
PROOT_VERSION = "5.1.107.105"
TALLOC_VERSION = "2.5.0"
SHMEM_VERSION = "0.7"

ABI = {
    "arm64-v8a": {
        "ubuntu": "arm64",
        "node": "arm64",
        "termux": "aarch64",
        "platform": "aarch64-unknown-linux-gnu",
        "uname_m": "aarch64",
    },
}

PIN = {
    f"ubuntu-base-{UBUNTU_VERSION}-base-arm64.tar.gz": "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2",
    f"node-v{NODE_VERSION}-linux-arm64.tar.xz": "dbabf7a1cbf947e6059ffad2c27b80041db97dea1e553b62afdee7f13fca336e",
    f"cpython-{PYTHON_VERSION}+{PBS_RELEASE}-aarch64-unknown-linux-gnu-install_only_stripped.tar.gz":
        "e3f52f9be7062b915c5c45d3d7f91dd757f3e28c9ad4e76d19f8fc75b0c8797e",
    f"proot_{PROOT_VERSION}_aarch64.deb": "da329490a50b9708d3be17357013cb3cd1c20b84c1849b51d437cb19ea2b1439",
    f"libtalloc_{TALLOC_VERSION}_aarch64.deb": "556591f43bb773ad8777e1a29522640866a55f95dab71914418b94a8c58ad5a7",
    f"libandroid-shmem_{SHMEM_VERSION}_aarch64.deb": "0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6",
    f"hermes-agent-{HERMES_VERSION}.tar.gz": "58ea134a2a8805555c71f23abbcd95693c4d84e007138a14f2894c5c24d64b5a",
}


def log(message: str) -> None:
    print(f"[hermes-runtime] {message}", flush=True)


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def is_safe_version(version: str) -> bool:
    """Match the Kotlin HermesRuntimePaths version-directory contract."""
    return bool(VERSION_PATTERN.fullmatch(version))


def build_runtime_version(contract: Mapping[str, Any], bridge_digest: str) -> str:
    """Build a versioned runtime id from the manifest contract and Bridge JS."""
    if not re.fullmatch(r"[0-9a-fA-F]{64}", bridge_digest):
        raise ValueError("bridge_digest must be a full SHA-256 hex digest")
    upstream = contract["upstream"]
    node = contract["node"]
    runtime_version = (
        f"p0-3-hermes{upstream['hermesVersion']}-host{contract['hostVersion']}"
        f"-node{node['testedVersion']}-python{contract['pythonVersion']}"
        f"-{bridge_digest.lower()[:BRIDGE_SHA_PREFIX_LENGTH]}"
    )
    if not is_safe_version(runtime_version):
        raise RuntimeContractError(f"unsafe runtimeVersion: {runtime_version}")
    return runtime_version


def build_manifest(
    contract: Mapping[str, Any],
    *,
    abi: str,
    archive_name: str,
    archive_bytes: int,
    archive_sha256: str,
    uncompressed_bytes: int,
    bridge_digest: str,
) -> dict[str, Any]:
    """Create hermes-manifest.json from bridge/runtime.json and built artifacts."""
    upstream = contract["upstream"]
    node = contract["node"]
    return {
        "schema": 1,
        "runtime": contract["runtime"],
        "protocolVersion": contract["protocolVersion"],
        "hostVersion": contract["hostVersion"],
        "runtimeVersion": build_runtime_version(contract, bridge_digest),
        "abi": abi,
        "archive": archive_name,
        "archiveBytes": archive_bytes,
        "archiveSha256": archive_sha256,
        "uncompressedBytes": uncompressed_bytes,
        "hermesVersion": upstream["hermesVersion"],
        "hermesCommit": upstream["hermesCommit"],
        "sharedCommit": upstream["sharedCommit"],
        "desktopCommit": upstream["desktopCommit"],
        "nodeVersion": node["testedVersion"],
        "nodeMinimumMajor": node["minimumMajor"],
        "pythonVersion": contract["pythonVersion"],
        "bridgeVersion": contract["hostVersion"],
        "capabilities": list(contract["capabilities"]),
        "bridge": "/opt/hermes-go/bridge/bridge.cjs",
        "hermes": "/opt/hermes-go/bin/hermes",
        "node": "/opt/hermes-go/bin/node",
    }


def download(url: str, destination: Path, expected: str | None = None, mirrors: tuple[str, ...] = ()) -> Path:
    destination.parent.mkdir(parents=True, exist_ok=True)
    if destination.is_file() and (expected is None or sha256(destination) == expected):
        return destination
    errors: list[str] = []
    for candidate in (url, *mirrors):
        try:
            log(f"download {candidate}")
            request = urllib.request.Request(candidate, headers={"User-Agent": "hermes-go-runtime-builder/1"})
            with urllib.request.urlopen(request, timeout=120) as response, destination.open("wb") as output:
                shutil.copyfileobj(response, output, length=1024 * 1024)
            if expected is not None and sha256(destination) != expected:
                raise ValueError(f"sha256 mismatch (wanted {expected}, got {sha256(destination)})")
            return destination
        except Exception as error:  # noqa: BLE001 - report every mirror
            errors.append(f"{candidate}: {error}")
            destination.unlink(missing_ok=True)
    raise SystemExit("download failed:\n  " + "\n  ".join(errors))


def extract_tar(archive: Path, destination: Path) -> dict[str, int]:
    """Extract an archive and remember the source modes for the later re-pack."""
    modes: dict[str, int] = {}
    destination.mkdir(parents=True, exist_ok=True)
    with tarfile.open(archive, "r:*") as tar:
        for member in tar:
            # A few terminfo entries carry names NTFS cannot create (and the
            # runtime does not need terminfo): skip the whole tree.
            if member.name.startswith("python/share/terminfo/") or "/terminfo/" in member.name:
                continue
            if any(ord(char) < 32 for char in member.name):
                continue
            # Ubuntu base contains absolute symlinks (/usr/bin/mawk): they are
            # inside the guest rootfs and must be preserved verbatim.
            tar.extract(member, destination, set_attrs=True, filter="fully_trusted")
            relative = PurePosixPath(member.name).as_posix()
            modes[relative] = member.mode
    return modes


def extract_deb(archive: Path, destination: Path) -> None:
    """Extract a .deb's data.tar.* without dpkg/ar tools."""
    with archive.open("rb") as stream:
        if stream.read(8) != b"!<arch>\n":
            raise ValueError(f"{archive.name} is not an ar archive")
        data: bytes | None = None
        while True:
            header = stream.read(60)
            if len(header) < 60:
                break
            name = header[:16].decode("ascii", "replace").strip().rstrip("/")
            size_text = header[48:58].decode("ascii", "replace").strip()
            size = int(size_text or "0")
            payload = stream.read(size)
            if size % 2:
                stream.read(1)
            if name.startswith("data.tar"):
                data = payload
                break
    if data is None:
        raise ValueError(f"{archive.name} has no data.tar")
    with tempfile.TemporaryDirectory(prefix="hermes-deb-") as temp:
        path = Path(temp) / "data.tar"
        path.write_bytes(data)
        with tarfile.open(path, "r:*") as tar:
            tar.extractall(destination)


def copy_tree(source: Path, destination: Path, ignored: set[str]) -> None:
    def ignore(directory: str, names: list[str]) -> set[str]:
        return {name for name in names if name in ignored or name == "__pycache__"}

    shutil.copytree(source, destination, ignore=ignore, symlinks=True, dirs_exist_ok=True)


def patch_dynstr(path: Path, old: str, new: str) -> None:
    """Shorten one NUL-terminated dynamic string in place (same or shorter)."""
    data = bytearray(path.read_bytes())
    needle = old.encode() + b"\0"
    replacement = new.encode() + b"\0" * (len(needle) - len(new))
    count = data.count(needle)
    if count != 1:
        raise SystemExit(f"{path.name}: expected one {old!r} dynamic string, found {count}")
    path.write_bytes(bytes(data).replace(needle, replacement))


def write_text(path: Path, text: str, mode: int = 0o644) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8", newline="\n")
    os.chmod(path, mode)


def build(abi: str, out_root: Path, cache: Path, hermes_source: Path | None, bridge: Path, uv: str) -> None:
    spec = ABI[abi]
    platform = spec["platform"]
    work = out_root / abi
    rootfs = work / "rootfs"
    assets = work / "assets" / "runtime"
    jni = work / "jniLibs" / abi
    for path in (work, assets, jni):
        path.mkdir(parents=True, exist_ok=True)
    if rootfs.exists():
        shutil.rmtree(rootfs)
    rootfs.mkdir(parents=True)
    modes: dict[str, int] = {}

    ubuntu_name = f"ubuntu-base-{UBUNTU_VERSION}-base-{spec['ubuntu']}.tar.gz"
    ubuntu = download(
        f"https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release/{ubuntu_name}",
        cache / ubuntu_name,
        PIN.get(ubuntu_name),
        (f"https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/{ubuntu_name}",),
    )
    log("extract Ubuntu base")
    modes.update(extract_tar(ubuntu, rootfs))

    node_name = f"node-v{NODE_VERSION}-linux-{spec['node']}.tar.xz"
    node = download(
        f"https://npmmirror.com/mirrors/node/v{NODE_VERSION}/{node_name}",
        cache / node_name,
        PIN.get(node_name),
        (f"https://nodejs.org/dist/v{NODE_VERSION}/{node_name}",),
    )
    with tempfile.TemporaryDirectory(prefix="hermes-node-") as temp:
        log("extract Node")
        extract_tar(node, Path(temp))
        node_dir = Path(temp) / f"node-v{NODE_VERSION}-linux-{spec['node']}"
        (rootfs / "opt/hermes-go/bin").mkdir(parents=True, exist_ok=True)
        shutil.copy2(node_dir / "bin" / "node", rootfs / "opt/hermes-go/bin/node")
    os.chmod(rootfs / "opt/hermes-go/bin/node", 0o755)

    python_name = f"cpython-{PYTHON_VERSION}+{PBS_RELEASE}-{platform}-install_only_stripped.tar.gz"
    python = download(
        f"https://registry.npmmirror.com/-/binary/python-build-standalone/{PBS_RELEASE}/{python_name}",
        cache / python_name,
        PIN.get(python_name),
        (f"https://github.com/astral-sh/python-build-standalone/releases/download/{PBS_RELEASE}/{python_name}",),
    )
    with tempfile.TemporaryDirectory(prefix="hermes-python-") as temp:
        log("extract Python")
        extract_tar(python, Path(temp))
        shutil.move(str(Path(temp) / "python"), str(rootfs / "opt/hermes-go/python"))
    os.chmod(rootfs / "opt/hermes-go/python/bin/python3.14", 0o755)

    log("stage Hermes source")
    if hermes_source is None:
        hermes_name = f"hermes-agent-{HERMES_VERSION}.tar.gz"
        hermes_archive = download(
            f"https://codeload.github.com/NousResearch/hermes-agent/tar.gz/refs/tags/v{HERMES_VERSION}",
            cache / hermes_name,
            PIN.get(hermes_name),
        )
        with tempfile.TemporaryDirectory(prefix="hermes-source-") as temp:
            extract_tar(hermes_archive, Path(temp))
            source = Path(temp) / f"hermes-agent-{HERMES_VERSION}"
            copy_tree(source, rootfs / "opt/hermes-go/hermes-agent", {
                ".git", "apps", "tests", "tests-js", "website", "web", "ui-tui", "evals",
                "contributors", "docker", "nix", "docs", "node_modules", "scripts",
            })
    else:
        copy_tree(hermes_source, rootfs / "opt/hermes-go/hermes-agent", {
            ".git", "apps", "tests", "tests-js", "website", "web", "ui-tui", "evals",
            "contributors", "docker", "nix", "docs", "node_modules", "scripts",
        })

    stamp = {
        "schemaVersion": 2,
        "commit": HERMES_COMMIT,
        "commitDate": 1796814396,
        "branch": None,
        "builtAt": "2026-12-16T00:00:00+00:00",
        "dirty": False,
        "source": "runtime",
        "distribution": None,
        "updateMechanism": "external",
        "baseVersion": HERMES_VERSION,
        "displayVersion": HERMES_VERSION,
        "distance": 0,
        "payload": "bootstrap",
        "tag": f"v{HERMES_VERSION}",
    }
    write_text(
        rootfs / "opt/hermes-go/hermes-agent/install-stamp.json",
        json.dumps(stamp, indent=2) + "\n",
    )

    lock = REPO / "runtime" / "hermes" / "locks" / f"hermes-{HERMES_VERSION}"
    requirements = lock / "requirements-linux-arm64.txt"
    overrides = lock / "overrides.txt"
    if not requirements.is_file():
        raise SystemExit(f"missing {requirements}")
    log("install Linux ARM64 Python dependencies (cross-target)")
    subprocess.run(
        [
            uv, "pip", "install",
            "--target", str(rootfs / "opt/hermes-go/pylib"),
            "--python-platform", platform,
            "--python-version", "3.14",
            "--only-binary", ":all:",
            "--override", str(overrides),
            "-r", str(requirements),
        ],
        check=True,
    )

    log("stage bridge")
    if not bridge.is_file():
        raise SystemExit(f"missing bridge build: {bridge}")
    bridge_digest = sha256(bridge)
    bridge_target = rootfs / "opt/hermes-go/bridge/bridge.cjs"
    bridge_target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(bridge, bridge_target)

    write_text(
        rootfs / "opt/hermes-go/bin/hermes",
        """#!/bin/sh
# Hermes Go runtime launcher: source + cross-installed deps from the read-only runtime.
set -eu
export HERMES_HOME="${HERMES_HOME:-/root/.hermes}"
export PYTHONNOUSERSITE=1
export PYTHONPATH="/opt/hermes-go/pylib:/opt/hermes-go/hermes-agent${PYTHONPATH:+:$PYTHONPATH}"
exec /opt/hermes-go/python/bin/python3.14 -m hermes_cli.main "$@"
""",
        0o755,
    )
    write_text(
        rootfs / "opt/hermes-go/bin/start-bridge",
        """#!/bin/sh
set -eu
export HOME="${HOME:-/root}"
export HERMES_HOME="${HERMES_HOME:-/root/.hermes}"
export PATH="/opt/hermes-go/bin:$PATH"
export HERMES_BIN=/opt/hermes-go/bin/hermes
cd "${WORKSPACE:-/root/workspace}"
exec /opt/hermes-go/bin/node /opt/hermes-go/bridge/bridge.cjs
""",
        0o755,
    )
    for directory in ("opt/hermes-go/bin", "opt/hermes-go/bridge", "opt/hermes-go/pylib", "root/.hermes", "root/workspace"):
        (rootfs / directory).mkdir(parents=True, exist_ok=True)

    log("stage PRoot native libraries")
    debs = {
        "proot": download(
            f"https://packages.termux.dev/apt/termux-main/pool/main/p/proot/proot_{PROOT_VERSION}_{spec['termux']}.deb",
            cache / f"proot_{PROOT_VERSION}_{spec['termux']}.deb",
            PIN.get(f"proot_{PROOT_VERSION}_{spec['termux']}.deb"),
        ),
        "talloc": download(
            f"https://packages.termux.dev/apt/termux-main/pool/main/libt/libtalloc/libtalloc_{TALLOC_VERSION}_{spec['termux']}.deb",
            cache / f"libtalloc_{TALLOC_VERSION}_{spec['termux']}.deb",
            PIN.get(f"libtalloc_{TALLOC_VERSION}_{spec['termux']}.deb"),
        ),
        "shmem": download(
            f"https://packages.termux.dev/apt/termux-main/pool/main/liba/libandroid-shmem/libandroid-shmem_{SHMEM_VERSION}_{spec['termux']}.deb",
            cache / f"libandroid-shmem_{SHMEM_VERSION}_{spec['termux']}.deb",
            PIN.get(f"libandroid-shmem_{SHMEM_VERSION}_{spec['termux']}.deb"),
        ),
    }
    with tempfile.TemporaryDirectory(prefix="hermes-debs-") as temp:
        for name, archive in debs.items():
            extract_deb(archive, Path(temp) / name)
        prefix = Path(temp)
        shutil.copy2(prefix / "proot/data/data/com.termux/files/usr/bin/proot", jni / "libproot.so")
        shutil.copy2(prefix / "proot/data/data/com.termux/files/usr/libexec/proot/loader", jni / "libproot-loader.so")
        shutil.copy2(
            prefix / f"talloc/data/data/com.termux/files/usr/lib/libtalloc.so.{TALLOC_VERSION}",
            jni / "libtalloc.so",
        )
        shutil.copy2(
            prefix / "shmem/data/data/com.termux/files/usr/lib/libandroid-shmem.so",
            jni / "libandroid-shmem.so",
        )
    patch_dynstr(jni / "libproot.so", "libtalloc.so.2", "libtalloc.so")
    patch_dynstr(jni / "libtalloc.so", "libtalloc.so.2", "libtalloc.so")
    for library in jni.glob("*.so"):
        os.chmod(library, 0o755)

    log("write runtime manifest")
    archive = assets / f"hermes-rootfs-{abi}.tar.xz"

    def normalize(info: tarfile.TarInfo) -> tarfile.TarInfo:
        relative = PurePosixPath(info.name).as_posix()
        info.uid = info.gid = 0
        info.uname = info.gname = "root"
        info.mtime = 0
        mode = modes.get(relative)
        if mode is None:
            if info.isdir():
                mode = 0o755
            elif relative in {
                "opt/hermes-go/bin/node",
                "opt/hermes-go/bin/hermes",
                "opt/hermes-go/bin/start-bridge",
            } or relative.startswith("opt/hermes-go/python/bin/"):
                mode = 0o755
            else:
                mode = 0o644
        info.mode = mode
        return info

    with tarfile.open(archive, "w:xz", preset=6) as tar:
        tar.add(rootfs, arcname=".", recursive=True, filter=normalize)

    uncompressed = sum(item.stat().st_size for item in rootfs.rglob("*") if item.is_file())
    archive_digest = sha256(archive)
    manifest = build_manifest(
        RUNTIME_CONTRACT,
        abi=abi,
        archive_name=archive.name,
        archive_bytes=archive.stat().st_size,
        archive_sha256=archive_digest,
        uncompressed_bytes=uncompressed,
        bridge_digest=bridge_digest,
    )
    write_text(assets / "hermes-manifest.json", json.dumps(manifest, indent=2) + "\n")
    log(f"archive {archive} ({archive.stat().st_size / 1024 / 1024:.1f} MiB)")
    log(f"manifest {assets / 'hermes-manifest.json'}")
    log(f"jniLibs {jni}")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--abi", default="arm64-v8a", choices=sorted(ABI))
    parser.add_argument("--out", type=Path, default=DEFAULT_OUT)
    parser.add_argument("--cache", type=Path, default=DEFAULT_CACHE)
    parser.add_argument("--hermes-source", type=Path, help="extracted hermes-agent source; skips the download")
    parser.add_argument("--bridge", type=Path, default=REPO / "bridge" / "dist" / "bridge.cjs")
    parser.add_argument("--uv", default=shutil.which("uv") or "uv")
    args = parser.parse_args()
    if not args.bridge.is_file():
        raise SystemExit(f"missing bridge build: {args.bridge} (run `bridge/scripts/build.mjs` first)")
    build(args.abi, args.out.resolve(), args.cache.resolve(), args.hermes_source, args.bridge, args.uv)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())


