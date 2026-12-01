"""Is a new task the same as one PAA already has (same thing to do, maybe worded differently or from another person)?"""
from __future__ import annotations

import json
import urllib.request

SCHEMA = {"type": "object", "properties": {"same": {"type": "integer"}}, "required": ["same"]}

SYSTEM = """You check a to-do list for duplicates. Existing open tasks (index: title, due):
{existing}

New task: "{title}" (due: {due})

Is the new task the SAME piece of work as one of the existing tasks — the same action on the same thing for the same
person, even if worded differently, in another language, or asked by someone else (e.g. "Send 500rs to Shreya Di" =
"Pay Shreya Di 500"; "Submit DBMS assignment" = "DBMS assignment submission")? Different subjects, people, amounts or
clearly different occasions are NOT the same ("Send biology file" ≠ "Send chemistry file"; "Call Ravi" ≠ "Call Riya").
Reply as JSON: {{"same": index of the matching task, or -1}}"""


def same(llm_url: str, title: str, due: str, existing: list[dict], timeout: float = 30) -> int:
    lines = "\n".join(f"{i}: {str(e.get('title', ''))[:120]}, {str(e.get('due') or 'no deadline')[:30]}" for i, e in enumerate(existing[:30]))
    if not lines:
        return -1
    body = json.dumps({
        "messages": [{"role": "system", "content": SYSTEM.format(existing=lines, title=title[:200].replace('"', "'"), due=due or "no deadline")},
                     {"role": "user", "content": "Answer."}],
        "temperature": 0, "max_tokens": 30, "chat_template_kwargs": {"enable_thinking": False},
        "lora": [{"id": 0, "scale": 0.0}],
        "response_format": {"type": "json_schema", "json_schema": {"name": "same", "schema": SCHEMA}},
    }).encode()
    req = urllib.request.Request(llm_url.rstrip("/") + "/v1/chat/completions", body, {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        i = int(json.loads(json.loads(r.read())["choices"][0]["message"]["content"]).get("same", -1))
    return i if 0 <= i < min(len(existing), 30) else -1
