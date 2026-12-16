# SPDX-License-Identifier: AGPL-3.0-only
import struct
import unittest

from ingress import compare


class SignalTests(unittest.TestCase):
    source = [0] * 10 + [1500] * 25 + [0] * 10 + [2000] * 25 + [0] * 10

    def replay(self, levels, last_ms=3200):
        # Include a host / emulator offset, with an amplified background.
        payload = b"".join(struct.pack("<h", x) * 640 for x in self.source)
        rows = [[i * 40, i * 40 + 40, x or 500, 640]
                for i, x in enumerate([0] * 5 + levels)]
        return compare(payload, {"blocks": rows, "clips": [{"sentFrom": 0, "sentUntil": last_ms}]})

    def test_a_delayed_signal_is_not_loss(self):
        data = self.replay(self.source)
        self.assertEqual(data["lagMs"], 200)
        self.assertEqual(data["lostInputMs"], 0)
        self.assertEqual(data["lostDecoderMs"], 0)

    def test_amp_noise_cannot_cover_up_a_dropped_word(self):
        levels = self.source.copy()
        levels[48:64] = [0] * 16
        data = self.replay(levels)
        self.assertGreater(data["lostInputMs"], 0)
        self.assertEqual(data["lostDecoderMs"], 0)

    def test_background_burst_followed_by_zeros_does_not_blame_the_decoder(self):
        source = b"".join(struct.pack("<h", x) * 640 for x in self.source)
        rows = [[i*40, i*40+40, 551 if i < 12 else 0, 640] for i in range(120)]
        data = compare(source, {"blocks": rows, "clips": []})
        self.assertFalse(data["aligned"])
        for key in ("lagMs", "lostInputMs", "lostDecoderMs", "missedSourceBlocks"):
            self.assertIsNone(data[key])

    def test_exact_silence_and_nonzero_floor_are_distinct_even_without_alignment(self):
        pcm = b"".join(struct.pack("<h", x) * 640 for x in self.source)
        for peak, level in ((0, "ZERO"), (2, "FAINT"), (16, "FAINT"), (17, "SIGNAL")):
            rows = [[i * 40, i * 40, peak // 2, 640] for i in range(80)]
            trace = compare(pcm, {"blocks": rows, "texture": [[peak]] * 80, "clips": []})
            self.assertFalse(trace["aligned"])
            self.assertEqual(trace["inputLevel"], level)
            self.assertIsNone(trace["lostDecoderMs"])

    def test_truncated_upload_is_not_a_mic_dropout(self):
        data = self.replay(self.source, last_ms=2250)
        self.assertEqual(data["lostInputMs"], 0)
        self.assertGreater(data["lostDecoderMs"], 0)


class ContinuityTests(unittest.TestCase):
    @staticmethod
    def run_slots(drop=None):
        from ingress import compare_repetitions
        levels = [3000 if (i//11) % 2 else 1500 for i in range(95)]
        question = b"".join(struct.pack("<h", x) * 640 for x in levels)
        def track(delay):
            return [552] * (25+delay) + (levels + [552]*30)*8
        data = dict(input=track(0), decoded=track(3),
                    clips=[dict(sentFrom=1000+i*5000, sentUntil=4800+i*5000) for i in range(8)])
        if drop == "clips":
            data["clips"].pop(4)
        elif drop:
            data[drop][25+4*125+20:25+4*125+50] = [552]*30
        return [(r["stage"], r["turn"]) for r in compare_repetitions(question, data, 8) if not r["passed"]]

    def test_hum_and_independent_codec_delay(self):
        self.assertEqual(self.run_slots(), [])

    def test_missing_middle_word_or_segment_cannot_pass_on_another_question(self):
        for stage in ("input", "decoded", "clips"):
            self.assertEqual(self.run_slots(stage), [("decoded" if stage=="decoded" else "input", 5)])


class LongContinuityTests(unittest.TestCase):
    def test_full_scale_noise_with_matching_pauses_is_not_intact_speech(self):
        from ingress import compare_repetitions
        speech = [3500 + ((i // 5) % 6) * 1700 for i in range(95)]
        distorted = [26500 + i % 2 for i in range(95)]
        question = b"".join(struct.pack("<h", x) * 640 for x in speech)
        levels = [0] * 25
        clips = []
        for i in range(12):
            start = len(levels) * 40
            clips.append(dict(sentFrom=start, sentUntil=start+3800))
            levels += (distorted if i == 7 else speech) + [0] * 30
        data = dict(input=levels, decoded=levels, clips=clips,
                    parts=[750*640, 750*640, 25*640], decodedSamples=[750*640, 750*640, 25*640])
        failed = [r for r in compare_repetitions(question, data, 12) if not r["passed"]]
        self.assertEqual([("input", 8), ("decoded", 8)], [(r["stage"],r["turn"]) for r in failed])
        for row in failed:
            self.assertTrue(row["aligned"])
            self.assertEqual(row["lostInputMs"], 0)
            self.assertLess(row["levelCorrelation"], 0.8)

    def test_slow_clock_drift_and_codec_priming_cannot_hide_a_missing_slot(self):
        from ingress import compare_repetitions
        loops = 60
        speech = [1200 + ((i // 5) % 6) * 250 for i in range(95)]
        question = b"".join(struct.pack("<h", x) * 640 for x in speech)
        levels = [0] * 25
        clips = []
        for i in range(loops):
            start = len(levels) * 40
            clips.append(dict(sentFrom=start, sentUntil=start+3800))
            levels += speech + [0] * (30 + (i % 2))
        data = dict(input=levels, decoded=[], parts=[], decodedSamples=[], clips=clips)
        for pos in range(0, len(levels), 750):
            piece = levels[pos:pos + 750]
            data["parts"].append(len(piece) * 640)
            data["decodedSamples"].append((len(piece) + 5) * 640)
            data["decoded"] += [0] * 3 + piece + [0] * 2
        def failures():
            return [(r["stage"], r["turn"]) for r in compare_repetitions(question, data, loops)
                    if not r["passed"]]
        self.assertEqual([], failures())
        self.assertGreater(max(data["codecDelayMs"]), 0)
        at = clips[35]["sentFrom"] // 40
        levels[at:at+95] = [0] * 95
        at = clips[51]["sentFrom"] // 40
        at += at // 750 * 5 + 3
        data["decoded"][at:at+95] = [0] * 95
        self.assertEqual([("input", 36), ("decoded", 52)], failures())


if __name__ == "__main__":
    unittest.main()
