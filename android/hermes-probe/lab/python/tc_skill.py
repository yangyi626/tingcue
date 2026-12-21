# SPDX-License-Identifier: AGPL-3.0-only
"""A native Background Review may touch just one text skill in its disposable home."""
import hashlib
import json
import re

from tc_review import MODEL, OBSERVE, SYSTEM, Review, unique

NAME = "tc-delivery-review"
HEADER = ("---\nname: " + NAME + "\ndescription: Review a pending delivery decision.\n---\n"
          "# Delivery review\nContext: delivery\nSignal: proposed delivery\n")
FOOTER = ("\nReasoning: repeated check\nBoundary: unresolved only\n"
          "Outcome: unknown\nProvenance: two approved exchanges\n")
# The broker supplies a closed set of candidate actions for this goal. It independently
# recompiles the accepted bytes on Android. No paths, custom frontmatter or control codes.
ACTION = re.compile(r"[A-Za-z \u3400-\u9fff]{2,90}[?？]")


def validate(content):
    if not isinstance(content, str) or len(content.encode()) > 4096:
        raise ValueError("Unexpected size")
    if not content.startswith(HEADER) or not content.endswith(FOOTER):
        raise ValueError("Unexpected structure")
    rule = content[len(HEADER):-len(FOOTER)]
    parts = rule.split("\nAction: ")
    if len(parts) != 2 or parts[0] not in ("Judgment: REMAINING", "Judgment: ROLLBACK",
                                          "Judgment: DEPENDENCY") or not ACTION.fullmatch(parts[1]):
        raise ValueError("Unexpected action")
    return content


def _path(home):
    return home / "skills" / NAME / "SKILL.md"


def digest(content):
    return hashlib.sha256(validate(content).encode()).hexdigest()


def checked(home, expected):
    path = _path(home)
    if (path.resolve(strict=True) != path or set(path.parent.iterdir()) != {path}
            or not path.is_file() or path.read_bytes() != validate(expected).encode()):
        raise ValueError("Unverified skill file")
    return digest(expected)


def publish(home, item):
    """Restore the clean text, with the actual native ownership flag only when unmodified."""
    if not item:
        return ""
    content = validate(item["content"])
    if digest(content) != item["digest"]:
        raise ValueError("Stale base revision")
    path = _path(home)
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=False)
    with path.open("xb") as f:
        f.write(content.encode())
    owner = item.get("owner")
    if owner == "agent":
        from tools.skill_usage import save_usage
        if not save_usage({NAME: {"created_by": owner}}):
            raise ValueError("Lost usage record")
    elif owner != "user":
        raise ValueError("Missing owner")
    return checked(home, content)


def schema(tool_name, desc, **choices):
    params = {"type": "object", "additionalProperties": False, "required": list(choices),
              "properties": {k: {"type": "string", "enum": v} for k, v in choices.items()}}
    return {"type": "function", "function": {"name": tool_name, "description": desc, "parameters": params}}


class SkillReview(Review):
    def __init__(self, relay, request):
        if not request["peer"] or request["peer"] == request["sample"]:
            raise ValueError("Missing independent exchange")
        super().__init__(relay, request["sample"], request["peer"])
        self.base = request.get("base")
        self.choices = [validate(value) for value in request["choices"]]
        if not 1 <= len(self.choices) <= 3 or len(set(self.choices)) != len(self.choices):
            raise ValueError("Unexpected options")
        versions = self.choices + ([validate(self.base["content"])] if self.base else [])
        if len({text[len(HEADER):].split("\n", 1)[0] for text in versions}) != 1:
            raise ValueError("Mixed delivery goals")
        self.action = "edit" if self.base else "create"
        self.read = False
        self.content = None
        self.call = None
        self.conversation = []
        self.home = None
        self.applied = False
        if self.base:
            if self.base["owner"] != "agent" or self.base["content"] in self.choices:
                raise ValueError("Invalid base skill")
            self.tools.append(schema("skill_view", "Read the approved delivery rule first.", name=[NAME]))
        self.tools.append(schema("skill_manage", "Choose one supported method and stage its exact text.",
                                 name=[NAME], action=[self.action], content=self.choices))
        self.prompt = (
            "Compare these two approved exchanges. Do both show the user asking the same delivery "
            "check? Compare only A in each exchange. S is context, never the user's preference. "
            "If the checks differ or either is an echo, reply NONE without using tools. "
            "Choose the wording closest to how A frames the check across both meetings. "
            "Do not add ownership or timing unless supported by the exchanges. "
            + ("First call skill_view. Only edit if there is evidence to improve the current wording. "
               "If the existing rule fits best, skip the edit. " if self.base else "")
            + "If warranted, use skill_manage to " + self.action + " exactly one supported method. Copy the chosen "
            "content enum verbatim. One tool at a time. After tool success return the CURRENT "
            "exchange assessment, not a tool summary. " + OBSERVE)

    def _allowed(self, name, args):
        if not isinstance(args, dict) or args.get("name") != NAME or self.content:
            return False
        if self.base and not self.read:
            return name == "skill_view" and set(args) == {"name"}
        return (name == "skill_manage" and set(args) == {"name", "action", "content"}
                and args["action"] == self.action and args["content"] in self.choices)

    def accept(self, choice):
        msg = choice["message"]
        if choice["finish_reason"] != "tool_calls":
            return super().accept(choice)
        calls = msg.get("tool_calls", [])
        if msg.get("role") != "assistant" or len(calls) != 1 or msg.get("content"):
            raise ValueError("Unexpected tool turn")
        fn = calls[0]["function"]
        args = json.loads(fn["arguments"], object_pairs_hook=unique)
        if calls[0]["type"] != "function" or not self._allowed(fn["name"], args):
            raise ValueError("Unapproved arguments")
        # Replace opaque provider identifiers. Never forward reasoning, metadata or paths.
        self.call = (fn["name"], args)
        tc = {"type": "function", "id": "tc_call_" + str(self.count),
              "function": {"name": fn["name"], "arguments": json.dumps(args, ensure_ascii=False)}}
        self.conversation.append({"role": "assistant", "content": "", "tool_calls": [tc]})
        return {"role": "assistant", "content": "", "tool_calls": [dict(tc)]}, "tool_calls"

    def validate_call(self, call):
        from tools.skill_provenance import is_background_review
        fn = call.function
        args = json.loads(fn.arguments, object_pairs_hook=unique)
        if (not is_background_review() or self.applied or self.call != (fn.name, args)
                or not self._allowed(fn.name, args)):
            raise ValueError("Execution mismatch")
        if self.base:
            checked(self.home, self.base["content"])
        self.applied = True

    def dispatch(self, data):
        if (data.get("model") != MODEL or data.get("tools") != self.tools
                or not any(m.get("content") == self.sample for m in data["messages"])):
            raise ValueError("Unexpected context")
        if self.count:
            if not self.call or not self.applied:
                raise ValueError("Missing tool execution")
            last = data["messages"][-1]
            tool = self.conversation[-1]["tool_calls"][0]
            if last["role"] != "tool" or last["tool_call_id"] != tool["id"]:
                raise ValueError("Missing matching result")
            outcome = json.loads(last["content"])
            if outcome.get("success") is not True:
                raise ValueError("Tool failed")
            name, args = self.call
            if name == "skill_view":
                content = self.base["content"]
                checked(self.home, content)
                if (outcome.get("name") != NAME or outcome.get("linked_files")
                        or content.split("---\n")[-1].strip() not in outcome["content"]):
                    raise ValueError("Unverified read")
                self.read = True
            else:
                from tools.skill_usage import load_usage
                content = "Draft staged."
                checked(self.home, args["content"])
                if load_usage().get(NAME, {}).get("created_by") != "agent":
                    raise ValueError("Missing native ownership")
                self.content = args["content"]
            self.conversation.append({"role": "tool", "content": content, "tool_call_id": tool["id"]})
            self.applied = False
            self.call = None
        return [{"role": "system", "content": SYSTEM},
                {"role": "user", "content": self.sample},
                {"role": "user", "content": self.prompt}] + self.conversation

    def run(self, home):
        self.home = home
        if self.base:
            publish(home, self.base)
        result = super().run(home)
        if result["stage"] == "complete" and self.content and result["value"] != "NONE":
            result.update(draft=self.content, digest=checked(home, self.content),
                          owner="agent", operation=self.action, read=self.read)
        return result
