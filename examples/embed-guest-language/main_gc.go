//go:build !graalgo

// Command embed-guest-language needs graalgo: under gc, which cannot run
// JavaScript, this twin of main.go only says so. graalgo builds main.go
// instead (its launcher adds the build tag graalgo).
package main

import (
	"fmt"
	"os"
)

func main() {
	fmt.Fprintln(os.Stderr, "embed-guest-language: built without graalgo: this program embeds JavaScript (build it with graalgo)")
	os.Exit(2)
}
