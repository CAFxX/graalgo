//go:build !gotestplant

package calc

// offset is 1 in the gate's planted build (offset_plant.go): the gate must
// report that build as diverging from gc's.
const offset = 0
