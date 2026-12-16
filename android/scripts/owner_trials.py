# SPDX-License-Identifier: AGPL-3.0-only
"""Create blank, anonymous shadow-test sheets or score an independently frozen batch.

Supply IDs only. Keep audio, real names and the ID mapping outside the repository.
Include all enrollment and calibration IDs in excluded.csv before freezing the set.
"""
import argparse
import csv
import json
import math
from collections import Counter, defaultdict
from pathlib import Path


def slots():
    for i in range(360):
        speaker = "owner" if i < 100 else f"other{i // 20 - 4}" if i < 300 else "filter"
        environment = (["quiet", "noise"][i % 2] if i < 300
                       else ["short", "overlap", "echo"][(i - 300) // 20])
        yield dict(slot=str(i + 1), speaker=speaker, environment=environment,
                   distance=["near", "far"][i // 2 % 2], turn=["first", "later"][i // 4 % 2])


def pairs():
    for i in range(30):
        yield dict(pair=str(i + 1), order=["off-on", "on-off"][i % 2])


def init(folder):
    folder.mkdir(parents=True, exist_ok=True)
    for name, rows, extra in [
        ("samples", list(slots()), "clip session sentence frozen actual timeout ms entered_learning false_play"),
        ("pairs", list(pairs()), "input frozen off_ms on_ms off_gaps on_gaps off_requests on_requests peak_mb heat_c"),
        ("excluded", [{}], "clip session sentence"),
    ]:
        with (folder / (name + ".csv")).open("x", newline="") as out:
            writer = csv.DictWriter(out, list(rows[0]) + extra.split())
            writer.writeheader()
            writer.writerows(rows)


def percentile(values, q=0.95):
    return sorted(values)[math.ceil(len(values) * q) - 1]


def validate(ok, why):
    if not ok:
        raise ValueError(why)


def score(folder):
    def read(name):
        with (folder / (name + ".csv")).open(encoding="utf-8-sig") as stream:
            rows = list(csv.DictReader(stream))
        validate(rows and all(all(str(v or "").strip() for v in r.values()) for r in rows),
                 f"{name}: incomplete batch")
        return rows

    samples, switches, excluded = map(read, ("samples", "pairs", "excluded"))
    for rows, spec in [(samples, list(slots())), (switches, list(pairs()))]:
        validate(len(rows) == len(spec) and all(r.items() >= s.items() for r, s in zip(rows, spec)),
                 "missing or changed slot")
    validate(len({r["frozen"] for r in samples + switches}) == 1, "model/device changed")
    for key in ["clip", "session", "sentence"]:
        validate(not {r[key] for r in samples}.intersection(r[key] for r in excluded),
                 f"calibration/enrollment overlap: {key}")
    validate(len({r["clip"] for r in samples}) == 360 and len({r["input"] for r in switches}) == 30,
             "reused input")

    def number(row, key):
        x = float(row[key])
        validate(math.isfinite(x) and x >= 0, key)
        return x

    groups = defaultdict(Counter)
    totals = defaultdict(Counter)
    timeouts = 0
    durations = []
    safe = True
    for r in samples:
        kind = r["speaker"]
        for key in ("timeout", "entered_learning", "false_play"):
            validate(r[key] in ("0", "1"), key)
        result = "UNKNOWN" if r["timeout"] == "1" else r["actual"]
        validate(result in ("SELF", "OTHER", "UNKNOWN", "FILTERED", "MISSED"), "actual")
        groups[kind + "/" + r["environment"]][result] += 1
        totals["other" if kind.startswith("other") else kind][result] += 1
        safe &= r["entered_learning"] == r["false_play"] == "0" and result != "MISSED"
        durations.append(number(r, "ms"))
        timeouts += int(r["timeout"])
    delays = []
    for r in switches:
        delays.append(number(r, "on_ms") - number(r, "off_ms"))
        for metric in ["gaps", "requests"]:
            safe &= number(r, "on_" + metric) <= number(r, "off_" + metric)
    qualified = (safe and totals["owner"]["SELF"] >= 90 and totals["other"]["SELF"] <= 2
                 and totals["other"]["OTHER"] >= 160 and percentile(delays) <= 100
                 and all(groups["owner/" + env]["SELF"] >= 40 for env in ["quiet", "noise"])
                 and totals["filter"]["UNKNOWN"] + totals["filter"]["FILTERED"] == 60)
    return dict(within_targets=qualified, groups=groups, totals=totals, timeout_rate=timeouts / 360,
                p50_ms=percentile(durations, 0.5), p95_ms=percentile(durations),
                paired_p95_ms=percentile(delays), peak_mb=max(number(r, "peak_mb") for r in switches),
                heat_c=max(number(r, "heat_c") for r in switches))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["init", "score"])
    parser.add_argument("folder", type=Path)
    args = parser.parse_args()
    if args.action == "init":
        init(args.folder)
    else:
        print(json.dumps(score(args.folder), indent=2))
