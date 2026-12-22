# SPDX-License-Identifier: AGPL-3.0-only
"""Audit a --paced --continuity trace. No audio is synthesized, padded or written.

Use the original source slot numbers even if capture skips several questions.
A clip is only an offline transcript when the post-reopen checksum check ran.
"""
import argparse
import csv
import json
import re
from collections import Counter
from pathlib import Path


def audit(folder):
    def load(name):
        return json.loads((folder / name).read_text())

    delivery = load("qa-injection.json")
    data = load("qa-continuity.json")
    loops, remainder = divmod(delivery["sourceMs"] - 1500, 5000)
    assert delivery["paced"] and remainder == 0 and loops > 0
    assert delivery["expectedPackets"] == 75 + loops * 250
    checks = {(r["turn"], r["stage"]): r for r in data["checks"]}
    assert len(checks) == len(data["checks"]) == 2 * loops
    assert sum(data["parts"]) == data["saved"]
    assert len(data["parts"]) == len(data["decodedSamples"])
    clock = 0
    boundaries = []
    for part, decoded in zip(data["parts"], data["decodedSamples"]):
        assert 0 < part <= 480000 and 0 <= decoded - part <= 8192
        boundaries.append((clock, clock + part))
        clock += part

    file = folder / "qa-locations.json"
    locations = load(file.name) if file.exists() and file.stat().st_size else None
    clips = data["clips"]
    if locations is not None:
        assert len(locations) == len(clips)
        for position, clip in zip(locations, clips):
            assert position["from"] // 16 == clip["sentFrom"]
            assert position["until"] // 16 == clip["sentUntil"]
    log = folder.with_name(folder.name + "-android.log")
    verified = False
    if log.is_file():
        # Device logs can include earlier tests. Ignore verification before this
        # run's decoder summary, even if the previous run had identical counts.
        messages = log.read_text().rsplit("CueContinuity: decodedMs=", 1)
        records = re.findall(r"verifiedTurns=(\d+) calls=(\d+) archives=1 parts=(\d+) samples=(\d+)",
                             messages[-1] if len(messages) == 2 else "")
        verified = bool(loops > 8 and records and list(map(int, records[-1])) ==
                        [len(clips), len(clips), len(boundaries), data["saved"]])
    # Diagnostic only. Count energy on fixed capture-clock windows, without any
    # search for a new correlation peak. Exact silence comes only from AudioRecord
    # zero-run telemetry, not rounded RMS. These flags do not change ingress scores.
    silence = {(r["at"] - r["zeros"], r["at"]) for r in data["recoveries"]
               if r["reason"] == "DIGITAL_SILENCE"}
    silence.update((q["start"], q["end"]) for q in data.get("quiet", []) if q["zero"])
    times = delivery.get("packetTimes", [])
    if times:
        assert all(a <= b for a, b in zip(times, times[1:]))
        assert len(times) == delivery["submittedPackets"]
    used = set()
    rows = []
    for i in range(loops):
        mic = checks[i + 1, "input"]
        aac = checks[i + 1, "decoded"]
        source = 1000 + i * 5000
        first = 50 + i * 250
        packets = max(0, min(delivery["submittedPackets"] - first, 250))
        # Preserve both clocks. The bounded alignment in ingress.compare_repetitions
        # is a measurement, never a replacement for an absent source slot.
        observed = None
        if mic["aligned"]:
            observed = source - 400 + mic.get("clockOffsetMs", 0) + mic["lagMs"]
        matches = [] if observed is None else [
            j for j, clip in enumerate(clips)
            if clip["sentFrom"] <= observed + mic["sourceMs"] // 2 < clip["sentUntil"]
        ]
        index = matches[0] if len(matches) == 1 and matches[0] not in used else None
        if index is not None:
            used.add(index)
        clip = clips[index] if index is not None else None
        pos = locations[index] if locations is not None and index is not None else None
        begin = pos["from"] if pos else clip["sentFrom"] * 16 if clip else None
        end = pos["until"] if pos else clip["sentUntil"] * 16 if clip else None
        parts = [j + 1 for j, (a, b) in enumerate(boundaries)
                 if begin is not None and begin < b and end > a]
        shape = mic.get("levelCorrelation")
        captured = bool(mic["aligned"] and -200 <= mic["lagMs"] <= 1560
                        and mic["lostInputMs"] == 0 and (loops <= 8 or (shape or 0) >= 0.8))
        fixed = source * 16
        stop = fixed + mic["sourceMs"] * 16
        zero_ms = max((max(0, min(stop, b) - max(fixed, a)) // 16
                       for a, b in silence), default=0)
        levels = data["input"][fixed // 640:stop // 640]
        high_ms = sum(rms >= 24000 for rms in levels) * 40
        if mic["passed"]:
            diagnostic = "matched"
        elif zero_ms:
            diagnostic = "reported-zero-overlap"
        elif high_ms:
            diagnostic = "high-energy-unverified"
        elif captured:
            diagnostic = "vad-loss"
        else:
            diagnostic = "unresolved"
        rows.append(dict(
            slot=i + 1, sourceMs=source, firstPacket=first, submitted=packets,
            firstSubmittedMs=times[first] if first < len(times) else None,
            observedMs=observed, offsetMs=observed - source if observed is not None else None,
            clockOffsetMs=mic.get("clockOffsetMs"), lagMs=mic.get("lagMs"),
            diagnostic=diagnostic, fixedZeroMs=zero_ms, fixedHighRmsMs=high_ms,
            captured=captured, vadCovered=mic["passed"],
            lostMicMs=mic.get("lostInputMs"), lostVadMs=mic.get("lostDecoderMs"),
            clip=index + 1 if index is not None else None, startSample=begin, endSample=end,
            parts="|".join(map(str, parts)), encoded=bool(parts and 0 <= begin < end <= clock),
            decoded=aac["passed"], micShape=shape, aacShape=aac.get("levelCorrelation"),
            offlineChecksum=bool(clip) if verified else None, located=pos["located"] if pos else None,
        ))
    with (folder / "slots.csv").open("w", newline="") as out:
        writer = csv.DictWriter(out, fieldnames=rows[0].keys())
        writer.writeheader()
        writer.writerows(rows)
    # Repetitions have no watermark. A complete run also needs distinct, ordered
    # saved clips, bounded local spacing and continuous submission from packet 0.
    steps = [b["observedMs"] - a["observedMs"] for a, b in zip(rows, rows[1:])
             if a["observedMs"] is not None and b["observedMs"] is not None]
    ordered = (len(clips) == loops and all(row["slot"] == row["clip"] for row in rows))
    continuous = (ordered and len(steps) == loops - 1 and
                  all(4800 <= step <= 5200 for step in steps) and
                  delivery["submittedPackets"] == delivery["expectedPackets"] and
                  delivery["injectionError"] is None)
    summary = dict(
        orderedClips=ordered, continuousClock=continuous,
        minStepMs=min(steps, default=None), maxStepMs=max(steps, default=None),
        initialOffsetMs=rows[0]["offsetMs"], finalOffsetMs=rows[-1]["offsetMs"],
        slots=loops, packets=delivery["submittedPackets"], rpc=delivery["injectionError"],
        maxIntervalMs=delivery["maxPacketIntervalMs"], read=data["read"], saved=clock,
        decodedRaw=sum(data["decodedSamples"]), parts=len(boundaries),
        clips=len(clips), unmatchedClips=len(clips) - len(used), verified=verified,
        recoveries=data["recoveries"], quiet=data.get("quiet"), health=data["health"],
        tail=rows[-1], diagnostics=Counter(row["diagnostic"] for row in rows),
        flowControlled=delivery["flowControlled"], injectionMs=delivery["injectionMs"],
        sourceMs=delivery["sourceMs"],
    )
    for stage in ("captured", "vadCovered", "encoded", "decoded", "offlineChecksum", "located"):
        tested = [r for r in rows if r[stage] is not None]
        summary[stage] = dict(passed=sum(r[stage] for r in tested), measured=len(tested),
                              failed=[r["slot"] for r in tested if not r[stage]])
    (folder / "summary.json").write_text(json.dumps(summary, indent=2))
    return summary


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    print(json.dumps(audit(parser.parse_args().folder)))
