# graalgo backend — the core backend module (Truffle language + Go runtime)
#
# One javac module, one source root (src/main/java):
#   graalgo.runtime (+ .sync) the shared runtime: channels, select, timers,
#                             run-time errors, PinLock
#   graalgo.safepoint         the preemption poll
#   graalgo.sched (+ .audit)  the user-space scheduler, JFR glue, pin audit
#   graalgo.jfr               JFR event classes
#   graalgo.syscall           the syscall boundary (Panama downcalls)
#   graalgo.launcher          the bundle runners (BundleMain, BundleBatchMain)
#                             and the polyglot embedding helper (GoPolyglot)
#   graalgo.language          the Truffle language: GoLanguage (id "go"),
#                             GoContext, the bundle root (TR-1)
#   graalgo.go.*              the node package (toolexec W4): bundle loader,
#                             type table, flat value model, node factory and
#                             nodes that run linked GIR bundles
#
# Pinned toolchain: Oracle GraalVM 25.0.4.1.1 LTS (Truffle jars in lib/),
# JDK 25.0.4+7.1 at ~/tools/graalvm-jdk-25 (see lib/LIB.md + lib/SHA256SUMS.txt).
# The jars are not in git: `jars` fetches and checks them before every compile.
# Plain javac; no Maven/Gradle.
# Standing directive 2026-10-04: -Xlint:deprecation -Werror — any deprecated
# API use is a build break (code must survive the Phase-5 Innovation upgrade).

GRAALVM_HOME ?= $(HOME)/tools/graalvm-jdk-25
JAVAC := $(GRAALVM_HOME)/bin/javac
JAVA  := $(GRAALVM_HOME)/bin/java
JAR   := $(GRAALVM_HOME)/bin/jar
GO    ?= $(HOME)/tools/go/bin/go
GO_BIN_DIR := $(dir $(GO))

# Named by the checksum file, not globbed: a fresh clone has none yet.
LIB := $(addprefix lib/,$(filter %.jar,$(file < lib/SHA256SUMS.txt)))
FETCH_JARS ?= python3 ../../../tools/jars/fetch_jars.py
CP  := $(subst $(eval) ,:,$(strip $(LIB)))

SRC_MAIN := $(shell find src/main/java -name '*.java')
# The generated GIR decoder (../gir, JDK-only; its own Makefile tests it) is
# compiled into this module: the bundle loader (graalgo.go.loader) reads GIR.
SRC_GIR := $(shell find ../gir/src/main/java -name '*.java')
SRC_RES := $(shell find src/main/resources -type f 2>/dev/null)
SRC_TEST := $(shell find src/test/java -name '*.java')
SRC_SCENARIO := $(shell find src/scenario -name '*.java')
SRC_SMOKE := $(shell find src/smoke -name '*.java')
# The source directories are prerequisites too, and every compile starts from
# an empty class directory: removing a source changes only its directory, and
# a kept class would pass here and fail on a clean tree (BUG-0211).
DIRS_MAIN := $(shell find src/main ../gir/src/main -type d)
DIRS_TEST := $(shell find src/test -type d)
DIRS_SCENARIO := $(shell find src/scenario -type d)
# The language-provider service file a language registration writes.
PROVIDERS := META-INF/services/com.oracle.truffle.api.provider.TruffleLanguageProvider
DIRS_SMOKE := $(shell find src/smoke -type d)
OUT_MAIN := out/classes
OUT_TEST := out/test-classes
OUT_SMOKE := out/smoke-classes
OUT_JAR := out/truffle.jar

RUN_CP := $(OUT_MAIN):$(CP)
TEST_CP := $(OUT_TEST):$(RUN_CP)
# -Xss32m: the stack of the smoke and pin-audit JVMs' threads that run guest recursion.
JAVA_FLAGS := --enable-native-access=ALL-UNNAMED --add-exports java.base/jdk.internal.vm=ALL-UNNAMED -Xss32m
# -XDignore.symbol.file: sun.misc.Signal (module jdk.unsupported, kept by JEP 260), the only
# way to take a signal from Java, is "internal proprietary API" to javac's -Werror otherwise;
# only graalgo.syscall.Signals uses it.
JAVAC_FLAGS := -Xlint:deprecation -Werror -XDignore.symbol.file --add-exports java.base/jdk.internal.vm=ALL-UNNAMED

.PHONY: all main jars smoke-test clean check pin-smoke torture

all: main

main: $(OUT_MAIN)/.built $(OUT_JAR)

# Order-only below: checked on every run, rebuilds nothing by itself (the
# classes already depend on lib/SHA256SUMS.txt). The guest languages' pins
# (lib/guest/<language id>/, ADR-0026 §8) are no compile input: the runner puts
# them on a program's class path by its capabilities (graalgo-bundle-run).
jars:
	@$(FETCH_JARS) lib $(wildcard lib/guest/*)
$(OUT_MAIN)/.built: $(SRC_MAIN) $(SRC_GIR) $(SRC_RES) $(DIRS_MAIN) lib/SHA256SUMS.txt | jars
	rm -rf $(OUT_MAIN)
	mkdir -p $(OUT_MAIN)
	$(JAVAC) -version
	$(JAVAC) $(JAVAC_FLAGS) -cp "$(CP)" -processorpath "$(CP)" \
		-d $(OUT_MAIN) $(SRC_MAIN) $(SRC_GIR)
	@if [ -d src/main/resources ]; then \
		cp -r src/main/resources/. $(OUT_MAIN)/; fi
	touch $(OUT_MAIN)/.built

# The classes as one jar: the runner's class path (graalgo-bundle-run). A jar
# keeps its descriptor open, where a class directory needs a fresh one for every
# lazily loaded class, so a program that used up its descriptors would die at the
# next class load (BUG-0171). --date: the same classes make the same bytes.
$(OUT_JAR): $(OUT_MAIN)/.built
	$(JAR) --create --file $@.new --date 2000-01-01T00:00:00Z -C $(OUT_MAIN) .
	mv $@.new $@

# toolchain smoke tests (Truffle runtime + DSL processor); green on the pin
smoke-test: $(OUT_SMOKE)/.built
	$(JAVA) $(JAVA_FLAGS) -cp "$(OUT_SMOKE):$(CP)" Smoke
	$(JAVA) $(JAVA_FLAGS) -cp "$(OUT_SMOKE):$(CP)" DslSmoke
$(OUT_SMOKE)/.built: $(SRC_SMOKE) $(DIRS_SMOKE) lib/SHA256SUMS.txt | jars
	rm -rf $(OUT_SMOKE)
	mkdir -p $(OUT_SMOKE)
	$(JAVAC) $(JAVAC_FLAGS) -cp "$(CP)" -processorpath "$(CP)" -d $(OUT_SMOKE) $(SRC_SMOKE)
	touch $(OUT_SMOKE)/.built

# The module runners (graalgo.test.Runner, graalgo.sched.SchedTestRunner)
# are class registries: the top-level `make test-java-fast` /
# `test-java-slow` / `test` run their classes on the right classpaths.
$(OUT_TEST)/.built: $(SRC_TEST) $(SRC_SCENARIO) $(DIRS_TEST) $(DIRS_SCENARIO) $(OUT_MAIN)/.built
	rm -rf $(OUT_TEST)
	mkdir -p $(OUT_TEST)
	@# The scenario language (ADR-0026 §8, a test-only guest) exports interop, so the whole
	@# DSL processor runs over it; over the tests only the language registration runs
	@# (TeardownContextTest's probe language): the DSL processor would reject
	@# conventions/fixtures, which break its rules on purpose. Both registrations write the
	@# language-provider service file: the scenario's lines are kept and appended.
	$(JAVAC) $(JAVAC_FLAGS) -cp "$(RUN_CP)" -processorpath "$(CP)" -d $(OUT_TEST) $(SRC_SCENARIO)
	mv $(OUT_TEST)/$(PROVIDERS) $(OUT_TEST)/providers.scenario
	$(JAVAC) $(JAVAC_FLAGS) -cp "$(OUT_TEST):$(RUN_CP)" -processorpath "$(CP)" \
		-processor com.oracle.truffle.dsl.processor.LanguageRegistrationProcessor \
		-d $(OUT_TEST) $(SRC_TEST)
	cat $(OUT_TEST)/providers.scenario >>$(OUT_TEST)/$(PROVIDERS)
	rm $(OUT_TEST)/providers.scenario
	touch $(OUT_TEST)/.built

# Grep gates (done-gate 5 discipline).
#
# debug-leftover exclusions: SchedulerCore's panic/crash reporting and
# Carriers' fatal-halt messages: printing "panic: ..." on an
# uncaught Go panic is Go parity (gc prints it), and a violated scheduler
# invariant must be LOUD before halting (P1-4: carrier death is
# never silent). TimerHeap's callback-threw message: a throwing timer
# callback must be loud. PinAudit is a reporting tool. DeferPathTrace is
# GG-0071's test hook (the defer-path trace of test/m1a/defer_path.sh, off
# unless enabled).
check: main $(OUT_TEST)/.built
	@echo "== placeholder grep gate =="
	@if grep -rn --include='*.java' -E 'TODO|FIXME|XXX|panic\("not implemented"\)|throw new UnsupportedOperationException\("stub' src/; then \
		echo "PLACEHOLDER GATE FAILED"; exit 1; fi
	@echo "placeholder gate clean"
	@echo "== debug-leftover grep gate (src/main only; launcher output is legitimate) =="
	@if grep -rn --include='*.java' -E 'System\.(out|err)\.println' src/main/ | grep -v 'src/main/java/graalgo/sched/SchedulerCore.java' | grep -v 'src/main/java/graalgo/sched/Carriers.java' | grep -v 'src/main/java/graalgo/runtime/TimerHeap.java' | grep -v 'src/main/java/graalgo/sched/audit/PinAudit.java' | grep -v 'src/main/java/graalgo/go/build/DeferPathTrace.java'; then \
		echo "DEBUG-LEFTOVER GATE FAILED"; exit 1; fi
	@echo "debug-leftover gate clean"
	@echo "== java.net gate (GG-SCHED-0006) =="
	@# java.nio.channels is covered repo-wide below.
	@if grep -rn --include='*.java' 'java\.net\.' src/main/; then \
		echo "NETWORK GATE FAILED: java.net bypassing slot discipline (GG-SCHED-0006)"; exit 1; fi
	@echo "java.net gate clean"
	@echo "== off-heap/NIO/FFM confinement gate (ADR-0002 D3/F3, GG-SCHED-0006; ADR-0009) =="
	@echo "-- java.nio.channels, java.lang.foreign, MemorySegment, Arena, allocateDirect,"
	@echo "-- allocateMemory: forbidden in every backend module EXCEPT the designated"
	@echo "-- syscall-boundary package graalgo.syscall (abi-spike P2, GG-0063/0064);"
	@echo "-- Gate + its test:"
	@echo "-- .github/scripts/{check,test_check}_offheap.py"
	python3 ../../../.github/scripts/test_check_offheap.py
	python3 ../../../.github/scripts/check_offheap.py ../../..
	@echo "== off-heap/barrier gate (ADR-0002 D3/F3) =="
	@echo "-- each pattern guards a way Go references could bypass JVM GC barriers;"
	@echo "-- (off-heap storage/FFM: the confinement gate above)"
	@echo "-- theUnsafe/reflective Unsafe: raw-address access outside barrier discipline"
	@echo "-- sun.misc/jdk.internal imports + fully-qualified sun.misc.Unsafe:"
	@echo "--   unvetted barrier-bypass surface (incl. Class.forName evasion)"
	@# Vetted, no memory access: the jdk.internal.vm imports of Carriers
	@# (Continuation, ContinuationScope: carrier-mode goroutines, ADR-0018;
	@# VMSupport: the launch options, BUG-0361) and of SchedulerCoreTest (the
	@# continuations that step through the wake protocol).
	@if grep -rn --include='*.java' -E 'theUnsafe|import sun\.misc\.|import jdk\.internal|sun\.misc\.Unsafe|Class\.forName\("sun' src/ | grep -v -E '^src/(main/java/graalgo/sched/Carriers|test/java/graalgo/sched/SchedulerCoreTest)\.java:[0-9]+:import jdk\.internal\.vm\.(Continuation|ContinuationScope|VMSupport);$$'; then \
		echo "OFF-HEAP/BARRIER GATE FAILED"; exit 1; fi
	@echo "off-heap/barrier gate clean"
	@echo "== pin-surface grep gate (P2-M7, GG-0057) =="
	@echo "-- no JNI/FFM on goroutine-reachable paths: a native method or an"
	@echo "-- FFM downcall on a goroutine vthread is the only remaining"
	@echo "-- pinning class on JDK 25 (JEP 491 retired synchronized pinning)."
	@echo "-- Any new native/FFM surface must be allowlisted in the PinAudit"
	@echo "-- budget or this gate fails."
	@if grep -rn --include='*.java' -E '^[[:space:]]*(public|private|protected|static|final|synchronized|strictfp|[[:space:]])*native[[:space:]]' src/main/; then \
		echo "PIN-SURFACE GATE FAILED: native method declaration"; exit 1; fi
	@# graalgo.syscall (the designated syscall boundary) is exempt: its FFM
	@# downcalls run on the syscall executor's platform threads, never on a
	@# goroutine vthread (abi-spike P2); PinAudit still audits it at run time.
	@if grep -rn --include='*.java' 'java\.lang\.foreign' src/main/ | grep -v 'src/main/java/graalgo/syscall/'; then \
		echo "PIN-SURFACE GATE FAILED: FFM usage"; exit 1; fi
	@echo "pin-surface gate clean"
	@echo "(the pin-audit smoke is its own gate: \`make pin-smoke\`, the root's test-pin-smoke)"

# Pin-audit smoke (P2-M7, GG-0057; per-push as the root's test-pin-smoke,
# its own gate since 2026-11-25 so that CI's shards can run it beside the
# static gates of `check` instead of after them): the scheduler/runtime
# suite (every class SchedTestRunner registers, fast and slow) in a child
# JVM in thread-per-goroutine mode with jdk.VirtualThreadPinned enabled;
# FAILS on any unexpected pin and on any failing test. It is also the
# per-push thread-mode run of that whole suite (the root's
# test-goroutine-modes relies on it for the Java classes).
pin-smoke: main $(OUT_TEST)/.built
	@echo "== pin-audit smoke (P2-M7, GG-0057) =="
	@echo "-- runs the scheduler/runtime suite in a child JVM with jdk.VirtualThreadPinned"
	@echo "-- enabled; FAILS on any unexpected pin."
	mkdir -p out/test-tmp
	TMPDIR="$(CURDIR)/out/test-tmp" GOTMPDIR="$(CURDIR)/out/test-tmp" \
	$(JAVA) --enable-native-access=ALL-UNNAMED --add-exports java.base/jdk.internal.vm=ALL-UNNAMED -Xss32m \
	-Dpinaudit.test.cp="$(TEST_CP)" \
	-cp "$(RUN_CP)" graalgo.sched.audit.PinAudit \
	> out/test-tmp/pin-smoke.log 2>&1; \
	rc=$$?; tail -40 out/test-tmp/pin-smoke.log; exit $$rc
	@# NB: the tail must cover the whole report + the CHILD_FAIL summary block
	@# PinAudit prints last on a failed tests leg (2026-11-04: the CI failure
	@# named no test because the tail showed only the verdict lines).

# P2-M8 preemption-torture battery (spike 2b F1–F6 on the production path).
# Takes ~10 min.
torture: main $(OUT_TEST)/.built
	bash ../../../tools/torture/run_battery.sh

clean:
	rm -rf out
