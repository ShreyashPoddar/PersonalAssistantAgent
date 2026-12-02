"""Bank e-statements straight from the owner's Gmail (read-only), so statement import needs no taps at all.

The laptop keeps the PDFs in ~/.paa-hub/statements/ (still password-protected, as the bank sent them); the phone pulls
new ones from the hub and reads them itself with its saved password. Nothing goes anywhere else; nothing is logged.

One-time setup by the owner (their own Google Cloud OAuth client, like the Drive one for LocalAI):
  1. console.cloud.google.com → new project → enable "Gmail API" → OAuth consent screen (External, add yourself as a
     test user) → Credentials → Create OAuth client ID → "Desktop app" → download JSON →
     save it as  %USERPROFILE%\\.paa-hub\\gmail_client.json
  2. python hub/gmail_statements.py setup      (a browser opens; allow "Read your email"; done)
  3. python hub/gmail_statements.py fetch      (or let the hub do it every 6 h)
Standard library only.
"""
from __future__ import annotations

import base64
import ctypes
import ctypes.wintypes
import http.server
import json
import re
import secrets
import sys
import threading
import time
import urllib.parse
import urllib.request
import webbrowser
from pathlib import Path

HOME = Path.home() / ".paa-hub"
CLIENT = HOME / "gmail_client.json"
TOKEN = HOME / "gmail_token.bin"            # refresh token, encrypted with Windows DPAPI (this user only)
STORE = HOME / "statements"
SCOPE = "https://www.googleapis.com/auth/gmail.readonly"
QUERY = ('has:attachment filename:pdf newer_than:62d '
         '(statement OR "e-statement" OR estatement OR "account statement" OR "statement of account")')
API = "https://gmail.googleapis.com/gmail/v1/users/me"


# ── DPAPI (Windows): the token file is unreadable for other users / machines ─────────────────────────────────────
class _Blob(ctypes.Structure):
    _fields_ = [("cbData", ctypes.wintypes.DWORD), ("pbData", ctypes.POINTER(ctypes.c_char))]


def _dpapi(data: bytes, protect: bool) -> bytes:
    buf = ctypes.create_string_buffer(data, len(data))
    inp, out = _Blob(len(data), ctypes.cast(buf, ctypes.POINTER(ctypes.c_char))), _Blob()
    fn = ctypes.windll.crypt32.CryptProtectData if protect else ctypes.windll.crypt32.CryptUnprotectData
    if not fn(ctypes.byref(inp), None, None, None, None, 0, ctypes.byref(out)):
        raise OSError("DPAPI failed")
    try:
        return ctypes.string_at(out.pbData, out.cbData)
    finally:
        ctypes.windll.kernel32.LocalFree(out.pbData)


def _client() -> dict:
    c = json.loads(CLIENT.read_text())
    return c.get("installed") or c.get("web") or c


def _post(url: str, form: dict) -> dict:
    req = urllib.request.Request(url, urllib.parse.urlencode(form).encode(), {"Content-Type": "application/x-www-form-urlencoded"})
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.loads(r.read())


def ready() -> bool:
    return CLIENT.exists() and TOKEN.exists()


def setup() -> None:
    """Loopback OAuth (PKCE) in the owner's browser; stores only the refresh token, DPAPI-encrypted."""
    c = _client()
    verifier = secrets.token_urlsafe(64)
    challenge = base64.urlsafe_b64encode(__import__("hashlib").sha256(verifier.encode()).digest()).rstrip(b"=").decode()
    got: dict = {}

    class H(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            q = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
            got.update({k: v[0] for k, v in q.items()})
            self.send_response(200); self.end_headers()
            self.wfile.write(b"PAA can now read bank statement emails. You can close this tab.")

        def log_message(self, *a):
            pass

    srv = http.server.HTTPServer(("127.0.0.1", 0), H)
    redirect = f"http://127.0.0.1:{srv.server_port}/"
    state = secrets.token_urlsafe(16)
    url = c["auth_uri"] + "?" + urllib.parse.urlencode({
        "client_id": c["client_id"], "redirect_uri": redirect, "response_type": "code", "scope": SCOPE,
        "access_type": "offline", "prompt": "consent", "state": state,
        "code_challenge": challenge, "code_challenge_method": "S256"})
    threading.Thread(target=srv.handle_request, daemon=True).start()
    webbrowser.open(url)
    print("A browser tab opened: sign in and allow read-only Gmail access…")
    for _ in range(600):
        if got:
            break
        time.sleep(0.5)
    srv.server_close()
    if got.get("state") != state or "code" not in got:
        sys.exit("No permission received (closed or denied).")
    tok = _post(c["token_uri"], {"code": got["code"], "client_id": c["client_id"], "client_secret": c.get("client_secret", ""),
                                 "redirect_uri": redirect, "grant_type": "authorization_code", "code_verifier": verifier})
    if "refresh_token" not in tok:
        sys.exit("Google gave no refresh token; run setup again.")
    HOME.mkdir(parents=True, exist_ok=True)
    TOKEN.write_bytes(_dpapi(tok["refresh_token"].encode(), True))
    print("Done: statements will be fetched automatically.")


def _access() -> str:
    c = _client()
    rt = _dpapi(TOKEN.read_bytes(), False).decode()
    return _post(c["token_uri"], {"client_id": c["client_id"], "client_secret": c.get("client_secret", ""),
                                  "refresh_token": rt, "grant_type": "refresh_token"})["access_token"]


def _get(path: str, token: str) -> dict:
    req = urllib.request.Request(API + path, headers={"Authorization": "Bearer " + token})
    with urllib.request.urlopen(req, timeout=60) as r:
        return json.loads(r.read())


def _pdf_parts(part: dict):
    if (part.get("filename") or "").lower().endswith(".pdf") and part.get("body", {}).get("attachmentId"):
        yield part
    for p in part.get("parts") or []:
        yield from _pdf_parts(p)


def fetch() -> list[str]:
    """Download statement PDFs from the last ~2 months that aren't stored yet. Returns the new file names."""
    if not ready():
        return []
    token = _access()
    STORE.mkdir(parents=True, exist_ok=True)
    have = {p.name for p in STORE.glob("*.pdf")}
    new = []
    res = _get("/messages?" + urllib.parse.urlencode({"q": QUERY, "maxResults": 20}), token)
    for m in res.get("messages", []):
        msg = _get(f"/messages/{m['id']}?format=full", token)
        for part in _pdf_parts(msg.get("payload", {})):
            safe = re.sub(r"[^A-Za-z0-9._-]", "_", part["filename"])[-80:]
            name = f"{m['id']}-{safe}"
            if name in have:
                continue
            att = _get(f"/messages/{m['id']}/attachments/{part['body']['attachmentId']}", token)
            (STORE / name).write_bytes(base64.urlsafe_b64decode(att["data"] + "==="))
            new.append(name)
    return new


def listing() -> list[dict]:
    return [{"id": p.name, "size": p.stat().st_size, "at": int(p.stat().st_mtime)} for p in sorted(STORE.glob("*.pdf"))] if STORE.exists() else []


def read(name: str) -> bytes | None:
    p = STORE / Path(name).name
    return p.read_bytes() if p.suffix.lower() == ".pdf" and p.is_file() else None


def background(every_s: int = 6 * 3600) -> None:
    """The hub calls this once: fetch now and every 6 h while Gmail access is set up."""
    def loop():
        while True:
            try:
                fetch()
            except Exception:
                pass   # offline / token revoked: try again later (no logging: subjects are private)
            time.sleep(every_s)
    threading.Thread(target=loop, daemon=True, name="gmail-statements").start()


if __name__ == "__main__":
    cmd = sys.argv[1] if len(sys.argv) > 1 else ""
    if cmd == "setup":
        setup()
    elif cmd == "fetch":
        print(f"{len(fetch())} new statement PDF(s) saved")
    else:
        print(__doc__)
