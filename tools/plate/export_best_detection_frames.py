#!/usr/bin/env python3
"""Export one reusable full-frame image for each detected plate candidate.

The scanner JSONL already contains the source video and sample timestamp.  This
tool therefore performs no inference: it selects a representative detection
and asks ffmpeg for the corresponding original-resolution frame.  Outputs are
privacy-sensitive evaluation material and belong under the ignored resources
tree, not in Git.
"""

from __future__ import annotations

import argparse
import json
import subprocess
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from typing import Any, Iterable


FIELDS = ("number", "region", "class", "kana")


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scan", type=Path, nargs="+", required=True)
    parser.add_argument("--videos", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--max-per-target", type=int, default=1)
    parser.add_argument("--workers", type=int, default=4)
    parser.add_argument("--ffmpeg", default="ffmpeg")
    return parser.parse_args()


def load_detections(paths: Iterable[Path]) -> list[dict[str, Any]]:
    detections: list[dict[str, Any]] = []
    for path in paths:
        with path.open(encoding="utf-8") as source:
            for line in source:
                row = json.loads(line)
                if row.get("complete"):
                    continue
                for index, plate in enumerate(row.get("plates", [])):
                    detections.append(
                        {
                            "video": row["video"],
                            "sample": row.get("sample"),
                            "seconds": float(row["seconds"]),
                            "plateIndex": index,
                            "box": plate.get("box", []),
                            "score": float(plate.get("score", 0) or 0),
                            "reading": plate.get("reading") or {},
                        }
                    )
    return detections


def target_key(row: dict[str, Any]) -> tuple[Any, ...]:
    # OCR strings are too unstable to identify a physical plate reliably.
    # A broad time/position cell cheaply suppresses consecutive duplicates
    # while retaining readable and unread detections for later labelling.
    box = row.get("box") or [0, 0, 0, 0]
    center_x = float(box[0]) + float(box[2]) / 2 if len(box) >= 4 else 0
    return (
        row["video"],
        int(row["seconds"] // 16),
        int(center_x // 640),
    )


def quality(row: dict[str, Any]) -> tuple[float, ...]:
    reading = row["reading"]
    box = row.get("box") or [0, 0, 0, 0]
    area = float(box[2]) * float(box[3]) if len(box) >= 4 else 0
    return (
        sum(bool(reading.get(field)) for field in FIELDS),
        float(reading.get("confidence", 0) or 0),
        area,
        row["score"],
    )


def select_representatives(
    rows: Iterable[dict[str, Any]], max_per_target: int
) -> list[dict[str, Any]]:
    if max_per_target < 1:
        raise ValueError("max_per_target must be positive")
    groups: dict[tuple[Any, ...], list[dict[str, Any]]] = defaultdict(list)
    for row in rows:
        groups[target_key(row)].append(row)
    selected: list[dict[str, Any]] = []
    for key, candidates in groups.items():
        for row in sorted(candidates, key=quality, reverse=True)[:max_per_target]:
            selected.append({**row, "targetKey": list(key)})
    return sorted(selected, key=lambda row: (row["video"], row["seconds"], row["plateIndex"]))


def export_frame(
    video: str,
    sample: int,
    seconds: float,
    videos: Path,
    images: Path,
    ffmpeg: str,
) -> tuple[str, str]:
    stem = Path(video).stem
    image_name = f"{stem}-s{sample:05d}.jpg"
    image_path = images / image_name
    command = [
        ffmpeg,
        "-hide_banner",
        "-loglevel",
        "error",
        "-y",
        "-ss",
        f"{max(0, seconds):.3f}",
        "-i",
        str(videos / video),
        "-frames:v",
        "1",
        "-q:v",
        "2",
        str(image_path),
    ]
    result = subprocess.run(command, capture_output=True, text=True)
    if result.returncode or not image_path.exists() or not image_path.stat().st_size:
        return "", result.stderr.strip() or f"ffmpeg exit {result.returncode}"
    return f"images/{image_name}", ""


def main() -> None:
    args = parse_args()
    detections = load_detections(args.scan)
    selected = select_representatives(detections, args.max_per_target)
    images = args.out / "images"
    images.mkdir(parents=True, exist_ok=True)
    frames: dict[tuple[str, int], float] = {}
    for row in selected:
        sample = int(row["sample"] if row.get("sample") is not None else round(row["seconds"] * 0.5))
        frames[(row["video"], sample)] = row["seconds"]
    jobs = [
        (video, sample, seconds, args.videos, images, args.ffmpeg)
        for (video, sample), seconds in frames.items()
    ]
    with ThreadPoolExecutor(max_workers=max(1, args.workers)) as executor:
        exported_frames = dict(
            zip(frames, executor.map(lambda values: export_frame(*values), jobs))
        )
    rows = []
    for index, row in enumerate(selected, 1):
        sample = int(row["sample"] if row.get("sample") is not None else round(row["seconds"] * 0.5))
        image, error = exported_frames[(row["video"], sample)]
        rows.append({**row, "id": f"D{index:05d}", "image": image, "error": error})
    unique_images = {row["image"] for row in rows if row["image"]}
    manifest = {
        "sourceScans": [str(path) for path in args.scan],
        "videoRoot": str(args.videos),
        "selection": {
            "strategy": "best quality per 16-second/640px time-position cell",
            "maxPerTarget": args.max_per_target,
        },
        "detections": len(detections),
        "targets": len(selected),
        "images": len(unique_images),
        "exportedTargets": sum(bool(row["image"]) for row in rows),
        "failedTargets": sum(bool(row["error"]) for row in rows),
        "samples": rows,
    }
    args.out.mkdir(parents=True, exist_ok=True)
    (args.out / "manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    print(
        f"detections={manifest['detections']} targets={manifest['targets']} "
        f"images={manifest['images']} exportedTargets={manifest['exportedTargets']} "
        f"failedTargets={manifest['failedTargets']}"
    )


if __name__ == "__main__":
    main()
