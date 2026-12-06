// Command stdlib exercises a slice of the standard library that real programs
// use: encoding/json, text/template, regexp, time (fixed instants), sort-free
// formatting and errors wrapping.
package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"regexp"
	"strings"
	"text/template"
	"time"
)

type Order struct {
	ID    int       `json:"id"`
	Item  string    `json:"item"`
	Qty   int       `json:"qty,omitempty"`
	Due   time.Time `json:"due"`
	Notes []string  `json:"notes"`
}

func main() {
	in := `{"id": 7, "item": "widget", "qty": 3, "due": "2026-12-24T10:30:00Z", "notes": ["fragile", "gift"]}`
	var o Order
	if err := json.Unmarshal([]byte(in), &o); err != nil {
		fmt.Println("decode:", err)
		return
	}
	out, _ := json.MarshalIndent(o, "", "  ")
	fmt.Println(string(out))
	fmt.Println("due weekday:", o.Due.Weekday(), "in 36h:", o.Due.Add(36*time.Hour).Format(time.RFC1123))

	t := template.Must(template.New("o").Funcs(template.FuncMap{"upper": strings.ToUpper}).
		Parse("order {{.ID}}: {{.Qty}} x {{upper .Item}}{{range $i, $n := .Notes}}{{if $i}},{{end}} [{{$n}}]{{end}}\n"))
	if err := t.Execute(os.Stdout, o); err != nil {
		fmt.Println("template:", err)
	}

	re := regexp.MustCompile(`(\w+)@(\w+)\.com`)
	fmt.Println(re.ReplaceAllString("mail ann@example.com or bob@test.com", "$2:$1"))

	_, err := os.ReadFile("/nonexistent/file")
	wrapped := fmt.Errorf("loading config: %w", err)
	fmt.Println(wrapped, errors.Is(wrapped, fs.ErrNotExist))
	var bad Order
	fmt.Println(json.Unmarshal([]byte(`{"id": "x"}`), &bad))
}
