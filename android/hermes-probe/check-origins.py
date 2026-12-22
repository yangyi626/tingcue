#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Build an offline Hermes verification APK from a staged Android project and pinned A sources.
The signed main APK includes the read-only binding. No application flags are changed here.
Use 'verify LOG COUNT' on each am instrument -w -r log. Assumptions and missing tests fail.
"""
import argparse
import hashlib
import os
from pathlib import Path
import re
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
DATA = "android/app/src/main/java/io/tingcue/lite/memory/data"


def verify(log, count):
    text = log.read_text()
    codes = re.findall(r"^INSTRUMENTATION_STATUS_CODE: (-?\d+)$", text, re.M)
    if (count < 1 or codes.count("0") != count or codes.count("1") != count
            or any(int(code) < 0 for code in codes)
            or not re.search(rf"^OK \({count} tests?\)$", text, re.M)
            or "INSTRUMENTATION_CODE: -1" not in text):
        raise SystemExit(f"Incomplete, skipped or failed tests in {log}")
    print(f"{log} verified {count}/{count}")


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT)


def build(project, commit, lab):
    project = project.resolve(strict=True)
    if not re.fullmatch("[0-9a-f]{40}", commit):
        raise SystemExit("Supply the complete reviewed A commit SHA")
    if git("rev-parse", "--verify", commit + "^{commit}").decode().strip() != commit:
        raise SystemExit("Invalid A commit")
    if lab and not (project / "app/src/main/python/tc_review.py").is_file():
        raise SystemExit("Stage the learning lab before using --lab")
    with tempfile.TemporaryDirectory(prefix=".origin-", dir=project) as name:
        temp = Path(name)
        main = temp / "main"
        tests = temp / "tests"
        main.mkdir()
        tests.mkdir()
        print("Origin source commit", commit, flush=True)
        tree = git("ls-tree", "-r", commit, "--", DATA).decode().splitlines()
        for row in tree:
            fields, filename = row.split("\t", 1)
            filename = filename.removeprefix(DATA + "/")
            mode, kind, oid = fields.split()
            if not filename.endswith(".kt"):
                continue
            if mode != "100644" or kind != "blob" or Path(filename).name != filename:
                raise SystemExit("Unexpected source entry")
            source = git("cat-file", "blob", oid)
            print(filename, oid, hashlib.sha256(source).hexdigest(), flush=True)
            (main / filename).write_bytes(source)
        if not (main / "StudyOrigins.kt").is_file():
            raise SystemExit("Missing A study origin implementation")
        binding = HERE / "origin/HermesOriginBinding.kt"
        (main / binding.name).symlink_to(binding)
        for source in (HERE / "tests/origin").glob("*.kt"):
            if lab or source.name == "NativeStudySources.kt":
                (tests / source.name).symlink_to(source)
        script = temp / "joint.gradle"
        script.write_text("""gradle.beforeProject { project ->
    project.pluginManager.withPlugin('com.android.application') {
        def root = System.getenv('TINGCUE_ORIGIN_SOURCE')
        project.android.sourceSets.main.java.srcDir(root + '/main')
        project.android.sourceSets.androidTest.java.srcDir(root + '/tests')
    }
}
""")
        env = dict(os.environ, TINGCUE_ORIGIN_SOURCE=name, ANDROID_SERIAL="tingcue-no-device")
        subprocess.run(["gradle", "--offline", "--max-workers=2", "-I", str(script),
                        "-p", str(project), ":app:assembleDebug", ":app:assembleDebugAndroidTest"],
                       check=True, cwd=ROOT, env=env)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    package = commands.add_parser("build")
    package.add_argument("project", type=Path)
    package.add_argument("commit")
    package.add_argument("--lab", action="store_true")
    check = commands.add_parser("verify")
    check.add_argument("log", type=Path)
    check.add_argument("count", type=int)
    args = parser.parse_args()
    if args.action == "verify":
        verify(args.log, args.count)
    else:
        build(args.project, args.commit, args.lab)
