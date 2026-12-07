package graalgo.go.intrinsics;

import java.util.Arrays;

/**
 * {@code syscall.AllThreadsSyscall}: the executor cannot run a call on every thread, so it says
 * so (gc's answer in a cgo binary) and runs nothing. A success after one thread would tell a
 * program that its privileges are dropped (PR_SET_NO_NEW_PRIVS, PR_CAPBSET_DROP) when they are not.
 */
public final class SyscallIntrinsicsTest {
    public void testACallForEveryThreadIsNotSupported() {
        // getpid, which would succeed if it were run: no node is needed because nothing runs.
        Object r = SyscallIntrinsics.syscall_runtime_doAllThreadsSyscall(null, 39, 0, 0, 0, 0, 0, 0);
        if (!Arrays.equals((Object[]) r, new Object[] {-1L, -1L, 95L})) {
            throw new AssertionError("want {-1, -1, ENOTSUP}, got " + Arrays.toString((Object[]) r));
        }
    }
}
