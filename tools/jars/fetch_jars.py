#!/usr/bin/env python3
"""Fetches the pinned third-party jars, which are not in git.

A pin directory holds two tracked files: SHA256SUMS.txt (sha256sum format:
the trust anchor, no checksum is ever taken from the network) and MAVEN.txt
(`<file name>  <path in a Maven repository>`, the same names). fetch() leaves
the directory's *.jar files exactly the listed ones, each matching its
checksum, or raises. It reads only (no network, no lock) when that already
holds. Otherwise it works under a lock on the directory, so concurrent builds
download each jar once; a download goes to a temporary file and is renamed in
only after its checksum matched, so no reader ever sees another jar.

Usage: fetch_jars.py [DIR...]   (default: every pin directory of the repo)
Env:   GRAALGO_MAVEN_MIRROR  base URL of the Maven repository, instead of
       Maven Central (https://, http:// or file://)
Exit:  0 ok, 1 a pinned jar cannot be had.
"""
import fcntl
import hashlib
import http.client
import os
import re
import sys
import tempfile
import time
import urllib.request

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
PIN_DIRS = ("internal/backend/truffle/lib", "internal/backend/truffle/lib/guest/js", "tools/coverage/lib")
CENTRAL = "https://repo1.maven.org/maven2"
MIRROR_VAR = "GRAALGO_MAVEN_MIRROR"
ATTEMPTS = 3
RETRY_DELAY = 2.0  # seconds, times the attempts made
STALL_TIMEOUT = 60  # seconds, one socket operation
DEADLINE = 600  # seconds, one attempt
MAX_BYTES = 64 << 20  # one jar

NAME = r"[A-Za-z0-9_][A-Za-z0-9._-]*"  # no leading dot: never `..`
SUM_LINE = re.compile(rf"(?P<value>[0-9a-f]{{64}})  (?P<name>{NAME}\.jar)")
MAVEN_LINE = re.compile(rf"(?P<name>{NAME}\.jar)\s+(?P<value>(?:{NAME}/)+{NAME}\.jar)")


class PinError(ValueError):
    pass


def table(path, line_re, comments):
    """{file name: value} of a pin file."""
    entries = {}
    with open(path, encoding="utf-8") as f:
        for number, line in enumerate(f.read().splitlines(), 1):
            if comments and line.startswith("#"):
                continue
            match = line_re.fullmatch(line)
            if not match or match["name"] in entries:
                raise PinError(f"{path}:{number}: malformed or repeated entry: {line!r}")
            entries[match["name"]] = match["value"]
    return entries


def pins(directory):
    """{file name: (sha256, Maven path)} of a pin directory."""
    # No comments in the checksums: the Makefiles take every *.jar word of it.
    sums = table(os.path.join(directory, "SHA256SUMS.txt"), SUM_LINE, comments=False)
    paths = table(os.path.join(directory, "MAVEN.txt"), MAVEN_LINE, comments=True)
    if not sums or sums.keys() != paths.keys():
        raise PinError(f"{directory}: SHA256SUMS.txt and MAVEN.txt must name the same jars; "
                       f"in only one of them: {sorted(sums.keys() ^ paths.keys())}")
    return {name: (sums[name], paths[name]) for name in sums}


def matches(path, digest):
    try:
        with open(path, "rb") as f:
            return hashlib.file_digest(f, "sha256").hexdigest() == digest
    except FileNotFoundError:
        return False


def warn(message):
    print(f"jars: {message}", file=sys.stderr, flush=True)


def copy(url, out):
    """Copies url into the open file out; returns (sha256, size)."""
    deadline = time.monotonic() + DEADLINE
    digest, size = hashlib.sha256(), 0
    with urllib.request.urlopen(url, timeout=STALL_TIMEOUT) as response:
        # read1: returns what has arrived, so a trickling server meets the deadline
        while chunk := response.read1(1 << 16):
            size += len(chunk)
            if size > MAX_BYTES:
                raise PinError(f"more than {MAX_BYTES} bytes")
            if time.monotonic() > deadline:
                raise PinError(f"not done after {DEADLINE} s")
            digest.update(chunk)
            out.write(chunk)
    return digest.hexdigest(), size


def download(url, path, digest):
    for attempt in range(1, ATTEMPTS + 1):
        fd, part = tempfile.mkstemp(dir=os.path.dirname(path), suffix=".part")
        try:
            with os.fdopen(fd, "wb") as out:
                got, size = copy(url, out)
            if got != digest:  # a truncated download ends here too
                raise PinError(f"checksum mismatch: want {digest}, got {got} ({size} bytes)")
            os.chmod(part, 0o644)
            os.replace(part, path)
            warn(f"fetched {url}")
            return
        except (OSError, http.client.HTTPException, PinError) as error:
            failure = error
            warn(f"attempt {attempt}/{ATTEMPTS} failed: {url}: {error}")
        finally:
            if os.path.exists(part):
                os.unlink(part)
        if attempt < ATTEMPTS:
            time.sleep(RETRY_DELAY * attempt)
    raise PinError(f"cannot fetch {os.path.basename(path)} from {url}: {failure} "
                   f"({MIRROR_VAR} names another repository)")


def fetch(directory):
    """Makes directory's jars the pinned ones; returns their paths."""
    wanted = pins(directory)
    paths = {name: os.path.join(directory, name) for name in wanted}

    def unmet():
        return [name for name, (digest, _) in wanted.items() if not matches(paths[name], digest)]

    def strays(*suffixes):
        return [n for n in os.listdir(directory) if n.endswith(suffixes) and n not in wanted]

    if not unmet() and not strays(".jar"):
        return sorted(paths.values())
    lock = os.open(directory, os.O_RDONLY)
    try:
        fcntl.flock(lock, fcntl.LOCK_EX)
        # An unpinned jar (an older pin's) would be on the class path; a
        # .part under the lock is a killed download's.
        for name in strays(".jar", ".part"):
            warn(f"deleting {os.path.join(directory, name)}: not pinned")
            os.unlink(os.path.join(directory, name))
        missing = unmet()
        mirror = os.environ.get(MIRROR_VAR) or CENTRAL
        if missing and not mirror.startswith(("https://", "http://", "file://")):
            raise PinError(f"{MIRROR_VAR}={mirror!r}: not an https://, http:// or file:// URL")
        for name in missing:
            if os.path.lexists(paths[name]):
                warn(f"{paths[name]} fails its checksum: deleted")
                os.unlink(paths[name])
        for name in missing:
            digest, maven_path = wanted[name]
            download(f"{mirror.rstrip('/')}/{maven_path}", paths[name], digest)
    finally:
        os.close(lock)
    return sorted(paths.values())


def main(argv):
    try:
        for directory in argv or [os.path.join(ROOT, d) for d in PIN_DIRS]:
            fetch(directory)
    except (OSError, PinError) as error:
        warn(f"FAILED: {error}")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
