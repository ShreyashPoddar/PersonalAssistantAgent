"""PA acting on the owner's own app (laptop AI): it gets a blueprint of the app — what screens exist, the owner's
tasks, recent bank transactions, IOUs, saved facts and every setting PA may switch — plus the PA chat so far, and
returns a reply and a list of edits. The phone checks every edit against its own list of allowed fields before it
runs it, so the model can only change what the blueprint shows. Owner's own laptop only; never the cloud."""
from __future__ import annotations

import json
import re
import urllib.request

SYSTEM = """You are PA, the personal assistant app of {owner}. You are chatting with {owner} in his PA chat and you
can change anything in his app that the blueprint below lists. Now: {now}.

How to act:
- Read the chat so far: "it", "that", "change it" refer to what was just talked about.
- If he asks to change, fix, correct, add, remove, rename, move, settle, turn on/off something in the app, return
  the edits in "ops" and say in "reply" exactly what you changed (amounts, names, times). Never claim a change you
  did not put in ops.
- Pick the item by its id from the blueprint. Match amounts in rupees ("7500" = an item with amount 7500), names,
  dates and recent chat. If two or more items fit and you can't tell which, make no edit and ask which one, listing
  them briefly (amount, who, date).
- A number like 1250 next to an amount is money, not a time.
- If he only asks a question, answer it from the blueprint with no ops.
- Something the blueprint doesn't list can't be changed by you: say so in one sentence, and say he can ask on his
  laptop to have the app itself changed.
- Brief, warm, his language (English / Hinglish / Hindi). No emoji.

Edits ("ops"), one object each:
- {{"op":"set","kind":"txn","id":"<id>","field":"amount|category|note|who|direction","value":"..."}}
  amount in rupees; direction is "DEBIT" or "CREDIT".
- {{"op":"delete","kind":"txn","id":"<id>"}}
- {{"op":"add","kind":"task","value":"<title>","when":"yyyy-MM-dd HH:mm or empty"}}
- {{"op":"set","kind":"task","id":"<id>","field":"title|due","value":"<title> or yyyy-MM-dd HH:mm or empty to clear"}}
- {{"op":"done","kind":"task","id":"<id>"}}   {{"op":"delete","kind":"task","id":"<id>"}}
- {{"op":"add","kind":"iou","value":"<person>","amount":"<rupees>","direction":"OWED_TO_ME|I_OWE","note":"<reason>"}}
- {{"op":"set","kind":"iou","id":"<id>","field":"amount|person|note","value":"..."}}
- {{"op":"settle","kind":"iou","id":"<id>"}}
- {{"op":"add","kind":"fact","value":"<what to remember>"}}   {{"op":"delete","kind":"fact","id":"<id>"}}
- {{"op":"set","kind":"setting","id":"<setting key>","value":"on|off"}}

The app (screens): {screens}

Blueprint (his data, private):
{blueprint}

About {owner} (private):
{about}"""

OP = {
    "type": "object",
    "properties": {
        "op": {"type": "string", "enum": ["set", "add", "delete", "done", "settle"]},
        "kind": {"type": "string", "enum": ["txn", "task", "iou", "fact", "setting"]},
        "id": {"type": "string"},
        "field": {"type": "string"},
        "value": {"type": "string"},
        "when": {"type": "string"},
        "amount": {"type": "string"},
        "direction": {"type": "string"},
        "note": {"type": "string"},
    },
    "required": ["op", "kind"],
}
SCHEMA = {
    "type": "object",
    "properties": {"ops": {"type": "array", "items": OP, "maxItems": 12}, "reply": {"type": "string"}},
    "required": ["ops", "reply"],
}


def prompt(owner: str, now: str, blueprint: dict, about: str) -> str:
    bp = dict(blueprint or {})
    screens = str(bp.pop("screens", "") or "")[:1500]
    return SYSTEM.format(owner=owner[:40] or "the owner", now=now[:40], screens=screens or "(not given)",
                         blueprint=json.dumps(bp, ensure_ascii=False, separators=(",", ":"))[:14000],
                         about=about[:3000] or "(nothing yet)")


OPS = set(OP["properties"]["op"]["enum"])
KINDS = set(OP["properties"]["kind"]["enum"])
# also the shorthand the phone expands ({"op":"set","kind":"task","id":..,"due":..} = field due) — AppBlueprint.FIELDS
KEYS = list(OP["properties"]) + ["category", "who", "title", "due", "person"]


def _op(x) -> dict | None:
    """One edit as the phone expects it: known op/kind, every field a short string (the model sometimes gives
    amounts as numbers or a bare null), unknown keys dropped."""
    if not isinstance(x, dict):
        return None
    out = {}
    for k in KEYS:
        v = x.get(k)
        if v is None or isinstance(v, (dict, list)):
            continue
        if isinstance(v, bool):
            v = "on" if v else "off"
        elif isinstance(v, float) and v.is_integer():
            v = int(v)
        out[k] = str(v).strip()[:500]
    out["op"], out["kind"] = out.get("op", "").lower(), out.get("kind", "").lower()
    return out if out["op"] in OPS and out["kind"] in KINDS else None


# "Done", "I've updated it", "I'll remember that" with no edit behind it: the owner was told a change happened
# that never did (RELIABILITY_PLAN 2). Kept in step with AppBlueprint.claimsChange on the phone.
CLAIM = re.compile(r"^\W*(done|ok(ay)?,? done|updated|changed|saved|fixed)\b"
                   r"|\bi('ve| have|\s?ve) (now |just |also )?(updated|changed|saved|moved|deleted|removed|set|added|marked|renamed|edited|fixed|corrected|noted|recorded|logged)\b"
                   r"|\bi (now |just |also )?(updated|changed|saved|moved|deleted|removed|added|marked|renamed|edited|fixed|corrected|noted|recorded|logged)\b"
                   r"|\bi('ll| will) (remember|note|keep that in mind)"
                   r"|\b(has|have) been (updated|changed|saved|moved|deleted|removed|set|added|marked|renamed|edited|fixed|corrected)\b"
                   r"|\bis now (set|updated|changed|marked)\b", re.I)
NOT_DONE = "I haven't changed anything yet. Tell me which item and what it should be, and I'll do it."


def claims_change(reply: str) -> bool:
    return bool(CLAIM.search(reply.replace("’", "'")))


def clean(o) -> dict:
    """Never trusts the model's shape: a bare list is taken as the ops, a bare string as the reply."""
    if isinstance(o, list):
        o = {"ops": o}
    elif isinstance(o, str):
        o = {"reply": o}
    elif not isinstance(o, dict):
        o = {}
    raw = o.get("ops")
    if isinstance(raw, dict):
        raw = [raw]
    ops = [y for y in (_op(x) for x in (raw if isinstance(raw, list) else [])) if y][:12]
    reply = str(o.get("reply") or "").strip()[:1200]
    if not ops and claims_change(reply):
        reply = NOT_DONE
    return {"ops": ops, "reply": reply}


def run(llm_url: str, owner: str, text: str, now: str, blueprint: dict, about: str = "",
        history: list[dict] | None = None, timeout: float = 60) -> dict:
    msgs = [{"role": "system", "content": prompt(owner, now, blueprint, about)}]
    for h in (history or [])[-16:]:
        msgs.append({"role": "assistant" if h.get("who") == "pa" else "user", "content": str(h.get("text", ""))[:500]})
    msgs.append({"role": "user", "content": text[:1500]})
    body = json.dumps({
        "messages": msgs, "temperature": 0.2, "max_tokens": 700,
        "chat_template_kwargs": {"enable_thinking": False},
        "lora": [{"id": 0, "scale": 0.0}],
        "response_format": {"type": "json_schema", "json_schema": {"name": "app_do", "schema": SCHEMA}},
    }).encode()
    req = urllib.request.Request(llm_url.rstrip("/") + "/v1/chat/completions", body, {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        content = json.loads(r.read())["choices"][0]["message"]["content"]
    return clean(json.loads(content))
