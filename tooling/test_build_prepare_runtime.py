"""Tests for tooling/prepare_runtime.py orchestration and failure handling.

The script is copied into a temporary repository so no real bridge build or
runtime download runs; fake Node and runtime builder executables record calls.
"""

import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parent.parent

FAKE_BUILDER = r'''import json, os, sys
with open(os.environ["PREPARE_TEST_RUNTIME_LOG"], "a", encoding="utf-8") as out:
    out.write(json.dumps(sys.argv[1:]) + "\n")
sys.exit(int(os.environ.get("PREPARE_TEST_RUNTIME_EXIT", "0")))
'''

FAKE_NODE = r'''import json, os, pathlib, sys
with open(os.environ["PREPARE_TEST_NODE_LOG"], "a", encoding="utf-8") as out:
    out.write(json.dumps(sys.argv[1:]) + "\n")
if int(os.environ.get("PREPARE_TEST_NODE_EXIT", "0")):
    sys.exit(int(os.environ["PREPARE_TEST_NODE_EXIT"]))
if os.environ.get("PREPARE_TEST_NODE_SKIP_DIST") != "1":
    dist = pathlib.Path.cwd() / "bridge" / "dist"
    dist.mkdir(parents=True, exist_ok=True)
    (dist / "bridge.cjs").write_text("bundle\n", encoding="utf-8")
    (dist / "bridge.meta.json").write_text("{}\n", encoding="utf-8")
'''


def write_fake_node(repo: Path) -> Path:
    script = repo / "fake-node.py"
    script.write_text(FAKE_NODE, encoding="utf-8")
    if os.name == "nt":
        wrapper = repo / "fake-node.cmd"
        wrapper.write_text(f'@"{sys.executable}" "{script}" %*\r\n', encoding="utf-8")
        return wrapper
    wrapper = repo / "fake-node"
    wrapper.write_text(f"#!{sys.executable}\n{FAKE_NODE}", encoding="utf-8")
    wrapper.chmod(0o755)
    return wrapper


class PrepareRuntimeTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="prepare-runtime-test-")
        self.addCleanup(temporary.cleanup)
        self.repo = Path(temporary.name)
        (self.repo / "tooling").mkdir()
        shutil.copy2(ROOT / "tooling/prepare_runtime.py", self.repo / "tooling/prepare_runtime.py")
        (self.repo / "bridge/scripts").mkdir(parents=True)
        (self.repo / "bridge/scripts/build.mjs").write_text("// fake bridge builder\n", encoding="utf-8")
        (self.repo / "bridge/src").mkdir()
        (self.repo / "bridge/src/runtime-manifest.ts").write_text("export const x = 1\n", encoding="utf-8")
        (self.repo / "bridge/package.json").write_text('{"version": "0.2.0"}\n', encoding="utf-8")
        (self.repo / "runtime/hermes").mkdir(parents=True)
        (self.repo / "runtime/hermes/build_runtime.py").write_text(FAKE_BUILDER, encoding="utf-8")

        self.node = write_fake_node(self.repo)
        self.node_log = self.repo / "node-calls.jsonl"
        self.runtime_log = self.repo / "runtime-calls.jsonl"
        self.env = dict(
            os.environ,
            HERMES_NODE=str(self.node),
            PREPARE_TEST_NODE_LOG=str(self.node_log),
            PREPARE_TEST_RUNTIME_LOG=str(self.runtime_log),
        )
        for name in (
            "PREPARE_TEST_NODE_EXIT",
            "PREPARE_TEST_NODE_SKIP_DIST",
            "PREPARE_TEST_RUNTIME_EXIT",
        ):
            self.env.pop(name, None)

    def run_script(self, *args, env=None):
        return subprocess.run(
            [sys.executable, str(self.repo / "tooling/prepare_runtime.py"), *args],
            cwd=self.repo,
            env=env or self.env,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=30,
        )

    def entries(self, path: Path):
        if not path.exists():
            return []
        return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()]

    def test_runs_bridge_build_then_runtime_builder_with_exact_bundle(self):
        result = self.run_script("--abi", "arm64-v8a")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(
            self.entries(self.node_log),
            [[str(self.repo / "bridge/scripts/build.mjs")]],
        )
        dist = self.repo / "bridge/dist/bridge.cjs"
        self.assertTrue(dist.is_file())
        self.assertTrue((self.repo / "bridge/dist/bridge.meta.json").is_file())
        self.assertEqual(
            self.entries(self.runtime_log),
            [[
                "--abi", "arm64-v8a",
                "--bridge", str(dist),
                "--reuse-if-current",
            ]],
        )
        self.assertIn("ensuring runtime archive + manifest for arm64-v8a", result.stdout)

    def test_missing_bridge_prerequisites_fail_before_running_node(self):
        (self.repo / "bridge/package.json").unlink()
        result = self.run_script()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("missing bridge build prerequisites", result.stderr)
        self.assertEqual(self.entries(self.node_log), [])
        self.assertEqual(self.entries(self.runtime_log), [])

    def test_unusable_node_override_fails_clearly(self):
        env = dict(self.env, HERMES_NODE=str(self.repo / "missing-node"))
        result = self.run_script(env=env)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("cannot execute Node.js", result.stderr)
        self.assertEqual(self.entries(self.runtime_log), [])

    def test_bridge_build_failure_stops_before_runtime_builder(self):
        env = dict(self.env, PREPARE_TEST_NODE_EXIT="3")
        result = self.run_script(env=env)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("bridge build failed", result.stderr)
        self.assertEqual(self.entries(self.runtime_log), [])

    def test_bridge_build_missing_output_proof_fails(self):
        env = dict(self.env, PREPARE_TEST_NODE_SKIP_DIST="1")
        result = self.run_script(env=env)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("bridge build did not produce", result.stderr)
        self.assertEqual(self.entries(self.runtime_log), [])

    def test_runtime_builder_failure_is_reported(self):
        env = dict(self.env, PREPARE_TEST_RUNTIME_EXIT="5")
        result = self.run_script(env=env)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("runtime build for arm64-v8a failed", result.stderr)
        self.assertEqual(len(self.entries(self.runtime_log)), 1)

    def test_unsupported_abi_is_rejected(self):
        result = self.run_script("--abi", "x86_64")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.entries(self.node_log), [])
        self.assertEqual(self.entries(self.runtime_log), [])


if __name__ == "__main__":
    unittest.main()
