#!/usr/bin/env python3
"""The Java modules' make stamps see a removed source: a kept class would let
the gates pass on this tree and fail on a clean one (BUG-0211). Runs the real
Makefiles on a small tree with a javac that writes one class file a source."""
import os
import shutil
import subprocess
import tempfile
import unittest

ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', '..'))

JAVAC = '''#!/bin/sh
out= sources=
while [ $# -gt 0 ]; do
    case $1 in -d) out=$2; shift ;; *.java) sources="$sources $1" ;; esac
    shift
done
for s in $sources; do : > "$out/$(basename "$s" .java).class"; done
'''

# module: (Makefile target, classes directory)
MODULES = {
    'truffle': ('main', 'truffle/out/classes'),
    'gir': ('build', 'gir/out/classes'),
}
GIR = 'gir/src/main/java/graalgo/gir/'
SOURCES = ['truffle/src/main/java/Kept.java', 'truffle/src/main/java/Gone.java',
           'truffle/src/main/java/sub/Nested.java', GIR + 'GirKept.java', GIR + 'GirGone.java']


class T(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = tmp.name
        self.javac = self.write('bin/javac', JAVAC)
        os.chmod(self.javac, 0o755)
        self.write('truffle/lib/SHA256SUMS.txt', '')
        for module in MODULES:
            shutil.copy(os.path.join(ROOT, 'internal', 'backend', module, 'Makefile'),
                        self.write(module + '/Makefile', ''))
        for source in SOURCES:
            self.write(source, '')

    def write(self, path, text):
        full = os.path.join(self.root, path)
        os.makedirs(os.path.dirname(full), exist_ok=True)
        with open(full, 'w') as f:
            f.write(text)
        return full

    def make(self, module):
        env = {k: v for k, v in os.environ.items() if k not in ('MAKEFLAGS', 'MFLAGS', 'MAKELEVEL')}
        p = subprocess.run(['make', '-C', os.path.join(self.root, module), MODULES[module][0],
                            'JAVAC=' + self.javac, 'FETCH_JARS=echo fetch-jars'], env=env, capture_output=True, text=True)
        self.assertEqual(p.returncode, 0, p.stdout + p.stderr)
        return p.stdout

    def age(self, module):
        """Sources in the past, the build after them: what follows is newer
        whatever the file system's timestamp granularity."""
        base = os.path.join(self.root, module)
        for d, _, files in os.walk(self.root):
            for p in [d] + [os.path.join(d, f) for f in files]:
                os.utime(p, (1000, 1000))
        for d, _, files in os.walk(os.path.join(base, 'out')):
            for f in files:
                os.utime(os.path.join(d, f), (2000, 2000))

    def classes(self, module):
        return {f[:-len('.class')] for f in os.listdir(os.path.join(self.root, MODULES[module][1]))
                if f.endswith('.class')}

    def removed(self, module, path, gone, kept):
        """Builds, removes `path`, rebuilds: class `gone` goes, `kept` stays."""
        self.make(module)
        self.assertLessEqual({gone, kept}, self.classes(module))
        self.age(module)
        unchanged = self.make(module)
        self.assertNotIn('javac', unchanged, 'an unchanged tree is not rebuilt')
        if module == 'truffle':
            self.assertIn('fetch-jars lib', unchanged, 'yet its jars are checked on every build')
        full = os.path.join(self.root, path)
        (shutil.rmtree if os.path.isdir(full) else os.remove)(full)
        self.make(module)
        self.assertNotIn(gone, self.classes(module))
        self.assertIn(kept, self.classes(module))

    def test_truffle_removed_source(self):
        self.removed('truffle', 'truffle/src/main/java/Gone.java', 'Gone', 'Kept')

    def test_truffle_removed_source_directory(self):
        self.removed('truffle', 'truffle/src/main/java/sub', 'Nested', 'Kept')

    def test_truffle_removed_gir_source(self):
        self.removed('truffle', GIR + 'GirGone.java', 'GirGone', 'GirKept')

    def test_gir_removed_source(self):
        self.removed('gir', GIR + 'GirGone.java', 'GirGone', 'GirKept')


if __name__ == '__main__':
    unittest.main()
