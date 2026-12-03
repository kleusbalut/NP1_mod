#!/usr/bin/env python3
"""Scan backed-up drive videos for plate-field development candidates.

Frames are decoded directly to 1920x1080 NV12 by ffmpeg and streamed to the
host plate engine.  Only compact JSONL results are retained; source videos are
never copied.  Existing output is resumable at whole-video granularity.
"""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from eval_engine import EngineProcess, H, W  # noqa: E402


ROOT = Path(__file__).resolve().parents[2]
FRAME_BYTES = W * H * 3 // 2


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser()
    parser.add_argument("--videos", type=Path, required=True)
    parser.add_argument("--package", type=Path, required=True)
    parser.add_argument(
        "--engine",
        type=Path,
        default=ROOT / "artifacts/plate/plate-engine-host",
        help="Host engine executable (defaults to the current worktree build)",
    )
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--glob", default="FILEM_*.MP4")
    parser.add_argument("--fps", type=float, default=0.5)
    parser.add_argument("--limit", type=int, default=0, help="Maximum videos (0 = all)")
    parser.add_argument("--shard-index", type=int, default=0)
    parser.add_argument("--shard-count", type=int, default=1)
    return parser.parse_args()


def completed_videos(path: Path) -> set[str]:
    if not path.exists():
        return set()
    done = set()
    with path.open(encoding="utf-8") as source:
        for line in source:
            row = json.loads(line)
            if row.get("complete"):
                done.add(row["video"])
    return done


def ffmpeg_frames(video: Path, fps: float):
    command = [
        "ffmpeg",
        "-hide_banner",
        "-loglevel",
        "error",
        "-i",
        str(video),
        "-vf",
        f"fps={fps},scale={W}:{H}",
        "-pix_fmt",
        "nv12",
        "-f",
        "rawvideo",
        "pipe:1",
    ]
    process = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    assert process.stdout is not None
    try:
        while True:
            frame = process.stdout.read(FRAME_BYTES)
            if not frame:
                break
            if len(frame) != FRAME_BYTES:
                raise RuntimeError(f"short raw frame: {len(frame)} / {FRAME_BYTES}")
            yield frame
    finally:
        process.stdout.close()
        stderr = process.stderr.read().decode("utf-8", errors="replace") if process.stderr else ""
        return_code = process.wait()
        if return_code:
            raise RuntimeError(f"ffmpeg failed for {video.name}: {stderr.strip()}")


def main() -> None:
    args = parse_args()
    if args.fps <= 0:
        raise SystemExit("--fps must be positive")
    if args.shard_count < 1 or not 0 <= args.shard_index < args.shard_count:
        raise SystemExit("require 0 <= --shard-index < --shard-count")
    videos = sorted(args.videos.glob(args.glob))
    videos = videos[args.shard_index :: args.shard_count]
    if args.limit:
        videos = videos[: args.limit]
    done = completed_videos(args.out)
    videos = [video for video in videos if video.name not in done]
    args.out.parent.mkdir(parents=True, exist_ok=True)
    config = args.package / "plate-model.json"
    engine = EngineProcess(args.engine, args.package, config, host=True)
    started = time.time()
    frame_total = 0
    try:
        with args.out.open("a", encoding="utf-8") as output:
            for video_index, video in enumerate(videos, 1):
                count = 0
                error = ""
                try:
                    for frame_index, frame in enumerate(ffmpeg_frames(video, args.fps)):
                        reply = engine.run(frame)
                        count += 1
                        frame_total += 1
                        if reply.get("plates"):
                            output.write(
                                json.dumps(
                                    {
                                        "video": video.name,
                                        "sample": frame_index,
                                        "seconds": round(frame_index / args.fps, 3),
                                        "plates": reply["plates"],
                                        "ms": round(reply.get("ms", 0), 1),
                                    },
                                    ensure_ascii=False,
                                )
                                + "\n"
                            )
                except RuntimeError as exc:
                    error = str(exc)
                output.write(
                    json.dumps(
                        {
                            "video": video.name,
                            "complete": True,
                            "samples": count,
                            **({"error": error} if error else {}),
                        },
                        ensure_ascii=False,
                    )
                    + "\n"
                )
                output.flush()
                elapsed = time.time() - started
                print(
                    f"{video_index}/{len(videos)} videos, {frame_total} frames, "
                    f"{elapsed / max(1, frame_total) * 1000:.0f} ms/frame",
                    flush=True,
                )
    finally:
        engine.close()


if __name__ == "__main__":
    main()
