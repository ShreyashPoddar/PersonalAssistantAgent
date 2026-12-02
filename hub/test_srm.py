"""SRM page parsing on made-up pages shaped like the real ones (no real student data in the repo)."""
import unittest

import srm


def embed(html: str) -> str:
    # how Zoho wraps a page: JS-escaped inside pageSanitizer.sanitize('...')
    esc = "".join("\\x%02x" % ord(ch) if ch in "<>\"'=&" else ch for ch in html).replace("/", "\\/")
    return "<script>var x = pageSanitizer.sanitize('" + esc + "');</script>"


TT = embed("""<table><tr><td>Registration Number:</td><td>RA0000000000001</td></tr><tr><td>Name:</td><td>TEST STUDENT</td></tr>
<tr><td>Combo / Batch:</td><td>1/2</td></tr><tr><td>Mobile:</td><td>0</td></tr><tr><td>Program:</td><td>B.Tech</td></tr>
<tr><td>Department:</td><td>ECE-(A Section)</td></tr><tr><td>Semester:</td><td>5</td></tr></table>
<table><tr><td><strong>S.No</strong></td><td>Course Code</td><td>Course Title</td><td>Credit</td><td>Regn. Type</td><td>Category</td>
<td>Course Type</td><td>Faculty Name</td><td>Slot</td><!--<td>GCR Code</td>--><td>Room No.</td><td>Academic Year</td></tr>
<td>1</td><td>21ECC301T</td><td>Signals</td><td>3</td><td>Regular</td><td>PC</td><td>Theory</td><td>Dr. A (100)</td><td>A</td><td>TP 101</td><td>AY2026-27</td>
<td>2</td><td>21ECC302L</td><td>Signals Lab</td><td>1</td><td>Regular</td><td>PC</td><td>Practical</td><td>Dr. B (101)</td><td>P3-P4-</td><td>TP 2 Lab</td><td>AY2026-27</td>
</table>""")

UNI = embed("""<table><tr><td>FROM</td><td>08:00</td><td>08:50</td><td>09:45</td><td>10:40</td></tr>
<tr><td>Hour / Day Order</td><td>1</td><td>2</td><td>3</td><td>4</td></tr>
<tr><td>Day 1</td><td>A</td><td>B</td><td>P3</td><td>P4</td></tr>
<tr><td>Day 2</td><td>C</td><td>A / X</td><td>D</td><td>E</td></tr></table>""")

PLAN = embed("""<table><tr><th>Dec '26</th><th></th><th></th><th></th><th></th><th>Jan '27</th></tr>"""
             + "".join(f"<tr><td>{d}</td><td>Mon</td><td>{'CLA-1 Exam' if d == 3 else ('Holiday' if d == 4 else '-')}</td>"
                       f"<td>{'-' if d == 4 else (1 if d % 2 else 2)}</td><td></td>"
                       f"<td>{d}</td><td>Tue</td><td>-</td><td>{1 if d % 2 else 2}</td><td></td>"
                       + "<td>x</td>" * 10 + "</tr>" for d in range(1, 6)) + "</table>")

ATT = embed("""<table><tr><td>Course Code</td><td>Course Title</td><td>Category</td><td>Faculty Name</td><td>Slot</td><td>Room No</td>
<td>Hours Conducted</td><td>Hours Absent</td><td>Attn %</td></tr>
<tr><td>21ECC301T Regular</td><td>Signals</td><td>Theory</td><td>Dr. A (100)</td><td>A</td><td>TP 101</td><td>40</td><td>12</td><td>70.00</td></tr>
<tr><td>21ECC302L Regular</td><td>Signals Lab</td><td>Practical</td><td>Dr. B (101)</td><td>P3-P4-</td><td>TP 2 Lab</td><td>20</td><td>0</td><td>100.00</td></tr>
</table>
<table><tr><td>Course Code</td><td>Course Type</td><td>Test Performance</td></tr>
<tr><td>21ECC301T</td><td>Theory</td><td><table><tr><td><strong>FT-I/5.00</strong><br>4.50</td><td><strong>FT-II/10.00</strong><br>Abs</td></tr></table></td></tr>
</table>""")


class SrmTest(unittest.TestCase):
    def test_decode(self):
        self.assertIn("<table>", srm.decode(TT))

    def test_timetable(self):
        t = srm.parse_timetable(TT)
        self.assertEqual(t["profile"]["reg_no"], "RA0000000000001")
        self.assertEqual(t["profile"]["batch"], "2")
        self.assertEqual(t["profile"]["semester"], "5")
        self.assertEqual([c["code"] for c in t["courses"]], ["21ECC301T", "21ECC302L"])
        self.assertEqual(t["courses"][1]["slots"], ["P3", "P4"])
        self.assertTrue(t["courses"][1]["lab"])
        self.assertEqual(t["courses"][0]["faculty"], "Dr. A")

    def test_unified(self):
        u = srm.parse_unified(UNI)
        self.assertEqual(u["grid"]["1"]["3"], ["P3"])
        self.assertEqual(u["grid"]["2"]["2"], ["A", "X"])
        self.assertEqual(u["times"][0], "08:00-08:50")   # page prints start times only -> default bell times

    def test_planner(self):
        d = srm.parse_planner(PLAN)["days"]
        self.assertEqual(d["2026-12-01"]["day_order"], 1)
        self.assertTrue(d["2026-12-04"]["holiday"])
        self.assertEqual(d["2026-12-03"]["event"], "CLA-1 Exam")
        self.assertEqual(d["2027-01-02"]["day_order"], 2)

    def test_attendance_and_marks(self):
        a = srm.parse_attendance(ATT)
        s = a["attendance"][0]
        self.assertEqual((s["code"], s["held"], s["absent"], s["percent"]), ("21ECC301T", 40, 12, 70.0))
        self.assertEqual(s["must_attend"], 8)     # (28+8)/(40+8) = 75%
        self.assertEqual(a["attendance"][1]["can_miss"], 6)   # 20/26 >= 75%
        m = a["marks"][0]
        self.assertEqual(m["code"], "21ECC301T")
        self.assertEqual(m["tests"][0], {"test": "FT-I", "max": 5.0, "got": 4.5, "absent": False})
        self.assertTrue(m["tests"][1]["absent"])

    def test_build_schedule(self):
        pages = {"My_Time_Table_2023_24": TT, "Unified_Time_Table_2025_batch_2": UNI,
                 "Academic_Planner_2026_27_ODD": PLAN, "My_Attendance": ATT}
        b = srm.build(pages)
        day1 = b["schedule"]["2026-12-01"]
        self.assertEqual([(c["code"], c["start"], c["end"]) for c in day1],
                         [("21ECC301T", "08:00", "08:50"), ("21ECC302L", "09:45", "11:30")])   # lab hours merged
        self.assertNotIn("2026-12-04", b["schedule"])
        self.assertEqual(b["exams"], [{"date": "2026-12-03", "what": "CLA-1 Exam"}])
        self.assertEqual(b["missing"], [])

    def test_term_end(self):
        def day(o, ev=""): return {"weekday": "", "day_order": o, "event": ev, "holiday": o is None}
        days = {"2026-07-10": day(1, "Commencement of classes"), "2026-07-09": day(None),
                "2026-09-20": day(2, "CLA-2 Exam"), "2026-10-05": day(3, "Diwali holiday"),
                "2026-11-14": day(4, "Last working day"), "2026-11-16": day(5), "2026-11-25": day(1, "End Semester Theory Examination begins"),
                "2026-12-20": day(2, "End of the semester")}
        r = srm.term(days)
        self.assertEqual((r["classes_from"], r["classes_until"]), ("2026-07-10", "2026-11-14"))
        self.assertTrue(days["2026-11-16"]["no_classes"])          # a day order is printed, but classes are over
        self.assertIn("over for the semester", days["2026-11-16"]["why"])
        self.assertTrue(days["2026-07-09"]["no_classes"])
        self.assertTrue(days["2026-10-05"]["no_classes"])          # holiday even with a day order
        self.assertNotIn("no_classes", days["2026-09-20"])         # CLA day still has classes
        self.assertNotIn("no_classes", days["2026-11-14"])

    def test_term_from_exams_only(self):
        def day(o, ev=""): return {"weekday": "", "day_order": o, "event": ev, "holiday": o is None}
        days = {"2026-11-20": day(1), "2026-11-23": day(2, "Commencement of End Semester Examinations")}
        self.assertEqual(srm.term(days)["classes_until"], "2026-11-22")
        self.assertTrue(days["2026-11-23"]["no_classes"])

    def test_student_portal_exams(self):
        html = ("<table><tr><td>Course Code</td><td>Course Title</td><td>Date</td><td>Session</td></tr>"
                "<tr><td>21ECC301T</td><td>Signals</td><td>08-12-2026</td><td>FN 09:30 - 12:30</td></tr>"
                "<tr><td>21ECC302L</td><td>Signals Lab</td><td>10/Dec/2026</td><td>AN</td></tr></table>")
        out = srm.sp_build([{"label": "Exam Time Table", "name": "x.jsp", "html": html}])
        self.assertEqual([(e["date"], e["code"], e["title"]) for e in out["exams"]],
                         [("2026-12-08", "21ECC301T", "Signals"), ("2026-12-10", "21ECC302L", "Signals Lab")])
        self.assertEqual(out["exams"][0]["time"], "09:30 - 12:30")
        self.assertEqual(out["exams"][1]["time"], "AN")
        self.assertEqual(out["reports"][0]["tables"][0]["headers"][0], "Course Code")

    def test_student_portal_edges(self):
        # a results page (not exam-ish) only yields rows that carry a course code; repeats and bad dates are dropped
        res = ("<table><tr><td>Code</td><td>Title</td><td>Published</td></tr>"
               "<tr><td>21ECC303J</td><td>Microprocessors</td><td>05-01-2027</td></tr>"
               "<tr><td>21ECC303J</td><td>Microprocessors</td><td>05-01-2027</td></tr>"
               "<tr><td>Note</td><td>Revaluation window</td><td>02-01-2027</td></tr>"
               "<tr><td>21ECC304T</td><td>Antennas</td><td>31-02-2027</td></tr></table>")
        sched = ("<table><tr><td>Date</td><td>Paper</td></tr>"
                 "<tr><td>20 Dec 2026</td><td>Viva voce</td></tr></table>")
        one_row = "<table><tr><td>only header</td></tr></table>"
        out = srm.sp_build([{"label": "Results", "name": "r.jsp", "html": res},
                            {"label": "Exam Schedule", "name": "s.jsp", "html": sched},
                            {"label": "Fee", "name": "f.jsp", "html": one_row}])
        self.assertEqual([(e["date"], e["code"]) for e in out["exams"]],
                         [("2026-12-20", ""), ("2027-01-05", "21ECC303J")])
        self.assertEqual([r["label"] for r in out["reports"]], ["Results", "Exam Schedule"])
        self.assertEqual(srm.sp_build([]), {"reports": [], "exams": []})

    def test_term_for_year(self):
        def day(o, ev=""): return {"weekday": "", "day_order": o, "event": ev, "holiday": o is None}
        days = {"2026-11-20": day(1, "Last Working Day - B. Tech - II,III,IV / M. Tech (Int) - II,III,IV,V / M. Tech - I,II"),
                "2026-12-07": day(2, "Last Working Day - B.Tech - I / M.Tech (Int) - I / B. Arch & B. Des - I (Year)")}
        self.assertEqual(srm.term(dict(days), 3)["classes_until"], "2026-11-20")   # 3rd year
        self.assertEqual(srm.term({k: dict(v) for k, v in days.items()}, 1)["classes_until"], "2026-12-07")   # 1st year


if __name__ == "__main__":
    unittest.main()
