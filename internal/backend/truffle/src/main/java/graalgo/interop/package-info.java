/**
 * Go values exported to a polyglot host (ADR-0025 S2, truffle-design §5): the module object
 * ({@link graalgo.interop.GoModule}) an eval under {@code go.RunMain=false} returns, its package
 * objects, and the views that give a Go value of a static type the {@code InteropLibrary}
 * messages of its kind. Go values carry no type ({@code Slice}, {@code Flat}, {@code Long}
 * carriers), so the hot value classes export nothing: {@link graalgo.interop.ToInterop} wraps a
 * value with the type the boundary knows, and {@link graalgo.interop.ToGo} converts a host value
 * back to a Go type.
 *
 * <p>Views hold Go values and types only, never context state: the context's process (package
 * variables, the scheduler) is looked up when a message runs. Every message is a slow path behind
 * a {@code @TruffleBoundary}: the boundary is crossed per call, not per Go operation.
 *
 * <p>Concurrency: a view of a slice, map or struct pointer shares the Go value, and host access
 * races with the program's goroutines exactly as another goroutine's access would (Go's memory
 * model: a racy program is the program's fault).
 */
package graalgo.interop;
