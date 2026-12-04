#!/usr/bin/env python3
"""test/lib/pathfilter.py WORKFLOW -- COMMAND... — run COMMAND if the change
under test touches a path WORKFLOW is filtered on, else say so and exit 0.

`make pre-land` runs the path-filtered CI workflows' gates this way
(Makefile test-conformance-affected): a lane sees what the push to master
would run. The path list is the workflow's own `on.push.paths` (it must equal
`on.pull_request.paths`): there is no second copy to drift.

The change is every path that differs between the base of the forward-only
gates ($GATE_BASE, else the merge-base with origin/master, else master:
check_ratchets.base_commit) and the working tree, untracked files included;
a rename counts under both names. With no base COMMAND runs: unknown is
never a skip. Patterns are literals, `*` (within one path component) and
`**` (any depth); any other glob syntax is refused rather than guessed.
Exit: COMMAND's status; 0 when skipped; 2 on a usage or workflow error.
"""
import os
import re
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))
sys.path.insert(0, os.path.join(ROOT, ".github", "scripts"))
from check_ratchets import base_commit  # noqa: E402

EVENTS = ("push", "pull_request")


class FilterError(Exception):
    pass


def workflow_paths(text):
    """The `paths:` list of the workflow's push and pull_request triggers."""
    found = {}
    event, in_on, in_paths = None, False, False
    for line in text.splitlines():
        line = re.sub(r"(^|\s)#.*$", "", line).rstrip()
        if not line:
            continue
        indent = len(line) - len(line.lstrip(" "))
        body = line.strip()
        if indent == 0:
            in_on, event, in_paths = body == "on:", None, False
        elif in_on and indent == 2:
            event, in_paths = body.rstrip(":"), False
        elif event in EVENTS and indent == 4 and not body.startswith("-"):
            in_paths = body == "paths:"
            if body.startswith("paths-ignore") or (body.startswith("paths:") and not in_paths):
                raise FilterError("%s: only a block `paths:` list is understood, not %r" % (event, body))
        elif event in EVENTS and in_paths and body.startswith("- "):
            found.setdefault(event, []).append(body[2:].strip().strip("'\""))
    missing = [e for e in EVENTS if e not in found]
    if missing:
        raise FilterError("no `paths:` list under on.%s" % ", on.".join(missing))
    if found["push"] != found["pull_request"]:
        raise FilterError("on.push.paths and on.pull_request.paths differ")
    return found["push"]


def compile_pattern(pattern):
    if re.search(r"[?+\[\]{}!\\]", pattern):
        raise FilterError("unsupported glob syntax in %r" % pattern)
    parts = re.split(r"(\*\*|\*)", pattern)
    return re.compile("".join({"**": ".*", "*": "[^/]*"}.get(p, re.escape(p)) for p in parts) + r"\Z", re.S)


def matching(paths, patterns):
    compiled = [compile_pattern(p) for p in patterns]
    return [f for f in paths if any(c.match(f) for c in compiled)]


def changed_paths(root):
    """(base, changed paths), or (None, None) when there is no base."""
    base = base_commit(root)
    if base is None:
        return None, None
    out = set()
    for args in (["diff", "--name-only", "--no-renames", "-z", base, "--"],
                 ["ls-files", "--others", "--exclude-standard", "-z"]):
        r = subprocess.run(["git", "-C", root] + args, capture_output=True, text=True)
        if r.returncode != 0:
            return None, None
        out.update(p for p in r.stdout.split("\0") if p)
    return base, sorted(out)


def main(argv, root=ROOT):
    if len(argv) < 4 or argv[2] != "--":
        print("usage: pathfilter.py WORKFLOW -- COMMAND...", file=sys.stderr)
        return 2
    workflow, command = argv[1], argv[3:]
    try:
        with open(os.path.join(root, workflow)) as f:
            patterns = workflow_paths(f.read())
        base, changed = changed_paths(root)
        hits = None if changed is None else matching(changed, patterns)
    except (OSError, FilterError) as e:
        print("pathfilter: %s: %s" % (workflow, e), file=sys.stderr)
        return 2
    if hits is None:
        print("pathfilter: no base to compare with: running %s" % " ".join(command), flush=True)
    elif hits:
        print("pathfilter: %d changed path(s) since %s match %s (first: %s): running %s"
              % (len(hits), base[:12], workflow, hits[0], " ".join(command)), flush=True)
    else:
        print("pathfilter: skipped: none of %d changed path(s) since %s match %s"
              % (len(changed), base[:12], workflow))
        return 0
    return subprocess.run(command, cwd=root).returncode


if __name__ == "__main__":
    sys.exit(main(sys.argv))
