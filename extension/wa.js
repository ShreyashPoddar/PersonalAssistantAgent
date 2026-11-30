// PAA WhatsApp Web reader (read only): keeps one pinned background tab of web.whatsapp.com and, every half minute,
// reads its chat list — chat name, time and last-message preview — and gives it to the PAA hub on this laptop
// (127.0.0.1 only). Every few minutes it also opens the "Archived" list INSIDE that tab, reads it and goes back.
// It never opens a chat (so blue ticks never change), never types, never sends.

const WA_URL = "https://web.whatsapp.com/";
let waTick = 0;

let waCreating = null;

// Exactly one WhatsApp Web tab: use the owner's if there is one (prefer a pinned one); open a pinned one only when
// there's none. Never a second (WhatsApp Web runs in one tab at a time — "open in another window").
async function waTab() {
  const tabs = await chrome.tabs.query({ url: "https://web.whatsapp.com/*" });
  if (tabs.length) return tabs.find((t) => t.pinned) || tabs[0];
  if (!waCreating) {
    waCreating = chrome.tabs.create({ url: WA_URL, active: false, pinned: true }).finally(() => setTimeout(() => { waCreating = null; }, 60000));
  }
  return waCreating;
}

async function waRead() {
  let tab;
  try { tab = await waTab(); } catch (e) { return; }
  try { await chrome.tabs.update(tab.id, { autoDiscardable: false }); } catch (e) {}
  const archived = (waTick++ % 4) === 0;   // the archived list every ~2 minutes
  let res = null;
  try {
    const [r] = await chrome.scripting.executeScript({ target: { tabId: tab.id }, func: readWaList, args: [archived] });
    res = r && r.result;
  } catch (e) { res = { state: "error" }; }
  if (!res) return;
  try {
    await fetch("http://127.0.0.1:8766/ext/wa", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(res) });
  } catch (e) {}
}

// Runs inside web.whatsapp.com (self-contained: chrome.scripting injects only this function).
async function readWaList(withArchived) {
  const wait = (ms) => new Promise((r) => setTimeout(r, ms));
  const leaves = (el) => {
    const out = [];
    const walk = (n) => {
      if (n.nodeType === 3) { const t = n.textContent.trim(); if (t) out.push(t); return; }
      if (n.nodeType !== 1 || /^(SCRIPT|STYLE|svg)$/i.test(n.tagName)) return;
      if (n.getAttribute && n.getAttribute("aria-hidden") === "true" && !n.querySelector("span[title]")) { /* icons */ }
      for (const c of n.childNodes) walk(c);
    };
    walk(el);
    return out;
  };
  const press = (t) => {
    const r = t.getBoundingClientRect();
    const o = { bubbles: true, cancelable: true, clientX: r.left + r.width / 2, clientY: r.top + r.height / 2, button: 0 };
    for (const ty of ["pointerdown", "mousedown", "pointerup", "mouseup"]) t.dispatchEvent(ty.startsWith("pointer") ? new PointerEvent(ty, { ...o, pointerType: "mouse", isPrimary: true }) : new MouseEvent(ty, o));
    t.click();
  };
  // a row: "<chat> <time> [<sender> : ]<preview>" — the same shape the hub's reader parses
  const rowsIn = (root) => [...root.querySelectorAll('[role="listitem"], [role="row"]')].map((row) => {
    const title = row.querySelector("span[title]");
    const chat = title ? title.getAttribute("title").trim() : "";
    const parts = leaves(row).filter((t) => t !== chat);
    const time = parts.find((t) => /^(\d{1,2}:\d{2}\s?(am|pm)?|yesterday|today|monday|tuesday|wednesday|thursday|friday|saturday|sunday|\d{1,2}\/\d{1,2}\/\d{2,4})$/i.test(t));
    if (!chat || !time) return null;
    let rest = parts.slice(parts.indexOf(time) + 1).filter((t) => !/^\d{1,3}$/.test(t));   // unread counts
    // "Sender" ":" "text" → "Sender : text"
    let text = rest.join(" ").replace(/\s*:\s+/, " : ").replace(/\s+/g, " ").trim();
    if (!text) return null;
    return `${chat} ${time} ${text}`;
  }).filter(Boolean);

  // "WhatsApp is open in another window": this tab isn't the live one — say so, never click "Use here" by itself
  if (/open in another window/i.test(document.body.innerText.slice(0, 3000))) return { state: "other_window" };
  for (let i = 0; i < 20 && !document.querySelector("#pane-side"); i++) {
    if (document.querySelector('canvas[aria-label*="QR"], [data-ref] canvas') || /use whatsapp on your computer|log ?in|scan/i.test(document.body.innerText.slice(0, 2000))) {
      if (!document.querySelector("#pane-side")) return { state: "login" };
    }
    await wait(500);
  }
  const pane = document.querySelector("#pane-side");
  if (!pane) return { state: "loading" };
  const out = { state: "ok", rows: rowsIn(pane) };
  if (withArchived) {
    const btn = [...document.querySelectorAll('button, [role="button"], div[tabindex]')].find((b) => /^archived(\s*\d+)?$/i.test((b.innerText || b.textContent || "").trim()));
    if (btn) {
      press(btn);
      await wait(1500);
      // the archived list replaces the chat list in a drawer; read its rows, then go back
      const drawer = [...document.querySelectorAll('[role="list"], [role="grid"]')].find((l) => !pane.contains(l)) || null;
      out.archived = drawer ? rowsIn(drawer) : [];
      const back = document.querySelector('[aria-label="Back"], [data-icon="back"], [data-icon="arrow-back"]');
      if (back) press(back.closest('button, [role="button"]') || back);
    } else {
      out.archived = [];
    }
  }
  return out;
}
