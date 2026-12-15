"""合成后端的内部资源回收回归测试。"""

from __future__ import annotations

import unittest

from hermes_mcp.synthetic import Synthetic


class ObservationCacheTests(unittest.TestCase):
    def test_superseded_observations_are_evicted(self) -> None:
        synthetic = Synthetic()
        synthetic._tool_screen({"mode": "image"})
        first = synthetic.current_obs["main"]
        self.assertIsNotNone(first)
        synthetic._tool_screen({"mode": "image"})
        second = synthetic.current_obs["main"]
        self.assertNotEqual(first, second)
        self.assertNotIn(first, synthetic.observations)
        self.assertIn(second, synthetic.observations)

    def test_repeated_screens_keep_cache_bounded(self) -> None:
        synthetic = Synthetic()
        for _ in range(60):
            synthetic._tool_screen({"mode": "image"})
        self.assertEqual(set(synthetic.observations), {synthetic.current_obs["main"]})

    def test_consumed_observations_do_not_accumulate(self) -> None:
        synthetic = Synthetic()
        for _ in range(30):
            data, _ = synthetic._tool_screen({"mode": "image"})
            synthetic._tool_tap_xy({"observation": data["observation"], "x": 1, "y": 1})
        self.assertLessEqual(len(synthetic.observations), 2)


if __name__ == "__main__":
    unittest.main()
