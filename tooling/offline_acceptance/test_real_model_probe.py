"""真实模型验收脚本的安全/解析白盒测试（不访问 adb、不触碰模拟器或真机）。"""

from __future__ import annotations

import unittest

try:
    from . import real_model_probe as R
except ImportError:  # 直接执行/发现时
    import real_model_probe as R  # type: ignore[no-redef]


class RealModelScriptGuardTest(unittest.TestCase):
    def test_only_emulator_5582_is_allowed(self) -> None:
        self.assertEqual(R.ALLOWED_SERIAL, "emulator-5582")
        with self.assertRaises(ValueError):
            R.Device("R58N12345")
        with self.assertRaises(ValueError):
            R.Device("emulator-5554")
        self.assertEqual(R.main(["--serial", "R58N12345"]), 2)

    def test_parse_sha256_and_instrumentation_reason(self) -> None:
        digest = "e7a8a2204b91e0f96e92960e84a09a89212e1633dcb7575a9bf3378b4df77f4c"
        self.assertEqual(R.parse_sha256_output(f"{digest}  /data/local/tmp/model\n"), digest)
        self.assertIsNone(R.parse_sha256_output("not a hash"))
        status, reason = R.evaluate_instrumentation(
            0,
            "Tests run: 1,  Failures: 0,  Errors: 1\nFAILURES!!!\nAssertionFailedError: boom\n",
            "",
        )
        self.assertEqual(status, "FAIL")
        self.assertIn("errors 1", reason)
        self.assertEqual(R.evaluate_instrumentation(0, "OK (1 test)\n", "")[0], "PASS")

    def test_parse_diagnostic_kv(self) -> None:
        parsed = R.parse_kv("status=ok\nbackend=CPU\nerror=a=b\n")
        self.assertEqual(parsed["status"], "ok")
        self.assertEqual(parsed["backend"], "CPU")
        self.assertEqual(parsed["error"], "a=b")


if __name__ == "__main__":
    unittest.main()
