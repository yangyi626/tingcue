# SPDX-License-Identifier: AGPL-3.0-only
"""One interpreter per private service lifetime. No imports of Hermes before binding its home."""
import contextlib
import hashlib
import json
import logging
import os
from pathlib import Path
import socket
import sys


def _deny(*args, **kwargs):
    raise PermissionError("Only the application broker may send a request")


def _home(runtime, home):
    # The private service is disposable. Never import this module in the live app process.
    os.umask(0o077)
    os.chdir(home)
    for k in ("HERMES_HOME", "HOME", "TMPDIR", "XDG_CACHE_HOME", "XDG_CONFIG_HOME"):
        os.environ[k] = str(home)
    for folder in ("upstream", "deps"):
        sys.path.insert(0, str(runtime / folder))
    logging.disable(logging.CRITICAL)
    socket.socket.connect = socket.socket.connect_ex = socket.create_connection = _deny
    import hermes_logging
    hermes_logging.setup_logging = lambda **_: home / "logs"


def _profile(home, request, write):
    from tools.memory_tool_store import MemoryStore
    store = MemoryStore(memory_enabled=False)
    store.load_from_disk()
    if write:
        for entry in request.get("preferences", []):
            if not store.add("user", entry)["success"]:
                raise ValueError("Cannot project preference")
        store = MemoryStore(memory_enabled=False)
        store.load_from_disk()
        if store.user_entries != request.get("preferences", []):
            raise ValueError("Incomplete user profile")
    # Never export the profile's text to the UI or to a model.
    return hashlib.sha256("\n".join(store.user_entries).encode()).hexdigest()


def run(runtime, directory, operation, payload, relay):
    home = Path(str(directory)).resolve(strict=True)
    request = json.loads(str(payload))
    with open(os.devnull, "w") as sink, contextlib.redirect_stdout(sink), contextlib.redirect_stderr(sink):
        _home(Path(str(runtime)), home)
        operation = str(operation)
        if operation in ("publish", "search"):
            result = {"memory": _profile(home, request, operation == "publish")}
        else:
            raise ValueError("Unsupported operation")
    return json.dumps(result, ensure_ascii=False)
