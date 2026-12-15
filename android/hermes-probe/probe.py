"""Exercise original Hermes APIs with synthetic data in the probe app's profile."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import sys
import tempfile
import uuid
import zipfile


def unpack(archive, base):
    with open(archive, "rb") as handle:
        digest = hashlib.file_digest(handle, "sha256").hexdigest()
    runtime = base / ("runtime-" + digest)
    if not runtime.is_dir():
        with tempfile.TemporaryDirectory(dir=base) as temp:
            staged = Path(temp) / "runtime"
            with zipfile.ZipFile(archive) as payload:
                payload.extractall(staged)
            for library in staged.rglob("*.so"):
                library.chmod(0o444)
            staged.rename(runtime)
    return runtime


def run(runtime, base):
    base = Path(str(base))
    runtime = Path(str(runtime))
    for folder in ("upstream", "deps"):
        entry = str(runtime / folder)
        if entry not in sys.path:
            sys.path.insert(0, entry)
    profile = base / "profile"
    profile.mkdir(exist_ok=True)
    os.environ["HERMES_HOME"] = str(profile)
    if Path("/system/bin/sh").exists():
        os.environ["SHELL"] = "/system/bin/sh"
    os.environ["TERMINAL_CWD"] = str(base)
    os.chdir(base)
    results = []

    def test(name, fn):
        try:
            results.append([name, "PASS", str(fn())])
        except Exception as exc:
            results.append([name, "FAIL", f"{type(exc).__name__}: {exc}"[:380]])

    def memory():
        from tools.memory_tool_store import MemoryStore
        token = "probe-" + uuid.uuid4().hex
        writer = MemoryStore(memory_enabled=False)
        assert writer.add("user", token)["success"], "Could not write user profile"
        reader = MemoryStore(memory_enabled=False)
        reader.load_from_disk()
        assert token in reader.user_entries, "Missing persisted preference"
        assert reader.remove("user", token, matched_entry=token)["success"], "Removal failed"
        return "USER.md add / reload / remove"

    session_id = uuid.uuid4().hex
    token = "tingcue" + uuid.uuid4().hex

    def sessions():
        from hermes_state import SessionDB
        db = SessionDB()
        try:
            db.create_session(session_id, "tingcue-probe")
            db.append_message(session_id, "user", token)
        finally:
            db.close()
        db = SessionDB()
        try:
            assert db.get_messages(session_id)[0]["content"] == token, "Wrong message"
        finally:
            db.close()
        return "SQLite session reopened"

    def search():
        from hermes_state import SessionDB
        db = SessionDB()
        try:
            hits = db.search_messages(token)
            assert any(row["session_id"] == session_id for row in hits), "Keyword lookup missed"
        finally:
            db.close()
        return "Keyword matched the saved session"

    def skill():
        from tools.skills_tool import skills_list, skill_view
        name = "grounded-citations"
        src = runtime / "upstream/skills/research" / name / "SKILL.md"
        dest = profile / "skills/research" / name
        dest.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(src, dest / "SKILL.md")
        listing = json.loads(skills_list())
        if not any(item["name"] == name for item in listing.get("skills", [])):
            raise RuntimeError(listing.get("error") or f"{name} missing in skills list")
        result = json.loads(skill_view(name, task_id=session_id))
        if "# Grounded Citations" not in result.get("content", ""):
            raise RuntimeError(result.get("error") or "Skill body missing")
        return "Listed and opened grounded-citations"

    def read():
        from tools.file_tools import read_file_tool
        path = base / "fixture.txt"
        path.write_text(token)
        result = json.loads(read_file_tool(str(path), task_id=session_id))
        if token not in result.get("content", ""):
            raise RuntimeError(result.get("error") or result.get("note") or "File contents missing")
        return "read_file returned private fixture"

    preference_seen = []

    def agent_loop():
        from probe_turn import run_turn
        preference_seen.append(run_turn())
        return "run_conversation -> skill_view -> content -> final reply"

    def recall_in_turn():
        if not preference_seen or not preference_seen[0]:
            raise RuntimeError("Persisted preference not observed in model context")
        return "A new agent included the saved preference in model context"

    test("Python", lambda: sys.version.split()[0])
    test("Hermes MemoryStore", memory)
    test("Hermes SessionDB", sessions)
    test("Hermes session search", search)
    test("Hermes Skills", skill)
    test("Hermes read_file", read)
    test("Hermes Agent import", lambda: __import__("run_agent").AIAgent.__name__)
    test("Hermes Agent turn (loopback fixture)", agent_loop)
    test("Hermes preference in next turn", recall_in_turn)
    for name in ["pydantic_core", "jiter", "psutil", "cryptography.hazmat.bindings._rust"]:
        test(name, lambda n=name: __import__(n, fromlist=["__name__"]).__name__)
    return json.dumps(results, ensure_ascii=False)
