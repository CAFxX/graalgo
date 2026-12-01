#!/usr/bin/env python3
"""check_workflow_triggers.py [DIR] — every `push`/`pull_request` trigger of
a workflow is restricted to `branches: [master]`.

Lanes never push branches (AGENTS.md §4: master advances by fast-forward),
so CI on other branches is pure cost. On 2026-12-01 ~700 branches created
on the remote by an unknown pusher queued 554 runs ahead of master's CI.
Exit 1 naming each unrestricted trigger.
"""
import glob
import os
import re
import sys

TRIGGER = re.compile(r'^  (push|pull_request):[ \t]*\n((?:    .*\n|[ \t]*\n)*)', re.M)
MASTER_ONLY = re.compile(r'^    branches:\s*\[\s*master\s*\]\s*$', re.M)


def violations(root):
    bad = []
    for f in sorted(glob.glob(os.path.join(root, '*.yml')) + glob.glob(os.path.join(root, '*.yaml'))):
        text = open(f).read()
        on = re.search(r'^on:\s*\n((?:[ \t].*\n|[ \t]*\n)*)', text, re.M)
        if not on:
            continue
        for m in TRIGGER.finditer(on.group(1)):
            if not MASTER_ONLY.search(m.group(2)):
                bad.append(f'{f}: `{m.group(1)}` runs on any branch (add `branches: [master]`)')
    return bad


def main(argv):
    root = argv[1] if len(argv) > 1 else '.github/workflows'
    bad = violations(root)
    for b in bad:
        print(b)
    if bad:
        print(f'WORKFLOW-TRIGGER GATE FAILED: {len(bad)} unrestricted trigger(s)')
        return 1
    print('workflow triggers: every push/pull_request trigger is master-only')
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv))
