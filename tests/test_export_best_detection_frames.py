import importlib.util
import unittest
from pathlib import Path


MODULE_PATH = Path(__file__).parents[1] / "tools" / "plate" / "export_best_detection_frames.py"
SPEC = importlib.util.spec_from_file_location("export_best_detection_frames", MODULE_PATH)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC.loader
SPEC.loader.exec_module(MODULE)


def row(seconds, number="", confidence=0.0, fields=0, area=100, x=0):
    reading = {"number": number, "confidence": confidence}
    for name in ("region", "class", "kana")[:fields]:
        reading[name] = "x"
    return {
        "video": "FILEM.MP4",
        "seconds": seconds,
        "plateIndex": 0,
        "box": [x, 0, area, 1],
        "score": 0.5,
        "reading": reading,
    }


class ExportBestDetectionFramesTests(unittest.TestCase):
    def test_selects_best_reading_in_time_position_cell(self):
        weak = row(1, "1234", 0.9, 0, 200)
        complete = row(2, "1234", 0.6, 3, 100)
        selected = MODULE.select_representatives([weak, complete], 1)
        self.assertEqual(len(selected), 1)
        self.assertEqual(selected[0]["seconds"], 2)

    def test_keeps_separate_time_and_position_cells(self):
        selected = MODULE.select_representatives(
            [row(1), row(7), row(17), row(1, x=700)], 1
        )
        self.assertEqual(len(selected), 3)

    def test_multiple_candidates_per_target(self):
        selected = MODULE.select_representatives(
            [row(1, "1234", 0.9), row(2, "5678", 0.8)], 2
        )
        self.assertEqual(len(selected), 2)


if __name__ == "__main__":
    unittest.main()
