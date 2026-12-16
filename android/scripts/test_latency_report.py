# SPDX-License-Identifier: AGPL-3.0-only
import json
import unittest

from latency_report import MARK, PARTS, distribution, read, summarize


def row(turn=1):
    return {
        "turn": turn, "result": "PLAYED", "decision": "REPLY",
        "latency": {"ttsPath": "live", "asrOverlapMs": 510},
        "timings": {"asrStartMs": -110, "ttsSubmitMs": 1000, "ttsRequestMs": 1008,
                    "ttsFirstPacketMs": 1950, "audioReadyMs": 1970, "ttsFirstWriteMs": 1972,
                    "ttsStartMs": 2000, "ttsFinishedMs": 4500},
    }


class LatencyReportTest(unittest.TestCase):
    def test_nearest_rank_keeps_zero_and_excludes_non_clock_values(self):
        self.assertEqual({"n": 0}, distribution([None, False, "3", -1, 3.1]))
        self.assertEqual({"n": 20, "median": 9.5, "p95": 18}, distribution(range(20)))

    def test_counts_missing_failures_and_replies_before_submission(self):
        turns = [row(i) for i in range(1, 7)]
        turns[1]["result"] = "EXPIRED"
        del turns[2]["timings"]["ttsFinishedMs"]
        turns[3]["timings"]["ttsStartMs"] = 999
        turns[4]["timings"] = {}
        turns[5].update(result="ALREADY_PLAYING", timings={})
        report = summarize(*read(json.dumps({"turns": turns})))
        self.assertEqual(6, report["turns"])
        self.assertEqual(2, report["withoutSubmission"])
        self.assertEqual(1, report["replyWithoutSubmission"])
        live = report["paths"]["live"]
        self.assertEqual(4, live["submitted"])
        self.assertEqual(1, live["unfinished"])
        self.assertEqual(2, live["missingOrInvalid"])
        self.assertEqual(1, live["measured"])
        self.assertEqual(1, live["headWithin2s"])
        self.assertEqual(510, live["intervals"]["asrOverlapMs"]["median"])

    def test_fixture_is_not_a_detector_or_acoustic_measurement(self):
        lines = []
        for i, path in enumerate(("live", "prepared", "session", "bundled")):
            sample = row(i + 1)
            sample["latency"]["ttsPath"] = path
            sample.update(expected=path, round=1, starts=1, calls=int(path == "live"),
                          assetReads=int(path == "bundled"), staleReadMs=300 if i == 0 else 0)
            lines.append(MARK + json.dumps(sample) + "\n")
        log = "runner\n" + "".join(lines) + "OK (1 test)\n"
        result = summarize(*read(log))
        self.assertEqual("syntheticSubmitToPlaybackHead", result["clock"])
        self.assertEqual(300, result["fixture"]["heldReadMs"]["median"])
        self.assertEqual(1, result["fixture"]["rounds"])
        self.assertEqual(4, result["fixture"]["starts"])
        self.assertEqual(1, result["fixture"]["streamCalls"])
        self.assertEqual(1, result["fixture"]["assetReads"])
        with self.assertRaises(ValueError):
            read(log.replace(lines[2], ""))
        with self.assertRaises(ValueError):
            read(log.replace('"expected": "live"', '"expected": "bundled"'))
        self.assertNotIn("headWithin2s", result["overall"])
        self.assertNotIn("detectorEndToHeadMs", result["overall"])
        times = result["paths"]["live"]["intervals"]
        for field, value in {"submitToAudioMs": 970, "requestToPacketMs": 942,
                             "packetToAudioMs": 20, "audioToWriteMs": 2,
                             "writeToHeadMs": 28, "submitToHeadMs": 1000}.items():
            self.assertEqual(value, times[field]["median"])

    def test_incomplete_or_combined_instrumentation_is_rejected(self):
        line = MARK + json.dumps(row()) + "\n"
        for data in ("", "{}", line, line + "FAILURES!!!", line * 2 + "OK (1 test)",
                     '{"turns":[{"turn":false}]}', '{"turns":[[]]}'):
            with self.assertRaises(ValueError):
                read(data)

    def test_whitelist_and_transport_attempt_evidence(self):
        turns = [row(i) for i in range(3)]
        for number, sample in enumerate(turns):
            sample["latency"].update(ttsPath="private", private=30)
            sample["transport"] = {
                "private": {"waitMs": 123}, "tts": {"private": "private", "waitMs": number}
            }
        turns[0]["transport"]["tts"]["connectAttempted"] = True
        turns[1]["transport"]["tts"]["connectAttempted"] = False
        turns[2]["result"] = "SYNTHESIS_FAILED"
        turns[2]["transport"]["tts"]["callFailed"] = True
        result = summarize(turns, False)
        self.assertNotIn("private", json.dumps(result))
        self.assertEqual(3, result["paths"]["unknown"]["submitted"])
        wire = result["transportAllTurns"]["tts"]
        self.assertEqual(3, wire["observed"])
        self.assertEqual(1, wire["failedCalls"])
        self.assertEqual(1, wire["connectAttempted"])
        self.assertEqual(1, wire["acquiredWithoutConnect"])
        self.assertEqual(3, wire["intervals"]["waitMs"]["n"])

    def test_no_additive_breakdown_from_missing_or_inconsistent_fields(self):
        turns = [row(i) for i in range(3)]
        for sample in turns:
            sample["latency"]["criticalPath"] = dict(zip(PARTS, (400, 250, 350, 8, 962, 2, 28)))
        turns[1]["latency"]["criticalPath"]["vadMs"] = 401
        del turns[2]["latency"]["criticalPath"]["audioToWriteMs"]
        parts = summarize(turns, False)["overall"]["criticalPath"]
        self.assertEqual(1, parts["vadMs"]["n"])
        self.assertEqual(400, parts["vadMs"]["median"])


if __name__ == "__main__":
    unittest.main()
