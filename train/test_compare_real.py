import json
import tempfile
import unittest
from pathlib import Path

from compare_real import compare, load


def run(name, rows, passed):
    return {"summary": {"passed": passed, "cases": len(rows), "false_tasks": 0, "owner_named_titles": 0},
            "rows": [dict(r, output="SECRET TEXT") for r in rows]}


class CompareRealTest(unittest.TestCase):
    def test_diff_without_text(self):
        a = [{"id": "t1", "cat": "request", "ok": True, "found": 1, "expected": 1, "extra": 0},
             {"id": "t2", "cat": "money", "ok": False, "found": 0, "expected": 1, "extra": 0}]
        b = [{"id": "t1", "cat": "request", "ok": False, "found": 0, "expected": 1, "extra": 0},
             {"id": "t2", "cat": "money", "ok": True, "found": 1, "expected": 1, "extra": 0}]
        with tempfile.TemporaryDirectory() as d:
            pa, pb = Path(d, "base.json"), Path(d, "cand.json")
            pa.write_text(json.dumps(run("base", a, 1)), encoding="utf-8")
            pb.write_text(json.dumps(run("cand", b, 1)), encoding="utf-8")
            text = "\n".join(compare([load(str(pa)), load(str(pb))]))
        self.assertNotIn("SECRET", text)
        self.assertIn("newly failed 1 ['t1']", text)
        self.assertIn("newly passed 1 ['t2']", text)
        self.assertIn("0/1/0", text)


if __name__ == "__main__":
    unittest.main()
