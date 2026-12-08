package graalgo.go.runtime;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The environment a Go program starts with: exactly the variables the embedder's policy gives
 * the language ({@code TruffleLanguage.Env.getEnvironment()}), as gc's {@code key=value} byte
 * strings.
 *
 * <p>gc reads the kernel's environment block; the policy's map has no order, and its Java strings
 * need not hold a value's bytes. So where the host's block has an allowed variable with the
 * allowed value, the block's order and bytes are kept; the other variables (the embedder's own)
 * follow, sorted by name. The block is never a source of variables, only of their order and
 * bytes.
 */
public final class Environ {
    private final List<byte[]> entries;

    private Environ(List<byte[]> entries) {
        this.entries = List.copyOf(entries);
    }

    /** The environment of a context whose policy allows {@code allowed}, in this process. */
    public static Environ of(Map<String, String> allowed) {
        if (Boolean.getBoolean("graalgo.srSignumAdded")) {
            // graalgo-bundle-run's, for the JVM (graalgo.syscall.Signals): the program was not
            // started with it, and its children get their own.
            allowed = new TreeMap<>(allowed);
            allowed.remove("_JAVA_SR_SIGNUM", System.getenv("_JAVA_SR_SIGNUM"));
        }
        byte[] block = new byte[0];
        if (!allowed.isEmpty()) {
            try {
                block = Files.readAllBytes(Path.of("/proc/self/environ"));
            } catch (IOException e) {
                // No block to take the order from: every variable follows, sorted.
            }
        }
        // The charset the JDK decoded the block with, which the policy's inherited strings come from.
        return of(allowed, block, Charset.forName(System.getProperty("sun.jnu.encoding")));
    }

    /** {@link #of(Map)} over the host's NUL-separated {@code block}, decoded with {@code charset}. */
    static Environ of(Map<String, String> allowed, byte[] block, Charset charset) {
        TreeMap<String, String> rest = new TreeMap<>(allowed);
        List<byte[]> out = new ArrayList<>(rest.size());
        for (int start = 0, end = 0; end < block.length; start = ++end) {
            while (end < block.length && block[end] != 0) {
                end++;
            }
            int eq = indexOf(block, (byte) '=', start, end);
            if (eq < 0) {
                continue; // not a variable (the JDK reports none for it either)
            }
            String name = new String(block, start, eq - start, charset);
            // The first entry holding the allowed value: gc and the JDK both take a name's first.
            if (new String(block, eq + 1, end - eq - 1, charset).equals(rest.get(name))) {
                rest.remove(name);
                out.add(Arrays.copyOfRange(block, start, end));
            }
        }
        rest.forEach((name, value) -> {
            if (name.indexOf('=') >= 0 || name.indexOf(0) >= 0 || value.indexOf(0) >= 0) {
                throw new IllegalArgumentException("not an environment variable: \"" + name + "\"");
            }
            out.add((name + "=" + value).getBytes(StandardCharsets.UTF_8));
        });
        return new Environ(out);
    }

    private static int indexOf(byte[] b, byte c, int from, int to) {
        for (int i = from; i < to; i++) {
            if (b[i] == c) {
                return i;
            }
        }
        return -1;
    }

    /** The {@code key=value} strings, in order. The arrays are Go string storage: never written. */
    public List<byte[]> entries() {
        return entries;
    }

    /** The bytes of the value of {@code name}; empty if it is unset. */
    public byte[] value(String name) {
        byte[] prefix = (name + "=").getBytes(StandardCharsets.UTF_8);
        for (byte[] e : entries) {
            if (e.length >= prefix.length && Arrays.equals(e, 0, prefix.length, prefix, 0, prefix.length)) {
                return Arrays.copyOfRange(e, prefix.length, e.length);
            }
        }
        return new byte[0];
    }

    /** {@link #value} as a Java string, for the runtime's own settings. */
    public String text(String name) {
        return new String(value(name), StandardCharsets.UTF_8);
    }
}
