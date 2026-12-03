#!/usr/bin/env python3
"""Expand visually labelled video detections into nearby training crops."""

from __future__ import annotations

import argparse
import json
import subprocess
from pathlib import Path

import cv2


def even(value: int) -> int:
    return max(2, value // 2 * 2)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--labels", type=Path, required=True)
    parser.add_argument("--videos", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--seconds", type=float, default=1.0)
    parser.add_argument("--fps", type=float, default=4.0)
    parser.add_argument("--ffmpeg", default="ffmpeg")
    args = parser.parse_args()

    spec = json.loads(args.labels.read_text(encoding="utf-8"))
    root = args.labels.parent
    source = {
        row["id"]: row
        for row in json.loads((root / spec["source"]).read_text(encoding="utf-8"))
    }
    args.out.mkdir(parents=True, exist_ok=True)
    rows, selections, used = [], [], []
    for selection in spec["samples"]:
        if not selection.get("classification") and not selection.get("kana"):
            continue
        anchor = source[selection["id"]]
        signature = (
            anchor["video"],
            selection.get("classification", ""),
            selection.get("kana", ""),
        )
        if any(sig == signature and abs(anchor["seconds"] - second) < 2.5 for sig, second in used):
            continue
        used.append((signature, anchor["seconds"]))
        x, y, width, height = anchor["box"]
        crop_width = even(round(width * 2.0))
        crop_height = even(round(height * 2.0))
        left = max(0, round(x - width * .5))
        top = max(0, round(y - height * .5))
        prefix = f"{selection['id']}-{anchor['video'][:-4]}"
        pattern = args.out / f"{prefix}-%03d.jpg"
        command = [
            args.ffmpeg, "-hide_banner", "-loglevel", "error", "-y",
            "-ss", f"{max(0, anchor['seconds'] - args.seconds):.3f}",
            "-t", f"{2 * args.seconds:.3f}", "-i", str(args.videos / anchor["video"]),
            "-vf", f"fps={args.fps},crop={crop_width}:{crop_height}:{left}:{top}",
            "-q:v", "2", str(pattern),
        ]
        subprocess.run(command, check=True)
        for image_path in sorted(args.out.glob(f"{prefix}-*.jpg")):
            image = cv2.imread(str(image_path))
            if image is None:
                continue
            row_id = f"W{len(rows) + 1:04d}"
            rows.append(
                {
                    "id": row_id,
                    "file": image_path.name,
                    "cropBox": [x - left, y - top, width, height],
                    "anchor": selection["id"],
                    "video": anchor["video"],
                }
            )
            labelled = {"id": row_id}
            for field in ("classification", "kana"):
                if selection.get(field):
                    labelled[field] = selection[field]
            selections.append(labelled)
    (args.out / "manifest.json").write_text(
        json.dumps(rows, ensure_ascii=False, indent=1), encoding="utf-8"
    )
    (args.out / "labels.json").write_text(
        json.dumps({"source": "manifest.json", "samples": selections}, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    print(f"anchors={len(used)} crops={len(rows)}")


if __name__ == "__main__":
    main()
