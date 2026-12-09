# test/lib/toolexec.sh — the graalgo -toolexec toolchain for test scripts
# (sourced after test/lib/infra.sh; docs/arch/toolexec-design.md §2, §5.1).
#
#   toolexec_setup   after infra_setup_go and infra_mktemp: builds
#                    graalgo-tool, graalgo-stub and graalgo-goroot with the
#                    tracked gc toolchain into $TMP/bin and writes the
#                    `go build -overlay` file that applies graalgo's
#                    standard-library fork (stdlib/) to the toolchain's
#                    GOROOT. Sets TOOLEXEC_TOOL, TOOLEXEC_STUB and
#                    TOOLEXEC_OVERLAY. Last, jvm_cds_setup
#                    (test/lib/jvmcds.sh): the runner's JVMs map a
#                    class-data-sharing archive of the truffle classes.
#   toolexec_build <out> <runner> [build flags...]
#                    `go build` of the package in the current directory
#                    through graalgo-tool with the fork applied; the linked
#                    program runs on <runner>.
#   toolexec_build_files <out> <runner> <file.go>...
#                    the same for the named files (a command-line-arguments
#                    package: what `go build file.go` builds for gc, so
#                    file paths in tracebacks are the sources' own).
#   toolexec_test <runner> <go test args...>
#                    `go test -count=1` in the current directory through
#                    graalgo-tool with the fork applied; test binaries run on
#                    <runner>. Uncached: a test binary runs <runner>'s
#                    classes, which cmd/go's result cache does not see
#                    (BUG-0210).
#   toolexec_test_cached <runner> <go test args...>
#                    the same under cmd/go's result cache, for the case that
#                    tests the cache itself.
#                    All build with `-tags=purego,graalgo`, as the product
#                    launcher does (ADR-0010 DV3, ADR-0026 D8): the gates
#                    test the files the product compiles (std crypto's
#                    pure-Go code, not its assembly; a program's
#                    `//go:build graalgo` files). A caller's own -tags must
#                    include both (the last -tags flag wins).
#
# A build through graalgo-tool without the fork fails at link: the upstream
# runtime's assembly has no intrinsics (design §5.3).

toolexec_setup() {
    local root="$GRAALGO_ROOT" stub_id
    stub_id="GRAALGO-STUB-BUILDID/GRAALGO-STUB-BUILDID/GRAALGO-STUB-BUILDID/GRAALGO-STUB-BUILDID"
    mkdir -p "$TMP/bin" "$TMP/gotmp" "$TMP/fork"
    export GOTMPDIR="$TMP/gotmp" GOFLAGS= CGO_ENABLED=0 GOTOOLCHAIN=local
    TOOLEXEC_TOOL="$TMP/bin/graalgo-tool"
    TOOLEXEC_STUB="$TMP/bin/graalgo-stub"
    TOOLEXEC_OVERLAY="$TMP/fork/overlay.json"
    ( cd "$root/internal/toolexec" \
        && "$GO" build -o "$TOOLEXEC_TOOL" ./cmd/graalgo-tool \
        && "$GO" build -ldflags="-buildid=$stub_id" -o "$TOOLEXEC_STUB" ./cmd/graalgo-stub \
        && "$GO" build -o "$TMP/bin/graalgo-goroot" ./cmd/graalgo-goroot ) \
        || infra_die "cannot build graalgo-tool / graalgo-stub / graalgo-goroot"
    "$TMP/bin/graalgo-goroot" -stdlib "$root/stdlib" -upstream "$("$GO" env GOROOT)" \
        -overlay "$TOOLEXEC_OVERLAY" -work "$TMP/fork/work" \
        || infra_die "cannot apply the standard-library fork (stdlib/)"
    # shellcheck source=jvmcds.sh
    . "$root/test/lib/jvmcds.sh"
    GRAALVM_HOME="${GRAALVM_HOME:-$HOME/tools/graalvm-jdk-25}"
    jvm_cds_setup bundle "$root/internal/backend/graalgo-bundle-run"
}

toolexec_build() {
    GRAALGO_STUB="$TOOLEXEC_STUB" GRAALGO_RUNNER="$2" \
        "$GO" build -overlay "$TOOLEXEC_OVERLAY" -toolexec "$TOOLEXEC_TOOL" -tags=purego,graalgo "${@:3}" -o "$1" .
}

toolexec_build_files() {
    GRAALGO_STUB="$TOOLEXEC_STUB" GRAALGO_RUNNER="$2" \
        "$GO" build -overlay "$TOOLEXEC_OVERLAY" -toolexec "$TOOLEXEC_TOOL" -tags=purego,graalgo -o "$1" "${@:3}"
}

toolexec_test() {
    toolexec_test_cached "$1" -count=1 "${@:2}"
}

toolexec_test_cached() {
    # go-test-cache: the flag is the caller's, and check_go_test_cache.py holds every call of this function to it
    GRAALGO_STUB="$TOOLEXEC_STUB" GRAALGO_RUNNER="$1" \
        timeout "${TOOLEXEC_TEST_TIMEOUT:-600}" "$GO" test -overlay "$TOOLEXEC_OVERLAY" -toolexec "$TOOLEXEC_TOOL" -tags=purego,graalgo "${@:2}"
}
