package polyglot

import "unsafe"

// Error is an exception of another language (interop's isException): a Java
// exception, a JavaScript error. Its fields are captured when it crossed, so
// reading them runs no foreign code.
type Error struct {
	Value   Value   // the exception object
	Type    string  // its meta-object's qualified name ("java.lang.ArithmeticException"); "" when it has none
	Message string  // its message, else its display string
	Stack   []Frame // its stack trace, innermost first, the frames of every language
	cause   error
}

// Frame is one frame of an Error's stack trace.
type Frame struct {
	Language string // the language id of its source ("js", "go"; "host" for a Java frame); "" when it has none
	Function string // the executable's name; "" when it has none
	File     string // the source's path or name; "" when unknown
	Line     int    // 1-based; 0 when unknown
}

// Error returns Type + ": " + Message, or Message alone when Type is "" or
// Message already starts so (a JavaScript error's message is its toString:
// "TypeError: ..."; so is a Java exception's whose message begins with its
// own class name). It runs no foreign code.
func (e *Error) Error() string {
	if prefix := e.Type + ": "; e.Type == "" || len(e.Message) >= len(prefix) && e.Message[:len(prefix)] == prefix {
		return e.Message
	}
	return e.Type + ": " + e.Message
}

// Unwrap returns the exception's cause, an *Error, or nil; for the exception
// a callback's non-nil error was thrown as, that error.
func (e *Error) Unwrap() error {
	return e.cause
}

// The sentinel errors. An operation's failure wraps one with the operation
// (errors.Is finds it).
var (
	ErrClosed        error = &sentinel{"closed"}                    // the guest is closed, or closing, or exited
	ErrBusy          error = &sentinel{"busy"}                      // Close from a callback of the guest's own call: it would wait on itself
	ErrAccess        error = &sentinel{"access denied"}             // the context's policy does not grant the access
	ErrNotInstalled  error = &sentinel{"language not installed"}    // the engine has no such language
	ErrLimit         error = &sentinel{"limit reached"}             // go.MaxGuestContexts guests are open
	ErrWrongGuest    error = &sentinel{"value of another guest"}    // a guest's Value passed to another guest or to a host value
	ErrUnsupported   error = &sentinel{"unsupported operation"}     // the value does not support the message
	ErrUnknownMember error = &sentinel{"unknown member"}            // no such member, or no such binding
	ErrIndex         error = &sentinel{"index out of range"}        // no such array element
	ErrArity         error = &sentinel{"wrong number of arguments"} // the executable refused the argument count
	ErrType          error = &sentinel{"value of the wrong type"}   // an argument or a conversion's value does not fit
)

type sentinel struct{ text string }

func (s *sentinel) Error() string { return "polyglot: " + s.text }

// opError is an operation's failure: a sentinel, the operation and the
// runtime's detail.
type opError struct {
	op     string
	err    *sentinel
	detail string
}

func (e *opError) Error() string {
	s := "polyglot: " + e.op + ": " + e.err.text
	if e.detail != "" {
		s += " (" + e.detail + ")"
	}
	return s
}

func (e *opError) Unwrap() error { return e.err }

// The failure kinds of the runtime (graalgo.interop.Foreign.Failure).
const (
	failException = 1 + iota
	failUnsupported
	failUnknownMember
	failIndex
	failArity
	failType
	failAccess
	failClosed
	failBusy
	failNotInstalled
	failLimit
	failWrongGuest
)

var sentinels = [...]error{
	failUnsupported:   ErrUnsupported,
	failUnknownMember: ErrUnknownMember,
	failIndex:         ErrIndex,
	failArity:         ErrArity,
	failType:          ErrType,
	failAccess:        ErrAccess,
	failClosed:        ErrClosed,
	failBusy:          ErrBusy,
	failNotInstalled:  ErrNotInstalled,
	failLimit:         ErrLimit,
	failWrongGuest:    ErrWrongGuest,
}

// failed describes the runtime's failure f of operation op: nil for none.
func failed(op string, f unsafe.Pointer) error {
	if f == nil {
		return nil
	}
	kind, typ, message, exception, cause, frames, goErr := failure(f)
	if kind != failException {
		return &opError{op: op, err: sentinels[kind].(*sentinel), detail: message}
	}
	e := &Error{Value: Value{h: exception}, Type: typ, Message: message}
	if goErr != nil {
		// The exception a callback's error was thrown as, back unhandled
		// (ADR-0026 §5, row 5): the *Error unwraps to that very error.
		e.Message = goErr.Error()
		e.cause = goErr
	}
	if frames > 0 {
		e.Stack = make([]Frame, frames)
		for i := range e.Stack {
			fr := &e.Stack[i]
			fr.Language, fr.Function, fr.File, fr.Line = frame(f, i)
		}
	}
	if cause != nil {
		e.cause = failed(op, cause)
	}
	return e
}

// failure reads a failure: its kind, the exception's type (else ""), the
// message or detail, the exception object, the cause (a failure, else nil),
// the number of stack frames, and the Go error a callback's exception was
// thrown for (else nil).
//
//go:linkname failure graalgo/polyglot.failure
func failure(f unsafe.Pointer) (kind int, typ, message string, exception, cause unsafe.Pointer, frames int, goErr error)

// frame reads stack frame i of a failure.
//
//go:linkname frame graalgo/polyglot.frame
func frame(f unsafe.Pointer, i int) (language, function, file string, line int)
