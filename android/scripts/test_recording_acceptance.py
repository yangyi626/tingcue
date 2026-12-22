# SPDX-License-Identifier: AGPL-3.0-only
"""Negative controls for the recording evidence checks. No emulator required."""
import json
import tempfile
import unittest
from pathlib import Path

from recording_acceptance import STAGES, check
from recording_emulator import avd_config


class RecordingChecks(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.folder = self.root / "take"
        self.folder.mkdir()
        self.delivery = dict(paced=True, flowControlled=True, steadyHum=False, attachEarly=False,
                             prefixMs=0, injectionError=None, submittedPackets=2575,
                             expectedPackets=2575, sourceMs=51500, injectionMs=51720)
        self.summary = dict(slots=10, read=840000, saved=840000, verified=True, parts=2,
                            tail=dict(located=True, decoded=True), quiet=[], recoveries=[],
                            continuousClock=True, orderedClips=True)
        for stage in STAGES:
            self.summary[stage] = dict(passed=10, measured=10, failed=[])
        self.report = "AudioContinuityTest:..\nOK (2 tests)"
        self.meta = "mWakefulness=Asleep mIsShowing=true screenState=SCREEN_STATE_OFF"
        self.hal = ("AudioFlinger\nGoing to sleep\nWaking up from Asleep\n"
                    "CueContinuity: verifiedTurns=10 calls=10 archives=1 parts=2 samples=840000")

    def errors(self, case="lock", lab=False):
        (self.root / "take.meta").write_text(self.meta)
        (self.root / "take-hal.log").write_text(self.hal)
        (self.folder / "instrumentation.txt").write_text(self.report)
        (self.folder / "summary.json").write_text(json.dumps(self.summary))
        (self.folder / "qa-injection.json").write_text(json.dumps(self.delivery))
        return check(self.folder, case, lab)["errors"]

    def test_discard_external_paths_and_host_camera(self):
        ini = self.root / "config.ini"
        ini.write_text("abi.type=arm64-v8a\ndisk.dataPartition.path=userdata.img\n"
                       "sdcard.path=/owner/existing.img\nhw.camera.back=webcam0\n"
                       "hw.cpu.ncore=2\nimage.sysdir.1=/unrelated")
        config = avd_config(ini)
        self.assertNotIn(".img", config)
        self.assertNotIn("webcam", config)
        self.assertNotIn("unrelated", config)
        self.assertIn("hw.cpu.ncore=4", config)
        self.assertIn("hw.lcd.width=540", config)
        self.assertIn("hw.lcd.height=1200", config)

    def test_lock_requires_screen_off_and_wake(self):
        self.assertEqual(self.errors(), [])
        self.meta = "mWakefulness=Asleep"
        self.assertIn("keyguard and wake", self.errors())

    def test_no_score_for_different_transport_or_acceleration(self):
        self.delivery.update(flowControlled=False, injectionMs=25000)
        self.assertIn("injection mode", self.errors())
        self.assertIn("incomplete or accelerated source", self.errors())

    def test_unique_archive_and_hal_evidence(self):
        self.hal += "\npcm_readi failed with I/O error"
        self.assertIn("HAL I/O", self.errors())
        self.hal += self.hal
        with self.assertRaises(ValueError):
            self.errors()

    def test_require_all_stages_and_final_location(self):
        self.summary["located"]["measured"] = 9
        self.summary["tail"]["located"] = False
        self.summary["orderedClips"] = False
        self.assertEqual(set(self.errors()), {"located", "last slot", "clock or slot order"})

    def test_lab_requires_native_preemption_without_resend(self):
        self.assertIn("native review preemption", self.errors(lab=True))
        self.report = ("NativeContinuityTest:REVIEW_PREEMPTED stopMs=45 micReadyMs=510 "
                       "before=1 inMeeting=0.\nOK (1 test)")
        self.assertEqual(self.errors(lab=True), [])
        self.report = self.report.replace("inMeeting=0", "inMeeting=1")
        self.assertIn("native review preemption", self.errors(lab=True))

    def test_mute_needs_two_markers_and_must_reject_intersecting_playback(self):
        self.report = ("AudioContinuityTest:\njava.lang.AssertionError: decodedMs=26000\n"
                       "FAILURES!!!\nTests run: 2,  Failures: 1")
        for stage in ("vadCovered", "decoded"):
            self.summary[stage].update(passed=6, failed=[2, 3, 6, 7])
        self.summary["quiet"] = [dict(start=a * 16000, end=b * 16000, zero=True)
                                 for a, b in ((7, 15), (25, 31))]
        toggle = "MicrophonePrivacyHandle: Microphone disabled setting: "
        self.hal += "".join("\n" + toggle + state for state in ("true", "true", "false", "true", "false"))
        positions = self.folder / "qa-locations.json"
        positions.write_text('[{"from":0,"until":112000,"located":true}]')
        self.assertEqual(self.errors("fault"), [])
        positions.write_text('[{"from":0,"until":112001,"located":true}]')
        self.assertIn("playback crosses mute at 8s", self.errors("fault"))
        self.hal = self.hal.replace(toggle + "true", toggle + "true\nAudioFlinger: ready to run", 1)
        self.assertIn("new audio thread during privacy block", self.errors("fault"))
        self.summary["quiet"].pop()
        self.assertIn("two digital silence intervals", self.errors("fault"))
