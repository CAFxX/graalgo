package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
)

// fakeGoroot builds a minimal fake GOROOT tree: VERSION + src files.
func fakeGoroot(t *testing.T, version string, files map[string]string) string {
	t.Helper()
	root := t.TempDir()
	if err := os.WriteFile(filepath.Join(root, "VERSION"), []byte(version+"\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	for rel, body := range files {
		p := filepath.Join(root, "src", filepath.FromSlash(rel))
		if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(p, []byte(body), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	return root
}

var stdFiles = map[string]string{
	"a.go":       "package a\n",
	"pkg/b.go":   "package b\n",
	"pkg/c_test": "package b\n",
}

func vendorOptsFor(t *testing.T, goroot, target string) vendorOptions {
	t.Helper()
	work := t.TempDir()
	return vendorOptions{
		Goroot:       goroot,
		Target:       target,
		ManifestPath: filepath.Join(work, "vendor-manifest.json"),
		PinPath:      filepath.Join(work, "pinned-version.txt"),
	}
}

func readManifest(t *testing.T, path string) manifest {
	t.Helper()
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	var m manifest
	if err := json.Unmarshal(raw, &m); err != nil {
		t.Fatal(err)
	}
	return m
}

// (a) Two consecutive vendor runs produce byte-identical manifests.
func TestVendorManifestDeterministic(t *testing.T) {
	goroot := fakeGoroot(t, "go1.27.1", stdFiles)
	target := filepath.Join(t.TempDir(), "vendored")
	o := vendorOptsFor(t, goroot, target)

	var log1, log2 bytes.Buffer
	if err := vendorTree(o, &log1); err != nil {
		t.Fatalf("first vendor: %v", err)
	}
	o.Force = true
	if err := vendorTree(o, &log2); err != nil {
		t.Fatalf("second vendor: %v", err)
	}
	m1, err := os.ReadFile(o.ManifestPath)
	if err != nil {
		t.Fatal(err)
	}
	// Re-run once more and compare again to rule out single-fluke equality.
	o2 := o
	if err := vendorTree(o2, &log2); err != nil {
		t.Fatalf("third vendor: %v", err)
	}
	m2, err := os.ReadFile(o.ManifestPath)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(m1, m2) {
		t.Fatalf("manifests differ across consecutive runs:\n--- run1 ---\n%s\n--- run2 ---\n%s", m1, m2)
	}
	m := readManifest(t, o.ManifestPath)
	if m.GoVersion != "go1.27.1" {
		t.Fatalf("manifest goVersion = %q", m.GoVersion)
	}
	// Entries must be sorted by path.
	for i := 1; i < len(m.Files); i++ {
		if m.Files[i-1].Path >= m.Files[i].Path {
			t.Fatalf("manifest entries not sorted: %q >= %q", m.Files[i-1].Path, m.Files[i].Path)
		}
	}
	if len(m.Files) != len(stdFiles) {
		t.Fatalf("manifest has %d files, want %d", len(m.Files), len(stdFiles))
	}
}

// First run creates the pin; later runs reuse it.
func TestPinCreatedOnFirstRun(t *testing.T) {
	goroot := fakeGoroot(t, "go1.27.1", stdFiles)
	target := filepath.Join(t.TempDir(), "vendored")
	o := vendorOptsFor(t, goroot, target)
	var log bytes.Buffer
	if err := vendorTree(o, &log); err != nil {
		t.Fatalf("vendor: %v", err)
	}
	raw, err := os.ReadFile(o.PinPath)
	if err != nil {
		t.Fatalf("pin not created: %v", err)
	}
	if strings.TrimSpace(string(raw)) != "go1.27.1" {
		t.Fatalf("pin = %q", raw)
	}
}

// (b) verify passes on a clean tree, fails after a one-byte tamper.
func TestVerifyDetectsTamper(t *testing.T) {
	goroot := fakeGoroot(t, "go1.27.1", stdFiles)
	target := filepath.Join(t.TempDir(), "vendored")
	o := vendorOptsFor(t, goroot, target)
	var log bytes.Buffer
	if err := vendorTree(o, &log); err != nil {
		t.Fatalf("vendor: %v", err)
	}
	vo := verifyOptions{Target: target, ManifestPath: o.ManifestPath}
	var out bytes.Buffer
	if _, err := verifyTree(vo, &out); err != nil {
		t.Fatalf("verify on clean tree failed: %v\n%s", err, out.String())
	}
	if !strings.Contains(out.String(), "VERIFY OK") {
		t.Fatalf("clean verify output missing VERIFY OK:\n%s", out.String())
	}

	// Tamper: flip one byte in one vendored file.
	victim := filepath.Join(target, "pkg", "b.go")
	f, err := os.OpenFile(victim, os.O_WRONLY|os.O_APPEND, 0o644)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := f.WriteString("// tampered\n"); err != nil {
		t.Fatal(err)
	}
	f.Close()

	out.Reset()
	rep, err := verifyTree(vo, &out)
	if err == nil {
		t.Fatalf("verify passed after tampering with pkg/b.go")
	}
	if rep == nil || len(rep.modified) != 1 || rep.modified[0] != "pkg/b.go" {
		t.Fatalf("expected exactly modified=[pkg/b.go], got %+v\n%s", rep, out.String())
	}
	if !strings.Contains(out.String(), "MODIFIED pkg/b.go") {
		t.Fatalf("output missing MODIFIED line:\n%s", out.String())
	}
}

func TestVerifyDetectsMissingAndExtra(t *testing.T) {
	goroot := fakeGoroot(t, "go1.27.1", stdFiles)
	target := filepath.Join(t.TempDir(), "vendored")
	o := vendorOptsFor(t, goroot, target)
	var log bytes.Buffer
	if err := vendorTree(o, &log); err != nil {
		t.Fatalf("vendor: %v", err)
	}
	if err := os.Remove(filepath.Join(target, "a.go")); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(target, "stowaway.txt"), []byte("x"), 0o644); err != nil {
		t.Fatal(err)
	}
	vo := verifyOptions{Target: target, ManifestPath: o.ManifestPath}
	var out bytes.Buffer
	rep, err := verifyTree(vo, &out)
	if err == nil {
		t.Fatalf("verify passed with missing+extra files")
	}
	if len(rep.missing) != 1 || rep.missing[0] != "a.go" {
		t.Fatalf("missing = %v", rep.missing)
	}
	if len(rep.extra) != 1 || rep.extra[0] != "stowaway.txt" {
		t.Fatalf("extra = %v", rep.extra)
	}
}

// (c) A GOROOT whose version differs from the pin is refused without
// --allow-version-drift, accepted with it.
func TestVersionDriftRefused(t *testing.T) {
	goroot127 := fakeGoroot(t, "go1.27.1", stdFiles)
	target := filepath.Join(t.TempDir(), "vendored")
	o := vendorOptsFor(t, goroot127, target)
	var log bytes.Buffer
	if err := vendorTree(o, &log); err != nil {
		t.Fatalf("first vendor: %v", err)
	}

	goroot128 := fakeGoroot(t, "go1.28.0", stdFiles)
	o2 := vendorOptsFor(t, goroot128, filepath.Join(t.TempDir(), "vendored2"))
	// Share the pin from the first run.
	o2.PinPath = o.PinPath
	o2.ManifestPath = o.ManifestPath
	o2.Force = true
	err := vendorTree(o2, &log)
	if !errors.Is(err, ErrVersionMismatch) {
		t.Fatalf("expected ErrVersionMismatch, got %v", err)
	}

	o2.AllowVersionDrift = true
	if err := vendorTree(o2, &log); err != nil {
		t.Fatalf("vendor with --allow-version-drift: %v", err)
	}
	// The pin must NOT move on a drift run — updating the pin is a
	// deliberate step (see VENDORING.md).
	raw, _ := os.ReadFile(o2.PinPath)
	if strings.TrimSpace(string(raw)) != "go1.27.1" {
		t.Fatalf("drift run moved the pin: %q", raw)
	}
	m := readManifest(t, o2.ManifestPath)
	if !m.VersionDrift {
		t.Fatalf("manifest does not record the drift run")
	}
}

// (d) Vendoring into an existing non-empty target without --force is refused.
func TestExistingTargetRefused(t *testing.T) {
	goroot := fakeGoroot(t, "go1.27.1", stdFiles)
	target := filepath.Join(t.TempDir(), "vendored")
	o := vendorOptsFor(t, goroot, target)
	var log bytes.Buffer
	if err := vendorTree(o, &log); err != nil {
		t.Fatalf("first vendor: %v", err)
	}
	o2 := vendorOptsFor(t, goroot, target)
	o2.ManifestPath = o.ManifestPath
	o2.PinPath = o.PinPath
	err := vendorTree(o2, &log)
	if !errors.Is(err, ErrTargetExists) {
		t.Fatalf("expected ErrTargetExists, got %v", err)
	}
	o2.Force = true
	if err := vendorTree(o2, &log); err != nil {
		t.Fatalf("vendor with --force: %v", err)
	}
}

// Malformed VERSION files are refused, not vendored.
func TestMalformedVersionRefused(t *testing.T) {
	goroot := fakeGoroot(t, "not-a-version", stdFiles)
	o := vendorOptsFor(t, goroot, filepath.Join(t.TempDir(), "vendored"))
	var log bytes.Buffer
	if err := vendorTree(o, &log); err == nil {
		t.Fatalf("vendored a GOROOT with a malformed VERSION")
	}
}

// Manifest entries carry real SHA-256 digests, not placeholders.
func TestManifestHashesAreReal(t *testing.T) {
	goroot := fakeGoroot(t, "go1.27.1", stdFiles)
	target := filepath.Join(t.TempDir(), "vendored")
	o := vendorOptsFor(t, goroot, target)
	var log bytes.Buffer
	if err := vendorTree(o, &log); err != nil {
		t.Fatalf("vendor: %v", err)
	}
	m := readManifest(t, o.ManifestPath)
	for _, e := range m.Files {
		if len(e.SHA256) != 64 {
			t.Fatalf("entry %q has non-SHA-256 digest %q", e.Path, e.SHA256)
		}
		got, err := hashFile(filepath.Join(target, filepath.FromSlash(e.Path)))
		if err != nil {
			t.Fatal(err)
		}
		if got != e.SHA256 {
			t.Fatalf("entry %q digest mismatch", e.Path)
		}
	}
}

// (e) M-P1-03 regression: --force re-vendoring a SMALLER source over a
// LARGER target must remove the stale files, so the tree passes its own
// verify immediately afterwards.
func TestForceRevendorSmallerOverLarger(t *testing.T) {
	larger := map[string]string{
		"a.go":          "package a\n",
		"pkg/b.go":      "package b\n",
		"pkg/c_test":    "package b\n",
		"gone/d.go":     "package gone\n",
		"gone/sub/e.go": "package sub\n",
	}
	gorootLarge := fakeGoroot(t, "go1.27.1", larger)
	target := filepath.Join(t.TempDir(), "vendored")
	o := vendorOptsFor(t, gorootLarge, target)
	var log bytes.Buffer
	if err := vendorTree(o, &log); err != nil {
		t.Fatalf("first (larger) vendor: %v", err)
	}

	smaller := map[string]string{"a.go": "package a // v2\n"}
	gorootSmall := fakeGoroot(t, "go1.27.1", smaller)
	o2 := vendorOptsFor(t, gorootSmall, target)
	o2.ManifestPath = o.ManifestPath
	o2.PinPath = o.PinPath
	o2.Force = true
	if err := vendorTree(o2, &log); err != nil {
		t.Fatalf("force re-vendor smaller over larger: %v", err)
	}
	for _, stale := range []string{"pkg/b.go", "pkg/c_test", "gone/d.go", "gone/sub/e.go", "pkg", "gone"} {
		if _, err := os.Lstat(filepath.Join(target, filepath.FromSlash(stale))); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("stale path %q survived --force re-vendor (err=%v)", stale, err)
		}
	}
	raw, err := os.ReadFile(filepath.Join(target, "a.go"))
	if err != nil || string(raw) != "package a // v2\n" {
		t.Fatalf("a.go = %q, err=%v", raw, err)
	}
	m := readManifest(t, o.ManifestPath)
	if len(m.Files) != 1 || m.Files[0].Path != "a.go" {
		t.Fatalf("manifest after smaller re-vendor = %+v", m.Files)
	}
	var out bytes.Buffer
	if _, err := verifyTree(verifyOptions{Target: target, ManifestPath: o.ManifestPath}, &out); err != nil {
		t.Fatalf("verify after --force smaller-over-larger failed: %v\n%s", err, out.String())
	}
}

// --force also removes foreign files planted in the target (not just
// files from an older vendored tree), including nested dirs and a
// symlink — without following the symlink to delete outside the target.
func TestForceCleansForeignStaleFiles(t *testing.T) {
	goroot := fakeGoroot(t, "go1.27.1", stdFiles)
	target := filepath.Join(t.TempDir(), "vendored")
	o := vendorOptsFor(t, goroot, target)
	var log bytes.Buffer
	if err := vendorTree(o, &log); err != nil {
		t.Fatalf("first vendor: %v", err)
	}
	outside := filepath.Join(t.TempDir(), "outside.txt")
	if err := os.WriteFile(outside, []byte("keep me\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	stale := filepath.Join(target, "stale", "deep", "old.go")
	if err := os.MkdirAll(filepath.Dir(stale), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(stale, []byte("package old\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(target, "stowaway.txt"), []byte("x"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outside, filepath.Join(target, "link-out")); err != nil {
		t.Fatal(err)
	}

	o.Force = true
	if err := vendorTree(o, &log); err != nil {
		t.Fatalf("force re-vendor: %v", err)
	}
	for _, gone := range []string{"stale", "stowaway.txt", "link-out"} {
		if _, err := os.Lstat(filepath.Join(target, gone)); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("foreign stale path %q survived --force (err=%v)", gone, err)
		}
	}
	raw, err := os.ReadFile(outside)
	if err != nil || string(raw) != "keep me\n" {
		t.Fatalf("file outside target was touched via symlink: %q, err=%v", raw, err)
	}
	var out bytes.Buffer
	if _, err := verifyTree(verifyOptions{Target: target, ManifestPath: o.ManifestPath}, &out); err != nil {
		t.Fatalf("verify after --force clean failed: %v\n%s", err, out.String())
	}
}

// Without --force, a refused re-vendor must leave the target untouched:
// the clean step is gated on Force, never unconditional.
func TestNonForceRefusalLeavesTargetIntact(t *testing.T) {
	goroot := fakeGoroot(t, "go1.27.1", stdFiles)
	target := filepath.Join(t.TempDir(), "vendored")
	o := vendorOptsFor(t, goroot, target)
	var log bytes.Buffer
	if err := vendorTree(o, &log); err != nil {
		t.Fatalf("first vendor: %v", err)
	}
	stale := filepath.Join(target, "stowaway.txt")
	if err := os.WriteFile(stale, []byte("x"), 0o644); err != nil {
		t.Fatal(err)
	}
	err := vendorTree(o, &log) // Force still false
	if !errors.Is(err, ErrTargetExists) {
		t.Fatalf("expected ErrTargetExists, got %v", err)
	}
	for _, keep := range []string{"a.go", "pkg/b.go", "stowaway.txt"} {
		if _, err := os.Stat(filepath.Join(target, filepath.FromSlash(keep))); err != nil {
			t.Fatalf("non-force refusal deleted %q: %v", keep, err)
		}
	}
}

// --force must refuse targets whose cleaning would destroy the source
// tree or the manifest/pin, and leave everything intact.
func TestForceRefusesUnsafeTargets(t *testing.T) {
	goroot := fakeGoroot(t, "go1.27.1", stdFiles)
	var log bytes.Buffer

	// Target == source tree.
	o := vendorOptsFor(t, goroot, filepath.Join(goroot, "src"))
	o.Force = true
	if err := vendorTree(o, &log); err == nil {
		t.Fatalf("--force vendored into the source tree itself")
	}
	if _, err := os.Stat(filepath.Join(goroot, "src", "a.go")); err != nil {
		t.Fatalf("source tree damaged by refused --force: %v", err)
	}

	// Target is an ancestor of the source tree.
	o2 := vendorOptsFor(t, goroot, goroot)
	o2.Force = true
	if err := vendorTree(o2, &log); err == nil {
		t.Fatalf("--force vendored into an ancestor of the source tree")
	}
	if _, err := os.Stat(filepath.Join(goroot, "VERSION")); err != nil {
		t.Fatalf("goroot damaged by refused --force: %v", err)
	}

	// Manifest inside the target: cleaning would delete provenance.
	target := filepath.Join(t.TempDir(), "vendored")
	if err := os.MkdirAll(target, 0o755); err != nil {
		t.Fatal(err)
	}
	keep := filepath.Join(target, "keep.txt")
	if err := os.WriteFile(keep, []byte("x"), 0o644); err != nil {
		t.Fatal(err)
	}
	o3 := vendorOptsFor(t, goroot, target)
	o3.ManifestPath = filepath.Join(target, "vendor-manifest.json")
	o3.Force = true
	if err := vendorTree(o3, &log); err == nil {
		t.Fatalf("--force vendored with manifest inside target")
	}
	if _, err := os.Stat(keep); err != nil {
		t.Fatalf("target cleaned despite refusal: %v", err)
	}
}

// F1 (review 2026-12-08): source symlink / non-regular-file refusals must
// happen BEFORE the --force clean, so a refused run never destroys the
// existing target tree or leaves a stale manifest behind a partial tree.
func TestForceRefusalOnBadSourceLeavesTargetIntact(t *testing.T) {
	cases := []struct {
		name  string
		plant func(t *testing.T, srcDir string)
	}{
		{"symlink", func(t *testing.T, srcDir string) {
			if err := os.Symlink(filepath.Join(srcDir, "a.go"), filepath.Join(srcDir, "link.go")); err != nil {
				t.Fatal(err)
			}
		}},
		{"symlink-dir", func(t *testing.T, srcDir string) {
			if err := os.Symlink(filepath.Join(srcDir, "pkg"), filepath.Join(srcDir, "linkdir")); err != nil {
				t.Fatal(err)
			}
		}},
		{"fifo", func(t *testing.T, srcDir string) {
			if err := syscall.Mkfifo(filepath.Join(srcDir, "pipe"), 0o644); err != nil {
				t.Fatal(err)
			}
		}},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			goroot := fakeGoroot(t, "go1.27.1", stdFiles)
			target := filepath.Join(t.TempDir(), "vendored")
			o := vendorOptsFor(t, goroot, target)
			var log bytes.Buffer
			if err := vendorTree(o, &log); err != nil {
				t.Fatalf("first vendor: %v", err)
			}
			keep := filepath.Join(target, "keep.txt")
			if err := os.WriteFile(keep, []byte("keep me\n"), 0o644); err != nil {
				t.Fatal(err)
			}
			manifestBefore, err := os.ReadFile(o.ManifestPath)
			if err != nil {
				t.Fatal(err)
			}

			tc.plant(t, filepath.Join(goroot, "src"))
			o.Force = true
			if err := vendorTree(o, &log); err == nil {
				t.Fatalf("--force vendored a source tree containing a %s", tc.name)
			}
			for rel, want := range map[string]string{
				"a.go":     "package a\n",
				"pkg/b.go": "package b\n",
				"keep.txt": "keep me\n",
			} {
				raw, err := os.ReadFile(filepath.Join(target, filepath.FromSlash(rel)))
				if err != nil || string(raw) != want {
					t.Fatalf("refused --force damaged target %q: %q, err=%v", rel, raw, err)
				}
			}
			manifestAfter, err := os.ReadFile(o.ManifestPath)
			if err != nil || !bytes.Equal(manifestBefore, manifestAfter) {
				t.Fatalf("refused --force changed the manifest: err=%v", err)
			}
		})
	}
}

// F2 (review 2026-12-08): guard coverage for inside-src, pin-in-target,
// and a symlinked target pointing into the source tree. Each refusal must
// leave everything intact.
func TestForceRefusesMoreUnsafeTargets(t *testing.T) {
	goroot := fakeGoroot(t, "go1.27.1", stdFiles)
	var log bytes.Buffer

	// Target inside the source tree.
	o := vendorOptsFor(t, goroot, filepath.Join(goroot, "src", "pkg"))
	o.Force = true
	if err := vendorTree(o, &log); err == nil {
		t.Fatalf("--force vendored into a directory inside the source tree")
	}
	if _, err := os.Stat(filepath.Join(goroot, "src", "pkg", "b.go")); err != nil {
		t.Fatalf("source tree damaged by refused --force: %v", err)
	}
	if _, err := os.Stat(o.ManifestPath); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("refused --force wrote a manifest (err=%v)", err)
	}

	// Pin inside the target: cleaning would delete provenance. The pin
	// content matches the source version so the pin check itself passes
	// and the force-clean guard is what must refuse.
	target := filepath.Join(t.TempDir(), "vendored")
	if err := os.MkdirAll(target, 0o755); err != nil {
		t.Fatal(err)
	}
	keep := filepath.Join(target, "keep.txt")
	if err := os.WriteFile(keep, []byte("x"), 0o644); err != nil {
		t.Fatal(err)
	}
	o2 := vendorOptsFor(t, goroot, target)
	o2.PinPath = filepath.Join(target, "pinned-version.txt")
	if err := os.WriteFile(o2.PinPath, []byte("go1.27.1\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	o2.Force = true
	if err := vendorTree(o2, &log); err == nil {
		t.Fatalf("--force vendored with pin inside target")
	}
	for _, p := range []string{keep, o2.PinPath} {
		if _, err := os.Stat(p); err != nil {
			t.Fatalf("target cleaned despite refusal: %q: %v", p, err)
		}
	}

	// Symlinked target pointing into the source tree.
	link := filepath.Join(t.TempDir(), "link-to-src-pkg")
	if err := os.Symlink(filepath.Join(goroot, "src", "pkg"), link); err != nil {
		t.Fatal(err)
	}
	o3 := vendorOptsFor(t, goroot, link)
	o3.Force = true
	if err := vendorTree(o3, &log); err == nil {
		t.Fatalf("--force vendored through a symlinked target into the source tree")
	}
	if _, err := os.Stat(filepath.Join(goroot, "src", "pkg", "b.go")); err != nil {
		t.Fatalf("source tree damaged by refused --force via symlink: %v", err)
	}
	if fi, err := os.Lstat(link); err != nil || fi.Mode()&os.ModeSymlink == 0 {
		t.Fatalf("symlinked target was replaced: mode=%v err=%v", fi.Mode(), err)
	}
}

// F2 (review 2026-12-08): the filesystem root and a symlink to it are
// refused. Unit-tested via checkForceCleanSafe so a guard regression
// cannot endanger the real root during the test run.
func TestCheckForceCleanSafeRefusesRoot(t *testing.T) {
	srcDir := filepath.Join(t.TempDir(), "src")
	manifestPath := filepath.Join(t.TempDir(), "vendor-manifest.json")
	pinPath := filepath.Join(t.TempDir(), "pinned-version.txt")
	if err := checkForceCleanSafe(string(filepath.Separator), srcDir, manifestPath, pinPath); err == nil {
		t.Fatalf("checkForceCleanSafe accepted the filesystem root as --force target")
	}
	link := filepath.Join(t.TempDir(), "link-to-root")
	if err := os.Symlink(string(filepath.Separator), link); err != nil {
		t.Fatal(err)
	}
	if err := checkForceCleanSafe(link, srcDir, manifestPath, pinPath); err == nil {
		t.Fatalf("checkForceCleanSafe accepted a symlink to the filesystem root as --force target")
	}
}

// F2 (review 2026-12-08): a pin/version mismatch with --force is refused
// before any cleaning, leaving the existing target and manifest intact.
func TestPinMismatchForceLeavesTargetIntact(t *testing.T) {
	goroot127 := fakeGoroot(t, "go1.27.1", stdFiles)
	target := filepath.Join(t.TempDir(), "vendored")
	o := vendorOptsFor(t, goroot127, target)
	var log bytes.Buffer
	if err := vendorTree(o, &log); err != nil {
		t.Fatalf("first vendor: %v", err)
	}
	keep := filepath.Join(target, "keep.txt")
	if err := os.WriteFile(keep, []byte("keep me\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	manifestBefore, err := os.ReadFile(o.ManifestPath)
	if err != nil {
		t.Fatal(err)
	}

	goroot128 := fakeGoroot(t, "go1.28.0", stdFiles)
	o2 := vendorOptsFor(t, goroot128, target)
	o2.ManifestPath = o.ManifestPath
	o2.PinPath = o.PinPath
	o2.Force = true
	if err := vendorTree(o2, &log); !errors.Is(err, ErrVersionMismatch) {
		t.Fatalf("expected ErrVersionMismatch, got %v", err)
	}
	for rel, want := range map[string]string{
		"a.go":     "package a\n",
		"pkg/b.go": "package b\n",
		"keep.txt": "keep me\n",
	} {
		raw, err := os.ReadFile(filepath.Join(target, filepath.FromSlash(rel)))
		if err != nil || string(raw) != want {
			t.Fatalf("pin-mismatch --force damaged target %q: %q, err=%v", rel, raw, err)
		}
	}
	manifestAfter, err := os.ReadFile(o.ManifestPath)
	if err != nil || !bytes.Equal(manifestBefore, manifestAfter) {
		t.Fatalf("pin-mismatch --force changed the manifest: err=%v", err)
	}
}
