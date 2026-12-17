"""Exercise the shipped build-apk shell with tiny files and a fake Flutter.

No Flutter, Gradle, JVM or real APK is built by these tests.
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


def find_bash():
    override = os.environ.get("HERMES_TEST_BASH")
    if override:
        return override
    if os.name == "nt":
        candidates = []
        git = shutil.which("git")
        if git:
            git_root = Path(git).resolve().parent.parent
            candidates += [str(git_root / "bin/bash.exe"), str(git_root / "usr/bin/bash.exe")]
        for env in ("ProgramFiles", "ProgramFiles(x86)", "LOCALAPPDATA"):
            base = os.environ.get(env)
            if not base:
                continue
            candidates += [
                str(Path(base) / "Git/bin/bash.exe"),
                str(Path(base) / "Git/usr/bin/bash.exe"),
                str(Path(base) / "Programs/Git/bin/bash.exe"),
            ]
        candidates.append(r"C:\Program Files\Git\bin\bash.exe")
        for candidate in candidates:
            if Path(candidate).is_file():
                return candidate
    return shutil.which("bash") or "bash"


FLUTTER = f"#!{sys.executable}\n" + r'''import json, os, pathlib, sys
args = sys.argv[1:]
with open(os.environ['BUILD_APK_TEST_CALLS'], 'a') as out:
    out.write(json.dumps(args) + '\n')
if code := int(os.environ.get('BUILD_APK_TEST_FLUTTER_EXIT', '0')):
    sys.exit(code)
flavor = args[args.index('--flavor') + 1]
mode = next(arg[2:] for arg in reversed(args) if arg in ('--release', '--debug', '--profile'))
def value(flag):
    return args[args.index(flag) + 1] if flag in args else None
apk = pathlib.Path('build/app/outputs/flutter-apk') / f'app-{flavor}-{mode}.apk'
apk.parent.mkdir(parents=True, exist_ok=True)
apk.write_text(json.dumps({'name': value('--build-name'), 'code': value('--build-number'), 'args': args}))
'''
AAPT2 = f"#!{sys.executable}\n" + r'''import json, os, pathlib, sys
apk = pathlib.Path(sys.argv[-1])
data = json.loads(apk.read_text())
name = os.environ.get('BUILD_APK_TEST_AAPT2_NAME', data['name'])
code = os.environ.get('BUILD_APK_TEST_AAPT2_CODE', data['code'])
print(f"package: name='io.github.djasdh.hermes_go' versionCode='{code}' versionName='{name}'")
'''


class BuildApkRuntimeTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="build-apk-test-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        (self.root / "tooling").mkdir()
        (self.root / "app").mkdir()
        for name in ("build-apk.sh", "build_number.py"):
            shutil.copy2(ROOT / "tooling" / name, self.root / "tooling" / name)
        prepare = self.root / "tooling/prepare_runtime.py"
        prepare.write_text(
            "#!" + sys.executable + "\n" + r'''import json, os, sys
with open(os.environ['BUILD_APK_TEST_PREPARE_CALLS'], 'a') as out:
    out.write(json.dumps(sys.argv[1:]) + '\n')
sys.exit(int(os.environ.get('BUILD_APK_TEST_PREPARE_EXIT', '0')))
''',
            encoding="utf-8",
        )
        prepare.chmod(0o755)
        (self.root / "app/pubspec.yaml").write_text("version: 2.3.4+1\n", encoding="utf-8")
        self.calls_file = self.root / "flutter-calls.jsonl"
        self.prepare_file = self.root / "prepare-calls.jsonl"
        tools = self.root / "bin"
        tools.mkdir()
        flutter = tools / "flutter"
        flutter.write_text(FLUTTER, encoding="utf-8")
        flutter.chmod(0o755)
        aapt = tools / "aapt2"
        aapt.write_text(AAPT2, encoding="utf-8")
        aapt.chmod(0o755)
        self.tools = tools
        self.bash = find_bash()
        self.env = dict(os.environ, PATH=str(tools) + os.pathsep + os.environ["PATH"],
                        BUILD_APK_TEST_CALLS=str(self.calls_file),
                        BUILD_APK_TEST_PREPARE_CALLS=str(self.prepare_file))
        for name in ("BUILD_APK_TEST_FLUTTER_EXIT", "BUILD_APK_TEST_AAPT2_NAME", "BUILD_APK_TEST_AAPT2_CODE",
                     "BUILD_APK_TEST_PREPARE_EXIT"):
            self.env.pop(name, None)

    def run_script(self, *args, keep_daemon=True, env=None):
        self.calls_file.unlink(missing_ok=True)
        self.prepare_file.unlink(missing_ok=True)
        command = [self.bash, str(self.root / "tooling/build-apk.sh")]
        if keep_daemon:
            command.append("--keep-daemon")
        command.extend(args)
        return subprocess.run(
            command,
            env=env or self.env,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=15,
        )

    def calls(self):
        if not self.calls_file.exists():
            return []
        return [json.loads(line) for line in self.calls_file.read_text(encoding="utf-8").splitlines()]

    def prepare_calls(self):
        if not self.prepare_file.exists():
            return []
        return [json.loads(line) for line in self.prepare_file.read_text(encoding="utf-8").splitlines()]

    def assert_contains_option(self, args, flag, value):
        self.assertIn(flag, args)
        self.assertEqual(args[args.index(flag) + 1], value)

    def assert_blocked(self, result, message):
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn(message, result.stderr)
        self.assertEqual(self.calls(), [], "validation must finish before any Flutter build")

    def test_release_default_arm64_reads_pubspec_version(self):
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = self.calls()
        self.assertEqual(len(calls), 1)
        args = calls[0]
        self.assertIn("--release", args)
        self.assert_contains_option(args, "--flavor", "arm64")
        self.assert_contains_option(args, "--target-platform", "android-arm64")
        self.assert_contains_option(args, "--build-name", "2.3.4")
        code = args[args.index("--build-number") + 1]
        self.assertRegex(code, r"^[0-9]{7,10}$")
        self.assertIn(f"--dart-define=HERMES_APP_VERSION=2.3.4+{code}", args)
        apk = self.root / "app/build/app/outputs/flutter-apk/app-arm64-release.apk"
        self.assertTrue(apk.is_file())
        self.assertEqual(json.loads(apk.read_text())["code"], code)
        self.assertIn(f"Hermes Go 2.3.4 ({code}", result.stdout)

    def test_both_flavors_build_with_one_number_and_verify_apks(self):
        result = self.run_script("-f", "all", "-n", "10251234")
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = self.calls()
        self.assertEqual([args[args.index("--flavor") + 1] for args in calls], ["arm64", "x64"])
        self.assertEqual([args[args.index("--target-platform") + 1] for args in calls],
                         ["android-arm64", "android-x64"])
        self.assertEqual({args[args.index("--build-number") + 1] for args in calls}, {"10251234"})
        for flavor in ("arm64", "x64"):
            apk = self.root / f"app/build/app/outputs/flutter-apk/app-{flavor}-release.apk"
            self.assertTrue(apk.is_file())
            self.assertEqual(json.loads(apk.read_text())["name"], "2.3.4")
            self.assertEqual(json.loads(apk.read_text())["code"], "10251234")
        self.assertIn("Hermes Go 2.3.4 (10251234,", result.stdout)
        self.assertEqual(result.stdout.count("Hermes Go"), 2)

    def test_debug_profile_target_and_extra_flags_are_passed_through(self):
        for mode in ("debug", "profile"):
            with self.subTest(mode=mode):
                result = self.run_script("--" + mode, "-f", "x64", "-t", "lib/dev/probe_main.dart",
                                         "-n", "10251234", "--build-name", "0.9.0",
                                         "--", "--dart-define=K=V")
                self.assertEqual(result.returncode, 0, result.stderr)
                args = self.calls()[0]
                self.assertIn("--" + mode, args)
                self.assert_contains_option(args, "--flavor", "x64")
                self.assert_contains_option(args, "--target-platform", "android-x64")
                self.assert_contains_option(args, "--build-name", "0.9.0")
                self.assert_contains_option(args, "--build-number", "10251234")
                self.assert_contains_option(args, "-t", "lib/dev/probe_main.dart")
                self.assertIn("--dart-define=K=V", args)
                self.assertIn("--dart-define=HERMES_APP_VERSION=0.9.0+10251234", args)
                apk = self.root / f"app/build/app/outputs/flutter-apk/app-x64-{mode}.apk"
                self.assertTrue(apk.is_file())

    def test_dry_run_does_not_invoke_flutter(self):
        result = self.run_script("--dry-run", "-f", "all", "-n", "10251234", keep_daemon=False)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.calls(), [])
        self.assertEqual(result.stdout.count("flutter build apk"), 2)
        self.assertIn("gradlew --stop", result.stdout)
        kept = self.run_script("--dry-run", "-f", "all", "-n", "10251234", keep_daemon=True)
        self.assertEqual(kept.returncode, 0, kept.stderr)
        self.assertNotIn("gradlew --stop", kept.stdout)

    def test_aapt2_mismatch_stops_the_build(self):
        for variable, value, message in (
            ("BUILD_APK_TEST_AAPT2_NAME", "9.9.9", "expected versionName '2.3.4'"),
            ("BUILD_APK_TEST_AAPT2_CODE", "10251233", "expected versionName '2.3.4' versionCode '10251234'"),
        ):
            with self.subTest(variable=variable):
                result = self.run_script("-n", "10251234", env=dict(self.env, **{variable: value}))
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(message, result.stderr)

    def test_missing_aapt2_warns_and_builds(self):
        aapt = self.tools / "aapt2"
        aapt.unlink()
        try:
            if shutil.which("aapt2", path=self.env["PATH"]):
                self.skipTest("system aapt2 is available")
            env = dict(self.env, ANDROID_HOME=str(self.root / "no-sdk"),
                       ANDROID_SDK_ROOT=str(self.root / "no-sdk"))
            result = self.run_script("-n", "10251234", env=env)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("aapt2 not found", result.stderr)
            self.assertEqual(len(self.calls()), 1)
        finally:
            aapt.write_text(AAPT2, encoding="utf-8")
            aapt.chmod(0o755)

    def test_leading_zero_build_number_uses_one_decimal_value(self):
        result = self.run_script("--debug", "-f", "arm64", "--build-number", "00010251234")
        self.assertEqual(result.returncode, 0, result.stderr)
        args = self.calls()[0]
        self.assert_contains_option(args, "--build-number", "10251234")
        self.assertIn("--dart-define=HERMES_APP_VERSION=2.3.4+10251234", args)

    def test_placeholder_build_number_is_rejected_before_flutter(self):
        for value in ("1", "0001"):
            with self.subTest(value=value):
                self.assert_blocked(self.run_script("--debug", "-n", value), "reserved")

    def test_invalid_custom_build_number_is_rejected_before_flutter(self):
        for value in ("0", "0000", "2100000001", "abc"):
            with self.subTest(value=value):
                self.assertNotEqual(self.run_script("--debug", "-n", value).returncode, 0)
                self.assertEqual(self.calls(), [])

    def test_extra_mode_flags_cannot_bypass_the_script(self):
        for arg in ("--release", "--profile", "--debug", "--no-debug", "--release=true"):
            with self.subTest(arg=arg):
                self.assert_blocked(self.run_script("--debug", "--", arg), "set by this script")
        self.assert_blocked(self.run_script("--", "--split-per-abi"), "already split by ABI")

    def test_legacy_channel_and_companion_options_are_gone(self):
        for option in ("--beta", "--side", "--run", "--no-star", "--no-companion"):
            with self.subTest(option=option):
                self.assert_blocked(self.run_script(option), "unknown option")

    def test_arm64_preflight_builds_bridge_and_runtime_before_flutter(self):
        result = self.run_script("-n", "10251234")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.prepare_calls(), [["--abi", "arm64-v8a"]])
        self.assertEqual(len(self.calls()), 1)
        self.assertIn("preparing headless runtime", result.stdout)

        x64 = self.run_script("-f", "x64", "-n", "10251234")
        self.assertEqual(x64.returncode, 0, x64.stderr)
        self.assertEqual(self.prepare_calls(), [])
        self.assertEqual(len(self.calls()), 1)

        both = self.run_script("-f", "all", "-n", "10251234")
        self.assertEqual(both.returncode, 0, both.stderr)
        self.assertEqual(self.prepare_calls(), [["--abi", "arm64-v8a"]])
        self.assertEqual(len(self.calls()), 2)

    def test_arm64_preflight_failure_stops_before_flutter(self):
        result = self.run_script("-n", "10251234",
                                 env=dict(self.env, BUILD_APK_TEST_PREPARE_EXIT="17"))
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("headless runtime preparation failed", result.stderr)
        self.assertEqual(self.calls(), [])
        self.assertEqual(self.prepare_calls(), [["--abi", "arm64-v8a"]])

    def test_dry_run_prints_runtime_preflight_for_arm64_only(self):
        result = self.run_script("--dry-run", "-f", "all", "-n", "10251234", keep_daemon=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("prepare_runtime.py", result.stdout)
        self.assertEqual(self.prepare_calls(), [])
        result = self.run_script("--dry-run", "-f", "x64", "-n", "10251234", keep_daemon=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn("prepare_runtime.py", result.stdout)

    def test_exit_cleanup_stops_gradle_daemon_unless_kept(self):
        android = self.root / "app/android"
        android.mkdir()
        stop_log = self.root / "gradle-stop.log"
        gradlew = android / "gradlew"
        gradlew.write_text('#!/bin/sh\nprintf "%s\\n" "$@" > "$BUILD_APK_TEST_STOP_LOG"\n', encoding="utf-8")
        gradlew.chmod(0o755)
        env = dict(self.env, BUILD_APK_TEST_STOP_LOG=str(stop_log))
        for flutter_exit in (0, 23):
            for keep_daemon in (False, True):
                with self.subTest(flutter_exit=flutter_exit, keep_daemon=keep_daemon):
                    stop_log.unlink(missing_ok=True)
                    result = self.run_script("--debug", "-n", "10251234", keep_daemon=keep_daemon,
                                             env=dict(env, BUILD_APK_TEST_FLUTTER_EXIT=str(flutter_exit)))
                    self.assertEqual(result.returncode, flutter_exit, result.stderr)
                    if keep_daemon:
                        self.assertFalse(stop_log.exists())
                    else:
                        self.assertEqual(stop_log.read_text().splitlines(), ["--stop", "-q"])


if __name__ == "__main__":
    unittest.main()
