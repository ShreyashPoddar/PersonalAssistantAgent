"""python scripts/dgx/test_parse_queue.py — queue.yaml validation and control actions (status/logs/stop/hold)."""
import json
import os
import subprocess
import sys
import tempfile
import unittest

import yaml

from parse_queue import job_line

HERE = os.path.dirname(os.path.abspath(__file__))
SHA = "7dcf927"


def job(**kw):
    j = {"id": "lora-12b-v9", "step": "train", "ref": SHA, "after": "data-v9"}
    j.update(kw)
    return j


class JobLine(unittest.TestCase):
    def test_valid_train_fields(self):
        line, err = job_line(job(gpus=2, resume=True, args="--lora --epochs 2"))
        self.assertIsNone(err)
        self.assertEqual(line.split("\x1f"),
                         ["lora-12b-v9", "train", SHA, "lora-12b-v9", "data-v9", "2", "1", "--lora --epochs 2"])

    def test_out_defaults_to_id_and_empty_fields_survive(self):
        line, _ = job_line({"id": "data-v9", "step": "gen_data", "ref": SHA})
        self.assertEqual(line.split("\x1f"), ["data-v9", "gen_data", SHA, "data-v9", "", "", "", ""])

    def test_rejects(self):
        bad = [
            ("not a mapping", "x"),
            ("bad id", job(id="../x")),
            ("step must be", job(step="rm")),
            ("ref must be", job(ref="main")),
            ("bad out/after", job(out="a/b")),
            ("gpus must be", job(gpus=3)),
            ("not allowed", job(args="--x ;rm")),
            ("not allowed", job(args="--x ../up")),
            ("not allowed", job(args="--x /etc")),
            ("not allowed", job(args="--out=elsewhere")),
            ("not allowed", job(args="--data other")),
            ("args:", job(args="--x 'open")),
            ("train needs after", job(after="")),
        ]
        for want, j in bad:
            line, err = job_line(j)
            self.assertIsNone(line, j)
            self.assertIn(want, err, j)

    def test_mslesseg_and_reserve_steps_allowed(self):
        for step in ("mslesseg", "reserve"):
            self.assertIsNone(job_line({"id": "x1", "step": step, "ref": SHA})[1])


class Main(unittest.TestCase):
    def run_parse(self, d, seen=None):
        with tempfile.TemporaryDirectory() as t:
            q, s, out = (os.path.join(t, n) for n in ("q.yaml", "seen.json", "jobs"))
            with open(q, "w", encoding="utf-8") as f:
                yaml.safe_dump(d, f)
            if seen is not None:
                with open(s, "w") as f:
                    json.dump(seen, f)
            r = subprocess.run([sys.executable, os.path.join(HERE, "parse_queue.py"), q, s, out],
                               capture_output=True, text=True, check=True)
            with open(out, encoding="utf-8") as f:
                jobs = f.read().splitlines()
            with open(s) as f:
                new_seen = json.load(f)
        return [a for a in r.stdout.splitlines() if a], jobs, new_seen

    def test_first_run_adopts_control_without_acting(self):
        acts, _, seen = self.run_parse({"control": {"status": "s1", "stop": ["a"]}})
        self.assertEqual(acts, [])
        self.assertEqual(seen, {"status": "s1", "logs": [], "stop": ["a"], "purge": []})

    def test_new_control_values_become_actions_once(self):
        old = {"status": "s1", "logs": ["j1"], "stop": []}
        d = {"control": {"status": "s2", "logs": ["j1", "j2"], "stop": "j3", "purge": ["m1"]}}
        acts, _, seen = self.run_parse(d, old)
        self.assertEqual(acts, ["STATUS", "LOGS\tj2", "STOP\tj3", "PURGE\tm1"])
        self.assertEqual(self.run_parse(d, seen)[0], [])

    def test_hold_is_a_state_every_cycle(self):
        d = {"control": {"status": "s1", "hold": True}}
        seen = {"status": "s1", "logs": [], "stop": []}
        self.assertEqual(self.run_parse(d, seen)[0], ["HOLD\t1"])
        self.assertEqual(self.run_parse(d, seen)[0], ["HOLD\t1"])
        self.assertEqual(self.run_parse({"control": {"status": "s1", "hold": False}}, seen)[0], [])

    def test_bad_jobs_reported_good_jobs_written(self):
        d = {"jobs": [job(), job(id="bad id")]}
        acts, jobs, _ = self.run_parse(d, {})
        self.assertEqual(len(jobs), 1)
        self.assertEqual(len(acts), 1)
        self.assertTrue(acts[0].startswith("BAD\tbad id"))


if __name__ == "__main__":
    unittest.main()
