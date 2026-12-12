# Pinned Java dependencies — graalgo Phase 1

The jars are not in git.
[tools/jars/fetch_jars.py](../../../../tools/jars/fetch_jars.py) fetches them
into this directory (gitignored) before every build:
[MAVEN.txt](MAVEN.txt) says where each comes from,
[SHA256SUMS.txt](SHA256SUMS.txt) what its bytes must be (the trust anchor; no
checksum is taken from the network), and a jar here that it does not list is
deleted. When they are present and correct nothing is downloaded.
`GRAALGO_MAVEN_MIRROR` replaces Maven Central's base URL (`https://`,
`http://` or `file://`); `python3 tools/jars/fetch_jars.py` alone fetches
every pinned jar of the repo (before going offline).

The sums are of the jars from Maven Central, each one's sha1 verified against
the `.jar.sha1` published there when it was pinned (2026-10-04; the tool and
TCK jars 2026-11-18).

**GraalVM pin (program-owner decision 2026-10-04): Oracle GraalVM 25.0.4.1.1,
LTS line.** This closes the SPEC Appendix C `[OPEN]` (GraalVM pin version
string). The Innovation line (25.4.x) is re-evaluated at Phase 5; see the
2026-10-04 program decision record.

**Exact pin state:**
- Truffle language jars (below): **25.0.4.1.1** — the Truffle language API is
  NOT in the JDK distribution (verified: only `truffle-compiler.jar` ships in
  the JDK's `lib/truffle/`), so the jars are the version that matters for
  language implementation.
- JDK distribution at `~/tools/graalvm-jdk-25`: **25.0.4+7.1** (unchanged) —
  provides `javac`/`java`/JVMCI only. Bumping the JDK distribution is
  deferred until a 25.0.4.1.1+ JDK feature is needed; the Truffle API surface
  is fully determined by the jars above.

| Artifact | Version | Purpose |
|---|---|---|
| org.graalvm.truffle:truffle-api | 25.0.4.1.1 | Language implementation API |
| org.graalvm.truffle:truffle-runtime | 25.0.4.1.1 | HotSpot Truffle runtime |
| org.graalvm.truffle:truffle-dsl-processor | 25.0.4.1.1 | @Specialization annotation processor |
| org.graalvm.sdk:graal-sdk | 25.0.4.1.1 | (placeholder jar; API moved) |
| org.graalvm.sdk:collections | 25.0.4.1.1 | EconomicMap etc. (truffle-api dep) |
| org.graalvm.sdk:nativeimage | 25.0.4.1.1 | native-image annotations (truffle-api dep) |
| org.graalvm.polyglot:polyglot | 25.0.4.1.1 | Polyglot engine API (truffle-api dep) |
| org.graalvm.tools:profiler-tool | 25.0.4.1.1 | CPU sampler/tracer, memory tracer (`--cpusampler` …) |
| org.graalvm.tools:chromeinspector-tool | 25.0.4.1.1 | Chrome DevTools inspector (`--inspect`) |
| org.graalvm.tools:dap-tool | 25.0.4.1.1 | Debug Adapter Protocol server (`--dap`) |
| org.graalvm.tools:coverage-tool | 25.0.4.1.1 | Truffle coverage instrument (`--coverage`) |
| org.graalvm.tools:insight-tool | 25.0.4.1.1 | GraalVM Insight (`--insight`) |
| org.graalvm.shadowed:json | 25.0.4.1.1 | JSON library shared by the tools (tool dep) |
| org.graalvm.sdk:polyglot-tck | 25.0.4.1.1 | Polyglot TCK API (`LanguageProvider`, for language tests) |

The seven tool/TCK artifacts were added 2026-11-18 (RECOVERY TR-0,
[truffle-design.md §6.1](../../../../docs/arch/truffle-design.md)) from Maven
Central, each jar's sha1 verified against Central's `.jar.sha1` at download;
the transitive dependency set was read from each artifact's POM (the tools
need only `truffle-api` and `json`; `polyglot-tck` needs `polyglot` and
`collections`). Not added: `org.graalvm.truffle:truffle-tck`,
`truffle-tck-common`, `truffle-tck-tests` — they pull JUnit 4 and run the
TCK's own JUnit suites; nothing here uses JUnit yet. Add them (plus
`junit:junit`) when the polyglot TCK run of TR-8 lands. The instruments
register through `META-INF/services` and stay inactive unless enabled by an
option.

## Guest languages (ADR-0026 §8)

A guest language a Go program may evaluate (`graalgo/polyglot`) has a pin
directory of its own, `guest/<language id>/`, with the same two files; the
jars are fetched with the others (`make build`, the CI `jars` action) but are
no compile input. The runner (`graalgo-bundle-run`) puts a guest directory's
jars on the class path, and names the language in `-Dgraalgo.guests`, only
for a program whose bundle records the `polyglot` capability: every other
program starts exactly as without them. Only the jars beyond the ones above
are pinned there (the shared `truffle-api`, `polyglot`, `collections` and
`nativeimage` come from this directory).

| Directory | Artifact | Version | Size | Licence |
|---|---|---|---|---|
| [guest/js](guest/js/MAVEN.txt) | org.graalvm.js:js-language | 25.0.4.1.1 | 26.6 MB | UPL 1.0, MIT |
| | org.graalvm.regex:regex (TRegex) | 25.0.4.1.1 | 3.9 MB | UPL 1.0 |
| | org.graalvm.shadowed:icu4j | 25.0.4.1.1 | 18.0 MB | Unicode/ICU |
| | org.graalvm.shadowed:xz | 25.0.4.1.1 | 0.3 MB | UPL 1.0 |

GraalJS was pinned 2026-12-12 (ADR-0026 D9, the owner's decision), the closure
read from the POMs of `org.graalvm.polyglot:js-community`, `js-language`,
`regex` and `icu4j` (compile and runtime scope); each jar's sha1 was checked
against Central's `.jar.sha1` at download. Left out of the closure, as for the
jars above: `truffle-runtime`'s `truffle-compiler`, `jniutils` and `word` (the
JDK provides the compiler). 48.8 MB in all; a cold fetch from Central took
3.3 s here, a warm check (sha256 of every jar) 0.05 s. GraalPy is not pinned
(141 MB more; BUG-0243).

**Licences and notices.** The jars carry no licence or notice file (checked:
no `LICENSE`, `NOTICE` or `THIRD_PARTY` entry in any of them). UPL 1.0 and MIT
require the copyright notice and the licence text (UPL: or a reference to it)
with every copy or substantial portion; the Unicode licence (ICU) requires its
copyright and permission notice with every copy or in the associated
documentation. graalgo distributes none of these jars: each checkout fetches
them from Maven Central, where they are published with these licences in
their POMs, they are not in git, and a linked program does not contain them
(its launcher stub runs the installation's runner). Anyone who redistributes
an installation with the jars (an archive, an image) must ship those notices
with it: GraalJS's `LICENSE` (UPL) and `3rd_party_licenses.txt` (MIT and
the rest) at the tag `vm-25.0.4.1.1` of
[github.com/oracle/graaljs](https://github.com/oracle/graaljs), the UPL
notice of [github.com/oracle/graal](https://github.com/oracle/graal) for
`regex` and `xz`, and the
ICU licence the icu4j POM names, at the ICU release the jar shadows (its
`icuver.res`: 76.1,
[release-76-1/LICENSE](https://raw.githubusercontent.com/unicode-org/icu/release-76-1/LICENSE)).

**Build policy (standing directive 2026-10-04):** `javac` runs with
`-Xlint:deprecation -Werror` — any use of a deprecated Truffle/JDK API is a
build break, not a warning. Rationale: 25.4 removed long-deprecated Truffle
APIs; code written now must survive the Phase-5 upgrade to the Innovation
line without rework.

Upgrade rule: bump all jars in lockstep with the GraalVM pin, the guest
languages' under `guest/` included (`tools/jars/test_fetch_jars.py` holds
them to one release): MAVEN.txt and SHA256SUMS.txt, the sums computed from
downloads checked against Central's published ones; record the decision and
date here.
