import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

// The provided stress harness, moved out of the settlement job so production code does not
// carry test tooling. It runs the job many times and compares each result with the known
// correct answer in EXPECTED.txt. Output format is unchanged (scripts/stress-gate.sh parses it).
final class StressHarness {

    private StressHarness() {}

    // The known correct answer, as written by SampleDataGenerator.
    record Expected(long grandTotal, long poolFares, int poolNotes) {
        static Expected read(Path dataDir) throws IOException {
            String[] fields = Files.readString(dataDir.resolve("EXPECTED.txt")).trim().split(",");
            return new Expected(Long.parseLong(fields[0]), Long.parseLong(fields[1]), Integer.parseInt(fields[2]));
        }
    }

    static void stress(SettlementSettings settings, int runs, int threads) throws IOException, InterruptedException {
        Expected expected = Expected.read(settings.dataDir());
        BatchTally.READERS_OPENED.set(0);
        BatchTally.READERS_CLOSED.set(0);
        int wrong = 0;
        int crashedRuns = 0;
        int shown = 0;
        for (int i = 0; i < runs; i++) {
            // A worker failure reaches this thread through Future.get() as a
            // SettlementException, so a crash is counted for exactly the run it happened in.
            // (The original counted through a JVM-wide uncaught-exception handler, which would
            // also have counted failures on unrelated threads.)
            BatchTally.Settlement result;
            try {
                result = new BatchTally(settings).tally(threads);
            } catch (BatchTally.SettlementException e) {
                crashedRuns++;
                wrong++;
                if (shown++ < 10) System.out.println("run " + i + ": a worker failed: " + e.getMessage());
                continue;
            }
            long grand = result.grandTotal();
            boolean bad = grand != expected.grandTotal()
                    || result.poolFares() != expected.poolFares()
                    || result.poolNotes().size() != expected.poolNotes();
            if (bad) {
                wrong++;
                if (shown++ < 10) {
                    System.out.println("run " + i + ": grand " + grand + " (expected " + expected.grandTotal()
                            + "), pool fares " + result.poolFares() + " (expected " + expected.poolFares()
                            + "), pool settlement notes " + result.poolNotes().size()
                            + " (expected " + expected.poolNotes() + ")");
                }
            }
        }
        System.out.println("--- " + runs + " runs on " + threads + " threads: " + wrong + " wrong, "
                + crashedRuns + " with a crashed worker, " + (runs - wrong) + " correct");
        System.out.println("--- log readers opened: " + BatchTally.READERS_OPENED.get()
                + ", closed: " + BatchTally.READERS_CLOSED.get());
    }
}
