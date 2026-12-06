// Package wordfreq counts the words of a text.
package wordfreq

import (
	"bufio"
	"io"
	"slices"
	"strings"
	"unicode"
)

// Count is one word and how often it occurs.
type Count struct {
	Word string
	N    int
}

// Top returns the n most frequent words of r (case-folded, letters and
// digits only), most frequent first, ties in alphabetical order.
func Top(r io.Reader, n int) ([]Count, error) {
	freq := map[string]int{}
	sc := bufio.NewScanner(r)
	sc.Split(bufio.ScanWords)
	for sc.Scan() {
		w := strings.ToLower(strings.TrimFunc(sc.Text(), func(c rune) bool {
			return !unicode.IsLetter(c) && !unicode.IsDigit(c)
		}))
		if w != "" {
			freq[w]++
		}
	}
	if err := sc.Err(); err != nil {
		return nil, err
	}
	counts := make([]Count, 0, len(freq))
	for w, c := range freq {
		counts = append(counts, Count{w, c})
	}
	slices.SortFunc(counts, func(a, b Count) int {
		if a.N != b.N {
			return b.N - a.N
		}
		return strings.Compare(a.Word, b.Word)
	})
	return counts[:min(n, len(counts))], nil
}
