#!/usr/bin/env python3
"""Evaluate a fine-tuned kana reader on untouched photo validation crops."""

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
from finetune_classification_reader import build_model  # noqa: E402
from finetune_kana_reader import LABELS, field_crop  # noqa: E402


def validation_rows(path: Path):
    data = np.load(path, allow_pickle=True)
    rows = []
    for encoded, target, domain, split in zip(
        data["crops"], data["targets"], data["domains"], data["splits"]
    ):
        value = int(target[4])
        if str(domain) != "photo" or str(split) != "val":
            continue
        if value <= 0 or value >= len(LABELS):
            continue
        image = cv2.imdecode(np.asarray(encoded, np.uint8), cv2.IMREAD_COLOR)
        if image is not None:
            rows.append((cv2.cvtColor(image, cv2.COLOR_BGR2RGB), value))
    return rows


def variant(rng: random.Random, row):
    image, target = row
    width = int(np.exp(rng.uniform(np.log(38), np.log(180))))
    full = plates.degrade(image, rng, 192, 96, width)
    return field_crop(full, rng), target


def summarize(model, rows, count: int, device):
    rng = random.Random(20261204)
    generated = [variant(rng, rows[i % len(rows)]) for i in range(count)]
    expected = torch.tensor([row[1] for row in generated])
    logits = []
    model.eval()
    with torch.no_grad():
        for start in range(0, count, 256):
            batch = generated[start:start + 256]
            x = torch.from_numpy(np.stack([row[0] for row in batch])).unsqueeze(1)
            logits.append(model(x.to(device).float() / 255).cpu())
    probabilities = torch.cat(logits).softmax(1)
    confidence, predicted = probabilities.max(1)
    correct = predicted.eq(expected)
    calibration = {}
    for threshold in (.70, .80, .85, .90, .92, .94, .96, .98):
        selected = confidence >= threshold
        n = int(selected.sum())
        calibration[f"{threshold:.2f}"] = {
            "selected": n,
            "coverage": n / count,
            "precision": float(correct[selected].float().mean()) if n else None,
        }
    per_label = defaultdict(lambda: [0, 0])
    for target, match in zip(expected.tolist(), correct.tolist()):
        per_label[LABELS[target]][0] += int(match)
        per_label[LABELS[target]][1] += 1
    return {
        "sourcePlates": len(rows),
        "variants": count,
        "accuracy": float(correct.float().mean()),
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
    report = summarize(model, rows, args.variants, device)
    text = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(text, encoding="utf-8")
    print(text, end="")


if __name__ == "__main__":
    main()
