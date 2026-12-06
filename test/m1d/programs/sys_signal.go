// sys_signal.go — os/signal: Notify for a signal sent to self, Ignore,
// Reset, NotifyContext. A server's graceful shutdown path.
package main

import (
	"context"
	"fmt"
	"os"
	"os/signal"
	"syscall"
)

func main() {
	c := make(chan os.Signal, 1)
	signal.Notify(c, syscall.SIGUSR1)
	syscall.Kill(syscall.Getpid(), syscall.SIGUSR1)
	fmt.Println("got", <-c)
	signal.Stop(c)

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM)
	syscall.Kill(syscall.Getpid(), syscall.SIGTERM)
	<-ctx.Done()
	fmt.Println("ctx", ctx.Err())
	stop()

	signal.Ignore(syscall.SIGUSR2)
	fmt.Println("ignored", signal.Ignored(syscall.SIGUSR2))
	syscall.Kill(syscall.Getpid(), syscall.SIGUSR2)
	signal.Reset(syscall.SIGUSR2)
	fmt.Println("done")
}
