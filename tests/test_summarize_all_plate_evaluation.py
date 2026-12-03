import importlib.util
import json
import tempfile
import unittest
from pathlib import Path


MODULE_PATH = Path(__file__).parents[1] / "tools" / "plate" / "summarize_all_plate_evaluation.py"
SPEC = importlib.util.spec_from_file_location("summarize_all_plate_evaluation", MODULE_PATH)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(MODULE)


class SummarizeAllPlateEvaluationTest(unittest.TestCase):
    def test_scan_separates_raw_and_best_serial_results(self):
        rows = [
            {"video": "a.mp4", "sample": 1, "plates": [{"box": [0, 0, 50, 20], "reading": {"number": "1234", "confidence": 0.8}}]},
            {"video": "a.mp4", "sample": 2, "plates": [{"box": [0, 0, 55, 20], "reading": {"number": "1234", "region": "相模", "class": "535", "kana": "せ", "confidence": 0.9}}]},
            {"video": "a.mp4", "complete": True, "samples": 2},
        ]
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "scan.jsonl"
            path.write_text("".join(json.dumps(row, ensure_ascii=False) + "\n" for row in rows), encoding="utf-8")
            result = MODULE.summarize_scan([path])
        self.assertEqual(2, result["rawDetections"]["denominator"])
        self.assertEqual(1, result["rawDetections"]["counts"]["complete"])
        self.assertEqual(2, result["acceptedAt060"]["denominator"])
        self.assertEqual(1, result["bestPerVideoSerial"]["denominator"])
        self.assertEqual(1, result["bestPerVideoSerial"]["counts"]["complete"])
        self.assertEqual(1, result["bestPerRepeatedVideoSerial"]["denominator"])

    def test_scan_excludes_low_confidence_from_recording_floor(self):
        rows = [
            {"video": "a.mp4", "sample": 1, "plates": [{"box": [0, 0, 50, 20], "reading": {"number": "1234", "region": "相模", "confidence": 0.59}}]},
            {"video": "a.mp4", "complete": True, "samples": 1},
        ]
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "scan.jsonl"
            path.write_text("".join(json.dumps(row, ensure_ascii=False) + "\n" for row in rows), encoding="utf-8")
            result = MODULE.summarize_scan([path])
        self.assertEqual(1, result["rawDetections"]["denominator"])
        self.assertEqual(0, result["acceptedAt060"]["denominator"])
        self.assertEqual(0, result["perVideoAcceptedAt060"]["counts"]["number"])

    def test_labelled_threshold_reports_abstention(self):
        scored = [
            {"id": "x", "candidateClass": {"value": "535", "confidence": 0.95}, "candidateKana": {"value": "せ", "confidence": 0.91}},
            {"id": "y", "candidateClass": {"value": "551", "confidence": 0.93}, "candidateKana": {"value": "せ", "confidence": 0.99}},
        ]
        labels = {"samples": [
            {"id": "x", "classification": "535", "kana": "せ"},
            {"id": "y", "classification": "550", "kana": "せ"},
        ]}
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            scored_path, labels_path = root / "scored.json", root / "labels.json"
            scored_path.write_text(json.dumps(scored, ensure_ascii=False), encoding="utf-8")
            labels_path.write_text(json.dumps(labels, ensure_ascii=False), encoding="utf-8")
            result = MODULE.summarize_labelled(scored_path, labels_path)
        self.assertEqual(1, result["class"]["thresholds"]["0.92"]["correct"])
        self.assertEqual(1, result["class"]["thresholds"]["0.92"]["wrong"])
        self.assertEqual(1, result["kana"]["thresholds"]["0.92"]["empty"])

    def test_unlabelled_field_scores_report_coverage_without_accuracy(self):
        rows = [
            {"id": "x-0", "anchor": "x", "candidateClass": {"confidence": 0.91}, "candidateKana": {"confidence": 0.93}},
            {"id": "x-1", "anchor": "x", "candidateClass": {"confidence": 0.95}, "candidateKana": {"confidence": 0.80}},
            {"id": "y-0", "anchor": "y", "candidateClass": {"confidence": 0.70}, "candidateKana": {"confidence": 0.99}},
        ]
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "scored.json"
            path.write_text(json.dumps(rows), encoding="utf-8")
            result = MODULE.summarize_unlabelled_field_scores(path)
        self.assertEqual(3, result["frames"])
        self.assertEqual(2, result["series"])
        self.assertEqual(1, result["class"]["seriesWithAcceptedFrame"]["0.92"])
        self.assertEqual(2, result["kana"]["seriesWithAcceptedFrame"]["0.92"])

    def test_sequence_replay_matches_the_labelled_plate(self):
        row = {
            "id": "P001",
            "frames": [{"box": [100, 100, 50, 20]}],
            "replies": [{"plates": [
                {"box": [0, 0, 20, 10], "reading": {"number": "9999", "confidence": 0.9}},
                {"box": [101, 100, 49, 20], "reading": {"number": "1234", "class": "535", "confidence": 0.8}},
            ]}],
        }
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "replay.jsonl"
            path.write_text(json.dumps(row) + "\n", encoding="utf-8")
            result = MODULE.summarize_sequence_replay(path)
        self.assertEqual(1, result["detectedFrames"])
        self.assertEqual(1, result["extraDetections"])
        self.assertEqual(1, result["bestAcceptedPerSeries"]["counts"]["class"])


if __name__ == "__main__":
    unittest.main()
