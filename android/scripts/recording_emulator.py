# SPDX-License-Identifier: AGPL-3.0-only
"""Run the offline recording checks on a new disposable API 35 arm64 AVD.

Use the Python environment for test-emulator.py. Supply an SDK via ANDROID_HOME,
a clean template config.ini, the staged Hermes Android project and two assigned
ports. Each invocation owns one AVD and a new evidence directory. Example:

python recording_emulator.py --avd-config TEMPLATE --console-port PORT \
    --grpc-port RPC --hermes-probe-build PROJECT --output NEW_DIR lock soak

Add --preempt-review for the Learning Lab build. Run fault separately to check
two deliberate microphone privacy interruptions. Its raw continuity assertion
must fail and remains in the evidence directory.
"""
import argparse
import hashlib
import importlib.util
import json
import os
import secrets
import socket
import subprocess
import sys
import tempfile
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from pathlib import Path
from types import SimpleNamespace

from recording_acceptance import SCENARIOS, check
from recording_slots import audit

PACKAGE = "io.tingcue.lite.hermesprobe.debug"
DRIVER = Path(__file__).with_name("test-emulator.py")
IMAGE = "system-images/android-35/google_apis/arm64-v8a/"


def require(condition, reason):
    if not condition:
        raise RuntimeError(reason)


def avd_config(template):
    # Copy hardware settings only. Never reuse another AVD's mutable disks,
    # snapshots, SD image, camera path or host microphone.
    fields = {}
    for line in template.read_text().splitlines():
        key, _, value = line.partition("=")
        key, value = key.strip(), value.strip()
        if key.startswith(("hw.", "disk.", "tag.", "abi.")):
            if key.endswith(".path") or "/" in value or "\\" in value:
                continue
            fields[key] = value
    require(fields.get("abi.type") == "arm64-v8a", "use an ARM64 template")
    # Quarter the pixel count at unchanged logical size for the Pixel 6 template.
    fields.update({"image.sysdir.1": IMAGE, "hw.cpu.ncore": "4", "hw.camera.front": "none",
                   "hw.lcd.width": "540", "hw.lcd.height": "1200", "hw.lcd.density": "210",
                   "hw.camera.back": "emulated", "hw.audioInput": "yes", "hw.audioOutput": "yes"})
    return "".join(f"{key}={value}\n" for key, value in fields.items())


class Device:
    def __init__(self, args):
        self.sdk = Path(os.environ["ANDROID_HOME"]).resolve()
        self.name = "RecordingQA_" + secrets.token_hex(6)
        self.serial = f"emulator-{args.console_port}"
        self.adb = [str(self.sdk / "platform-tools/adb"), "-s", self.serial]
        self.rpc = args.grpc_port

    def read(self, *command):
        # Match the shared driver's readiness probe. With absolute adb and
        # non-inheritable Python pipes this permits posix_spawn on macOS.
        # A fork during injectAudio can pause the packet generator for seconds.
        return subprocess.check_output(self.adb + list(command), text=True, timeout=15,
                                       close_fds=False).strip()

    def shell(self, *command):
        return self.read("shell", *command)

    def verify(self):
        require(self.read("emu", "avd", "name").splitlines()[0] == self.name, "unexpected AVD")
        path = Path(self.read("emu", "avd", "discoverypath").splitlines()[0])
        require(f"grpc.port={self.rpc}" in path.read_text().splitlines(), "unexpected RPC endpoint")

    def prepare(self, project):
        for _ in range(100):
            ready = subprocess.run(self.adb + ["shell", "getprop", "sys.boot_completed"],
                                   capture_output=True, timeout=10)
            if ready.stdout.strip() == b"1":
                break
            time.sleep(1)
        else:
            raise TimeoutError("AVD startup")
        self.verify()
        self.shell("cmd", "connectivity", "airplane-mode", "enable")
        self.shell("svc", "wifi", "disable")
        self.shell("input", "keyevent", "KEYCODE_WAKEUP")
        self.shell("wm", "dismiss-keyguard")
        require(self.shell("settings", "get", "global", "airplane_mode_on") == "1", "offline mode")
        require(self.shell("getprop", "ro.build.version.sdk") == "35" and
                self.shell("getprop", "ro.product.cpu.abi") == "arm64-v8a", "guest API or ABI")
        gles = next(line for line in self.shell("dumpsys", "SurfaceFlinger").splitlines()
                    if "GLES:" in line)
        card = self.shell("readlink", "/sys/class/sound/card0")
        cpus = self.shell("cat", "/sys/devices/system/cpu/online")
        require("swiftshader" not in gles.lower() and "llvmpipe" not in gles.lower()
                and cpus == "0-3" and "virtio" in card, "check GPU, vCPUs and audio device")
        question = DRIVER.parents[1] / "app/src/androidTest/assets/budget-question.pcm"
        size = self.shell("wm", "size")
        require("540x1200" in size, "unexpected guest display")
        config = dict(gles=gles, card=card, cpus=cpus, serial=self.serial, rpc=self.rpc, size=size,
                      sourceSha256=hashlib.sha256(question.read_bytes()).hexdigest())
        for name in ("debug/app-debug.apk", "androidTest/debug/app-debug-androidTest.apk"):
            apk = project / "app/build/outputs/apk" / name
            config[name] = hashlib.sha256(apk.read_bytes()).hexdigest()
            self.read("install", "--no-incremental", str(apk))
        # Wait for Android's first-boot setup to finish setting the keyguard default.
        time.sleep(7)
        self.shell("locksettings", "set-disabled", "false")
        require(self.shell("locksettings", "get-disabled") == "false", "keyguard disabled")
        require(self.shell("settings", "get", "system", "lockscreen_sounds_enabled") == "1",
                "lock sound disabled")
        return config


@contextmanager
def emulator(device, args):
    console = args.console_port
    require(5554 <= console <= 5682 and console % 2 == 0, "invalid console port")
    require(1024 <= device.rpc <= 65535 and device.rpc not in (console, console + 1), "invalid RPC port")
    for port in (console, console + 1, device.rpc):
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", port))
    with tempfile.TemporaryDirectory(dir=args.output) as tmp:
        home = Path(tmp)
        avd = home / (device.name + ".avd")
        avd.mkdir()
        (avd / "config.ini").write_text(avd_config(args.avd_config))
        (home / (device.name + ".ini")).write_text(f"path={avd}\ntarget=android-35\n")
        env = dict(os.environ, TMPDIR=tmp, ANDROID_AVD_HOME=tmp, ANDROID_SERIAL=device.serial)
        # Keep rendering off the vCPUs that must service the 16 ms audio reader.
        # -no-audio isolates host hardware. gRPC still feeds the guest virtio card.
        # Inherit the launcher's normal priority. Lowering it can starve input
        # along with rendering when other host work runs.
        command = [device.sdk / "emulator/emulator", "-avd", device.name,
                   "-read-only", "-no-snapshot", "-no-window", "-no-boot-anim", "-no-metrics",
                   "-gpu", "host", "-cores", "4", "-memory", "2048", "-no-audio",
                   "-port", str(console), "-grpc", str(device.rpc), "-grpc-use-token"]
        with (home / "boot.log").open("w") as log:
            proc = subprocess.Popen(command, env=env, stdout=log, stderr=subprocess.STDOUT)
        original_temp = tempfile.tempdir
        tempfile.tempdir = tmp
        try:
            config = device.prepare(args.hermes_probe_build)
            (args.output / "device.json").write_text(json.dumps(config, indent=2))
            yield
        finally:
            tempfile.tempdir = original_temp
            # Terminate only the process created here, even after a port race.
            if proc.poll() is None:
                try:
                    device.verify()
                    device.read("emu", "kill")
                except (OSError, subprocess.SubprocessError, RuntimeError, IndexError):
                    proc.terminate()
            try:
                proc.wait(timeout=20)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()


def interrupt(device, scenario, meta):
    time.sleep(7)
    with meta.open("x") as out:
        def record(event):
            print(device.shell("date", "+%s.%N"), event, file=out, flush=True)

        if scenario == "lock":
            record("sleep")
            device.shell("input", "keyevent", "KEYCODE_SLEEP")
            time.sleep(2)
            for service in ("power", "window policy"):
                for line in device.shell("dumpsys", *service.split()).splitlines():
                    if any(key in line for key in ("mWakefulness=", "mIsShowing=", "screenState=")):
                        record(line.strip())
            time.sleep(30)
            record("wake")
            device.shell("input", "keyevent", "KEYCODE_WAKEUP")
            device.shell("wm", "dismiss-keyguard")
            require("mWakefulness=Awake" in device.shell("dumpsys", "power"), "wake failed")
            record("awake")
        else:
            for seconds in (8, 6):
                record("mute")
                device.shell("cmd", "sensor_privacy", "enable", "0", "microphone")
                try:
                    state = device.shell("dumpsys", "sensor_privacy")
                    require("sensor=1" in state and "state_type=1" in state, "privacy switch failed")
                    record("muted")
                    time.sleep(seconds)
                finally:
                    device.shell("cmd", "sensor_privacy", "disable", "0", "microphone")
                require("state_type=2" in device.shell("dumpsys", "sensor_privacy"), "still muted")
                record("unmute")
                time.sleep(10)


class RecordingCommands:
    """Adapter local to the shared driver. The AVD already has a private RPC port."""
    Popen = subprocess.Popen
    check_output = staticmethod(subprocess.check_output)

    def __init__(self, device, ready):
        self.device = device
        self.ready = ready

    def run(self, command, **kwargs):
        if command[:-1] == self.device.adb + ["emu", "grpc"]:
            # The generic driver requests a second server at a fixed port.
            # Check the endpoint we started instead of opening another listener.
            self.device.verify()
            command = self.device.adb + ["emu", "avd", "discoverypath"]
        result = subprocess.run(command, **kwargs)
        if command[-3:] == ["test", "-f", "cache/qa-mic-ready"] and result.returncode == 0:
            self.ready()
        return result


def sample_clocks(device):
    # A round trip bounds the guest/host offset at the time of measurement.
    samples = []
    for _ in range(4):
        start = time.time_ns()
        guest = int(device.shell("date", "+%s%N"))
        end = time.time_ns()
        samples.append(dict(hostStartNs=start, hostEndNs=end, guestNs=guest))
    return samples


def observe_host(stop):
    # A delayed Python wake is evidence of local timing jitter, not proof of
    # which host or guest thread stalled. Keep measurement off the packet loop.
    previous = time.monotonic_ns()
    worst = 0
    gaps = []
    while not stop.wait(0.01):
        now = time.monotonic_ns()
        interval = now - previous
        worst = max(worst, interval)
        if interval > 20_000_000:
            gaps.append([time.time_ns(), interval])
        previous = now
    return dict(maxIntervalNs=worst, gapsOver20msNs=gaps)


def instrument_rpc(grpc, port, timestamps, digest):
    # Observe the driver's actual unmodified packets at the local RPC handoff.
    # Keep these host timestamps separate from the driver's pacing metadata.
    class Trace(grpc.StreamUnaryClientInterceptor):
        def intercept_stream_unary(self, continuation, details, requests):
            def packets():
                for packet in requests:
                    timestamps.append(time.time_ns())
                    digest.update(packet.audio)
                    yield packet

            return continuation(details, packets())

    def channel(target):
        require(target == f"127.0.0.1:{port}", "wrong injection endpoint")
        return grpc.intercept_channel(grpc.insecure_channel(target), Trace())

    return SimpleNamespace(insecure_channel=channel, RpcError=grpc.RpcError,
                           FutureTimeoutError=grpc.FutureTimeoutError)


def inject(device, args, case, folder):
    # Reuse the driver's source, absolute 20 ms deadlines, instrumentation and
    # original ingress.compare_repetitions. Never rewrite driver source or scores.
    spec = importlib.util.spec_from_file_location("continuity", DRIVER)
    driver = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(driver)
    argv = [str(DRIVER), device.serial, "--installed", "--continuity", "--paced",
            "--flow-controlled", "--continuity-loops", str(SCENARIOS[case]), "--output", str(folder),
            "--hermes-probe-build", str(args.hermes_probe_build)]
    if args.preempt_review:
        argv.append("--preempt-review")
    timing = dict(before=sample_clocks(device), packetHostNs=[])
    digest = hashlib.sha256()
    driver.grpc = instrument_rpc(driver.grpc, device.rpc, timing["packetHostNs"], digest)
    with ThreadPoolExecutor(max_workers=2) as pool:
        events = []
        stop = threading.Event()
        monitor = pool.submit(observe_host, stop)

        def ready():
            timing["readyHostNs"] = time.time_ns()
            if case != "soak":
                events.append(pool.submit(interrupt, device, case, folder.with_suffix(".meta")))

        driver.subprocess = RecordingCommands(device, ready)
        previous, sys.argv = sys.argv, argv
        try:
            driver.main()
        except RuntimeError as error:
            (folder / "driver-error.txt").write_text(str(error))
            if not str(error).startswith("Missing synthetic speech in "):
                raise
            if case != "fault":
                print(error, file=sys.stderr)
        finally:
            sys.argv = previous
            stop.set()
            timing.update(monitor.result(), streamSha256=digest.hexdigest())
            timing["after"] = sample_clocks(device)
            (folder / "clocks.json").write_text(json.dumps(timing, indent=2))
        require(len(timing["packetHostNs"]) == 75 + 250 * SCENARIOS[case], "RPC packet count")
        require(len(events) == int(case != "soak"), "microphone readiness")
        for event in events:
            event.result()


def run(device, args, case):
    device.verify()
    folder = args.output / case
    folder.mkdir()
    private = ["run-as", PACKAGE]
    device.shell(*private, "rm", "-f", "cache/qa-locations.json")
    # Keep millisecond precision when the next case begins within a second
    # of the preceding archive verification. Logcat -T is inclusive.
    start = device.shell("date", "+%m-%d_%H:%M:%S.%N").replace("_", " ")[:-6]
    hal = args.output / f"{case}-hal.log"
    with hal.open("x") as out:
        logs = subprocess.Popen(device.adb + ["logcat", "-v", "threadtime", "-T", start, "-s",
                                "android.hardware.audio@7.1-impl.ranchu:D", "AudioRecord:I",
                                "AudioFlinger:I", "CueContinuity:I", "PowerManagerService:I",
                                "MicrophonePrivacyHandle:I"], stdout=out)
        try:
            inject(device, args, case, folder)
            require(logs.poll() is None, "device logging stopped")
        finally:
            logs.terminate()
            logs.wait(timeout=10)
    (args.output / f"{case}-android.log").write_text(
        "\n".join(line for line in hal.read_text().splitlines() if "CueContinuity:" in line))
    (folder / "qa-locations.json").write_text(device.shell(*private, "cat", "cache/qa-locations.json"))
    audit(folder)
    result = check(folder, case, args.preempt_review)
    (folder / "acceptance.json").write_text(json.dumps(result, indent=2))
    print(json.dumps(result), flush=True)
    require(not result["errors"], "recording check failed")
    if case != "fault":
        require(not (folder / "driver-error.txt").exists(), "continuity driver failed")


def main():
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--avd-config", type=Path, required=True)
    parser.add_argument("--console-port", type=int, required=True)
    parser.add_argument("--grpc-port", type=int, required=True)
    parser.add_argument("--hermes-probe-build", type=Path, required=True)
    parser.add_argument("--preempt-review", action="store_true")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("cases", choices=SCENARIOS, nargs="+")
    args = parser.parse_args()
    require(__debug__, "run without -O for audit assertions")
    require(len(args.cases) == len(set(args.cases)), "use a new directory for repeats")
    os.umask(0o077)
    for key in ("DEEPSEEK_API_KEY", "OPENAI_API_KEY", "ANTHROPIC_API_KEY"):
        os.environ.pop(key, None)
    args.output = args.output.resolve()
    args.output.mkdir(parents=True)
    device = Device(args)
    with emulator(device, args):
        for case in args.cases:
            run(device, args, case)


if __name__ == "__main__":
    main()
