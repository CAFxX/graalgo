#!/usr/bin/env python3
"""Planted-violation test of check_workflow_triggers.py, plus the real tree."""
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import check_workflow_triggers as c  # noqa: E402

GOOD = "on:\n  push:\n    branches: [master]\n    paths:\n      - 'x/**'\n  pull_request:\n    branches: [master]\n  schedule:\n    - cron: '0 1 * * *'\njobs: {}\n"
BAD_PUSH = "on:\n  push:\n  pull_request:\n    branches: [master]\njobs: {}\n"
BAD_PATHS = "on:\n  push:\n    paths:\n      - 'x/**'\njobs: {}\n"
BAD_PR = "on:\n  pull_request:\n    branches: [main, master]\njobs: {}\n"
SCHEDULE_ONLY = "on:\n  schedule:\n    - cron: '0 1 * * *'\n  workflow_dispatch:\njobs: {}\n"


class T(unittest.TestCase):
    def run_on(self, text):
        with tempfile.TemporaryDirectory() as d:
            open(os.path.join(d, 'w.yml'), 'w').write(text)
            return c.violations(d)

    def test_good_and_schedule_only_pass(self):
        self.assertEqual(self.run_on(GOOD), [])
        self.assertEqual(self.run_on(SCHEDULE_ONLY), [])

    def test_planted_violations_fail(self):
        for text, trig in ((BAD_PUSH, 'push'), (BAD_PATHS, 'push'), (BAD_PR, 'pull_request')):
            bad = self.run_on(text)
            self.assertEqual(len(bad), 1, text)
            self.assertIn(trig, bad[0])

    def test_real_workflows_comply(self):
        root = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'workflows')
        self.assertEqual(c.violations(root), [])


if __name__ == '__main__':
    unittest.main()
