package graalgo.go.intrinsics;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.nodes.Node;
import graalgo.go.runtime.GoProcess;
import graalgo.syscall.Signals;

/**
 * The runtime half of {@code os/signal} (upstream runtime/sigqueue.go), here {@link Signals}:
 * the JVM's own signal handlers feed the queue {@code signal_recv} drains. Registered in
 * {@code internal/toolexec/intrinsics/registry.txt}; a signal the JVM owns (SIGQUIT, SIGSEGV,
 * ...) cannot be enabled, which is a fatal error naming it, never a silent no-op.
 */
final class SignalIntrinsics {
    private SignalIntrinsics() {}

    @TruffleBoundary
    static void os_signal_signal_enable(Node node, long sig) {
        String refused = Signals.enable((int) sig);
        if (refused != null) {
            throw GoProcess.get(node).fatal("os/signal: " + refused);
        }
    }

    @TruffleBoundary
    static void os_signal_signal_disable(Node node, long sig) {
        Signals.disable((int) sig);
    }

    @TruffleBoundary
    static void os_signal_signal_ignore(Node node, long sig) {
        Signals.ignore((int) sig);
    }

    @TruffleBoundary
    static boolean os_signal_signal_ignored(Node node, long sig) {
        return Signals.ignored((int) sig);
    }

    @TruffleBoundary
    static long os_signal_signal_recv(Node node) {
        return Signals.recv();
    }

    @TruffleBoundary
    static void os_signal_signalWaitUntilIdle(Node node) {
        Signals.waitUntilIdle();
    }
}
