"""Run the full suite on a dedicated local Android emulator with a synthetic microphone."""

import argparse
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
    args = parser.parse_args()
    if not args.serial.startswith("emulator-"):
        parser.error("Select a local emulator running the debug build.")
    sdk = Path(os.environ["ANDROID_HOME"])
    secret = os.environ["DEEPSEEK_API_KEY"].strip().encode()
    if not secret:
        parser.error("Set a test DEEPSEEK_API_KEY in the environment.")
    root = Path(__file__).resolve().parents[2]
    adb = [str(sdk / "platform-tools/adb"), "-s", args.serial]
    project = args.hermes_probe_build or root / "android"
    package = "io.tingcue.lite.hermesprobe.debug" if args.hermes_probe_build else "io.tingcue.lite.debug"
    private = adb + ["shell", "run-as", package]
    args.output.mkdir(parents=True, exist_ok=True)
    for name in ["debug/app-debug.apk", "androidTest/debug/app-debug-androidTest.apk"]:
        subprocess.run(adb + ["install", "--no-incremental", "-r", project / "app/build/outputs/apk" / name], check=True)
    proto = (args.emulator_sdk or sdk) / "emulator/lib/emulator_controller.proto"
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
        files = ["cache/" + name for name in keys + outputs + ["qa-mic-ready"]]
        subprocess.run(private + ["rm", "-f", *files], check=True)
        try:
            for key in keys:
                subprocess.run(private + ["sh", "-c", f"'umask 077; mkdir -p cache; cat > cache/{key}'"], input=secret, check=True)
            with (args.output / "instrumentation.txt").open("w") as log, grpc.insecure_channel("127.0.0.1:" + config["grpc.port"]) as channel:
                select = ["-e", "class", "io.tingcue.lite.MicrophoneTest"] if args.microphone_only else []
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
                    raw = (root / "android/app/src/androidTest/assets/budget-question.pcm").read_bytes() + bytes(19200)
                    if args.hands_free_prefix:
                        raw = args.hands_free_prefix.read_bytes() + raw
                    if args.filler_suffix:
                        raw += args.filler_suffix.read_bytes() + bytes(32000)
                    raw = bytes(16000) + raw + bytes(32000)
                    def packets():
                        start = time.monotonic()
                        for pos in range(0, len(raw), 640):
                            time.sleep(max(0, start + pos / 32000 - time.monotonic()))
                            yield pb.AudioPacket(format=fmt, audio=raw[pos:pos + 640])
                    rpc.EmulatorControllerStub(channel).injectAudio(packets(), metadata=[("authorization", "Bearer " + config["grpc.token"])], timeout=18 + len(raw) / 32000)
                    proc.wait(timeout=220)
                finally:
                    if proc.poll() is None:
                        proc.terminate()
                        proc.wait()
            report = (args.output / "instrumentation.txt").read_text()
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
