"""Fine-tune the compact plate classification reader without using holdout images.

The production TFLite model is first exported to an NPZ with ``--extract``
(run that phase in the TensorFlow conversion venv).  Training reconstructs the
fused inference network exactly, checks its logits against saved TFLite probe
outputs, and then uses rendered Japanese plates only.  Focus classes are
oversampled, while half of each batch remains an unrestricted control sample.
"""
from __future__ import annotations

import argparse
import json
import random
import sys
from pathlib import Path

import numpy as np


def training_dependencies():
    import cv2

    sys.path.insert(0, str(Path(__file__).resolve().parent))
    import plates

    return cv2, plates


def extract_tflite(model: Path, out: Path) -> None:
    import tensorflow as tf

    interpreter = tf.lite.Interpreter(model_path=str(model), num_threads=1)
    interpreter.allocate_tensors()
    tensors = {f"t{d['index']}": interpreter.get_tensor(d["index"]) for d in interpreter.get_tensor_details() if d["index"] <= 41}
    inp, output = interpreter.get_input_details()[0], interpreter.get_output_details()[0]
    rng = np.random.default_rng(20261203)
    probes = rng.uniform(0, 1, size=(16, *inp["shape"][1:])).astype(np.float32)
    logits = []
    for probe in probes:
        interpreter.set_tensor(inp["index"], probe[None])
        interpreter.invoke()
        logits.append(interpreter.get_tensor(output["index"])[0].copy())
    tensors["probes"] = probes
    tensors["probe_logits"] = np.stack(logits)
    out.parent.mkdir(parents=True, exist_ok=True)
    np.savez(out, **tensors)


def normalized_crop(gray: np.ndarray, rect: tuple[float, float, float, float], width: int = 128, height: int = 64) -> np.ndarray:
    cv2, _ = training_dependencies()
    h, w = gray.shape
    left, top, right, bottom = rect
    transform = np.float32([[(right - left) * w / width, 0, left * w], [0, (bottom - top) * h / height, top * h]])
    return cv2.warpAffine(gray, transform, (width, height), flags=cv2.INTER_LINEAR | cv2.WARP_INVERSE_MAP, borderMode=cv2.BORDER_CONSTANT, borderValue=0x72)


def sample(rng: random.Random, focus: tuple[str, ...]) -> tuple[np.ndarray, list[int]]:
    _, plates = training_dependencies()
    text = plates.random_text(rng)
    if rng.random() < 0.5:
        text.klass = rng.choice(focus)
    source, _ = plates.render(text, rng, scale=rng.uniform(0.8, 1.5))
    plate_width = int(np.exp(rng.uniform(np.log(38), np.log(170))))
    full = plates.degrade(source, rng, 192, 96, plate_width)
    jitter_x, jitter_y = rng.gauss(0, .012), rng.gauss(0, .018)
    rect = (.48 + jitter_x, -.03 + jitter_y, .95 + jitter_x, .44 + jitter_y)
    crop = normalized_crop(full, rect)
    labels = list(text.klass) + [""] * (3 - len(text.klass))
    return crop, [plates.CLASS_CHARS.index(value) for value in labels]


def load_real_samples(manifest: Path) -> list[tuple[np.ndarray, list[int]]]:
    """Load labelled non-holdout detector boxes selected in a private manifest."""
    cv2, plates = training_dependencies()
    spec = json.loads(manifest.read_text(encoding="utf-8"))
    root = manifest.parent
    if "classificationManifests" in spec:
        result = []
        for child in spec["classificationManifests"]:
            result.extend(load_real_samples(root / child))
        if not result:
            raise SystemExit(f"no classification samples selected by {manifest}")
        return result
    if "samples" in spec:
        source = {
            row["id"]: row
            for row in json.loads((root / spec["source"]).read_text(encoding="utf-8"))
        }
        result = []
        for selection in spec["samples"]:
            label = selection.get("classification")
            if not label:
                continue
            row = source[selection["id"]]
            image = cv2.imread(str(root / row["file"]))
            if image is None:
                raise SystemExit(f"could not read {root / row['file']}")
            blue, green, red = cv2.split(image)
            gray = (77 * red.astype(np.float32) + 150 * green + 29 * blue) / 256
            x, y, w, h = row["cropBox"]
            rect = (x + .48 * w, y - .03 * h, x + .95 * w, y + .44 * h)
            transform = np.float32(
                [[(rect[2] - rect[0]) / 128, 0, rect[0]],
                 [0, (rect[3] - rect[1]) / 64, rect[1]]]
            )
            crop = cv2.warpAffine(
                gray, transform, (128, 64), flags=cv2.INTER_LINEAR | cv2.WARP_INVERSE_MAP,
                borderMode=cv2.BORDER_CONSTANT, borderValue=0x72,
            ).astype(np.uint8)
            values = list(label) + [""] * (3 - len(label))
            result.append((crop, [plates.CLASS_CHARS.index(value) for value in values]))
        if not result:
            raise SystemExit(f"no classification samples selected by {manifest}")
        return result
    replay = root / spec["replay"]
    frames_root = root / spec["frames"]
    rows = {
        row["id"]: row
        for row in (
            json.loads(line) for line in replay.read_text(encoding="utf-8").splitlines()
        )
    }
    result = []
    for group, selection in spec["groups"].items():
        label = selection["label"]
        targets = [plates.CLASS_CHARS.index(value) for value in label]
        images = sorted((frames_root / group).glob("*.jpg"))
        row = rows[group]
        for index in selection["frames"]:
            image = cv2.imread(str(images[index]))
            if image is None:
                raise SystemExit(f"could not read {images[index]}")
            height, width = image.shape[:2]
            blue, green, red = cv2.split(image)
            gray = (77 * red.astype(np.float32) + 150 * green + 29 * blue) / 256
            for read in row["frames"][index]:
                left, top, box_width, box_height = read["box"]
                box = (
                    left * width,
                    top * height,
                    box_width * width,
                    box_height * height,
                )
                x, y, w, h = box
                rect = (x + .48 * w, y - .03 * h, x + .95 * w, y + .44 * h)
                transform = np.float32(
                    [[(rect[2] - rect[0]) / 128, 0, rect[0]],
                     [0, (rect[3] - rect[1]) / 64, rect[1]]]
                )
                crop = cv2.warpAffine(
                    gray,
                    transform,
                    (128, 64),
                    flags=cv2.INTER_LINEAR | cv2.WARP_INVERSE_MAP,
                    borderMode=cv2.BORDER_CONSTANT,
                    borderValue=0x72,
                ).astype(np.uint8)
                result.append((crop, targets))
    if not result:
        raise SystemExit(f"no real samples selected by {manifest}")
    return result


def augment_real(
    rng: random.Random, examples: list[tuple[np.ndarray, list[int]]]
) -> tuple[np.ndarray, list[int]]:
    cv2, _ = training_dependencies()
    source, targets = rng.choice(examples)
    center = (source.shape[1] / 2, source.shape[0] / 2)
    matrix = cv2.getRotationMatrix2D(
        center, rng.uniform(-1.2, 1.2), rng.uniform(.94, 1.06)
    )
    matrix[:, 2] += [rng.uniform(-3, 3), rng.uniform(-2, 2)]
    crop = cv2.warpAffine(
        source,
        matrix,
        (source.shape[1], source.shape[0]),
        flags=cv2.INTER_LINEAR,
        borderMode=cv2.BORDER_CONSTANT,
        borderValue=0x72,
    ).astype(np.float32)
    if rng.random() < .35:
        crop = cv2.GaussianBlur(crop, (0, 0), rng.uniform(.25, .75))
    crop = crop * rng.uniform(.72, 1.28) + rng.uniform(-20, 20)
    noise = np.random.default_rng(rng.randrange(1 << 30)).normal(
        0, rng.uniform(0, 5), crop.shape
    )
    return np.clip(crop + noise, 0, 255).astype(np.uint8), targets


def load_real_cache(path: Path, split: str = "train"):
    """Load labelled still-photo crops, excluding every dash-camera domain."""
    cv2, plates = training_dependencies()
    data = np.load(path, allow_pickle=True)
    grouped: dict[str, list[np.ndarray]] = {}
    for encoded, target, domain, row_split in zip(
        data["crops"], data["targets"], data["domains"], data["splits"]
    ):
        if str(domain) != "photo" or str(row_split) != split:
            continue
        values = target[1:4]
        if any(value < 0 or value >= len(plates.CLASS_CHARS) for value in values):
            continue
        label = "".join(plates.CLASS_CHARS[value] for value in values)
        image = cv2.imdecode(np.asarray(encoded, np.uint8), cv2.IMREAD_COLOR)
        if image is not None:
            grouped.setdefault(label, []).append(
                cv2.cvtColor(image, cv2.COLOR_BGR2RGB)
            )
    if not grouped:
        raise SystemExit(f"no focus classes in {path}")
    return grouped


def augment_cache(
    rng: random.Random,
    grouped,
    focus: tuple[str, ...],
    focus_share: float,
) -> tuple[np.ndarray, list[int]]:
    _, plates = training_dependencies()
    available_focus = [label for label in focus if label in grouped]
    labels = (
        available_focus
        if available_focus and rng.random() < focus_share
        else sorted(grouped)
    )
    label = rng.choice(labels)
    image = rng.choice(grouped[label])
    plate_width = int(np.exp(rng.uniform(np.log(38), np.log(180))))
    full = plates.degrade(image, rng, 192, 96, plate_width)
    jitter_x, jitter_y = rng.gauss(0, .012), rng.gauss(0, .018)
    crop = normalized_crop(
        full, (.48 + jitter_x, -.03 + jitter_y, .95 + jitter_x, .44 + jitter_y)
    )
    values = list(label) + [""] * (3 - len(label))
    targets = [plates.CLASS_CHARS.index(value) for value in values]
    return crop, targets


def build_model(weights: Path):
    _, plates = training_dependencies()
    import torch
    import torch.nn as nn
    import torch.nn.functional as F

    class ConvRelu(nn.Module):
        def __init__(self, inc, out, kernel, stride=1, groups=1):
            super().__init__()
            self.conv = nn.Conv2d(inc, out, kernel, stride, kernel // 2, groups=groups, bias=True)

        def forward(self, value):
            return F.relu(self.conv(value), inplace=True)

    class Block(nn.Module):
        def __init__(self, inc, out, stride=1):
            super().__init__()
            self.dw = ConvRelu(inc, inc, 3, stride, inc)
            self.pw = ConvRelu(inc, out, 1)
            self.residual = stride == 1 and inc == out

        def forward(self, value):
            result = self.pw(self.dw(value))
            return value + result if self.residual else result

    data = np.load(weights)
    fc_features = int(data["t38"].shape[1])
    out_features = int(data["t37"].shape[0])

    class Reader(nn.Module):
        def __init__(self):
            super().__init__()
            self.first = ConvRelu(1, 48, 3, 2)
            self.blocks = nn.ModuleList([
                Block(48, 96, 2), Block(96, 96), Block(96, 160, 2),
                Block(160, 160), Block(160, 160), Block(160, 256, 2),
                Block(256, 256), Block(256, 256),
            ])
            self.last = ConvRelu(256, 96, 1)
            self.fc = nn.Linear(fc_features, 128)
            self.out = nn.Linear(128, out_features)

        def forward(self, value):
            value = self.first(value)
            for block in self.blocks:
                value = block(value)
            # TFLite transposes NHWC to NCHW before its reshape, so PyTorch's
            # native NCHW tensor must be flattened directly.
            value = self.last(value).reshape(value.shape[0], -1)
            return self.out(F.relu(self.fc(value), inplace=True))

    model = Reader()

    def conv(layer, weight_index, bias_index, depthwise=False):
        value = data[f"t{weight_index}"]
        if depthwise:
            value = value.transpose(3, 0, 1, 2)
        else:
            value = value.transpose(0, 3, 1, 2)
        layer.conv.weight.data.copy_(torch.from_numpy(value.copy()))
        layer.conv.bias.data.copy_(torch.from_numpy(data[f"t{bias_index}"].copy()))

    conv(model.first, 36, 18)
    specs = [(34, 16, 35, 17), (32, 14, 33, 15), (30, 12, 31, 13), (28, 10, 29, 11),
             (26, 8, 27, 9), (24, 6, 25, 7), (22, 4, 23, 5), (20, 2, 21, 3)]
    for block, (pw, pb, dw, db) in zip(model.blocks, specs):
        conv(block.dw, dw, db, True)
        conv(block.pw, pw, pb)
    conv(model.last, 19, 1)
    model.fc.weight.data.copy_(torch.from_numpy(data["t38"].copy()))
    model.fc.bias.data.copy_(torch.from_numpy(data["t40"].copy()))
    model.out.weight.data.copy_(torch.from_numpy(data["t37"].copy()))
    model.out.bias.data.copy_(torch.from_numpy(data["t41"].copy()))
    return model, data


def evaluate(model, seed: int, focus: tuple[str, ...], count: int, device) -> dict:
    import torch
    _, plates = training_dependencies()

    rng = random.Random(seed)
    correct = np.zeros(3, dtype=np.int64)
    exact = 0
    focus_correct = np.zeros(3, dtype=np.int64)
    focus_exact = 0
    focus_total = 0
    model.eval()
    with torch.no_grad():
        for start in range(0, count, 256):
            rows = [sample(rng, focus) for _ in range(min(256, count - start))]
            x = torch.from_numpy(np.stack([r[0] for r in rows])).unsqueeze(1).to(device).float() / 255
            y = torch.tensor([r[1] for r in rows])
            logits = model(x).cpu()
            predictions = torch.stack([logits[:, i * 21:(i + 1) * 21].argmax(1) for i in range(3)], 1)
            matches = predictions == y
            correct += matches.sum(0).numpy()
            exact += int(matches.all(1).sum())
            mask = torch.tensor([
                "".join(plates.CLASS_CHARS[v] for v in target) in focus
                for target in y.tolist()
            ])
            if mask.any():
                focus_correct += matches[mask].sum(0).numpy()
                focus_exact += int(matches[mask].all(1).sum())
                focus_total += int(mask.sum())
    model.train()
    return {
        "allExact": exact / count,
        "positions": (correct / count).tolist(),
        "focusExact": focus_exact / max(1, focus_total),
        "focusPositions": (focus_correct / max(1, focus_total)).tolist(),
        "n": count,
        "focusN": focus_total,
    }


def evaluate_examples(model, examples: list[tuple[np.ndarray, list[int]]], device) -> dict:
    import torch

    if not examples:
        return {"exact": 0, "positions": [0, 0, 0], "n": 0}
    model.eval()
    with torch.no_grad():
        x = torch.from_numpy(np.stack([row[0] for row in examples])).unsqueeze(1)
        logits = model(x.to(device).float() / 255).cpu()
        expected = torch.tensor([row[1] for row in examples])
        predicted = torch.stack(
            [logits[:, i * 21:(i + 1) * 21].argmax(1) for i in range(3)], 1
        )
        matches = predicted == expected
    model.train()
    return {
        "exact": float(matches.all(1).float().mean()),
        "positions": matches.float().mean(0).tolist(),
        "n": len(examples),
    }


def train(args) -> None:
    import torch
    import torch.nn.functional as F

    random.seed(args.seed)
    np.random.seed(args.seed)
    torch.manual_seed(args.seed)
    if torch.cuda.is_available():
        torch.cuda.manual_seed_all(args.seed)
    focus = tuple(args.focus)
    real = load_real_samples(args.real_manifest) if args.real_manifest else []
    cache = load_real_cache(args.real_cache, "train") if args.real_cache else {}
    model, data = build_model(args.weights)
    with torch.no_grad():
        probes = torch.from_numpy(data["probes"].transpose(0, 3, 1, 2)).float()
        error = float((model(probes) - torch.from_numpy(data["probe_logits"])).abs().max())
    if error > 2e-4:
        raise SystemExit(f"TFLite reconstruction drift: {error}")
    if args.initial_checkpoint:
        model.load_state_dict(torch.load(args.initial_checkpoint, map_location="cpu", weights_only=True))
    if args.verify_only:
        print(json.dumps({"reconstructionMaxError": error}))
        return
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    model.to(device).train()
    before = evaluate(model, 911, focus, args.evaluate, device)
    real_before = evaluate_examples(model, real, device)
    optimizer = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=1e-5)
    scheduler = torch.optim.lr_scheduler.CosineAnnealingLR(optimizer, args.steps, eta_min=args.lr / 20)
    rng = random.Random(args.seed)
    history = []
    for step in range(1, args.steps + 1):
        rows = []
        for _ in range(args.batch):
            choice = rng.random()
            if real and choice < args.real_share:
                rows.append(augment_real(rng, real))
            elif cache and choice < args.real_share + args.cache_share:
                rows.append(
                    augment_cache(rng, cache, focus, args.focus_cache_share)
                )
            else:
                rows.append(sample(rng, focus))
        x = torch.from_numpy(np.stack([r[0] for r in rows])).unsqueeze(1).to(device).float() / 255
        y = torch.tensor([r[1] for r in rows], device=device)
        logits = model(x)
        loss = sum(F.cross_entropy(logits[:, i * 21:(i + 1) * 21], y[:, i], label_smoothing=.02) for i in range(3))
        optimizer.zero_grad(set_to_none=True)
        loss.backward()
        optimizer.step()
        scheduler.step()
        if step == 1 or step % 250 == 0:
            history.append({"step": step, "loss": float(loss.detach()), "lr": scheduler.get_last_lr()[0]})
            print(json.dumps(history[-1]), flush=True)
    after = evaluate(model, 911, focus, args.evaluate, device)
    real_after = evaluate_examples(model, real, device)
    args.out.mkdir(parents=True, exist_ok=True)
    torch.save(model.state_dict(), args.out / "classification-reader.pt")
    model.cpu().eval()
    torch.onnx.export(model, torch.zeros(1, 1, 64, 128), str(args.out / "classification-reader.onnx"),
                      input_names=["image"], output_names=["logits"], opset_version=17, dynamo=False)
    calibration = []
    calibration_rng = random.Random(812)
    for _ in range(256):
        calibration.append(sample(calibration_rng, focus)[0][..., None].astype(np.float32) / 255)
    np.save(args.out / "calibration.npy", np.stack(calibration))
    report = {"reconstructionMaxError": error, "focus": focus, "before": before, "after": after,
              "realBefore": real_before, "realAfter": real_after,
              "steps": args.steps, "seed": args.seed, "realSamples": len(real),
              "realShare": args.real_share if real else 0, "history": history}
    report["cacheSamples"] = {
        "total": sum(len(rows) for rows in cache.values()),
        "focus": {label: len(cache.get(label, [])) for label in focus},
        "labels": len(cache),
    }
    report["cacheShare"] = args.cache_share if cache else 0
    (args.out / "metrics.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False, indent=2))


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--extract", type=Path, help="production classification TFLite to extract")
    parser.add_argument("--weights", type=Path, required=True, help="NPZ created by --extract")
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--focus", nargs="+", default=["341", "541", "581", "535", "551"])
    parser.add_argument("--steps", type=int, default=2000)
    parser.add_argument("--batch", type=int, default=192)
    parser.add_argument("--lr", type=float, default=8e-5)
    parser.add_argument("--seed", type=int, default=20261203)
    parser.add_argument("--evaluate", type=int, default=2000)
    parser.add_argument("--verify-only", action="store_true")
    parser.add_argument("--real-manifest", type=Path)
    parser.add_argument("--initial-checkpoint", type=Path)
    parser.add_argument("--real-share", type=float, default=.35)
    parser.add_argument("--real-cache", type=Path)
    parser.add_argument("--cache-share", type=float, default=.35)
    parser.add_argument("--focus-cache-share", type=float, default=.5)
    args = parser.parse_args()
    if args.extract:
        extract_tflite(args.extract, args.weights)
    else:
        train(args)


if __name__ == "__main__":
    main()
