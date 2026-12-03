package boom

// Deref panics on nil.
func Deref(p *int) int { return *p }
