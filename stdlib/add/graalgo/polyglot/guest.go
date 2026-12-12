package polyglot

import "unsafe"

// Guest is a guest-language context: an inner context of the Go program's
// own (ADR-0026 §6). It runs the languages its Config names, with the
// capabilities it grants, and shares nothing with Go but the values the
// two pass each other: Go's packages and globals are out of its reach.
//
// One goroutine at a time calls into a guest: a goroutine that calls while
// another one's call is in it waits (a Go wait, like a sync.Mutex's), and
// the caller may call again from a callback of its own call. Values a guest
// returns belong to it: passing one to another guest, or to a host value,
// is ErrWrongGuest. Parallelism comes from several guests, one per worker.
//
// A guest lives until Close or the end of the Go program's run: no finalizer
// closes it.
type Guest struct {
	h unsafe.Pointer
}

// Config is what NewGuest builds.
type Config struct {
	Languages []string          // the languages the guest runs: at least one, installed, permitted to Go, never Go
	Allow     Access            // the capabilities beyond none
	Options   map[string]string // language options ("js.ecmascript-version": "2024")
}

// Access is a set of capabilities a guest may have. Each must be granted to
// the Go program itself, or NewGuest returns ErrAccess.
type Access uint

const (
	AllowIO      Access = 1 << iota // files, through the Go context's file system
	AllowThreads                    // the guest may create threads
	AllowEnv                        // the process environment (capped at the Go program's own, unchecked)
	AllowProcess                    // subprocesses
	AllowNative                     // native access (GraalPy C extensions)
	AllowHost                       // the guest's own host class lookup (JS Java.type): all of Java, System.exit included
)

// NewGuest builds a guest now. A language the engine does not have, or
// that the embedder does not let the Go program evaluate, is
// ErrNotInstalled; a capability it does not hold, or Options without the
// embedder's inner-context options grant, is ErrAccess; an option the languages refuse is ErrUnsupported;
// go.MaxGuestContexts guests open (default 64) is ErrLimit.
func NewGuest(cfg Config) (*Guest, error) {
	var opts []string
	for k, v := range cfg.Options {
		opts = append(opts, k, v)
	}
	h, f := newGuest(cfg.Languages, uint(cfg.Allow), opts)
	if f != nil {
		return nil, failed("NewGuest", f)
	}
	return &Guest{h: h}, nil
}

// Eval evaluates source, of language (one of the guest's), in the guest:
// its value (JavaScript: the completion value). A syntax error is an *Error.
func (g *Guest) Eval(language, source string) (Value, error) {
	if g.h == nil {
		return Value{}, notBuilt("Eval")
	}
	r, f := guestEval(g.h, language, source)
	return result("Eval", r, f)
}

// Close closes the guest: its code stops and every call into it, and every
// operation on its values, is ErrClosed from then on. A call in it from
// another goroutine is cancelled and returns ErrClosed; while that call is
// in Go code (a callback), Close waits for it to come back to the guest.
// Close from a callback of the guest's own call is ErrBusy, as it would
// wait on itself; Close of a closed guest is ErrClosed. A guest that exited
// by itself (Python's os._exit) is closed: its calls are ErrClosed, which
// names the exit status.
func (g *Guest) Close() error {
	if g.h == nil {
		return notBuilt("Close")
	}
	return failed("Close", guestClose(g.h))
}

// notBuilt is the failure of a Guest that NewGuest did not make (a zero
// Guest): it has no context, as a closed one has none.
func notBuilt(op string) error {
	return &opError{op: op, err: ErrClosed.(*sentinel), detail: "a zero Guest: NewGuest made none"}
}

//go:linkname newGuest graalgo/polyglot.newGuest
func newGuest(languages []string, allow uint, options []string) (unsafe.Pointer, unsafe.Pointer)

//go:linkname guestEval graalgo/polyglot.guestEval
func guestEval(g unsafe.Pointer, language, source string) (unsafe.Pointer, unsafe.Pointer)

//go:linkname guestClose graalgo/polyglot.guestClose
func guestClose(g unsafe.Pointer) unsafe.Pointer
