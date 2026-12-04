package main

import (
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
)

// Ref is one requirement-ID mention found while scanning the repo.
type Ref struct {
	ID   string // requirement ID in GG-XXXX format
	File string // repo-relative path
	Line int    // 1-based
	Text string // trimmed line content
	Kind RefKind
}

type RefKind int

const (
	KindRef RefKind = iota
	KindVerifies
)

func (k RefKind) String() string {
	if k == KindVerifies {
		return "verifies"
	}
	return "ref"
}

var (
	tokenRe    = regexp.MustCompile(`\bGG-(?:` + idBody + `)\b`)
	verifiesRe = regexp.MustCompile(`verifies:\s*(GG-(?:` + idBody + `))`)
	sloppyRe   = regexp.MustCompile(`(?i)\bGG-(?:[A-Z]+-\d+|\d+)\b`)
	fenceRe    = regexp.MustCompile("(?s)```.*?```")
	inlineRe   = regexp.MustCompile("`[^`\n]*`")
	idLineRe   = regexp.MustCompile(`^\s*id\s*:`)
)

// stripMarkdownCode removes fenced code blocks and inline code spans.
// IDs inside them are illustrative (docs examples), not normative, and are
// therefore exempt from lint rule (a). A fenced block is replaced by its
// newlines, so every reported line number still names the file's real line
// (supersede/retire edit the file at those lines).
func stripMarkdownCode(s string) string {
	s = fenceRe.ReplaceAllStringFunc(s, func(block string) string {
		return strings.Repeat("\n", strings.Count(block, "\n"))
	})
	s = inlineRe.ReplaceAllString(s, "")
	return s
}

// worktreesDir is the root-relative directory holding the lane worktrees
// (AGENTS.md §4: <repo>/.worktrees/<lane>, gitignored). Each is another
// checkout of this repo, never part of the tree being linted.
const worktreesDir = ".worktrees"

// scanFiles lists the files lint reads under scanDir. In a git checkout
// (isCheckout) these are the tracked files only: untracked scratch
// (.remember, notes, other checkouts) neither fails a lint nor satisfies it.
// Any other tree (the unit fixtures) is walked.
func scanFiles(c *workCtx) ([]string, error) {
	var files []string
	if isCheckout(c.root) {
		if _, err := os.Stat(c.scanDir); err != nil {
			return nil, nil // as the walk: nothing to scan
		}
		out, err := git(c.scanDir, "ls-files", "-z")
		if err != nil {
			return nil, fmt.Errorf("list tracked files: %w", err)
		}
		for _, rel := range strings.Split(out, "\x00") {
			if rel == "" {
				continue
			}
			path := filepath.Join(c.scanDir, filepath.FromSlash(rel))
			// A tracked symlink or a file deleted but not yet staged has
			// no text of its own.
			if st, err := os.Lstat(path); err == nil && st.Mode().IsRegular() {
				files = append(files, path)
			}
		}
		return files, nil
	}
	err := filepath.WalkDir(c.scanDir, func(path string, d os.DirEntry, err error) error {
		if err != nil {
			return nil // unreadable path: skip, don't fail the scan
		}
		if d.IsDir() {
			if d.Name() == ".git" {
				return filepath.SkipDir
			}
			if path == filepath.Join(c.root, worktreesDir) {
				return filepath.SkipDir // other checkouts: each lints itself
			}
			return nil
		}
		files = append(files, path)
		return nil
	})
	return files, err
}

// isCheckout reports whether root is a git checkout: .git is a directory with
// a HEAD, or a linked worktree's pointer file.
func isCheckout(root string) bool {
	st, err := os.Lstat(filepath.Join(root, ".git"))
	if err != nil {
		return false
	}
	if !st.IsDir() {
		return true
	}
	_, err = os.Lstat(filepath.Join(root, ".git", "HEAD"))
	return err == nil
}

// verifiesSource reports whether a `verifies:` annotation in rel (a
// root-relative path) can stand for a verification: only source and test
// code can. Prose never does — a requirement's own record and history, the
// docs (the archive's source snapshots included) — and neither do this
// tool's fixtures.
func (c *workCtx) verifiesSource(rel string) bool {
	slash := filepath.ToSlash(rel)
	for _, prefix := range []string{"docs/", "tools/req/"} {
		if strings.HasPrefix(slash, prefix) {
			return false
		}
	}
	if c.historicalRef(rel) {
		return false
	}
	base := filepath.Base(rel)
	if base == "Makefile" {
		return true
	}
	switch filepath.Ext(base) {
	case ".go", ".java", ".py", ".sh", ".mk":
		return true
	}
	return false
}

// scanAll reads scanDir's files (scanFiles) and returns every
// requirement-ID mention. ownIDLines suppresses the self-identifying `id:`
// line of requirement files.
func scanAll(c *workCtx) ([]Ref, []string, error) {
	var refs []Ref
	var fmts []string
	files, err := scanFiles(c)
	if err != nil {
		return nil, nil, err
	}
	for _, path := range files {
		name := filepath.Base(path)
		if path == filepath.Join(c.reqDir, textSumFile) {
			continue // the locked-text manifest lists ids; it cites none
		}
		rel, err := filepath.Rel(c.root, path)
		if err != nil {
			rel = path
		}
		data, err := os.ReadFile(path)
		if err != nil {
			continue
		}
		if bytes.IndexByte(data, 0) >= 0 {
			continue // binary file
		}
		text := string(data)
		if strings.HasSuffix(strings.ToLower(path), ".md") {
			text = stripMarkdownCode(text)
		}
		ownID := ""
		if filepath.Dir(path) == c.reqDir {
			if m := yamlNameRe.FindStringSubmatch(filepath.Base(path)); m != nil {
				ownID = m[1]
			}
		}
		verifiesAt := map[int]string{} // line -> id for verifies: annotations
		for i, line := range strings.Split(text, "\n") {
			for _, m := range verifiesRe.FindAllStringSubmatch(line, -1) {
				verifiesAt[i+1] = m[1]
			}
		}
		// In *_test.go files only `verifies: GG-XXXX` annotations are
		// meaningful references: test sources deliberately contain
		// fake/invalid IDs inside fixtures and string literals. Plain
		// refs and format checks are skipped there; verifies refs still
		// count (rule: every active requirement needs ≥1 verifies:).
		testOnly := strings.HasSuffix(name, "_test.go")
		credits := c.verifiesSource(rel)
		for i, line := range strings.Split(text, "\n") {
			ln := i + 1
			if ownID != "" && idLineRe.MatchString(line) && strings.Contains(line, ownID) {
				continue // the record's own `id:` line is not a reference
			}
			for _, tok := range tokenRe.FindAllString(line, -1) {
				kind := KindRef
				if credits && verifiesAt[ln] == tok {
					kind = KindVerifies
				}
				if testOnly && kind != KindVerifies {
					continue
				}
				refs = append(refs, Ref{ID: tok, File: rel, Line: ln, Text: strings.TrimSpace(line), Kind: kind})
			}
			if testOnly {
				continue
			}
			for _, tok := range sloppyRe.FindAllString(line, -1) {
				if !idPattern.MatchString(tok) {
					fmts = append(fmts, rel+":"+itoa(ln)+": non-canonical requirement id "+tok)
				}
			}
		}
	}
	sort.Slice(refs, func(i, j int) bool {
		if refs[i].File != refs[j].File {
			return refs[i].File < refs[j].File
		}
		return refs[i].Line < refs[j].Line
	})
	return refs, fmts, nil
}

func itoa(n int) string { return strconv.Itoa(n) }
