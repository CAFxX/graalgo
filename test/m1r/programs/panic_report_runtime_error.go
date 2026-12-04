package main

// Error() raising a runtime error while the report is rendered: gc names the type.

type e struct{ s []int }

func (x e) Error() string { i := 5; _ = x.s[i]; return "" }

func main() { panic(e{}) }
