"""device.run_device 的运行器白盒测试；只使用注入的假 adb，不占用模拟器。"""

from __future__ import annotations

import subprocess
import unittest
from unittest import mock

try:
    from . import device
except ImportError:  # 直接执行脚本或 discover -s tooling/phone_chains 时
    import device  # type: ignore[no-redef]


TEST_CLASS = "io.github.djasdh.hermes_go.phone.PhoneObjectEndpointDeviceTest"
EXPECTED_SELECTORS = {
    "CH10": f"{TEST_CLASS}#testMediaRoundTrip",
    "CH11": f"{TEST_CLASS}#testMediaPaging",
    "CH15": f"{TEST_CLASS}#testBatch",
}


class FakeAdb:
    def __init__(self, *, qemu: str = "1", package: str | None = None,
                 prop_code: int = 0, instrument=None) -> None:
        self.qemu = qemu
        self.package = "package:/data/app/io.github.djasdh.hermes_go.test/base.apk" \
            if package is None else package
        self.prop_code = prop_code
        self.instrument = instrument or (lambda selector: (0, "OK (1 test)\nINSTRUMENTATION_CODE: -1\n", ""))
        self.calls: list[tuple[str, list[str]]] = []

    def __call__(self, serial: str, args: list[str]) -> tuple[int, str, str]:
        self.calls.append((serial, list(args)))
        if args[:3] == ["shell", "getprop", "ro.kernel.qemu"]:
            return self.prop_code, self.qemu, ""
        if args[:4] == ["shell", "pm", "path", device.TEST_PACKAGE]:
            return 0, self.package, ""
        if args[:3] == ["shell", "am", "instrument"]:
            selector = args[args.index("class") + 1]
            return self.instrument(selector)
        return 1, "", f"unexpected adb args: {args!r}"


class RunDeviceWhiteboxTest(unittest.TestCase):
    def test_supported_cases_pass_with_exact_selectors(self) -> None:
        fake = FakeAdb()
        result = device.run_device("emulator-5554", ["CH10", "CH11", "CH15"], runner=fake)
        self.assertEqual([result[case]["status"] for case in ("CH10", "CH11", "CH15")],
                         ["PASS", "PASS", "PASS"])
        for case_id in ("CH10", "CH11", "CH15"):
            self.assertIn("OK (1 test)", result[case_id]["actual"])

        self.assertEqual(len(fake.calls), 5)
        self.assertTrue(all(serial == "emulator-5554" for serial, _ in fake.calls))
        self.assertEqual(fake.calls[0][1], ["shell", "getprop", "ro.kernel.qemu"])
        self.assertEqual(fake.calls[1][1], ["shell", "pm", "path", device.TEST_PACKAGE])
        selectors = []
        for _, args in fake.calls[2:]:
            self.assertEqual(args[:4], ["shell", "am", "instrument", "-w"])
            self.assertEqual(args[4:6], ["-e", "class"])
            selectors.append(args[6])
            self.assertEqual(args[7], "io.github.djasdh.hermes_go.test/android.test.InstrumentationTestRunner")
        self.assertEqual(selectors, [EXPECTED_SELECTORS["CH10"], EXPECTED_SELECTORS["CH11"],
                                      EXPECTED_SELECTORS["CH15"]])

    def test_non_emulator_is_blocked_without_installing_test(self) -> None:
        fake = FakeAdb(qemu="0\n")
        result = device.run_device("R58N12345", ["CH10", "CH15"], runner=fake)
        self.assertEqual(result["CH10"]["status"], "BLOCKED")
        self.assertEqual(result["CH15"]["status"], "BLOCKED")
        self.assertIn("not an emulator", result["CH10"]["reason"])
        self.assertEqual(len(fake.calls), 1)

    def test_missing_test_package_is_explicitly_blocked(self) -> None:
        fake = FakeAdb(package="")
        result = device.run_device("emulator-5554", ["CH11"], runner=fake)
        self.assertEqual(result["CH11"]["status"], "BLOCKED")
        self.assertIn("not installed", result["CH11"]["reason"])
        self.assertEqual(len(fake.calls), 2)

    def test_zero_tests_is_rejected(self) -> None:
        fake = FakeAdb(instrument=lambda selector: (0, "OK (0 tests)\n", ""))
        result = device.run_device("emulator-5554", ["CH11"], runner=fake)
        self.assertEqual(result["CH11"]["status"], "FAIL")
        self.assertIn("0 tests", result["CH11"]["reason"])
        self.assertNotEqual(result["CH11"]["status"], "PASS")

    def test_failure_output_is_reported(self) -> None:
        output = (
            "There was 1 failure:\n"
            "1) testBatch(io.github.djasdh.hermes_go.phone.PhoneObjectEndpointDeviceTest)\n"
            "junit.framework.AssertionFailedError: expected 2\n"
            "FAILURES!!!\nTests run: 1,  Failures: 1\n"
        )
        fake = FakeAdb(instrument=lambda selector: (0, output, ""))
        result = device.run_device("emulator-5554", ["CH15"], runner=fake)
        self.assertEqual(result["CH15"]["status"], "FAIL")
        self.assertIn("tests failed", result["CH15"]["reason"])
        self.assertIn("AssertionFailedError", result["CH15"]["actual"])

    def test_cases_without_device_evidence_are_blocked_without_adb(self) -> None:
        fake = FakeAdb()
        result = device.run_device("emulator-5554", ["CH01", "CH06", "CH12"], runner=fake)
        self.assertEqual(set(result), {"CH01", "CH06", "CH12"})
        for case_id in result:
            self.assertEqual(result[case_id]["status"], "BLOCKED")
            self.assertIn("end-to-end", result[case_id]["reason"])
        self.assertEqual(fake.calls, [])

    def test_mixed_cases_only_run_supported_and_keep_order(self) -> None:
        fake = FakeAdb()
        result = device.run_device("emulator-5554", ["CH01", "CH15", "CH99"], runner=fake)
        self.assertEqual(list(result), ["CH01", "CH15", "CH99"])
        self.assertEqual(result["CH01"]["status"], "BLOCKED")
        self.assertEqual(result["CH99"]["status"], "BLOCKED")
        self.assertEqual(result["CH15"]["status"], "PASS")
        self.assertEqual(len(fake.calls), 3)

    def test_adb_command_failure_is_blocked(self) -> None:
        fake = FakeAdb(prop_code=1, qemu="")
        result = device.run_device("emulator-5554", ["CH10"], runner=fake)
        self.assertEqual(result["CH10"]["status"], "BLOCKED")
        self.assertIn("device unavailable", result["CH10"]["reason"])

    def test_string_ids_and_empty_ids(self) -> None:
        self.assertEqual(device.run_device("emulator-5554", [], runner=FakeAdb()), {})
        fake = FakeAdb()
        result = device.run_device("emulator-5554", "CH10, CH99", runner=fake)
        self.assertEqual(result["CH10"]["status"], "PASS")
        self.assertEqual(result["CH99"]["status"], "BLOCKED")

    def test_default_runner_always_uses_adb_dash_s_serial(self) -> None:
        commands: list[list[str]] = []
        kwargs_seen: list[dict[str, object]] = []

        def fake_run(argv, **kwargs):
            commands.append(list(argv))
            kwargs_seen.append(dict(kwargs))
            if "getprop" in argv:
                return subprocess.CompletedProcess(argv, 0, "1\n", "")
            if "pm" in argv:
                return subprocess.CompletedProcess(argv, 0, "package:/data/app/test.apk\n", "")
            if "am" in argv:
                return subprocess.CompletedProcess(argv, 0, "OK (1 test)\n", "")
            return subprocess.CompletedProcess(argv, 1, "", "unexpected")

        with mock.patch.object(device.subprocess, "run", side_effect=fake_run):
            result = device.run_device("emulator-5554", ["CH10"])
        self.assertEqual(result["CH10"]["status"], "PASS")
        self.assertEqual(len(commands), 3)
        for command in commands:
            self.assertEqual(command[:3], ["adb", "-s", "emulator-5554"])
        for kwargs in kwargs_seen:
            self.assertNotEqual(kwargs.get("shell"), True)


if __name__ == "__main__":
    unittest.main()
