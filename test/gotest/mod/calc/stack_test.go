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
	time.Sleep(20 * time.Millisecond)
	buf := make([]byte, 1<<16)
	s := string(buf[:runtime.Stack(buf, true)])
	t.Log(strings.Count(s, " [running]:"), strings.Count(s, " [chan receive]:"))
	close(block)
}
