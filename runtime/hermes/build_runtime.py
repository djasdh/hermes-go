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
import time
import urllib.error
import urllib.request
from pathlib import Path, PurePosixPath
from typing import Any, Mapping

if __package__:
    from . import dependency_cache
else:
    import dependency_cache

REPO = Path(__file__).resolve().parents[2]
DEFAULT_OUT = REPO / "runtime" / "out"
DEFAULT_CACHE = REPO / "runtime" / ".cache"
RUNTIME_STAMP_NAME = "build-stamp.json"
RUNTIME_STAMP_SCHEMA = 1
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
    "hermes-agent-1.0.4.tar.gz": "58ea134a2a8805555c71f23abbcd95693c4d84e007138a14f2894c5c24d64b5a",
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


def load_bridge_metadata(
    repo: Path = REPO,
    manifest_path: Path | None = None,
    package_path: Path | None = None,
) -> dict[str, Any]:
    """Read provenance from the bridge manifest and validate package metadata.

    Pure Python so build_runtime.py remains usable on its own (no Node or bridge
    build required just to inspect the shared contract).
    """
    manifest_path = manifest_path or repo / "bridge" / "runtime.json"
    package_path = package_path or repo / "bridge" / "package.json"
    if not manifest_path.is_file():
        raise SystemExit(f"missing bridge runtime manifest: {manifest_path}")
    if not package_path.is_file():
        raise SystemExit(f"missing bridge package metadata: {package_path}")
    try:
        raw = load_runtime_contract(manifest_path)
        package = json.loads(package_path.read_text(encoding="utf-8"))
    except (OSError, ValueError, json.JSONDecodeError) as error:
        raise SystemExit(f"cannot read bridge metadata ({manifest_path}, {package_path}): {error}") from error
    if not isinstance(package, dict):
        raise SystemExit(f"invalid bridge package metadata: {package_path}")
    host_version = raw["hostVersion"]
    minimum_major = raw["node"]["minimumMajor"]
    if not is_safe_version(host_version) or raw["upstream"]["project"] != "NousResearch/hermes-agent":
        raise SystemExit(f"invalid bridge runtime manifest: {manifest_path}")
    package_version = package.get("version")
    if not isinstance(package_version, str) or not package_version.strip():
        raise SystemExit(f"{package_path}: version must be a non-empty string")
    if package_version != host_version:
        raise SystemExit(
            f"bridge metadata drift: {package_path} version {package_version!r} != "
            f"{manifest_path} hostVersion {host_version!r}"
        )
    engines = package.get("engines")
    node_engine = engines.get("node") if isinstance(engines, dict) else None
    if not isinstance(node_engine, str):
        raise SystemExit(f"{package_path}: engines.node must declare the supported Node major")
    engine_match = re.fullmatch(r"\s*>=\s*([0-9]+)(?:\.[0-9]+)*\s*", node_engine)
    if engine_match is None or int(engine_match.group(1)) != minimum_major:
        raise SystemExit(
            f"bridge metadata drift: {package_path} engines.node {node_engine!r} != "
            f"{manifest_path} node.minimumMajor {minimum_major}"
        )
    return raw


def _files_digest(entries: list[tuple[str, Path]]) -> str:
    digest = hashlib.sha256()
    for name, path in sorted(entries, key=lambda item: item[0]):
        digest.update(name.encode("utf-8"))
        digest.update(b"\0")
        digest.update(path.read_bytes())
        digest.update(b"\0")
    return digest.hexdigest()


def bridge_source_files(repo: Path = REPO) -> list[tuple[str, Path]]:
    bridge = repo / "bridge"
    entries = []
    for name in ("package.json", "package-lock.json", "runtime.json", "tsconfig.json", "scripts/build.mjs"):
        if not (bridge / name).is_file():
            raise SystemExit(f"missing bridge build input: {name}")
        entries.append((name, bridge / name))
    for name in ("src", "../third_party/hermes-shared", "../third_party/hermes-desktop"):
        directory = bridge / name
        if not directory.is_dir():
            raise SystemExit(f"missing bridge sources under {directory}")
        for path in directory.rglob("*"):
            if path.is_file() and not path.is_symlink():
                entries.append((f"{name}/{path.relative_to(directory).as_posix()}", path))
    return sorted(entries, key=lambda item: item[0])


def bridge_source_digest(repo: Path = REPO) -> str:
    """Must stay byte-for-byte identical to bridge/scripts/build.mjs:bridgeSourceDigest."""
    return _files_digest(bridge_source_files(repo))


def lock_input_digest(hermes_version: str, repo: Path = REPO) -> str:
    lock = repo / "runtime" / "hermes" / "locks" / f"hermes-{hermes_version}"
    entries = [
        (f"hermes-{hermes_version}/requirements-linux-arm64.txt", lock / "requirements-linux-arm64.txt"),
        (f"hermes-{hermes_version}/overrides.txt", lock / "overrides.txt"),
    ]
    for name, path in entries:
        if not path.is_file():
            raise SystemExit(f"missing runtime lock prerequisite: {path}")
    return _files_digest(entries)


def verify_bridge_artifact(bridge: Path, repo: Path = REPO) -> None:
    """Reject a bridge bundle that was not built from the current bridge/src."""
    bridge = bridge.resolve()
    sidecar = bridge.parent / "bridge.meta.json"
    if not bridge.is_file():
        raise SystemExit(f"missing bridge build: {bridge} (run `node bridge/scripts/build.mjs` first)")
    if not sidecar.is_file():
        raise SystemExit(
            f"stale bridge build: {bridge} has no bridge.meta.json proof; "
            "run `node bridge/scripts/build.mjs` first"
        )
    try:
        proof = json.loads(sidecar.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        raise SystemExit(f"invalid bridge build metadata {sidecar}: {error}") from error
    if not isinstance(proof, dict) or proof.get("schema") != 1:
        raise SystemExit(f"invalid bridge build metadata {sidecar}: unsupported schema")
    current_source = bridge_source_digest(repo)
    if proof.get("sourceSha256") != current_source:
        raise SystemExit(
            "stale bridge build: bridge/dist/bridge.cjs was not built from the current bridge/src; "
            "run `node bridge/scripts/build.mjs` first"
        )
    if proof.get("outputSha256") != sha256(bridge):
        raise SystemExit(
            "stale bridge build: bridge/dist/bridge.cjs does not match bridge/dist/bridge.meta.json; "
            "run `node bridge/scripts/build.mjs` first"
        )


def dependency_inputs(abi: str, meta: Mapping[str, Any], repo: Path = REPO) -> dict[str, Any]:
    return {
        "abi": abi,
        "pins": PIN,
        "hermesCommit": meta["upstream"]["hermesCommit"],
        "pythonLocks": lock_input_digest(meta["upstream"]["hermesVersion"], repo),
        "format": 1,
    }


def _expected_stamp_inputs(
    abi: str,
    meta: Mapping[str, Any],
    bridge: Path,
    repo: Path,
    hermes_source: str | None = None,
) -> dict[str, object]:
    bridge_digest = sha256(bridge)
    return {
        "schema": RUNTIME_STAMP_SCHEMA,
        "abi": abi,
        "runtimeVersion": build_runtime_version(meta, bridge_digest),
        "hostVersion": meta["hostVersion"],
        "builderSha256": sha256(Path(__file__).resolve()),
        "cacheCodeSha256": sha256(Path(dependency_cache.__file__)),
        "dependenciesSha256": sha256(dependency_cache.LOCK),
        "bridgeSourceSha256": bridge_source_digest(repo),
        "bridgeDistSha256": bridge_digest,
        "locksSha256": lock_input_digest(meta['upstream']['hermesVersion'], repo),
        "hermesSource": hermes_source,
        "nodeVersion": NODE_VERSION,
        "pythonVersion": PYTHON_VERSION,
    }


def runtime_reuse_reason(
    out_root: Path,
    abi: str,
    meta: Mapping[str, Any],
    bridge: Path,
    repo: Path = REPO,
    hermes_source: Path | None = None,
) -> str | None:
    """Return None only when runtime/out is provably built from current inputs."""
    if hermes_source is not None:
        return "a custom --hermes-source cannot be reused safely"
    work = out_root / abi
    stamp_path = work / RUNTIME_STAMP_NAME
    if not stamp_path.is_file():
        return "runtime/out has no build-stamp.json (built by an older or unknown tool)"
    try:
        stamp = json.loads(stamp_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        return f"unreadable build stamp: {error}"
    if not isinstance(stamp, dict):
        return "invalid build stamp"
    expected = _expected_stamp_inputs(abi, meta, bridge, repo)
    labels = {
        "schema": "build stamp schema",
        "abi": "ABI",
        "runtimeVersion": "runtimeVersion",
        "hostVersion": "hostVersion",
        "builderSha256": "build_runtime.py",
        "cacheCodeSha256": "dependency_cache.py",
        "dependenciesSha256": "dependencies.lock.json",
        "bridgeSourceSha256": "bridge/src",
        "bridgeDistSha256": "bridge/dist/bridge.cjs",
        "locksSha256": "Hermes lock files",
        "hermesSource": "Hermes source",
        "nodeVersion": "Node version",
        "pythonVersion": "Python version",
    }
    for key, value in expected.items():
        if stamp.get(key) != value:
            return f"{labels[key]} changed since runtime/out was built"
    assets = work / "assets" / "runtime"
    manifest_path = assets / "hermes-manifest.json"
    archive_path = assets / f"hermes-rootfs-{abi}.tar.xz"
    jni = work / "jniLibs" / abi
    required = [
        manifest_path,
        archive_path,
        jni / "libproot.so",
        jni / "libproot-loader.so",
        jni / "libtalloc.so",
        jni / "libandroid-shmem.so",
    ]
    for path in required:
        if not path.is_file():
            return f"missing runtime output {path}"
    if stamp.get("jniSha256") != {name: sha256(jni / name) for name in dependency_cache.LIBRARIES}:
        return "native library digest differs from build stamp"
    try:
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        return f"unreadable runtime manifest: {error}"
    if not isinstance(manifest, dict):
        return "invalid runtime manifest"
    uncompressed = manifest.get("uncompressedBytes")
    if type(uncompressed) is not int or uncompressed <= 0:
        return "runtime manifest uncompressedBytes is invalid"
    expected_manifest = build_manifest(
        meta,
        abi=abi,
        archive_name=archive_path.name,
        archive_bytes=archive_path.stat().st_size,
        archive_sha256=sha256(archive_path),
        uncompressed_bytes=uncompressed,
        bridge_digest=expected["bridgeDistSha256"],
    )
    for key, value in expected_manifest.items():
        if manifest.get(key) != value:
            return f"runtime manifest {key} does not match current metadata/output"
    if stamp.get("archiveSha256") != expected_manifest["archiveSha256"]:
        return "archive digest differs from build stamp"
    if stamp.get("manifestSha256") != sha256(manifest_path):
        return "runtime manifest differs from build stamp"
    return None


def write_runtime_stamp(
    work: Path,
    abi: str,
    meta: Mapping[str, Any],
    bridge: Path,
    repo: Path,
    archive: Path,
    manifest_path: Path,
    hermes_source: Path | None = None,
    from_source: bool = False,
) -> None:
    source_marker = None if hermes_source is None else str(hermes_source.resolve())
    stamp = _expected_stamp_inputs(abi, meta, bridge, repo, source_marker)
    if from_source:
        stamp["dependencyInputs"] = dependency_inputs(abi, meta, repo)
        stamp["dependenciesSha256"] = None
    stamp.update(
        {
            "archive": archive.name,
            "archiveSha256": sha256(archive),
            "manifestSha256": sha256(manifest_path),
            "jniSha256": {name: sha256(work / "jniLibs" / abi / name) for name in dependency_cache.LIBRARIES},
        }
    )
    write_text(work / RUNTIME_STAMP_NAME, json.dumps(stamp, indent=2) + "\n")


def _resolve_uv(uv: str) -> str:
    candidate = Path(uv)
    if candidate.is_file():
        return str(candidate)
    resolved = shutil.which(uv)
    if resolved is None:
        raise SystemExit(
            f"missing build prerequisite `{uv}`: install uv or pass --uv /path/to/uv "
            "(needed to cross-install ARM64 Python wheels)"
        )
    return resolved


def validate_build_inputs(
    abi: str,
    bridge: Path,
    uv: str | None,
    meta: Mapping[str, Any],
    hermes_source: Path | None,
    repo: Path = REPO,
) -> str | None:
    if abi not in ABI:
        raise SystemExit(f"unsupported ABI: {abi}")
    if not bridge.is_file():
        raise SystemExit(f"missing bridge build: {bridge} (run `node bridge/scripts/build.mjs` first)")
    verify_bridge_artifact(bridge, repo)
    if hermes_source is not None and not hermes_source.is_dir():
        raise SystemExit(f"missing --hermes-source directory: {hermes_source}")
    lock_input_digest(meta['upstream']['hermesVersion'], repo)
    return _resolve_uv(uv) if uv is not None else None


def download(
    url: str,
    destination: Path,
    expected: str | None = None,
    mirrors: tuple[str, ...] = (),
    retries: int = 3,
) -> Path:
    destination.parent.mkdir(parents=True, exist_ok=True)
    if destination.is_file() and (expected is None or sha256(destination) == expected):
        return destination
    errors: list[str] = []
    for candidate in (url, *mirrors):
        attempt = 0
        while attempt <= retries:
            try:
                log(f"download {candidate}" + (f" (attempt {attempt + 1}/{retries + 1})" if attempt else ""))
                request = urllib.request.Request(candidate, headers={"User-Agent": "hermes-go-runtime-builder/1"})
                with urllib.request.urlopen(request, timeout=120) as response, destination.open("wb") as output:
                    shutil.copyfileobj(response, output, length=1024 * 1024)
                if expected is not None and sha256(destination) != expected:
                    raise ValueError(f"sha256 mismatch (wanted {expected}, got {sha256(destination)})")
                return destination
            except urllib.error.HTTPError as error:
                attempt += 1
                errors.append(f"{candidate}: {error}")
                destination.unlink(missing_ok=True)
                if error.code == 429 or 500 <= error.code < 600:
                    if attempt > retries:
                        break
                    delay = min(30, 2 ** attempt)
                    log(f"download rate-limited/server error {error.code}; retrying in {delay}s")
                    time.sleep(delay)
                    continue
                break
            except Exception as error:  # noqa: BLE001 - report every mirror
                attempt += 1
                errors.append(f"{candidate}: {error}")
                destination.unlink(missing_ok=True)
                if attempt > retries:
                    break
                if isinstance(error, (urllib.error.URLError, TimeoutError, ConnectionError)):
                    delay = min(30, 2 ** attempt)
                    log(f"download failed; retrying in {delay}s: {error}")
                    time.sleep(delay)
                    continue
                break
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


def build(
    abi: str,
    out_root: Path,
    cache: Path,
    hermes_source: Path | None,
    bridge: Path,
    uv: str | None,
    *,
    metadata: Mapping[str, Any] | None = None,
    reuse_if_current: bool = False,
    repo: Path = REPO,
) -> None:
    meta = metadata or load_bridge_metadata(repo)
    uv = validate_build_inputs(abi, bridge, uv, meta, hermes_source, repo)
    if reuse_if_current:
        reason = runtime_reuse_reason(out_root, abi, meta, bridge, repo, hermes_source)
        if reason is None:
            log(f"runtime/out/{abi} is current for {build_runtime_version(meta, sha256(bridge))}; skipping rebuild")
            return
        log(f"runtime/out/{abi} is stale ({reason}); rebuilding")
    spec = ABI[abi]
    hermes_version = meta["upstream"]["hermesVersion"]
    platform = spec["platform"]
    work = out_root / abi
    rootfs = work / "rootfs"
    assets = work / "assets" / "runtime"
    jni = work / "jniLibs" / abi
    for path in (work, assets, jni):
        path.mkdir(parents=True, exist_ok=True)
    # Invalidate the proof before touching outputs so an interrupted build can
    # never leave the old stamp attached to a new archive/manifest mismatch.
    (work / RUNTIME_STAMP_NAME).unlink(missing_ok=True)
    if uv is None:
        spec = json.loads(dependency_cache.LOCK.read_text(encoding="utf-8"))[abi]
        package = dependency_cache.asset(cache, spec, download)
        log(f"reuse {package.name}; append current Bridge")
        archive = assets / f"hermes-rootfs-{abi}.tar.xz"
        uncompressed = dependency_cache.assemble(
            package, dependency_inputs(abi, meta, repo), archive, jni, bridge,
        )
        finish_build(work, abi, meta, bridge, repo, archive, uncompressed, sha256(bridge), None)
        return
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
        hermes_name = f"hermes-agent-{hermes_version}.tar.gz"
        if hermes_name not in PIN:
            raise SystemExit(f"missing sha256 pin for {hermes_name} in build_runtime.py")
        hermes_archive = download(
            f"https://codeload.github.com/NousResearch/hermes-agent/tar.gz/refs/tags/v{hermes_version}",
            cache / hermes_name,
            PIN[hermes_name],
            (
                f"https://github.com/NousResearch/hermes-agent/archive/refs/tags/v{hermes_version}.tar.gz",
                f"https://ghfast.top/https://github.com/NousResearch/hermes-agent/archive/refs/tags/v{hermes_version}.tar.gz",
            ),
        )
        with tempfile.TemporaryDirectory(prefix="hermes-source-") as temp:
            extract_tar(hermes_archive, Path(temp))
            source = Path(temp) / f"hermes-agent-{hermes_version}"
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
        "commit": meta["upstream"]["hermesCommit"],
        "commitDate": 1796814396,
        "branch": None,
        "builtAt": "2026-12-16T00:00:00+00:00",
        "dirty": False,
        "source": "runtime",
        "distribution": None,
        "updateMechanism": "external",
        "baseVersion": hermes_version,
        "displayVersion": hermes_version,
        "distance": 0,
        "payload": "bootstrap",
        "tag": f"v{hermes_version}",
    }
    write_text(
        rootfs / "opt/hermes-go/hermes-agent/install-stamp.json",
        json.dumps(stamp, indent=2) + "\n",
    )

    lock = repo / "runtime" / "hermes" / "locks" / f"hermes-{hermes_version}"
    requirements = lock / "requirements-linux-arm64.txt"
    overrides = lock / "overrides.txt"
    if not requirements.is_file() or not overrides.is_file():
        raise SystemExit(f"missing runtime lock prerequisites under {lock}")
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
    finish_build(work, abi, meta, bridge, repo, archive, uncompressed, sha256(bridge_target), hermes_source, True)


def finish_build(work, abi, meta, bridge, repo, archive, uncompressed, bridge_digest, hermes_source, from_source=False):
    archive_digest = sha256(archive)
    manifest = build_manifest(
        meta,
        abi=abi,
        archive_name=archive.name,
        archive_bytes=archive.stat().st_size,
        archive_sha256=archive_digest,
        uncompressed_bytes=uncompressed,
        bridge_digest=bridge_digest,
    )
    manifest_path = archive.parent / "hermes-manifest.json"
    write_text(manifest_path, json.dumps(manifest, indent=2) + "\n")
    write_runtime_stamp(work, abi, meta, bridge, repo, archive, manifest_path, hermes_source, from_source)
    log(f"archive {archive} ({archive.stat().st_size / 1024 / 1024:.1f} MiB)")
    log(f"manifest {manifest_path}")
    log(f"jniLibs {work / 'jniLibs' / abi}")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--abi", default="arm64-v8a", choices=sorted(ABI))
    parser.add_argument("--out", type=Path, default=DEFAULT_OUT)
    parser.add_argument("--cache", type=Path, default=DEFAULT_CACHE)
    parser.add_argument("--hermes-source", type=Path, help="extracted hermes-agent source; skips the download")
    parser.add_argument("--bridge", type=Path, default=REPO / "bridge" / "dist" / "bridge.cjs")
    parser.add_argument("--from-source", action="store_true", help="从锁定的上游输入重新生成依赖，不使用 Release")
    parser.add_argument("--uv", help="指定从上游构建使用的 uv 路径")
    parser.add_argument(
        "--reuse-if-current",
        action="store_true",
        help="skip rebuilding runtime/out only when its build stamp proves it matches current bridge/src/locks",
    )
    args = parser.parse_args()
    source = args.from_source or args.hermes_source is not None or args.uv is not None
    build(
        args.abi,
        args.out.resolve(),
        args.cache.resolve(),
        args.hermes_source,
        args.bridge.resolve(),
        (args.uv or "uv") if source else None,
        reuse_if_current=args.reuse_if_current and not source,
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())


