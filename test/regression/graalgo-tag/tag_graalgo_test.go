//go:build graalgo

package tag

import (
	"fmt"
	"graalgo/java"
	"graalgo/polyglot"
)

const toolchain = "graalgo"

func callOut() error {
	m, err := java.Class("java.lang.Math")
	if err != nil {
		return err
	}
	r, err := m.Invoke("abs", -3)
	if err != nil {
		return err
	}
	if n, err := polyglot.As[int](r); err != nil || n != 3 {
		return fmt.Errorf("Math.abs(-3) = %d, %v", n, err)
	}
	return nil
}
