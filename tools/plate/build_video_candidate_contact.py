#!/usr/bin/env python3
"""Build readable contact sheets from extracted video candidate crops."""

from __future__ import annotations

import argparse
import json
import math
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser()
    parser.add_argument("crops", type=Path, help="Crop directory containing manifest.json")
    parser.add_argument("output", type=Path)
    parser.add_argument("--manifest", default="manifest.json")
    parser.add_argument("--rows", type=int, default=10)
    parser.add_argument("--classes", nargs="*", default=[])
    parser.add_argument("--kana", nargs="*", default=[])
    parser.add_argument("--candidate-classes", nargs="*", default=[])
    parser.add_argument("--candidate-kana", nargs="*", default=[])
    parser.add_argument("--min-candidate-confidence", type=float, default=0.0)
    parser.add_argument("--fields-only", action="store_true")
    return parser.parse_args()


def font(size: int) -> ImageFont.ImageFont:
    for path in (
        Path("C:/Windows/Fonts/meiryo.ttc"),
        Path("C:/Windows/Fonts/msgothic.ttc"),
        Path("C:/Windows/Fonts/arial.ttf"),
    ):
        if path.exists():
            return ImageFont.truetype(str(path), size)
    return ImageFont.load_default()


def crop(image: Image.Image, box: list[float]) -> Image.Image:
    left = max(0, min(image.width - 1, math.floor(box[0])))
    top = max(0, min(image.height - 1, math.floor(box[1])))
    right = max(left + 1, min(image.width, math.ceil(box[2])))
    bottom = max(top + 1, min(image.height, math.ceil(box[3])))
    return image.crop((left, top, right, bottom))


def fit(image: Image.Image, width: int, height: int) -> Image.Image:
    scale = min(width / image.width, height / image.height)
    interpolation = Image.Resampling.NEAREST if scale >= 1 else Image.Resampling.LANCZOS
    return image.resize(
        (max(1, round(image.width * scale)), max(1, round(image.height * scale))),
        interpolation,
    )


def paste_center(canvas: Image.Image, image: Image.Image, area: tuple[int, int, int, int]) -> None:
    left, top, right, bottom = area
    canvas.paste(
        image,
        (left + (right - left - image.width) // 2, top + (bottom - top - image.height) // 2),
    )


def selected(rows: list[dict], args: argparse.Namespace) -> list[dict]:
    result = []
    for row in rows:
        reading = row.get("reading", {})
        if args.fields_only and not any(reading.get(key) for key in ("region", "class", "kana")):
            continue
        filters = []
        if args.classes:
            filters.append(reading.get("class") in args.classes)
        if args.kana:
            filters.append(reading.get("kana") in args.kana)
        candidate_class = row.get("candidateClass", {})
        candidate_kana = row.get("candidateKana", {})
        if args.candidate_classes:
            filters.append(
                candidate_class.get("value") in args.candidate_classes
                and candidate_class.get("confidence", 0) >= args.min_candidate_confidence
            )
        if args.candidate_kana:
            filters.append(
                candidate_kana.get("value") in args.candidate_kana
                and candidate_kana.get("confidence", 0) >= args.min_candidate_confidence
            )
        if filters and not any(filters):
            continue
        result.append(row)
    return result


def render_page(root: Path, rows: list[dict], path: Path) -> None:
    width, header, row_height = 2000, 56, 190
    canvas = Image.new("RGB", (width, header + row_height * len(rows)), "#202124")
    draw = ImageDraw.Draw(canvas)
    title_font, label_font = font(27), font(21)
    draw.text(
        (14, 10),
        "ID / source       FULL PLATE                    UPPER ROW                     KANA          SCAN RESULT",
        fill="white",
        font=title_font,
    )
    for index, row in enumerate(rows):
        top = header + index * row_height
        draw.rectangle((0, top, width - 1, top + row_height - 1), outline="#5f6368")
        image = Image.open(root / row["file"]).convert("RGB")
        x, y, w, h = row["cropBox"]
        plate = crop(image, [x - .08 * w, y - .10 * h, x + 1.08 * w, y + 1.10 * h])
        upper = crop(image, [x + .14 * w, y - .10 * h, x + 1.05 * w, y + .48 * h])
        kana = crop(image, [x - .08 * w, y + .27 * h, x + .38 * w, y + 1.08 * h])
        paste_center(canvas, fit(plate, 560, row_height - 12), (255, top + 6, 815, top + row_height - 6))
        paste_center(canvas, fit(upper, 590, row_height - 12), (840, top + 6, 1430, top + row_height - 6))
        paste_center(canvas, fit(kana, 230, row_height - 12), (1460, top + 6, 1690, top + row_height - 6))
        draw.text(
            (12, top + 14),
            f"{row['id']}\n{row['video'][6:19]}\n{row['seconds']:.1f}s  w={row['box'][2]}",
            fill="#e8eaed",
            font=label_font,
            spacing=5,
        )
        reading = row.get("reading", {})
        draw.text(
            (1710, top + 18),
            f"{reading.get('region', '')}\n{reading.get('class', '')}  {reading.get('kana', '')}\n{reading.get('number', '')}\nconf {reading.get('confidence', 0):.3f}",
            fill="#fbbc04",
            font=label_font,
            spacing=5,
        )
        candidate_class = row.get("candidateClass", {})
        candidate_kana = row.get("candidateKana", {})
        if candidate_class or candidate_kana:
            draw.text(
                (1845, top + 18),
                f"aux\n{candidate_class.get('value', '')} {candidate_class.get('confidence', 0):.3f}\n"
                f"{candidate_kana.get('value', '')} {candidate_kana.get('confidence', 0):.3f}",
                fill="#8ab4f8",
                font=font(17),
                spacing=5,
            )
    path.parent.mkdir(parents=True, exist_ok=True)
    canvas.save(path, optimize=True)


def main() -> None:
    args = parse_args()
    rows = json.loads((args.crops / args.manifest).read_text(encoding="utf-8"))
    rows = selected(rows, args)
    args.output.mkdir(parents=True, exist_ok=True)
    for page, start in enumerate(range(0, len(rows), args.rows), 1):
        path = args.output / f"page-{page:03d}.png"
        render_page(args.crops, rows[start : start + args.rows], path)
        print(path)
    print(f"rows={len(rows)} pages={(len(rows) + args.rows - 1) // args.rows}")


if __name__ == "__main__":
    main()
