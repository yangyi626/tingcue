"""Edit the dedicated native Hermes user profile. No meeting or model input."""

import json
import os
import sys

from tools.memory_tool_store import ENTRY_DELIMITER, MemoryStore


def main():
    os.umask(0o077)
    request = json.load(sys.stdin)
    store = MemoryStore(memory_enabled=False)
    old = request.get("previous")
    new = request.get("text")
    if old is not None or new is not None:
        if new is not None and ENTRY_DELIMITER in new:
            return {"error": "preferenceRejected"}
        if old is None:
            result = store.add("user", new)
        elif new is None:
            result = store.remove("user", old, matched_entry=old)
        else:
            result = store.replace("user", old, new, matched_entry=old)
        if not result["success"]:
            store.load_from_disk()
            if old is not None and old not in store.user_entries:
                return {"error": "preferenceChanged"}
            return {"error": "preferenceRejected"}
    store.load_from_disk()
    return {"entries": store.user_entries, "snapshot": store.format_for_system_prompt("user") or ""}


if __name__ == "__main__":
    print(json.dumps(main()))
