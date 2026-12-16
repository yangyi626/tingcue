# SPDX-License-Identifier: AGPL-3.0-only
"""Summarize a diagnostics JSON or PlaybackLatencyTest log per input, in order.

No recordings, transcripts, provider data or file names are emitted. Playback-head
times are device observations only. They cannot establish audible onset, answer
quality, or the number of questions that should have triggered a reply.
"""
import argparse
import json
import statistics
from pathlib import Path


PATHS = ("live", "prepared", "session", "bundled", "unknown")
STAGES = ("earlyAsr", "asr", "verify", "isolate", "screen", "review", "cue", "tts")
WIRE = ("dnsMs", "connectMs", "tlsMs", "acquireMs", "writeMs", "waitMs",
        "headersToBodyMs", "bodyReadMs", "callMs")
INTERVALS = {
    "submitToAudioMs": ("ttsSubmitMs", "audioReadyMs"),
    "requestToPacketMs": ("ttsRequestMs", "ttsFirstPacketMs"),
    "packetToAudioMs": ("ttsFirstPacketMs", "audioReadyMs"),
    "audioToWriteMs": ("audioReadyMs", "ttsFirstWriteMs"),
    "writeToHeadMs": ("ttsFirstWriteMs", "ttsStartMs"),
    "submitToHeadMs": ("ttsSubmitMs", "ttsStartMs"),
    "playoutMs": ("ttsStartMs", "ttsFinishedMs"),
}
DETAIL = ("asrQueueMs", "asrQueueAfterVadMs", "asrWorkMs", "asrOverlapMs", "verifyMs",
          "isolationMs", "screenQueueMs", "screenWorkMs", "decisionHandoffMs", "searchMs",
          "cueQueueMs", "toFirstTextMs", "finishTextMs", "generationMs", "dispatchMs",
          "pickupWaitMs", "ttsQueueMs", "synthesisMs", "playerMs",
          "generationWaitMs", "playerWithoutGenerationWaitMs")
PARTS = ("vadMs", "asrAfterVadMs", "inputToSubmitMs", "queueAndLookupMs",
         "sourceToAudioMs", "audioToWriteMs", "writeToHeadMs")
MARK = "INSTRUMENTATION_STATUS: stream=PLAYBACK "


def numeric(value):
    return type(value) is int and value >= 0


def read(text):
    if text.lstrip().startswith("{"):
        rows = json.loads(text).get("turns")
        fixture = False
    else:
        rows = [json.loads(line[len(MARK):]) for line in text.splitlines() if line.startswith(MARK)]
        fixture = True
        if not rows or not any(line.startswith("OK (") for line in text.splitlines()):
            raise ValueError("missing or unfinished benchmark")
    if not isinstance(rows, list) or any(not isinstance(row, dict) for row in rows):
        raise ValueError("expected turn records")
    seen = set()
    for row in rows:
        turn = row.get("turn")
        if not numeric(turn) or turn in seen:
            raise ValueError("missing or duplicate turn")
        seen.add(turn)
    if fixture:
        # adb can lose individual status events even when the test completed.
        if len(rows) % 4 or [r["turn"] for r in rows] != list(range(1, len(rows) + 1)):
            raise ValueError("incomplete playback rounds")
        for i in range(0, len(rows), 4):
            batch = rows[i:i + 4]
            if (any(r.get("round") != i // 4 + 1 for r in batch) or
                    any(sum(r.get("expected") == p for r in batch) != 1 for p in PATHS[:-1])):
                raise ValueError("incomplete playback paths")
    return rows, fixture


def distribution(values):
    ordered = sorted(n for n in values if numeric(n))
    size = len(ordered)
    if not size:
        return {"n": 0}
    return {"n": size, "median": statistics.median(ordered), "p95": ordered[(95 * size - 1) // 100]}


def columns(rows, names):
    return {k: stats for k in names
            if (stats := distribution(r.get(k) for r in rows))["n"]}


def mapping(row, name):
    value = row.get(name)
    return value if isinstance(value, dict) else {}


def measured(row):
    t = mapping(row, "timings")
    clocks = [t.get(k) for k in ("ttsSubmitMs", "ttsStartMs", "ttsFinishedMs")]
    if row.get("result") != "PLAYED" or not all(map(numeric, clocks)) or clocks != sorted(clocks):
        return None
    submit, head, _ = clocks
    detail = mapping(row, "latency")
    data = {key: detail.get(key) for key in DETAIL}
    # A paired control may predate the chunk and buffer intervals.
    for key, (start, end) in INTERVALS.items():
        a, b = t.get(start), t.get(end)
        if numeric(a) and numeric(b) and submit <= a <= b:
            if end == "ttsFinishedMs" or b <= head:
                data[key] = b - a
    parts = mapping(detail, "criticalPath")
    if all(numeric(parts.get(k)) for k in PARTS) and sum(parts[k] for k in PARTS) == head:
        data["criticalPath"] = parts
    data["headMs"] = head
    return data


def group(rows, fixture):
    values = [m for r in rows if (m := measured(r)) is not None]
    complete = [m["criticalPath"] for m in values if "criticalPath" in m]
    report = {
        "submitted": len(rows),
        "unfinished": sum(row.get("result") != "PLAYED" for row in rows),
        "measured": len(values),
        "missingOrInvalid": sum(row.get("result") == "PLAYED" for row in rows) - len(values),
        "intervals": columns(values, (*DETAIL, *INTERVALS)),
        "criticalPath": columns(complete, PARTS),
    }
    if not fixture:
        report["detectorEndToHeadMs"] = distribution(m["headMs"] for m in values)
        report["headWithin2s"] = sum(m["headMs"] <= 2000 for m in values)
    return report


def summarize(rows, fixture):
    submitted = [r for r in rows if "ttsSubmitMs" in mapping(r, "timings")]
    by_path = {name: [] for name in PATHS}
    for row in submitted:
        name = mapping(row, "latency").get("ttsPath")
        by_path[name if name in PATHS else "unknown"].append(row)
    transport = {}
    for stage in STAGES:
        wire = [m for r in rows if (m := mapping(mapping(r, "transport"), stage))]
        if wire:
            transport[stage] = {
                "observed": len(wire),
                "failedCalls": sum(x.get("callFailed") is True for x in wire),
                "connectAttempted": sum(x.get("connectAttempted") is True for x in wire),
                "acquiredWithoutConnect": sum(x.get("connectAttempted") is False for x in wire),
                "intervals": columns(wire, WIRE),
            }
    result = {
        "clock": "syntheticSubmitToPlaybackHead" if fixture else "detectorEndToPlaybackHead",
        "turns": len(rows),
        "withoutSubmission": len(rows) - len(submitted),
        "replyWithoutSubmission": sum(r.get("decision") == "REPLY" and
                                      r.get("result") != "ALREADY_PLAYING" and
                                      "ttsSubmitMs" not in mapping(r, "timings") for r in rows),
        "overall": group(submitted, fixture),
        "paths": {name: group(items, fixture) for name, items in by_path.items() if items},
        "transportAllTurns": transport,
    }
    if fixture:
        def total(key):
            counts = [r.get(key) for r in rows]
            return sum(counts) if all(map(numeric, counts)) else None

        reads = rows[-1].get("assetReads")
        result["fixture"] = {
            "rounds": len(rows) // 4,
            "heldReadMs": distribution(r.get("staleReadMs") for r in rows
                                       if r.get("expected") == "live"),
            "starts": total("starts"),
            "streamCalls": total("calls"),
            "assetReads": reads if numeric(reads) else None,
        }
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", nargs="+", type=Path)
    args = parser.parse_args()
    reports = []
    for i, path in enumerate(args.input, start=1):
        try:
            reports.append(summarize(*read(path.read_text(encoding="utf-8-sig"))))
        except (OSError, ValueError, RecursionError):
            parser.error(f"input {i} is unreadable, invalid, repeated or incomplete")
    print(json.dumps(reports, indent=2))


if __name__ == "__main__":
    main()
