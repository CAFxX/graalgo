package graalgo.go.runtime;

import java.util.Objects;
import java.util.Random;
import java.util.StringJoiner;

/**
 * {@link Godebug}'s parsing against gc's ({@code parsedebugvars}/{@code parsegodebug}) and
 * GG-0068's rule: what gc ignores is ignored (unknown keys, fields without {@code =}, values
 * gc cannot parse). Whole programs: {@link GodebugBundleTest}.
 * verifies: GG-0068 (the parsing half; classification, the start-up failure of
 * unsupported knobs and gc's own fatal errors for a removed knob set to an old value
 * or cgocheck above 1 are not implemented, BUG-0141)
 */
public final class GodebugTest {
    private static final String KEY = "panicnil";

    private static void check(int want, int got, String what) {
        if (want != got) {
            throw new AssertionError(what + ": want " + want + " got " + got);
        }
    }

    private static void startup(int want, String def, String env) {
        check(want, Godebug.startup(KEY, def, env), "startup(def=" + def + ", env=" + env + ")");
    }

    private static void reparse(int want, String def, String env, int current) {
        check(want, Godebug.reparse(KEY, def, env, current),
                "reparse(def=" + def + ", env=" + env + ", current=" + current + ")");
    }

    public void testWhatGcIgnoresIsIgnored() {
        for (String env : new String[] {null, "", ",", "bogusknob=1", "panicnli=1", "PANICNIL=1", KEY,
                "panicnil=", "panicnil=abc", "panicnil=1.5", "panicnil=-", "panicnil=+",
                "panicnil= 1", "panicnil=99999999999999999999", "panicnil=2147483648",
                "panicnil=-2147483649", "panicnil=١٢٣"}) {
            startup(0, null, env);
            startup(7, "panicnil=7", env);
        }
    }

    public void testValues() {
        startup(1, null, "schedtrace=100,scheddetail=1,gctrace=1,panicnil=1");
        startup(0, null, "panicnil=1,panicnil=0");
        startup(1, null, "panicnil=1,");
        startup(2, null, "panicnil=2");
        startup(-1, null, "panicnil=-1");
        startup(3, null, "panicnil=+3");
        startup(Integer.MAX_VALUE, null, "panicnil=2147483647");
        startup(Integer.MIN_VALUE, null, "panicnil=-2147483648");
        startup(1, "panicnil=1", null);
        startup(0, "panicnil=1", "panicnil=0");
    }

    public void testReparseAfterAnEnvironmentChange() {
        reparse(0, "panicnil=1", "panicnil=0", 1);
        reparse(1, null, "panicnil=0,panicnil=1", 0);
        // The variable no longer names the key: the default decides, else 0.
        reparse(1, "panicnil=1", "", 0);
        reparse(1, "panicnil=0,panicnil=1", "gctrace=1", 0);
        reparse(0, null, "", 1);
        // The deciding setting does not parse: unchanged.
        reparse(5, "panicnil=1", "panicnil=0,panicnil=x", 5);
        reparse(5, "panicnil=x", "", 5);
    }

    /** Random lists: the last field of the key whose value parses decides at startup. */
    public void testLastParsableSettingDecides() {
        Random rnd = new Random(68);
        String[] bad = {"", "x", "1.0", "0x1", "4294967296"};
        for (int run = 0; run < 2000; run++) {
            StringJoiner env = new StringJoiner(",");
            Integer expected = null;
            for (int i = rnd.nextInt(8); i > 0; i--) {
                int v = rnd.nextBoolean() ? rnd.nextInt(5) - 2 : rnd.nextInt();
                switch (rnd.nextInt(4)) {
                    case 0 -> {
                        env.add(KEY + "=" + v);
                        expected = v;
                    }
                    case 1 -> env.add(KEY + "=" + bad[rnd.nextInt(bad.length)]);
                    case 2 -> env.add("other" + rnd.nextInt(3) + "=" + v);
                    default -> env.add(rnd.nextBoolean() ? KEY : "");
                }
            }
            startup(Objects.requireNonNullElse(expected, 0), null, env.toString());
        }
    }
}
