package boom

import "testing"

func TestBefore(t *testing.T) {}

func TestBoom(t *testing.T) {
	t.Log("about to")
	var m map[string]int
	m["x"] = 1
}
