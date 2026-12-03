"""task_same (duplicate-task check on the laptop model) with the model faked: prompt lines, index range checks, the
30-task cap, base model only. No network, made-up titles only."""
import io
import json
import unittest
from unittest import mock

import task_same


class FakeResp(io.BytesIO):
    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


def fake_llm(content):
    seen = {"calls": 0}

    def urlopen(req, timeout=None):
        seen["calls"] += 1
        seen["url"] = req.full_url
        seen["body"] = json.loads(req.data)
        return FakeResp(json.dumps({"choices": [{"message": {"content": content}}]}).encode())
    return seen, urlopen


TASKS = [{"title": "Pay Asha 500", "due": "2026-01-02"}, {"title": "Submit lab record"}]


class TaskSameTest(unittest.TestCase):
    def run_same(self, content, existing=TASKS, title='Send "500" to Asha', due=""):
        seen, op = fake_llm(content)
        with mock.patch("urllib.request.urlopen", op):
            out = task_same.same("http://llm/", title, due, existing)
        return seen, out

    def test_match_returns_index(self):
        seen, out = self.run_same('{"same": 0}')
        self.assertEqual(out, 0)
        self.assertEqual(seen["url"], "http://llm/v1/chat/completions")

    def test_no_match(self):
        self.assertEqual(self.run_same('{"same": -1}')[1], -1)

    def test_out_of_range_index_is_no_match(self):
        self.assertEqual(self.run_same('{"same": 2}')[1], -1)
        self.assertEqual(self.run_same('{"same": -5}')[1], -1)

    def test_missing_key_is_no_match(self):
        self.assertEqual(self.run_same("{}")[1], -1)

    def test_empty_list_skips_model(self):
        seen, out = self.run_same('{"same": 0}', existing=[])
        self.assertEqual(out, -1)
        self.assertEqual(seen["calls"], 0)

    def test_prompt_lines_and_base_model(self):
        seen, _ = self.run_same('{"same": -1}')
        body = seen["body"]
        sys_text = body["messages"][0]["content"]
        self.assertIn("0: Pay Asha 500, 2026-01-02", sys_text)
        self.assertIn("1: Submit lab record, no deadline", sys_text)
        self.assertIn("New task: \"Send '500' to Asha\" (due: no deadline)", sys_text)
        self.assertEqual(body["lora"], [{"id": 0, "scale": 0.0}])
        self.assertEqual(body["temperature"], 0)
        self.assertEqual(body["response_format"]["type"], "json_schema")

    def test_only_first_30_tasks_offered(self):
        many = [{"title": f"Task {i}"} for i in range(40)]
        seen, out = self.run_same('{"same": 29}', existing=many)
        self.assertEqual(out, 29)
        self.assertNotIn("30: Task 30", seen["body"]["messages"][0]["content"])
        self.assertEqual(self.run_same('{"same": 35}', existing=many)[1], -1)


if __name__ == "__main__":
    unittest.main()
