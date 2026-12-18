"""远端手机 worker 工具目录、逐行协议与 APK 内置包布局测试。"""

from __future__ import annotations

import json
import os
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parents[1]
ROOT_DIR = TOOLS_DIR.parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

from hermes_mcp import phone  # noqa: E402
from hermes_plugin.phone_tools import (  # noqa: E402
    DEFAULT_PLATFORMS,
    iter_phone_tools,
)

EXPECTED_TOOLS = {f'phone_{name}' for name in phone.TOOLS if name != 'diagnostics'}


def base_env(tmp: Path, *, pythonpath: str) -> dict[str, str]:
    return {
        "PATH": os.environ.get("PATH", ""),
        "HOME": str(tmp),
        "TMPDIR": str(tmp),
        "LANG": "C.UTF-8",
        "LC_ALL": "C.UTF-8",
        "PYTHONPATH": pythonpath,
        "PYTHONDONTWRITEBYTECODE": "1",
    }


def build_apk_zip(target: Path) -> None:
    """按 app/android/app/build.gradle.kts 的 hermes-phone.zip 布局打包。"""
    with zipfile.ZipFile(target, "w") as archive:
        bootstrap = ROOT_DIR / "runtime" / "hermes" / "guest" / "phone_bootstrap.py"
        archive.write(bootstrap, "__main__.py")
        for path in sorted((TOOLS_DIR / "hermes_plugin").iterdir()):
            if path.suffix in {".py", ".yaml"}:
                archive.write(path, f"hermes-phone/{path.name}")
        for path in sorted((TOOLS_DIR / "hermes_mcp").glob("*.py")):
            if path.name not in {"synthetic.py", "__main__.py", "server.py"}:
                archive.write(path, f"hermes_mcp/{path.name}")


class RemoteWorkerTests(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.tmp = Path(self._tmp.name)

    def run_worker(
        self,
        *args: str,
        pythonpath: str | None = None,
        input_text: str = "",
        extra_env: dict[str, str] | None = None,
        cwd: Path | None = None,
    ) -> subprocess.CompletedProcess[bytes]:
        env = base_env(self.tmp, pythonpath=pythonpath or str(TOOLS_DIR))
        env.update(extra_env or {})
        return subprocess.run(
            [sys.executable, "-B", "-m", "hermes_mcp.remote_worker", *args],
            cwd=str(cwd or self.tmp),
            env=env,
            input=input_text.encode("utf-8"),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=30,
            check=False,
        )

    def assert_catalog(self, proc: subprocess.CompletedProcess[bytes]) -> None:
        self.assertEqual(proc.returncode, 0, proc.stderr.decode("utf-8", "replace"))
        self.assertEqual(proc.stdout.count(b"\n"), 1)
        self.assertTrue(proc.stdout.endswith(b"\n"))
        payload = json.loads(proc.stdout.decode("utf-8"))
        self.assertEqual(set(payload), {"tools", "platforms", "sdk"})
        self.assertEqual(payload["platforms"], ["cli"])
        sdk = payload["sdk"]
        self.assertEqual(set(sdk), {"version", "groups"})
        self.assertEqual(sdk["version"], 1)
        self.assertEqual(
            sdk["groups"],
            {
                f"phone_{raw}": {
                    "namespace": spec["namespace"],
                    "actions": json.loads(json.dumps(spec["actions"], ensure_ascii=False)),
                }
                for raw, spec in phone.GROUP_SPECS.items()
            },
        )
        self.assertEqual(list(DEFAULT_PLATFORMS), ["cli"])
        tools = payload["tools"]
        self.assertIsInstance(tools, list)
        self.assertEqual(len(tools), len(EXPECTED_TOOLS))
        self.assertEqual({item["name"] for item in tools}, EXPECTED_TOOLS)
        self.assertNotIn("phone_diagnostics", {item["name"] for item in tools})
        self.assertEqual([item["name"] for item in tools], [item[1] for item in iter_phone_tools()])
        expected = {
            registered_name: (description, parameters)
            for _raw, registered_name, description, parameters in iter_phone_tools()
        }
        for item in tools:
            self.assertEqual(set(item), {"name", "description", "parameters"})
            self.assertNotIn("sdk", item)
            self.assertEqual(item["description"], expected[item["name"]][0])
            self.assertEqual(item["parameters"], expected[item["name"]][1])

    def test_catalog_prints_one_json_line_without_touching_device(self) -> None:
        marker = self.tmp / "device-touched"
        device_command = json.dumps([
            sys.executable,
            "-c",
            f"from pathlib import Path; Path({str(marker)!r}).write_text('touched')",
        ])
        proc = self.run_worker(
            "--catalog",
            extra_env={
                "HERMES_DEVICE_COMMAND": device_command,
                "HERMES_PHONE_BRIDGE_CONFIG": str(self.tmp / "missing-bridge.json"),
            },
        )
        self.assert_catalog(proc)
        self.assertFalse(marker.exists(), "--catalog 不应触碰设备")
        self.assertEqual(proc.stdout.decode("utf-8").strip().count("\n"), 0)

    def test_catalog_matches_shared_phone_registry(self) -> None:
        for raw_name, registered_name, _description, _parameters in iter_phone_tools():
            self.assertIn(raw_name, phone.TOOLS)
            self.assertEqual(registered_name, f"phone_{raw_name}")
        self.assertNotIn("phone_diagnostics", EXPECTED_TOOLS)
        proc = self.run_worker("--catalog")
        self.assert_catalog(proc)

    def test_line_protocol_unchanged_and_diagnostics_rejected(self) -> None:
        requests = [
            {"name": "phone_diagnostics", "args": {}, "session": "s", "turn": "t", "call": "c1"},
            {"name": "diagnostics", "args": {}, "session": "s", "turn": "t", "call": "c2"},
        ]
        proc = self.run_worker(
            input_text="".join(json.dumps(item) + "\n" for item in requests),
        )
        self.assertEqual(proc.returncode, 0, proc.stderr.decode("utf-8", "replace"))
        lines = proc.stdout.decode("utf-8").splitlines()
        self.assertEqual(len(lines), 2)
        for line in lines:
            self.assertEqual(json.loads(line), {"ok": False, "error": "未开放该手机工具"})

    def test_worker_catalog_inside_apk_zip_layout(self) -> None:
        archive = self.tmp / "hermes-phone.zip"
        build_apk_zip(archive)

        proc = self.run_worker(
            "--catalog",
            pythonpath=str(archive),
            extra_env={
                "HERMES_DEVICE_COMMAND": json.dumps([sys.executable, "-c", "raise SystemExit(9)"]),
            },
        )
        self.assert_catalog(proc)

        script = (
            "import importlib, sys\n"
            "plugin = importlib.import_module('hermes-phone')\n"
            "sys.stdout.write(plugin.render_manifest('name: hermes-phone\\n'))\n"
        )
        env = base_env(self.tmp, pythonpath=str(archive))
        rendered = subprocess.run(
            [sys.executable, "-B", "-c", script],
            cwd=str(self.tmp),
            env=env,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=30,
            check=False,
        )
        self.assertEqual(rendered.returncode, 0, rendered.stderr.decode("utf-8", "replace"))
        text = rendered.stdout.decode("utf-8")
        self.assertIn("provides_tools:", text)
        for name in EXPECTED_TOOLS:
            self.assertIn(f"  - {name}\n", text)
        self.assertNotIn("phone_diagnostics", text)


if __name__ == "__main__":
    unittest.main()
