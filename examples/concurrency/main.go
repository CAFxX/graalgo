// Command concurrency runs a worker pool, a pipeline and a cancelled context
// with goroutines, channels, sync and select. Its output does not depend on
// scheduling, so it is the same under gc and graalgo.
package main

import (
	"context"
	"fmt"
	"sync"
	"sync/atomic"
)

func main() {
	// Worker pool: squares in parallel, collected in order by index.
	jobs := make(chan int)
	squares := make([]int, 8)
	var wg sync.WaitGroup
	for range 4 {
		wg.Go(func() {
			for i := range jobs {
				squares[i] = i * i
			}
		})
	}
	for i := range squares {
		jobs <- i
	}
	close(jobs)
	wg.Wait()
	fmt.Println("squares:", squares)

	// Pipeline: generate -> double -> sum, each stage a goroutine.
	gen := func(n int) <-chan int {
		out := make(chan int)
		go func() {
			defer close(out)
			for i := 1; i <= n; i++ {
				out <- i
			}
		}()
		return out
	}
	double := func(in <-chan int) <-chan int {
		out := make(chan int)
		go func() {
			defer close(out)
			for v := range in {
				out <- 2 * v
			}
		}()
		return out
	}
	sum := 0
	for v := range double(gen(100)) {
		sum += v
	}
	fmt.Println("pipeline sum:", sum)

	// A mutex-free counter shared by 100 goroutines.
	var n atomic.Int64
	var wg2 sync.WaitGroup
	for range 100 {
		wg2.Go(func() { n.Add(1) })
	}
	wg2.Wait()
	fmt.Println("atomic counter:", n.Load())

	// select on a cancelled context.
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan string)
	go func() {
		<-ctx.Done()
		done <- ctx.Err().Error()
	}()
	cancel()
	select {
	case msg := <-done:
		fmt.Println("worker stopped:", msg)
	}
}
