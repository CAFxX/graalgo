package graalgo.go.runtime;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * A program's environment ({@link Environ}) over random host blocks and embedder policies: it
 * holds exactly the allowed variables, keeps the host block's order and bytes where the block has
 * a variable with its allowed value, and is the block itself when the policy inherits it.
 */
public final class EnvironTest {
    private static final long SEED = 0xe417L;
    private static final int ROUNDS = 3_000;
    private static final String[] NAMES = {"A", "B", "PATH", "GODEBUG", "é", "a b", "LONG_NAME_7"};

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("seed " + SEED + ": " + what);
        }
    }

    /** A block entry: a variable with random value bytes (no NUL; '=' and bad UTF-8 included). */
    private static byte[] entry(Random r, String name) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.writeBytes((name + "=").getBytes(StandardCharsets.UTF_8));
        byte[] alphabet = {'x', 'y', '=', ' ', (byte) 0xc3, (byte) 0xa9, (byte) 0xff};
        for (int i = r.nextInt(4); i > 0; i--) {
            b.write(alphabet[r.nextInt(alphabet.length)]);
        }
        return b.toByteArray();
    }

    private static byte[] block(List<byte[]> entries) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (byte[] e : entries) {
            b.writeBytes(e);
            b.write(0);
        }
        return b.toByteArray();
    }

    private static String name(byte[] e) {
        String s = new String(e, StandardCharsets.UTF_8);
        return s.substring(0, s.indexOf('='));
    }

    private static String decodedValue(byte[] e) {
        String s = new String(e, StandardCharsets.UTF_8);
        return s.substring(s.indexOf('=') + 1);
    }

    /** What the JDK reads from the block: the first entry of every name. */
    private static Map<String, byte[]> inherited(List<byte[]> entries) {
        Map<String, byte[]> first = new LinkedHashMap<>();
        for (byte[] e : entries) {
            first.putIfAbsent(name(e), e);
        }
        return first;
    }

    public void testInheritedEnvironmentIsTheBlock() {
        Random r = new Random(SEED);
        for (int round = 0; round < ROUNDS; round++) {
            List<String> names = new ArrayList<>(Arrays.asList(NAMES));
            java.util.Collections.shuffle(names, r);
            List<byte[]> entries = names.subList(0, r.nextInt(names.size() + 1)).stream()
                    .map(n -> entry(r, n)).toList();
            Map<String, String> allowed = new HashMap<>();
            entries.forEach(e -> allowed.put(name(e), decodedValue(e)));
            List<byte[]> got = Environ.of(allowed, block(entries), StandardCharsets.UTF_8).entries();
            check(got.size() == entries.size(), "round " + round + " size " + got.size());
            for (int i = 0; i < got.size(); i++) {
                check(Arrays.equals(got.get(i), entries.get(i)), "round " + round + " entry " + i);
            }
        }
    }

    public void testOnlyAllowedVariablesInBlockOrderThenByName() {
        Random r = new Random(SEED + 1);
        for (int round = 0; round < ROUNDS; round++) {
            List<byte[]> entries = new ArrayList<>();
            for (int i = r.nextInt(10); i > 0; i--) {
                entries.add(entry(r, NAMES[r.nextInt(NAMES.length)]));
            }
            // A policy: some inherited variables kept, some overridden, some of the embedder's own.
            Map<String, String> allowed = new HashMap<>();
            for (Map.Entry<String, byte[]> v : inherited(entries).entrySet()) {
                switch (r.nextInt(3)) {
                    case 0 -> allowed.put(v.getKey(), decodedValue(v.getValue()));
                    case 1 -> allowed.put(v.getKey(), "own" + r.nextInt(3));
                    default -> { }
                }
            }
            if (r.nextBoolean()) {
                allowed.put(r.nextBoolean() ? "EMBEDDER" : "ZED", r.nextBoolean() ? "" : "v=é");
            }
            // The model: block entries holding their allowed value, then the rest by name.
            List<byte[]> want = new ArrayList<>();
            TreeMap<String, String> rest = new TreeMap<>(allowed);
            for (byte[] e : entries) {
                if (decodedValue(e).equals(rest.get(name(e)))) {
                    rest.remove(name(e));
                    want.add(e);
                }
            }
            rest.forEach((n, v) -> want.add((n + "=" + v).getBytes(StandardCharsets.UTF_8)));
            // Malformed block entries are not variables.
            List<byte[]> noisy = new ArrayList<>(entries);
            noisy.add(r.nextInt(noisy.size() + 1), "no-equals".getBytes(StandardCharsets.UTF_8));
            noisy.add(r.nextInt(noisy.size() + 1), "=no-name".getBytes(StandardCharsets.UTF_8));
            noisy.add(r.nextInt(noisy.size() + 1), new byte[0]);
            byte[] block = block(noisy);
            if (r.nextBoolean()) {
                block = Arrays.copyOf(block, block.length - 1); // an unterminated last entry
            }
            Environ env = Environ.of(allowed, block, StandardCharsets.UTF_8);
            check(env.entries().size() == allowed.size(), "round " + round + ": one entry per allowed variable");
            for (int i = 0; i < want.size(); i++) {
                check(Arrays.equals(env.entries().get(i), want.get(i)), "round " + round + " entry " + i);
            }
            for (byte[] e : want) {
                check(Arrays.equals(env.value(name(e)), Arrays.copyOfRange(e, indexOfEquals(e) + 1, e.length)),
                        "round " + round + " value of " + name(e));
                check(env.text(name(e)).equals(decodedValue(e)), "round " + round + " text of " + name(e));
            }
            check(env.value("UNSET").length == 0 && env.value("PAT").length == 0, "unset is empty");
        }
    }

    private static int indexOfEquals(byte[] e) {
        for (int i = 0;; i++) {
            if (e[i] == '=') {
                return i;
            }
        }
    }

    /** Over this process's real block: inheriting gives every variable, allowing nothing none. */
    public void testThisProcess() {
        Map<String, String> host = System.getenv();
        Environ all = Environ.of(host);
        check(all.entries().size() == host.size(), all.entries().size() + " of " + host.size());
        check(Environ.of(Map.of()).entries().isEmpty(), "no variable is allowed");
        Environ own = Environ.of(Map.of("GRAALGO_ENVIRON_TEST", "1"));
        check(own.entries().size() == 1 && own.text("GRAALGO_ENVIRON_TEST").equals("1"), "the embedder's own");
        check(own.text("PATH").isEmpty(), "the host's PATH is not allowed");
    }

    /** The JDK reports a block's {@code =x} as the variable of the empty name: it is one. */
    public void testTheEmptyName() {
        byte[] block = "=x\0A=1\0".getBytes(StandardCharsets.UTF_8);
        List<byte[]> got = Environ.of(Map.of("", "x", "A", "1"), block, StandardCharsets.UTF_8).entries();
        check(got.size() == 2 && new String(got.get(0), StandardCharsets.UTF_8).equals("=x"), "the empty name");
    }

    public void testUnrepresentableVariablesAreRefused() {
        for (Map<String, String> bad : List.of(Map.of("a=b", "v"), Map.of("a\0", "v"),
                Map.of("a", "v\0"))) {
            try {
                Environ.of(bad, new byte[0], StandardCharsets.UTF_8);
            } catch (IllegalArgumentException expected) {
                continue;
            }
            check(false, "accepted " + bad);
        }
    }
}
