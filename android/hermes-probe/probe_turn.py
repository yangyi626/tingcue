"""A deterministic local model fixture. Only Hermes executes the tool."""
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread
import uuid


def run_turn():
    from run_agent import AIAgent
    from tools.memory_tool_store import MemoryStore
    saw_skill_body = False
    saw_preference = False
    preference = "TingCue synthetic preference " + uuid.uuid4().hex
    store = MemoryStore(memory_enabled=False)
    assert store.add("user", preference)["success"], "Could not save fixture preference"

    class Endpoint(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            nonlocal saw_skill_body, saw_preference
            request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            saw_preference |= any(
                m.get("role") in {"system", "developer"} and preference in str(m.get("content"))
                for m in request["messages"]
            )
            outputs = [m for m in request["messages"] if m["role"] == "tool"]
            if outputs:
                saw_skill_body = "# Grounded Citations" in str(outputs[-1]["content"])
                message = {"role": "assistant", "content": "verified" if saw_skill_body else "missing"}
                finish = "stop"
            else:
                tool = {"name": "skill_view", "arguments": json.dumps({"name": "grounded-citations"})}
                call = {"id": "probe1", "type": "function", "function": tool}
                message = {"role": "assistant", "content": "", "tool_calls": [call]}
                finish = "tool_calls"

            common = {"id": "probe", "model": request["model"], "created": 1}
            self.send_response(200)
            if request.get("stream"):
                self.send_header("Content-Type", "text/event-stream")
                self.end_headers()
                if "tool_calls" in message:
                    message["tool_calls"][0]["index"] = 0
                for delta, stop in [(message, None), ({}, finish)]:
                    choice = {"index": 0, "delta": delta, "finish_reason": stop}
                    payload = dict(common, object="chat.completion.chunk", choices=[choice])
                    self.wfile.write(("data: " + json.dumps(payload) + "\n\n").encode())
                self.wfile.write(b"data: [DONE]\n\n")
            else:
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                choice = {"index": 0, "message": message, "finish_reason": finish}
                payload = dict(common, object="chat.completion", choices=[choice])
                self.wfile.write(json.dumps(payload).encode())

    with ThreadingHTTPServer(("127.0.0.1", 0), Endpoint) as endpoint:
        thread = Thread(target=endpoint.serve_forever, daemon=True)
        thread.start()
        try:
            agent = AIAgent(
                base_url=f"http://127.0.0.1:{endpoint.server_port}/v1",
                api_key="local-fixture", provider="custom", model="probe-model",
                enabled_toolsets=["skills", "memory"], max_iterations=3, run_budget_seconds=20,
                skip_context_files=True, skip_memory=False, skip_background_review=True,
                quiet_mode=True,
            )
            try:
                result = agent.run_conversation("Open the grounded-citations skill.")
                if not saw_skill_body or result.get("final_response", "").strip() != "verified":
                    raise RuntimeError(str(result.get("error") or "Tool result did not reach local endpoint")[:200])
            finally:
                agent.close()
        finally:
            endpoint.shutdown()
            thread.join()
            store.remove("user", preference, matched_entry=preference)
    return saw_preference
