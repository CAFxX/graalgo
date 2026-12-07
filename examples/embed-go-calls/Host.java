import graalgo.launcher.BundleMain;
import graalgo.launcher.GoPolyglot;
import java.io.IOException;
import java.util.Map;
import java.util.TreeMap;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.ByteSequence;
import org.graalvm.polyglot.proxy.ProxyArray;

/**
 * A Java application that loads a compiled Go program as a library and calls
 * into it. Usage: {@code Host <program linked by graalgo build>}.
 *
 * <p>What this shows: with the option {@code go.RunMain=false}, evaluating the
 * program's bundle initializes its packages and returns the module object, whose
 * members are the packages by import path. Go functions are executable values,
 * variables are readable and writable, constants readable; pointers to structs,
 * slices and maps are views of the program's own data; a returned
 * {@code error} and a panic are exceptions.
 */
public final class Host {
    private Host() {}

    public static void main(String[] args) throws IOException {
        String exe = args[0];
        Source program = Source.newBuilder("go", ByteSequence.create(BundleMain.readBundle(exe)), exe)
                .mimeType("application/x-graalgo-bundle").buildLiteral();
        try (Context context = GoPolyglot.newContextBuilder(1, new String[] {exe})
                .option("go.RunMain", "false")
                .build()) {
            Value go = context.eval(program).getMember("main");

            Value cart = go.invokeMember("NewCart");
            go.invokeMember("Add", cart, "tea", 7);
            go.invokeMember("Add", cart, "cake", 5);
            Value items = cart.getMember("Items");
            for (long i = 0; i < items.getArraySize(); i++) {
                Value item = items.getArrayElement(i);
                System.out.println("item: " + item.getMember("Name").asString() + " " + item.getMember("Price").asInt());
            }
            go.putMember("Discount", 25);
            System.out.println("total: " + go.invokeMember("Total", cart).asInt() + " " + go.getMember("Currency").asString());

            Map<String, Integer> counts = new TreeMap<>();
            Value entries = go.invokeMember("WordCounts", "to be or not to be").getHashEntriesIterator();
            while (entries.hasIteratorNextElement()) {
                Value entry = entries.getIteratorNextElement();
                counts.put(entry.getArrayElement(0).asString(), entry.getArrayElement(1).asInt());
            }
            System.out.println("words: " + counts);

            // A host array is copied into the Go slice the function takes.
            Value squares = go.invokeMember("Squares", ProxyArray.fromArray(1, 2, 3));
            System.out.println("squares: " + squares.getArrayElement(0).asInt() + " " + squares.getArrayElement(1).asInt()
                    + " " + squares.getArrayElement(2).asInt());

            Value next = go.invokeMember("Counter");
            next.execute();
            System.out.println("counter: " + next.execute().asInt());

            try {
                go.invokeMember("Add", cart, "refund", -1);
            } catch (PolyglotException e) {
                System.out.println("error: " + e.getMessage());
            }
            try {
                go.invokeMember("Check", -1);
            } catch (PolyglotException e) {
                System.out.println("exception: " + e.getMessage());
            }
            System.out.println("items after the failures: " + cart.getMember("Items").getArraySize());
        }
    }
}
