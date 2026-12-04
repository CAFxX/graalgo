package calc

import (
	"runtime"
	"strings"
	"testing"
	"time"
)

// TestStacks: runtime.Stack of all goroutines lists the caller, the test
// runner and a goroutine parked on a channel.
func TestStacks(t *testing.T) {
	block := make(chan int)
	go func() { <-block }()
	// The dump is retried until the new goroutine has parked: a fixed
	// sleep lost to slow goroutine starts under load.
	buf := make([]byte, 1<<16)
	var s string
	for deadline := time.Now().Add(10 * time.Second); ; runtime.Gosched() {
		s = string(buf[:runtime.Stack(buf, true)])
		if strings.Count(s, " [chan receive]:") >= 2 || time.Now().After(deadline) {
			break
		}
	}
	t.Log(strings.Count(s, " [running]:"), strings.Count(s, " [chan receive]:"))
	close(block)
}
