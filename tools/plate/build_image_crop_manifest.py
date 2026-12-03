#!/usr/bin/env python3
"""Build a field-reader manifest from images that are already plate crops."""

from __future__ import annotations

import argparse
import json
import os
import re
from pathlib import Path

import cv2


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--include", action="append", required=True, help="Regex matched against relative POSIX path")
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    patterns = [re.compile(pattern) for pattern in args.include]
    rows = []
    for path in sorted(args.root.rglob("*")):
        if not path.is_file() or path.suffix.lower() not in {".jpg", ".jpeg", ".png", ".webp"}:
            continue
        relative = path.relative_to(args.root).as_posix()
        if not any(pattern.search(relative) for pattern in patterns):
            continue
        image = cv2.imread(str(path))
        if image is None:
            raise RuntimeError(f"cannot read {path}")
        height, width = image.shape[:2]
        sample = path.stem.split("-")[0]
        rows.append(
            {
                "id": f"I{len(rows) + 1:04d}",
                "anchor": sample,
                "source": relative,
                "file": Path(os.path.relpath(path, args.out.parent)).as_posix(),
                "cropBox": [0, 0, width, height],
                "plateWidth": width,
            }
        )
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(rows, ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"rows={len(rows)} series={len(set(row['anchor'] for row in rows))}")


if __name__ == "__main__":
    main()
