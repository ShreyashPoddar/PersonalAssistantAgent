// PAA Shopper: takes shopping jobs from the PAA hub on this laptop (127.0.0.1 only), reads the shop's search results
// in a background tab of the owner's own Chrome, asks the hub which item fits (cheapest per 100 g/ml that keeps the
// owner's size and brand), adds it to the account's cart and closes the tab. It never opens checkout and never pays.
// If the site shows a check/block or a login wall, it stops and reports — no retries, no workarounds.

const HUB = "http://127.0.0.1:8766";
let looping = false;
let active = 0; // jobs running now: up to 4 at once (one per shop when comparing all shops)

async function hub(path, body) {
  const r = await fetch(HUB + path, body === undefined ? {} : {
    method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  });
  if (!r.ok) throw new Error("hub " + r.status);
  return r.json();
}

async function status(s) {
  try { await chrome.storage.local.set({ status: s, at: Date.now() }); } catch (e) {}
}

async function loop() {
  if (looping) return;
  looping = true;
  try {
    for (;;) {
      let job = null;
      try {
        const r = await hub("/ext/next", {}); // POST: Chrome only sends the extension Origin on POSTs
        job = r.job;
        // The hub sees extension/ change on disk → reload to pick up new code (only between jobs)
        const { ver } = await chrome.storage.local.get("ver");
        if (r.ver && ver && r.ver !== ver && !job && active === 0) { await chrome.storage.local.set({ ver: r.ver }); chrome.runtime.reload(); return; }
        if (r.ver && r.ver !== ver) await chrome.storage.local.set({ ver: r.ver });
        await status("connected");
      } catch (e) {
        await status("hub not running");
        break; // the alarm brings us back
      }
      if (job) {
        active++;
        runJob(job).finally(() => { active--; });
        while (active >= 4) await sleep(500);
      }
    }
  } finally {
    looping = false;
  }
}

importScripts("wa.js");   // WhatsApp Web reader (read only)

chrome.alarms.create("paa", { periodInMinutes: 0.5 });
chrome.alarms.onAlarm.addListener(() => { loop(); waRead(); });
chrome.runtime.onStartup.addListener(() => loop());
chrome.runtime.onInstalled.addListener(() => loop());
loop();

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function waitLoaded(tabId, timeoutMs) {
  return new Promise((resolve) => {
    const t = setTimeout(() => { chrome.tabs.onUpdated.removeListener(f); resolve(false); }, timeoutMs);
    function f(id, info) {
      if (id === tabId && info.status === "complete") {
        clearTimeout(t); chrome.tabs.onUpdated.removeListener(f); resolve(true);
      }
    }
    chrome.tabs.onUpdated.addListener(f);
  });
}

async function inTab(tabId, func, args = []) {
  const [res] = await chrome.scripting.executeScript({ target: { tabId }, func, args });
  return res && res.result;
}

// Read a page (the shop's cart/bill): open it, optionally click one control whose text matches job.click
// (e.g. the cart button), and return the visible text. Never clicks anything that looks like paying.
async function runPage(job) {
  let tab = null;
  const done = (status, reason = "", text = "") => hub("/ext/result", { id: job.id, status, reason, text }).catch(() => {});
  try {
    tab = await chrome.tabs.create({ url: job.url, active: false });
    await waitLoaded(tab.id, 30000);
    await sleep(3000);
    if (job.steps) {   // a checkout walk: one click per step (a step may load a new page), then read
      const done_ = [];
      for (const st of job.steps) {
        let r = null;
        if (st.frame) {   // payment widgets live in an iframe: run the step in the frame whose URL contains st.frame
          const rs = await chrome.scripting.executeScript({ target: { tabId: tab.id, allFrames: true }, func: clickStep, args: [st, !!(job.order && st.final), !!job.order] });
          r = (rs.find((x) => x.result) || {}).result || null;
        } else {
          r = await inTab(tab.id, clickStep, [st, !!(job.order && st.final), !!job.order]);
        }
        done_.push(r || { ok: false, why: "no answer" });
        if (!r || !r.ok) break;
        if (st.final) { await sleep(9000); break; }   // the order button: never repeated, whatever happens next
        if (r.skipped) continue;
        await waitLoaded(tab.id, st.wait || 3500);
        await sleep(st.wait || 3500);
      }
      const text = await inTab(tab.id, readPage, ["", !!job.html]);
      const frames = await inTab(tab.id, () => [...document.querySelectorAll("iframe")].map((f) => (f.src || "").split("?")[0]).slice(0, 10), []);
      // text inside the page's frames (payment widgets live in an iframe), read only
      let frameText = [];
      try {
        const rs = await chrome.scripting.executeScript({ target: { tabId: tab.id, allFrames: true }, func: () => location.href.split("?")[0] + String.fromCharCode(10) + (document.body ? document.body.innerText : "").slice(0, 6000) });
        frameText = rs.filter((x) => x.frameId !== 0).map((x) => x.result);
      } catch (e) { frameText = ["error: " + e.message]; }
      return await done("page", "", JSON.stringify({ steps: done_, text, frames, frameText }));
    }
    const text = job.setloc ? await inTab(tab.id, setLocation, [job.setloc.open, job.setloc.targets])
      : job.probe ? await inTab(tab.id, probeLocation, []) : await inTab(tab.id, readPage, [job.click || "", !!job.html]);
    await done("page", "", text || "");
  } catch (e) {
    await done("error", String(e && e.message || e).slice(0, 100));
  } finally {
    if (tab) chrome.tabs.remove(tab.id).catch(() => {});
  }
}

// Mapping aid: where a shop keeps the chosen delivery location (cookie / localStorage keys that look like places).
function probeLocation() {
  const pick = (k) => /lat|lng|lon|locat|address|addr|geo|place|pincode|pin_code/i.test(k);
  const ls = {};
  for (let i = 0; i < localStorage.length; i++) { const k = localStorage.key(i); if (pick(k)) ls[k] = (localStorage.getItem(k) || "").slice(0, 300000); }
  const ck = {};
  for (const c of document.cookie.split(";")) { const [k, ...v] = c.trim().split("="); if (pick(k)) ck[k] = decodeURIComponent(v.join("=")).slice(0, 5000); }
  return JSON.stringify({ ls, ck });
}

// Switch the shop to one of the owner's saved addresses: open its location picker and tap the saved address whose
// text starts with one of [targets]. Returns {clicked, probe} where probe is the location state afterwards.
// (Self-contained: chrome.scripting injects only this function, not its neighbours.)
async function setLocation(openPattern, targets) {
  const probeLocation = () => {
    const pick = (k) => /lat|lng|lon|locat|address|addr|geo|place|pincode|pin_code/i.test(k);
    const ls = {};
    for (let i = 0; i < localStorage.length; i++) { const k = localStorage.key(i); if (pick(k)) ls[k] = (localStorage.getItem(k) || "").slice(0, 300000); }
    const ck = {};
    for (const c of document.cookie.split(";")) { const [k, ...v] = c.trim().split("="); if (pick(k)) ck[k] = decodeURIComponent(v.join("=")).slice(0, 5000); }
    return JSON.stringify({ ls, ck });
  };
  try {
  const wait = (ms) => new Promise((r) => setTimeout(r, ms));
  const own = (el) => (el.innerText || el.textContent || "").trim();
  const norm = (t) => t.toLowerCase().replace(/\s+/g, " ").trim();
  const visible = (el) => { const r = el.getBoundingClientRect(); return r.width > 0 && r.height > 0; };
  const press = (el) => {
    let t = el;
    for (let a = el, up = 0; a && up < 5; a = a.parentElement, up++) if (getComputedStyle(a).cursor === "pointer") { t = a; break; }
    // a saved-address row may carry an edit/delete menu: refuse only a control that is itself about paying
    if (own(t).length < 40 && /\b(pay|checkout|place order|buy now|proceed to pay)\b/i.test(own(t))) throw new Error("refused");
    const r = t.getBoundingClientRect();
    const o = { bubbles: true, cancelable: true, clientX: r.left + r.width / 2, clientY: r.top + r.height / 2, button: 0 };
    for (const ty of ["pointerdown", "mousedown", "pointerup", "mouseup"]) t.dispatchEvent(ty.startsWith("pointer") ? new PointerEvent(ty, { ...o, pointerType: "mouse", isPrimary: true }) : new MouseEvent(ty, o));
    t.click();
  };
  for (let i = 0; i < 20 && !document.body.innerText.trim(); i++) await wait(500);
  const re = new RegExp(openPattern, "i");
  // the innermost element whose text matches (an outer header container also "starts with" it)
  const opener = [...document.querySelectorAll("button,a,[role=button],div,span")]
    .filter((e) => visible(e) && re.test(own(e)) && own(e).length < 120 && e.getBoundingClientRect().top < 250)
    .sort((x, y) => x.querySelectorAll("*").length - y.querySelectorAll("*").length)[0];
  if (!opener) return JSON.stringify({ clicked: false, reason: "no location button" });
  press(opener);
  await wait(2500);
  const want = targets.map((t) => norm(t).slice(0, 28)).filter((t) => t.length >= 6);
  let hit = null;
  for (let i = 0; i < 12 && !hit; i++) {   // the list draws in after the picker opens
    // not "visible": in a hidden tab the picker's slide-in animation never runs, so its rows stay zero-sized
    const c = [...document.querySelectorAll("body *")].filter((e) => !/^(SCRIPT|STYLE)$/.test(e.tagName) &&
      want.some((w) => norm(e.textContent || "").startsWith(w)));
    hit = c.sort((x, y) => x.querySelectorAll("*").length - y.querySelectorAll("*").length)[0] || null;
    if (!hit) await wait(500);
  }
  if (!hit) {
    const seen = [...document.querySelectorAll("*")].filter((e) => e.children.length === 0 && visible(e)).map((e) => own(e)).filter((t) => t.length > 8).slice(0, 40);
    return JSON.stringify({ clicked: false, reason: "saved address not in the list", seen });
  }
  press(hit);
  await wait(4000);
  const after = [...document.querySelectorAll("body *")].filter((e) => e.children.length === 0 && !/^(SCRIPT|STYLE)$/.test(e.tagName))
    .map((e) => (e.textContent || "").trim()).filter((t) => /location|address|cart|change|confirm|deliver|continue|proceed|yes|okay/i.test(t) && t.length < 120).slice(0, 25);
  return JSON.stringify({ clicked: true, hitTag: hit.tagName, hitText: own(hit).slice(0, 40), after, probe: JSON.parse(probeLocation()) });
  } catch (e) { return JSON.stringify({ clicked: false, reason: "error: " + String(e && e.message || e).slice(0, 120) }); }
}

// One checkout step: click the innermost element whose text matches step.click (regex) or step.css; or, with
// step.expect, only check that the page text matches. A final order button (place order / pay) is refused unless this
// is an order the owner confirmed (allowFinal) AND the step is marked final. Self-contained (injected alone).
async function clickStep(step, allowFinal, confirmedOrder) {
  // frame steps run in every frame: only the frame whose URL contains step.frame answers; plain steps only the top page
  if (step.frame ? !location.href.includes(step.frame) : window !== window.top) return null;
  const wait = (ms) => new Promise((r) => setTimeout(r, ms));
  const own = (el) => (el.innerText || el.textContent || "").trim();
  const FINAL = /\b(place order|confirm order|pay now|pay ₹|pay rs|swipe to pay|slide to pay|place cod order|confirm & pay|make payment)\b|^pay$/i;
  try {
    for (let i = 0; i < 20 && !(document.body && document.body.textContent.trim()); i++) await wait(500);
    if (step.reject) {   // stop when the page says something like "cash on delivery is not available"
      await wait(1500);
      const m = (document.body.innerText || document.body.textContent || "").match(new RegExp(step.reject, "i"));
      return m ? { ok: false, why: "rejected", said: m[0].slice(0, 120) } : { ok: true };
    }
    if (step.expect) {
      let ok = false;
      for (let i = 0; i < 16 && !ok; i++) { ok = new RegExp(step.expect, "i").test(document.body.textContent || ""); if (!ok) await wait(500); }
      return { ok, why: ok ? "" : "expected text not on the page" };
    }
    let el = null;
    for (let i = 0; i < 16 && !el; i++) {
      if (step.css) el = document.querySelector(step.css);
      else {
        const re = new RegExp(step.click, "i");
        const c = [...document.querySelectorAll("button,a,[role=button],[role=radio],label,input,div,span")]
          .filter((e) => { const t = own(e) || e.getAttribute("aria-label") || ""; return t.length <= 60 && re.test(t); });
        el = c.sort((x, y) => x.querySelectorAll("*").length - y.querySelectorAll("*").length)[0] || null;
      }
      if (!el) await wait(500);
    }
    if (!el) return step.optional ? { ok: true, skipped: true } : { ok: false, why: "not found: " + (step.click || step.css) };
    let t = el;
    for (let a = el, up = 0; a && up < 5; a = a.parentElement, up++) if (getComputedStyle(a).cursor === "pointer") { t = a; break; }
    const label = (own(t) || t.getAttribute("aria-label") || "").slice(0, 60);
    if (FINAL.test(label) && !(allowFinal && step.final)) return { ok: false, why: "refused: final order button", label };
    // Payment choices (cash on delivery, UPI, cards...): on some shops picking one places the order at once.
    // Only an order the owner confirmed (allowFinal) may touch them; test walks stop here.
    if (/(cash|pay on delivery|cod|upi|card|wallet|netbanking|pay later|paytm|phonepe|gpay|google pay)/i.test(label) && !confirmedOrder) {
      return { ok: false, why: "refused: payment choice (only in a confirmed order)", label };
    }
    t.scrollIntoView({ block: "center" });
    const r = t.getBoundingClientRect();
    const o = { bubbles: true, cancelable: true, clientX: r.left + r.width / 2, clientY: r.top + r.height / 2, button: 0 };
    for (const ty of ["pointerdown", "mousedown", "pointerup", "mouseup"]) t.dispatchEvent(ty.startsWith("pointer") ? new PointerEvent(ty, { ...o, pointerType: "mouse", isPrimary: true }) : new MouseEvent(ty, o));
    t.click();
    return { ok: true, label };
  } catch (e) {
    return { ok: false, why: "error: " + String(e && e.message || e).slice(0, 100) };
  }
}

async function readPage(clickPattern, html) {
  const wait = (ms) => new Promise((r) => setTimeout(r, ms));
  const own = (el) => (el.innerText || "").trim();
  for (let i = 0; i < 20 && !/₹|\d/.test(document.body.innerText || ""); i++) await wait(500);
  if (clickPattern) {
    const re = new RegExp(clickPattern.startsWith("css:") ? "^$" : clickPattern, "i");
    const el = clickPattern.startsWith("css:") ? document.querySelector(clickPattern.slice(4)) : [...document.querySelectorAll("button,a,[role=button],div,span")].find((e) => {
      const r = e.getBoundingClientRect();
      return r.width > 0 && re.test(own(e) || e.getAttribute("aria-label") || "") && own(e).length < 40 &&
        !/\b(pay|checkout|place order|buy now|proceed)\b/i.test(own(e));
    });
    if (el) {
      // prefer the clickable thing itself (cursor: pointer) over a label inside it, and press it fully
      let t = el;
      for (let a = el, up = 0; a && up < 4; a = a.parentElement, up++) if (getComputedStyle(a).cursor === "pointer") { t = a; break; }
      const r = t.getBoundingClientRect();
      const o = { bubbles: true, cancelable: true, clientX: r.left + r.width / 2, clientY: r.top + r.height / 2, button: 0 };
      for (const ty of ["pointerdown", "mousedown", "pointerup", "mouseup"]) t.dispatchEvent(ty.startsWith("pointer") ? new PointerEvent(ty, { ...o, pointerType: "mouse", isPrimary: true }) : new MouseEvent(ty, o));
      t.click();
      await wait(3500);
    }
  }
  if (html) return document.body.outerHTML.replace(/<(svg|script|style)[\s\S]*?<\/\1>/g, "").replace(/ (style|src|srcset|href)="[^"]*"/g, "").slice(0, 400000);
  // Text of every leaf element in page order — works for drawers that are still animating in (innerText misses them)
  const out = [];
  const walk = (el) => {
    if (/^(SCRIPT|STYLE|NOSCRIPT|SVG)$/i.test(el.tagName)) return;
    if (!el.children.length) { const t = (el.textContent || "").trim(); if (t) out.push(t); return; }
    for (const c of el.children) walk(c);
  };
  walk(document.body);
  return out.join(String.fromCharCode(10)).slice(0, 60000);
}

async function runJob(job) {
  if (job.kind === "page") return runPage(job);
  let tab = null;
  const done = (status, reason = "") => hub("/ext/result", { id: job.id, status, reason }).catch(() => {});
  try {
    await status("shopping on " + job.app);
    tab = await chrome.tabs.create({ url: job.url, active: false });
    await waitLoaded(tab.id, 30000);
    await sleep(3000);
    const page = await inTab(tab.id, readResults, [job.app]);
    if (!page) return await done("error", "couldn't read the page");
    if (job.dump) await hub("/ext/dump", { site: job.app, page }).catch(() => {});
    if (page.state !== "ok") return await done(page.state, page.reason || "");
    const answer = await hub("/ext/offers", { id: job.id, offers: page.offers });
    if (!answer.pick) return await done("nomatch");
    if (job.dry) return await done("dry"); // test run: picked, not added
    const added = await inTab(tab.id, addItem, [answer.pick, answer.options, answer.qtyText || "", Math.max(1, Math.min(20, job.count || 1))]);
    if (job.dump && added && added.diag) await hub("/ext/dump", { site: job.app + "-add", page: { diag: added.diag } }).catch(() => {});
    await done(added && added.ok ? (added.already ? "already" : "added") : "error", (added && added.reason) || "the add button didn't respond");
  } catch (e) {
    await done("error", String(e && e.message || e).slice(0, 100));
  } finally {
    if (tab) { await sleep(1500); chrome.tabs.remove(tab.id).catch(() => {}); }
    await status("connected");
  }
}

// ── runs inside the shop's page ────────────────────────────────────────────────────────────────────────────────
async function readResults(app) {
  const wait = (ms) => new Promise((r) => setTimeout(r, ms));
  const body = () => (document.body ? document.body.innerText : "");
  const low = body().toLowerCase();
  if (/just a moment|you have been blocked|access denied|verify you are human|captcha|unusual traffic/.test(low + " " + document.title.toLowerCase())) {
    return { state: "blocked" };
  }
  const visible = (el) => { const r = el.getBoundingClientRect(); return r.width > 0 && r.height > 0; };
  const own = (el) => (el.innerText || "").trim();
  for (let i = 0; i < 24 && !/₹\s*\d/.test(body()); i++) await wait(500);
  const loginBtn = [...document.querySelectorAll("a,button,div,span")].find((el) =>
    /^(login|log in|sign in|login\/sign up|login \/ sign up)$/i.test(own(el)) && visible(el) && el.getBoundingClientRect().top < 200);
  if (loginBtn) return { state: "login" };
  // No delivery address set (logged out, or the shop forgot it): prices aren't for the owner's area
  const noLocation = [...document.querySelectorAll("button,a,div,span")].find((el) =>
    /^(select location|select your location|detect my location|enter delivery location)$/i.test(own(el)) && visible(el) && el.getBoundingClientRect().top < 200);
  if (noLocation) return { state: "login" };

  if (app === "swiggy") {   // food: dishes grouped under their restaurant
    for (let i = 0; i < 3; i++) { window.scrollBy(0, window.innerHeight * 1.5); await wait(900); }
    window.scrollTo(0, 0);
    await wait(500);
    const offers = [];
    let n = 0;
    for (const group of document.querySelectorAll("[data-testid=search-pl-dish-group-card]")) {
      // textContent, not innerText: in a hidden tab innerText can be empty
      const head = group.querySelector("a") || group;
      const leaf = [...head.querySelectorAll("*")].find((d) => !d.children.length && (d.textContent || "").trim());
      const restaurant = leaf ? leaf.textContent.trim() : "";
      const meta = head.textContent || "";
      const closed = /closed|opens (at|tomorrow)|currently unavailable|not accepting/i.test(meta);
      for (const dish of group.querySelectorAll("[data-testid=normal-dish-item]")) {
        const label = (dish.querySelector("p") || {}).textContent || "";
        const m = label.match(/^(Veg|Non-veg|Egg)? ?Item\. (.+?)\. (?:This item is a [A-Z ]+, )?Costs: ([\d.]+) rupees/i);
        if (!m) continue;
        const key = "paa-" + (n++);
        dish.setAttribute("data-paa-key", key);
        offers.push({ key, name: m[2].trim(), price: parseFloat(m[3]), qtyText: "1 pc", restaurant, closed,
          veg: /^veg/i.test(m[1] || ""), customisable: /customisable/i.test(dish.innerText || "") });
      }
    }
    return { state: "ok", offers };
  }
  // An add button: visible text "ADD", or an icon button labelled "Add item to cart" (Instamart)
  const isAdd = (el) => visible(el) && (/^(add|add to cart)$/i.test(own(el)) ||
    (el.getAttribute("role") === "button" && /^add( item)?( to cart)?$/i.test(el.getAttribute("aria-label") || "")));
  const addButtons = () => [...document.querySelectorAll("button,[role=button],div,span")].filter((el) =>
    isAdd(el) && ![...el.children].some(isAdd));
  // Load more results: scroll a few screens
  for (let i = 0; i < 4; i++) { window.scrollBy(0, window.innerHeight * 1.5); await wait(900); }
  window.scrollTo(0, 0);
  await wait(500);

  const rupee = /^₹\s*([\d,]+(?:\.\d+)?)$/;
  const struck = (el) => /line-through/.test(getComputedStyle(el).textDecorationLine + getComputedStyle(el.parentElement).textDecorationLine);
  // Shops that draw ₹ as an icon (Instamart): the first plain number that isn't struck through, a % or a rating
  function numericPrice(card) {
    const el = [...card.querySelectorAll("*")].find((e) => e.children.length === 0 && /^\d{1,5}(\.\d{1,2})?$/.test(own(e)) &&
      !/^\d\.\d$/.test(own(e)) && !e.closest("[data-testid=offer-text]") && !e.closest("[role=button]") &&
      !/count|qty|quantity/i.test((e.getAttribute("data-testid") || "") + " " + (e.parentElement.getAttribute("data-testid") || "")) && !struck(e));
    return el ? own(el) : null;
  }
  const qtyLine = /(\d+(\.\d+)?\s*(kg|g|gm|gms|ml|l|ltr|litre|pc|pcs|pieces?)\b)|(\bpack of \d+)/i;
  const offers = [];
  const seen = new Set();
  let n = 0;
  for (const btn of addButtons()) {
    // the card: highest ancestor (≤ 10 up) that still holds exactly this one ADD button and a ₹ price
    let card = null;
    for (let a = btn.parentElement, up = 0; a && up < 10; a = a.parentElement, up++) {
      const adds = [...a.querySelectorAll("button,[role=button],div,span")].filter((el) => isAdd(el) && ![...el.children].some(isAdd));
      if (adds.length > 1) break;
      if (/₹/.test(a.innerText || "") || numericPrice(a)) card = a;
    }
    if (!card || seen.has(card)) continue;
    seen.add(card);
    const lines = (card.innerText || "").split("\n").map((s) => s.trim()).filter(Boolean);
    const priceEls = [...card.querySelectorAll("*")].filter((el) => el.children.length === 0 && rupee.test(own(el)));
    const live = priceEls.find((el) => !struck(el));
    const priceText = live ? own(live) : (lines.find((l) => rupee.test(l)) || numericPrice(card));
    if (!priceText) continue;
    const price = parseFloat(priceText.replace(/[₹,\s]/g, ""));
    const qtyText = lines.find((l) => qtyLine.test(l) && l.length < 40) || "";
    const alt = [...card.querySelectorAll("img[alt]")].map((i) => i.alt.trim()).find((a) => a.length > 3 && !/^(product|image|item)$/i.test(a));
    const name = alt || lines.filter((l) => !/₹|^add$|^add to cart$|options?$|\boff\b|^\d+(\.\d+)?$|mins?$|^\(.*\)$/i.test(l) && l !== qtyText)
      .sort((x, y) => y.length - x.length)[0];
    if (!name) continue;
    const key = "paa-" + (n++);
    card.setAttribute("data-paa-key", key);
    offers.push({ key, name, price, qtyText, options: lines.some((l) => /^\d+\s*options?$/i.test(l)) });
  }
  if (!offers.length) {
    // Mapping aid (saved only on the laptop when the hub runs with --shop-dump): what ADD-like and ₹ elements look like
    const adds = [...document.querySelectorAll("*")].filter((el) => /^\s*add\b/i.test(own(el)) && own(el).length < 20)
      .slice(0, 8).map((el) => ({ tag: el.tagName, text: own(el), kids: el.children.length, html: el.outerHTML.slice(0, 300) }));
    const prices = [...document.querySelectorAll("*")].filter((el) => el.children.length === 0 && /₹/.test(own(el)))
      .slice(0, 5).map((el) => { let a = el; for (let i = 0; i < 6 && a.parentElement; i++) a = a.parentElement; return a.outerHTML.slice(0, 1500); });
    return { state: "ok", offers: [], diag: { url: location.href, title: document.title, vis: document.visibilityState, rupeesInDom: (document.body.textContent.match(/₹/g) || []).length, bodyKids: document.body.children.length, adds, prices: [], html: (document.querySelector("main") || document.body).outerHTML.slice(0, 80000), tc: document.body.textContent.replace(/\s+/g, " ").slice(0, 800) } };
  }
  return { state: "ok", offers };
}

async function addItem(key, options, qtyText, count) {
  // (self-contained: chrome.scripting injects only this function)
async function addItemOnce(key, options, qtyText) {
  if (location.host === "www.swiggy.com" && !location.pathname.startsWith("/instamart")) {
    const wait = (ms) => new Promise((r) => setTimeout(r, ms));
    const txt = (el) => (el.innerText || el.textContent || "").trim();
    const press = (t) => {
      const r = t.getBoundingClientRect();
      const o = { bubbles: true, cancelable: true, clientX: r.left + r.width / 2, clientY: r.top + r.height / 2, button: 0 };
      for (const ty of ["pointerdown", "mousedown", "pointerup", "mouseup"]) t.dispatchEvent(ty.startsWith("pointer") ? new PointerEvent(ty, { ...o, pointerType: "mouse", isPrimary: true }) : new MouseEvent(ty, o));
      t.click();
    };
    const dish = document.querySelector(`[data-paa-key="${key}"]`);
    if (!dish) return { ok: false, reason: "the dish moved on the page" };
    const count = () => { const c = [...dish.querySelectorAll("button")].find((b) => /^\d+$/.test(txt(b)) && b.getBoundingClientRect().width > 0); return c ? parseInt(txt(c)) : 0; };
    if (count() > 0) return { ok: true, already: true };
    const add = [...dish.querySelectorAll("button")].find((b) => /^add$/i.test(txt(b)) && b.getBoundingClientRect().width > 0)
      || [...dish.querySelectorAll("button")].find((b) => /^add$/i.test(txt(b)));
    if (!add) return { ok: false, reason: "no Add button (sold out?)" };
    dish.scrollIntoView({ block: "center" });
    press(add);
    for (let i = 0; i < 12; i++) {
      await wait(600);
      const page = document.body.innerText || "";
      // another restaurant's food is in the cart: never replace it on the owner's behalf
      if (/items already in cart|replace cart|start afresh|discard (the )?(previous|current) (items|selection)/i.test(page)) {
        const no = [...document.querySelectorAll("button")].find((b) => /^(no|cancel)$/i.test(txt(b)));
        if (no) press(no);
        return { ok: false, reason: "your Swiggy cart has food from another restaurant — clear it first" };
      }
      // customisation sheet: keep the defaults and confirm
      const confirm = [...document.querySelectorAll("button")].find((b) => /^(add item( to cart)?|continue|add item - ₹|add to cart)/i.test(txt(b)) && b.getBoundingClientRect().width > 0 && !dish.contains(b));
      if (confirm && !/pay|checkout|place order/i.test(txt(confirm))) { press(confirm); await wait(1200); }
      if (count() > 0) return { ok: true };
    }
    return { ok: false, reason: "the Add button didn't respond" };
  }
  const wait = (ms) => new Promise((r) => setTimeout(r, ms));
  const own = (el) => (el.innerText || "").trim();
  const visible = (el) => { const r = el.getBoundingClientRect(); return r.width > 0 && r.height > 0; };
  const isAdd = (el) => visible(el) && ((/^(add|add to cart)$/i.test(own(el)) && ![...el.children].some((c) => /^(add|add to cart)$/i.test(own(c)))) ||
    (el.getAttribute("role") === "button" && /^add( item)?( to cart)?$/i.test(el.getAttribute("aria-label") || "")));
  const payWords = /\b(pay|checkout|place order|buy now|proceed)\b/i;
  const click = (el) => {
    if (payWords.test(own(el))) throw new Error("refused: looks like a payment button");
    el.scrollIntoView({ block: "center" });
    // a full press: some shops listen for pointer/mouse down-up, not just click
    const r = el.getBoundingClientRect();
    const o = { bubbles: true, cancelable: true, clientX: r.left + r.width / 2, clientY: r.top + r.height / 2, button: 0 };
    for (const t of ["pointerdown", "mousedown", "pointerup", "mouseup"]) {
      el.dispatchEvent(t.startsWith("pointer") ? new PointerEvent(t, { ...o, pointerType: "mouse", isPrimary: true }) : new MouseEvent(t, o));
    }
    el.click();
  };
  const card = document.querySelector(`[data-paa-key="${key}"]`);
  if (!card) return { ok: false, reason: "the product moved on the page" };
  const stepperIn = (c) => [...c.querySelectorAll("*")].some((el) => visible(el) &&
    (/decre|remove|minus|^-$|^−$/i.test((el.getAttribute("aria-label") || own(el)).trim()) || /remove|minus|decrement|count/i.test(el.getAttribute("data-testid") || "")));
  if (stepperIn(card)) return { ok: true, already: true }; // already in the cart: don't add a second one
  const btn = [...card.querySelectorAll("*")].find(isAdd);
  if (!btn) return { ok: false, reason: "it's out of stock" };
  const before = new Set([...document.querySelectorAll("*")].filter(isAdd));
  click(btn);
  await wait(1500);
  if (options) {
    // A sizes sheet opened: click ADD on the row with the chosen pack size
    const norm = (s) => s.toLowerCase().replace(/\s+/g, "");
    const want = norm(qtyText);
    const fresh = [...document.querySelectorAll("*")].filter((el) => isAdd(el) && !before.has(el));
    const row = fresh.find((b) => {
      for (let a = b.parentElement, up = 0; a && up < 5; a = a.parentElement, up++) if (norm(a.innerText || "").includes(want)) return true;
      return false;
    });
    if (!row) return { ok: false, reason: "that pack size wasn't in the sizes list" };
    click(row);
    await wait(1500);
    document.dispatchEvent(new KeyboardEvent("keydown", { key: "Escape", bubbles: true }));
    return { ok: true };
  }
  // Added = the add button turned into a quantity stepper (or the card changed and now shows a count)
  for (let i = 0; i < 6; i++) {
    const still = [...card.querySelectorAll("*")].some(isAdd);
    if (!still || stepperIn(card)) return { ok: true };
    await wait(500);
  }
  return { ok: false, reason: "the add button didn't respond", diag: card.outerHTML.replace(/<svg.*?<\/svg>/gs, "<svg/>").slice(0, 3000) };
}

  const r1 = await addItemOnce(key, options, qtyText);
  if (!r1 || !r1.ok || r1.already || !(count > 1)) return r1;
  // more than one: press the card's "+" (count - 1) times
  const card = document.querySelector(`[data-paa-key="${key}"]`);
  const lbl = (el) => ((el.getAttribute && el.getAttribute("aria-label")) || el.innerText || el.textContent || "").trim();
  for (let i = 1; i < count; i++) {
    const plus = card && [...card.querySelectorAll("button,[role=button],div,span")].reverse().find((el) =>
      /^\+$|increase|increment|add one more|^add$/i.test(lbl(el)) && !/^add$/i.test(lbl(el)) && el.getBoundingClientRect().width > 0);
    if (!plus) return { ok: true, partial: i };
    plus.click();
    await new Promise((r) => setTimeout(r, 900));
  }
  return { ok: true };
}
