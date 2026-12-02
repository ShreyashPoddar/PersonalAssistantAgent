"""Small SRM helpers: times, numbers, dates, year-of-study lines, planner page names and portal tables (made-up data)."""
import datetime as dt
import unittest

import srm


class Helpers(unittest.TestCase):
    def test_hhmm_afternoon_written_as_morning(self):
        self.assertEqual(srm._hhmm("08:00"), "08:00")
        self.assertEqual(srm._hhmm("11.40"), "11:40")
        self.assertEqual(srm._hhmm("01:25"), "13:25")   # page writes 01:25 for 1:25 pm
        self.assertEqual(srm._hhmm("4:5"), "16:05")

    def test_num(self):
        self.assertEqual(srm._num("85.5 %"), 85.5)
        self.assertEqual(srm._num("-3"), -3.0)
        self.assertIsNone(srm._num(""))
        self.assertIsNone(srm._num(None))
        self.assertIsNone(srm._num("abc"))

    def test_day_before_crosses_month_and_year(self):
        self.assertEqual(srm._day_before("2026-03-01"), "2026-02-28")
        self.assertEqual(srm._day_before("2027-01-01"), "2026-12-31")

    def test_iso(self):
        self.assertEqual(srm._iso("5", "Dec", "26"), "2026-12-05")
        self.assertEqual(srm._iso("05", "12", "2026"), "2026-12-05")
        self.assertIsNone(srm._iso("31", "Feb", "26"))
        self.assertIsNone(srm._iso("1", "Foo", "26"))

    def test_gap(self):
        self.assertEqual(srm._gap("08:00", "09:40"), 100)
        self.assertEqual(srm._gap("bad", "09:40"), 999)

    def test_for_year(self):
        ev = "Last Working Day - B. Tech - II,III,IV / M. Tech - I,II"
        self.assertTrue(srm._for_year(ev, 3))
        self.assertFalse(srm._for_year(ev, 1))      # B.Tech list wins over the M.Tech one
        self.assertIsNone(srm._for_year("Diwali holiday", 3))
        self.assertIsNone(srm._for_year(ev, None))
        self.assertTrue(srm._for_year("Classes begin - I", 1))

    def test_planner_page(self):
        self.assertEqual(srm.planner_page(dt.date(2026, 7, 1)), "Academic_Planner_2026_27_ODD")
        self.assertEqual(srm.planner_page(dt.date(2026, 12, 3)), "Academic_Planner_2026_27_ODD")
        self.assertEqual(srm.planner_page(dt.date(2027, 2, 1)), "Academic_Planner_2026_27_EVEN")
        self.assertEqual(srm.planner_page(dt.date(2100, 1, 5)), "Academic_Planner_2099_00_EVEN")

    def test_sp_tables(self):
        html = ("<table><tr><th>Code</th><th>Date</th></tr><tr><td>21ABC101T</td><td>05-Dec-2026</td></tr>"
                "<tr><td> </td><td></td></tr></table>"
                "<table><tr><td>only a header</td></tr></table>")
        t = srm.sp_tables(html)
        self.assertEqual(len(t), 1)                  # header-only table skipped, blank row dropped
        self.assertEqual(t[0]["headers"], ["Code", "Date"])
        self.assertEqual(t[0]["rows"], [["21ABC101T", "05-Dec-2026"]])
        self.assertEqual(srm.sp_tables(None), [])

    def test_cells_and_rows(self):
        self.assertEqual(srm._cells("<th>A</th><td class='x'>B</td>"), ["A", "B"])
        rows = srm._rows("<table><tr><td>1</td><tr><td>2</td></table>")   # unclosed <tr> still split
        self.assertEqual([srm._cells(r) for r in rows], [["1"], ["2"]])


if __name__ == "__main__":
    unittest.main()
