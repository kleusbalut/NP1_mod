"""Fine-tune the compact kana reader from the production TFLite weights."""
from __future__ import annotations

import argparse
import json
import random
import sys
from pathlib import Path

import cv2
import numpy as np
import torch
import torch.nn.functional as F

sys.path.insert(0, str(Path(__file__).resolve().parent))
import plates  # noqa: E402
from finetune_classification_reader import build_model, normalized_crop  # noqa: E402

LABELS = [""] + plates.KANA
RECT = (-.02, .35, .25, 1.03)


def field_crop(full: np.ndarray, rng: random.Random) -> np.ndarray:
    x, y = rng.gauss(0, .012), rng.gauss(0, .018)
    return normalized_crop(
        full, (RECT[0] + x, RECT[1] + y, RECT[2] + x, RECT[3] + y), 64, 64
    )


def synthetic(rng: random.Random, focus: tuple[str, ...]):
    text = plates.random_text(rng)
    if rng.random() < .5:
        text.kana = rng.choice(focus)
    source, _ = plates.render(text, rng, scale=rng.uniform(.8, 1.5))
    width = int(np.exp(rng.uniform(np.log(38), np.log(170))))
    full = plates.degrade(source, rng, 192, 96, width)
    return field_crop(full, rng), LABELS.index(text.kana)


def load_cache(path: Path, split: str = "train"):
    data = np.load(path, allow_pickle=True)
    grouped = {label: [] for label in LABELS[1:]}
    for encoded, target, domain, row_split in zip(
        data["crops"], data["targets"], data["domains"], data["splits"]
    ):
        if str(domain) != "photo" or str(row_split) != split:
            continue
        value = int(target[4])
        if value < 0 or value >= len(LABELS):
            continue
        label = LABELS[value]
        if label not in grouped:
            continue
        image = cv2.imdecode(np.asarray(encoded, np.uint8), cv2.IMREAD_COLOR)
        if image is not None:
            grouped[label].append(cv2.cvtColor(image, cv2.COLOR_BGR2RGB))
    return {label: rows for label, rows in grouped.items() if rows}


def cache_sample(rng: random.Random, grouped, focus, focus_share: float):
    available_focus = [label for label in focus if label in grouped]
    labels = available_focus if available_focus and rng.random() < focus_share else sorted(grouped)
    label = rng.choice(labels)
    image = rng.choice(grouped[label])
    width = int(np.exp(rng.uniform(np.log(38), np.log(180))))
    full = plates.degrade(image, rng, 192, 96, width)
    return field_crop(full, rng), LABELS.index(label)


def load_real(manifest: Path):
    spec = json.loads(manifest.read_text(encoding="utf-8"))
    root = manifest.parent
    if "kanaManifests" in spec:
        result = []
        for child in spec["kanaManifests"]:
            result.extend(load_real(root / child))
        if not result:
            raise SystemExit(f"no kana samples selected by {manifest}")
        return result
    if "samples" in spec:
        source = {
            row["id"]: row
            for row in json.loads((root / spec["source"]).read_text(encoding="utf-8"))
        }
        result = []
        for selection in spec["samples"]:
            label = selection.get("kana")
            if not label:
                continue
            row = source[selection["id"]]
            image = cv2.imread(str(root / row["file"]))
            if image is None:
                raise SystemExit(f"could not read {root / row['file']}")
            blue, green, red = cv2.split(image)
            gray = (77 * red.astype(np.float32) + 150 * green + 29 * blue) / 256
            x, y, w, h = row["cropBox"]
            rect = (x + RECT[0] * w, y + RECT[1] * h,
                    x + RECT[2] * w, y + RECT[3] * h)
            transform = np.float32(
                [[(rect[2] - rect[0]) / 64, 0, rect[0]],
                 [0, (rect[3] - rect[1]) / 64, rect[1]]]
            )
            crop = cv2.warpAffine(
                gray, transform, (64, 64), flags=cv2.INTER_LINEAR | cv2.WARP_INVERSE_MAP,
                borderMode=cv2.BORDER_CONSTANT, borderValue=0x72,
            ).astype(np.uint8)
            result.append((crop, LABELS.index(label)))
        if not result:
            raise SystemExit(f"no kana samples selected by {manifest}")
        return result
    rows = {
        row["id"]: row
        for row in map(
            json.loads, (root / spec["replay"]).read_text(encoding="utf-8").splitlines()
        )
    }
    result = []
    for group, selection in spec["groups"].items():
        images = sorted((root / spec["frames"] / group).glob("*.jpg"))
        for index in selection["frames"]:
            image = cv2.imread(str(images[index]))
            height, width = image.shape[:2]
            blue, green, red = cv2.split(image)
            gray = (77 * red.astype(np.float32) + 150 * green + 29 * blue) / 256
            for read in rows[group]["frames"][index]:
                left, top, box_width, box_height = read["box"]
                x, y, w, h = (
                    left * width,
                    top * height,
                    box_width * width,
                    box_height * height,
                )
                rect = (
                    x + RECT[0] * w,
                    y + RECT[1] * h,
                    x + RECT[2] * w,
                    y + RECT[3] * h,
                )
                transform = np.float32(
                    [[(rect[2] - rect[0]) / 64, 0, rect[0]],
                     [0, (rect[3] - rect[1]) / 64, rect[1]]]
                )
                crop = cv2.warpAffine(
                    gray,
                    transform,
                    (64, 64),
                    flags=cv2.INTER_LINEAR | cv2.WARP_INVERSE_MAP,
                    borderMode=cv2.BORDER_CONSTANT,
                    borderValue=0x72,
                ).astype(np.uint8)
                result.append((crop, LABELS.index(selection["label"])))
    return result


def real_sample(rng: random.Random, examples):
    source, target = rng.choice(examples)
    matrix = cv2.getRotationMatrix2D(
        (32, 32), rng.uniform(-1.2, 1.2), rng.uniform(.94, 1.06)
    )
    matrix[:, 2] += [rng.uniform(-2, 2), rng.uniform(-2, 2)]
    crop = cv2.warpAffine(
        source, matrix, (64, 64), borderMode=cv2.BORDER_CONSTANT, borderValue=0x72
    ).astype(np.float32)
    if rng.random() < .35:
        crop = cv2.GaussianBlur(crop, (0, 0), rng.uniform(.25, .75))
    crop = crop * rng.uniform(.72, 1.28) + rng.uniform(-20, 20)
    noise = np.random.default_rng(rng.randrange(1 << 30)).normal(
        0, rng.uniform(0, 5), crop.shape
    )
    return np.clip(crop + noise, 0, 255).astype(np.uint8), target


def evaluate(model, rows, device):
    correct = 0
    model.eval()
    with torch.no_grad():
        for start in range(0, len(rows), 256):
            batch = rows[start:start + 256]
            x = torch.from_numpy(np.stack([row[0] for row in batch])).unsqueeze(1)
            y = torch.tensor([row[1] for row in batch])
            predicted = model(x.to(device).float() / 255).cpu().argmax(1)
            correct += int((predicted == y).sum())
    model.train()
    return {"accuracy": correct / max(1, len(rows)), "n": len(rows)}


def train(args) -> None:
    random.seed(args.seed)
    np.random.seed(args.seed)
    torch.manual_seed(args.seed)
    torch.cuda.manual_seed_all(args.seed)
    focus = tuple(args.focus)
    model, weights = build_model(args.weights)
    probes = torch.from_numpy(weights["probes"].transpose(0, 3, 1, 2)).float()
    error = float((model(probes) - torch.from_numpy(weights["probe_logits"])).abs().max())
    if error > 2e-4:
        raise SystemExit(f"TFLite reconstruction drift: {error}")
    if args.initial_checkpoint:
        model.load_state_dict(torch.load(args.initial_checkpoint, map_location="cpu", weights_only=True))
    cache = load_cache(args.real_cache, "train")
    real = load_real(args.real_manifest)
    eval_rng = random.Random(911)
    synthetic_eval = [synthetic(eval_rng, focus) for _ in range(args.evaluate)]
    cache_rng = random.Random(20261204)
    cache_focus_eval = [cache_sample(cache_rng, cache, focus, 1) for _ in range(args.evaluate)]
    cache_broad_eval = [cache_sample(cache_rng, cache, focus, 0) for _ in range(args.evaluate)]
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    model.to(device).train()
    before = {
        "synthetic": evaluate(model, synthetic_eval, device),
        "cacheFocusVariants": evaluate(model, cache_focus_eval, device),
        "cacheBroadVariants": evaluate(model, cache_broad_eval, device),
        "real": evaluate(model, real, device),
    }
    optimizer = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=1e-5)
    scheduler = torch.optim.lr_scheduler.CosineAnnealingLR(
        optimizer, args.steps, eta_min=args.lr / 20
    )
    rng = random.Random(args.seed)
    history = []
    for step in range(1, args.steps + 1):
        rows = []
        for _ in range(args.batch):
            choice = rng.random()
            if choice < args.real_share:
                rows.append(real_sample(rng, real))
            elif choice < args.real_share + args.cache_share:
                rows.append(cache_sample(rng, cache, focus, args.focus_cache_share))
            else:
                rows.append(synthetic(rng, focus))
        x = torch.from_numpy(np.stack([row[0] for row in rows])).unsqueeze(1)
        y = torch.tensor([row[1] for row in rows], device=device)
        logits = model(x.to(device).float() / 255)
        loss = F.cross_entropy(logits, y, label_smoothing=.02)
        optimizer.zero_grad(set_to_none=True)
        loss.backward()
        optimizer.step()
        scheduler.step()
        if step == 1 or step % 250 == 0:
            history.append({"step": step, "loss": float(loss), "lr": scheduler.get_last_lr()[0]})
            print(json.dumps(history[-1]), flush=True)
    after = {
        "synthetic": evaluate(model, synthetic_eval, device),
        "cacheFocusVariants": evaluate(model, cache_focus_eval, device),
        "cacheBroadVariants": evaluate(model, cache_broad_eval, device),
        "real": evaluate(model, real, device),
    }
    args.out.mkdir(parents=True, exist_ok=True)
    torch.save(model.state_dict(), args.out / "kana-reader.pt")
    model.cpu().eval()
    torch.onnx.export(
        model,
        torch.zeros(1, 1, 64, 64),
        str(args.out / "kana-reader.onnx"),
        input_names=["image"],
        output_names=["logits"],
        opset_version=17,
        dynamo=False,
    )
    calibration_rng = random.Random(812)
    calibration = [
        synthetic(calibration_rng, focus)[0][..., None].astype(np.float32) / 255
        for _ in range(256)
    ]
    np.save(args.out / "calibration.npy", np.stack(calibration))
    report = {
        "reconstructionMaxError": error,
        "focus": focus,
        "before": before,
        "after": after,
        "cacheSamples": {
            "total": sum(len(rows) for rows in cache.values()),
            "focus": {label: len(cache.get(label, [])) for label in focus},
            "labels": len(cache),
        },
        "realSamples": len(real),
        "steps": args.steps,
        "seed": args.seed,
        "history": history,
    }
    (args.out / "metrics.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    print(json.dumps(report, ensure_ascii=False, indent=2))


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--weights", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--real-cache", type=Path, required=True)
    parser.add_argument("--real-manifest", type=Path, required=True)
    parser.add_argument("--initial-checkpoint", type=Path)
    parser.add_argument("--focus", nargs="+", default=["ぬ", "め", "ひ", "つ", "え"])
    parser.add_argument("--steps", type=int, default=400)
    parser.add_argument("--batch", type=int, default=128)
    parser.add_argument("--evaluate", type=int, default=1200)
    parser.add_argument("--lr", type=float, default=8e-5)
    parser.add_argument("--seed", type=int, default=20261203)
    parser.add_argument("--real-share", type=float, default=.15)
    parser.add_argument("--cache-share", type=float, default=.35)
    parser.add_argument("--focus-cache-share", type=float, default=.5)
    train(parser.parse_args())


if __name__ == "__main__":
    main()
