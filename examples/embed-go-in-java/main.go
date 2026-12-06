// Command greeter is the guest of Host.java: a Go program that a Java
// application runs in a polyglot context. Its first argument selects what it
// does, so that the host can observe each way a Go program ends.
package main

import (
	"fmt"
	"os"
	"strconv"
	"strings"
)

func main() {
	args := os.Args[1:]
	switch {
	case len(args) == 2 && args[0] == "exit":
		code, err := strconv.Atoi(args[1])
		if err != nil {
			fmt.Println("greeter: bad exit status:", err)
			os.Exit(64)
		}
		fmt.Println("greeter: exiting with", code)
		os.Exit(code)
	case len(args) == 1 && args[0] == "panic":
		panic("greeter: boom")
	default:
		fmt.Printf("hello from Go, %s\n", strings.Join(args, " and "))
	}
}
