"""python scripts/dgx/test_purge.py — poll.sh purge_job (control.purge) deletes only a finished mslesseg job's files.

The real functions are cut out of poll.sh and run against a throwaway PAA_HOME, so the guards that keep PAA's own
artifacts safe are tested as they ship.
"""
import os
import re
import shutil
import subprocess
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))


def find_bash():
    if os.name == "nt":  # never WSL's bash.exe from System32: it can't see these Windows temp paths the same way
        for p in (r"C:\Program Files\Git\bin\bash.exe", r"C:\Program Files\Git\usr\bin\bash.exe"):
            if os.path.exists(p):
                return p
        return None
    return shutil.which("bash")


def func(src, name):
    m = re.search(r"^%s\(\) \{.*?^\}$" % re.escape(name), src, re.S | re.M)
    assert m, name
    return m.group(0)


BASH = find_bash()
with open(os.path.join(HERE, "poll.sh"), encoding="utf-8") as f:
    POLL = f.read()
FUNCS = "\n".join(func(POLL, n) for n in ("job_step", "purge_job"))


@unittest.skipUnless(BASH, "bash not found")
class Purge(unittest.TestCase):
    def setUp(self):
        self.root = tempfile.mkdtemp()
        os.makedirs(os.path.join(self.root, "artifacts"))
        os.makedirs(os.path.join(self.root, "jobs"))
        self.addCleanup(shutil.rmtree, self.root, True)

    def p(self, *parts):
        return os.path.join(self.root, *parts)

    def job(self, id, step, out, finished=True):
        os.makedirs(self.p("jobs", id))
        with open(self.p("jobs", id, "job.line"), "w", newline="\n") as f:
            f.write("\x1f".join([step, "abc1234", out, "", "2", "1", ""]) + "\n")
        with open(self.p("jobs", id, "run.log"), "w", newline="\n") as f:
            f.write("started\n" + ("exit=0\n" if finished else ""))
        os.makedirs(self.p("artifacts", out), exist_ok=True)
        open(self.p("artifacts", out, "x.bin"), "w").close()

    def purge(self, id):
        root = self.root.replace("\\", "/")
        script = ("set -uo pipefail\nshopt -s nullglob\nROOT='%s'\nART=\"$ROOT/artifacts\"\n"
                  "post() { echo \"$1\"; }\n%s\npurge_job '%s'\n" % (root, FUNCS, id))
        r = subprocess.run([BASH, "-c", script], capture_output=True, text=True, timeout=60)
        self.assertEqual(r.returncode, 0, r.stderr)
        return r.stdout

    def test_finished_mslesseg_job_removed_with_venv(self):
        self.job("mslesseg-1", "mslesseg", "mslesseg")
        self.job("lora-12b-v22", "train", "train-12b-v22")
        os.makedirs(self.p("venv-mslesseg"))
        out = self.purge("mslesseg-1")
        self.assertIn("purged", out)
        self.assertIn("venv-mslesseg", out)
        for gone in (("artifacts", "mslesseg"), ("jobs", "mslesseg-1"), ("venv-mslesseg",)):
            self.assertFalse(os.path.exists(self.p(*gone)), gone)
        self.assertTrue(os.path.exists(self.p("artifacts", "train-12b-v22", "x.bin")))  # PAA's own work stays
        self.assertTrue(os.path.exists(self.p("jobs", "lora-12b-v22")))

    def test_venv_kept_while_another_mslesseg_job_exists(self):
        self.job("mslesseg-1", "mslesseg", "mslesseg")
        self.job("mslesseg-2", "mslesseg", "mslesseg-b", finished=False)
        os.makedirs(self.p("venv-mslesseg"))
        out = self.purge("mslesseg-1")
        self.assertIn("purged", out)
        self.assertNotIn("venv-mslesseg", out)
        self.assertTrue(os.path.exists(self.p("venv-mslesseg")))
        self.assertTrue(os.path.exists(self.p("artifacts", "mslesseg-b", "x.bin")))

    def test_paa_job_never_purged(self):
        self.job("lora-12b-v22", "train", "train-12b-v22")
        out = self.purge("lora-12b-v22")
        self.assertIn("nothing deleted", out)
        self.assertTrue(os.path.exists(self.p("artifacts", "train-12b-v22", "x.bin")))
        self.assertTrue(os.path.exists(self.p("jobs", "lora-12b-v22")))

    def test_running_mslesseg_job_kept(self):
        self.job("mslesseg-2", "mslesseg", "mslesseg", finished=False)
        out = self.purge("mslesseg-2")
        self.assertIn("still running", out)
        self.assertTrue(os.path.exists(self.p("artifacts", "mslesseg", "x.bin")))

    def test_mslesseg_step_with_foreign_out_dir_kept(self):
        self.job("mslesseg-3", "mslesseg", "train-12b-v22")
        out = self.purge("mslesseg-3")
        self.assertIn("not a mslesseg dir", out)
        self.assertTrue(os.path.exists(self.p("artifacts", "train-12b-v22", "x.bin")))
        self.assertTrue(os.path.exists(self.p("jobs", "mslesseg-3")))

    def test_unknown_job_is_a_no_op(self):
        self.job("lora-12b-v22", "train", "train-12b-v22")
        out = self.purge("nope-1")
        self.assertIn("nothing deleted", out)
        self.assertTrue(os.path.exists(self.p("artifacts", "train-12b-v22", "x.bin")))


if __name__ == "__main__":
    unittest.main()
