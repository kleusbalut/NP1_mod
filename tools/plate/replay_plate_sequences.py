#!/usr/bin/env python3
"""Replay stored full-frame plate sequences through the current host engine."""

from __future__ import annotations

import argparse
import json
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import cv2

sys.path.insert(0, str(Path(__file__).resolve().parent))
from eval_engine import EngineProcess, H, W, rgb_to_nv12  # noqa: E402


ROOT = Path(__file__).resolve().parents[2]


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser()
    parser.add_argument("--samples", type=Path, required=True)
    parser.add_argument("--frames-root", type=Path, required=True)
    parser.add_argument("--package", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--workers", type=int, default=3)
    return parser.parse_args()


def replay(sample: dict, frames_root: Path, package: Path) -> dict:
    engine = EngineProcess(
        ROOT / "artifacts/plate/plate-engine-host",
        package,
        package / "plate-model.json",
        host=True,
    )
    replies = []
    try:
        for frame in sample.get("frames", []):
            path = frames_root / sample["id"] / frame["file"]
            image = cv2.imread(str(path))
            if image is None:
                raise FileNotFoundError(path)
            if image.shape[:2] != (H, W):
                image = cv2.resize(image, (W, H), interpolation=cv2.INTER_AREA)
            rgb = cv2.cvtColor(image, cv2.COLOR_BGR2RGB)
            replies.append(engine.run(rgb_to_nv12(rgb)))
    finally:
        engine.close()
    return {"id": sample["id"], "frames": sample.get("frames", []), "replies": replies}


def main() -> None:
    args = parse_args()
    if args.workers < 1:
        raise SystemExit("--workers must be positive")
    samples = json.loads(args.samples.read_text(encoding="utf-8"))
    args.out.parent.mkdir(parents=True, exist_ok=True)
    with ThreadPoolExecutor(max_workers=args.workers) as executor:
        futures = [executor.submit(replay, sample, args.frames_root, args.package) for sample in samples]
        with args.out.open("w", encoding="utf-8") as output:
            for index, future in enumerate(futures, 1):
                output.write(json.dumps(future.result(), ensure_ascii=False) + "\n")
                output.flush()
                print(f"{index}/{len(futures)} sequences", flush=True)


if __name__ == "__main__":
    main()
