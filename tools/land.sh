#!/usr/bin/env bash
# tools/land.sh — landing is gated on `make pre-land` itself, not on a
# report of it (AGENTS.md §4; planted test .github/scripts/test_land.py).
#
#   tools/land.sh <branch>  in the integration checkout, on a clean master:
#                           fast-forward master to <branch> only if the
#                           branch's worktree holds the pre-land stamp of
#                           exactly the branch's HEAD
#   tools/land.sh --begin   first line of `make pre-land`: drop the stamp,
#                           refuse a dirty tree or a variable that narrows a
#                           gate, remember HEAD
#   tools/land.sh --stamp   last line of `make pre-land`: write the stamp
#                           .tmp/preland-ok (the HEAD sha) if HEAD is the one
#                           --begin saw, the tree is clean and no failure was
#                           ignored
#
# Env (--begin): none of NARROWING may be set (make exports its command-line
# variables to the recipe).
# Env (--stamp): MAKE_WORD, the first word of "-$(MAKEFLAGS)".
# Exit: 0 done, 1 refused, 2 usage.
set -euo pipefail

die() { echo "land: $*" >&2; exit 1; }
[ $# -eq 1 ] || { echo "usage: tools/land.sh <branch> | --begin | --stamp" >&2; exit 2; }
top=$(git rev-parse --show-toplevel) || die "not in a git work tree"
cd "$top"
stamp=.tmp/preland-ok
start=.tmp/preland-start
# Variables that make a gate do less than the whole: program, benchmark, class,
# shard and coverage selections, imgcheck's mutant switch, and a forward-only
# base other than the default.
NARROWING='[A-Z0-9_]+_PROGRAMS|M1A_BENCH|IMGCHECK_ARGS|JAVA_(FAST|SLOW|COV)_[A-Z]+|THREAD_MODE_[A-Z0-9]+'
NARROWING+='|GATE_SHARD|GATE_BASE|COVERAGE_CHECK|COVERAGE_GATES'

require_clean() {
    local dirt
    dirt=$(git status --porcelain --untracked-files=all) || die "git status failed"
    [ -z "$dirt" ] || die "$1: modified or untracked files:
$dirt"
}

case "$1" in
--begin)
    rm -f "$stamp" "$start"
    narrowed=$(env | grep -E "^($NARROWING)=." | cut -d= -f1 | tr '\n' ' ') || true
    [ -z "$narrowed" ] || die "no stamp: the run would be narrowed by $narrowed"
    require_clean "pre-land needs the commit it vouches for, a clean tree"
    mkdir -p .tmp
    git rev-parse HEAD >"$start"
    ;;
--stamp)
    case "${MAKE_WORD:-}" in
    --*) ;;
    *i*) die "no stamp: make runs with -i (failures ignored)" ;;
    esac
    [ -f "$start" ] || die "no stamp: not at the end of a \`make pre-land\`"
    head=$(git rev-parse HEAD)
    [ "$(cat "$start")" = "$head" ] || die "no stamp: HEAD moved during the run"
    require_clean "no stamp"
    rm -f "$start"
    echo "$head" >"$stamp"
    echo "pre-land: ok, stamped $head"
    ;;
-*)
    echo "usage: tools/land.sh <branch> | --begin | --stamp" >&2
    exit 2
    ;;
*)
    branch=$1
    [ "$(git rev-parse --absolute-git-dir)" = "$(cd "$(git rev-parse --git-common-dir)" && pwd -P)" ] ||
        die "run it in the integration checkout, not in a lane worktree"
    [ "$(git symbolic-ref --quiet --short HEAD)" = master ] || die "the integration checkout is not on master"
    require_clean "the integration checkout is not clean"
    sha=$(git rev-parse --verify --quiet "refs/heads/$branch^{commit}") || die "no branch $branch"
    wt=$(git worktree list --porcelain |
        awk -v b="refs/heads/$branch" '/^worktree /{w = substr($0, 10)} $1 == "branch" && $2 == b {print w}')
    [ -n "$wt" ] || die "no worktree has $branch checked out"
    [ -f "$wt/$stamp" ] || die "no pre-land stamp in $wt: run \`make pre-land\` there"
    got=$(cat "$wt/$stamp")
    [ "$got" = "$sha" ] || die "the pre-land stamp is of $got, $branch is at $sha: run \`make pre-land\` again"
    git merge --ff-only "$sha" || die "master cannot fast-forward to $branch: rebase it and run \`make pre-land\` again"
    ;;
esac
