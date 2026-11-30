"""python -m unittest tools/test_gpu.py — offline checks of the queue editing helpers (no GitHub calls)."""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import gpu  # noqa: E402

QUEUE = """jobs:
  - {id: data-v11, step: gen_data, ref: abc, gpus: 2, args: "--n 25000"}
  - {id: lora-12b-v11b, step: train, ref: abc, out: train-12b-v11, after: data-v11}
control: {status: 1, logs: [], stop: []}
"""


class WinPath(unittest.TestCase):
    def test_git_bash_drive_path_maps_to_windows(self):
        self.assertEqual(gpu.win_path("/c/Users/x/models").lower(), "c:\\users\\x\\models")

    def test_windows_path_unchanged(self):
        self.assertEqual(gpu.win_path("C:\\Users\\x\\models").lower(), "c:\\users\\x\\models")


class ResolveAfter(unittest.TestCase):
    def test_job_id_maps_to_its_artifact(self):
        self.assertEqual(gpu.resolve_after(QUEUE, "lora-12b-v11b"), "train-12b-v11")

    def test_artifact_names_unchanged(self):
        self.assertEqual(gpu.resolve_after(QUEUE, "train-12b-v11"), "train-12b-v11")
        self.assertEqual(gpu.resolve_after(QUEUE, "data-v11"), "data-v11")   # no out: the id is the artifact

    def test_unknown_and_empty(self):
        self.assertEqual(gpu.resolve_after(QUEUE, "data-v3"), "data-v3")      # old artifact, not in the queue
        self.assertIsNone(gpu.resolve_after(QUEUE, None))


class Editing(unittest.TestCase):
    def test_add_before_control(self):
        line = gpu.job_line("data-v12b", "gen_data", "abc", out="data-v12", gpus=2, args="--n 10")
        text = gpu.add_jobs(QUEUE, [line])
        lines = text.splitlines()
        self.assertEqual(lines[-2], line)
        self.assertTrue(lines[-1].startswith("control:"))

    def test_control_stop(self):
        self.assertIn("stop: [data-v12]", gpu.control(QUEUE, "stop", "data-v12"))


if __name__ == "__main__":
    unittest.main()
