package graalgo.launcher;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

/**
 * {@link BundleMain#readBundle} is the embedders' way to the bundle of a linked executable: it
 * returns exactly the bundle bytes of a well-formed file and reports every malformed one as an
 * {@link IOException} (an embedder's process must not end because one file is bad).
 */
public final class BundleReadTest {
    private static final long SEED = 0x0B0D1EL;

    /** A linked-executable image: stub, bundle, then the trailer with the given fields. */
    private static byte[] image(byte[] stub, byte[] bundle, long offset, long length, String magic) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(stub);
        out.writeBytes(bundle);
        ByteBuffer t = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
        t.putLong(offset).putLong(length).put(magic.getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(t.array());
        return out.toByteArray();
    }

    private static IOException readFails(byte[] image) throws IOException {
        Path f = Files.createTempFile("bundle-read", ".bin");
        try {
            Files.write(f, image);
            BundleMain.readBundle(f.toString());
        } catch (IOException e) {
            return e;
        } finally {
            Files.delete(f);
        }
        throw new AssertionError("a malformed executable was read");
    }

    public void testReadsExactlyTheBundleOfRandomImages() throws IOException {
        Random rnd = new Random(SEED);
        for (int i = 0; i < 50; i++) {
            byte[] stub = new byte[rnd.nextInt(64)];
            byte[] bundle = new byte[rnd.nextInt(256)];
            rnd.nextBytes(stub);
            rnd.nextBytes(bundle);
            Path f = Files.createTempFile("bundle-read", ".bin");
            try {
                Files.write(f, image(stub, bundle, stub.length, bundle.length, "GGB1"));
                byte[] got = BundleMain.readBundle(f.toString());
                if (!Arrays.equals(bundle, got)) {
                    throw new AssertionError("seed " + SEED + " image " + i + ": bundle differs");
                }
            } finally {
                Files.delete(f);
            }
        }
    }

    public void testMalformedExecutablesAreIoExceptionsNamingTheFile() throws IOException {
        byte[] b = {1, 2, 3};
        String[] want = {"too short", "no program bundle trailer", "does not describe", "does not describe",
            "does not describe", "does not describe"};
        byte[][] bad = {
            new byte[19],
            image(new byte[4], b, 4, 3, "GGB2"),
            image(new byte[4], b, 5, 3, "GGB1"),
            image(new byte[4], b, 4, 4, "GGB1"),
            image(new byte[4], b, -1, 3, "GGB1"),
            image(new byte[4], b, 4, -3, "GGB1"),
        };
        for (int i = 0; i < bad.length; i++) {
            String msg = readFails(bad[i]).getMessage();
            if (!msg.contains(want[i]) || !msg.contains("bundle-read")) {
                throw new AssertionError("case " + i + ": " + msg);
            }
        }
    }

    public void testMissingFileIsIoException() {
        try {
            BundleMain.readBundle("/nonexistent/graalgo/executable");
        } catch (IOException e) {
            return;
        }
        throw new AssertionError("a missing file was read");
    }
}
