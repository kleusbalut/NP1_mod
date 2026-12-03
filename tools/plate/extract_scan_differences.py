#!/usr/bin/env python3
"""Extract representative crops whose auxiliary fields changed between scans."""

from __future__ import annotations

import argparse
import json
from collections import defaultdict
from pathlib import Path

import cv2


DETAIL_FIELDS = ("region", "class", "kana")


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser()
    parser.add_argument("--old", type=Path, nargs="+", required=True)
    parser.add_argument("--new", type=Path, nargs="+", required=True)
    parser.add_argument("--videos", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--per-category", type=int, default=20)
    return parser.parse_args()


def load_rows(paths: list[Path]) -> dict[tuple[str, int], dict]:
    result = {}
    for path in paths:
        with path.open(encoding="utf-8") as source:
            for line in source:
                row = json.loads(line)
                if not row.get("complete"):
                    result[(row["video"], int(row["sample"]))] = row
    return result


def iou(left: list[int], right: list[int]) -> float:
    lx, ly, lw, lh = left
    rx, ry, rw, rh = right
    intersection = max(0, min(lx + lw, rx + rw) - max(lx, rx)) * max(
        0, min(ly + lh, ry + rh) - max(ly, ry)
    )
    union = lw * lh + rw * rh - intersection
    return intersection / union if union else 0


def match_plates(old: list[dict], new: list[dict]):
    unused = set(range(len(new)))
    for left in old:
        candidates = [(iou(left.get("box", [0, 0, 0, 0]), new[index].get("box", [0, 0, 0, 0])), index) for index in unused]
        overlap, index = max(candidates, default=(0, -1))
        if overlap >= 0.7:
            unused.remove(index)
            yield left, new[index]


def changes(old_rows: dict, new_rows: dict) -> list[dict]:
    result = []
    for key in old_rows.keys() & new_rows.keys():
        old_row, new_row = old_rows[key], new_rows[key]
        for old_plate, new_plate in match_plates(old_row.get("plates", []), new_row.get("plates", [])):
            old_reading = old_plate.get("reading") or {}
            new_reading = new_plate.get("reading") or {}
            if min(float(old_reading.get("confidence", 0) or 0), float(new_reading.get("confidence", 0) or 0)) < 0.6:
                continue
            if old_reading.get("number") != new_reading.get("number") or not old_reading.get("number"):
                continue
            old_fields = tuple(str(old_reading.get(field, "")) for field in DETAIL_FIELDS)
            new_fields = tuple(str(new_reading.get(field, "")) for field in DETAIL_FIELDS)
            if old_fields == new_fields:
                continue
            old_count = sum(bool(value) for value in old_fields)
            new_count = sum(bool(value) for value in new_fields)
            if new_count > old_count:
                category = "gain"
            elif new_count < old_count:
                category = "loss"
            else:
                category = "changed"
            box = new_plate["box"]
            result.append(
                {
                    "video": key[0],
                    "sample": key[1],
                    "seconds": new_row["seconds"],
                    "box": box,
                    "category": category,
                    "old": {field: old_reading.get(field, "") for field in ("number", *DETAIL_FIELDS)},
                    "new": {field: new_reading.get(field, "") for field in ("number", *DETAIL_FIELDS)},
                    "rank": box[2] * min(float(old_reading["confidence"]), float(new_reading["confidence"])),
                }
            )
    return result


def extract(rows: list[dict], videos: Path, out: Path) -> list[dict]:
    out.mkdir(parents=True, exist_ok=True)
    result = []
    by_video: dict[str, list[dict]] = defaultdict(list)
    for row in rows:
        by_video[row["video"]].append(row)
    sequence = 0
    for video_name, group in by_video.items():
        capture = cv2.VideoCapture(str(videos / video_name))
        if not capture.isOpened():
            raise RuntimeError(f"cannot open {video_name}")
        try:
            for row in group:
                capture.set(cv2.CAP_PROP_POS_MSEC, float(row["seconds"]) * 1000)
                ok, image = capture.read()
                if not ok:
                    raise RuntimeError(f"cannot read {video_name} at {row['seconds']}")
                x, y, width, height = row["box"]
                pad_x, pad_y = width, height
                left, top = max(0, x - pad_x), max(0, y - pad_y)
                right, bottom = min(image.shape[1], x + width + pad_x), min(image.shape[0], y + height + pad_y)
                crop = image[top:bottom, left:right]
                scale = max(1, min(6, round(720 / max(1, crop.shape[1]))))
                crop = cv2.resize(crop, None, fx=scale, fy=scale, interpolation=cv2.INTER_CUBIC)
                sequence += 1
                file_name = f"C{sequence:03d}-{row['category']}.jpg"
                if not cv2.imwrite(str(out / file_name), crop, [cv2.IMWRITE_JPEG_QUALITY, 96]):
                    raise RuntimeError(f"cannot write {file_name}")
                saved = {key: value for key, value in row.items() if key != "rank"}
                saved["file"] = file_name
                result.append(saved)
        finally:
            capture.release()
    return result


def main() -> None:
    args = parse_args()
    rows = changes(load_rows(args.old), load_rows(args.new))
    chosen = []
    for category in ("gain", "loss", "changed"):
        category_rows = sorted(
            (row for row in rows if row["category"] == category),
            key=lambda row: row["rank"],
            reverse=True,
        )
        chosen.extend(category_rows[: args.per_category])
    extracted = extract(chosen, args.videos, args.out)
    manifest = {
        "totalChanged": len(rows),
        "available": {category: sum(row["category"] == category for row in rows) for category in ("gain", "loss", "changed")},
        "samples": extracted,
    }
    (args.out / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({"totalChanged": len(rows), "selected": len(extracted), "available": manifest["available"]}, ensure_ascii=False))


if __name__ == "__main__":
    main()
