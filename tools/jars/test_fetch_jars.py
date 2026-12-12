#!/usr/bin/env python3
"""Tests of fetch_jars.py (make check-repo): repositories are a temporary
directory (file://) or a loopback server; nothing here reaches the network."""
import contextlib
import fcntl
import hashlib
import io
import os
import pathlib
import subprocess
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from unittest import mock

import fetch_jars

SCRIPT = fetch_jars.__file__
JARS = {"a-1.jar": b"a" * 200_000, "b-1.jar": b"b" * 10}


def sha(data):
    return hashlib.sha256(data).hexdigest()


class Pins(unittest.TestCase):
    """A pin directory `lib` of JARS and a file:// repository holding them."""

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = pathlib.Path(tmp.name)
        self.lib = self.root / "lib"
        self.repo = self.root / "repo"
        self.lib.mkdir()
        (self.repo / "g").mkdir(parents=True)
        for name, data in JARS.items():
            (self.repo / "g" / name).write_bytes(data)
        self.pin({n: sha(d) for n, d in JARS.items()}, {n: f"g/{n}" for n in JARS})
        self.mirror(self.repo.as_uri())
        patch = mock.patch.object(fetch_jars, "RETRY_DELAY", 0)
        patch.start()
        self.addCleanup(patch.stop)
        self.log = io.StringIO()
        redirect = contextlib.redirect_stderr(self.log)
        redirect.__enter__()
        self.addCleanup(redirect.__exit__, None, None, None)

    def pin(self, sums, paths):
        (self.lib / "SHA256SUMS.txt").write_text("".join(f"{d}  {n}\n" for n, d in sums.items()))
        (self.lib / "MAVEN.txt").write_text("# c\n" + "".join(f"{n}  {p}\n" for n, p in paths.items()))

    def mirror(self, url):
        patch = mock.patch.dict(os.environ, {fetch_jars.MIRROR_VAR: url, "no_proxy": "127.0.0.1"})
        patch.start()
        self.addCleanup(patch.stop)

    def fetch(self):
        return fetch_jars.fetch(str(self.lib))

    def present(self):
        """{name: content} of everything in lib but the two pin files."""
        return {p.name: p.read_bytes() for p in self.lib.iterdir()
                if p.name not in ("SHA256SUMS.txt", "MAVEN.txt")}


class Fetch(Pins):
    def test_fetches_the_pinned_jars(self):
        self.assertEqual(self.fetch(), [str(self.lib / n) for n in sorted(JARS)])
        self.assertEqual(self.present(), JARS)
        self.assertEqual((self.lib / "a-1.jar").stat().st_mode & 0o777, 0o644)

    def test_correct_files_need_no_repository_and_no_lock(self):
        self.fetch()
        self.mirror((self.root / "nowhere").as_uri())
        with mock.patch.object(fetch_jars.urllib.request, "urlopen", side_effect=AssertionError), \
                mock.patch.object(fetch_jars.fcntl, "flock", side_effect=AssertionError):
            self.fetch()

    def test_a_jar_appears_only_complete_and_checked(self):
        real, seen = os.replace, []

        def replace(part, path):
            self.assertFalse(os.path.exists(path))
            self.assertEqual(os.path.dirname(part), str(self.lib), "the rename stays on one file system")
            seen.append((os.path.basename(path), pathlib.Path(part).read_bytes()))
            real(part, path)

        with mock.patch.object(fetch_jars.os, "replace", replace):
            self.fetch()
        self.assertEqual(dict(seen), JARS)

    def test_planted_wrong_checksum(self):
        (self.repo / "g" / "b-1.jar").write_bytes(b"other")
        with self.assertRaisesRegex(fetch_jars.PinError, f"b-1.jar.*checksum mismatch.*{sha(b'other')}"):
            self.fetch()
        self.assertEqual(self.present(), {"a-1.jar": JARS["a-1.jar"]})
        self.assertIn(f"attempt {fetch_jars.ATTEMPTS}/", self.log.getvalue())

    def test_missing_from_the_repository(self):
        (self.repo / "g" / "a-1.jar").unlink()
        self.assertRaisesRegex(fetch_jars.PinError, "cannot fetch a-1.jar", self.fetch)
        self.assertNotIn("a-1.jar", self.present())

    def test_corrupt_present_jar_is_replaced(self):
        self.fetch()
        (self.lib / "a-1.jar").write_bytes(b"damaged")
        self.fetch()
        self.assertEqual(self.present(), JARS)
        self.assertIn("a-1.jar fails its checksum: deleted", self.log.getvalue())

    def test_corrupt_present_jar_is_not_kept_when_it_cannot_be_replaced(self):
        self.fetch()
        (self.lib / "b-1.jar").write_bytes(b"damaged")
        self.mirror((self.root / "nowhere").as_uri())
        self.assertRaises(fetch_jars.PinError, self.fetch)
        self.assertEqual(self.present(), {"a-1.jar": JARS["a-1.jar"]})

    def test_unpinned_jars_and_killed_downloads_are_deleted(self):
        self.fetch()
        (self.lib / "old-0.jar").write_bytes(b"old")
        (self.lib / "x.part").write_bytes(b"half")
        self.fetch()
        self.assertEqual(self.present(), JARS)

    def test_bounds(self):
        for bound, value, message in (("MAX_BYTES", 100, "more than 100 bytes"),
                                      ("DEADLINE", -1, "not done after")):
            with mock.patch.object(fetch_jars, bound, value):
                self.assertRaisesRegex(fetch_jars.PinError, message, self.fetch)
            self.assertEqual(self.present(), {})

    def test_mirror_must_be_a_url(self):
        self.mirror("example.org/maven2")
        self.assertRaisesRegex(fetch_jars.PinError, "not an https://", self.fetch)

    def test_planted_bad_pin_files(self):
        good, paths = {n: sha(d) for n, d in JARS.items()}, {n: f"g/{n}" for n in JARS}
        for sums, where, message in (
                (good, {"a-1.jar": "g/a-1.jar"}, "in only one of them: \\['b-1.jar'\\]"),
                ({"a-1.jar": good["a-1.jar"]}, paths, "in only one of them: \\['b-1.jar'\\]"),
                ({}, {}, "must name the same jars"),
                ({"a-1.jar": "0" * 63}, paths, "SHA256SUMS.txt:1: malformed"),
                (good, dict(paths, **{"a-1.jar": "g/../../a-1.jar"}), "MAVEN.txt:2: malformed"),
                (good, dict(paths, **{"a-1.jar": "/g/a-1.jar"}), "MAVEN.txt:2: malformed")):
            self.pin(sums, where)
            self.assertRaisesRegex(fetch_jars.PinError, message, self.fetch)
        self.assertEqual(self.present(), {})

    def test_command_line(self):
        self.assertEqual(fetch_jars.main([str(self.lib)]), 0)
        (self.lib / "a-1.jar").unlink()
        (self.repo / "g" / "a-1.jar").unlink()
        self.assertEqual(fetch_jars.main([str(self.lib)]), 1)
        self.assertIn("jars: FAILED: cannot fetch a-1.jar", self.log.getvalue())

    def test_concurrent_processes_fetch_each_jar_once(self):
        runs = [subprocess.Popen([sys.executable, SCRIPT, str(self.lib)], stderr=subprocess.PIPE, text=True)
                for _ in range(4)]
        logs = [run.communicate(timeout=60)[1] for run in runs]
        self.assertEqual([run.returncode for run in runs], [0] * 4, logs)
        self.assertEqual("".join(logs).count("jars: fetched "), len(JARS), logs)
        self.assertEqual(self.present(), JARS)


class Server(Pins):
    """The same repository over loopback HTTP; `answer` shapes each reply."""

    def setUp(self):
        super().setUp()
        self.requests = []
        self.answer = lambda handler, data: self.send(handler, data)
        test = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                test.requests.append(self.path)
                test.answer(self, (test.repo / self.path.lstrip("/")).read_bytes())

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        self.mirror(f"http://127.0.0.1:{server.server_port}")

    def send(self, handler, data, declared=None):
        handler.send_response(200)
        handler.send_header("Content-Length", str(len(data) if declared is None else declared))
        handler.end_headers()
        handler.wfile.write(data)

    def truncate(self, handler, data):
        self.send(handler, data[:len(data) // 2], declared=len(data))

    def test_planted_truncated_download(self):
        self.answer = self.truncate
        self.assertRaisesRegex(fetch_jars.PinError, "checksum mismatch", self.fetch)
        self.assertEqual(self.present(), {})
        self.assertEqual(len(self.requests), fetch_jars.ATTEMPTS)

    def test_a_truncated_download_is_retried(self):
        def once(handler, data):
            (self.truncate if len(self.requests) == 1 else self.send)(handler, data)

        self.answer = once
        self.fetch()
        self.assertEqual(self.present(), JARS)
        self.assertEqual(len(self.requests), len(JARS) + 1)

    def test_a_fetch_in_progress_holds_the_directory_lock(self):
        asked, release = threading.Event(), threading.Event()

        def held(handler, data):
            asked.set()
            release.wait(30)
            self.send(handler, data)

        self.answer = held
        first = threading.Thread(target=self.fetch)
        first.start()
        try:
            self.assertTrue(asked.wait(30))
            lock = os.open(self.lib, os.O_RDONLY)
            try:
                self.assertRaises(BlockingIOError, fcntl.flock, lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            finally:
                os.close(lock)
            second = subprocess.Popen([sys.executable, SCRIPT, str(self.lib)], stderr=subprocess.PIPE)
        finally:
            release.set()
            first.join(60)
        log = second.communicate(timeout=60)[1]
        self.assertEqual(second.returncode, 0, log)
        self.assertEqual(self.present(), JARS)
        self.assertEqual(len(self.requests), len(JARS), "the second fetch found them")


class Repository(unittest.TestCase):
    """The repo's own pins."""

    # verifies: GG-0027 (the Truffle jars are those of one pinned GraalVM
    # release, by checksum: every build fetches or checks them with fetch());
    # the guest languages' pins move in lockstep with it (lib/LIB.md)
    def test_truffle_jars_are_one_release(self):
        lib = os.path.join(fetch_jars.ROOT, "internal/backend/truffle/lib")
        guests = [os.path.join("internal/backend/truffle/lib/guest", g)
                  for g in sorted(os.listdir(os.path.join(lib, "guest")))]
        self.assertTrue(guests, "no guest language is pinned")
        self.assertTrue(set(guests) <= set(fetch_jars.PIN_DIRS), f"a guest pin fetch_jars does not fetch: {guests}")
        pins = {}
        for d in ["internal/backend/truffle/lib", *guests]:
            pins |= fetch_jars.pins(os.path.join(fetch_jars.ROOT, d))
        for name, (_, path) in pins.items():
            artifact = name.removesuffix("-25.0.4.1.1.jar")
            self.assertNotEqual(artifact, name)
            self.assertRegex(path, rf"^org/graalvm/[a-z]+/{artifact}/25\.0\.4\.1\.1/{name}$")

    def test_jars_and_downloads_are_ignored_not_tracked(self):
        def git(*args):
            return subprocess.run(["git", "-C", fetch_jars.ROOT, *args], capture_output=True, text=True).stdout

        self.assertEqual(git("ls-files", "*.jar"), "")
        files = [f"{d}/{n}" for d in fetch_jars.PIN_DIRS
                 for n in [*fetch_jars.pins(os.path.join(fetch_jars.ROOT, d)), "x.part"]]
        self.assertEqual(git("check-ignore", "--no-index", *files).split(), files)


if __name__ == "__main__":
    unittest.main()
