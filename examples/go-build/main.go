// Command go-build prints the most frequent words of standard input: a
// multi-package module built with `go build -o` and run as a plain binary.
package main

import (
	"fmt"
	"os"
	"strconv"

	"example/go-build/internal/wordfreq"
)

func main() {
	n := 3
	if len(os.Args) > 1 {
		var err error
		if n, err = strconv.Atoi(os.Args[1]); err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(2)
		}
	}
	top, err := wordfreq.Top(os.Stdin, n)
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	for _, c := range top {
		fmt.Printf("%4d %s\n", c.N, c.Word)
	}
}
