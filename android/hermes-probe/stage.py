"""Stage the current TingCue application under a separate verification package ID."""
import argparse
import json
from pathlib import Path
import shutil
import subprocess
from xml.etree import ElementTree as ET

here = Path(__file__).resolve().parent
root = here.parent.parent
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("directory", type=Path)
parser.add_argument("--self-test-launcher", action="store_true",
                    help="Build a developer-only APK that runs the Hermes probe at launch")
parser.add_argument("--delivery-lab", action="store_true",
                    help="Expose manual two-turn delivery analysis for isolated experiments")
parser.add_argument("--learning-lab", action="store_true",
                    help="Build the opt-in native learning experiment (isolated tests only)")
args = parser.parse_args()
if args.learning_lab and (args.delivery_lab or args.self_test_launcher):
    parser.error("Use a dedicated learning build")
stage = args.directory.resolve()
if stage == root or stage in root.parents or root in stage.parents:
    raise ValueError("Choose a staging directory outside the repository")

flavor = "learning" if args.learning_lab else "delivery" if args.delivery_lab else "ordinary"
marker = stage / ".tingcue-kind"
if marker.exists() and marker.read_text() != flavor:
    raise ValueError("Do not mix experiments in the same staging directory")
stage.mkdir(parents=True, exist_ok=True)
marker.write_text(flavor)
android = stage / "android"
app = android / "app"
app.mkdir(parents=True, exist_ok=True)
for name in ["backend", "frontend"]:
    link = stage / name
    if not link.exists():
        link.symlink_to(root / name, target_is_directory=True)
for name in ["settings.gradle.kts", "build.gradle.kts", "gradle.properties"]:
    shutil.copy2(root / "android" / name, android / name)
if not (app / "libs").exists():
    (app / "libs").symlink_to(root / "android/app/libs", target_is_directory=True)

(app / "src").mkdir(exist_ok=True)
for link, source in [(app / "src/androidTest", root / "android/app/src/androidTest"),
                     (android / "qa", root / "android/qa")]:
    if not link.exists():
        link.symlink_to(source, target_is_directory=True)
src = app / "src/main"
shutil.copytree(root / "android/app/src/main", src, dirs_exist_ok=True)
for activity in ["ProbeActivity.kt", "HermesApplication.kt"]:
    shutil.copy2(here / activity, src / "java/io/tingcue/lite" / activity)
if args.delivery_lab:
    application = src / "java/io/tingcue/lite/HermesApplication.kt"
    application.write_text(application.read_text().replace(
        "override val deliveryLab = false", "override val deliveryLab = true"))
(src / "python").mkdir(exist_ok=True)
for module in ["probe.py", "probe_turn.py", "style.py"]:
    shutil.copy2(here / module, src / "python" / module)

if args.learning_lab:
    package = src / "java/io/tingcue/lite"
    application = package / "HermesApplication.kt"
    application.write_text(application.read_text().replace(
        "override val hasHermes = true",
        "override val hasHermes = true\n    override val learningPort: LearningPort = HermesLearningPort(this)"))
    for folder in ("aidl", "python"):
        shutil.copytree(here / "lab" / folder, src / folder, dirs_exist_ok=True)
    shutil.copytree(here / "lab/java", package, dirs_exist_ok=True)

python = root / "backend/.runtime/hermes/venv/bin/python"
subprocess.run([
    python, here / "package-runtime.py", root / "backend/integrations/hermes/source",
    src / "assets/hermes-runtime.zip",
], check=True)
if args.learning_lab:
    subprocess.run([
        python, here / "lab/python/tc_engine.py", src / "assets/hermes-runtime.zip",
        src / "python/tc_release.py",
    ], check=True)
interpreter = subprocess.check_output(
    [python, "-c", "import sys; print(sys._base_executable)"], text=True
).strip()

gradle = (root / "android/app/build.gradle.kts").read_text()
original_id = 'applicationId = "io.tingcue.lite"'
if gradle.count(original_id) != 1:
    raise ValueError("Could not identify the TingCue package ID")
gradle = gradle.replace(original_id, 'applicationId = "io.tingcue.lite.hermesprobe"')
gradle = gradle.replace("plugins {", 'plugins {\n    id("com.chaquo.python") version "17.2.0"', 1)
gradle += '\nchaquopy { defaultConfig { version = "3.12"; buildPython(' + json.dumps(interpreter) + ') } }\n'
# Only the instrumentation APK includes the offline provider fixture.
gradle += '\nandroid.sourceSets.getByName("androidTest") {\n'
for kind in ("java", "assets"):
    gradle += f"    {kind}.srcDir(" + json.dumps(str(here / "tests" / kind)) + ")\n"
gradle += "    assets.srcDir(" + json.dumps(str(here / "tests/learning")) + ")\n"
if args.learning_lab:
    gradle += "    java.srcDir(" + json.dumps(str(here / "tests/lab")) + ")\n"
gradle += "}\n"
if args.learning_lab:
    gradle += "android.buildFeatures.aidl = true\n"
(app / "build.gradle.kts").write_text(gradle)

ns = "http://schemas.android.com/apk/res/android"
ET.register_namespace("android", ns)
manifest = ET.parse(src / "AndroidManifest.xml")
application = manifest.find("application")
application.set(f"{{{ns}}}name", ".HermesApplication")
application.set(f"{{{ns}}}label", "TingCue Hermes Probe" if args.self_test_launcher else "TingCue")
if args.learning_lab:
    ET.SubElement(application, "service", {
        f"{{{ns}}}name": ".HermesLearningService", f"{{{ns}}}exported": "false",
        f"{{{ns}}}process": ":learning",
    })
original = application.find(f"activity[@{{{ns}}}name='.MainActivity']")
launcher = original.find("intent-filter")
if args.self_test_launcher:
    original.remove(launcher)
    probe = ET.SubElement(application, "activity", {
        f"{{{ns}}}name": ".ProbeActivity", f"{{{ns}}}exported": "true",
    })
    probe.append(launcher)
else:
    # Keep explicit shortcuts saved by older launchers working after an in-place upgrade.
    # The alias has no launcher filter and runs MainActivity without loading Python.
    ET.SubElement(application, "activity-alias", {
        f"{{{ns}}}name": ".ProbeActivity", f"{{{ns}}}exported": "true",
        f"{{{ns}}}targetActivity": ".MainActivity",
    })
manifest.write(src / "AndroidManifest.xml", encoding="utf-8")
