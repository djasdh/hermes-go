"""Contract tests for bridge/runtime.json and runtime/hermes/build_runtime.py.

These tests exercise manifest generation with temporary files and never
download archives or repack a PRoot runtime.
"""

from __future__ import annotations

import hashlib
import importlib.util
import json
import re
import sys
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parent.parent
BUILD_SCRIPT = ROOT / "runtime" / "hermes" / "build_runtime.py"
RUNTIME_JSON = ROOT / "bridge" / "runtime.json"
KOTLIN_VERSION_PATTERN = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")


def load_build_runtime():
    spec = importlib.util.spec_from_file_location("hermes_build_runtime", BUILD_SCRIPT)
    if spec is None or spec.loader is None:
        raise AssertionError(f"cannot load {BUILD_SCRIPT}")
    module = importlib.util.module_from_spec(spec)
    sys.modules.setdefault(spec.name, module)
    spec.loader.exec_module(module)
    return module


class BuildRuntimeContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.module = load_build_runtime()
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
