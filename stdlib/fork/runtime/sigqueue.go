// Copyright 2009 The Go Authors. All rights reserved.
// Use of this source code is governed by a BSD-style
// license that can be found in the LICENSE file.

// What upstream's runtime provides to syscall by //go:linkname (proc.go).
// os/signal's runtime half (sigqueue.go: signal_enable, signal_recv, ...)
// is the registry's: graalgo.syscall.Signals delivers the JVM's handlers'
// signals to os/signal's loop (docs/arch/limitations.md).

package runtime

import _ "unsafe" // for go:linkname

// The fork hooks bracket syscall's fork/exec, which graalgo replaces by a
// posix_spawn (spawn.go): there is nothing to prepare or undo.

//go:linkname syscall_runtime_BeforeFork syscall.runtime_BeforeFork
func syscall_runtime_BeforeFork() {}

//go:linkname syscall_runtime_AfterFork syscall.runtime_AfterFork
func syscall_runtime_AfterFork() {}

//go:linkname syscall_runtime_AfterForkInChild syscall.runtime_AfterForkInChild
func syscall_runtime_AfterForkInChild() {}
