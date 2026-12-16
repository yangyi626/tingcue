# SPDX-License-Identifier: AGPL-3.0-only
"""Instrumentation-only smoke test. Real Hermes; no external model or socket."""
import contextlib
import json
import os
from pathlib import Path
import socket
import sys
import uuid


def exercise(runtime, root):
    root = Path(str(root)).resolve()
    before = os.environ.get("HERMES_HOME")
    old = sys.path[:]
    os.environ["HERMES_HOME"] = str(root)
    if runtime:
        for folder in ("upstream", "deps"):
            sys.path.insert(0, str(Path(str(runtime)) / folder))
    def deny(*args, **kwargs):
        raise AssertionError("Network access is not allowed")
    connect = socket.socket.connect
    socket.socket.connect = deny
    try:
        return check(root)
    finally:
        socket.socket.connect = connect
        sys.path[:] = old
        if before is None:
            os.environ.pop("HERMES_HOME", None)
        else:
            os.environ["HERMES_HOME"] = before


def check(root):
    from tools.memory_tool_store import MemoryStore
    token = "onboarding" + uuid.uuid4().hex
    assert MemoryStore(memory_enabled=False).add("user", token)["success"]
    store = MemoryStore(memory_enabled=False)
    store.load_from_disk()
    assert token in store.user_entries
    from hermes_state import SessionDB
    from tools.session_search_tool import session_search
    sid = uuid.uuid4().hex
    with contextlib.closing(SessionDB()) as db:
        db.create_session(sid, "tingcue")
        db.append_message(sid, "user", token)
        db.end_session(sid, "finished")
    with contextlib.closing(SessionDB()) as db:
        assert db.search_messages(token)[0]["session_id"] == sid
        hits = json.loads(session_search(query=token, db=db, detail="full"))
        assert hits["results"][0]["session_id"] == sid
        assert db.delete_session(sid)
    from tools.skill_manager_tool import skill_manage
    from tools.skills_tool import skill_view
    name = "tc-smoke-" + uuid.uuid4().hex[:8]
    content = f"---\nname: {name}\ndescription: Check an open dependency during delivery review\n---\n\n# Delivery review\nAsk first about the interface.\n"
    def change(action, **kwargs):
        result = json.loads(skill_manage(action, name, **kwargs))
        assert result.get("success"), result
    change("create", content=content)
    assert "interface" in skill_view(name)
    change("edit", content=content.replace("interface", "vendor"))
    assert "vendor" in (root / "skills" / name / "SKILL.md").read_text()
    change("delete")

    from run_agent import AIAgent
    from agent.background_review import spawn_background_review_thread
    import httpx
    seen = []
    send = httpx.Client.send

    def respond(client, request, **kwargs):
        data = json.loads(request.read())
        assert token in str(data["messages"])
        seen.append(1)
        body = {"id": "smoke", "model": data["model"], "created": 1}
        msg = {"role": "assistant", "content": "NONE"}
        if data.get("stream"):
            events = ""
            for delta, stop in [(msg, None), ({}, "stop")]:
                event = dict(body, object="chat.completion.chunk", choices=[
                    {"index": 0, "delta": delta, "finish_reason": stop}
                ])
                events += "data: " + json.dumps(event) + "\n\n"
            return httpx.Response(200, request=request, headers={"Content-Type": "text/event-stream"},
                                  content=(events + "data: [DONE]\n\n").encode())
        return httpx.Response(200, request=request, json=dict(body, object="chat.completion",
                choices=[{"index": 0, "message": msg, "finish_reason": "stop"}]))

    httpx.Client.send = respond
    try:
        agent = AIAgent(base_url="https://api.deepseek.com/v1", api_key="offline-transport",
                        provider="custom", model="deepseek-flash", enabled_toolsets=["skills"],
                        max_iterations=1, run_budget_seconds=15, skip_context_files=True,
                        skip_memory=True, skip_background_review=True, save_trajectories=False,
                        quiet_mode=True, cwd=str(root))
        try:
            target, prompt = spawn_background_review_thread(
                agent, [{"role": "user", "content": token}, {"role":"assistant","content":"Noted"}],
                review_skills=True, task_cfg={})
            target()
            assert len(seen) == 1
        finally:
            agent.close()
    finally:
        httpx.Client.send = send
    return "MemoryStore,SessionDB,session_search,skill_manage,background_review"


if __name__ == "__main__":
    from tempfile import TemporaryDirectory
    with TemporaryDirectory() as root:
        print(exercise("", root))
