"""PAA hub (P4-T1): a small HTTPS service on the owner's laptop that the phone talks to over the home network.

    python hub/server.py [--port 8765] [--state ~/.paa-hub]

First run creates a self-signed certificate and a random token in --state (outside the repo) and prints the pairing
payload: {"host", "port", "token", "cert_sha256"}. The phone stores it, pins the certificate and sends the token as
"Authorization: Bearer <token>" on every call. Endpoints: GET /health, POST /pair (token check), POST /extract
(chat → to-dos with the laptop's model, see below). Later tasks add the call bridge and voice agent. Data stays on the
owner's LAN; nothing is sent to any third party, and no message text is logged or stored.

/extract: {"prompt": <the phone's task prompt>} → {"output": <verdict JSON text>, "model": ...}. The hub forwards it to
a llama.cpp server on THIS machine (--llm, localhost only), output forced to the verdict schema. --llm-prompt rules
(an untrained model: the data teacher's rules as system prompt) or student (a model fine-tuned on PAA's prompt).
"""
import argparse
import hashlib
import hmac
import json
import os
import secrets
import socket
import ssl
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

VERSION = "0.2"
MAX_BODY = 64 * 1024
sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "train"))


def openssl() -> str:
    """openssl on PATH, else the one Git for Windows ships (plain PowerShell doesn't have it on PATH)."""
    import shutil
    for c in (shutil.which("openssl"), r"C:\Program Files\Git\usr\bin\openssl.exe", r"C:\Program Files\Git\mingw64\bin\openssl.exe"):
        if c and Path(c).exists():
            return c
    sys.exit("openssl not found: install Git for Windows (it includes openssl) or add openssl to PATH")


def ensure_state(state: Path) -> tuple[Path, Path, str]:
    """Cert, key and token in [state]; created once (openssl), reused after."""
    state.mkdir(parents=True, exist_ok=True)
    cert, key, tok = state / "hub.crt", state / "hub.key", state / "token"
    if not (cert.exists() and key.exists()):
        subprocess.run([openssl(), "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
                        "-nodes", "-keyout", str(key), "-out", str(cert), "-days", "3650", "-subj", "/CN=paa-hub"],
                       check=True, capture_output=True)
    if not tok.exists():
        tok.write_text(secrets.token_urlsafe(32))
    try:
        os.chmod(key, 0o600); os.chmod(tok, 0o600)
    except OSError:
        pass
    return cert, key, tok.read_text().strip()


def cert_sha256(cert: Path) -> str:
    der = ssl.PEM_cert_to_DER_cert(cert.read_text())
    return hashlib.sha256(der).hexdigest()


def tailscale_ip() -> str | None:
    """This machine's Tailscale IPv4 (100.64.0.0/10), or None when Tailscale is not installed / not connected."""
    import ipaddress
    import shutil
    exe = shutil.which("tailscale") or next((p for p in (r"C:\Program Files\Tailscale\tailscale.exe",) if Path(p).exists()), None)
    if not exe:
        return None
    try:
        out = subprocess.run([exe, "ip", "-4"], capture_output=True, text=True, timeout=10).stdout.split()
    except (OSError, subprocess.SubprocessError):
        return None
    cgnat = ipaddress.ip_network("100.64.0.0/10")
    return next((ip for ip in out if ipaddress.ip_address(ip) in cgnat), None)


def wait_for_tailscale(timeout: float, probe=tailscale_ip, sleep=time.sleep, step: float = 5.0) -> str | None:
    """Tailscale often connects a minute after logon/reboot; poll instead of exiting at once."""
    waited = 0.0
    while True:
        ip = probe()
        if ip or waited >= timeout:
            return ip
        if waited == 0:
            print(f"waiting up to {int(timeout)} s for Tailscale to connect ...", flush=True)
        sleep(step)
        waited += step


def lan_ip() -> str:
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("10.255.255.255", 1))  # no packet is sent; picks the outgoing interface
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


def pairing_payload(host: str, port: int, token: str, fp: str) -> dict:
    return {"v": 1, "host": host, "port": port, "token": token, "cert_sha256": fp}


def authorized(header: str | None, token: str) -> bool:
    if not header or not header.startswith("Bearer "):
        return False
    return hmac.compare_digest(header[len("Bearer "):].strip(), token)


def owner_from_prompt(prompt: str) -> tuple:
    """'Owner: Shreyash or Shreyas, batch 2028' line of the phone's prompt -> ('Shreyash or Shreyas', 2028)."""
    for line in prompt.splitlines():
        if line.startswith("Owner: "):
            names, _, batch = line[len("Owner: "):].rpartition(", batch ")
            return (names or "the owner"), int(batch) if batch.strip().isdigit() else 2028
    return "the owner", 2028


MODE_FILE = Path.home() / ".paa-hub" / "llm_mode"


def current_mode(default: str) -> str:
    """~/.paa-hub/llm_mode ("rules" | "student") switches the prompt without restarting the hub (a new adapter)."""
    try:
        m = MODE_FILE.read_text().strip()
        return m if m in ("rules", "student") else default
    except OSError:
        return default


def llm_messages(prompt: str, mode: str) -> list:
    if mode == "student":
        return [{"role": "user", "content": prompt}]
    from gen_data import RULES
    names, year = owner_from_prompt(prompt)
    return [{"role": "system", "content": RULES.format(names=names, year=year)}, {"role": "user", "content": prompt + "\nJSON:"}]


def ask_llm(url: str, mode: str, prompt: str, timeout: float = 60) -> str:
    import urllib.request
    from eval_real import VERDICT_SCHEMA
    body = json.dumps({"messages": llm_messages(prompt, mode), "temperature": 0, "max_tokens": 500, "chat_template_kwargs": {"enable_thinking": False},
                       "response_format": {"type": "json_schema", "json_schema": {"name": "verdict", "schema": VERDICT_SCHEMA}}}).encode()
    req = urllib.request.Request(url.rstrip("/") + "/v1/chat/completions", body, {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read())["choices"][0]["message"]["content"]


# Priority gate: requests PA is replying with vs. work that can wait a few seconds
FOREGROUND = {"/guest", "/owner_pa", "/owner_chat", "/app_do", "/pa/turn", "/command", "/self_reply", "/call/assist", "/call/agent/start",
              "/call/agent/hear", "/call/plan", "/screen_task", "/ask/answer", "/ask/plan"}
BACKGROUND = {"/extract", "/compact", "/task_same", "/me/infer", "/srm/parse", "/srm/sp"}
_GATE = threading.Condition()
_BUSY = [0]


def make_handler(token: str, started: float, llm: str | None = None, llm_mode: str = "rules", ask=ask_llm, inbox=None,
                 jobs=None):
    class Handler(BaseHTTPRequestHandler):
        server_version = f"paa-hub/{VERSION}"

        def _send(self, code: int, body: dict):
            data = json.dumps(body).encode()
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            t0 = getattr(self, "_t0", None)
            if t0 is not None and not os.environ.get("PAA_NO_TIMING"):   # how long each request took (path + ms only, never content)
                try:
                    with open(os.path.join(os.path.expanduser("~"), ".paa-hub", "timing.log"), "a", encoding="utf-8") as f:
                        f.write(f"{time.strftime('%H:%M:%S')} {self.path} {code} {int((time.monotonic() - t0) * 1000)}ms" + chr(10))
                except OSError:
                    pass

        def do_GET(self):
            if not authorized(self.headers.get("Authorization"), token):
                return self._send(401, {"error": "unauthorized"})
            if self.path == "/health":
                return self._send(200, {"ok": True, "version": VERSION, "uptime_s": int(time.time() - started),
                                        "extract": bool(llm), "whatsapp": inbox is not None,
                                        "shop": bool(jobs and jobs.extension_alive()),
                                        "whatsapp_web": __import__("wa_reader").WEB_STATE if inbox is not None else "off"})
            if self.path.startswith("/call/") and len(self.path) == len("/call/") + 12:   # an AI call's state/result
                import call_bridge
                st = call_bridge.status(self.path[len("/call/"):])
                return self._send(200, st) if st else self._send(404, {"error": "no such call"})
            if self.path == "/statements":   # bank statement PDFs fetched from the owner's Gmail (still password-protected)
                import gmail_statements
                return self._send(200, {"ready": gmail_statements.ready(), "items": gmail_statements.listing()})
            if self.path.startswith("/statements/"):   # one PDF, base64 (the phone opens it with its own saved password)
                import gmail_statements, base64, urllib.parse
                data = gmail_statements.read(urllib.parse.unquote(self.path[len("/statements/"):]))
                if data is None:
                    return self._send(404, {"error": "no such statement"})
                return self._send(200, {"pdf": base64.b64encode(data).decode()})
            if self.path.startswith("/messages"):   # laptop WhatsApp previews the phone hasn't collected yet
                if inbox is None:
                    return self._send(503, {"error": "no WhatsApp reader on this hub"})
                q = self.path.partition("?")[2]
                after = next((int(v) for k, _, v in (x.partition("=") for x in q.split("&")) if k == "after" and v.isdigit()), 0)
                return self._send(200, inbox.after(after))
            self._send(404, {"error": "not found"})

        def do_POST(self):
            self._t0 = time.monotonic()
            # PA's replies go first (SPEED_PLAN step 3): background model work waits while a reply is being written
            if self.path in FOREGROUND:
                with _GATE:
                    _BUSY[0] += 1
                try:
                    return self._do_post()
                finally:
                    with _GATE:
                        _BUSY[0] -= 1
                        _GATE.notify_all()
            if self.path in BACKGROUND:
                with _GATE:
                    _GATE.wait_for(lambda: _BUSY[0] == 0, timeout=20)
            return self._do_post()

        def _do_post(self):
            if not authorized(self.headers.get("Authorization"), token):
                return self._send(401, {"error": "unauthorized"})
            if self.path == "/pair":
                n = int(self.headers.get("Content-Length") or 0)
                device = json.loads(self.rfile.read(n) or b"{}").get("device", "phone") if n else "phone"
                return self._send(200, {"paired": True, "device": str(device)[:60]})
            if self.path == "/extract":
                if not llm:
                    return self._send(503, {"error": "no model on this hub"})
                n = int(self.headers.get("Content-Length") or 0)
                if not 0 < n <= MAX_BODY:
                    return self._send(413, {"error": "body size"})
                try:
                    prompt = str(json.loads(self.rfile.read(n)).get("prompt") or "")
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                if not prompt:
                    return self._send(400, {"error": "no prompt"})
                mode = current_mode(llm_mode)
                try:
                    return self._send(200, {"output": ask(llm, mode, prompt), "model": mode})
                except Exception as e:   # the model server is down / slow: the phone falls back to its own model
                    return self._send(502, {"error": f"model: {type(e).__name__}"})
            if self.path == "/shop/page" and jobs is not None and self.client_address[0] in ("127.0.0.1", self.server.server_address[0]):
                # laptop-only mapping aid: read a shop page (e.g. its cart bill) through the extension
                import shop
                shop.ensure_extension(jobs)
                n = int(self.headers.get("Content-Length") or 0)
                b = json.loads(self.rfile.read(n)) if 0 < n <= MAX_BODY else {}
                job = jobs.submit_page(str(b.get("url") or ""), str(b.get("click") or ""), bool(b.get("html")), bool(b.get("probe")),
                                       b.get("setloc") if isinstance(b.get("setloc"), dict) else None,
                                       b.get("steps") if isinstance(b.get("steps"), list) else None)   # never order=True here
                res = jobs.wait(job["id"], 60) or {"status": "timeout"}
                return self._send(200, {"status": res.get("status"), "text": res.get("text", "")})
            if self.path in ("/ask/plan", "/ask/answer"):   # ask-my-phone: {question, now[, snippets]} (laptop model only)
                if not llm:
                    return self._send(503, {"error": "no model on this hub"})
                import ask as ask_phone   # not "ask": that name is the /extract model call in this handler
                n = int(self.headers.get("Content-Length") or 0)
                try:
                    b = json.loads(self.rfile.read(n)) if 0 < n <= 4 * MAX_BODY else {}
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                q, now = str(b.get("question") or "").strip()[:300], str(b.get("now") or time.strftime("%A %Y-%m-%d %H:%M"))[:40]
                if not q:
                    return self._send(400, {"error": "no question"})
                try:
                    if self.path == "/ask/plan":
                        return self._send(200, ask_phone.plan(llm, q, now))
                    snips = [s for s in (b.get("snippets") or [])[:80] if isinstance(s, dict)]
                    return self._send(200, {"text": ask_phone.answer(llm, q, now, snips)})
                except Exception as e:
                    return self._send(502, {"error": f"model: {type(e).__name__}"})
            if self.path == "/pa/turn":   # {owner, now, text, snapshot, about, history, steps} → {calls, reply}: owner brain
                if not llm:
                    return self._send(503, {"error": "no model on this hub"})
                import pa_turn
                n = int(self.headers.get("Content-Length") or 0)
                try:
                    b = json.loads(self.rfile.read(n)) if 0 < n <= MAX_BODY else {}
                    hist = [h for h in (b.get("history") or []) if isinstance(h, dict)]
                    steps = [x for x in (b.get("steps") or []) if isinstance(x, dict)]
                    snap = b.get("snapshot") if isinstance(b.get("snapshot"), dict) else {}
                    return self._send(200, pa_turn.step(llm, str(b.get("owner") or ""), str(b.get("now") or ""),
                                                        str(b.get("text") or ""), snap, str(b.get("about") or ""), hist, steps))
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                except Exception as e:
                    return self._send(502, {"error": f"model: {type(e).__name__}"})
            if self.path == "/app_do":   # {owner, text, now, blueprint, about, history} → {reply, ops}: PA edits the app
                if not llm:
                    return self._send(503, {"error": "no model on this hub"})
                import app_do
                n = int(self.headers.get("Content-Length") or 0)
                try:
                    b = json.loads(self.rfile.read(n)) if 0 < n <= MAX_BODY else {}
                    hist = [h for h in (b.get("history") or []) if isinstance(h, dict)]
                    bp = b.get("blueprint") if isinstance(b.get("blueprint"), dict) else {}
                    return self._send(200, app_do.run(llm, str(b.get("owner") or ""), str(b.get("text") or ""),
                                                      str(b.get("now") or ""), bp, str(b.get("about") or ""), hist))
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                except Exception as e:
                    return self._send(502, {"error": f"model: {type(e).__name__}"})
            if self.path == "/owner_chat":   # {owner, text, about, history} → {reply}: PA chatting with its owner
                if not llm:
                    return self._send(503, {"error": "no model on this hub"})
                import owner_chat
                n = int(self.headers.get("Content-Length") or 0)
                try:
                    b = json.loads(self.rfile.read(n)) if 0 < n <= MAX_BODY else {}
                    hist = [h for h in (b.get("history") or []) if isinstance(h, dict)]
                    return self._send(200, {"reply": owner_chat.reply(llm, str(b.get("owner") or ""), str(b.get("text") or ""),
                                                                      str(b.get("about") or ""), hist)})
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                except Exception as e:
                    return self._send(502, {"error": f"model: {type(e).__name__}"})
            if self.path == "/me/infer":   # {owner, profile, evidence} → {facts}: the owner's "Me" profile (laptop only)
                if not llm:
                    return self._send(503, {"error": "no model on this hub"})
                import me_infer
                n = int(self.headers.get("Content-Length") or 0)
                try:
                    b = json.loads(self.rfile.read(n)) if 0 < n <= MAX_BODY else {}
                    prof = [p for p in (b.get("profile") or []) if isinstance(p, dict)][:250]
                    ev = [e for e in (b.get("evidence") or []) if isinstance(e, dict)][:400]
                    return self._send(200, {"facts": me_infer.infer(llm, str(b.get("owner") or ""), prof, ev)})
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                except Exception as e:
                    return self._send(502, {"error": f"model: {type(e).__name__}"})
            if self.path == "/srm/sp":   # {pages: [{label, name, html}]} → Student Portal reports + exam schedule
                import srm
                n = int(self.headers.get("Content-Length") or 0)
                if not 0 < n <= 8 * 1024 * 1024:
                    return self._send(413, {"error": "too big"})
                try:
                    b = json.loads(self.rfile.read(n))
                    pages = [p for p in (b.get("pages") or []) if isinstance(p, dict)][:40]
                    return self._send(200, srm.sp_build(pages))
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                except Exception as e:
                    return self._send(500, {"error": f"srm: {type(e).__name__}"})
            if self.path == "/srm/parse":   # {pages: {name: raw page}, today} → the owner's timetable, attendance, marks, exams
                import srm
                n = int(self.headers.get("Content-Length") or 0)
                if not 0 < n <= 8 * 1024 * 1024:
                    return self._send(413, {"error": "too big"})
                try:
                    b = json.loads(self.rfile.read(n))
                    pages = {str(k)[:80]: str(v) for k, v in (b.get("pages") or {}).items()}
                    return self._send(200, srm.build(pages, str(b.get("today") or "")))
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                except Exception as e:
                    return self._send(500, {"error": f"srm: {type(e).__name__}"})
            if self.path == "/screen_task":   # {screen, app, now, owner} → {tasks, none_reason}: power-button hold, phone unlocked
                if not llm:
                    return self._send(503, {"error": "no model on this hub"})
                import screen_task
                n = int(self.headers.get("Content-Length") or 0)
                try:
                    b = json.loads(self.rfile.read(n)) if 0 < n <= MAX_BODY else {}
                    screen = str(b.get("screen") or "")
                    if len(screen.strip()) < 8:
                        return self._send(400, {"error": "no screen text"})
                    return self._send(200, screen_task.find(llm, screen, str(b.get("app") or ""), str(b.get("now") or ""),
                                                            owner=str(b.get("owner") or "")))
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                except Exception as e:
                    return self._send(502, {"error": f"model: {type(e).__name__}"})
            if self.path == "/compact":   # {kind, name, notes, turns} → {summary}: one person's chat shrunk into a note
                if not llm:
                    return self._send(503, {"error": "no model on this hub"})
                import compact
                n = int(self.headers.get("Content-Length") or 0)
                try:
                    b = json.loads(self.rfile.read(n)) if 0 < n <= MAX_BODY else {}
                    turns = [t for t in (b.get("turns") or []) if isinstance(t, dict)][-40:]
                    notes = [str(x) for x in (b.get("notes") or [])][:6]
                    if not turns and not notes:
                        return self._send(400, {"error": "nothing to compact"})
                    return self._send(200, {"summary": compact.compact(llm, str(b.get("kind") or "guest"), str(b.get("name") or ""),
                                                                       notes, turns)})
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                except Exception as e:
                    return self._send(502, {"error": f"model: {type(e).__name__}"})
            if self.path == "/task_same":   # {title, due, existing:[{title, due}]} → {same: index | -1}
                if not llm:
                    return self._send(503, {"error": "no model on this hub"})
                import task_same
                n = int(self.headers.get("Content-Length") or 0)
                try:
                    b = json.loads(self.rfile.read(n)) if 0 < n <= MAX_BODY else {}
                    ex = [e for e in (b.get("existing") or []) if isinstance(e, dict)][:30]
                    return self._send(200, {"same": task_same.same(llm, str(b.get("title") or ""), str(b.get("due") or ""), ex)})
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                except Exception as e:
                    return self._send(502, {"error": f"model: {type(e).__name__}"})
            if self.path == "/self_reply":   # PAA's answer for "Message yourself" open in WhatsApp Desktop: {text}
                n = int(self.headers.get("Content-Length") or 0)
                try:
                    b = json.loads(self.rfile.read(n)) if 0 < n <= MAX_BODY else {}
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                import wa_desktop
                return self._send(200, {"typed": wa_desktop.self_reply(str(b.get("text") or "")[:1500])})
            if self.path == "/owner_pa":   # the owner wrote "PA, …" in a chat: {owner, chat, text, recent} → {addressed, message}
                if not llm:
                    return self._send(503, {"error": "no model on this hub"})
                import owner_pa
                n = int(self.headers.get("Content-Length") or 0)
                try:
                    b = json.loads(self.rfile.read(n)) if 0 < n <= MAX_BODY else {}
                    rec = [r for r in (b.get("recent") or []) if isinstance(r, dict)][-30:]
                    return self._send(200, owner_pa.decide(llm, str(b.get("owner") or ""), str(b.get("chat") or ""),
                                                           str(b.get("text") or ""), rec))
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                except Exception as e:
                    return self._send(502, {"error": f"model: {type(e).__name__}"})
            if self.path == "/guest":   # PAA chatting with someone else on WhatsApp: {owner, guest, text, history}; no personal data
                if not llm:
                    return self._send(503, {"error": "no model on this hub"})
                import guest
                n = int(self.headers.get("Content-Length") or 0)
                try:
                    b = json.loads(self.rfile.read(n)) if 0 < n <= MAX_BODY else {}
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                text = str(b.get("text") or "").strip()
                if not text:
                    return self._send(400, {"error": "no text"})
                try:
                    hist = [h for h in (b.get("history") or []) if isinstance(h, dict)]
                    return self._send(200, guest.reply(llm, str(b.get("owner") or ""), str(b.get("guest") or ""), text, hist,
                                                       status=str(b.get("status") or "") or None,
                                                       continuing=bool(b.get("continuing")),
                                                       private_notes=str(b.get("private_notes") or "")[:1500],
                                                       group_notes=str(b.get("group_notes") or "")[:2000],
                                                       group=str(b.get("group") or ""),
                                                       chat_recent=[str(x) for x in (b.get("chat_recent") or [])][-12:],
                                                       named=bool(b.get("named")),
                                                       saved_as=str(b.get("saved_as") or "")))
                except Exception as e:
                    return self._send(502, {"error": f"model: {type(e).__name__}"})
            if self.path == "/call/assist":   # "Oyee PA" during the owner's own call: {command, transcript, owner, now}
                if not llm:
                    return self._send(503, {"error": "no model on this hub"})
                import call_assist
                n = int(self.headers.get("Content-Length") or 0)
                try:
                    b = json.loads(self.rfile.read(n)) if 0 < n <= MAX_BODY else {}
                    tr = [t for t in (b.get("transcript") or []) if isinstance(t, dict)][-60:]
                    return self._send(200, call_assist.assist(llm, str(b.get("owner") or ""), str(b.get("command") or ""), tr,
                                                              str(b.get("now") or time.strftime("%A %Y-%m-%d %H:%M")),
                                                              asker="other" if b.get("asker") == "other" else "owner",
                                                              about=str(b.get("about") or "") if b.get("asker") != "other" else "",
                                                              status=str(b.get("status") or "") or None))
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                except Exception as e:
                    return self._send(502, {"error": f"model: {type(e).__name__}"})
            if self.path in ("/call/agent/start", "/call/agent/hear"):   # the phone carries the call (phone powers); the laptop thinks
                if not llm:
                    return self._send(503, {"error": "no model on this hub"})
                import voice_agent, uuid as _uuid
                n = int(self.headers.get("Content-Length") or 0)
                try:
                    b = json.loads(self.rfile.read(n)) if 0 < n <= MAX_BODY else {}
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                agents = getattr(self.server, "phone_agents", None)
                if agents is None:
                    agents = self.server.phone_agents = {}
                if self.path == "/call/agent/start":
                    brief = str(b.get("brief") or "").strip()
                    if not brief:
                        return self._send(400, {"error": "brief needed"})
                    a = voice_agent.VoiceAgent(brief, str(b.get("owner") or "the owner")[:40], voice_agent.llama_llm(llm),
                                               str(b.get("language") or "english"), str(b.get("contact") or "")[:40])
                    cid = _uuid.uuid4().hex[:12]
                    for k in sorted(agents, key=lambda k: agents[k][1])[:-5]:
                        agents.pop(k, None)
                    agents[cid] = (a, time.time())
                    return self._send(200, {"id": cid, "say": a.opening(llm)})
                a = (agents.get(str(b.get("id") or "")) or (None,))[0]
                if a is None:
                    return self._send(404, {"error": "no such call"})
                say = a.hear(str(b.get("text") or "")[:500])
                return self._send(200, {"say": say} | a.result())
            if self.path == "/call/plan":   # {request, contact, owner} → {goal, summary, language, ok, problem}
                if not llm:
                    return self._send(503, {"error": "no model on this hub"})
                import voice_agent
                n = int(self.headers.get("Content-Length") or 0)
                try:
                    b = json.loads(self.rfile.read(n)) if 0 < n <= MAX_BODY else {}
                    return self._send(200, voice_agent.plan_call(llm, str(b.get("request") or ""), str(b.get("contact") or ""),
                                                                 str(b.get("owner") or "")))
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                except Exception as e:
                    return self._send(502, {"error": f"model: {type(e).__name__}"})
            if self.path in ("/call/start", "/call/simulate"):   # P4-T3 AI call: {brief, owner, number?, replies?}
                import voice_agent
                n = int(self.headers.get("Content-Length") or 0)
                try:
                    b = json.loads(self.rfile.read(n)) if 0 < n <= MAX_BODY else {}
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                brief = str(b.get("brief") or "").strip()
                if not brief:
                    return self._send(400, {"error": "brief needed"})
                if not llm:
                    return self._send(503, {"error": "no model on this hub"})
                if self.path == "/call/start":   # P4-T2 bridge: the laptop is the phone's Bluetooth hands-free device
                    import call_bridge
                    if call_bridge.devices() is None:
                        return self._send(503, {"error": "bridge", "text": "The laptop can't reach this phone's call audio: turn on "
                                                "Bluetooth on both and keep the phone connected to the laptop. Nothing was dialled."})
                    if call_bridge.busy():
                        return self._send(409, {"error": "busy", "text": "An AI call is already running."})
                    cid = call_bridge.start(brief, str(b.get("owner") or "the owner")[:40], llm, str(b.get("language") or "english"))
                    return self._send(200, {"id": cid, "text": "Calling now — I'll tell you what was agreed."})
                replies = [str(x)[:300] for x in (b.get("replies") or [])][:15]
                r = voice_agent.simulate(brief, replies, str(b.get("owner") or "the owner"), voice_agent.llama_llm(llm))
                return self._send(200, r)
            if self.path == "/command":   # {text, now} → one action understood by the laptop model (any phrasing/Hindi)
                if not llm:
                    return self._send(503, {"error": "no model on this hub"})
                import command
                n = int(self.headers.get("Content-Length") or 0)
                try:
                    b = json.loads(self.rfile.read(n)) if 0 < n <= MAX_BODY else {}
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                text, now = str(b.get("text") or "")[:400], str(b.get("now") or "")[:40]
                if not text:
                    return self._send(400, {"error": "no text"})
                try:
                    act = command.understand(llm, text, now or time.strftime("%A %Y-%m-%d %H:%M"))
                except Exception as e:   # model down/slow: the phone uses its own rules
                    return self._send(502, {"error": f"model: {type(e).__name__}"})
                if act["intent"] in ("shop_buy", "shop_compare"):
                    import shop
                    for it in act["items"]:
                        it["query"] = shop.clean_query(it["query"])
                    if act.get("app") in ("zomato", "food"):   # boot the Zomato emulator while the phone sends /shop
                        import zomato
                        zomato.prewarm()
                return self._send(200, act)
            if self.path == "/shop/parse":   # {text} → shopping request understood by the laptop model (any phrasing/Hindi)
                if not llm:
                    return self._send(503, {"error": "no model on this hub"})
                import shop_parse
                n = int(self.headers.get("Content-Length") or 0)
                try:
                    text = str(json.loads(self.rfile.read(n)).get("text") or "")[:400] if 0 < n <= MAX_BODY else ""
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                try:
                    r = shop_parse.parse(llm, text)
                except Exception as e:
                    return self._send(502, {"error": f"model: {type(e).__name__}"})
                if r and r["app"] == "none":
                    r["app"] = "all"        # buying with no shop named: the cheapest of all grocery shops
                if r and r["app"] in ("zomato", "food"):
                    import zomato
                    zomato.prewarm()
                return self._send(200, {"shopping": bool(r), **(r or {})})
            if self.path in ("/shop/order/preview", "/shop/order") and jobs is not None:
                # {app} → what ordering would place; {app, total} → place it with cash on delivery (the phone sends this
                # only after the owner said yes to that exact total)
                import shop
                n = int(self.headers.get("Content-Length") or 0)
                try:
                    b = json.loads(self.rfile.read(n)) if 0 < n <= MAX_BODY else {}
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                app = str(b.get("app") or "")
                if app not in shop.APPS:
                    return self._send(400, {"error": "bad request"})
                if app == "zomato":   # its cart is in the laptop's emulator; ordering there gets mapped live with the owner
                    return self._send(200, {"status": "unsupported", "total": None,
                                            "text": "Ordering on Zomato from PAA isn't set up yet — it gets mapped during your next real order. Nothing was ordered."})
                if not shop.ensure_extension(jobs):
                    return self._send(503, {"error": "PAA Shopper isn't running in Chrome on the laptop"})
                if self.path == "/shop/order/preview":
                    p = shop.preview_order(jobs, app)
                    return self._send(200, {"status": p["status"], "total": p.get("bill", {}).get("total"), "text": shop.say_preview(app, p)})
                try:
                    total = float(b.get("total"))
                except (TypeError, ValueError):
                    return self._send(400, {"error": "total needed"})
                r = shop.place_order(jobs, app, total)
                return self._send(200, {"status": r["status"], "text": shop.say_order(app, total, r)})
            if self.path == "/shop":   # {app, query, size: [amount, "g"|"ml"|"pc"] | null, brand} → added to the owner's cart
                import shop
                n = int(self.headers.get("Content-Length") or 0)
                try:
                    b = json.loads(self.rfile.read(n)) if 0 < n <= MAX_BODY else {}
                except ValueError:
                    return self._send(400, {"error": "bad json"})
                app, query = str(b.get("app") or ""), str(b.get("query") or "").strip()[:80]
                size = b.get("size")
                def item(d):
                    q = shop.clean_query(str(d.get("query") or "").strip()[:80])
                    sz = d.get("size")
                    sz = [float(sz[0]), sz[1]] if isinstance(sz, list) and len(sz) == 2 and sz[1] in ("g", "ml", "pc") else None
                    return {"query": q, "size": sz, "brand": str(d["brand"])[:30] if d.get("brand") else None,
                            "restaurant": str(d["restaurant"])[:60] if d.get("restaurant") else None,
                            "count": max(1, min(20, int(d.get("count") or 1))) if str(d.get("count") or "1").isdigit() else 1} if q else None
                items = [x for x in (item(d) for d in (b.get("items") or [])[:8] if isinstance(d, dict)) if x]
                here = b.get("here")   # the phone's location [lat, lng]: each shop is put on the nearest saved address
                here = (float(here[0]), float(here[1])) if isinstance(here, list) and len(here) == 2 else None
                if app == "food":   # restaurant dishes on whichever of Swiggy / Zomato is cheaper
                    items = items or ([item(b)] if item(b) else [])
                    if not items:
                        return self._send(400, {"error": "bad request"})
                    import threading, zomato
                    dry = bool(b.get("dry"))
                    reads = {}
                    def read_swiggy():
                        if jobs is not None and shop.ensure_extension(jobs):
                            reads["swiggy"] = shop.food(jobs, "swiggy", items, dry=True)
                    def read_zomato():
                        reads["zomato"] = zomato.food(items, dry=True)
                    ts = [threading.Thread(target=f, daemon=True) for f in (read_swiggy, read_zomato)]
                    for t in ts:
                        t.start()
                    for t in ts:
                        t.join(420)
                    reads = dict(reads)   # a thread still running past the wait is left out
                    if not reads:
                        return self._send(200, {"status": "error", "shop": app, "text": "Neither Swiggy nor Zomato answered on the laptop. Nothing was added."})
                    def add(a, o):
                        if a == "zomato":
                            return zomato.add_picked(items, o["restaurant"], o["picked"], o["choices"])
                        return shop.food_add(jobs, a, items, o["restaurant"], o["picked"], o["choices"])
                    r = shop.food_best(reads, dry, add)
                    shop.note_food_bill(r["out"])
                    return self._send(200, {"status": r["status"], "shop": r["winner"] or app, "text": shop.as_price_answer(shop.say_food_best(r), b.get("compare"))})
                if app == "zomato":   # Zomato runs in the laptop's emulator (started for this, stopped when idle)
                    items = items or ([item(b)] if item(b) else [])
                    if not items:
                        return self._send(400, {"error": "bad request"})
                    import zomato
                    out = zomato.food(items, dry=bool(b.get("dry")))
                    shop.note_food_bill(out)
                    return self._send(200, {"status": out["status"], "shop": app, "text": shop.as_price_answer(shop.say_food(out), b.get("compare"))})
                if jobs is None or not shop.ensure_extension(jobs):   # opens Chrome (Default profile, minimized) if needed
                    return self._send(503, {"error": "PAA Shopper isn't running in Chrome on the laptop"})
                if app in shop.FOOD:   # food: dishes from one restaurant; the shop delivers to its own current address
                    items = items or ([item(b)] if item(b) else [])
                    if not items:
                        return self._send(400, {"error": "bad request"})
                    out = shop.food(jobs, app, items, dry=bool(b.get("dry")))
                    shop.note_food_bill(out)
                    return self._send(200, {"status": out["status"], "shop": app, "text": shop.as_price_answer(shop.say_food(out), b.get("compare"))})
                apps_used = list(shop.GROCERY) if app == "all" else ([app] if app in shop.APPS else [])
                locs = shop.locate_all(jobs, apps_used, here) if jobs is not None else {}
                ok_apps = [a for a in apps_used if shop.usable(locs.get(a))]
                prefix = shop.say_location(locs)
                if apps_used and not ok_apps:
                    return self._send(200, {"status": "far", "text": prefix + "Nothing was added."})
                if (app == "all" or items) and jobs is not None:   # several items and/or every shop: one basket
                    items = items or ([item(b)] if item(b) else [])
                    if not items or (app != "all" and app not in shop.APPS):
                        return self._send(400, {"error": "bad request"})
                    # the phone adds in its own app for shops whose website cart isn't the app's (Zepto)
                    phone_apps = {a for a in (b.get("phone_apps") or []) if a in ("zepto",)}
                    out = shop.basket(jobs, items, ok_apps, dry=bool(b.get("dry")), phone_apps=phone_apps)
                    text = shop.say_basket(out)
                    if b.get("compare"):   # the owner asked for prices: report, nothing was added
                        text = text.replace("[test] ", "").replace(" — would add ", " — ")
                    reply = {"status": out["status"], "shop": out.get("winner"), "text": prefix + text}
                    if out["status"] == "phone":
                        reply["items"] = [items[i] for i in out["want"]]
                    return self._send(200, reply)
                if app not in shop.APPS or not query or (size is not None and not (isinstance(size, list) and len(size) == 2
                                                                                   and size[1] in ("g", "ml", "pc"))):
                    return self._send(400, {"error": "bad request"})
                job = jobs.submit(app, query, [float(size[0]), size[1]] if size else None, (str(b["brand"])[:30] if b.get("brand") else None),
                                  dry=bool(b.get("dry")))
                res = jobs.wait(job["id"], 120)
                if res is None:
                    return self._send(504, {"error": "timeout", "text": "Chrome on the laptop didn't finish in time. Nothing was paid."})
                text = shop.say(job, res)
                if b.get("compare"):
                    text = text.replace("[test] would add ", "Cheapest: ")
                return self._send(200, {"status": res["status"], "shop": app, "text": prefix + text})
            self._send(404, {"error": "not found"})

        def log_message(self, format, *args):  # noqa: A002 (base class name)  # paths only, never bodies
            sys.stderr.write(f"{self.address_string()} {self.command} {self.path}\n")
            sys.stderr.flush()

    return Handler


def main():
    for stream in (sys.stdout,):   # launched hidden with output to a file: Windows' default codepage can't print "→" (stderr is ASCII-only logs)
        try:
            stream.reconfigure(encoding="utf-8", line_buffering=True)
        except (AttributeError, ValueError):
            pass
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8765)
    ap.add_argument("--state", default=str(Path.home() / ".paa-hub"))
    ap.add_argument("--llm", help="llama.cpp server on this machine for /extract, e.g. http://127.0.0.1:8081")
    ap.add_argument("--llm-prompt", choices=["rules", "student"], default="rules")
    ap.add_argument("--network", choices=["tailscale", "lan"], default="tailscale",
                    help="tailscale (default): reachable only from your own Tailscale devices, at home or away")
    ap.add_argument("--wa", action="store_true", help="read WhatsApp Desktop's chat list (read-only) for the phone")
    ap.add_argument("--wait-network", type=float, default=180, help="seconds to wait for Tailscale at startup")
    ap.add_argument("--shop", action="store_true", help="take shopping jobs for the PAA Shopper Chrome extension (127.0.0.1:8766)")
    ap.add_argument("--shop-dump", action="store_true", help="the extension also saves what it read (mapping a new shop)")
    a = ap.parse_args()
    if a.llm and not a.llm.startswith(("http://127.0.0.1", "http://localhost")):
        sys.exit("--llm must be on this machine (chat text never leaves the owner's devices)")
    cert, key, token = ensure_state(Path(a.state))
    inbox = None
    wa_feed = None
    if a.wa:
        import threading
        from wa_reader import Feed, Inbox, Reader
        inbox = Inbox()
        wa_feed = Feed()
        threading.Thread(target=Reader(inbox).run_forever, daemon=True).start()                          # WhatsApp Desktop (old app)
        threading.Thread(target=Reader(inbox, snapshot=wa_feed.main).run_forever, daemon=True).start()     # WhatsApp Web in Chrome
        threading.Thread(target=Reader(inbox, every=60, snapshot=wa_feed.archived).run_forever, daemon=True).start()  # its Archived list
        import wa_desktop
        wa_desktop.start(inbox, a.llm)   # new WhatsApp Desktop app: screen reading of the open chat (+ PA-reply fallback)
        print("WhatsApp reader on (chat list previews only — Desktop app and WhatsApp Web in Chrome; never opens a chat)")
    jobs = None
    if a.shop:
        import shop
        jobs = shop.Jobs()
        jobs.dump = a.shop_dump
        shop.start_ext_server(jobs, wa_feed=wa_feed if a.wa else None)
        print("shopping on: PAA Shopper extension talks to 127.0.0.1:8766")
    if a.network == "tailscale":
        host = wait_for_tailscale(a.wait_network)
        if not host:
            sys.exit("Tailscale is not connected on this laptop (start it, or use --network lan)")
        bind = host   # listen ONLY on the Tailscale address: other devices on the Wi-Fi can't even connect
    else:
        host, bind = lan_ip(), "0.0.0.0"
    payload = pairing_payload(host, a.port, token, cert_sha256(cert))
    print("Pairing payload (paste into PAA → Hub, or scan it as a QR):")
    print(json.dumps(payload))
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(cert, key)
    ThreadingHTTPServer.allow_reuse_address = False   # Windows: otherwise a 2nd hub silently shares the port with an old one
    srv = ThreadingHTTPServer((bind, a.port), make_handler(token, time.time(), a.llm, a.llm_prompt, inbox=inbox, jobs=jobs))
    srv.socket = ctx.wrap_socket(srv.socket, server_side=True)
    print(f"hub listening on https://{payload['host']}:{a.port}", flush=True)
    import gmail_statements
    gmail_statements.background()   # no-op until the owner ran `python hub/gmail_statements.py setup`
    srv.serve_forever()


if __name__ == "__main__":
    main()
