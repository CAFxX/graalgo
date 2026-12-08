package main

import (
	"encoding/json"
	"strings"
	"testing"
)

// TestSyntheticBlankInitEvaluated (bug-107): a package-level `var _ = ...`
// initializer in a synthetic package must be evaluated for its side
// effects (Go spec, Package initialization), exactly like the user-package
// path in exportPackageVars. crypto/des relies on it:
//
//	var _ = initFeistelBox()
//
// fills the feistelBox S-box table; dropping the initializer leaves the
// table all zeros and DES encrypts key-independently — every key and both
// DES and 3DES produce the same wrong ciphertext (949a9c9c9f323133 for
// key 12345678 / plaintext hello123). The export must therefore contain a
// side-effect-only globals entry (Obj == -1) whose Init is a call to
// initFeistelBox. This test fails on the pre-fix tree (the synthetic
// var-init pass skipped `_` names entirely) and passes once the blank
// initializer is emitted.
func TestSyntheticBlankInitEvaluated(t *testing.T) {
	prog := `package main

import "crypto/des"

func main() {
	c, err := des.NewCipher([]byte("12345678"))
	if err != nil {
		panic(err)
	}
	dst := make([]byte, 8)
	c.Encrypt(dst, []byte("hello123"))
	_ = dst
}
`
	out, err := ExportFile(writeIfaceProg(t, prog))
	if err != nil {
		t.Fatalf("ExportFile: %v", err)
	}
	var doc struct {
		Globals []struct {
			Obj  int             `json:"obj"`
			Init json.RawMessage `json:"init"`
		} `json:"globals"`
	}
	if err := json.Unmarshal([]byte(out), &doc); err != nil {
		t.Fatalf("decode export JSON: %v", err)
	}
	for _, g := range doc.Globals {
		if g.Obj == -1 && strings.Contains(string(g.Init), "initFeistelBox") {
			return
		}
	}
	t.Fatalf("no side-effect globals entry (obj == -1) calling initFeistelBox; globals: %s", summarizeGlobals(t, out))
}

func summarizeGlobals(t *testing.T, out string) string {
	t.Helper()
	var doc struct {
		Globals []struct {
			Obj  int             `json:"obj"`
			Init json.RawMessage `json:"init"`
		} `json:"globals"`
	}
	if err := json.Unmarshal([]byte(out), &doc); err != nil {
		return "<undecodable>"
	}
	neg := 0
	for _, g := range doc.Globals {
		if g.Obj == -1 {
			neg++
		}
	}
	return "globals=" + itoa(len(doc.Globals)) + " entries, " + itoa(neg) + " obj==-1"
}

func itoa(n int) string {
	if n == 0 {
		return "0"
	}
	var b [20]byte
	i := len(b)
	for n > 0 {
		i--
		b[i] = byte('0' + n%10)
		n /= 10
	}
	return string(b[i:])
}

// TestSyntheticBlankInitTLSExports guards the other blank-var initializer
// in a synthetic package (`var _ = unsafe.Sizeof(0)` in crypto/tls):
// emitting blank initializers must not break exporting a program that
// imports crypto/tls.
func TestSyntheticBlankInitTLSExports(t *testing.T) {
	prog := `package main

import "crypto/tls"

func main() {
	_ = tls.VersionTLS12
}
`
	if _, err := ExportFile(writeIfaceProg(t, prog)); err != nil {
		t.Fatalf("ExportFile (crypto/tls): %v", err)
	}
}
