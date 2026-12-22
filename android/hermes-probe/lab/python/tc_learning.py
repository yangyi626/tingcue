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
            write = operation == "publish"
            result = {"memory": _profile(home, request, write), "hits": _sessions(home, request, write)}
            if write and "skill" in request:
                from tc_skill import publish
                result["skill"] = publish(home, request["skill"])
        elif operation == "review":
            from tc_review import Review
            try:
                if "peer" in request:
                    from tc_skill import SkillReview
                    reviewer = SkillReview(relay, request)
                else:
                    reviewer = Review(relay, request["sample"])
            except (KeyError, TypeError, ValueError):
                return json.dumps({"stage": "rejected"})
            result = reviewer.run(home)
            result.update(sdkAttempts=reviewer.attempts, relayCalls=reviewer.count)
        else:
            raise ValueError("Unsupported operation")
    return json.dumps(result, ensure_ascii=False)


def _session_digest(sid, other, own):
    # Same unambiguous UTF-8 length prefixes as LearningKey in the Android authority.
    digest = hashlib.sha256()
    for field in ("session", sid, other, own):
        raw = field.encode()
        digest.update(str(len(raw)).encode() + b":" + raw)
    return digest.hexdigest()


def _sessions(home, request, write):
    """One physical database per scope. Only opaque references return over IPC."""
    import re
    import uuid
    import unicodedata
    from hermes_state import SessionDB
    from tools.session_search_tool import session_search

    def keys(text, legacy=False, indexing=False):
        # Hermes builds use different FTS tokenizers. Derive searchable index terms
        # from the permitted text only; never forward raw user FTS operators.
        if not legacy:
            text = unicodedata.normalize("NFKC", text)
        tokens = []
        for part in re.findall(r"[\u3400-\u9fff]+|[a-z0-9]+", text.casefold()):
            if "\u3400" <= part[0] <= "\u9fff":
                if indexing and not legacy:
                    tokens.extend(part)
                tokens.extend(part[i:i+2] for i in range(max(1, len(part)-1)))
            else:
                tokens.append(part)
        return list(dict.fromkeys("tc" + hashlib.sha256(t.encode()).hexdigest()[:20] for t in tokens))

    def terms_for(other, own):
        return " ".join(keys(own + " " + other, indexing=True))

    sessions = request.get("sessions", [])
    expected = {} if write else request.get("expectedSessions", {})
    queries = request.get("queries", [])
    if len(queries) > 30 or len(sessions) > 128 or len(expected) > 128:
        raise ValueError("Limit exceeded")
    if not write and not (home / "state.db").is_file():
        raise ValueError("Missing session database")
    with contextlib.closing(SessionDB()) as db:
        if write:
            for pair in sessions:
                sid = pair["id"]
                if str(uuid.UUID(sid)) != sid or sid in expected:
                    raise ValueError("Invalid reference")
                expected[sid] = _session_digest(sid, pair["other"], pair["self"])
                db.create_session(sid, "tingcue")
                # Respect speaker identity. The preceding statement is context only.
                db.append_message(sid, "assistant", pair["other"])
                db.append_message(sid, "user", pair["self"])
                db.append_message(sid, "user", terms_for(pair["other"], pair["self"]))
                db.end_session(sid, "finished")
        # A readable SQLite file may still be a stale or substituted projection. Validate all
        # permitted pairs, the role order and the derived search terms before invoking the tool.
        if db.session_count(include_archived=True) != len(expected):
            raise ValueError("Unexpected session count")
        for sid, digest in expected.items():
            rows = db.get_messages(sid, include_inactive=True, limit=4)
            if [r["role"] for r in rows] != ["assistant", "user", "user"]:
                raise ValueError("Invalid speaker order")
            other, own, terms = [r["content"] for r in rows]
            if digest != _session_digest(sid, other, own):
                raise ValueError("Invalid session contents")
            if terms != terms_for(other, own):
                # Existing projections only have bigrams. Keep their original search semantics
                # until the next authorized rebuild, without modifying a published database.
                if write or terms != " ".join(keys(own + " " + other, legacy=True)):
                    raise ValueError("Invalid session index")
        results = []
        for query in queries:
            if not isinstance(query, str) or len(query) > 120:
                raise ValueError("Invalid query")
            terms = keys(query)
            if not terms:
                results.append([])
                continue
            result = json.loads(session_search(query=" ".join(terms), db=db, limit=3, detail="full"))
            hits = [row["session_id"] for row in result["results"]]
            if any(sid not in expected for sid in hits):
                raise ValueError("Unexpected session hit")
            results.append(hits[:3])
        return results
