import importlib.util
import json
import tempfile
import unittest
from pathlib import Path


MODULE_PATH = Path(__file__).parents[1] / "tools" / "plate" / "build_sequence_crop_manifest.py"
SPEC = importlib.util.spec_from_file_location("build_sequence_crop_manifest", MODULE_PATH)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(MODULE)


class BuildSequenceCropManifestTest(unittest.TestCase):
    def test_flattens_frames_and_preserves_anchor(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            frames = root / "frames" / "P001"
            frames.mkdir(parents=True)
            (frames / "00.jpg").write_bytes(b"image")
            samples = root / "samples.json"
            samples.write_text(
                json.dumps([{"id": "P001", "frames": [{"file": "00.jpg", "box": [1, 2, 30, 10]}]}]),
                encoding="utf-8",
            )
            out = root / "output" / "manifest.json"
            out.parent.mkdir()
            rows = MODULE.build_manifest(samples, root / "frames", out)
        self.assertEqual("P001-00", rows[0]["id"])
        self.assertEqual("P001", rows[0]["anchor"])
        self.assertEqual([1, 2, 30, 10], rows[0]["cropBox"])
        self.assertEqual(30, rows[0]["plateWidth"])


if __name__ == "__main__":
    unittest.main()
