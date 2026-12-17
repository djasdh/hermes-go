"""Unit tests for the headless runtime builder metadata and freshness guards.

These do not download rootfs inputs or invoke uv; they exercise the shared
provenance parser, runtimeVersion, bridge freshness proof and stale detection.
"""

import importlib.util
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parent.parent
BUILDER_PATH = ROOT / "runtime" / "hermes" / "build_runtime.py"
spec = importlib.util.spec_from_file_location("hermes_build_runtime", BUILDER_PATH)
runtime_builder = importlib.util.module_from_spec(spec)
assert spec.loader is not None
sys.modules[spec.name] = runtime_builder
spec.loader.exec_module(runtime_builder)


class BuildRuntimeMetadataTest(unittest.TestCase):
    def test_reads_provenance_from_bridge_manifest_and_package(self):
        meta = runtime_builder.load_bridge_metadata(ROOT)
        self.assertEqual(meta.schema, 1)
        self.assertEqual(meta.runtime, "hermes-headless")
        self.assertEqual(meta.host_version, "0.2.0")
        self.assertEqual(meta.bridge_version, "0.2.0")
        self.assertEqual(meta.hermes_version, "1.0.4")
        self.assertEqual(meta.hermes_commit, "3158e0779add50282a6fa69e16e4eb2a26a9a623")
        self.assertEqual(meta.shared_commit, "446e305fe5508432c6980f06e43d92dab74d0ba0")
        self.assertEqual(meta.node_minimum_major, 24)
        self.assertEqual(meta.capabilities, (
            "gateway-client",
            "gateway-canonical-protocol",
            "gateway-reconnect",
            "gateway-server-requests",
            "json-lines-host",
        ))

    def test_rejects_drift_between_package_and_manifest(self):
        with tempfile.TemporaryDirectory(prefix="runtime-metadata-") as temp:
            repo = Path(temp)
            bridge = repo / "bridge"
            (bridge / "src").mkdir(parents=True)
            shutil.copy2(ROOT / "bridge/src/runtime-manifest.ts", bridge / "src/runtime-manifest.ts")
            package = json.loads((ROOT / "bridge/package.json").read_text(encoding="utf-8"))
            package["version"] = "0.1.0"
            (bridge / "package.json").write_text(json.dumps(package), encoding="utf-8")
            with self.assertRaises(SystemExit) as caught:
                runtime_builder.load_bridge_metadata(repo)
            self.assertIn("bridge metadata drift", str(caught.exception))

            package["version"] = "0.2.0"
            package["engines"]["node"] = ">=22"
            (bridge / "package.json").write_text(json.dumps(package), encoding="utf-8")
            with self.assertRaises(SystemExit) as caught:
                runtime_builder.load_bridge_metadata(repo)
            self.assertIn("engines.node", str(caught.exception))

    def test_runtime_version_distinguishes_host_versions_and_stays_android_safe(self):
        meta = runtime_builder.load_bridge_metadata(ROOT)
        older = runtime_builder.BridgeMetadata(**{**meta.__dict__, "host_version": "0.1.0", "bridge_version": "0.1.0"})
        current = runtime_builder.BridgeMetadata(**{**meta.__dict__, "host_version": "0.2.0", "bridge_version": "0.2.0"})
        old_version = runtime_builder.runtime_version(older)
        new_version = runtime_builder.runtime_version(current)
        self.assertNotEqual(old_version, new_version)
        self.assertIn("-host0.1.0", old_version)
        self.assertIn("-host0.2.0", new_version)
        for version in (old_version, new_version):
            self.assertRegex(version, r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
            self.assertLessEqual(len(version), 128)
            self.assertTrue(version.startswith("p0-3-hermes1.0.4-node24.22.1-python3.14.11-"))

    def test_manifest_provenance_matches_bridge_metadata(self):
        meta = runtime_builder.load_bridge_metadata(ROOT)
        manifest = runtime_builder.make_runtime_manifest(
            meta,
            "arm64-v8a",
            "hermes-rootfs-arm64-v8a.tar.xz",
            123,
            "a" * 64,
            456,
        )
        self.assertEqual(manifest["schema"], meta.schema)
        self.assertEqual(manifest["runtime"], meta.runtime)
        self.assertEqual(manifest["hostVersion"], meta.host_version)
        self.assertEqual(manifest["bridgeVersion"], meta.bridge_version)
        self.assertEqual(manifest["hermesVersion"], meta.hermes_version)
        self.assertEqual(manifest["hermesCommit"], meta.hermes_commit)
        self.assertEqual(manifest["sharedCommit"], meta.shared_commit)
        self.assertEqual(manifest["nodeMinimumMajor"], meta.node_minimum_major)
        self.assertEqual(manifest["capabilities"], list(meta.capabilities))
        self.assertEqual(manifest["runtimeVersion"], runtime_builder.runtime_version(meta))
        self.assertEqual(runtime_builder.sha256_bytes(b"x"), __import__("hashlib").sha256(b"x").hexdigest())

    def test_rejects_stale_or_unproven_bridge_bundle(self):
        with tempfile.TemporaryDirectory(prefix="runtime-bridge-proof-") as temp:
            repo = Path(temp)
            bridge = repo / "bridge"
            dist = bridge / "dist"
            (bridge / "src").mkdir(parents=True)
            dist.mkdir(parents=True)
            shutil.copy2(ROOT / "bridge/src/runtime-manifest.ts", bridge / "src/runtime-manifest.ts")
            shutil.copy2(ROOT / "bridge/package.json", bridge / "package.json")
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

            (bridge / "src/runtime-manifest.ts").write_text(
                (bridge / "src/runtime-manifest.ts").read_text(encoding="utf-8") + "\n// changed\n",
                encoding="utf-8",
            )
            with self.assertRaises(SystemExit) as caught:
                runtime_builder.verify_bridge_artifact(bundle, repo)
            self.assertIn("stale bridge build", str(caught.exception))

            sidecar.unlink()
            with self.assertRaises(SystemExit) as caught:
                runtime_builder.verify_bridge_artifact(bundle, repo)
            self.assertIn("bridge.meta.json", str(caught.exception))

    def test_rejects_custom_bridge_bundle_without_sidecar(self):
        with tempfile.TemporaryDirectory(prefix="runtime-custom-bridge-") as temp:
            repo = Path(temp)
            bridge = repo / "bridge"
            (bridge / "src").mkdir(parents=True)
            shutil.copy2(ROOT / "bridge/src/runtime-manifest.ts", bridge / "src/runtime-manifest.ts")
            shutil.copy2(ROOT / "bridge/package.json", bridge / "package.json")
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
            manifest = runtime_builder.make_runtime_manifest(
                meta,
                "arm64-v8a",
                archive.name,
                archive.stat().st_size,
                runtime_builder.sha256(archive),
                123,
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


if __name__ == "__main__":
    unittest.main()
