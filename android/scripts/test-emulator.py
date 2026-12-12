"""Run the full suite on a dedicated local Android emulator with a synthetic microphone."""

import argparse
import array
import math
import importlib
import os
import subprocess
import sys
import tempfile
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
    parser.add_argument("--without-recording", action="store_true", help="Verify that opting out leaves no microphone audio on disk")
    parser.add_argument("--hands-free-prefix", type=Path, help="16 kHz mono S16LE fixture: a coupon advert then a Friday budget decision, with pauses")
    parser.add_argument("--local-asr", action="store_true", help="Exercise the default on-device transcript path")
    parser.add_argument("--steady-hum", action="store_true", help="Mix a steady 180 Hz tone through speech and pauses")
    parser.add_argument("--question-pcm", type=Path, help="Alternate synthetic budget question, 16 kHz mono S16LE (microphone test only)")
    parser.add_argument("--expect-half", action="store_true", help="Assert that the budget condition and the last word both survived transcription")
    parser.add_argument("--installed", action="store_true", help="Reuse the debug and test APKs already installed on the test emulator")
    parser.add_argument("--continuity", action="store_true", help="Repeat a synthetic utterance across a recording segment boundary without calling an AI provider")
    args = parser.parse_args()
    if args.question_pcm and not args.microphone_only:
        parser.error("Use --question-pcm only with --microphone-only")
    if not args.serial.startswith("emulator-"):
        parser.error("Select a local emulator running the debug build.")
    sdk = Path(os.environ["ANDROID_HOME"])
    secret = b"" if args.continuity else os.environ["DEEPSEEK_API_KEY"].strip().encode()
    if not args.continuity and not secret:
        parser.error("Set a test DEEPSEEK_API_KEY in the environment.")
    root = Path(__file__).resolve().parents[2]
    adb = [str(sdk / "platform-tools/adb"), "-s", args.serial]
    project = args.hermes_probe_build or root / "android"
    package = "io.tingcue.lite.hermesprobe.debug" if args.hermes_probe_build else "io.tingcue.lite.debug"
    private = adb + ["shell", "run-as", package]
    args.output.mkdir(parents=True, exist_ok=True)
    if not args.installed:
        for name in ["debug/app-debug.apk", "androidTest/debug/app-debug-androidTest.apk"]:
            subprocess.run(adb + ["install", "--no-incremental", "-r", project / "app/build/outputs/apk" / name], check=True)
    proto = (args.emulator_sdk or sdk) / "emulator/lib/emulator_controller.proto"
    if args.continuity:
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
        keys = ["qa-model-key", "qa-comparison-key", "qa-audio-key"]
        outputs = ["qa-mic-result.json"] if args.microphone_only else ["qa-comparison-results.json", "qa-mic-result.json"]
        if args.continuity:
            keys, outputs = [], []
        files = ["cache/" + name for name in keys + outputs + ["qa-mic-ready", "qa-injection-done", "qa-diagnostics.json"]]
        subprocess.run(private + ["rm", "-f", *files], check=True)
        try:
            for key in keys:
                subprocess.run(private + ["sh", "-c", f"'umask 077; mkdir -p cache; cat > cache/{key}'"], input=secret, check=True)
            with (args.output / "instrumentation.txt").open("w") as log, grpc.insecure_channel("127.0.0.1:" + config["grpc.port"]) as channel:
                select = ["-e", "class", "io.tingcue.lite.MicrophoneTest"] if args.microphone_only else []
                loops = 8
                if args.continuity:
                    select = ["-e", "class", "io.tingcue.lite.AudioContinuityTest", "-e", "continuity", str(loops)]
                if args.expect_half:
                    select += ["-e", "expectHalf", "true"]
                if args.local_asr:
                    select += ["-e", "localAsr", "true"]
                if args.without_recording:
                    select += ["-e", "keepAudio", "false"]
                if args.hands_free_prefix:
                    select += ["-e", "handsFree", "true"]
                if args.pending_onset:
                    select += ["-e", "pendingOnset", "true"]
                if args.cue_onset:
                    select += ["-e", "cueOnset", "true"]
                proc = subprocess.Popen(adb + ["shell", "am", "instrument", "-w", *select, package + ".test/androidx.test.runner.AndroidJUnitRunner"], stdout=log, stderr=log)
                try:
                    until = time.monotonic() + 75
                    while time.monotonic() < until:
                        if proc.poll() is not None:
                            raise RuntimeError("Instrumentation ended before the microphone was ready")
                        if subprocess.run(private + ["test", "-f", "cache/qa-mic-ready"]).returncode == 0:
                            break
                        time.sleep(0.25)
                    else:
                        raise TimeoutError("Android microphone did not open")
                    fmt = pb.AudioFormat(samplingRate=16000, channels=pb.AudioFormat.Mono, format=pb.AudioFormat.AUD_FMT_S16, mode=pb.AudioFormat.MODE_UNSPECIFIED)
                    question = (args.question_pcm or root / "android/app/src/androidTest/assets/budget-question.pcm").read_bytes()
                    if args.continuity:
                        raw = (question + bytes(5 * 32000 - len(question))) * loops
                    else:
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

                    def packets():
                        # MODE_UNSPECIFIED applies backpressure at the emulator's own
                        # capture clock. Host sleep can starve the mic during scheduling stalls.
                        for pos in range(0, len(raw), 1280):
                            yield pb.AudioPacket(format=fmt, audio=raw[pos:pos + 1280])

                    rpc.EmulatorControllerStub(channel).injectAudio(packets(), metadata=[("authorization", "Bearer " + config["grpc.token"])], timeout=18 + len(raw) / 32000)
                    if args.continuity:
                        subprocess.run(private + ["touch", "cache/qa-injection-done"], check=True)
                    proc.wait(timeout=220)
                finally:
                    if proc.poll() is None:
                        proc.terminate()
                        proc.wait()
            report = (args.output / "instrumentation.txt").read_text()
            if not args.continuity:
                trace = subprocess.run(private + ["cat", "cache/qa-diagnostics.json"], capture_output=True)
                if trace.returncode == 0:
                    (args.output / "qa-diagnostics.json").write_bytes(trace.stdout)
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
