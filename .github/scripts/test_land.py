#!/usr/bin/env python3
"""Planted test of tools/land.sh and of the Makefile's pre-land wiring: a
claim of a green pre-land that no completed run backs must not land. Each
case plants one way to hold a false claim and requires master to stay put;
the real `pre-land` recipe runs in a throwaway repository with its gates
replaced by true or false."""

import os
import shutil
import subprocess
import tempfile
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))


class Land(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.main = os.path.join(self.tmp.name, "main")
        os.makedirs(os.path.join(self.main, "tools"))
        shutil.copy(os.path.join(ROOT, "tools", "land.sh"), os.path.join(self.main, "tools"))
        shutil.copy(os.path.join(ROOT, "Makefile"), self.main)
        self.write(self.main, ".gitignore", ".tmp/\n.worktrees/\n")
        self.env = {k: v for k, v in os.environ.items()
                    if not (k.endswith("_PROGRAMS") or k in ("M1A_BENCH", "IMGCHECK_ARGS")
                            or k.startswith(("GIT_", "MAKE", "MFLAGS", "GATE_", "COVERAGE_", "THREAD_MODE_",
                                             "JAVA_FAST_", "JAVA_SLOW_", "JAVA_COV_")))}
        self.env.update(GIT_AUTHOR_NAME="t", GIT_AUTHOR_EMAIL="t@example.invalid",
                        GIT_COMMITTER_NAME="t", GIT_COMMITTER_EMAIL="t@example.invalid")
        self.git(self.main, "init", "-q", "-b", "master")
        self.commit(self.main, "base")
        self.lane = os.path.join(self.main, ".worktrees", "lane")
        self.git(self.main, "worktree", "add", "-q", self.lane, "-b", "wt/x/lane")
        self.commit(self.lane, "work")

    def write(self, d, name, text):
        with open(os.path.join(d, name), "w") as f:
            f.write(text)

    def run_in(self, d, *argv, env=None):
        return subprocess.run(argv, cwd=d, env=dict(self.env, **(env or {})),
                              capture_output=True, text=True, timeout=60)

    def git(self, d, *args):
        p = self.run_in(d, "git", *args)
        self.assertEqual(p.returncode, 0, p.stderr)
        return p.stdout.strip()

    def commit(self, d, name):
        self.write(d, name, name + "\n")
        self.git(d, "add", "-A")
        self.git(d, "commit", "-q", "-m", name)

    def pre_land(self, *args, gates="true", make="true", env=None):
        return self.run_in(self.lane, "make", "pre-land", "GATES=" + gates, "MAKE=" + make, *args, env=env)

    def land(self, d=None):
        return self.run_in(d or self.main, "tools/land.sh", "wt/x/lane")

    def stamped(self):
        return os.path.exists(os.path.join(self.lane, ".tmp", "preland-ok"))

    def refused(self, why):
        before = self.git(self.main, "rev-parse", "master")
        p = self.land()
        self.assertEqual(p.returncode, 1, p.stdout + p.stderr)
        self.assertIn(why, p.stderr)
        self.assertEqual(self.git(self.main, "rev-parse", "master"), before)

    def test_a_green_run_lands(self):
        p = self.pre_land()
        self.assertEqual(p.returncode, 0, p.stdout + p.stderr)
        p = self.land()
        self.assertEqual(p.returncode, 0, p.stdout + p.stderr)
        self.assertEqual(self.git(self.main, "rev-parse", "master"), self.git(self.lane, "rev-parse", "HEAD"))

    def test_no_run_no_landing(self):
        self.refused("no pre-land stamp")

    def test_a_commit_after_the_run(self):
        self.assertEqual(self.pre_land().returncode, 0)
        self.commit(self.lane, "later")
        self.refused("the pre-land stamp is of")

    def test_a_failed_gate_or_coverage_leaves_no_stamp(self):
        for kw in ({"gates": "false"}, {"make": "false"}):
            self.assertEqual(self.pre_land().returncode, 0)  # an older green stamp
            self.assertNotEqual(self.pre_land(**kw).returncode, 0)
            self.assertFalse(self.stamped(), kw)
        self.refused("no pre-land stamp")

    def test_ignored_failures_leave_no_stamp(self):
        for flag in ("-i", "-ik"):
            self.pre_land(flag, gates="false")
            self.assertFalse(self.stamped(), flag)

    def test_a_narrowed_run_leaves_no_stamp(self):
        for kw in ({"args": ("SNAPSHOT_PROGRAMS=x",)}, {"args": ("M1A_BENCH=x",)}, {"env": {"M1D_PROGRAMS": "x"}},
                   {"args": ("IMGCHECK_ARGS=--no-mutants",)}, {"args": ("JAVA_FAST_TRUFFLE=x",)},
                   {"args": ("THREAD_MODE_M1R=x",)},
                   {"env": {"GATE_SHARD": "1/4"}}, {"env": {"GATE_BASE": "HEAD"}},
                   {"env": {"COVERAGE_CHECK": "off"}}, {"env": {"COVERAGE_GATES": "test-m1a"}}):
            self.assertEqual(self.pre_land().returncode, 0)  # an older green stamp
            p = self.pre_land(*kw.get("args", ()), env=kw.get("env"))
            self.assertNotEqual(p.returncode, 0, kw)
            self.assertIn("narrowed", p.stderr)
            self.assertFalse(self.stamped(), kw)

    def test_a_dirty_tree_leaves_no_stamp(self):
        self.write(self.lane, "scratch", "x\n")
        self.assertNotEqual(self.pre_land().returncode, 0)
        os.remove(os.path.join(self.lane, "scratch"))
        # dirtied by the run itself (a gate that leaves a file behind)
        self.assertNotEqual(self.pre_land(gates="touch left-behind; true").returncode, 0)
        self.assertFalse(self.stamped())

    def test_head_moving_during_the_run(self):
        p = self.pre_land(gates="git commit -q --allow-empty -m mid; true")
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("HEAD moved", p.stderr)
        self.assertFalse(self.stamped())

    def test_the_stamp_step_alone_vouches_for_nothing(self):
        p = self.run_in(self.lane, "tools/land.sh", "--stamp")
        self.assertEqual(p.returncode, 1, p.stderr)
        self.assertFalse(self.stamped())

    def test_where_it_lands_from(self):
        self.assertEqual(self.pre_land().returncode, 0)
        p = self.land(self.lane)
        self.assertEqual(p.returncode, 1)
        self.assertIn("integration checkout", p.stderr)
        self.write(self.main, "scratch", "x\n")
        self.refused("not clean")
        os.remove(os.path.join(self.main, "scratch"))
        self.git(self.main, "checkout", "-q", "-b", "other")
        self.refused("not on master")
        self.git(self.main, "checkout", "-q", "master")
        self.commit(self.main, "diverged")
        self.refused("cannot fast-forward")

    def test_a_branch_nobody_has_checked_out(self):
        self.assertEqual(self.pre_land().returncode, 0)
        self.git(self.lane, "checkout", "-q", "--detach")
        self.refused("no worktree has")
        p = self.run_in(self.main, "tools/land.sh", "no/such/branch")
        self.assertEqual(p.returncode, 1, p.stderr)
        self.assertIn("no branch", p.stderr)


if __name__ == "__main__":
    unittest.main()
