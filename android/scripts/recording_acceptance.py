# SPDX-License-Identifier: AGPL-3.0-only
"""Check a complete offline recording run without changing its original scores."""
import argparse
import json
import re
from pathlib import Path

STAGES = ("captured", "vadCovered", "encoded", "decoded", "offlineChecksum", "located")
SCENARIOS = {"lock": 10, "fault": 10, "soak": 360}


def check(folder, scenario, lab):
    def load(name):
        return json.loads((folder / name).read_text())

    count = SCENARIOS[scenario]
    summary = load("summary.json")
    delivery = load("qa-injection.json")
    report = (folder / "instrumentation.txt").read_text()
    hal = folder.with_name(folder.name + "-hal.log").read_text()
    errors = []

    def require(condition, message):
        if not condition:
            errors.append(message)

    require(delivery["paced"] and delivery["flowControlled"] and not delivery["steadyHum"]
            and not delivery["attachEarly"] and delivery["prefixMs"] == 0, "injection mode")
    require(delivery["injectionError"] is None and
            delivery["submittedPackets"] == delivery["expectedPackets"] == 75 + 250 * count
            and delivery["sourceMs"] == 1500 + 5000 * count
            and delivery["injectionMs"] >= delivery["sourceMs"] - 100, "incomplete or accelerated source")
    require(summary["slots"] == count and summary["read"] == summary["saved"]
            and summary["verified"], "capture and reopened archive")
    require(summary["tail"]["located"] and summary["tail"]["decoded"], "last slot")
    # Older aggregate logcat exports can contain unrelated runs. Don't count
    # those lines as this recording's failures or accept a truncated trace.
    if ("AudioFlinger" not in hal or hal.count("CueContinuity: verifiedTurns=") != 1
            or f"parts={summary['parts']} samples={summary['saved']}" not in hal):
        raise ValueError("need a run-specific AudioFlinger and archive log")
    io_errors = len(re.findall(r"pcm_(?:readi|open) failed", hal))
    require(io_errors == 0, "HAL I/O")
    if lab:
        require("NativeContinuityTest:" in report and
                re.search(r"REVIEW_PREEMPTED stopMs=\d+ micReadyMs=\d+ before=1 inMeeting=0\b", report),
                "native review preemption")
    else:
        require("AudioContinuityTest:" in report and "REVIEW_PREEMPTED" not in report,
                "ordinary suite")
    if scenario == "lock":
        meta = folder.with_name(folder.name + ".meta").read_text()
        require("mWakefulness=Asleep" in meta and "mIsShowing=true" in meta
                and "SCREEN_STATE_OFF" in meta and
                0 <= hal.find("Going to sleep") < hal.find("Waking up from Asleep"), "keyguard and wake")

    quiet = [q for q in summary["quiet"] if q["zero"]]
    privacy = []
    flinger_while_muted = []
    if scenario == "fault":
        # Logcat has a wall clock. The app reports reopens on the sample
        # clock. Keep these separate: thread readiness isn't the decision time.
        extra = folder.with_name(folder.name + "-privacy.log")
        events = hal if "MicrophonePrivacyHandle:" in hal or not extra.exists() else extra.read_text()
        for line in events.splitlines():
            match = re.search(r"MicrophonePrivacyHandle: Microphone disabled setting: (true|false)", line)
            if match:
                muted = match[1] == "true"
                if not privacy or muted != privacy[-1]["muted"]:
                    privacy.append(dict(time=line[:18], muted=muted))
            if (privacy and privacy[-1]["muted"] and "AudioFlinger:" in line
                    and "ready to run" in line):
                flinger_while_muted.append(line[:18])
        require([e["muted"] for e in privacy] == [True, False, True, False],
                "two system privacy cycles")
        require(not flinger_while_muted, "new audio thread during privacy block")
        # The normal continuity test MUST still fail. Check the resulting cuts separately.
        require("FAILURES!!!" in report and "java.lang.AssertionError: decodedMs=" in report
                and "Failures: 1" in report, "expected continuity failure")
        require(len(quiet) == 2, "two digital silence intervals")
        positions = load("qa-locations.json")
        require(positions and positions[-1]["located"], "missing post-fault playback")
        for q, (lo, hi) in zip(quiet, ((8, 15), (26, 31))):
            require(q["start"] <= lo * 16000 and q["end"] >= hi * 16000,
                    f"missing mute interval at {lo}s")
            require(not any(p["located"] and p["from"] < q["end"] and p["until"] > q["start"]
                            for p in positions), f"playback crosses mute at {lo}s")
        for stage in ("vadCovered", "decoded"):
            require(summary[stage]["failed"] == [2, 3, 6, 7], f"unexpected loss at {stage}")
    else:
        require(("OK (1 test)" if lab else "OK (2 tests)") in report and "FAILURES" not in report,
                "instrumentation")
        require(summary["continuousClock"] and summary["orderedClips"], "clock or slot order")
        require(not quiet and not summary["recoveries"], "silence or recorder restart")
        for stage in STAGES:
            require(summary[stage]["passed"] == summary[stage]["measured"] == count, stage)

    return dict(scenario=scenario, lab=lab, slots=count, halErrors=io_errors,
                lateReads=hal.count("pcm_readi was late"), recoveries=summary["recoveries"],
                privacy=privacy, flingerWhileMuted=flinger_while_muted, errors=errors)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("scenario", choices=SCENARIOS)
    parser.add_argument("--preempt-review", action="store_true")
    args = parser.parse_args()
    result = check(args.folder, args.scenario, args.preempt_review)
    print(json.dumps(result))
    raise SystemExit(bool(result["errors"]))
