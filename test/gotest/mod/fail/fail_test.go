package fail

import (
	"errors"
	"fmt"
	"testing"
)

func TestError(t *testing.T) {
	t.Errorf("wrong: %v", errors.New("boom"))
	t.Error("and", 2)
}

func TestSub(t *testing.T) {
	t.Run("ok", func(t *testing.T) {})
	t.Run("bad", func(t *testing.T) { t.Fatal("bad sub") })
}

func TestPass(t *testing.T) {}

func Example_bad() {
	fmt.Println("got")
	// Output: want
}
