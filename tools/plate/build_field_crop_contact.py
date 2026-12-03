#!/usr/bin/env python3
"""Build high-resolution contact sheets for plate field review.

The input is a development sequence directory produced by the field replay
selection tools.  This utility never infers labels: it only magnifies the
best available views so a reviewer can label small upper-row and kana glyphs
without opening hundreds of full-resolution frames individually.
"""

from __future__ import annotations

import argparse
import json
import math
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser()
    parser.add_argument("sequences", type=Path, help="Directory containing Dxxx folders")
    parser.add_argument("output", type=Path, help="Output directory for page PNGs")
    parser.add_argument("--rows", type=int, default=8, help="Rows per page")
    parser.add_argument("--views", type=int, default=3, help="Candidate views per sequence")
    parser.add_argument("--scale", type=int, default=6, help="Nearest-neighbour crop scale")
    return parser.parse_args()


def font(size: int) -> ImageFont.ImageFont:
    candidates = [
        Path("C:/Windows/Fonts/meiryo.ttc"),
        Path("C:/Windows/Fonts/msgothic.ttc"),
        Path("C:/Windows/Fonts/arial.ttf"),
    ]
    for candidate in candidates:
        if candidate.exists():
            return ImageFont.truetype(str(candidate), size)
    return ImageFont.load_default()


def clamp_crop(image: Image.Image, box: list[float]) -> Image.Image:
    left = max(0, min(image.width - 1, math.floor(box[0])))
    top = max(0, min(image.height - 1, math.floor(box[1])))
    right = max(left + 1, min(image.width, math.ceil(box[2])))
    bottom = max(top + 1, min(image.height, math.ceil(box[3])))
    return image.crop((left, top, right, bottom))


def fit(image: Image.Image, width: int, height: int, scale: int) -> Image.Image:
    enlarged = image.resize(
        (image.width * scale, image.height * scale), Image.Resampling.NEAREST
    )
    ratio = min(width / enlarged.width, height / enlarged.height)
    if ratio < 1:
        enlarged = enlarged.resize(
            (max(1, round(enlarged.width * ratio)), max(1, round(enlarged.height * ratio))),
            Image.Resampling.LANCZOS,
        )
    return enlarged


def paste_center(canvas: Image.Image, image: Image.Image, area: tuple[int, int, int, int]) -> None:
    left, top, right, bottom = area
    canvas.paste(
        image,
        (left + (right - left - image.width) // 2, top + (bottom - top - image.height) // 2),
    )


def sequence_rows(root: Path, view_count: int) -> list[tuple[str, list[dict], Path]]:
    rows = []
    for directory in sorted(path for path in root.iterdir() if path.is_dir()):
        metadata_path = directory / "metadata.json"
        if not metadata_path.exists():
            continue
        metadata = json.loads(metadata_path.read_text(encoding="utf-8"))
        views = [view for view in metadata.get("views", []) if (directory / view["file"]).exists()]
        # Large boxes are usually more useful for manually reading tiny fields;
        # quality breaks ties and retains the engine selector's preference.
        views.sort(
            key=lambda view: (
                view.get("box", [0, 0, 0, 0])[2] * view.get("box", [0, 0, 0, 0])[3],
                view.get("quality", 0),
            ),
            reverse=True,
        )
        if views:
            rows.append((metadata.get("id", directory.name), views[:view_count], directory))
    return rows


def render_page(rows: list[tuple[str, list[dict], Path]], output: Path, scale: int) -> None:
    width, row_height = 1800, 250
    canvas = Image.new("RGB", (width, 54 + row_height * len(rows)), "#202124")
    draw = ImageDraw.Draw(canvas)
    label_font, small_font = font(28), font(18)
    draw.text((18, 10), "ID / frame     FULL PLATE               UPPER ROW                 KANA", fill="white", font=label_font)

    for row_index, (sequence_id, views, directory) in enumerate(rows):
        top = 54 + row_index * row_height
        draw.rectangle((0, top, width, top + row_height - 1), outline="#5f6368", width=1)
        for view_index, view in enumerate(views):
            image = Image.open(directory / view["file"]).convert("RGB")
            _, _, w, h = view["box"]
            # view-*.png is already cropped around the source-frame box.  The
            # remaining pixels are symmetric context padding, not source-frame
            # coordinates from metadata.json.
            x = max(0.0, (image.width - w) / 2.0)
            y = max(0.0, (image.height - h) / 2.0)
            band_top = top + view_index * (row_height // max(1, len(views)))
            band_bottom = top + (view_index + 1) * (row_height // max(1, len(views)))
            full = clamp_crop(image, [x - 0.12 * w, y - 0.15 * h, x + 1.12 * w, y + 1.12 * h])
            upper = clamp_crop(image, [x + 0.20 * w, y - 0.17 * h, x + 1.08 * w, y + 0.55 * h])
            kana = clamp_crop(image, [x - 0.12 * w, y + 0.25 * h, x + 0.38 * w, y + 1.12 * h])
            draw.text(
                (14, band_top + 7),
                f"{sequence_id}  f{view.get('frame', '?')}",
                fill="#e8eaed",
                font=small_font,
            )
            paste_center(canvas, fit(full, 530, band_bottom - band_top - 8, scale), (210, band_top + 4, 740, band_bottom - 4))
            paste_center(canvas, fit(upper, 560, band_bottom - band_top - 8, scale), (780, band_top + 4, 1340, band_bottom - 4))
            paste_center(canvas, fit(kana, 390, band_bottom - band_top - 8, scale), (1380, band_top + 4, 1770, band_bottom - 4))
    output.parent.mkdir(parents=True, exist_ok=True)
    canvas.save(output, optimize=True)


def main() -> None:
    args = parse_args()
    if args.rows < 1 or args.views < 1 or args.scale < 1:
        raise SystemExit("--rows, --views, and --scale must be positive")
    rows = sequence_rows(args.sequences, args.views)
    args.output.mkdir(parents=True, exist_ok=True)
    for page, offset in enumerate(range(0, len(rows), args.rows), 1):
        output = args.output / f"page-{page:02d}.png"
        render_page(rows[offset : offset + args.rows], output, args.scale)
        print(output)


if __name__ == "__main__":
    main()
