"""独立设备黑盒运行器白盒测试（注入假 adb，不占用模拟器、不接触真机）。"""

from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path
from typing import Any, Callable

try:
    from . import contract as C
    from . import runner as R
except ImportError:  # 直接 discover 或执行脚本时
    import contract as C  # type: ignore[no-redef]
    import runner as R  # type: ignore[no-redef]


DEFAULT_OK = (0, "OK (1 test)\nINSTRUMENTATION_CODE: -1\n", "")


class FakeAdb:
    def __init__(
        self,
        *,
        qemu: str = "1",
        target_path: str | None = "package:/data/app/hermes/base.apk",
        test_path: str | None = "package:/data/app/hermes.test/base.apk",
        instrument: Callable[[str, dict[str, str]], tuple[int, str, str]] | None = None,
        permissions: dict[str, bool] | None = None,
        pids: str = "1234",
        kill_effective: bool = True,
        run_as_kill_effective: bool = True,
        screen_off: bool = False,
        target_resumed: bool = False,
        home_changes_foreground: bool = True,
        permission_dump_missing: bool = False,
        fail_pm: bool = False,
    ) -> None:
        self.qemu = qemu
        self.target_path = target_path
        self.test_path = test_path
        self.instrument = instrument or (lambda selector, extras: DEFAULT_OK)
        self.permissions = permissions if permissions is not None else {
            C.RUNTIME_PERMISSIONS["images"]: False,
            C.RUNTIME_PERMISSIONS["contacts"]: False,
            C.RUNTIME_PERMISSIONS["videos"]: False,
            C.RUNTIME_PERMISSIONS["audio"]: False,
            C.RUNTIME_PERMISSIONS["calendar"]: False,
            C.RUNTIME_PERMISSIONS["notifications"]: False,
        }
        self.pids = pids
        self.kill_effective = kill_effective
        self.run_as_kill_effective = run_as_kill_effective
        self.screen_off = screen_off
        self.target_resumed = target_resumed
        self.home_changes_foreground = home_changes_foreground
        self.permission_dump_missing = permission_dump_missing
        self.fail_pm = fail_pm
        self.calls: list[tuple[str, list[str]]] = []
        self.keys: list[str] = []

    def instrument_calls(self) -> list[tuple[str, dict[str, str]]]:
        result: list[tuple[str, dict[str, str]]] = []
        for _, args in self.calls:
            if args[:3] == ["shell", "am", "instrument"]:
                extras: dict[str, str] = {}
                index = 0
                while index < len(args):
                    if args[index] == "-e" and index + 2 < len(args):
                        extras[args[index + 1]] = args[index + 2]
                        index += 3
                    else:
                        index += 1
                result.append((extras.get("class", ""), extras))
        return result

    def __call__(self, serial: str, args: list[str], timeout: float) -> tuple[int, str, str]:
        self.calls.append((serial, list(args)))
        if args[:3] == ["shell", "getprop", "ro.kernel.qemu"]:
            return 0, self.qemu, ""
        if args[:2] == ["shell", "getprop"]:
            props = {
                "ro.build.version.release": "16",
                "ro.build.version.sdk": "36",
                "ro.build.fingerprint": "google/sdk_gphone64_x86_64/emu64xa:16/BP2A/1:userdebug/test-keys",
                "ro.product.model": "sdk_gphone64_x86_64",
            }
            return 0, props.get(args[2], "") + "\n", ""
        if args[:4] == ["shell", "pm", "path", C.TARGET_PACKAGE]:
            if self.target_path is None:
                return 1, "", "not found"
            return 0, self.target_path + "\n", ""
        if args[:4] == ["shell", "pm", "path", C.TEST_PACKAGE]:
            if self.test_path is None:
                return 1, "", "not found"
            return 0, self.test_path + "\n", ""
        if args[:4] == ["shell", "dumpsys", "package", C.TARGET_PACKAGE]:
            if self.permission_dump_missing:
                return 0, "Package [io.github.djasdh.hermes_go] (abc):\n", ""
            lines = ["Package [io.github.djasdh.hermes_go] (abc):", "  runtime permissions:"]
            for perm, granted in self.permissions.items():
                lines.append(f"    {perm}: granted={'true' if granted else 'false'}, flags=[]")
            return 0, "\n".join(lines) + "\n", ""
        if len(args) >= 5 and args[:3] == ["shell", "pm", "grant"] and args[3] == C.TARGET_PACKAGE:
            if self.fail_pm:
                return 1, "", "Error: grant failed"
            self.permissions[args[4]] = True
            return 0, "", ""
        if len(args) >= 5 and args[:3] == ["shell", "pm", "revoke"] and args[3] == C.TARGET_PACKAGE:
            if self.fail_pm:
                return 1, "", "Error: revoke failed"
            self.permissions[args[4]] = False
            return 0, "", ""
        if args[:3] == ["shell", "am", "instrument"]:
            extras: dict[str, str] = {}
            index = 0
            while index < len(args):
                if args[index] == "-e" and index + 2 < len(args):
                    extras[args[index + 1]] = args[index + 2]
                    index += 3
                else:
                    index += 1
            return self.instrument(extras.get("class", ""), extras)
        if args == ["shell", "pidof", C.TARGET_PACKAGE]:
            if not self.pids:
                return 1, "", ""
            return 0, self.pids + "\n", ""
        if args[:3] == ["shell", "am", "kill"]:
            if self.kill_effective:
                self.pids = ""
            return 0, "", ""
        if args[:2] == ["shell", "run-as"]:
            if self.run_as_kill_effective:
                self.pids = ""
            return 0, "", ""
        if args[:3] == ["shell", "input", "keyevent"]:
            key = args[3] if len(args) > 3 else ""
            self.keys.append(key)
            if key in ("KEYCODE_SLEEP", "26"):
                self.screen_off = True
            elif key in ("KEYCODE_WAKEUP", "224"):
                self.screen_off = False
            elif key == "KEYCODE_HOME":
                if self.home_changes_foreground:
                    self.target_resumed = False
            return 0, "", ""
        if args[:2] == ["shell", "dumpsys"] and args[2] == "power":
            state = "Asleep" if self.screen_off else "Awake"
            return 0, f"mWakefulness={state}\nDisplay Power: state={'OFF' if self.screen_off else 'ON'}\n", ""
        if args[:2] == ["shell", "wm"] and args[2] == "dismiss-keyguard":
            self.screen_off = False
            return 0, "", ""
        if args[:3] == ["shell", "dumpsys", "activity"] and args[3] == "activities":
            pkg = C.TARGET_PACKAGE if self.target_resumed else "com.android.launcher3"
            return 0, f"  ResumedActivity: ActivityRecord{{abcd u0 {pkg}/.MainActivity t1}}\n", ""
        return 1, "", f"unexpected adb args: {args!r}"


def _run(fake: FakeAdb, cases: Any = "all", **kwargs: Any) -> dict[str, Any]:
    return R.run_acceptance(
        "emulator-5554",
        cases,
        runner=fake,
        sleep=lambda _: None,
        **kwargs,
    )


class ContractTest(unittest.TestCase):
    def test_contract_constants_match_prompt_and_probe(self) -> None:
        self.assertEqual(
            set(C.MANAGEMENT_METHODS),
            {
                "models.list", "models.info", "permissions.list",
                "index.status", "index.sync", "index.pause", "index.resume",
                "index.rebuild", "index.clear", "index.configure",
                "index.failures", "storage.stats",
            },
        )
        self.assertEqual(C.MODEL_IDS, ("embedding", "vision"))
        self.assertEqual(
            C.PERMISSION_IDS,
            ("images", "videos", "audio", "contacts", "calendar", "notifications", "listener"),
        )
        self.assertEqual(
            C.SOURCE_IDS,
            ("image", "video", "audio", "contact", "calendar", "notification", "annotation"),
        )
        self.assertEqual(C.ALL_CHAPTERS, tuple(f"CH{i}" for i in range(41, 53)))
        self.assertEqual(set(C.CHAPTER_METHODS), set(C.ALL_CHAPTERS))

        probe = (
            Path(__file__).resolve().parents[2]
            / "app/android/app/src/androidTest/kotlin/io/github/djasdh/hermes_go/offline"
            / "OfflineManagementDeviceTest.kt"
        )
        self.assertTrue(probe.is_file(), probe)
        source = probe.read_text(encoding="utf-8")
        self.assertIn(C.MANAGEMENT_CLASS, source)
        self.assertIn("getConstructor(Context::class.java)", source)
        self.assertIn("getMethod(\"call\", String::class.java, Map::class.java)", source)
        for method in C.CHAPTER_METHODS.values():
            self.assertIn(f"fun {method}(", source)
        for methods in C.MULTI_PHASE_METHODS.values():
            for method in methods:
                self.assertIn(f"fun {method}(", source)


class PreflightTest(unittest.TestCase):
    def test_real_device_serial_is_blocked_without_any_adb_call(self) -> None:
        fake = FakeAdb(qemu="1")
        report = R.run_acceptance("R58N12345", ["CH41"], runner=fake, sleep=lambda _: None)
        self.assertEqual(report["preflight"]["status"], "BLOCKED")
        self.assertIn("explicit emulator serial", report["preflight"]["reason"])
        self.assertEqual(report["results"]["CH41"]["status"], "BLOCKED")
        self.assertEqual(fake.calls, [])
        self.assertFalse(report["all_passed"])

    def test_qemu_prop_must_be_emulator(self) -> None:
        fake = FakeAdb(qemu="0\n")
        report = _run(fake, ["CH41"])
        self.assertEqual(report["preflight"]["status"], "BLOCKED")
        self.assertIn("not an emulator", report["preflight"]["reason"])
        self.assertEqual(report["results"]["CH41"]["status"], "BLOCKED")
        self.assertEqual(len(fake.calls), 1)
        self.assertEqual(fake.instrument_calls(), [])

    def test_missing_test_package_is_blocked(self) -> None:
        fake = FakeAdb(test_path=None)
        report = _run(fake, ["CH41"])
        self.assertEqual(report["preflight"]["status"], "BLOCKED")
        self.assertIn("test package not installed", report["preflight"]["reason"])
        self.assertEqual(fake.instrument_calls(), [])

    def test_adb_error_is_blocked_not_fake_pass(self) -> None:
        def broken(serial: str, args: list[str], timeout: float) -> tuple[int, str, str]:
            raise OSError("adb executable missing")
        report = R.run_acceptance("emulator-5554", ["CH41"], runner=broken, sleep=lambda _: None)
        self.assertEqual(report["preflight"]["status"], "BLOCKED")
        self.assertIn("adb executable missing", report["preflight"]["reason"])
        self.assertEqual(report["results"]["CH41"]["status"], "BLOCKED")


class InstrumentationTest(unittest.TestCase):
    def test_simple_chapters_use_exact_selector_and_token(self) -> None:
        fake = FakeAdb()
        report = _run(fake, ["CH41", "CH43", "CH47"])
        for chapter in ("CH41", "CH43", "CH47"):
            self.assertEqual(report["results"][chapter]["status"], "PASS", report["results"][chapter])
        calls = fake.instrument_calls()
        self.assertEqual(
            [selector.split("#", 1)[1] for selector, _ in calls],
            [C.CHAPTER_METHODS["CH41"], C.CHAPTER_METHODS["CH43"], C.CHAPTER_METHODS["CH47"]],
        )
        for selector, extras in calls:
            self.assertTrue(selector.startswith(C.TEST_CLASS + "#"))
            self.assertTrue(extras.get("offline_token"))
        for serial, args in fake.calls:
            self.assertEqual(serial, "emulator-5554")
            self.assertEqual(args[:1], ["shell"]) if args[0] == "shell" else None
            self.assertNotIn("devices", args)
        # CH47 需要 images 权限：运行器先授予，结束后恢复原状态。
        self.assertTrue(any(args[-1] == C.RUNTIME_PERMISSIONS["images"] and args[2] == "grant"
                            for _, args in fake.calls if len(args) > 4 and args[:3] == ["shell", "pm", "grant"]))
        self.assertTrue(any(args[:4] == ["shell", "pm", "revoke", C.TARGET_PACKAGE]
                            and args[-1] == C.RUNTIME_PERMISSIONS["images"] for _, args in fake.calls))
        self.assertFalse(fake.permissions[C.RUNTIME_PERMISSIONS["images"]])

    def test_instrumentation_failure_and_zero_tests_are_fail(self) -> None:
        def failing(selector: str, extras: dict[str, str]) -> tuple[int, str, str]:
            return 0, "Tests run: 1, Failures: 1, Errors: 0\nFAILURES!!!\nAssertionFailedError: boom\n", ""
        report = _run(FakeAdb(instrument=failing), ["CH41"])
        self.assertEqual(report["results"]["CH41"]["status"], "FAIL")
        self.assertIn("tests failed", report["results"]["CH41"]["reason"])

        def erroring(selector: str, extras: dict[str, str]) -> tuple[int, str, str]:
            return 0, "Tests run: 1,  Failures: 0,  Errors: 1\nFAILURES!!!\nAssertionFailedError: boom\n", ""
        report = _run(FakeAdb(instrument=erroring), ["CH41"])
        self.assertEqual(report["results"]["CH41"]["status"], "FAIL")
        self.assertIn("errors 1", report["results"]["CH41"]["reason"])

        def zero(selector: str, extras: dict[str, str]) -> tuple[int, str, str]:
            return 0, "OK (0 tests)\n", ""
        report = _run(FakeAdb(instrument=zero), ["CH41"])
        self.assertEqual(report["results"]["CH41"]["status"], "FAIL")
        self.assertIn("0 tests", report["results"]["CH41"]["reason"])

    def test_unknown_chapter_blocked_without_instrument(self) -> None:
        fake = FakeAdb()
        report = _run(fake, ["CH99"])
        self.assertEqual(report["results"]["CH99"]["status"], "BLOCKED")
        self.assertIn("unknown chapter", report["results"]["CH99"]["reason"])
        self.assertEqual(fake.instrument_calls(), [])


class BackgroundOrchestrationTest(unittest.TestCase):
    def test_home_uses_real_keyevent_and_two_phases_same_token(self) -> None:
        fake = FakeAdb()
        report = _run(fake, ["CH48"])
        self.assertEqual(report["results"]["CH48"]["status"], "PASS", report["results"]["CH48"])
        self.assertIn("KEYCODE_HOME", fake.keys)
        calls = fake.instrument_calls()
        self.assertEqual([s.split("#", 1)[1] for s, _ in calls], ["testCh48HomeStart", "testCh48HomeVerify"])
        self.assertEqual(calls[0][1]["offline_token"], calls[1][1]["offline_token"])
        self.assertEqual(calls[1][1]["offline_cleanup"], "1")
        self.assertTrue(any(args[:4] == ["shell", "dumpsys", "activity", "activities"] for _, args in fake.calls))

    def test_home_failure_if_target_activity_still_resumed(self) -> None:
        fake = FakeAdb(target_resumed=True, home_changes_foreground=False)
        report = _run(fake, ["CH48"])
        self.assertEqual(report["results"]["CH48"]["status"], "FAIL")
        self.assertIn("ResumedActivity", report["results"]["CH48"]["reason"])
        self.assertEqual(len(fake.instrument_calls()), 1)

    def test_lock_requires_real_screen_off_and_unlock(self) -> None:
        fake = FakeAdb(screen_off=False)
        report = _run(fake, ["CH49"])
        self.assertEqual(report["results"]["CH49"]["status"], "PASS", report["results"]["CH49"])
        self.assertIn("KEYCODE_SLEEP", fake.keys)
        self.assertIn("KEYCODE_WAKEUP", fake.keys)
        self.assertTrue(any(args[:3] == ["shell", "wm", "dismiss-keyguard"] for _, args in fake.calls))
        self.assertFalse(fake.screen_off)

    def test_lock_fails_when_screen_never_off(self) -> None:
        class NeverSleep(FakeAdb):
            def __call__(self, serial: str, args: list[str], timeout: float) -> tuple[int, str, str]:
                if args[:3] == ["shell", "input", "keyevent"] and args[3] == "KEYCODE_SLEEP":
                    self.keys.append(args[3])
                    return 0, "", ""
                return super().__call__(serial, args, timeout)
        fake = NeverSleep(screen_off=False)
        report = _run(fake, ["CH49"])
        self.assertEqual(report["results"]["CH49"]["status"], "FAIL")
        self.assertIn("屏幕关闭", report["results"]["CH49"]["reason"])
        self.assertEqual(len(fake.instrument_calls()), 1)

    def test_process_reclaim_uses_am_kill_and_requires_separate_process(self) -> None:
        fake = FakeAdb(pids="4321", kill_effective=True)
        report = _run(fake, ["CH50"])
        self.assertEqual(report["results"]["CH50"]["status"], "PASS", report["results"]["CH50"])
        self.assertTrue(any(args == ["shell", "am", "kill", C.TARGET_PACKAGE] for _, args in fake.calls))
        calls = fake.instrument_calls()
        self.assertEqual(
            [s.split("#", 1)[1] for s, _ in calls],
            ["testCh50ProcessStart", "testCh50ProcessVerify"],
        )
        self.assertEqual(calls[0][1]["offline_token"], calls[1][1]["offline_token"])

    def test_process_reclaim_fallback_and_failure(self) -> None:
        fake = FakeAdb(pids="555", kill_effective=False, run_as_kill_effective=True)
        report = _run(fake, ["CH50"])
        self.assertEqual(report["results"]["CH50"]["status"], "PASS", report["results"]["CH50"])
        self.assertTrue(any(args[:2] == ["shell", "run-as"] for _, args in fake.calls))

        fake = FakeAdb(pids="555", kill_effective=False, run_as_kill_effective=False)
        report = _run(fake, ["CH50"])
        self.assertEqual(report["results"]["CH50"]["status"], "FAIL")
        self.assertIn("无法回收目标进程", report["results"]["CH50"]["reason"])
        self.assertEqual(len(fake.instrument_calls()), 1)


class PermissionOrchestrationTest(unittest.TestCase):
    def test_ch51_grants_revokes_and_restores_original_states(self) -> None:
        fake = FakeAdb(permissions={
            C.RUNTIME_PERMISSIONS["images"]: True,
            C.RUNTIME_PERMISSIONS["contacts"]: False,
            C.RUNTIME_PERMISSIONS["videos"]: False,
            C.RUNTIME_PERMISSIONS["audio"]: False,
            C.RUNTIME_PERMISSIONS["calendar"]: False,
            C.RUNTIME_PERMISSIONS["notifications"]: False,
        })
        initial = dict(fake.permissions)
        report = _run(fake, ["CH51"])
        self.assertEqual(report["results"]["CH51"]["status"], "PASS", report["results"]["CH51"])
        calls = fake.instrument_calls()
        self.assertEqual(len(calls), 5)
        self.assertTrue(all(selector.endswith("#testCh51PermissionStep") for selector, _ in calls))
        self.assertEqual(
            [(extras["offline_permission"], extras["offline_expect"], extras["offline_step"]) for _, extras in calls],
            [
                ("images", "denied", "baseline"),
                ("images", "granted", "granted"),
                ("images", "denied", "revoked"),
                ("contacts", "denied", "baseline"),
                ("contacts", "granted", "granted"),
            ],
        )
        self.assertEqual(fake.permissions, initial)
        grants = [args for _, args in fake.calls if len(args) > 4 and args[:3] == ["shell", "pm", "grant"]]
        revokes = [args for _, args in fake.calls if len(args) > 4 and args[:3] == ["shell", "pm", "revoke"]]
        self.assertTrue(grants)
        self.assertTrue(revokes)

    def test_ch51_failure_still_restores_permissions(self) -> None:
        fail_once = {"count": 0}

        def instrument(selector: str, extras: dict[str, str]) -> tuple[int, str, str]:
            fail_once["count"] += 1
            if fail_once["count"] == 2:
                return 0, "Tests run: 1, Failures: 1\nFAILURES!!!\nAssertionFailedError: boom\n", ""
            return DEFAULT_OK

        initial = {
            C.RUNTIME_PERMISSIONS["images"]: True,
            C.RUNTIME_PERMISSIONS["contacts"]: True,
            C.RUNTIME_PERMISSIONS["videos"]: False,
            C.RUNTIME_PERMISSIONS["audio"]: False,
            C.RUNTIME_PERMISSIONS["calendar"]: False,
            C.RUNTIME_PERMISSIONS["notifications"]: False,
        }
        fake = FakeAdb(instrument=instrument, permissions=dict(initial))
        report = _run(fake, ["CH51"])
        self.assertEqual(report["results"]["CH51"]["status"], "FAIL")
        self.assertEqual(fake.permissions, initial)

    def test_wrapper_restores_media_permission_after_probe_failure(self) -> None:
        def failing(selector: str, extras: dict[str, str]) -> tuple[int, str, str]:
            return 0, "Tests run: 1, Failures: 1\nFAILURES!!!\nAssertionFailedError: RED missing class\n", ""
        fake = FakeAdb(instrument=failing)
        initial = dict(fake.permissions)
        report = _run(fake, ["CH47"])
        self.assertEqual(report["results"]["CH47"]["status"], "FAIL")
        self.assertEqual(fake.permissions, initial)
        self.assertTrue(any(args[:3] == ["shell", "pm", "grant"] for _, args in fake.calls))
        self.assertTrue(any(args[:3] == ["shell", "pm", "revoke"] for _, args in fake.calls))

    def test_wrapper_blocks_when_permission_state_unparseable(self) -> None:
        fake = FakeAdb(permission_dump_missing=True)
        report = _run(fake, ["CH47"])
        self.assertEqual(report["results"]["CH47"]["status"], "BLOCKED")
        self.assertIn("找不到", report["results"]["CH47"]["reason"])
        self.assertFalse(any(args[:3] == ["shell", "pm", "grant"] for _, args in fake.calls))
        self.assertEqual(fake.instrument_calls(), [])


class ReportTest(unittest.TestCase):
    def test_report_json_contains_real_commands_and_evidence(self) -> None:
        fake = FakeAdb()
        with tempfile.TemporaryDirectory(prefix="offline-acceptance-test-") as tmp:
            path = Path(tmp) / "report.json"
            report = _run(fake, ["CH41"], report_path=path)
            self.assertEqual(report["results"]["CH41"]["status"], "PASS")
            loaded = json.loads(path.read_text(encoding="utf-8"))
        self.assertEqual(loaded["schema"], "offline-acceptance/v1")
        self.assertTrue(loaded["all_passed"])
        self.assertEqual(loaded["contract"]["management_class"], C.MANAGEMENT_CLASS)
        self.assertTrue(loaded["commands"])
        for command in loaded["commands"]:
            self.assertEqual(command["serial"], "emulator-5554")
        evidence = loaded["results"]["CH41"]["evidence"]
        self.assertTrue(any(item["kind"] == "instrumentation" for item in evidence))
        inst = next(item for item in evidence if item["kind"] == "instrumentation")
        self.assertIn("OK (1 test)", inst["stdout"])
        self.assertEqual(inst["returncode"], 0)


class FakeAdbContractTest(unittest.TestCase):
    def test_all_chapters_can_pass_against_fake_emulator(self) -> None:
        fake = FakeAdb()
        report = _run(fake, "all")
        self.assertTrue(report["all_passed"], {k: v["status"] + ":" + v["reason"] for k, v in report["results"].items()})
        self.assertEqual(list(report["results"]), list(C.ALL_CHAPTERS))
        self.assertEqual(len(fake.instrument_calls()), 8 + 2 + 2 + 2 + 5)


if __name__ == "__main__":
    unittest.main()
