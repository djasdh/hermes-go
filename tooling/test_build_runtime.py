"""Unit tests for the headless runtime builder metadata and freshness guards.

These do not download rootfs inputs or invoke uv; they exercise the shared
provenance contract, runtimeVersion, bridge freshness proof and stale detection.
"""

import hashlib
import importlib.util
import json
import lzma
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest
import zipfile


ROOT = Path(__file__).resolve().parent.parent
BUILDER_PATH = ROOT / "runtime" / "hermes" / "build_runtime.py"
spec = importlib.util.spec_from_file_location("hermes_build_runtime", BUILDER_PATH)
runtime_builder = importlib.util.module_from_spec(spec)
assert spec.loader is not None
sys.modules[spec.name] = runtime_builder
sys.path.insert(0, str(BUILDER_PATH.parent))
try:
    spec.loader.exec_module(runtime_builder)
finally:
    sys.path.pop(0)


class ReleaseCacheTest(unittest.TestCase):
    def test_only_verified_downloads_become_cache_hits(self):
        cache = runtime_builder.dependency_cache
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            spec = {"file": "test.zip", "tag": "deps-test", "sha256": hashlib.sha256(b"locked").hexdigest()}
            calls = []

            def download(url, target, expected):
                calls.append(url)
                target.write_bytes(b"bad" if len(calls) == 1 else b"locked")
                return target

            with self.assertRaises(SystemExit):
                cache.asset(root, spec, download)
            self.assertFalse(list(root.rglob("test.zip")))
            path = cache.asset(root, spec, download)
            self.assertEqual(path.read_bytes(), b"locked")
            self.assertEqual(cache.asset(root, spec, download), path)
            self.assertEqual(len(calls), 2)
            path.write_bytes(b"corrupt")
            self.assertEqual(cache.asset(root, spec, download).read_bytes(), b"locked")
            self.assertEqual(len(calls), 3)

    def test_cached_dependencies_preserve_modes_and_get_exactly_one_current_bridge(self):
        cache = runtime_builder.dependency_cache
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            package = root / "deps.zip"
            inputs = {"abi": "arm64-v8a", "pythonLocks": "test"}
            node = tarfile.TarInfo("opt/hermes-go/bin/node")
            node.size = 4
            node.mode = 0o755
            with zipfile.ZipFile(package, "w") as bundle:
                bundle.writestr("inputs.json", json.dumps({"inputs": inputs, "bytes": 4}))
                bundle.writestr("base.xz", lzma.compress(node.tobuf() + b"node" + bytes(508)))
                for name in cache.LIBRARIES:
                    bundle.writestr(name, name)
            archive, jni, bridge = root / "rootfs.tar.xz", root / "jni", root / "bridge.cjs"
            with self.assertRaises(SystemExit):
                cache.assemble(package, {**inputs, "pythonLocks": "changed"}, archive, jni, bridge)
            self.assertFalse(archive.exists())
            for content in (b"first", b"next" * 1024):
                bridge.write_bytes(content)
                self.assertEqual(cache.assemble(package, inputs, archive, jni, bridge), 4 + len(content))
                with tarfile.open(archive, "r:xz") as tar:
                    self.assertEqual(tar.getnames(), [node.name, "./" + cache.BRIDGE])
                    self.assertEqual(tar.getmember(node.name).mode, 0o755)
                    self.assertEqual(tar.extractfile(node.name).read(), b"node")
                    self.assertEqual(tar.extractfile("./" + cache.BRIDGE).read(), content)
                self.assertEqual((jni / "libproot.so").read_bytes(), b"libproot.so")


class BuildRuntimeMetadataTest(unittest.TestCase):
    def copy_bridge_inputs(self, repo):
        for name, source in runtime_builder.bridge_source_files(ROOT):
            target = repo / "bridge" / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(source, target)

    def test_reads_provenance_from_bridge_manifest_and_package(self):
        self.assertEqual(runtime_builder.load_bridge_metadata(ROOT), runtime_builder.RUNTIME_CONTRACT)

    def test_rejects_drift_between_package_and_manifest(self):
        with tempfile.TemporaryDirectory(prefix="runtime-metadata-") as temp:
            repo = Path(temp)
            bridge = repo / "bridge"
            (bridge / "src").mkdir(parents=True)
            shutil.copy2(ROOT / "bridge/runtime.json", bridge / "runtime.json")
            package = json.loads((ROOT / "bridge/package.json").read_text(encoding="utf-8"))
            package["version"] = "0.1.0"
            (bridge / "package.json").write_text(json.dumps(package), encoding="utf-8")
            with self.assertRaises(SystemExit) as caught:
                runtime_builder.load_bridge_metadata(repo)
            self.assertIn("bridge metadata drift", str(caught.exception))

            package["version"] = runtime_builder.HOST_VERSION
            package["engines"]["node"] = ">=22"
            (bridge / "package.json").write_text(json.dumps(package), encoding="utf-8")
            with self.assertRaises(SystemExit) as caught:
                runtime_builder.load_bridge_metadata(repo)
            self.assertIn("engines.node", str(caught.exception))

    def test_runtime_version_distinguishes_host_versions_and_stays_android_safe(self):
        meta = runtime_builder.load_bridge_metadata(ROOT)
        old_version = runtime_builder.build_runtime_version({**meta, "hostVersion": "0.2.0"}, "a" * 64)
        new_version = runtime_builder.build_runtime_version(meta, "a" * 64)
        self.assertNotEqual(old_version, new_version)
        self.assertIn("-host0.2.0", old_version)
        self.assertIn("-host0.3.0", new_version)
        for version in (old_version, new_version):
            self.assertRegex(version, r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")

    def test_rejects_stale_or_unproven_bridge_bundle(self):
        with tempfile.TemporaryDirectory(prefix="runtime-bridge-proof-") as temp:
            repo = Path(temp)
            bridge = repo / "bridge"
            dist = bridge / "dist"
            (bridge / "src").mkdir(parents=True)
            dist.mkdir(parents=True)
            self.copy_bridge_inputs(repo)
            bundle = dist / "bridge.cjs"
            bundle.write_text("current bundle\n", encoding="utf-8")
            sidecar = dist / "bridge.meta.json"
            source_digest = runtime_builder.bridge_source_digest(repo)
            sidecar.write_text(json.dumps({
                "schema": 1,
                "sourceSha256": source_digest,
                "outputSha256": runtime_builder.sha256(bundle),
            }), encoding="utf-8")
            runtime_builder.verify_bridge_artifact(bundle, repo)

            for target in (bridge / "src/runtime-manifest.ts", bridge / "runtime.json",
                           repo / "third_party/hermes-desktop/transcript.ts",
                           repo / "third_party/hermes-shared/package.json"):
                with self.subTest(target=target):
                    original = target.read_bytes()
                    target.write_bytes(original + b"\n")
                    with self.assertRaises(SystemExit) as caught:
                        runtime_builder.verify_bridge_artifact(bundle, repo)
                    self.assertIn("stale bridge build", str(caught.exception))
                    target.write_bytes(original)

            sidecar.unlink()
            with self.assertRaises(SystemExit) as caught:
                runtime_builder.verify_bridge_artifact(bundle, repo)
            self.assertIn("bridge.meta.json", str(caught.exception))

    def test_rejects_custom_bridge_bundle_without_sidecar(self):
        with tempfile.TemporaryDirectory(prefix="runtime-custom-bridge-") as temp:
            repo = Path(temp)
            bridge = repo / "bridge"
            (bridge / "src").mkdir(parents=True)
            self.copy_bridge_inputs(repo)
            custom = repo / "custom-bundle" / "bridge.cjs"
            custom.parent.mkdir()
            custom.write_text("custom bundle\n", encoding="utf-8")

            with self.assertRaises(SystemExit) as caught:
                runtime_builder.verify_bridge_artifact(custom, repo)
            self.assertIn("bridge.meta.json", str(caught.exception))

            sidecar = custom.parent / "bridge.meta.json"
            sidecar.write_text(json.dumps({
                "schema": 1,
                "sourceSha256": runtime_builder.bridge_source_digest(repo),
                "outputSha256": runtime_builder.sha256(custom),
            }), encoding="utf-8")
            runtime_builder.verify_bridge_artifact(custom, repo)

    def test_reuse_rejects_invalid_uncompressed_bytes_without_crashing(self):
        bridge = ROOT / "bridge" / "dist" / "bridge.cjs"
        if not bridge.is_file():
            self.skipTest("bridge/dist/bridge.cjs is not built")
        meta = runtime_builder.load_bridge_metadata(ROOT)
        with tempfile.TemporaryDirectory(prefix="runtime-manifest-reuse-") as temp:
            out = Path(temp)
            work = out / "arm64-v8a"
            assets = work / "assets" / "runtime"
            jni = work / "jniLibs" / "arm64-v8a"
            assets.mkdir(parents=True)
            jni.mkdir(parents=True)
            for name in ("libproot.so", "libproot-loader.so", "libtalloc.so", "libandroid-shmem.so"):
                (jni / name).write_bytes(b"lib")
            archive = assets / "hermes-rootfs-arm64-v8a.tar.xz"
            archive.write_bytes(b"archive")
            manifest_path = assets / "hermes-manifest.json"
            manifest = runtime_builder.build_manifest(
                meta, abi="arm64-v8a", archive_name=archive.name,
                archive_bytes=archive.stat().st_size, archive_sha256=runtime_builder.sha256(archive),
                uncompressed_bytes=123, bridge_digest=runtime_builder.sha256(bridge),
            )
            manifest_path.write_text(json.dumps(manifest), encoding="utf-8")
            runtime_builder.write_runtime_stamp(
                work, "arm64-v8a", meta, bridge, ROOT, archive, manifest_path,
            )
            self.assertIsNone(runtime_builder.runtime_reuse_reason(out, "arm64-v8a", meta, bridge, ROOT))

            for bad in (0, -1, "123", None, 1.5, True):
                with self.subTest(uncompressedBytes=bad):
                    manifest["uncompressedBytes"] = bad
                    manifest_path.write_text(json.dumps(manifest), encoding="utf-8")
                    reason = runtime_builder.runtime_reuse_reason(out, "arm64-v8a", meta, bridge, ROOT)
                    self.assertIsNotNone(reason)
                    self.assertIn("uncompressedBytes", reason)

    def test_reuse_requires_stamp_and_matching_inputs(self):
        meta = runtime_builder.load_bridge_metadata(ROOT)
        with tempfile.TemporaryDirectory(prefix="runtime-reuse-") as temp:
            out = Path(temp)
            bridge = out / "bridge.cjs"
            bridge.write_bytes(b"test bridge bundle\n")
            reason = runtime_builder.runtime_reuse_reason(out, "arm64-v8a", meta, bridge, ROOT)
            self.assertIsNotNone(reason)
            self.assertIn("build-stamp.json", reason)
            work = out / "arm64-v8a"
            work.mkdir(parents=True)
            (work / runtime_builder.RUNTIME_STAMP_NAME).write_text(json.dumps({
                "schema": runtime_builder.RUNTIME_STAMP_SCHEMA,
                "abi": "arm64-v8a",
                "bridgeSourceSha256": "old",
            }), encoding="utf-8")
            reason = runtime_builder.runtime_reuse_reason(out, "arm64-v8a", meta, bridge, ROOT)
            self.assertIsNotNone(reason)
            self.assertIn("runtimeVersion", reason)

    def test_cli_fails_clearly_for_missing_bridge(self):
        with tempfile.TemporaryDirectory(prefix="runtime-cli-") as temp:
            result = subprocess.run(
                [sys.executable, str(BUILDER_PATH), "--bridge", str(Path(temp) / "missing.cjs"),
                 "--out", str(Path(temp) / "out"), "--cache", str(Path(temp) / "cache")],
                capture_output=True, text=True, timeout=30,
            )
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("missing bridge build", result.stderr + result.stdout)

    def test_cli_fails_clearly_when_uv_is_missing(self):
        bridge = ROOT / "bridge" / "dist" / "bridge.cjs"
        if not bridge.is_file():
            self.skipTest("bridge/dist/bridge.cjs is not built")
        with tempfile.TemporaryDirectory(prefix="runtime-uv-") as temp:
            result = subprocess.run(
                [sys.executable, str(BUILDER_PATH), "--bridge", str(bridge),
                 "--out", str(Path(temp) / "out"), "--cache", str(Path(temp) / "cache"),
                 "--uv", "definitely-not-a-real-uv-binary"],
                capture_output=True, text=True, timeout=30,
            )
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("missing build prerequisite", result.stderr + result.stdout)


RUNTIME_JSON = ROOT / "bridge" / "runtime.json"
KOTLIN_VERSION_PATTERN = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")


class BuildRuntimeContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.module = runtime_builder
        cls.contract = json.loads(RUNTIME_JSON.read_text(encoding="utf-8"))

    def test_runtime_json_contract_values(self):
        contract = self.contract
        self.assertEqual(contract["schema"], 1)
        self.assertEqual(contract["runtime"], "hermes-headless")
        self.assertEqual(contract["protocolVersion"], 2)
        self.assertEqual(contract["hostVersion"], "0.3.0")
        self.assertEqual(contract["pythonVersion"], "3.14.11")
        self.assertEqual(
            contract["upstream"],
            {
                "project": "NousResearch/hermes-agent",
                "hermesVersion": "1.0.4",
                "hermesCommit": "3158e0779add50282a6fa69e16e4eb2a26a9a623",
                "sharedCommit": "446e305fe5508432c6980f06e43d92dab74d0ba0",
                "desktopCommit": "446e305fe5508432c6980f06e43d92dab74d0ba0",
            },
        )
        self.assertEqual(contract["node"], {"minimumMajor": 24, "testedVersion": "24.22.1"})

    def test_build_script_derives_metadata_from_single_json_source(self):
        module = self.module
        self.assertEqual(module.RUNTIME_CONTRACT, self.contract)
        self.assertEqual(module.PROTOCOL_VERSION, 2)
        self.assertEqual(module.HOST_VERSION, "0.3.0")
        self.assertEqual(module.HERMES_VERSION, "1.0.4")
        self.assertEqual(module.HERMES_COMMIT, "3158e0779add50282a6fa69e16e4eb2a26a9a623")
        self.assertEqual(module.SHARED_COMMIT, "446e305fe5508432c6980f06e43d92dab74d0ba0")
        self.assertEqual(module.DESKTOP_COMMIT, "446e305fe5508432c6980f06e43d92dab74d0ba0")
        self.assertEqual(module.NODE_VERSION, "24.22.1")
        self.assertEqual(module.NODE_MINIMUM_MAJOR, 24)
        self.assertEqual(module.PYTHON_VERSION, "3.14.11")
        self.assertEqual(tuple(module.CAPABILITIES), tuple(self.contract["capabilities"]))

    def test_capabilities_cover_pr_and_implemented_desktop_features(self):
        capabilities = self.contract["capabilities"]
        self.assertEqual(len(capabilities), len(set(capabilities)))
        required = {
            "gateway-client",
            "gateway-canonical-protocol",
            "gateway-reconnect",
            "gateway-server-requests",
            "json-lines-host",
            "desktop-state",
            "desktop-history",
            "desktop-interactions",
            "desktop-leases",
            "prepared-submissions",
            "desktop-stream",
            "desktop-live",
        }
        self.assertTrue(required.issubset(capabilities), required - set(capabilities))

    def test_packaging_dependencies_keep_existing_pins_and_locks(self):
        module = self.module
        self.assertEqual(module.UBUNTU_VERSION, "24.04.5")
        self.assertEqual(module.NODE_VERSION, "24.22.1")
        self.assertEqual(module.PYTHON_VERSION, "3.14.11")
        self.assertEqual(module.PBS_RELEASE, "20261211")
        self.assertEqual(module.PROOT_VERSION, "5.1.107.105")
        self.assertEqual(module.TALLOC_VERSION, "2.5.0")
        self.assertEqual(module.SHMEM_VERSION, "0.7")
        self.assertEqual(
            module.PIN["hermes-agent-1.0.4.tar.gz"],
            "58ea134a2a8805555c71f23abbcd95693c4d84e007138a14f2894c5c24d64b5a",
        )
        lock = ROOT / "runtime" / "hermes" / "locks" / "hermes-1.0.4"
        self.assertTrue((lock / "requirements-linux-arm64.txt").is_file())
        self.assertEqual((lock / "overrides.txt").read_text(encoding="utf-8").strip(), "pillow==13.0.0")

    def test_runtime_version_embeds_host_version_and_actual_bridge_digest_prefix(self):
        module = self.module
        with tempfile.TemporaryDirectory(prefix="hermes-runtime-version-") as temp:
            bridge = Path(temp) / "bridge.cjs"
            bridge.write_bytes(b"console.log('bridge-a')\n")
            digest = module.sha256(bridge)
            self.assertEqual(hashlib.sha256(bridge.read_bytes()).hexdigest(), digest)

            version = module.build_runtime_version(self.contract, digest)
            self.assertIn(self.contract["hostVersion"], version)
            self.assertIn(digest[: module.BRIDGE_SHA_PREFIX_LENGTH], version)
            self.assertRegex(version, KOTLIN_VERSION_PATTERN)
            self.assertLessEqual(len(version), 128)
            self.assertTrue(module.is_safe_version(version))

            bridge.write_bytes(b"console.log('bridge-b')\n")
            changed = module.build_runtime_version(self.contract, module.sha256(bridge))
            self.assertNotEqual(version, changed)
            self.assertNotIn(digest[: module.BRIDGE_SHA_PREFIX_LENGTH], changed)

    def test_runtime_version_rejects_unsafe_or_malformed_values(self):
        module = self.module
        digest = "ab" * 32
        self.assertFalse(module.is_safe_version(""))
        self.assertFalse(module.is_safe_version("../escape"))
        self.assertFalse(module.is_safe_version("a" * 129))
        self.assertTrue(module.is_safe_version("a" * 128))
        with self.assertRaises(ValueError):
            module.build_runtime_version(self.contract, "not-a-sha256")
        with self.assertRaises(module.RuntimeContractError):
            module.build_runtime_version(
                {**self.contract, "hostVersion": "0.3/0"},
                digest,
            )

    def test_manifest_satisfies_kotlin_contract_and_archive_checksum_is_whole_archive(self):
        module = self.module
        with tempfile.TemporaryDirectory(prefix="hermes-runtime-manifest-") as temp:
            bridge = Path(temp) / "bridge.cjs"
            bridge.write_bytes(b"console.log('bridge')\n")
            archive = Path(temp) / "hermes-rootfs-arm64-v8a.tar.xz"
            archive.write_bytes(b"whole-archive-bytes")
            bridge_digest = module.sha256(bridge)
            archive_digest = module.sha256(archive)
            manifest = module.build_manifest(
                self.contract,
                abi="arm64-v8a",
                archive_name=archive.name,
                archive_bytes=archive.stat().st_size,
                archive_sha256=archive_digest,
                uncompressed_bytes=123456,
                bridge_digest=bridge_digest,
            )

        self.assertEqual(manifest["schema"], 1)
        self.assertEqual(manifest["runtime"], "hermes-headless")
        self.assertEqual(manifest["protocolVersion"], 2)
        self.assertEqual(manifest["hostVersion"], "0.3.0")
        self.assertEqual(manifest["bridgeVersion"], "0.3.0")
        self.assertEqual(manifest["hermesVersion"], "1.0.4")
        self.assertEqual(manifest["hermesCommit"], "3158e0779add50282a6fa69e16e4eb2a26a9a623")
        self.assertEqual(manifest["sharedCommit"], "446e305fe5508432c6980f06e43d92dab74d0ba0")
        self.assertEqual(manifest["desktopCommit"], "446e305fe5508432c6980f06e43d92dab74d0ba0")
        self.assertEqual(manifest["nodeVersion"], "24.22.1")
        self.assertEqual(manifest["nodeMinimumMajor"], 24)
        self.assertEqual(manifest["pythonVersion"], "3.14.11")
        self.assertEqual(manifest["archive"], "hermes-rootfs-arm64-v8a.tar.xz")
        self.assertEqual(manifest["archiveBytes"], len(b"whole-archive-bytes"))
        self.assertEqual(manifest["archiveSha256"], archive_digest)
        self.assertEqual(manifest["uncompressedBytes"], 123456)
        self.assertEqual(manifest["bridge"], "/opt/hermes-go/bridge/bridge.cjs")
        self.assertEqual(manifest["hermes"], "/opt/hermes-go/bin/hermes")
        self.assertEqual(manifest["node"], "/opt/hermes-go/bin/node")
        self.assertEqual(manifest["capabilities"], self.contract["capabilities"])
        self.assertIn("0.3.0", manifest["runtimeVersion"])
        self.assertIn(bridge_digest[: module.BRIDGE_SHA_PREFIX_LENGTH], manifest["runtimeVersion"])
        self.assertRegex(manifest["runtimeVersion"], KOTLIN_VERSION_PATTERN)
        self.assertNotIn("0.1.0", (manifest["bridgeVersion"], manifest["hostVersion"]))

    def test_contract_loader_rejects_incomplete_or_duplicate_manifests(self):
        module = self.module
        with tempfile.TemporaryDirectory(prefix="hermes-runtime-contract-") as temp:
            path = Path(temp) / "runtime.json"
            path.write_text(json.dumps({**self.contract, "capabilities": ["gateway-client", "gateway-client"]}))
            with self.assertRaises(module.RuntimeContractError):
                module.load_runtime_contract(path)
            missing = dict(self.contract)
            missing.pop("protocolVersion")
            path.write_text(json.dumps(missing))
            with self.assertRaises(module.RuntimeContractError):
                module.load_runtime_contract(path)
            bad_upstream = {**self.contract, "upstream": {"project": "NousResearch/hermes-agent"}}
            path.write_text(json.dumps(bad_upstream))
            with self.assertRaises(module.RuntimeContractError):
                module.load_runtime_contract(path)


if __name__ == "__main__":
    unittest.main()
