package java_test

import (
	"errors"
	"graalgo/java"
	"graalgo/polyglot"
	"strings"
	"testing"
)

func TestClass(t *testing.T) {
	t.Parallel()
	c, err := java.Class("java.util.ArrayList")
	if err != nil {
		t.Fatal(err)
	}
	l, err := c.New()
	if err != nil {
		t.Fatal(err)
	}
	if v, err := l.Invoke("getClass"); err != nil || !strings.Contains(v.String(), "java.util.ArrayList") {
		t.Errorf("new ArrayList().getClass() = %v, %v", v, err)
	}
	nested, err := java.Class("java.util.AbstractMap$SimpleEntry")
	if err != nil {
		t.Fatalf("a nested class: %v", err)
	}
	e, err := nested.New("k", 1)
	if err != nil {
		t.Fatal(err)
	}
	if k, err := e.Invoke("getKey"); err != nil || k.String() != "k" {
		t.Errorf("SimpleEntry.getKey() = %v, %v", k, err)
	}
	for _, name := range []string{"java.util.NoSuchClass", "javafx.scene.Node", ""} {
		if _, err := java.Class(name); !errors.Is(err, polyglot.ErrAccess) {
			t.Errorf("Class(%q): %v, want ErrAccess", name, err)
		}
	}
}
