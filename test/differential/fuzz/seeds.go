// Seed corpora for the native differential fuzz targets (GG-0037(i)).
//
// These tables are the single source of truth for the f.Add seeds:
// fuzz_test.go feeds them to the fuzzer, and seeddump materializes
// them in corpus-file format so replay.py can replay them
// differentially alongside the fuzzer's mutated inputs. Keeping the
// seeds here (not inline in the FuzzXxx functions) is what makes the
// second use possible without duplicating the values.
package fuzz

// SeedsStringsToUpper seeds FuzzStringsToUpper.
var SeedsStringsToUpper = []string{"", "hello", "HELLO", "ß", "ﬁ", "\xff\xfe", "aBc123"}

// SeedsStringsToLower seeds FuzzStringsToLower.
var SeedsStringsToLower = []string{"", "hello", "HELLO", "İ", "Σ", "\xff"}

// SeedsStringsTrimSpace seeds FuzzStringsTrimSpace.
var SeedsStringsTrimSpace = []string{"", "  x  ", "\t\nx\r\n", "\u00a0", "x"}

// SeedsStringsCount seeds FuzzStringsCount (s, substr pairs).
var SeedsStringsCount = [][2]string{{"", ""}, {"hello", "l"}, {"aaa", "aa"}, {"x", ""}}

// SeedsStringsReplaceAll seeds FuzzStringsReplaceAll (s, old, new triples).
var SeedsStringsReplaceAll = [][3]string{{"", "", ""}, {"hello", "l", "L"}, {"aaa", "aa", "b"}}

// SeedsStrconvAtoi seeds FuzzStrconvAtoi.
var SeedsStrconvAtoi = []string{"0", "42", "-42", "  42", "0x2a", "42x", "", "9999999999999999999999"}

// SeedsStrconvItoa seeds FuzzStrconvItoa.
var SeedsStrconvItoa = []int{0, 1, -1, 42, 1 << 62, -1 << 62}

// SeedsBytesToUpper seeds FuzzBytesToUpper.
var SeedsBytesToUpper = [][]byte{{}, []byte("hello"), []byte("HELLO"), {0xff, 0xfe}}
