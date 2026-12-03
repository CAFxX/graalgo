// Package calc is the passing package of the go test gate (test/gotest).
package calc

import "strings"

// Add adds.
func Add(a, b int) int { return a + b }

// Words splits s.
func Words(s string) []string { return strings.Fields(s) }
