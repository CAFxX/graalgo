package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
)

// Refusal sentinels — tests match these with errors.Is.
var (
	ErrTargetExists    = errors.New("target directory already exists and is non-empty (use --force)")
	ErrVersionMismatch = errors.New("GOROOT version differs from pinned version (use --allow-version-drift)")
)

var goVersionRe = regexp.MustCompile(`^go\d+\.\d+(\.\d+)?$`)

// manifestVersion is bumped whenever the on-disk manifest schema changes.
const manifestVersion = 1

// fileEntry is one vendored file: path relative to the tree root.
type fileEntry struct {
	Path   string `json:"path"`
	SHA256 string `json:"sha256"`
	Size   int64  `json:"size"`
	Mode   uint32 `json:"mode"` // permission bits (e.g. 0644 == 420)
}

// manifest is the in-repo provenance record. It is byte-deterministic:
// no timestamps, sorted entries, fixed JSON encoding — so two vendor
// runs over identical sources on the SAME MACHINE produce byte-identical
// manifests. (The manifest embeds absolute machine paths -- sourceGoroot
// and targetDir -- so cross-machine runs differ in exactly those fields;
// determinism is a same-machine property.)
type manifest struct {
	ManifestVersion int         `json:"manifestVersion"`
	GoVersion       string      `json:"goVersion"`
	SourceGoroot    string      `json:"sourceGoroot"`
	TargetDir       string      `json:"targetDir"`
	VersionDrift    bool        `json:"versionDrift"`
	Files           []fileEntry `json:"files"`
}

type vendorOptions struct {
	Goroot            string // GOROOT; "" => `go env GOROOT`
	Target            string // vendored tree dir; "" => $HOME/workspace/graalgo-stdlib/<ver>/
	ManifestPath      string // in-repo manifest; "" => <repo>/phases/phase3/stdlib-fork/vendor-manifest.json
	PinPath           string // in-repo pin; "" => <repo>/.../stdlib-fork/pinned-version.txt
	Repo              string // explicit repo root; "" => discover from CWD
	Force             bool
	AllowVersionDrift bool
}

// vendorTree copies $Goroot/src into Target and writes the manifest and pin.
// It returns sentinel errors ErrTargetExists / ErrVersionMismatch on the
// two refusal paths.
func vendorTree(o vendorOptions, log io.Writer) error {
	goroot, err := resolveGoroot(o.Goroot)
	if err != nil {
		return err
	}
	version, err := readGoVersion(goroot)
	if err != nil {
		return err
	}

	repo, manifestPath, pinPath, err := o.resolveRepoPaths()
	if err != nil {
		return err
	}
	_ = repo

	pin, pinExists, err := readPin(pinPath)
	if err != nil {
		return err
	}
	if pinExists && pin != version && !o.AllowVersionDrift {
		return fmt.Errorf("%w: source is %s, pinned is %s",
			ErrVersionMismatch, version, pin)
	}

	target := o.Target
	if target == "" {
		home, err := os.UserHomeDir()
		if err != nil {
			return fmt.Errorf("cannot determine home dir for default target: %w", err)
		}
		target = filepath.Join(home, "workspace", "graalgo-stdlib", version)
	}
	target = expandHome(target)
	target, err = filepath.Abs(target)
	if err != nil {
		return err
	}

	if !o.Force {
		nonEmpty, err := dirNonEmpty(target)
		if err != nil {
			return err
		}
		if nonEmpty {
			return fmt.Errorf("%w: %s", ErrTargetExists, target)
		}
	}

	srcDir := filepath.Join(goroot, "src")
	if st, err := os.Stat(srcDir); err != nil || !st.IsDir() {
		return fmt.Errorf("source tree %q is not a directory", srcDir)
	}

	// Validate the source tree before any destructive step: the
	// symlink / non-regular-file refusals used to live only in
	// copyTree, i.e. after the --force clean, so a refused run
	// destroyed the old target and left a partial tree behind a stale
	// manifest (F1, review 2026-12-08). Pre-walking makes every
	// refusal happen before the clean (and, without --force, before
	// any partial copy). Mid-copy / manifest-write IO failures after
	// a successful clean remain inherently unfixable.
	if err := validateSourceTree(srcDir); err != nil {
		return err
	}

	if o.Force {
		// --force re-vendor must start from an empty target: overlaying
		// the new tree on the old one leaves stale files from the older
		// version behind, and verifyTree then flags them EXTRA -- the
		// tree fails its own verify immediately after a --force run
		// (M-P1-03). Clean only after every refusal check above has
		// passed, so a refused run never destroys the existing tree.
		if err := checkForceCleanSafe(target, srcDir, manifestPath, pinPath); err != nil {
			return err
		}
		if err := cleanTargetContents(target); err != nil {
			return err
		}
	}

	entries, totalBytes, err := copyTree(srcDir, target, log)
	if err != nil {
		return err
	}

	m := manifest{
		ManifestVersion: manifestVersion,
		GoVersion:       version,
		SourceGoroot:    goroot,
		TargetDir:       target,
		VersionDrift:    o.AllowVersionDrift && pinExists && pin != version,
		Files:           entries,
	}
	if err := writeManifest(manifestPath, &m); err != nil {
		return err
	}

	if !pinExists {
		if err := writePin(pinPath, version); err != nil {
			return err
		}
		fmt.Fprintf(log, "pinned new Go version %s -> %s\n", version, pinPath)
	} else if pin != version {
		fmt.Fprintf(log, "warning: vendored %s under --allow-version-drift; pin stays %s (update it deliberately per VENDORING.md)\n", version, pin)
	}

	fmt.Fprintf(log, "vendored %s (%d files, %d bytes) -> %s\n", version, len(entries), totalBytes, target)
	fmt.Fprintf(log, "manifest: %s\n", manifestPath)
	return nil
}

// resolveRepoPaths fills in manifest/pin paths. Explicitly-passed paths
// win; otherwise the repo root is discovered (from --repo or CWD) and the
// in-repo defaults apply.
func (o vendorOptions) resolveRepoPaths() (repo, manifestPath, pinPath string, err error) {
	manifestPath, pinPath = o.ManifestPath, o.PinPath
	if manifestPath != "" && pinPath != "" {
		return "", manifestPath, pinPath, nil
	}
	repo = o.Repo
	if repo == "" {
		cwd, err := os.Getwd()
		if err != nil {
			return "", "", "", err
		}
		repo, err = repoRoot(cwd)
		if err != nil {
			return "", "", "", err
		}
	}
	if manifestPath == "" {
		manifestPath = defaultManifestPath(repo)
	}
	if pinPath == "" {
		pinPath = defaultPinPath(repo)
	}
	return repo, manifestPath, pinPath, nil
}

// resolveGoroot returns the flag value or the toolchain's `go env GOROOT`.
func resolveGoroot(flagVal string) (string, error) {
	if flagVal != "" {
		return filepath.Abs(expandHome(flagVal))
	}
	goroot, err := goEnv("GOROOT")
	if err != nil {
		return "", err
	}
	goroot = strings.TrimSpace(goroot)
	if goroot == "" {
		return "", errors.New("`go env GOROOT` returned empty; pass --goroot explicitly")
	}
	return goroot, nil
}

// readGoVersion reads the first line of $GOROOT/VERSION (e.g. "go1.27.1").
func readGoVersion(goroot string) (string, error) {
	raw, err := os.ReadFile(filepath.Join(goroot, "VERSION"))
	if err != nil {
		return "", fmt.Errorf("cannot read %s/VERSION: %w", goroot, err)
	}
	ver := strings.TrimSpace(strings.SplitN(string(raw), "\n", 2)[0])
	if !goVersionRe.MatchString(ver) {
		return "", fmt.Errorf("malformed Go version %q in %s/VERSION", ver, goroot)
	}
	return ver, nil
}

// readPin reads the pinned version; ok=false when the pin file is absent
// (first vendor run — the pin is created then).
func readPin(pinPath string) (pin string, ok bool, err error) {
	raw, err := os.ReadFile(pinPath)
	if errors.Is(err, fs.ErrNotExist) {
		return "", false, nil
	}
	if err != nil {
		return "", false, err
	}
	pin = strings.TrimSpace(string(raw))
	if !goVersionRe.MatchString(pin) {
		return "", false, fmt.Errorf("malformed pinned version %q in %s", pin, pinPath)
	}
	return pin, true, nil
}

func writePin(pinPath, version string) error {
	if err := os.MkdirAll(filepath.Dir(pinPath), 0o755); err != nil {
		return err
	}
	return os.WriteFile(pinPath, []byte(version+"\n"), 0o644)
}

// dirNonEmpty reports whether dir exists and contains at least one entry.
func dirNonEmpty(dir string) (bool, error) {
	f, err := os.Open(dir)
	if errors.Is(err, fs.ErrNotExist) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	defer f.Close()
	_, err = f.Readdirnames(1)
	if errors.Is(err, io.EOF) {
		return false, nil
	}
	return err == nil, err
}

// checkForceCleanSafe refuses a --force clean that would destroy
// anything other than a previous vendored tree: the filesystem root,
// the source tree (target equal to, inside, or an ancestor of srcDir),
// or the manifest/pin provenance files (inside the target).
func checkForceCleanSafe(target, srcDir, manifestPath, pinPath string) error {
	target = resolvedPath(target)
	if target == filepath.Dir(target) {
		return fmt.Errorf("refusing --force vendor into filesystem root %q", target)
	}
	srcDir = resolvedPath(srcDir)
	if pathWithin(target, srcDir) || pathWithin(srcDir, target) {
		return fmt.Errorf("refusing --force vendor: target %q overlaps source tree %q", target, srcDir)
	}
	for _, p := range []string{manifestPath, pinPath} {
		if p != "" && pathWithin(target, resolvedPath(p)) {
			return fmt.Errorf("refusing --force vendor: %q is inside target %q and would be deleted", p, target)
		}
	}
	return nil
}

// resolvedPath returns the absolute, symlink-resolved form of path.
// For a path that does not exist yet, the nearest existing ancestor is
// resolved and the remainder appended, so containment checks still see
// through symlinked parents.
func resolvedPath(path string) string {
	abs, err := filepath.Abs(path)
	if err != nil {
		return filepath.Clean(path)
	}
	rest := ""
	for {
		if resolved, err := filepath.EvalSymlinks(abs); err == nil {
			return filepath.Join(resolved, rest)
		}
		parent := filepath.Dir(abs)
		if parent == abs {
			return filepath.Join(abs, rest)
		}
		rest = filepath.Join(filepath.Base(abs), rest)
		abs = parent
	}
}

// pathWithin reports whether child is parent itself or inside parent.
// Both must already be absolute and cleaned (see resolvedPath).
func pathWithin(parent, child string) bool {
	rel, err := filepath.Rel(parent, child)
	if err != nil {
		return false
	}
	return rel == "." || (rel != ".." && !strings.HasPrefix(rel, ".."+string(filepath.Separator)))
}

// cleanTargetContents removes every entry inside target, leaving the
// (possibly not yet existing) target directory itself in place. Only
// direct children are removed, so a symlink inside the target is
// unlinked, never followed -- nothing outside target is touched.
func cleanTargetContents(target string) error {
	entries, err := os.ReadDir(target)
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	if err != nil {
		return fmt.Errorf("cannot clean --force target %q: %w", target, err)
	}
	for _, e := range entries {
		if err := os.RemoveAll(filepath.Join(target, e.Name())); err != nil {
			return fmt.Errorf("cannot remove stale %q from --force target: %w", e.Name(), err)
		}
	}
	return nil
}

// validateSourceTree pre-walks src and refuses anything copyTree would
// refuse -- symlinks and non-regular files -- without copying anything.
// vendorTree runs it before the --force clean so a refused run never
// destroys the existing target. The extra walk only stats entries;
// copyTree still hashes every file, and re-checks each entry as it
// copies (the source could change between the two walks).
func validateSourceTree(src string) error {
	return filepath.WalkDir(src, func(path string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		rel, err := filepath.Rel(src, path)
		if err != nil {
			return err
		}
		if rel == "." {
			return nil
		}
		info, err := d.Info()
		if err != nil {
			return err
		}
		switch {
		case d.IsDir():
			return nil
		case info.Mode()&fs.ModeSymlink != 0:
			return fmt.Errorf("refusing to vendor symlink %q (source tree must be plain files)", rel)
		case info.Mode().IsRegular():
			return nil
		default:
			return fmt.Errorf("refusing to vendor non-regular file %q (mode %v)", rel, info.Mode())
		}
	})
}

// copyTree copies src into dst (creating dst), hashing every regular file.
// It returns the sorted manifest entries and total byte count.
func copyTree(src, dst string, log io.Writer) ([]fileEntry, int64, error) {
	if err := os.MkdirAll(dst, 0o755); err != nil {
		return nil, 0, err
	}
	var entries []fileEntry
	var total int64
	var count int
	walkErr := filepath.WalkDir(src, func(path string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		rel, err := filepath.Rel(src, path)
		if err != nil {
			return err
		}
		if rel == "." {
			return nil
		}
		dstPath := filepath.Join(dst, rel)
		info, err := d.Info()
		if err != nil {
			return err
		}
		switch {
		case d.IsDir():
			return os.MkdirAll(dstPath, info.Mode().Perm())
		case info.Mode()&fs.ModeSymlink != 0:
			return fmt.Errorf("refusing to vendor symlink %q (source tree must be plain files)", rel)
		case info.Mode().IsRegular():
			sum, n, err := copyAndHash(path, dstPath, info.Mode().Perm())
			if err != nil {
				return err
			}
			entries = append(entries, fileEntry{
				Path:   filepath.ToSlash(rel),
				SHA256: sum,
				Size:   n,
				Mode:   uint32(info.Mode().Perm()),
			})
			total += n
			count++
			if log != nil && count%2000 == 0 {
				fmt.Fprintf(log, "  ... %d files\n", count)
			}
			return nil
		default:
			return fmt.Errorf("refusing to vendor non-regular file %q (mode %v)", rel, info.Mode())
		}
	})
	if walkErr != nil {
		return nil, 0, walkErr
	}
	sort.Slice(entries, func(i, j int) bool { return entries[i].Path < entries[j].Path })
	return entries, total, nil
}

// copyAndHash copies src to dst (preserving permission bits) and returns
// the hex SHA-256 of the file contents and its size.
func copyAndHash(src, dst string, perm fs.FileMode) (string, int64, error) {
	in, err := os.Open(src)
	if err != nil {
		return "", 0, err
	}
	defer in.Close()
	out, err := os.OpenFile(dst, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, perm)
	if err != nil {
		return "", 0, err
	}
	h := sha256.New()
	n, err := io.Copy(io.MultiWriter(out, h), in)
	cerr := out.Close()
	if err != nil {
		return "", 0, err
	}
	if cerr != nil {
		return "", 0, cerr
	}
	return hex.EncodeToString(h.Sum(nil)), n, nil
}

// writeManifest marshals m deterministically (sorted entries, fixed
// indent, no timestamps) and writes it atomically.
func writeManifest(path string, m *manifest) error {
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetIndent("", "  ")
	enc.SetEscapeHTML(false)
	if err := enc.Encode(m); err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, buf.Bytes(), 0o644); err != nil {
		return err
	}
	return os.Rename(tmp, path)
}

func runVendorCmd(argv []string, stdout, stderr io.Writer) error {
	fs := flag.NewFlagSet("vendor", flag.ContinueOnError)
	fs.SetOutput(stderr)
	gorootFlag := fs.String("goroot", "", "GOROOT to vendor from (default: `go env GOROOT`)")
	targetFlag := fs.String("target", "", "target directory (default: $HOME/workspace/graalgo-stdlib/<goVersion>/)")
	manifestFlag := fs.String("manifest", "", "manifest output path (default: <repo>/phases/phase3/stdlib-fork/vendor-manifest.json)")
	repoFlag := fs.String("repo", "", "repo root (default: discovered from CWD)")
	forceFlag := fs.Bool("force", false, "vendor into an existing non-empty target directory (its contents are removed first)")
	driftFlag := fs.Bool("allow-version-drift", false, "proceed when GOROOT version differs from the pin")
	if err := fs.Parse(argv); err != nil {
		return &usageError{err.Error()}
	}
	if fs.NArg() > 0 {
		return &usageError{fmt.Sprintf("unexpected arguments: %v", fs.Args())}
	}
	var o vendorOptions
	o.Goroot = *gorootFlag
	o.Target = *targetFlag
	o.Force = *forceFlag
	o.AllowVersionDrift = *driftFlag
	if *manifestFlag != "" {
		o.ManifestPath = *manifestFlag
		o.PinPath = filepath.Join(filepath.Dir(*manifestFlag), "pinned-version.txt")
	} else if *repoFlag != "" {
		o.Repo = *repoFlag
	} else {
		cwd, err := os.Getwd()
		if err != nil {
			return err
		}
		repo, err := repoRoot(cwd)
		if err != nil {
			return err
		}
		o.Repo = repo
	}
	return vendorTree(o, stdout)
}
