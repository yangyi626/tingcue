# SPDX-License-Identifier: AGPL-3.0-only
"""Instrumentation APK only. Run real AIAgent and intercept only HTTP transport."""
import json
import os
import socket
import sys
import logging
import style
from pathlib import Path

initial_path = sys.path.copy()
saved_unpack = style.unpack
original_connect = socket.socket.connect
initial_home = os.environ.get("HERMES_HOME")
current = None
received = []
archives = 0
profiles = []
faults = []
client = None
original_send = None


def offline(*args, **kwargs):
    faults.append("unexpected connection")
    raise OSError("offline fixture")


def expected(sample, reply):
    global current
    current = str(sample), str(reply)


def respond(self, request, **kwargs):
    import httpx

    data = json.loads(request.read())
    messages = data.get("messages", [])
    content = json.dumps(messages, ensure_ascii=False)
    index = len(received)
    received.append(index)
    profiles.append(os.environ.get("HERMES_HOME"))
    if request.url.host != "api.deepseek.com" or request.url.path != "/v1/chat/completions":
        faults.append("unexpected endpoint")
    if request.headers.get("authorization") != "Bearer offline-test":
        faults.append("wrong test credential")
    if data.get("tools") or any(m.get("role") == "tool" for m in messages):
        faults.append("unexpected tool")
    if (current[0] not in content or "EXCLUDED_MEETING_CONTENT" in content
            or "PREVIOUS_PRIVATE_NOTE" in content):
        faults.append("wrong meeting context")
    if index and "先讲结论" in content:
        faults.append("earlier statement retained")
    msg = {"role": "assistant", "content": current[1]}
    common = {"id": "offline", "model": data["model"], "created": 1}
    if not data.get("stream"):
        choice = {"index": 0, "message": msg, "finish_reason": "stop"}
        return httpx.Response(200, request=request, json=dict(common, object="chat.completion", choices=[choice]))
    chunks = []
    for delta, finish in [(msg, None), ({}, "stop")]:
        event = dict(common, object="chat.completion.chunk",
                     choices=[{"index": 0, "delta": delta, "finish_reason": finish}])
        chunks.append("data: " + json.dumps(event) + "\n\n")
    return httpx.Response(200, request=request, headers={"Content-Type": "text/event-stream"},
                          content=("".join(chunks)+"data: [DONE]\n\n").encode())


def observe_unpack(archive, base):
    global archives, client, original_send
    archives += 1
    result = saved_unpack(archive, base)
    if client is None:
        sys.path.insert(0, str(result / "deps"))
        import httpx
        client = httpx.Client
        original_send = client.send
        client.send = respond
    return result


def exercise_failure(runtime, directory):
    import hermes_logging

    setup = hermes_logging.setup_logging
    level = logging.root.manager.disable

    class Broken:
        def __str__(self):
            profiles.append(os.environ.get("HERMES_HOME"))
            raise ValueError("offline fixture")

    try:
        style.extract(runtime, directory, "offline-test", Broken(), "en")
    except ValueError as exc:
        if str(exc) != "offline fixture":
            raise
    else:
        faults.append("missing exception")
    if setup is not hermes_logging.setup_logging or level != logging.root.manager.disable:
        faults.append("logging not restored")
    if os.environ.get("HERMES_HOME") != initial_home or Path(profiles[-1]).exists():
        faults.append("failed session not cleaned up")


def finish():
    sys.path[:] = initial_path
    socket.socket.connect = original_connect
    style.unpack = saved_unpack
    if client is not None:
        client.send = original_send
    if initial_home != os.environ.get("HERMES_HOME"):
        faults.append("environment not restored")
    if len(set(profiles)) != len(profiles):
        faults.append("reused profile")
    for i,p in enumerate(profiles):
        if not p:
            faults.append("missing profile")
        elif Path(p).exists():
            entries = list(Path(p).rglob("*"))
            faults.append("residue in profile " + str(i) + " " + str([str(f.relative_to(p)) for f in entries[:10]]))
            for f in entries:
                if f.is_file() and f.stat().st_size < 1_000_000:
                    content = f.read_bytes()
                    if any(token.encode() in content for token in ("offline-test", "先讲结论", "concise answer")):
                        faults.append("synthetic content on disk")
    return json.dumps(dict(archives=archives, requests=len(received), profiles=len(profiles), faults=faults))


socket.socket.connect = offline
style.unpack = observe_unpack
