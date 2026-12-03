#!/usr/bin/env python3
"""Evaluate a fine-tuned class reader on untouched photo validation crops."""

from __future__ import annotations

import argparse
import json
import random
import sys
from collections import defaultdict
from pathlib import Path

import cv2
import numpy as np
import torch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import plates  # noqa: E402
from finetune_classification_reader import build_model, normalized_crop  # noqa: E402


def validation_rows(path: Path):
    data = np.load(path, allow_pickle=True)
    rows = []
    for encoded, target, domain, split in zip(
        data["crops"], data["targets"], data["domains"], data["splits"]
    ):
        values = np.asarray(target[1:4], np.int64)
        if str(domain) != "photo" or str(split) != "val":
            continue
        if np.any(values < 0) or np.any(values >= len(plates.CLASS_CHARS)):
            continue
        image = cv2.imdecode(np.asarray(encoded, np.uint8), cv2.IMREAD_COLOR)
        if image is None:
            continue
        rows.append((cv2.cvtColor(image, cv2.COLOR_BGR2RGB), values))
    return rows


def variant(rng: random.Random, row):
    image, target = row
    width = int(np.exp(rng.uniform(np.log(38), np.log(180))))
    full = plates.degrade(image, rng, 192, 96, width)
    x, y = rng.gauss(0, .012), rng.gauss(0, .018)
    crop = normalized_crop(full, (.48 + x, -.03 + y, .95 + x, .44 + y))
    return crop, target


def summarize(model, rows, count: int, seed: int, device):
    rng = random.Random(seed)
    generated = [variant(rng, rows[i % len(rows)]) for i in range(count)]
    expected = torch.tensor(np.stack([row[1] for row in generated]))
    logits = []
    model.eval()
    with torch.no_grad():
        for start in range(0, count, 256):
            batch = generated[start:start + 256]
            x = torch.from_numpy(np.stack([row[0] for row in batch])).unsqueeze(1)
            logits.append(model(x.to(device).float() / 255).cpu())
    logits = torch.cat(logits)
    heads = logits.reshape(count, 3, len(plates.CLASS_CHARS)).softmax(2)
    confidence, predicted = heads.max(2)
    confidence = confidence.min(1).values
    exact = predicted.eq(expected).all(1)
    calibration = {}
    for threshold in (.80, .85, .90, .92, .94, .96, .98):
        selected = confidence >= threshold
        n = int(selected.sum())
        calibration[f"{threshold:.2f}"] = {
            "selected": n,
            "coverage": n / count,
            "precision": float(exact[selected].float().mean()) if n else None,
        }
    per_label = defaultdict(lambda: [0, 0])
    for target, correct in zip(expected.tolist(), exact.tolist()):
        label = "".join(plates.CLASS_CHARS[value] for value in target)
        per_label[label][0] += int(correct)
        per_label[label][1] += 1
    return {
        "sourcePlates": len(rows),
        "variants": count,
        "exact": float(exact.float().mean()),
        "calibration": calibration,
        "perLabel": {
            label: {"correct": value[0], "total": value[1]}
            for label, value in sorted(per_label.items())
        },
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--weights", type=Path, required=True)
    parser.add_argument("--checkpoint", type=Path, required=True)
    parser.add_argument("--cache", type=Path, required=True)
    parser.add_argument("--variants", type=int, default=4000)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    rows = validation_rows(args.cache)
    if not rows:
        raise SystemExit("no untouched photo validation rows")
    model, _ = build_model(args.weights)
    model.load_state_dict(torch.load(args.checkpoint, map_location="cpu", weights_only=True))
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    model.to(device)
    report = summarize(model, rows, args.variants, 20261204, device)
    text = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(text, encoding="utf-8")
    print(text, end="")


if __name__ == "__main__":
    main()
