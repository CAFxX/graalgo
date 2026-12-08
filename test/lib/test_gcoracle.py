#!/usr/bin/env python3
"""Self-test of test/lib/gcoracle.sh (run by `make check`): a replayed gc
leg must be byte-identical to the live one, every input the leg depends on
must miss the cache, and the signals a gate was launched with ignored must
not reach it (test/lib/infra.sh). A fake `go` counts its builds."""
import os
import signal
import subprocess
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
IGNORABLE = tuple(s for s in range(1, 32) if s not in (signal.SIGKILL, signal.SIGSTOP))

FAKE_GO = """#!/bin/bash
# fake toolchain: `go version`, and `go build ... -o OUT .` writes a script
# that prints main.go's first line (exit status: its second line)
case "$1" in
version) echo "go version go1.99 fake"; exit 0 ;;
build) echo x >> "$GO_COUNT"; out=""; while [ $# -gt 0 ]; do [ "$1" = -o ] && out="$2"; shift; done
       grep -q REJECT main.go && { echo "main.go:1: rejected"; exit 1; }
       printf '#!/bin/bash\\necho "%s $MARK"\\necho "err${ERR:+ $ERR}" >&2\\nexit %s\\n' "$(head -1 main.go)" "$(sed -n 2p main.go)" > "$out"
       grep -q SIGIGN main.go && printf '#!/bin/sh\\nexec grep SigIgn /proc/self/status\\n' > "$out"
       chmod +x "$out" ;;
esac
"""

DRIVER = """
set -uo pipefail
args=("$@"); set --  # a gate may shift before it sources infra.sh
. "${INFRA:-$LIB/infra.sh}"
. "$LIB/gcoracle.sh"
run_leg() { local st=0; ( cd "$(dirname "$1")" && "$1" >"$2" 2>"$3" ) || st=$?; return "$st"; }
gc_live() { gc_leg_build_run "$w/mod" "$w" run_leg; }
w="$TMP/w"; rm -rf "$w"; mkdir -p "$w/mod"; printf '%s\\n%s\\n' "$LINE" "$STATUS" > "$w/mod/main.go"
gc_oracle "$w" "$w/mod" gc_live gate "$MATERIAL"
[ -z "${INFRA_SIGNALS_RESET+x}" ] || echo "the reset's marker leaked into the leg"
[ ${#args[@]} -eq 0 ] || printf 'arg=%s\\n' "${args[@]}"
echo "status=$(cat "$w/gc.status")"; cat "$w/gc.out" "$w/gc.err" 2>/dev/null; cat "$w/gc.build" 2>/dev/null
"""


class GcOracleTest(unittest.TestCase):
    def setUp(self):
        self.d = tempfile.mkdtemp()
        self.go = os.path.join(self.d, "go")
        with open(self.go, "w") as f:
            f.write(FAKE_GO)
        os.chmod(self.go, 0o755)
        self.count = os.path.join(self.d, "count")
        self.tmp = os.path.join(self.d, "scratch")
        os.mkdir(self.tmp)

    def tearDown(self):
        subprocess.call(["rm", "-rf", self.d])

    def leg(self, line="hello", status="0", material="m", mark="", cache=None, driver_extra="", err="",
            ignored=(), args=(), infra=""):
        env = dict(os.environ, GO=self.go, GO_COUNT=self.count, LIB=HERE, TMP=self.tmp,
                   LINE=line, STATUS=status, MATERIAL=material, MARK=mark, ERR=err, INFRA=infra,
                   GC_ORACLE_CACHE=cache or os.path.join(self.d, "cache"))
        driver = DRIVER.replace("gc_live() {", driver_extra + "\ngc_live() {") if driver_extra else DRIVER
        script = os.path.join(self.d, "gate.sh")  # a file: a gate is an executed script
        with open(script, "w") as f:
            f.write(driver)

        def ignore():  # exactly `ignored`, however this test was launched
            for s in IGNORABLE:
                signal.signal(s, signal.SIG_IGN if s in ignored else signal.SIG_DFL)
        out = subprocess.run(["bash", script, *args], env=env, capture_output=True, text=True, preexec_fn=ignore)
        self.assertEqual(out.returncode, 0, out.stderr)
        return out.stdout

    def builds(self):
        if not os.path.exists(self.count):
            return 0
        with open(self.count) as f:
            return len(f.read().split())

    def test_replay_is_identical(self):
        live = self.leg(status="3")
        self.assertEqual(live, "status=3\nhello \nerr\n")
        self.assertEqual(self.leg(status="3"), live)
        self.assertEqual(self.builds(), 1)

    def test_every_input_is_in_the_key(self):
        self.leg()
        self.leg(line="changed source")
        self.leg(material="other flags")
        self.assertEqual(self.builds(), 3)
        env_go = dict(os.environ)
        try:
            os.environ["GODEBUG"] = "x=1"
            self.leg()
        finally:
            os.environ.clear()
            os.environ.update(env_go)
        self.assertEqual(self.builds(), 4)

    def test_rejected_build_is_replayed(self):
        out = self.leg(line="REJECT")
        self.assertIn("status=build", out)
        self.assertIn("rejected", out)
        self.assertEqual(self.leg(line="REJECT"), out)
        self.assertEqual(self.builds(), 1)

    def test_not_stored(self):
        self.leg(status="124")  # timed out: host speed, never stored
        self.leg(status="124")
        self.assertEqual(self.builds(), 2)
        self.leg(mark=self.tmp)  # output mentions the scratch path
        self.leg(mark=self.tmp)
        self.assertEqual(self.builds(), 4)
        self.leg(cache="off")
        self.leg(cache="off")
        self.assertEqual(self.builds(), 6)
        for st in ("139", "137"):  # killed by a signal: the host, not gc
            self.leg(status=st)
            self.leg(status=st)
        self.assertEqual(self.builds(), 10)
        # a crash of the gc runtime itself (its stderr), whatever the status
        self.leg(status="2", err="fatal error: unexpected signal during runtime execution")
        self.leg(status="2", err="fatal error: unexpected signal during runtime execution")
        self.assertEqual(self.builds(), 12)
        # only the first two legs (status 0, and nothing else) stored nothing either:
        # 124, scratch mark, off, signals, crash
        self.assertEqual(self.entries(), [])

    def entries(self):
        c = os.path.join(self.d, "cache")
        return sorted(e for e in os.listdir(c) if not e.startswith(".")) if os.path.isdir(c) else []

    def test_corrupt_entry_is_a_miss(self):
        # BUG-0012 (the host loses bytes in copies): each way an entry can be
        # damaged is a miss that deletes it, never a replay
        live = self.leg(status="3")
        for damage in ("truncate", "flip", "no-manifest", "drop-file"):
            [e] = self.entries()
            ent = os.path.join(self.d, "cache", e)
            if damage == "truncate":
                open(os.path.join(ent, "gc.out"), "w").close()
            elif damage == "flip":
                with open(os.path.join(ent, "gc.err"), "r+b") as f:
                    f.write(b"E")
            elif damage == "no-manifest":
                os.unlink(os.path.join(ent, "MANIFEST"))
            else:
                os.unlink(os.path.join(ent, "gc.err"))
            n = self.builds()
            self.assertEqual(self.leg(status="3"), live, damage)
            self.assertEqual(self.builds(), n + 1, damage)  # rebuilt live
            self.assertEqual(self.leg(status="3"), live, damage)
            self.assertEqual(self.builds(), n + 1, damage)  # the fresh entry replays

    def test_launch_dispositions_do_not_reach_the_leg(self):
        # BUG-0381: `trap '' INT` and a shell's `&` must neither show in the gc
        # leg nor be remembered by the cache for a later run. nohup's SIGHUP
        # stays (it keeps a detached run alive) under a key of its own.
        def sigign(mask):
            return "status=0\nSigIgn:\t%016x\n" % mask
        through = os.path.join(self.d, "mid.sh")  # as test/m1r/hostprobe.sh
        with open(through, "w") as f:
            f.write('. "$LIB/infra.sh"\n')
        cases = (((signal.SIGINT, signal.SIGQUIT), "", 0, 1), ((signal.SIGINT,), through, 0, 1),
                 ((signal.SIGHUP,), "", 1, 2), (IGNORABLE, "", 1, 2))
        for n, (ignored, infra, kept, builds) in enumerate(cases):
            cache = os.path.join(self.d, "cache%d" % n)
            args = ("test/a b.go", "", "*")
            before = self.builds()
            under = self.leg(line="SIGIGN", cache=cache, ignored=ignored, args=args, infra=infra)
            self.assertEqual(under, "".join("arg=%s\n" % a for a in args) + sigign(kept), ignored)
            self.assertEqual(self.leg(line="SIGIGN", cache=cache), sigign(0), ignored)
            self.assertEqual(self.builds() - before, builds, ignored)

    def test_leg_text_is_in_the_key(self):
        # a changed run_leg (how the gate runs gc) is a new question
        self.leg()
        self.leg(driver_extra="run_leg() { local st=0; ( cd \"$(dirname \"$1\")\" && \"$1\" x >\"$2\" 2>\"$3\" ) || st=$?; return \"$st\"; }")
        self.assertEqual(self.builds(), 2)


if __name__ == "__main__":
    unittest.main(verbosity=1)
