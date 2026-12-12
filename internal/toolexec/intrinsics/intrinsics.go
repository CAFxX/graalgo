// Package intrinsics is the intrinsic registry of the graalgo backend
// (docs/arch/toolexec-design.md D9, §5.3): the table of Go symbols that
// are implemented in Java. registry.txt is the single source of truth; this
// package parses it for the linker (package link) and generates the Java
// dispatch table from it (`go generate ./intrinsics`), and a test fails
// when the checked-in Java file is stale.
package intrinsics

//go:generate go run ./gen

import (
	"crypto/sha256"
	_ "embed"
	"fmt"
	"regexp"
	"slices"
	"sort"
	"strconv"
	"strings"
)

//go:embed registry.txt
var registryText string

// Entry is one registered symbol.
type Entry struct {
	// Symbol is gc's symbol name: import path "." name.
	Symbol string
	// Class is the Java class (package graalgo.go.intrinsics) whose static
	// method implements the symbol.
	Class string
	// Sig is the canonical type key of the function type.
	Sig string
	// Replace: the symbol has a Go body that the intrinsic takes the place
	// of (gc's compiler intrinsics).
	Replace bool
	// Method: the symbol is a method; Sig is its type without the receiver,
	// and the Java method takes the receiver before the arguments.
	Method bool
	// Temporary is the bug id (docs/dev/bugs.md) of an entry marked
	// `# TEMPORARY (BUG-NNNN)`: a stop-gap that bug retires. Not part of
	// the registry hash.
	Temporary string
	// Capability is the capability a program that reaches the entry needs
	// from its standalone launch (one of Capabilities), or "" (ADR-0026 §2:
	// the launcher grants access and adds guest jars by capability, never
	// by package name).
	Capability string
	// Sized: the entry's work grows with an operand (a length, a size), so
	// its root polls at entry (`+sized`; performance.md §8.13). An inlined
	// Go wrapper does not poll, and the loop that calls it charges the call
	// as one, so without this a strip of calls would run unpolled.
	Sized bool
}

// Capabilities are the capabilities an entry may carry, sorted:
// `polyglot` (the embedder's polyglot bindings and guest languages,
// graalgo/polyglot) and `java` (host class lookup and host access,
// graalgo/java). graalgo.launcher.GoPolyglot grants each; a test there holds
// it to the generated IntrinsicTable.CAPABILITIES.
var Capabilities = []string{"java", "polyglot"}

// temporaryRE is the marker of a temporary entry in a trailing comment.
var temporaryRE = regexp.MustCompile(`^\s*TEMPORARY \((BUG-[0-9]{4})\)\s*$`)

// temporaryAnyRE finds a marker anywhere in a comment.
var temporaryAnyRE = regexp.MustCompile(`TEMPORARY \(BUG-[0-9]{4}\)`)

// Table is a parsed registry.
type Table struct {
	Version int
	// Hash identifies the registry content (the first 8 bytes of SHA-256
	// over the canonical form of the entries).
	Hash    [8]byte
	Entries []Entry // sorted by symbol
	bySym   map[string]int
}

// Registry is the registry compiled into this binary.
var Registry = mustParse(registryText)

func mustParse(text string) *Table {
	t, err := Parse(text)
	if err != nil {
		panic(err)
	}
	return t
}

// Lookup returns the entry registered under symbol.
func (t *Table) Lookup(symbol string) (Entry, bool) {
	i, ok := t.bySym[symbol]
	if !ok {
		return Entry{}, false
	}
	return t.Entries[i], true
}

// Parse parses a registry file.
func Parse(text string) (*Table, error) {
	t := &Table{bySym: map[string]int{}}
	methods := map[string]string{}
	for i, line := range strings.Split(text, "\n") {
		comment := ""
		if j := strings.IndexByte(line, '#'); j >= 0 {
			line, comment = line[:j], line[j+1:]
		}
		f := strings.Fields(line)
		fail := func(format string, a ...any) error {
			return fmt.Errorf("registry.txt:%d: %s", i+1, fmt.Sprintf(format, a...))
		}
		if len(f) == 0 {
			if temporaryAnyRE.MatchString(comment) {
				return nil, fail("TEMPORARY marker on a line without a declaration")
			}
			continue
		}
		temporary := ""
		if m := temporaryRE.FindStringSubmatch(comment); m != nil {
			temporary = m[1]
		} else if strings.Contains(comment, "TEMPORARY") {
			return nil, fail("malformed marker %q: want `# TEMPORARY (BUG-NNNN)` as the whole trailing comment", strings.TrimSpace(comment))
		}
		switch f[0] {
		case "version":
			if len(f) != 2 || t.Version != 0 {
				return nil, fail("want exactly one `version N`")
			}
			v, err := strconv.Atoi(f[1])
			if err != nil || v < 1 {
				return nil, fail("bad version %q", f[1])
			}
			t.Version = v
		case "intrinsic", "replace", "method":
			capability := ""
			if last := f[len(f)-1]; strings.HasPrefix(last, "@") {
				capability, f = last[1:], f[:len(f)-1]
				if !slices.Contains(Capabilities, capability) {
					return nil, fail("unknown capability @%s (known: %s)", capability, strings.Join(Capabilities, ", "))
				}
				if f[0] == "replace" {
					return nil, fail("a replace entry takes the place of a Go body any program may link: it carries no capability")
				}
				if f[0] == "method" {
					// The link grants the capabilities of the entries the program
					// reaches; reflection can call a method the reachability pass
					// does not see, so its grant would be missing.
					return nil, fail("a method entry carries no capability: reflection reaches methods the link does not")
				}
			}
			sized := false
			if last := f[len(f)-1]; strings.HasPrefix(last, "+") {
				if last != "+sized" {
					return nil, fail("unknown attribute %s (known: +sized)", last)
				}
				sized, f = true, f[:len(f)-1]
			}
			if len(f) < 4 || slices.ContainsFunc(f[3:], func(s string) bool { return strings.ContainsAny(s[:1], "+@") }) {
				return nil, fail("want `%s SYMBOL CLASS SIGNATURE [+sized] [@CAPABILITY]`", f[0])
			}
			e := Entry{Symbol: f[1], Class: f[2], Sig: strings.Join(f[3:], " "), Replace: f[0] == "replace", Method: f[0] == "method",
				Temporary: temporary, Capability: capability, Sized: sized}
			if !strings.Contains(e.Symbol, ".") {
				return nil, fail("symbol %q has no package", e.Symbol)
			}
			if !isJavaIdent(e.Class) {
				return nil, fail("class %q is not a Java identifier", e.Class)
			}
			if _, _, err := SplitSig(e.Sig); err != nil {
				return nil, fail("%v", err)
			}
			if _, dup := t.bySym[e.Symbol]; dup {
				return nil, fail("symbol %s registered twice", e.Symbol)
			}
			m := e.Class + "." + MethodName(e.Symbol)
			if other, dup := methods[m]; dup {
				return nil, fail("symbols %s and %s map to the same Java method %s", other, e.Symbol, m)
			}
			methods[m] = e.Symbol
			t.bySym[e.Symbol] = -1
			t.Entries = append(t.Entries, e)
		default:
			return nil, fail("unknown declaration %q", f[0])
		}
		if temporary != "" && f[0] == "version" {
			return nil, fail("TEMPORARY marker on the version line")
		}
	}
	if t.Version == 0 {
		return nil, fmt.Errorf("registry.txt: no version")
	}
	sort.Slice(t.Entries, func(i, j int) bool { return t.Entries[i].Symbol < t.Entries[j].Symbol })
	h := sha256.New()
	fmt.Fprintf(h, "version %d\n", t.Version)
	for i, e := range t.Entries {
		t.bySym[e.Symbol] = i
		fmt.Fprintf(h, "%q %q %q %v %v %q %v\n", e.Symbol, e.Class, e.Sig, e.Replace, e.Method, e.Capability, e.Sized)
	}
	copy(t.Hash[:], h.Sum(nil))
	return t, nil
}

func isJavaIdent(s string) bool {
	if s == "" {
		return false
	}
	for i, r := range s {
		letter := r == '_' || 'a' <= r && r <= 'z' || 'A' <= r && r <= 'Z'
		if !letter && (i == 0 || r < '0' || r > '9') {
			return false
		}
	}
	return true
}

// MethodName is the Java method implementing symbol: every character
// outside [A-Za-z0-9] becomes '_'.
func MethodName(symbol string) string {
	b := []byte(symbol)
	for i, c := range b {
		if !('a' <= c && c <= 'z' || 'A' <= c && c <= 'Z' || '0' <= c && c <= '9') {
			b[i] = '_'
		}
	}
	return string(b)
}

// SplitSig splits a function type key "func(P, ...) R" or
// "func(P, ...) (R, ...)" into its parameter and result type keys.
func SplitSig(sig string) (params, results []string, err error) {
	rest, ok := strings.CutPrefix(sig, "func(")
	if !ok {
		return nil, nil, fmt.Errorf("signature %q is not a function type key", sig)
	}
	end := matching(rest)
	if end < 0 {
		return nil, nil, fmt.Errorf("signature %q: unbalanced parentheses", sig)
	}
	params = splitList(rest[:end])
	res := strings.TrimSpace(rest[end+1:])
	switch {
	case res == "":
	case strings.HasPrefix(res, "(") && matching(res[1:]) == len(res)-2:
		results = splitList(res[1 : len(res)-1])
	default:
		results = []string{res}
	}
	return params, results, nil
}

// matching returns the index in s of the ')' that closes a parenthesis
// opened just before s, or -1.
func matching(s string) int {
	depth := 0
	for i, c := range s {
		switch c {
		case '(', '[', '{':
			depth++
		case ')', ']', '}':
			if depth == 0 {
				if c == ')' {
					return i
				}
				return -1
			}
			depth--
		}
	}
	return -1
}

// splitList splits a comma-separated list of type keys at nesting depth 0.
func splitList(s string) []string {
	if strings.TrimSpace(s) == "" {
		return nil
	}
	var out []string
	depth, start := 0, 0
	for i, c := range s {
		switch c {
		case '(', '[', '{':
			depth++
		case ')', ']', '}':
			depth--
		case ',':
			if depth == 0 {
				out = append(out, strings.TrimSpace(s[start:i]))
				start = i + 1
			}
		}
	}
	return append(out, strings.TrimSpace(s[start:]))
}
