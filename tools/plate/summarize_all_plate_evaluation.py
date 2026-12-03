#!/usr/bin/env python3
"""Summarize broad plate-recognition scans and labelled field-reader checks.

Unlabelled video scans measure coverage/fill rate, not correctness.  Labelled
candidate crops are reported separately so the two denominators cannot be
mistaken for one another.
"""

from __future__ import annotations

import argparse
import json
from collections import Counter, defaultdict
from pathlib import Path
from typing import Any, Iterable


FIELDS = ("number", "region", "class", "kana")
WIDTH_BANDS = ((0, 40, "lt40"), (40, 60, "40to59"), (60, 90, "60to89"), (90, 10**9, "ge90"))


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser()
    parser.add_argument("--scan", type=Path, nargs="+", required=True)
    parser.add_argument("--baseline-scan", type=Path, nargs="*", default=[])
    parser.add_argument("--candidate-scored", type=Path)
    parser.add_argument("--candidate-labels", type=Path)
    parser.add_argument("--window-scored", type=Path)
    parser.add_argument("--window-labels", type=Path)
    parser.add_argument("--p100-frame-scored", type=Path)
    parser.add_argument("--h82-frame-scored", type=Path)
    parser.add_argument("--drive-crop-scored", type=Path)
    parser.add_argument("--class-photo-validation", type=Path)
    parser.add_argument("--kana-photo-validation", type=Path)
    parser.add_argument("--p100-replay", type=Path)
    parser.add_argument("--h82-replay", type=Path)
    parser.add_argument("--p100-metrics", type=Path)
    parser.add_argument("--out", type=Path, required=True)
    return parser.parse_args()


def ratio(numerator: int, denominator: int) -> float | None:
    return numerator / denominator if denominator else None


def field_counts(readings: Iterable[dict[str, Any]]) -> dict[str, Any]:
    rows = list(readings)
    counts = {field: sum(bool(row.get(field)) for row in rows) for field in FIELDS}
    counts["anyDetail"] = sum(any(row.get(field) for field in FIELDS[1:]) for row in rows)
    counts["complete"] = sum(all(row.get(field) for field in FIELDS) for row in rows)
    denominator = len(rows)
    return {
        "denominator": denominator,
        "counts": counts,
        "rates": {name: ratio(value, denominator) for name, value in counts.items()},
    }


def load_jsonl(paths: Iterable[Path]) -> list[dict[str, Any]]:
    rows: list[dict[str, Any]] = []
    for path in paths:
        with path.open(encoding="utf-8") as source:
            for line_number, line in enumerate(source, 1):
                if not line.strip():
                    continue
                try:
                    rows.append(json.loads(line))
                except json.JSONDecodeError as exc:
                    raise ValueError(f"{path}:{line_number}: {exc}") from exc
    return rows


def summarize_scan(paths: Iterable[Path]) -> dict[str, Any]:
    rows = load_jsonl(paths)
    completions = [row for row in rows if row.get("complete")]
    hits = [row for row in rows if not row.get("complete")]
    plates: list[tuple[str, dict[str, Any]]] = []
    video_fields: dict[str, dict[str, bool]] = defaultdict(lambda: {field: False for field in (*FIELDS, "complete")})
    accepted_video_fields: dict[str, dict[str, bool]] = defaultdict(
        lambda: {field: False for field in (*FIELDS, "complete")}
    )
    width_readings: dict[str, list[dict[str, Any]]] = defaultdict(list)
    serial_groups: dict[tuple[str, str], list[dict[str, Any]]] = defaultdict(list)

    for row in hits:
        video = row.get("video", "")
        for plate in row.get("plates", []):
            plates.append((video, plate))
            reading = plate.get("reading") or {}
            for field in FIELDS:
                video_fields[video][field] |= bool(reading.get(field))
            video_fields[video]["complete"] |= all(reading.get(field) for field in FIELDS)
            confidence = float(reading.get("confidence", 0) or 0)
            if confidence >= 0.6:
                for field in FIELDS:
                    accepted_video_fields[video][field] |= bool(reading.get(field))
                accepted_video_fields[video]["complete"] |= all(
                    reading.get(field) for field in FIELDS
                )
            width = (plate.get("box") or [0, 0, 0, 0])[2]
            for low, high, label in WIDTH_BANDS:
                if low <= width < high:
                    width_readings[label].append(reading)
                    break
            serial = reading.get("number", "")
            if serial and confidence >= 0.6:
                serial_groups[(video, serial)].append(plate)

    readings = [(plate.get("reading") or {}) for _, plate in plates]
    accepted_readings = [
        reading for reading in readings if float(reading.get("confidence", 0) or 0) >= 0.6
    ]
    best_serial_readings = []
    repeated_best_readings = []
    repeat_sizes = Counter()
    for group in serial_groups.values():
        best = max(
            group,
            key=lambda plate: (
                sum(bool((plate.get("reading") or {}).get(field)) for field in FIELDS),
                float((plate.get("reading") or {}).get("confidence", 0) or 0),
                float(plate.get("score", 0) or 0),
            ),
        )
        best_serial_readings.append(best.get("reading") or {})
        repeat_sizes[len(group)] += 1
        if len(group) >= 2:
            repeated_best_readings.append(best.get("reading") or {})

    completion_by_name = {row.get("video", ""): row for row in completions}
    successful = [row for row in completions if not row.get("error") and row.get("samples", 0) > 0]
    errors = [row for row in completions if row.get("error")]
    videos_with_hits = set(video for video, _ in plates)
    per_video = {
        field: sum(values[field] for values in video_fields.values())
        for field in (*FIELDS, "complete")
    }
    accepted_per_video = {
        field: sum(values[field] for values in accepted_video_fields.values())
        for field in (*FIELDS, "complete")
    }
    return {
        "files": [str(path) for path in paths],
        "videos": {
            "completed": len(completion_by_name),
            "successful": len(successful),
            "errors": len(errors),
            "withDetections": len(videos_with_hits),
            "samples": sum(int(row.get("samples", 0)) for row in completions),
            "errorDetails": [
                {"video": row.get("video", ""), "error": row.get("error", "")}
                for row in errors
            ],
        },
        "rawDetections": field_counts(readings),
        "acceptedAt060": field_counts(accepted_readings),
        "hitFrames": len(hits),
        "perVideoAny": {
            "denominator": len(successful),
            "counts": per_video,
            "rates": {name: ratio(value, len(successful)) for name, value in per_video.items()},
        },
        "perVideoAcceptedAt060": {
            "denominator": len(successful),
            "counts": accepted_per_video,
            "rates": {
                name: ratio(value, len(successful)) for name, value in accepted_per_video.items()
            },
        },
        "bestPerVideoSerial": field_counts(best_serial_readings),
        "bestPerRepeatedVideoSerial": field_counts(repeated_best_readings),
        "videoSerialRepeatHistogram": dict(sorted(repeat_sizes.items())),
        "byPlateWidth": {label: field_counts(values) for label, values in width_readings.items()},
    }


def _threshold_metrics(items: list[tuple[str, str, float]], threshold: float) -> dict[str, Any]:
    accepted = [(expected, predicted) for expected, predicted, confidence in items if confidence >= threshold]
    correct = sum(expected == predicted for expected, predicted in accepted)
    wrong = len(accepted) - correct
    total = len(items)
    return {
        "denominator": total,
        "accepted": len(accepted),
        "correct": correct,
        "wrong": wrong,
        "empty": total - len(accepted),
        "precision": ratio(correct, len(accepted)),
        "recall": ratio(correct, total),
    }


def summarize_labelled(scored_path: Path, labels_path: Path) -> dict[str, Any]:
    scored = json.loads(scored_path.read_text(encoding="utf-8"))
    labels_document = json.loads(labels_path.read_text(encoding="utf-8"))
    labels = {row["id"]: row for row in labels_document["samples"]}
    by_id = {row["id"]: row for row in scored}
    result: dict[str, Any] = {
        "labelRows": len(labels),
        "matchedRows": len(labels.keys() & by_id.keys()),
    }
    field_map = {
        "class": ("classification", "candidateClass"),
        "kana": ("kana", "candidateKana"),
    }
    for output_field, (label_field, prediction_field) in field_map.items():
        items = []
        series: dict[str, list[tuple[str, str, float]]] = defaultdict(list)
        for sample_id, label in labels.items():
            if label_field not in label or sample_id not in by_id:
                continue
            row = by_id[sample_id]
            prediction = row.get(prediction_field) or {}
            item = (
                str(label[label_field]),
                str(prediction.get("value", "")),
                float(prediction.get("confidence", 0) or 0),
            )
            items.append(item)
            series[str(row.get("anchor", sample_id))].append(item)
        raw_correct = sum(expected == predicted for expected, predicted, _ in items)
        thresholds = {
            f"{threshold:.2f}": _threshold_metrics(items, threshold)
            for threshold in (0.8, 0.9, 0.92, 0.94, 0.98)
        }
        best_series = []
        for group in series.values():
            expected_values = Counter(item[0] for item in group)
            expected = expected_values.most_common(1)[0][0]
            _, predicted, confidence = max(group, key=lambda item: item[2])
            best_series.append((expected, predicted, confidence))
        result[output_field] = {
            "raw": {
                "denominator": len(items),
                "correct": raw_correct,
                "wrong": len(items) - raw_correct,
                "accuracy": ratio(raw_correct, len(items)),
            },
            "thresholds": thresholds,
            "bestPerSeriesAt092": _threshold_metrics(best_series, 0.92),
            "series": len(best_series),
        }
    return result


def summarize_unlabelled_field_scores(scored_path: Path) -> dict[str, Any]:
    """Report field-reader coverage only; predictions have no truth labels."""
    rows = json.loads(scored_path.read_text(encoding="utf-8"))
    result: dict[str, Any] = {
        "frames": len(rows),
        "series": len({str(row.get("anchor", row["id"])) for row in rows}),
    }
    for name, prediction_field in (("class", "candidateClass"), ("kana", "candidateKana")):
        confidences = [float((row.get(prediction_field) or {}).get("confidence", 0) or 0) for row in rows]
        best_by_series: dict[str, float] = {}
        for row, confidence in zip(rows, confidences):
            anchor = str(row.get("anchor", row["id"]))
            best_by_series[anchor] = max(best_by_series.get(anchor, 0), confidence)
        result[name] = {
            "acceptedFrames": {
                f"{threshold:.2f}": sum(confidence >= threshold for confidence in confidences)
                for threshold in (0.8, 0.9, 0.92, 0.94, 0.98)
            },
            "seriesWithAcceptedFrame": {
                f"{threshold:.2f}": sum(confidence >= threshold for confidence in best_by_series.values())
                for threshold in (0.8, 0.9, 0.92, 0.94, 0.98)
            },
        }
    return result


def box_iou(left: list[int], right: list[int]) -> float:
    lx1, ly1, lw, lh = left
    rx1, ry1, rw, rh = right
    lx2, ly2, rx2, ry2 = lx1 + lw, ly1 + lh, rx1 + rw, ry1 + rh
    intersection = max(0, min(lx2, rx2) - max(lx1, rx1)) * max(
        0, min(ly2, ry2) - max(ly1, ry1)
    )
    union = lw * lh + rw * rh - intersection
    return intersection / union if union else 0


def summarize_sequence_replay(path: Path) -> dict[str, Any]:
    rows = load_jsonl([path])
    matched_readings = []
    accepted_readings = []
    series_best = []
    detected_frames = 0
    total_frames = 0
    extra_detections = 0
    for row in rows:
        best = None
        for frame, reply in zip(row.get("frames", []), row.get("replies", [])):
            total_frames += 1
            plates = reply.get("plates", [])
            target_box = frame["box"]
            matches = [(box_iou(target_box, plate.get("box", [0, 0, 0, 0])), plate) for plate in plates]
            overlap, plate = max(matches, default=(0, None), key=lambda item: item[0])
            extra_detections += sum(box_iou(target_box, candidate.get("box", [0, 0, 0, 0])) < 0.3 for candidate in plates)
            if plate is None or overlap < 0.3:
                continue
            detected_frames += 1
            reading = plate.get("reading") or {}
            matched_readings.append(reading)
            if float(reading.get("confidence", 0) or 0) >= 0.6:
                accepted_readings.append(reading)
                candidate = (reading, plate)
                if best is None or (
                    sum(bool(reading.get(field)) for field in FIELDS),
                    float(reading.get("confidence", 0) or 0),
                ) > (
                    sum(bool(best[0].get(field)) for field in FIELDS),
                    float(best[0].get("confidence", 0) or 0),
                ):
                    best = candidate
        if best is not None:
            series_best.append(best[0])
    return {
        "series": len(rows),
        "frames": total_frames,
        "detectedFrames": detected_frames,
        "detectionRate": ratio(detected_frames, total_frames),
        "extraDetections": extra_detections,
        "matchedDetections": field_counts(matched_readings),
        "acceptedAt060": field_counts(accepted_readings),
        "bestAcceptedPerSeries": field_counts(series_best),
    }


def main() -> None:
    args = parse_args()
    output: dict[str, Any] = {"currentScan": summarize_scan(args.scan)}
    if args.baseline_scan:
        output["baselineScan"] = summarize_scan(args.baseline_scan)
    if args.candidate_scored and args.candidate_labels:
        output["labelledDevelopmentCandidates"] = summarize_labelled(
            args.candidate_scored, args.candidate_labels
        )
    if args.window_scored and args.window_labels:
        output["labelledDevelopmentWindows"] = summarize_labelled(
            args.window_scored, args.window_labels
        )
    if args.p100_frame_scored:
        output["p100FieldReaderCoverage"] = summarize_unlabelled_field_scores(
            args.p100_frame_scored
        )
    if args.h82_frame_scored:
        output["h82FieldReaderCoverage"] = summarize_unlabelled_field_scores(
            args.h82_frame_scored
        )
    if args.drive_crop_scored:
        output["driveDevelopmentCropCoverage"] = summarize_unlabelled_field_scores(
            args.drive_crop_scored
        )
    if args.class_photo_validation:
        output["classificationPhotoValidation"] = json.loads(
            args.class_photo_validation.read_text(encoding="utf-8")
        )
    if args.kana_photo_validation:
        output["kanaPhotoValidation"] = json.loads(
            args.kana_photo_validation.read_text(encoding="utf-8")
        )
    if args.p100_replay:
        output["p100CurrentHostReplay"] = summarize_sequence_replay(args.p100_replay)
    if args.h82_replay:
        output["h82CurrentHostReplay"] = summarize_sequence_replay(args.h82_replay)
    if args.p100_metrics:
        output["independentP100"] = json.loads(args.p100_metrics.read_text(encoding="utf-8"))
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(output, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
