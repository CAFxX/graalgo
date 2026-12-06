// Copyright 2009 The Go Authors. All rights reserved.
// Use of this source code is governed by a BSD-style
// license that can be found in the LICENSE file.

// Process creation (GG-0064): what graalgo's syscall.forkAndExecInChild asks
// of the runtime. A JVM cannot fork, so the child is made by one
// posix_spawn in the backend (graalgo.syscall.Spawn); this file flattens the
// request. The encoding is documented there.

package runtime

import "unsafe"

// Request flags, as graalgo.syscall.Spawn's.
const (
	spawnSetsid  = 1
	spawnSetpgid = 2
	spawnHasDir  = 4
)

// spawn starts the process the request describes (graalgo.syscall.Spawn): its
// pid, or the errno of the failure (pid 0).
func spawn(req string) (pid int, errno uintptr)

//go:linkname syscall_runtime_spawn syscall.runtime_spawn
func syscall_runtime_spawn(argv0 *byte, argv, envv []*byte, dir *byte, files []uintptr, setsid, setpgid bool, pgid int) (pid int, errno uintptr) {
	var flags uint32
	if setsid {
		flags |= spawnSetsid
	}
	if setpgid {
		flags |= spawnSetpgid
	}
	if dir != nil {
		flags |= spawnHasDir
	}
	b := make([]byte, 0, 256)
	b = appendUint32(b, flags)
	b = appendUint32(b, uint32(pgid))
	b = appendUint32(b, uint32(len(files)))
	for _, f := range files {
		b = appendUint64(b, uint64(int64(int(f)))) // ^uintptr(0) is -1: close
	}
	if dir != nil {
		b = appendCString(b, dir)
	}
	b = appendCString(b, argv0)
	b = appendCStrings(b, argv)
	b = appendCStrings(b, envv)
	return spawn(string(b))
}

func appendUint32(b []byte, v uint32) []byte {
	return append(b, byte(v), byte(v>>8), byte(v>>16), byte(v>>24))
}

func appendUint64(b []byte, v uint64) []byte {
	return appendUint32(appendUint32(b, uint32(v)), uint32(v>>32))
}

// appendCString appends the NUL-terminated bytes p points to, and the NUL.
func appendCString(b []byte, p *byte) []byte {
	for ; *p != 0; p = (*byte)(unsafe.Add(unsafe.Pointer(p), 1)) {
		b = append(b, *p)
	}
	return append(b, 0)
}

// appendCStrings appends the count of a NULL-terminated... slice of C strings and the strings.
func appendCStrings(b []byte, ss []*byte) []byte {
	n := len(ss)
	if n > 0 && ss[n-1] == nil {
		n-- // SlicePtrFromStrings ends its slice with a nil
	}
	b = appendUint32(b, uint32(n))
	for _, s := range ss[:n] {
		b = appendCString(b, s)
	}
	return b
}
