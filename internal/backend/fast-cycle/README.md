# Fast debug cycle

**Target:** edit → rebuild → test the Java backend in a few seconds.

## Usage

```bash
# From the repo root:
make fast-build                    # incremental compile of changed Java files
make fast-test TEST=com.foo.Bar    # compile + run a Java test class
make fast-test TEST=com.foo.Bar METHOD=testX  # single test method
```

Or directly:
```bash
internal/backend/fast-cycle/fast-cycle build
internal/backend/fast-cycle/fast-cycle test graalgo.sched.ChannelTest
internal/backend/fast-cycle/fast-cycle stop    # stop the daemon
internal/backend/fast-cycle/fast-cycle status  # check daemon
```

## How it works

A persistent JVM daemon (`FastCycleDaemon.java`) holds a warm JVM:

1. **Compilation** uses the in-process `JavaCompiler` API — no `javac`
   JVM startup. Only sources newer than their class are compiled. It needs
   one `make build` first (the annotation processor's output and the GIR
   sources).
2. **Tests** run in a fresh `URLClassLoader` per invocation — picks up
   recompiled classes, isolates static state — with the test methods called
   by reflection, bypassing `main` (which calls `System.exit`).

## Limitations

- The daemon is a debug tool; CI uses `make all`.
- The daemon holds a JVM (~500MB). Stop it with `fast-cycle stop`
  when not debugging.
- If the daemon gets into a bad state, `fast-cycle stop` then
  retry — it restarts automatically.
