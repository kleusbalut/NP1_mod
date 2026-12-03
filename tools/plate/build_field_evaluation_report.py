#!/usr/bin/env python3
"""Build the private 100-plate optional-field comparison report."""

from __future__ import annotations

import argparse
import csv
import html
import json
import os
from pathlib import Path


FIELDS = ("number", "region", "class", "kana")
TARGETS = {
    "P001": {"kana": "ぬ"},
    "P004": {"kana": "ぬ"},
    "P008": {"region": "相模", "class": "535"},
    "P009": {"region": "神戸", "class": "551", "kana": "せ"},
    "P016": {"region": "相模", "class": "341", "kana": "つ"},
    "P017": {"region": "相模", "class": "541", "kana": "え"},
    "P032": {"kana": "ひ"},
    "P033": {"kana": "ぬ"},
}


def labels(path: Path) -> dict[str, dict[str, str]]:
    with path.open(encoding="utf-8", newline="") as stream:
        return {row["id"]: row for row in csv.DictReader(stream, delimiter="\t")}


def reading_key(reading: dict, order: int) -> tuple:
    return (
        sum(bool(reading.get(field, "")) for field in ("region", "class", "kana")),
        float(reading.get("confidence", 0)),
        order,
    )


def android(path: Path, truth: dict[str, dict[str, str]]) -> dict[str, dict]:
    result: dict[str, dict] = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        encounter = json.loads(line)
        plate_id = encounter["id"]
        saves = encounter.get("saves", [])
        expected_number = truth[plate_id].get("number", "")
        matching = [save for save in saves if save["reading"].get("number") == expected_number]
        # The scene can contain several cars. Associate an evaluation row only
        # with a save carrying that row's visually fixed main number; unrelated
        # saves are not counted as a wrong read of the target car.
        candidates = matching if expected_number else saves
        if not candidates:
            result[plate_id] = {"reading": {}, "photoFrame": None, "otherSaves": len(saves)}
            continue
        chosen = max(
            enumerate(candidates),
            key=lambda item: reading_key(item[1]["reading"], item[0]),
        )[1]
        result[plate_id] = {
            "reading": chosen["reading"],
            "photoFrame": chosen.get("photoFrame"),
            "otherSaves": len(saves) - len(matching) if expected_number else 0,
        }
    return result


def native(path: Path, truth: dict[str, dict[str, str]]) -> dict[str, dict]:
    raw = json.loads(path.read_text(encoding="utf-8"))
    result: dict[str, dict] = {}
    for plate_id, expected in truth.items():
        candidates = []
        for group in raw.get(plate_id, []):
            record = group.get("Record", {})
            reading = record.get("reading", {})
            candidates.append(
                {
                    "reading": reading,
                    "photoFrame": int(group.get("Frame", 0)),
                    "quality": record.get("imageQuality", 0),
                }
            )
        number = expected.get("number", "")
        matching = [item for item in candidates if item["reading"].get("number") == number]
        pool = matching if number else candidates
        if not pool:
            result[plate_id] = {"reading": {}, "photoFrame": None}
            continue
        result[plate_id] = max(
            pool,
            key=lambda item: (
                sum(bool(item["reading"].get(field, "")) for field in FIELDS),
                item["quality"],
                float(item["reading"].get("confidence", 0)),
            ),
        )
    return result


def score(truth: dict[str, dict[str, str]], actual: dict[str, dict]) -> dict:
    metrics: dict[str, dict[str, int]] = {}
    for field in FIELDS:
        rows = [
            (expected[field], actual.get(plate_id, {}).get("reading", {}).get(field, ""))
            for plate_id, expected in truth.items()
            if expected.get(field, "")
        ]
        metrics[field] = {
            "denominator": len(rows),
            "correct": sum(expected == observed for expected, observed in rows),
            "empty": sum(not observed for _, observed in rows),
            "wrong": sum(bool(observed) and expected != observed for expected, observed in rows),
        }
    complete_rows = [
        (plate_id, expected)
        for plate_id, expected in truth.items()
        if all(expected.get(field, "") for field in FIELDS)
    ]
    metrics["all"] = {
        "denominator": len(complete_rows),
        "correct": sum(
            all(
                expected[field]
                == actual.get(plate_id, {}).get("reading", {}).get(field, "")
                for field in FIELDS
            )
            for plate_id, expected in complete_rows
        ),
    }
    return metrics


def display(reading: dict) -> str:
    values = [reading.get(field, "") or "—" for field in FIELDS]
    return " / ".join(values)


def metric_table(metrics: dict[str, dict]) -> str:
    heads = (("number", "一連番号"), ("region", "地名"), ("class", "種別"), ("kana", "かな/英字"), ("all", "4項目"))
    cells = []
    for key, name in heads:
        value = metrics[key]
        cells.append(
            f"<div class='metric'><b>{html.escape(name)}</b>"
            f"<strong>{value['correct']}/{value['denominator']}</strong>"
            f"<span>空欄 {value.get('empty', '—')} / 誤読 {value.get('wrong', '—')}</span></div>"
        )
    return "".join(cells)


def field_marks(expected: dict, observed: dict) -> str:
    marks = []
    for field in FIELDS:
        if not expected.get(field, ""):
            continue
        actual = observed.get(field, "")
        status = "ok" if actual == expected[field] else "empty" if not actual else "bad"
        marks.append(f"<span class='{status}'>{field}</span>")
    return " ".join(marks)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--labels", type=Path, required=True)
    parser.add_argument("--old-android", type=Path, required=True)
    parser.add_argument("--final-android", type=Path, required=True)
    parser.add_argument("--native", type=Path, required=True)
    parser.add_argument("--crops", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--metrics-output", type=Path)
    args = parser.parse_args()

    truth = labels(args.labels)
    old = android(args.old_android, truth)
    final = android(args.final_android, truth)
    np1 = native(args.native, truth)
    metrics = {
        "oldAndroid": score(truth, old),
        "finalAndroid": score(truth, final),
        "native": score(truth, np1),
    }
    target_results = {
        plate_id: {
            "expected": expected,
            "actual": {field: final.get(plate_id, {}).get("reading", {}).get(field, "") for field in expected},
            "pass": all(
                final.get(plate_id, {}).get("reading", {}).get(field, "") == value
                for field, value in expected.items()
            ),
        }
        for plate_id, expected in TARGETS.items()
    }
    metrics["targets"] = target_results

    args.output.parent.mkdir(parents=True, exist_ok=True)
    if args.metrics_output:
        args.metrics_output.write_text(
            json.dumps(metrics, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
        )
    crop_prefix = Path(os.path.relpath(args.crops, args.output.parent)).as_posix()
    rows = []
    for plate_id, expected in truth.items():
        old_reading = old.get(plate_id, {}).get("reading", {})
        final_entry = final.get(plate_id, {})
        final_reading = final_entry.get("reading", {})
        native_reading = np1.get(plate_id, {}).get("reading", {})
        target = target_results.get(plate_id)
        target_cell = ""
        if target:
            target_cell = "<b class='target-pass'>合格</b>" if target["pass"] else "<b class='target-fail'>未達</b>"
        rows.append(
            "<tr>"
            f"<td><b>{plate_id}</b><br>{target_cell}</td>"
            f"<td><a href='{crop_prefix}/{plate_id}.png'><img loading='lazy' src='{crop_prefix}/{plate_id}.png'></a></td>"
            f"<td>{html.escape(display(expected))}</td>"
            f"<td>{html.escape(display(old_reading))}</td>"
            f"<td>{html.escape(display(final_reading))}<br>{field_marks(expected, final_reading)}"
            f"<small>代表 frame {final_entry.get('photoFrame') if final_entry.get('photoFrame') is not None else '—'}</small></td>"
            f"<td>{html.escape(display(native_reading))}</td>"
            "</tr>"
        )

    target_rows = "".join(
        f"<tr><td>{plate_id}</td><td>{html.escape(display(expected))}</td>"
        f"<td>{html.escape(display(result['actual']))}</td>"
        f"<td class='{'ok' if result['pass'] else 'bad'}'>{'合格' if result['pass'] else '未達'}</td></tr>"
        for plate_id, result in target_results.items()
        for expected in [result["expected"]]
    )
    page = f"""<!doctype html><html lang='ja'><head><meta charset='utf-8'>
<title>NP1 ナンバープレート補助項目 最終検証</title>
<style>
body{{font-family:system-ui,sans-serif;margin:24px;color:#18212f;background:#f5f7fb}} h1,h2{{color:#102a43}}
.note{{background:#fff;border-left:5px solid #2474d2;padding:12px 16px;max-width:1100px}} .metrics{{display:flex;gap:10px;flex-wrap:wrap;margin:16px 0}}
.metric{{background:#fff;border:1px solid #d9e2ec;border-radius:8px;padding:10px;min-width:135px}} .metric strong{{display:block;font-size:24px}} .metric span,small{{display:block;color:#627d98}}
table{{border-collapse:collapse;width:100%;background:#fff}} th,td{{border:1px solid #d9e2ec;padding:7px;vertical-align:top}} th{{position:sticky;top:0;background:#eaf2fb;z-index:2}}
img{{width:210px;max-height:95px;object-fit:contain;background:#111}} .ok,.target-pass{{color:#087f5b}} .bad,.target-fail{{color:#c92a2a}} .empty{{color:#7c8796}}
td span{{display:inline-block;border:1px solid currentColor;border-radius:10px;padding:1px 5px;font-size:11px}} @media(max-width:900px){{img{{width:130px}}td{{font-size:12px}}}}
</style></head><body>
<h1>ナンバープレート補助項目 最終検証</h1>
<p class='note'><b>P001–P100は最終検証専用。</b>改善作業は別のD/Hセットで行い、実装固定後に同じ700画像（100例×7フレーム）を一括再生した。分母は目視で断定できた欄のみ。場面内の別車は対象車の誤読として数えず、目視固定した一連番号で対象記録を対応付けた。</p>
<h2>最終Android</h2><div class='metrics'>{metric_table(metrics['finalAndroid'])}</div>
<h2>NP1CC</h2><div class='metrics'>{metric_table(metrics['native'])}</div>
<h2>指定8例</h2><table><thead><tr><th>ID</th><th>期待</th><th>最終Android</th><th>判定</th></tr></thead><tbody>{target_rows}</tbody></table>
<h2>100例の画像付き比較</h2>
<table><thead><tr><th>ID</th><th>検証画像</th><th>目視正解</th><th>旧Android</th><th>最終Android</th><th>NP1CC</th></tr></thead><tbody>{''.join(rows)}</tbody></table>
</body></html>"""
    args.output.write_text(page, encoding="utf-8")
    print(json.dumps(metrics, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
