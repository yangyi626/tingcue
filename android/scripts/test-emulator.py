"""Run the full suite on a dedicated local Android emulator with a synthetic microphone."""

import argparse
import array
import math
import json
import importlib
import os
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

import grpc
import grpc_tools
from grpc_tools import protoc


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial", help="ADB serial of a dedicated disposable emulator")
    parser.add_argument("--emulator-sdk", type=Path, help="SDK containing emulator/lib")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--microphone-only", action="store_true", help="Run just the microphone, cloud ASR and playback check")
    parser.add_argument("--cue-onset", action="store_true", help="Deliver a new speech onset as soon as a confirmed cue is displayed")
    parser.add_argument("--hermes-probe-build", type=Path, help="Staged Android project containing the Hermes probe debug APK and test APK")
    parser.add_argument("--pending-onset", action="store_true", help="Start another acoustic turn while the question is awaiting screening")
    parser.add_argument("--filler-suffix", type=Path, help="16 kHz mono S16LE short interjection following the question")
    parser.add_argument("--check-pcm", action="store_true", help="Check one short synthetic PCM question through the decoder without a microphone or API key")
    parser.add_argument("--follow-up-pcm", type=Path, help="A second synthetic briefing question after 8 s, with no prepared voice")
    parser.add_argument("--follow-up-case", choices=("reuse", "assigned", "changed"),
                        help="Check exact audio reuse, a question assigned to a manager, or a change to Wednesday")
    parser.add_argument("--expect-overlap", choices=["true","false"], help="Require a local acoustic decision for a single scene turn")
    parser.add_argument("--masked-correction", action="store_true", help="Check a Wednesday correction masked by side speech against older Friday notes")
    parser.add_argument("--denoise", action="store_true", help="Enable GTCRN and require enhanced ASR on each synthetic scene turn")
    parser.add_argument("--discussion-case", choices=("split","risk","feedback","restricted","specific"), help="An alternate discussion prompt and its scoring criteria")
    parser.add_argument("--scene-test", choices=["discussion","briefing","speech"], help="Play a synthetic scenario from --question-pcm against the corresponding isolated note")
    parser.add_argument("--two-pins", action="store_true",help="Approve two pinned sentences and check playback of the second")
    parser.add_argument("--pinned-voice", action="store_true", help="Opt in to one synthetic pinned line at meeting start")
    parser.add_argument("--prepared-voice", action="store_true", help="Generate and confirm two synthetic meeting replies before starting")
    parser.add_argument("--without-recording", action="store_true", help="Verify that opting out leaves no microphone audio on disk")
    parser.add_argument("--hands-free-prefix", type=Path, help="16 kHz mono S16LE fixture: a coupon advert then a Friday budget decision, with pauses")
    parser.add_argument("--deepseek-voice", action="store_true", help=argparse.SUPPRESS)  # Legacy CLI. Always enabled.
    parser.add_argument("--steady-hum", action="store_true", help="Mix a steady 180 Hz tone through speech and pauses")
    parser.add_argument("--question-pcm", type=Path, help="Alternate synthetic budget question, 16 kHz mono S16LE (microphone test only)")
    parser.add_argument("--expect-half", action="store_true", help="Assert that the budget condition and the last word both survived transcription")
    parser.add_argument("--installed", action="store_true", help="Reuse the debug and test APKs already installed on the test emulator")
    parser.add_argument("--ingress", action="store_true", help="Measure input and decoder timing on injected synthetic fixtures without a key")
    parser.add_argument("--continuity", action="store_true", help="Repeat a synthetic utterance across a recording segment boundary without calling an AI provider")
    parser.add_argument("--preempt-review", action="store_true", help="Begin offline capture during a native background review on a disposable Learning Lab emulator")
    parser.add_argument("--continuity-loops", type=int, help="Number of offline 5 s slots, default 8. Use 360 with --continuity --paced for 30 minutes.")
    parser.add_argument("--stop-backlog", action="store_true", help="Pause the reader 320 ms immediately before ending an offline synthetic ingress test")
    parser.add_argument("--paced", action="store_true", help="Use real-time delivery with 20 ms packets for a synthetic microphone comparison")
    parser.add_argument("--hermes-style", action="store_true", help="Exercise a synthetic after-meeting Hermes proposal, scope confirmation and live cue on the Probe build")
    parser.add_argument("--flow-controlled", action="store_true",
                        help="Keep 20 ms pacing but let the emulator slow down delivery instead of overwriting queued samples")
    parser.add_argument("--attach-early", action="store_true",
                        help="Start a paced synthetic source before opening AudioRecord, then send the same fixture at readiness")
    args = parser.parse_args()
    if args.preempt_review and not (args.continuity and args.hermes_probe_build and args.paced):
        parser.error("--preempt-review needs --continuity --hermes-probe-build --paced")
    if args.continuity_loops is not None:
        if not args.continuity or not 1 <= args.continuity_loops <= 360:
            parser.error("--continuity-loops requires --continuity and a count from 1 to 360")
        if args.continuity_loops > 8 and not args.paced:
            parser.error("Long microphone checks require --paced")
    if args.discussion_case and args.scene_test != "discussion":
        parser.error("--discussion-case requires --scene-test discussion")
    if args.expect_overlap and (not args.scene_test or args.follow_up_pcm):
        parser.error("--expect-overlap requires one --scene-test turn")
    if args.masked_correction and (args.scene_test != "briefing" or args.follow_up_pcm or not args.microphone_only):
        parser.error("--masked-correction requires --scene-test briefing --microphone-only without a follow-up")
    if args.denoise and not args.scene_test:
        parser.error("--denoise requires --scene-test")
    if args.follow_up_case and not args.follow_up_pcm:
        parser.error("--follow-up-case needs --follow-up-pcm")
    if args.follow_up_pcm and (args.scene_test != "briefing" or not args.paced or args.filler_suffix or args.hands_free_prefix or args.pinned_voice):
        parser.error("--follow-up-pcm needs --scene-test briefing --paced without other speech fixtures")
    if args.flow_controlled and (not args.paced or args.check_pcm):
        parser.error("--flow-controlled requires a paced microphone test")
    if args.attach_early and (not args.paced or not (args.ingress or args.continuity)):
        parser.error("--attach-early requires --paced and an offline ingress or continuity test")
    if args.attach_early and args.flow_controlled and not args.continuity:
        parser.error("Use --continuity for a flow-controlled early-attachment comparison")
    if args.two_pins:
        if not args.microphone_only or args.ingress or args.scene_test or args.continuity or args.hermes_style or args.check_pcm or args.prepared_voice:
            parser.error("--two-pins requires the dedicated pinned microphone check")
        args.pinned_voice = True
    if args.hermes_style and (not args.hermes_probe_build or not args.microphone_only or args.ingress or args.check_pcm or args.scene_test or args.continuity):
        parser.error("--hermes-style needs a dedicated Probe microphone test")
    if args.stop_backlog and not args.ingress:
        parser.error("--stop-backlog requires --ingress")
    if args.ingress:
        if args.check_pcm or args.scene_test or args.continuity or args.prepared_voice:
            parser.error("Use --ingress with synthetic PCM fixtures only")
        args.microphone_only = True
    if args.check_pcm:
        if not args.question_pcm or args.scene_test or args.continuity:
            parser.error("--check-pcm needs only --question-pcm")
        args.microphone_only = True
    if args.scene_test and (not args.question_pcm or args.continuity or args.prepared_voice or not args.microphone_only):
        parser.error("--scene-test requires --question-pcm and --microphone-only without pre-synthesis")
    if args.question_pcm and not args.microphone_only:
        parser.error("Use --question-pcm only with --microphone-only")
    if not args.serial.startswith("emulator-"):
        parser.error("Select a local emulator running the debug build.")
    sdk = Path(os.environ["ANDROID_HOME"])
    offline = args.continuity or args.check_pcm or args.ingress
    secret = b"" if offline else os.environ["DEEPSEEK_API_KEY"].strip().encode()
    if not offline and not secret:
        parser.error("Set a test DEEPSEEK_API_KEY in the environment.")
    root = Path(__file__).resolve().parents[2]
    adb = [str(sdk / "platform-tools/adb"), "-s", args.serial]
    project = args.hermes_probe_build or root / "android"
    package = "io.tingcue.lite.hermesprobe.debug" if args.hermes_probe_build else "io.tingcue.lite.debug"
    private = adb + ["shell", "run-as", package]
    until = time.monotonic() + 90
    while time.monotonic() < until:
        boot = subprocess.run(adb + ["shell", "getprop", "sys.boot_completed"], capture_output=True, timeout=10)
        if boot.returncode == 0 and boot.stdout.strip() == b"1":
            break
        time.sleep(0.5)
    else:
        raise TimeoutError("The QA emulator did not finish booting")
    args.output.mkdir(parents=True, exist_ok=True)
    if not args.installed:
        for name in ["debug/app-debug.apk", "androidTest/debug/app-debug-androidTest.apk"]:
            subprocess.run(adb + ["install", "--no-incremental", "-r", project / "app/build/outputs/apk" / name], check=True)
    if args.check_pcm:
        raw = args.question_pcm.read_bytes()
        if not 0 < len(raw) <= 320000 or len(raw) % 2:
            parser.error("Expected at most 10 seconds of 16 kHz mono S16LE")
        try:
            subprocess.run(private + ["sh", "-c", "'umask 077; mkdir -p cache; cat > cache/qa-scene.pcm'"], input=raw, check=True)
            report = subprocess.check_output(adb + ["shell", "am", "instrument", "-w", "-e", "class",
                "io.tingcue.lite.AudioTailTest#scenePreservesRawSpeech",
                package + ".test/androidx.test.runner.AndroidJUnitRunner"], text=True)
            (args.output / "instrumentation.txt").write_text(report)
            if "OK (1 test)" not in report or "FAILURES" in report or "INSTRUMENTATION_FAILED" in report:
                raise RuntimeError(report)
            print(report.strip())
        finally:
            subprocess.run(private + ["rm","-f","cache/qa-scene.pcm"], check=True)
        return
    proto = (args.emulator_sdk or sdk) / "emulator/lib/emulator_controller.proto"
    if args.continuity or args.ingress:
        subprocess.run(adb + ["shell", "pm", "grant", package, "android.permission.RECORD_AUDIO"], check=True)
    with tempfile.TemporaryDirectory() as tmp:
        includes = Path(grpc_tools.__file__).parent / "_proto"
        opts = ["protoc", f"-I{proto.parent}", f"-I{includes}", f"--python_out={tmp}", f"--grpc_python_out={tmp}", str(proto)]
        if protoc.main(opts):
            raise RuntimeError("Generating emulator RPC bindings failed")
        sys.path.insert(0, tmp)
        pb = importlib.import_module("emulator_controller_pb2")
        rpc = importlib.import_module("emulator_controller_pb2_grpc")
        subprocess.run(adb + ["emu", "grpc", "8599"], capture_output=True, check=True)
        discovery = subprocess.check_output(adb + ["emu", "avd", "discoverypath"], text=True).splitlines()[0].strip()
        config = dict(line.split("=", 1) for line in Path(discovery).read_text().splitlines() if "=" in line)
        if args.scene_test:
            keys = ["qa-scene-key"]
        elif args.microphone_only:
            keys = ["qa-audio-key"]
        else:
            keys = ["qa-model-key", "qa-comparison-key", "qa-audio-key"]
        outputs = ["qa-mic-result.json"] if args.microphone_only else ["qa-comparison-results.json", "qa-mic-result.json"]
        if offline:
            keys, outputs = [], []
        files = ["cache/" + name for name in keys + outputs + ["qa-mic-ready", "qa-injection-done", "qa-diagnostics.json", "qa-ingress.json", "qa-continuity.json"]]
        subprocess.run(private + ["rm", "-f", *files], check=True)
        try:
            for key in keys:
                subprocess.run(private + ["sh", "-c", f"'umask 077; mkdir -p cache; cat > cache/{key}'"], input=secret, check=True)
            with (args.output / "instrumentation.txt").open("w") as log, grpc.insecure_channel("127.0.0.1:" + config["grpc.port"]) as channel:
                select = ["-e", "class", "io.tingcue.lite.MicrophoneTest"] if args.microphone_only else []
                if args.scene_test:
                    select = ["-e","class","io.tingcue.lite.SceneMicrophoneTest","-e","scene",args.scene_test]
                if args.ingress:
                    select = ["-e", "class", "io.tingcue.lite.IngressTest", "-e", "ingress", "synthetic"]
                    if args.stop_backlog:
                        select += ["-e", "backlog", "true"]
                loops = args.continuity_loops or 8
                if args.continuity:
                    suite = "NativeContinuityTest" if args.preempt_review else "AudioContinuityTest"
                    select = ["-e", "class", f"io.tingcue.lite.{suite}", "-e", "continuity", str(loops), "-e", "hum", str(args.steady_hum).lower()]
                if args.discussion_case:
                    select += ["-e","discussionCase",args.discussion_case]
                if args.expect_overlap:
                    select += ["-e","expectOverlap",args.expect_overlap]
                if args.masked_correction:
                    select += ["-e", "maskedCorrection", "true"]
                if args.denoise:
                    select += ["-e", "denoise", "true"]
                if args.follow_up_pcm:
                    select += ["-e", "followUp", args.follow_up_case or "compare"]
                if args.hermes_style:
                    select += ["-e", "hermesStyle", "true"]
                if args.two_pins:
                    select += ["-e","twoPins","true"]
                if args.pinned_voice:
                    select += ["-e", "pinnedVoice", "true"]
                if args.prepared_voice:
                    select += ["-e", "preparedVoice", "true"]
                if args.expect_half:
                    select += ["-e", "expectHalf", "true"]
                if args.without_recording:
                    select += ["-e", "keepAudio", "false"]
                if args.hands_free_prefix:
                    select += ["-e", "handsFree", "true"]
                if args.pending_onset:
                    select += ["-e", "pendingOnset", "true"]
                if args.cue_onset:
                    select += ["-e", "cueOnset", "true"]
                fmt = pb.AudioFormat(samplingRate=16000, channels=pb.AudioFormat.Mono, format=pb.AudioFormat.AUD_FMT_S16, mode=pb.AudioFormat.MODE_REAL_TIME if args.paced and not args.flow_controlled else pb.AudioFormat.MODE_UNSPECIFIED)
                question = (args.question_pcm or root / "android/app/src/androidTest/assets/budget-question.pcm").read_bytes()
                if args.continuity:
                    if not 0 < len(question) <= 160000 or len(question)%2:
                        parser.error("Use a mono 16 kHz S16LE continuity question of at most five seconds")
                    raw = (question + bytes(5 * 32000 - len(question))) * loops
                else:
                    if args.follow_up_pcm:
                        follow = args.follow_up_pcm.read_bytes()
                        if not all(0 < len(data) <= 160000 and len(data) % 2 == 0 for data in (question, follow)):
                            parser.error("Expected two mono 16 kHz S16LE fixtures of at most 5 seconds each")
                        question += bytes(8 * 32000) + follow
                    raw = question + bytes(19200)
                    if args.hands_free_prefix:
                        raw = args.hands_free_prefix.read_bytes() + raw
                    if args.filler_suffix:
                        raw += args.filler_suffix.read_bytes() + bytes(32000)
                raw = bytes(32000) + raw + bytes(16000)

                if args.steady_hum:
                    samples = array.array("h", raw)
                    if sys.byteorder != "little":
                        samples.byteswap()
                    for i, value in enumerate(samples):
                        tone = int(390 * math.sin(2 * math.pi * 180 * i / 16000))
                        samples[i] = max(-32768, min(32767, value + tone))
                    if sys.byteorder != "little":
                        samples.byteswap()
                    raw = samples.tobytes()

                stub = rpc.EmulatorControllerStub(channel)
                metadata = [("authorization", "Bearer " + config["grpc.token"])]
                submitted = []
                started = 0.0

                def packets():
                    # Keep 80 ms of headroom in real-time mode. Absolute deadlines
                    # avoid accumulating the scheduling delay of successive sleeps.
                    size = 640 if args.paced else 1280
                    for pos in range(0, len(raw), size):
                        if args.paced:
                            delay = started + pos / 32000 - 0.080 - time.monotonic()
                            if delay > 0:
                                time.sleep(delay)
                        submitted.append(round((time.monotonic() - started) * 1000))
                        yield pb.AudioPacket(format=fmt, audio=raw[pos:pos + size])

                # Opening the gRPC source can itself switch the virtual input.
                # Compare a steady source with the usual hot switch. Keep the
                # measured fixture, including its entire lead-in, unchanged.
                armed = threading.Event()
                stop = threading.Event()
                prefix_packets = 0

                def continuous():
                    nonlocal prefix_packets
                    base = time.monotonic()
                    while not armed.is_set():
                        if stop.wait(max(0, base + prefix_packets * 0.020 - time.monotonic())):
                            return
                        # Five packets form 100 ms (18 full cycles of the optional hum).
                        offset = (prefix_packets % 5) * 640
                        yield pb.AudioPacket(format=fmt, audio=raw[offset:offset + 640])
                        prefix_packets += 1
                    yield from packets()

                pending = None
                # Use posix_spawn for the absolute adb path. Forking with active
                # gRPC workers can deadlock at the atfork prepare hook on macOS.
                proc = subprocess.Popen(adb + ["shell", "am", "instrument", "-w", *select, package + ".test/androidx.test.runner.AndroidJUnitRunner"], stdout=log, stderr=log, close_fds=False)
                try:
                    if args.attach_early:
                        pending = stub.injectAudio.future(continuous(), metadata=metadata, timeout=100 + len(raw) / 32000)
                    until = time.monotonic() + 75
                    while time.monotonic() < until:
                        if pending is not None and pending.done():
                            pending.result()
                            raise RuntimeError("Synthetic input ended before the microphone was ready")
                        if proc.poll() is not None:
                            raise RuntimeError("Instrumentation ended before the microphone was ready")
                        if subprocess.run(private + ["test", "-f", "cache/qa-mic-ready"], close_fds=False, timeout=5).returncode == 0:
                            break
                        time.sleep(0.25)
                    else:
                        raise TimeoutError("Android microphone did not open")
                    started = time.monotonic()
                    failure = None
                    try:
                        if pending is not None:
                            armed.set()
                            pending.result(timeout=18 + len(raw) / 32000)
                        else:
                            stub.injectAudio(packets(), metadata=metadata, timeout=18 + len(raw) / 32000)
                    except grpc.FutureTimeoutError:
                        failure = "CLIENT_TIMEOUT"
                        raise
                    except grpc.RpcError as exc:
                        # Retain the coarse ingress trace and distinguish transport errors
                        # from successfully injected audio missing on the Android side.
                        failure = exc.code().name
                        (args.output / "qa-injection-error.json").write_text(json.dumps({"error": failure}))
                        if not args.ingress:
                            raise
                    finally:
                        # A successful gRPC call does not imply usable input at AudioRecord.
                        # Keep transport counters also for failed live and continuity trials.
                        injection_ms = round((time.monotonic() - started) * 1000)
                        delivery = {
                            "sourceMs": len(raw) // 32,
                            "paced": args.paced,
                            "steadyHum": args.steady_hum,
                            "attachEarly": args.attach_early,
                            "flowControlled": args.flow_controlled,
                            "prefixMs": prefix_packets * 20,
                            "injectionMs": injection_ms,
                            "injectionError": failure,
                            "submittedPackets": len(submitted),
                            "expectedPackets": math.ceil(len(raw) / (640 if args.paced else 1280)),
                            "maxPacketIntervalMs": max((b - a for a, b in zip(submitted, submitted[1:])), default=0),
                        }
                        (args.output / "qa-injection.json").write_text(json.dumps(delivery))
                    if args.continuity or args.ingress:
                        subprocess.run(private + ["touch", "cache/qa-injection-done"], check=True)
                    proc.wait(timeout=220)
                finally:
                    stop.set()
                    if pending is not None:
                        pending.cancel()
                    if proc.poll() is None:
                        subprocess.run(adb + ["shell", "am", "force-stop", package], timeout=10, check=False)
                        proc.terminate()
                        proc.wait()
            report = (args.output / "instrumentation.txt").read_text()
            if args.continuity:
                from ingress import compare_repetitions
                if args.preempt_review and "REVIEW_PREEMPTED " not in report:
                    raise RuntimeError("Missing isolated review evidence. Check the Learning Lab test APK.")
                trace = subprocess.run(private + ["cat", "cache/qa-continuity.json"], capture_output=True)
                if trace.returncode:
                    raise RuntimeError(report)
                data = json.loads(trace.stdout)
                checks = compare_repetitions(question, data, loops)
                data.update(checks=checks)
                (args.output / "qa-continuity.json").write_text(json.dumps(data))
                failed = [r for r in checks if not r["passed"]]
                if failure:
                    raise RuntimeError(f"Emulator injection failed ({failure}). Do not score this as ASR.")
                if failed:
                    raise RuntimeError(f"Missing synthetic speech in {len(failed)} checks: {failed[:4]}\n{report}")
            if args.ingress:
                from ingress import compare
                trace = subprocess.run(private + ["cat", "cache/qa-ingress.json"], capture_output=True)
                if trace.returncode:
                    raise RuntimeError(report)
                data = json.loads(trace.stdout)
                comparison = compare(raw, data)
                comparison.update(paced=args.paced, injectionError=failure, injectionMs=injection_ms, packetQueueMs=submitted, capture=data)
                (args.output / "qa-ingress.json").write_text(json.dumps(comparison))
                print({k:v for k,v in comparison.items() if k not in ["capture", "packetQueueMs", "missedSourceBlocks"]})
                if failure:
                    raise RuntimeError(f"Emulator injection failed ({failure}). Do not score this as ASR.")
                if comparison.get("inputLevel") in ("FAINT", "ZERO"):
                    raise RuntimeError(f"Only {comparison['inputLevel']} input reached the reader before VAD. Check the injector and Android input state.")
                if not comparison["aligned"]:
                    raise RuntimeError("Cannot align injected speech with microphone input. Loss by stage unknown.")
                if comparison["lostInputMs"] or comparison["lostDecoderMs"]:
                    raise RuntimeError("Synthetic speech did not reach the upload buffer")
                # Reopening during a normal lead-in can make a complete question
                # ineligible for answering even when the energy check passes.
                if any(clip.get("digitalBreaks") for clip in data["clips"]):
                    raise RuntimeError("Digital breaks made clean speech ineligible for a reply")
                if data["restartsMs"]:
                    raise RuntimeError(f"Unexpected microphone restart at {data['restartsMs']} ms")
            if not offline:
                trace = subprocess.run(private + ["cat", "cache/qa-diagnostics.json"], capture_output=True)
                if trace.returncode == 0:
                    (args.output / "qa-diagnostics.json").write_bytes(trace.stdout)
            if args.scene_test:
                result = subprocess.run(private + ["cat", "cache/qa-mic-result.json"], capture_output=True)
                if result.returncode == 0:
                    (args.output / "qa-mic-result.json").write_bytes(result.stdout)
            if "OK (" not in report or "FAILURES" in report:
                raise RuntimeError(report)
            for name in outputs:
                data = subprocess.check_output(private + ["cat", "cache/" + name])
                (args.output / name).write_bytes(data)
            print(report.strip())
        finally:
            subprocess.run(private + ["rm", "-f", *["cache/" + k for k in keys]], check=True)


if __name__ == "__main__":
    main()
