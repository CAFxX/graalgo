// Copyright 2009 The Go Authors. All rights reserved.
// Use of this source code is governed by a BSD-style
// license that can be found in the LICENSE file.

// What upstream's runtime provides to os/signal and syscall by
// //go:linkname (sigqueue.go, proc.go). graalgo delivers no signals to Go
// code yet (the JVM's default handling applies), so asking for delivery
// fails loudly, and undoing what was never asked for does nothing
// (docs/arch/limitations.md).

package runtime

import _ "unsafe" // for go:linkname

const signalUnsupported = "os/signal: signal delivery is not supported by graalgo (docs/arch/limitations.md)"

//go:linkname signal_enable os/signal.signal_enable
func signal_enable(s uint32) { panic(signalUnsupported) }

//go:linkname signal_ignore os/signal.signal_ignore
func signal_ignore(s uint32) { panic(signalUnsupported) }

//go:linkname signal_ignored os/signal.signal_ignored
func signal_ignored(s uint32) bool { return false }

//go:linkname signal_disable os/signal.signal_disable
func signal_disable(s uint32) {}

//go:linkname signal_recv os/signal.signal_recv
func signal_recv() uint32 { panic(signalUnsupported) }

//go:linkname signalWaitUntilIdle os/signal.signalWaitUntilIdle
func signalWaitUntilIdle() {}

// The fork hooks bracket syscall's fork/exec, whose clone(2) fails with
// ENOSYS (syscall.rawVforkSyscall): there is nothing to prepare or undo.

//go:linkname syscall_runtime_BeforeFork syscall.runtime_BeforeFork
func syscall_runtime_BeforeFork() {}

//go:linkname syscall_runtime_AfterFork syscall.runtime_AfterFork
func syscall_runtime_AfterFork() {}

//go:linkname syscall_runtime_AfterForkInChild syscall.runtime_AfterForkInChild
func syscall_runtime_AfterForkInChild() {}
