#!/usr/bin/env python3
"""Extract compact, reviewable plate crops from video scan JSONL files.

The scanner works at a fixed 1920x1080 size, so its boxes are mapped back to
the decoded source frame before cropping.  Selection keeps every sufficiently
large detection with an optional-field read plus the widest few detections per
video.  This retains likely field examples without materializing full frames.
"""

from __future__ import annotations

import argparse
import glob
import json
from collections import defaultdict
from pathlib import Path

import cv2


SCAN_WIDTH, SCAN_HEIGHT = 1920, 1080


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser()
    parser.add_argument("--scans", nargs="+", required=True, help="JSONL paths or globs")
    parser.add_argument("--videos", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--min-width", type=int, default=55)
    parser.add_argument("--widest-per-video", type=int, default=3)
    parser.add_argument("--per-reading", type=int, default=3)
    return parser.parse_args()


def load_rows(patterns: list[str]) -> list[dict]:
    rows = []
    seen = set()
    for pattern in patterns:
        for filename in sorted(glob.glob(pattern)):
            with open(filename, encoding="utf-8") as source:
                for line in source:
                    row = json.loads(line)
                    for index, plate in enumerate(row.get("plates", [])):
                        key = (row["video"], row["seconds"], index, tuple(plate["box"]))
                        if key in seen:
                            continue
                        seen.add(key)
                        rows.append(
                            {
                                "video": row["video"],
                                "seconds": row["seconds"],
                                "plateIndex": index,
                                **plate,
                            }
                        )
    return rows


def select(rows: list[dict], min_width: int, widest: int, per_reading: int) -> list[dict]:
    by_video: dict[str, list[dict]] = defaultdict(list)
    for row in rows:
        if row["box"][2] >= min_width:
            by_video[row["video"]].append(row)
    chosen = {}
    for video, candidates in by_video.items():
        candidates.sort(
            key=lambda row: (
                row["box"][2],
                row.get("reading", {}).get("confidence", 0),
            ),
            reverse=True,
        )
        for row in candidates[:widest]:
            chosen[(video, row["seconds"], row["plateIndex"])] = row
        grouped: dict[tuple, list[dict]] = defaultdict(list)
        for row in candidates:
            reading = row.get("reading", {})
            if reading.get("region") or reading.get("class") or reading.get("kana"):
                number = reading.get("number")
                # A readable main number identifies one encounter within a
                # three-minute clip.  Without it, retain independent ten-second
                # windows so similarly guessed fields on different cars do not
                # collapse into one example.
                signature = (
                    ("number", number)
                    if number
                    else (
                        "fields",
                        int(row["seconds"] // 10),
                        reading.get("region", ""),
                        reading.get("class", ""),
                        reading.get("kana", ""),
                    )
                )
                grouped[signature].append(row)
        for group in grouped.values():
            group.sort(
                key=lambda row: (
                    row["box"][2],
                    row.get("reading", {}).get("confidence", 0),
                ),
                reverse=True,
            )
            for row in group[:per_reading]:
                chosen[(video, row["seconds"], row["plateIndex"])] = row
    return sorted(chosen.values(), key=lambda row: (row["video"], row["seconds"], row["plateIndex"]))


def crop_frame(frame, box: list[int]):
    height, width = frame.shape[:2]
    x, y, w, h = box
    sx, sy = width / SCAN_WIDTH, height / SCAN_HEIGHT
    x, y, w, h = x * sx, y * sy, w * sx, h * sy
    left = max(0, round(x - 0.16 * w))
    top = max(0, round(y - 0.22 * h))
    right = min(width, round(x + 1.16 * w))
    bottom = min(height, round(y + 1.18 * h))
    crop_box = [
        round(x - left),
        round(y - top),
        round(w),
        round(h),
    ]
    return frame[top:bottom, left:right], crop_box


def main() -> None:
    args = parse_args()
    rows = select(
        load_rows(args.scans), args.min_width, args.widest_per_video, args.per_reading
    )
    args.out.mkdir(parents=True, exist_ok=True)
    manifest = []
    current_video = None
    capture = None
    try:
        for serial, row in enumerate(rows, 1):
            if row["video"] != current_video:
                if capture is not None:
                    capture.release()
                current_video = row["video"]
                capture = cv2.VideoCapture(str(args.videos / current_video))
                if not capture.isOpened():
                    print(f"skip unreadable video: {current_video}")
                    capture = None
                    continue
            assert capture is not None
            capture.set(cv2.CAP_PROP_POS_MSEC, row["seconds"] * 1000)
            ok, frame = capture.read()
            if not ok:
                print(f"skip unreadable frame: {current_video} @{row['seconds']}")
                continue
            crop, crop_box = crop_frame(frame, row["box"])
            if crop.size == 0:
                continue
            filename = f"V{serial:05d}-{Path(current_video).stem}-t{row['seconds']:07.2f}.jpg"
            cv2.imwrite(str(args.out / filename), crop, [cv2.IMWRITE_JPEG_QUALITY, 95])
            manifest.append(
                {"id": f"V{serial:05d}", "file": filename, "cropBox": crop_box, **row}
            )
    finally:
        if capture is not None:
            capture.release()
    (args.out / "manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=1), encoding="utf-8"
    )
    print(f"selected={len(rows)} extracted={len(manifest)}")


if __name__ == "__main__":
    main()
