// Command go-run greets its arguments. A trailing "!" makes it exit with
// status 3 after the greeting: a plain program, run unchanged by `go run`
// (gc) and `graalgo run`, whose exit status the go command passes on.
package main

import (
	"fmt"
	"os"
	"strings"
)

func main() {
	names := os.Args[1:]
	shout := len(names) > 0 && names[len(names)-1] == "!"
	if shout {
		names = names[:len(names)-1]
	}
	fmt.Printf("hello, %s\n", strings.Join(names, " and "))
	if shout {
		os.Exit(3)
	}
}
