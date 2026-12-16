import sys
import unittest
from pathlib import Path

TOOLING = Path(__file__).resolve().parent
if str(TOOLING) not in sys.path:
    sys.path.insert(0, str(TOOLING))

import gen_hermes_contract as gen  # noqa: E402


class GeneratedContractTest(unittest.TestCase):
    def test_generated_dart_is_current(self):
        spec_bytes = gen.DEFAULT_SPEC.read_bytes()
        import json

        spec = json.loads(spec_bytes.decode("utf-8"))
        expected = gen.render(spec, spec_bytes)
        actual = gen.DEFAULT_OUT.read_text(encoding="utf-8")
        self.assertEqual(actual, expected, "run python tooling/gen_hermes_contract.py")

    def test_spec_has_expected_sections(self):
        import json

        spec = json.loads(gen.DEFAULT_SPEC.read_text(encoding="utf-8"))
        self.assertGreaterEqual(len(spec["methods"]), 271)
        self.assertGreaterEqual(len(spec["x-canonical-methods"]), 62)
        self.assertGreaterEqual(len(spec["x-server-requests"]), 21)
        self.assertGreaterEqual(len(spec["x-notifications"]), 81)
        names = {entry["name"] for entry in spec["x-canonical-methods"]}
        for required in ("runtime.describe", "session.export", "session.mutate", "prompt.submit"):
            self.assertIn(required, names)


if __name__ == "__main__":
    unittest.main()
