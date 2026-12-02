"""SRM Academia pages → the owner's academic schedule (no network here, no AI: plain parsing).

The phone signs in (the owner types their own password in a WebView), fetches these Zoho Creator "page-embed" pages
with its own cookies and sends the raw pages here. Cookies never leave the phone. Pages:
  My_Time_Table_2023_24          profile + registered courses with their slots
  Unified_Time_Table_*           slot grid: (day order, hour) → slot letters
  Academic_Planner_*             date → day order, holidays, events (exams appear here)
  My_Attendance                  attendance per course + internal marks per test
Approach learned from open-source readers of the same pages (campussy, academia_scrapper_api_fast).
"""
from __future__ import annotations

import datetime as _dt
import html as _html
import re

MONTHS = {m: i for i, m in enumerate(["jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"], 1)}
CODE = re.compile(r"^\d{2}[A-Z]{2,4}\d{3}[A-Z0-9]*$")
# SRM KTR bell timings, used when the unified page doesn't print them (hour 1..12)
DEFAULT_TIMES = ["08:00-08:50", "08:50-09:40", "09:45-10:35", "10:40-11:30", "11:35-12:25", "12:30-13:20",
                 "13:25-14:15", "14:20-15:10", "15:10-16:00", "16:00-16:50", "16:50-17:30", "17:30-18:10"]
EXAM = re.compile(r"\b(exam\w*|test\w*|cla|ct|ft|cycle|assessment|viva|practical|model|end\s*sem\w*|mid\s*sem\w*|quiz|"
                  r"internal\w*|semester)\b|\bct-?\s*\d|\bft-?\s*\d|\bcla-?\s*\d", re.I)


# ── decoding ──
def _unescape_once(s: str) -> str:
    s = re.sub(r"\\x([0-9A-Fa-f]{2})", lambda m: chr(int(m.group(1), 16)), s)
    s = re.sub(r"\\u([0-9A-Fa-f]{4})", lambda m: chr(int(m.group(1), 16)), s)
    for a, b in (("\\/", "/"), ("\\n", "\n"), ("\\t", "\t"), ("\\r", "\r"), ("\\'", "'"), ('\\"', '"'), ("\\-", "-")):
        s = s.replace(a, b)
    return s.replace("\\\\", "\\")


def decode(raw: str) -> str:
    """Peels the layers of JS string escaping Zoho wraps around the page HTML."""
    m = re.search(r"pageSanitizer\.sanitize\s*\(\s*(['\"])(.*?)\1\s*\)", raw or "", re.S)
    s = m.group(2) if m else (raw or "")
    for _ in range(8):
        n = _unescape_once(s)
        if n == s:
            break
        s = n
        if not re.search(r"\\x[0-9A-Fa-f]{2}|\\/|\\n|\\\\", s):
            break
    return s


def txt(s: str) -> str:
    s = re.sub(r"<[^>]+>", " ", s)
    return re.sub(r"\s+", " ", _html.unescape(s).replace("\xa0", " ")).strip()


def _cells(row: str) -> list[str]:
    return [txt(c) for c in re.findall(r"<t[dh][^>]*>([\s\S]*?)</t[dh]>", row, re.I)]


def _rows(html: str) -> list[str]:
    return re.findall(r"<tr[^>]*>([\s\S]*?)(?=<tr[^>]*>|</table|$)", html, re.I)


# ── My_Time_Table: profile + courses ──
def parse_timetable(raw: str) -> dict:
    html = decode(raw)
    i = html.find("Registration Number")
    flat = txt(html[i:i + 3000]) if i >= 0 else txt(html[:4000])

    def grab(label: str, stop: str) -> str:
        m = re.search(label + r"\s*:?\s*(.*?)\s*(?=" + stop + ")", flat, re.I)
        return m.group(1).strip() if m else ""

    profile = {
        "reg_no": grab("Registration Number", r"Name\s*:"),
        "name": grab(r"Name", r"Combo|Batch|Mobile"),
        "batch": re.sub(r"\D", "", grab(r"Batch", r"Mobile\s*:|Program\s*:").split("/")[-1])[:1],
        "program": grab("Program", r"Department\s*:"),
        "department": grab("Department", r"Semester\s*:"),
        "semester": re.sub(r"\D.*$", "", grab("Semester", r"Enrollment|Status|S\.No|$")),
    }
    body = re.sub(r"<!--[\s\S]*?-->", "", html)
    hdr = re.search(r"S\.No[\s\S]*?Academic Year[\s\S]*?</t[dh]>", body, re.I)
    after = body[hdr.end():] if hdr else body
    cells = [txt(c) for c in re.findall(r"<td[^>]*>([\s\S]*?)</td>", after, re.I)]
    order = ["sno", "code", "title", "credit", "regn_type", "category", "course_type", "faculty", "slot", "room", "year"]
    courses, seen, k = [], set(), 0
    while k < len(cells) - 1:
        if re.fullmatch(r"\d{1,3}", cells[k]) and re.match(r"\d{2}[A-Z]{2,4}\d{3}", cells[k + 1]):
            rec = dict(zip(order, cells[k:k + len(order)]))
            if len(rec) >= 9 and (rec["code"], rec["slot"]) not in seen:
                seen.add((rec["code"], rec["slot"]))
                slots = [s.strip().upper() for s in re.split(r"[/,\-]", rec.get("slot", "")) if s.strip()]
                courses.append({"code": rec["code"], "title": rec.get("title", ""), "credit": rec.get("credit", ""),
                                "type": rec.get("course_type", ""), "faculty": rec.get("faculty", "").split("(")[0].strip(),
                                "slots": slots, "room": rec.get("room", ""),
                                "lab": any(re.match(r"^[PL]\d", s) for s in slots)})
            k += len(order)
            continue
        k += 1
    return {"profile": profile, "courses": courses}


# ── Unified_Time_Table: (day order, hour) → slots ──
def _hhmm(t: str) -> str:
    h, m = (int(x) for x in re.split(r"[:.]", t))
    if h < 8:
        h += 12          # the page writes 01:25 for 1:25 pm
    return f"{h:02d}:{m:02d}"


def parse_unified(raw: str) -> dict:
    html = decode(raw)
    rows = [_cells(r) for r in re.findall(r"<tr[^>]*>([\s\S]*?)</tr>", html, re.I)]
    hours, head = [], -1
    for i, c in enumerate(rows):
        if any(re.search(r"day\s*order", x, re.I) for x in c) or any(x.lower().startswith("hour") for x in c[:1]):
            nums = [x for x in c if re.fullmatch(r"\d{1,2}", x)]
            if nums:
                hours, head = nums, i
                break
    times = []
    for c in rows[:head + 1] if head >= 0 else rows[:6]:
        for x in c:
            m = re.search(r"(\d{1,2}[:.]\d{2})\s*[-–to ]+\s*(\d{1,2}[:.]\d{2})", x)
            if m:
                times.append(_hhmm(m.group(1)) + "-" + _hhmm(m.group(2)))
    grid = {}
    for c in rows[head + 1:] if head >= 0 else rows:
        if not c:
            continue
        m = re.search(r"Day\s*(\d+)", c[0], re.I)
        if not m:
            continue
        cols = c[len(c) - len(hours):] if hours else c[1:]
        day = {}
        for j, cell in enumerate(cols):
            slots = [s.strip().upper() for s in re.split(r"[/,]", cell) if s.strip() and s.strip() != "-"]
            if slots:
                day[str(hours[j] if hours else j + 1)] = slots
        if day:
            grid[m.group(1)] = day
    if len(times) < len(hours or []) or not times:
        times = DEFAULT_TIMES
    return {"times": times, "grid": grid}


# ── Academic_Planner: date → day order / holiday / event ──
def planner_page(d: _dt.date) -> str:
    if d.month >= 6:
        return f"Academic_Planner_{d.year}_{(d.year + 1) % 100:02d}_ODD"
    return f"Academic_Planner_{d.year - 1}_{d.year % 100:02d}_EVEN"


def parse_planner(raw: str) -> dict:
    html = _html.unescape(decode(raw))
    blocks, seen = [], set()
    for m in re.finditer(r"\b(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)\s*'?\s*(\d{2})\b", html, re.I):
        key = (2000 + int(m.group(2)), MONTHS[m.group(1).lower()])
        if key not in seen:
            seen.add(key); blocks.append(key)
        if len(blocks) >= 8:
            break
    html = re.sub(r"</tr>(\s*<td)", r"</tr><tr>\1", html, flags=re.I)
    days = {}
    for r in _rows(html):
        c = _cells(r)
        if len(c) < 20:
            continue
        for b in range(min(len(c) // 5, len(blocks))):
            dn, wd, ev, do = c[b * 5], c[b * 5 + 1], c[b * 5 + 2], c[b * 5 + 3].strip()
            if not dn.isdigit() or not 1 <= int(dn) <= 31:
                continue
            y, mo = blocks[b]
            try:
                iso = _dt.date(y, mo, int(dn)).isoformat()
            except ValueError:
                continue
            dm = re.fullmatch(r"(?:do|day\s*order)?\s*-?\s*([1-9])", do, re.I)
            order = int(dm.group(1)) if dm else None
            days[iso] = {"weekday": wd, "day_order": order, "event": ev if ev and ev != "-" else "", "holiday": order is None}
    return {"days": days}


# ── My_Attendance: attendance + internal marks ──
def _num(s: str) -> float | None:
    m = re.search(r"-?\d+(?:\.\d+)?", s or "")
    return float(m.group(0)) if m else None


def parse_attendance(raw: str) -> dict:
    html = decode(raw)
    tables = re.findall(r"<table[\s\S]*?</table>", html, re.I)
    att = []
    for t in tables:
        low = txt(t).lower()
        if "course code" in low and "conducted" in low and "absent" in low and "test performance" not in low:
            rows = [_cells(r) for r in re.findall(r"<tr[^>]*>([\s\S]*?)</tr>", t, re.I)]
            head = [h.lower() for h in rows[0]] if rows else []
            ix = lambda *ks: next((i for i, h in enumerate(head) if any(k in h for k in ks)), -1)
            ic, it, icat, ifac, islot, iroom = ix("code"), ix("title"), ix("category"), ix("faculty"), ix("slot"), ix("room")
            icon, iab, ipct = ix("conducted"), ix("absent"), ix("attn", "%", "percent")
            for c in rows[1:]:
                if len(c) <= max(icon, iab):
                    continue
                code = (c[ic] if ic >= 0 else c[0]).split(" ")[0]
                if not CODE.match(code):
                    continue
                held, absent = int(_num(c[icon]) or 0), int(_num(c[iab]) or 0)
                pct = _num(c[ipct]) if ipct >= 0 else None
                if pct is None and held:
                    pct = round((held - absent) * 100 / held, 2)
                present = held - absent
                can_miss = max(0, int(present / 0.75 - held)) if held else 0
                need = max(0, int(-(-(0.75 * held - present) // 0.25))) if pct is not None and pct < 75 else 0
                att.append({"code": code, "title": c[it] if it >= 0 else "", "category": c[icat] if icat >= 0 else "",
                            "faculty": (c[ifac].split("(")[0].strip() if ifac >= 0 else ""),
                            "slot": c[islot] if islot >= 0 else "", "room": c[iroom] if iroom >= 0 else "",
                            "held": held, "absent": absent, "percent": pct, "can_miss": can_miss, "must_attend": need})
            break
    marks = []
    for t in tables:
        low = txt(t[:600]).lower()
        if "course code" in low and "test performance" in low:
            # rows: [code][type][<table> of tests]; split on top-level rows by the course code cell
            for m in re.finditer(r"<td[^>]*>\s*(\d{2}[A-Z]{2,4}\d{3}[A-Z0-9]*)\s*</td>\s*<td[^>]*>([\s\S]*?)</td>\s*<td[^>]*>([\s\S]*?)(?=<td[^>]*>\s*\d{2}[A-Z]{2,4}\d{3}|</table>\s*</td>\s*</tr>\s*</table>|$)", t, re.I):
                tests = []
                for name, mx, got in re.findall(r"<strong>\s*([^<]+?)\s*/\s*([\d.]+)\s*</strong>\s*(?:<br\s*/?>)?\s*([^<]*)", m.group(3), re.I):
                    g = _num(got)
                    tests.append({"test": name.strip(), "max": float(mx), "got": g, "absent": g is None and "ab" in got.lower()})
                if tests:
                    marks.append({"code": m.group(1), "type": txt(m.group(2)), "tests": tests})
            break
    return {"attendance": att, "marks": marks}


# ── when classes run this semester ──
# Strong: "Last working day", "Last instructional day", "Classes end on" → classes run through that day.
LAST_DAY = re.compile(r"last\s*(working|instructional|teaching|class\w*)\s*day|last\s*day\s*(of|for)\s*(the\s*)?(class|instruction|teaching)\w*|"
                      r"(class\w*|instruction|teaching)\s*(end|ends|concludes?|closes?|completion)|end\s*of\s*(class\w*|instruction|teaching)", re.I)
# Weaker: end-semester exams start → classes stop the day before; "semester ends" → that day.
EXAMS_START = re.compile(r"(end\s*-?\s*sem\w*|university)\s*(theory\s*|practical\s*)?(exam\w*)|"
                         r"commencement\s*of\s*(the\s*)?(end\s*-?\s*sem\w*\s*)?(theory\s*|practical\s*)?exam\w*", re.I)
SEM_END = re.compile(r"semester\s*ends?|end\s*of\s*(the\s*)?semester", re.I)
FIRST_DAY = re.compile(r"(commencement|start|beginning|re-?open\w*)\s*(of\s*)?(the\s*)?(class\w*|instruction|semester|academic)|"
                       r"class\w*\s*(begin|start|commence|re-?open)\w*|first\s*(working|instructional)\s*day", re.I)
NO_CLASS_DAY = re.compile(r"\b(holiday|vacation|no\s*class\w*|break|leave|bandh|closed)\b", re.I)


def _day_before(iso: str) -> str:
    return (_dt.date.fromisoformat(iso) - _dt.timedelta(days=1)).isoformat()


ROMAN = {1: "I", 2: "II", 3: "III", 4: "IV", 5: "V"}


def _for_year(ev: str, year: int | None) -> bool | None:
    """Does a calendar line like "Last Working Day - B. Tech - II,III,IV / M. Tech - I,II" name this year of study?
    None when the line names no years (it applies to everyone)."""
    lists = re.findall(r"-\s*((?:IV|V|I{1,3})(?:\s*,\s*(?:IV|V|I{1,3}))*)\b", ev)
    if not lists or not year:
        return None
    btech = re.search(r"B\.?\s*Tech[^/]*?-\s*((?:IV|V|I{1,3})(?:\s*,\s*(?:IV|V|I{1,3}))*)", ev, re.I)
    names = [x.strip() for x in (btech.group(1) if btech else lists[0]).split(",")]
    return ROMAN.get(year) in names


def term(days: dict, year: int | None = None) -> dict:
    """Reads the planner's events for when this semester's classes start and end. Every date outside that window,
    and any day the calendar calls a holiday/vacation, is marked no_classes (with why), whatever day order it prints."""
    first = why_start = ""
    strong, weak = [], []
    for iso in sorted(days):
        ev = days[iso]["event"]
        if not ev:
            continue
        if FIRST_DAY.search(ev) and not first:
            first, why_start = iso, ev
        if LAST_DAY.search(ev):
            if _for_year(ev, year) is not False:      # skip "Last Working Day" lines for other years
                strong.append((0 if _for_year(ev, year) else 1, iso, ev))
        elif EXAMS_START.search(ev) and not re.search(r"\b(cla|ct|cycle|unit|internal|model|mid)\b", ev, re.I):
            weak.append((_day_before(iso), ev))
        elif SEM_END.search(ev):
            weak.append((iso, ev))
    # a line naming his year beats a general one; then the earliest
    last, why_end = (min(strong)[1:] if strong else min(weak) if weak else ("", ""))
    for iso, d in days.items():
        if first and iso < first:
            d["no_classes"], d["why"] = True, "classes haven't started yet (" + why_start + ")"
        elif last and iso > last:
            d["no_classes"], d["why"] = True, "classes are over for the semester (" + why_end + ")"
        elif d["event"] and NO_CLASS_DAY.search(d["event"]):
            d["no_classes"], d["why"] = True, d["event"]
        elif d["day_order"] is None:
            d["no_classes"], d["why"] = True, d["event"] or "no day order (holiday)"
    return {"classes_from": first or None, "classes_until": last or None, "start_event": why_start, "end_event": why_end}


# ── everything together ──
def _gap(a: str, b: str) -> int:
    try:
        return (int(b[:2]) * 60 + int(b[3:5])) - (int(a[:2]) * 60 + int(a[3:5]))
    except ValueError:
        return 999


def build(pages: dict[str, str], today: str = "") -> dict:
    """pages: {page name: raw response}. Returns the normalized academic picture, with the day-by-day schedule
    already worked out (date → classes with times and rooms) so the phone only has to look it up."""
    out = {"profile": {}, "courses": [], "attendance": [], "marks": [], "days": {}, "schedule": {}, "exams": [], "events": [], "term": {},
           "missing": []}
    tt = next((v for k, v in pages.items() if k.startswith("My_Time_Table")), None)
    if tt:
        out.update(parse_timetable(tt))
    else:
        out["missing"].append("timetable")
    batch = out["profile"].get("batch") or "1"
    uni = None
    for k, v in pages.items():
        if k.lower().startswith("unified_time_table") and k.lower().endswith("batch_" + batch):
            uni = parse_unified(v)
    if not uni or not uni["grid"]:
        uni = next((u for u in (parse_unified(v) for k, v in pages.items() if k.lower().startswith("unified")) if u["grid"]), None)
    if not uni:
        out["missing"].append("unified")
    plan = {}
    for k, v in pages.items():
        if k.startswith("Academic_Planner"):
            plan.update(parse_planner(v)["days"])
    if not plan:
        out["missing"].append("planner")
    out["days"] = plan
    sem = re.sub(r"\D", "", str(out["profile"].get("semester") or ""))
    out["term"] = term(plan, (int(sem) + 1) // 2 if sem else None)
    at = next((v for k, v in pages.items() if "attendance" in k.lower() and parse_attendance(v)["attendance"]), None) or \
        next((v for k, v in pages.items() if "attendance" in k.lower()), None)
    if at:
        out.update(parse_attendance(at))
    else:
        out["missing"].append("attendance")

    by_slot = {}
    for c in out["courses"]:
        for s in c["slots"]:
            by_slot.setdefault(s, c)
    if uni:
        for iso, d in plan.items():
            if not d["day_order"] or d.get("no_classes"):
                continue
            classes = []
            for hour, slots in sorted(uni["grid"].get(str(d["day_order"]), {}).items(), key=lambda x: int(x[0])):
                for s in slots:
                    c = by_slot.get(s)
                    if c:
                        h = int(hour)
                        t = uni["times"][h - 1] if 0 < h <= len(uni["times"]) else ""
                        start, _, end = t.partition("-")
                        # consecutive hours of the same course (labs) become one block
                        if classes and classes[-1]["code"] == c["code"] and _gap(classes[-1]["end"], start) <= 10:
                            classes[-1]["end"] = end
                            continue
                        classes.append({"start": start, "end": end, "code": c["code"], "title": c["title"],
                                        "room": c["room"], "faculty": c["faculty"], "lab": c["lab"], "slot": s})
                        break
            out["schedule"][iso] = classes
    for iso, d in sorted(plan.items()):
        if d["event"]:
            out["events"].append({"date": iso, "what": d["event"]})
            if EXAM.search(d["event"]):
                out["exams"].append({"date": iso, "what": d["event"]})
    return out


# ── Student Portal (sp.srmist.edu.in): any report page → tables; exam schedule rows → dated exams ──
_DATE = re.compile(r"\b(\d{1,2})[-/. ](\d{1,2}|[A-Za-z]{3,9})[-/. ](\d{2,4})\b")
_TIME = re.compile(r"\b(\d{1,2}[:.]\d{2})\s*(am|pm|AM|PM)?\b|\b(FN|AN|forenoon|afternoon)\b", re.I)


def _iso(day: str, mon: str, yr: str) -> str | None:
    try:
        m = int(mon) if mon.isdigit() else MONTHS[mon[:3].lower()]
        y = int(yr) + (2000 if len(yr) == 2 else 0)
        return _dt.date(y, m, int(day)).isoformat()
    except (ValueError, KeyError):
        return None


def sp_tables(raw: str) -> list[dict]:
    """Every table on a portal page as {headers, rows} (rows are lists of cell text; nested tables flattened)."""
    out = []
    for t in re.findall(r"<table[\s\S]*?</table>", raw or "", re.I):
        rows = [_cells(r) for r in re.findall(r"<tr[^>]*>([\s\S]*?)</tr>", t, re.I)]
        rows = [r for r in rows if any(x.strip() for x in r)]
        if len(rows) < 2:
            continue
        head = rows[0]
        out.append({"headers": head, "rows": rows[1:200]})
    return out


def sp_build(pages: list[dict]) -> dict:
    """pages: [{label, name, html}] → {reports: [{label, tables}], exams: [{date, code, title, time, what}]}."""
    reports, exams, seen = [], [], set()
    for p in pages:
        tabs = sp_tables(p.get("html") or "")
        if not tabs:
            continue
        reports.append({"label": p.get("label") or p.get("name") or "", "name": p.get("name") or "", "tables": tabs[:6]})
        examish = re.search(r"exam|hall|schedule|time\s*table|timetable|test", (p.get("label") or "") + " " + (p.get("name") or ""), re.I)
        for tb in tabs:
            for r in tb["rows"]:
                line = " | ".join(r)
                d = _DATE.search(line)
                code = next((x for x in r if re.match(r"^\d{2}[A-Z]{2,4}\d{3}", x.strip())), None)
                if not d or not (code or examish):
                    continue
                iso = _iso(*d.groups())
                if not iso:
                    continue
                rest = line[d.end():]
                tm = re.search(r"\b\d{1,2}[:.]\d{2}\s*(?:am|pm)?(?:\s*[-–to]+\s*\d{1,2}[:.]\d{2}\s*(?:am|pm)?)?", rest, re.I) or _TIME.search(rest)
                title = ""
                if code:
                    i = r.index(code)
                    title = next((x for x in r[i + 1:] if re.search(r"[A-Za-z]{4}", x) and not _DATE.search(x)), "")
                key = (iso, code or line[:60])
                if key in seen:
                    continue
                seen.add(key)
                exams.append({"date": iso, "code": (code or "").strip(), "title": title,
                              "time": (tm.group(0) if tm else ""), "what": ((p.get("label") or "Exam") + ": " + (title or code or line[:80])).strip(),
                              "from": p.get("label") or p.get("name") or ""})
    exams.sort(key=lambda e: (e["date"], e["time"]))
    return {"reports": reports, "exams": exams}
