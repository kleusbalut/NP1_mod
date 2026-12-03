#!/usr/bin/env python3
"""Flatten sequence samples with known plate boxes for field-reader scoring."""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path


def build_manifest(samples_path: Path, frames_root: Path, out_path: Path) -> list[dict]:
    samples = json.loads(samples_path.read_text(encoding="utf-8"))
    rows = []
    for sample in samples:
        for index, frame in enumerate(sample.get("frames", [])):
            image_path = frames_root / sample["id"] / frame["file"]
            if not image_path.is_file():
                raise FileNotFoundError(image_path)
            rows.append(
                {
                    "id": f"{sample['id']}-{index:02d}",
                    "anchor": sample["id"],
                    "file": Path(os.path.relpath(image_path, out_path.parent)).as_posix(),
                    "cropBox": frame["box"],
                    "plateWidth": frame["box"][2],
                }
            )
    return rows


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--samples", type=Path, required=True)
    parser.add_argument("--frames-root", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    args.out.parent.mkdir(parents=True, exist_ok=True)
    rows = build_manifest(args.samples, args.frames_root, args.out)
    args.out.write_text(json.dumps(rows, ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"rows={len(rows)} samples={len(set(row['anchor'] for row in rows))}")


if __name__ == "__main__":
    main()
