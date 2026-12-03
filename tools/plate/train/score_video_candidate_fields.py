#!/usr/bin/env python3
"""Add candidate class/kana model predictions to an extracted-crop manifest."""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

import cv2
import numpy as np
import torch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import plates  # noqa: E402
from finetune_classification_reader import build_model  # noqa: E402
from finetune_kana_reader import LABELS  # noqa: E402


CLASS_RECTS = ((.48, -.03, .95, .44), (.45, -.06, .98, .47))
KANA_RECTS = ((-.02, .35, .25, 1.03), (.015, .40, .255, .95))


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser()
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--class-weights", type=Path, required=True)
    parser.add_argument("--class-checkpoint", type=Path, required=True)
    parser.add_argument("--kana-weights", type=Path, required=True)
    parser.add_argument("--kana-checkpoint", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    return parser.parse_args()


def gray(image: np.ndarray) -> np.ndarray:
    blue, green, red = cv2.split(image)
    return ((77 * red.astype(np.float32) + 150 * green + 29 * blue) / 256).astype(
        np.uint8
    )


def field_crop(
    image: np.ndarray,
    box: list[int],
    rect: tuple[float, float, float, float],
    width: int,
    height: int,
) -> np.ndarray:
    x, y, w, h = box
    left, top = x + rect[0] * w, y + rect[1] * h
    right, bottom = x + rect[2] * w, y + rect[3] * h
    transform = np.float32(
        [[(right - left) / width, 0, left], [0, (bottom - top) / height, top]]
    )
    return cv2.warpAffine(
        image,
        transform,
        (width, height),
        flags=cv2.INTER_LINEAR | cv2.WARP_INVERSE_MAP,
        borderMode=cv2.BORDER_CONSTANT,
        borderValue=0x72,
    )


def load_model(weights: Path, checkpoint: Path, device: torch.device):
    model, _ = build_model(weights)
    model.load_state_dict(torch.load(checkpoint, map_location="cpu", weights_only=True))
    model.eval().to(device)
    return model


def batched(model, images: list[np.ndarray], device: torch.device) -> torch.Tensor:
    result = []
    with torch.no_grad():
        for start in range(0, len(images), 256):
            tensor = torch.from_numpy(np.stack(images[start : start + 256])).unsqueeze(1)
            result.append(model(tensor.to(device).float() / 255).cpu())
    return torch.cat(result)


def main() -> None:
    args = parse_args()
    rows = json.loads(args.manifest.read_text(encoding="utf-8"))
    root = args.manifest.parent
    class_images = [[], []]
    kana_images = [[], []]
    for row in rows:
        image = cv2.imread(str(root / row["file"]))
        if image is None:
            raise SystemExit(f"could not read {row['file']}")
        source = gray(image)
        for index, rect in enumerate(CLASS_RECTS):
            class_images[index].append(field_crop(source, row["cropBox"], rect, 128, 64))
        for index, rect in enumerate(KANA_RECTS):
            kana_images[index].append(field_crop(source, row["cropBox"], rect, 64, 64))

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    class_model = load_model(args.class_weights, args.class_checkpoint, device)
    class_probabilities = [
        batched(class_model, images, device).reshape(len(rows), 3, len(plates.CLASS_CHARS)).softmax(2)
        for images in class_images
    ]
    class_probability = sum(class_probabilities) / len(class_probabilities)
    class_confidence, class_index = class_probability.max(2)
    class_confidence = class_confidence.min(1).values

    kana_model = load_model(args.kana_weights, args.kana_checkpoint, device)
    kana_probabilities = [batched(kana_model, images, device).softmax(1) for images in kana_images]
    kana_probability = sum(kana_probabilities) / len(kana_probabilities)
    kana_confidence, kana_index = kana_probability.max(1)

    for index, row in enumerate(rows):
        row["candidateClass"] = {
            "value": "".join(plates.CLASS_CHARS[value] for value in class_index[index].tolist()),
            "confidence": float(class_confidence[index]),
        }
        row["candidateKana"] = {
            "value": LABELS[int(kana_index[index])],
            "confidence": float(kana_confidence[index]),
        }
    args.out.write_text(json.dumps(rows, ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"rows={len(rows)} device={device}")


if __name__ == "__main__":
    main()
