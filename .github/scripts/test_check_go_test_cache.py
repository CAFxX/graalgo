#!/usr/bin/env python3
"""Planted-violation test of check_go_test_cache.py, plus the real tree and
the cache behaviour the gate exists for."""
import os
import shutil
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import check_go_test_cache as c  # noqa: E402

ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', '..'))

CACHED = [
    ('Makefile', '\tcd tools/mutation && PATH="$(dir $(GO)):$$PATH" $(GO) test .\n'),
    ('Makefile', '\tcd t && $(GO) test ./... && \\\n\t  $(GO) run . -count=1\n'),
    ('Makefile', '\t$(GO) test -parallel 4 \\\n\t  -coverpkg=./... ./...\n'),
    ('Makefile', '\t$(GO) test -parallel 4 -count=1 ./...\n'),  # the flag follows `test`
    ('Makefile', '\t$(GRAALGO) test ./a\n'),
    ('Makefile', '\t$(GO) $(GOFLAGS) test ./a\n'),
    ('x.sh', 'go test ./...\n'),
    ('x.sh', '~/tools/go/bin/go test ./...\n'),
    ('x.sh', '( cd "$M" && timeout 5 "$GO" test -tags=purego "${args[@]}" ) >log 2>&1\n'),
    ('x.sh', 'timeout 600 "${GRAALGO:-graalgo}" test ./pkg\n'),
    ('x.sh', '"$GO" -C dir test ./...\n'),
    ('x.sh', '"$GO" "test" ./...\n'),
    ('x.sh', 'go test ./a; go test -count=1 ./b\n'),
    ('x.sh', 'go test ./a | grep -c ok\n'),
    ('x.sh', 'go test ./a # -count=1\n'),
    ('x.sh', 'go test -count=0 ./a\n'),
    ('x.sh', 'out="$(go test ./a)"; n=$(grep -c ok <<<"$out")\n'),
    ('x.sh', 'bash -c "go test ./a" && wc -c x\n'),
    ('x.sh', 'out="$(go test ./a)" || die "use -count=1"\n'),
    ('x.sh', 'echo "# the module"; go test ./a\n'),
    ('x.sh', '( cd m && toolexec_test_cached "$RUNNER" ./calc )\n'),
    ('x.sh', '# go-test-cache:\ngo test ./a\n'),
    ('x.sh', '# go-test-cache: for the line below only\ngo test -count=1 ./a\ngo test ./b\n'),
    ('tools/runner', '#!/usr/bin/env bash\ngo test ./a\n'),
    ('.github/workflows/w.yml', '      run: go test ./...\n'),
    ('test/lib/x.py', 'subprocess.run([go, "test", "./..."])\n'),
    ('test/lib/x.py', 'run([os.environ["GO"], "test"])\n'),
    ('test/lib/x.py', 'run([go,\n     "test",\n     "./..."])\n'),
    ('test/lib/x.py', 'run("go test ./...", shell=True)\n'),
    ('test/lib/x.py', 'run(["bash", "-c", "go test ./a"])\n'),
]
FINE = [
    ('Makefile', '\t$(GO) test -count=1 -run \'Register|Parse\' ./internal/harness/\n'),
    ('Makefile', '#   `go test` regressions\n\t$(GO) vet ./...\n'),
    ('Makefile', '\t$(GO) test \\\n\t  -count=1 ./...\n'),
    ('x.sh', '"$GO" test -c -tags=purego -o "$B/x.test" ./x\n'),
    ('x.sh', 'go test -fuzz="$t" -run=NONE -fuzztime=1s .\n'),
    ('x.sh', 'out="$(go test -count=1 ./a)"\n'),
    ('x.sh', 'go test -count=2 ./a\n'),
    ('x.sh', 'toolexec_test_cached() {\n    :\n}\ntoolexec_test "$R" ./calc\n'),
    ('x.sh', 'toolexec_test() { toolexec_test_cached "$1" -count=1 "${@:2}"; }\n'),
    ('x.sh', '# go-test-cache: this case tests the cache\n# (more words)\ngo test ./a\n'),
    ('x.sh', 'go test ./a # go-test-cache: this case tests the cache\n'),
    ('x.sh', '# go-test-cache: continued\n( go test ./a \\\n    && go test ./a )\n'),
    ('x.sh', 'graalgo-test run; mygo test; "$GOTEST" test; go testing\n'),
    ('test/lib/x.py', 'subprocess.run([go, "test", "-count=1", "./..."])\n'),
    ('test/lib/x.py', 'run([go, "test",\n     "-count=1"])\n'),
    ('test/lib/x.py', 'def f():\n    """`go test` of the module"""\n    run([go, "vet"])  # go test\n'),
    ('test/lib/x.py', '# go-test-cache: the case tests the cache\nrun([go, "test"])\n'),
    ('test/lib/x.py', 'if line != "go test fuzz v1":\n    print("go test failed")\n'),
    ('test/lib/x.py', 'subprocess.run("go test -count=1 ./a", shell=True)\n'),
    ('test/lib/test_x.py', 'run([go, "test"])\n'),
    ('tools/blob', 'go test ./a\n'),
    ('docs/archive/x.sh', 'go test ./...\n'),
    ('README.md', 'go test ./...\n'),
]


class T(unittest.TestCase):
    def test_cached_invocations_fail(self):
        for path, text in CACHED:
            with self.subTest(text=text):
                bad = c.file_violations(path, text)
                self.assertEqual(len(bad), 1, bad)
                self.assertTrue(bad[0].startswith(path + ':'), bad[0])

    def test_uncached_and_excused_pass(self):
        for path, text in FINE:
            with self.subTest(text=text):
                self.assertEqual(c.file_violations(path, text), [])

    def test_untracked_files_are_scanned_and_ignored_ones_not(self):
        with tempfile.TemporaryDirectory() as d:
            subprocess.run(['git', 'init', '-q', d], check=True)
            for name, text in (('.gitignore', 'out/\n'), ('new.sh', 'go test ./a\n'),
                               ('out/built.sh', 'go test ./a\n')):
                os.makedirs(os.path.dirname(os.path.join(d, name)), exist_ok=True)
                with open(os.path.join(d, name), 'w') as f:
                    f.write(text)
            bad = c.violations(d)
            self.assertEqual(len(bad), 1, bad)
            self.assertIn('new.sh:1', bad[0])

    def test_real_tree_complies(self):
        self.assertEqual(c.violations(ROOT), [])

    def test_removing_the_flag_from_a_real_gate_fails(self):
        with open(os.path.join(ROOT, 'Makefile')) as f:
            text = f.read()
        gate = '$(GO) test -count=1 .'
        self.assertIn(gate, text)
        self.assertTrue(c.file_violations('Makefile', text.replace(gate, '$(GO) test .')))

    def test_cmd_go_replays_a_pass_over_a_changed_outside_input(self):
        """The premise: only -count=1 sees an input outside the module change."""
        pinned = os.path.expanduser('~/tools/go/bin/go')  # the dev host's; CI's is on PATH
        go = os.environ.get('GO') or (pinned if os.path.exists(pinned) else shutil.which('go'))
        with tempfile.TemporaryDirectory() as d:
            files = {
                'input': 'good',
                'm/go.mod': 'module m\n\ngo 1.22\n',
                'm/m_test.go': 'package m\nimport ("os"; "testing")\n'
                               'func Test(t *testing.T) {\n'
                               'if b, _ := os.ReadFile("../input"); string(b) != "good" { t.Fatal("bad") }\n}\n',
            }
            os.mkdir(os.path.join(d, 'm'))
            for name, text in files.items():
                with open(os.path.join(d, name), 'w') as f:
                    f.write(text)
            # the shared GOCACHE: a fresh one would compile std; the module's
            # directory is new, so no earlier run's result can match
            env = dict(os.environ, GOFLAGS='', GOTOOLCHAIN='local', GOWORK='off')

            def run(*flags):
                return subprocess.run([go, 'test', *flags, '.'], cwd=os.path.join(d, 'm'), env=env,
                                      capture_output=True, text=True)
            first = run()
            self.assertEqual(first.returncode, 0, first.stdout + first.stderr)
            with open(os.path.join(d, 'input'), 'w') as f:
                f.write('broken')
            stale = run()
            self.assertEqual(stale.returncode, 0, stale.stdout)
            self.assertIn('(cached)', stale.stdout)
            self.assertNotEqual(run('-count=1').returncode, 0)


if __name__ == '__main__':
    unittest.main()
