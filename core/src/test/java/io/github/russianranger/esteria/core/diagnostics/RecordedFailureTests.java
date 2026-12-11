package io.github.russianranger.esteria.core.diagnostics;

/** The line Setup shows for a recorded failure, from the record formats the app has written. */
public final class RecordedFailureTests {
    private static void check(boolean value, String reason) { if (!value) throw new AssertionError(reason); }
    private static void same(String actual, String expected) {
        check(expected.equals(actual), "expected \"" + expected + "\" but read \"" + actual + "\"");
    }

    public static void main(String[] args) {
        // The chain format (ImportDiagnostics.failure): a leading newline, then relation=class: message.
        same(RecordedFailure.message("\nfailure=java.io.IOException: Stock client preparation: Wow.exe: No VERSIONINFO resource in Wow.exe\n"
            + " at io.github.russianranger.esteria.runtime.StockClientSetup.run(StockClientSetup.java:85)\n"
            + " at java.lang.Thread.run(Thread.java:1012)", 240),
            "Stock client preparation: Wow.exe: No VERSIONINFO resource in Wow.exe");
        // The older plain format.
        same(RecordedFailure.message("java.io.IOException: This client does not fit the Stock 3.3.5a template: Wow.exe: x\n at a.b(c.java:1)", 240),
            "This client does not fit the Stock 3.3.5a template: Wow.exe: x");
        // Wrapped classes and nested classes.
        same(RecordedFailure.message("\nfailure=java.util.concurrent.ExecutionException: java.io.IOException: disk full", 240), "disk full");
        same(RecordedFailure.message("failure=io.github.russianranger.esteria.core.importer.LinkedClient$Unavailable: The SD card is not inserted", 240),
            "The SD card is not inserted");
        // A link without a message gives way to the next one that has one.
        same(RecordedFailure.message("\nfailure=java.lang.RuntimeException: null\n at x.y(z.java:2)\ncause=java.io.IOException: the real reason", 240),
            "the real reason");
        same(RecordedFailure.message("\nfailure=java.lang.IllegalStateException\ncause=java.io.EOFException: truncated record", 240), "truncated record");
        // A message that is not a class keeps its own colons.
        same(RecordedFailure.message("Prepare the Esteria server first: the lock is missing", 240), "Prepare the Esteria server first: the lock is missing");
        // Nothing to show.
        same(RecordedFailure.message(null, 240), "");
        same(RecordedFailure.message("", 240), "");
        same(RecordedFailure.message("\n\n[exception chain truncated]", 240), "");
        same(RecordedFailure.message("\nfailure=java.io.IOException", 240), "");
        // Long messages are bounded.
        same(RecordedFailure.message("failure=java.io.IOException: " + "a".repeat(300), 10), "aaaaaaaaaa…");
        System.out.println("RecordedFailureTests passed");
    }
}
