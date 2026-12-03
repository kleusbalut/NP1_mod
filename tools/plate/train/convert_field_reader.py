"""Convert a fine-tuned auxiliary field reader and verify numerical parity.

Run this with the project's TensorFlow conversion environment.  The output is
float32 because the Android and native engines already ship the auxiliary
readers in that format.
"""
from __future__ import annotations

import argparse
import json
import os
import runpy
import shutil
from pathlib import Path

import numpy as np


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--candidate", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--samples", type=int, default=120)
    parser.add_argument("--heads", type=int, default=3)
    parser.add_argument("--classes", type=int, default=21)
    parser.add_argument("--stem", default="classification-reader")
    args = parser.parse_args()

    os.environ.setdefault("TF_NUM_INTEROP_THREADS", "2")
    os.environ.setdefault("TF_NUM_INTRAOP_THREADS", "2")
    os.environ.setdefault("OMP_NUM_THREADS", "2")
    tool = runpy.run_path(str(Path(__file__).with_name("convert_tflite.py")))
    onnx = args.candidate / f"{args.stem}.onnx"
    calibration = args.candidate / "calibration.npy"
    converted = tool["onnx2tf"](
        onnx, calibration, args.candidate / "converted", 1, "float32"
    )
    batch = np.load(calibration, mmap_mode="r")[: args.samples]
    expected = tool["run_onnx"](onnx, batch)
    actual = tool["run_tflite"](converted, batch)
    expected_heads = expected.reshape(-1, args.heads, args.classes).argmax(-1)
    actual_heads = actual.reshape(-1, args.heads, args.classes).argmax(-1)
    report = {
        "samples": len(batch),
        "maxAbsoluteError": float(np.abs(expected - actual).max()),
        "headAgreement": float((expected_heads == actual_heads).mean()),
        "plateAgreement": float((expected_heads == actual_heads).all(1).mean()),
    }
    if report["maxAbsoluteError"] > 1e-3 or report["plateAgreement"] < 1.0:
        raise SystemExit(f"field reader conversion drift: {json.dumps(report)}")
    args.out.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(converted, args.out)
    args.out.with_suffix(".conversion.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
