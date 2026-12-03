package hang

import (
	"sync"
	"testing"
	"time"
)

func TestHang(t *testing.T) {
	var mu sync.Mutex
	mu.Lock()
	go func() { time.Sleep(time.Hour) }()
	mu.Lock()
}
