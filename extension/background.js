// PAA Shopper: takes shopping jobs from the PAA hub on this laptop (127.0.0.1 only), reads the shop's search results
// in a background tab of the owner's own Chrome, asks the hub which item fits (cheapest per 100 g/ml that keeps the
// owner's size and brand), adds it to the account's cart and closes the tab. It never opens checkout and never pays.
// If the site shows a check/block or a login wall, it stops and reports — no retries, no workarounds.

const HUB = "http://127.0.0.1:8766";
let looping = false;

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
        job = (await hub("/ext/next")).job;
        await status("connected");
      } catch (e) {
        await status("hub not running");
        break; // the alarm brings us back
      }
      if (job) await runJob(job);
    }
  } finally {
    looping = false;
  }
}

chrome.alarms.create("paa", { periodInMinutes: 0.5 });
chrome.alarms.onAlarm.addListener(() => loop());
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

async function runJob(job) {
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
    const added = await inTab(tab.id, addItem, [answer.pick, answer.options, answer.qtyText || ""]);
    await done(added && added.ok ? "added" : "error", (added && added.reason) || "the add button didn't respond");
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
  const loginBtn = [...document.querySelectorAll("a,button,div,span")].find((el) =>
    /^(login|log in|sign in|login\/sign up|login \/ sign up)$/i.test(own(el)) && visible(el) && el.getBoundingClientRect().top < 200);
  if (loginBtn) return { state: "login" };

  const isAdd = (el) => /^(add|add to cart)$/i.test(own(el)) && visible(el);
  const addButtons = () => [...document.querySelectorAll("button,[role=button],div,span")].filter((el) =>
    isAdd(el) && ![...el.children].some(isAdd));
  // Load more results: scroll a few screens
  for (let i = 0; i < 4; i++) { window.scrollBy(0, window.innerHeight * 1.5); await wait(900); }
  window.scrollTo(0, 0);
  await wait(500);

  const rupee = /^₹\s*([\d,]+(?:\.\d+)?)$/;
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
      if (/₹/.test(a.innerText || "")) card = a;
    }
    if (!card || seen.has(card)) continue;
    seen.add(card);
    const lines = (card.innerText || "").split("\n").map((s) => s.trim()).filter(Boolean);
    const priceEls = [...card.querySelectorAll("*")].filter((el) => el.children.length === 0 && rupee.test(own(el)));
    const live = priceEls.find((el) => !/line-through/.test(getComputedStyle(el).textDecorationLine + getComputedStyle(el.parentElement).textDecorationLine));
    const priceText = live ? own(live) : lines.find((l) => rupee.test(l));
    if (!priceText) continue;
    const price = parseFloat(priceText.replace(/[₹,\s]/g, ""));
    const qtyText = lines.find((l) => qtyLine.test(l) && l.length < 40) || "";
    const name = lines.filter((l) => !/₹|^add$|^add to cart$|options?$|\boff\b|^\d+(\.\d+)?$|mins?$|^\(.*\)$/i.test(l) && l !== qtyText)
      .sort((x, y) => y.length - x.length)[0];
    if (!name) continue;
    const key = "paa-" + (n++);
    card.setAttribute("data-paa-key", key);
    offers.push({ key, name, price, qtyText, options: lines.some((l) => /^\d+\s*options?$/i.test(l)) });
  }
  if (!offers.length) return { state: /no results|couldn.t find|no products/.test(low) ? "ok" : "ok", offers: [] };
  return { state: "ok", offers };
}

async function addItem(key, options, qtyText) {
  const wait = (ms) => new Promise((r) => setTimeout(r, ms));
  const own = (el) => (el.innerText || "").trim();
  const visible = (el) => { const r = el.getBoundingClientRect(); return r.width > 0 && r.height > 0; };
  const isAdd = (el) => /^(add|add to cart)$/i.test(own(el)) && visible(el) && ![...el.children].some((c) => /^(add|add to cart)$/i.test(own(c)));
  const payWords = /\b(pay|checkout|place order|buy now|proceed)\b/i;
  const click = (el) => {
    if (payWords.test(own(el))) throw new Error("refused: looks like a payment button");
    el.scrollIntoView({ block: "center" });
    el.click();
  };
  const card = document.querySelector(`[data-paa-key="${key}"]`);
  if (!card) return { ok: false, reason: "the product moved on the page" };
  const btn = [...card.querySelectorAll("*")].find(isAdd);
  if (!btn) return { ok: false, reason: "it's already in the cart or out of stock" };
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
  const still = [...card.querySelectorAll("*")].some(isAdd);
  return still ? { ok: false, reason: "the add button didn't respond" } : { ok: true };
}
