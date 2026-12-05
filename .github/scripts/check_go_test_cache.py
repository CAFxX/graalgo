#!/usr/bin/env python3
"""check_go_test_cache.py [DIR] — no gate runs `go test` with cmd/go's result
cache.

cmd/go replays a cached pass unless an input it tracks changed, and it tracks
neither files outside the test's module nor anything a subprocess reads (a
`go build` it runs, the JVM, the Java classes). Gate tests do both, so a
cached run hides a red gate: tools/mutation reads the Java sources, and a
stale pass landed a commit that reddened master (BUG-0210). Which tests are
safe to cache cannot be told from the command line, so every invocation in the
Makefiles, shell scripts, workflows and Python gates must be uncached, and say
so right after `test`: `-count=1`, `-c` (builds the binary, runs nothing) or
`-fuzz` (never cached). The fixed position keeps the check independent of
shell quoting and of where the command ends. An invocation that is cached on
purpose says why in a `go-test-cache: <reason>` comment, on its line or in the
comment block above it. Go code is not scanned.

Exit 1 naming each cached invocation.
"""
import ast
import os
import re
import subprocess
import sys

# The go command as the scripts spell it ($(GO), "$GO", ${GO:-go}, go, the
# installed graalgo), any -C or flag variables, then `test`; or
# toolexec_test_cached <runner>, test/lib/toolexec.sh's `go test` that leaves
# the flag to its caller.
INVOCATION = re.compile(
    r'(?:(?:\$\((?:GO|GRAALGO)\)|\$\{(?:GO|GRAALGO)(?::?[-?=][^}]*)?\}|\$(?:GO|GRAALGO)\b'
    r'|(?<![\w.$-])(?:graal)?go)"?'
    r'''(?:\s+-C\s+\S+|\s+"?\$[({]?\w+[)}]?"?)*\s+["']?test(?![\w./-])["']?'''
    r'|(?<![\w-])toolexec_test_cached\s+(?:"[^"]*"|\$?\w+))')
UNCACHED = r'(?:-count=[1-9]\d*|-c|-fuzz)(?![\w-])'
FOLLOWS = re.compile(r'''\s+["']?''' + UNCACHED)
FLAG = re.compile(UNCACHED + r'.*')
GOISH = re.compile(r'go|GO')
STARTS_PROCESS = {'run', 'call', 'check_call', 'check_output', 'Popen', 'system', 'popen'}
REASON = re.compile(r'#.*\bgo-test-cache:[ \t]*\S')
SHEBANG = re.compile(r'#!.*\b(?:(?P<shell>(?:ba)?sh)|(?P<python>python3?))\b')


def language(path, text):
    """'shell', 'python', or None when the file at repo path `path` holds no
    gate's invocation."""
    name = os.path.basename(path)
    if path.startswith('docs/archive/'):
        return None
    if name == 'Makefile' or name.endswith(('.mk', '.sh')):
        return 'shell'
    if path.startswith('.github/') and name.endswith(('.yml', '.yaml')):
        return 'shell'
    shebang = SHEBANG.match(text) if '.' not in name else None
    if name.endswith('.py') or (shebang and shebang['python']):
        # the gates' own tests plant violations
        return None if name.startswith('test_') else 'python'
    return 'shell' if shebang else None


def cached_commands(line):
    """The invocations in `line` that cmd/go may serve from its cache."""
    return [line[m.start():].strip() for m in INVOCATION.finditer(line) if not FOLLOWS.match(line, m.end())]


def logical_lines(text):
    """(first line number, text) with backslash continuations joined; a
    comment line never continues."""
    start, parts = 0, []
    for n, line in enumerate(text.split('\n'), 1):
        start = start or n
        if line.endswith('\\') and not line.lstrip().startswith('#'):
            parts.append(line[:-1])
            continue
        parts.append(line)
        yield start, ' '.join(parts)
        start, parts = 0, []
    if parts:
        yield start, ' '.join(parts)


def shell_invocations(text):
    for n, line in logical_lines(text):
        if not line.lstrip().startswith('#'):
            for command in cached_commands(line):
                yield n, command


def python_invocations(text):
    """Argument lists ([go, "test", ...]) and shell command strings (the
    command of a process-starting call, or after "-c"); other strings are
    prose."""
    def string(node):
        return node.value if isinstance(node, ast.Constant) and isinstance(node.value, str) else ''

    for node in ast.walk(ast.parse(text)):
        shell = []
        if isinstance(node, ast.Call) and node.args:
            if ast.unparse(node.func).split('.')[-1] in STARTS_PROCESS:
                shell.append(node.args[0])
        elif isinstance(node, (ast.List, ast.Tuple)):
            words = node.elts
            for i in range(1, len(words)):
                if string(words[i - 1]) == '-c':
                    shell.append(words[i])
                if (string(words[i]) == 'test' and GOISH.search(ast.unparse(words[i - 1]))
                        and not (i + 1 < len(words) and FLAG.fullmatch(string(words[i + 1])))):
                    yield node.lineno, ast.unparse(node)
        for word in shell:
            for command in cached_commands(string(word)):
                yield word.lineno, command


def excused(lines, n):
    """Whether line n (1-based) or the comment block above it gives a reason."""
    first = n - 1
    while first > 0 and lines[first - 1].lstrip().startswith('#'):
        first -= 1
    last = n
    while lines[last - 1].endswith('\\') and last < len(lines):
        last += 1
    return any(REASON.search(line) for line in lines[first:last])


def file_violations(path, text):
    scan = {'shell': shell_invocations, 'python': python_invocations, None: lambda _: ()}[language(path, text)]
    lines = text.split('\n')
    return [f'{path}:{n}: cached `go test`: {command}' for n, command in scan(text) if not excused(lines, n)]


def tracked(root):
    """The repo's files: tracked, plus new ones not yet added."""
    out = subprocess.run(['git', '-C', root, 'ls-files', '-z', '-co', '--exclude-standard'],
                         check=True, capture_output=True, text=True).stdout
    return sorted(p for p in out.split('\0') if p)


def violations(root):
    bad = []
    for path in tracked(root):
        full = os.path.join(root, path)
        if os.path.isfile(full):
            with open(full, errors='replace') as f:
                head = f.readline(200)
                if language(path, head):
                    bad.extend(file_violations(path, head + f.read()))
    return bad


def main(argv):
    bad = violations(argv[1] if len(argv) > 1 else '.')
    for b in bad:
        print(b)
    if bad:
        print(f'GO-TEST-CACHE GATE FAILED: {len(bad)} cached invocation(s); write `test -count=1`')
        return 1
    print('go test cache: every gate `go test` is uncached or says why not')
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv))
