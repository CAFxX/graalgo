// Command seeddump materializes the f.Add seed corpora (seeds.go) as
// Go fuzz corpus files: <out>/FuzzXxx/seed-NNNN, in the same
// "go test fuzz v1" format the fuzzer writes to its cache and to
// testdata/fuzz on failure.
//
// Why: `go test -fuzz` keeps mutated inputs in the fuzz cache and
// never writes the f.Add seeds anywhere replay.py can read them, so
// without this dump the differential replay sees neither the seeds
// nor (unless the cache dir is pointed at a known location) the
// mutations. run_fuzz_native.sh runs seeddump, points
// -test.fuzzcachedir at a known directory, and hands both to
// replay.py, which fails loud if the materialized corpus drops
// below the seed floor or contains no mutated input.
//
// Usage: seeddump --out DIR
package main

import (
	"flag"
	"fmt"
	"os"
	"path/filepath"

	"diffharness/fuzz"
)

// corpusLine renders one argument in corpus-file syntax, matching
// what the testing package writes (strconv.Quote semantics via %q).
func corpusLine(arg any) (string, error) {
	switch v := arg.(type) {
	case string:
		return fmt.Sprintf("string(%q)", v), nil
	case []byte:
		return fmt.Sprintf("[]byte(%q)", v), nil
	case int:
		return fmt.Sprintf("int(%d)", v), nil
	default:
		return "", fmt.Errorf("unsupported seed arg type %T", arg)
	}
}

// seedSets maps each fuzz target to its seed argument tuples. The
// values come from seeds.go — the same tables fuzz_test.go feeds to
// f.Add — so the replayed seeds cannot drift from the fuzzed seeds.
func seedSets() map[string][][]any {
	sets := map[string][][]any{}
	addStrings := func(target string, seeds []string) {
		for _, s := range seeds {
			sets[target] = append(sets[target], []any{s})
		}
	}
	addStrings("FuzzStringsToUpper", fuzz.SeedsStringsToUpper)
	addStrings("FuzzStringsToLower", fuzz.SeedsStringsToLower)
	addStrings("FuzzStringsTrimSpace", fuzz.SeedsStringsTrimSpace)
	addStrings("FuzzStrconvAtoi", fuzz.SeedsStrconvAtoi)
	for _, p := range fuzz.SeedsStringsCount {
		sets["FuzzStringsCount"] = append(sets["FuzzStringsCount"], []any{p[0], p[1]})
	}
	for _, p := range fuzz.SeedsStringsReplaceAll {
		sets["FuzzStringsReplaceAll"] = append(sets["FuzzStringsReplaceAll"], []any{p[0], p[1], p[2]})
	}
	for _, n := range fuzz.SeedsStrconvItoa {
		sets["FuzzStrconvItoa"] = append(sets["FuzzStrconvItoa"], []any{n})
	}
	for _, b := range fuzz.SeedsBytesToUpper {
		sets["FuzzBytesToUpper"] = append(sets["FuzzBytesToUpper"], []any{b})
	}
	return sets
}

func run(out string) error {
	total := 0
	for target, seeds := range seedSets() {
		if len(seeds) == 0 {
			return fmt.Errorf("%s: no seeds", target)
		}
		dir := filepath.Join(out, target)
		if err := os.MkdirAll(dir, 0o755); err != nil {
			return err
		}
		for i, args := range seeds {
			body := "go test fuzz v1\n"
			for _, arg := range args {
				line, err := corpusLine(arg)
				if err != nil {
					return fmt.Errorf("%s seed %d: %w", target, i, err)
				}
				body += line + "\n"
			}
			path := filepath.Join(dir, fmt.Sprintf("seed-%04d", i))
			if err := os.WriteFile(path, []byte(body), 0o644); err != nil {
				return err
			}
		}
		fmt.Printf("%s: %d seeds\n", target, len(seeds))
		total += len(seeds)
	}
	fmt.Printf("seeddump: %d seeds in %s\n", total, out)
	return nil
}

func main() {
	out := flag.String("out", "", "output directory for seed corpus files")
	flag.Parse()
	if *out == "" {
		fmt.Fprintln(os.Stderr, "seeddump: --out is required")
		os.Exit(2)
	}
	if err := run(*out); err != nil {
		fmt.Fprintln(os.Stderr, "seeddump:", err)
		os.Exit(1)
	}
}
