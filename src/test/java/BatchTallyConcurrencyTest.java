import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

// Regression test for the lost-update race: the result must not depend on thread count
// or scheduling. Before the fix this failed on essentially every multi-threaded attempt.
class BatchTallyConcurrencyTest {

    @Test
    void manyThreadsGiveExactlyTheSingleThreadedResult() throws Exception {
        String[] e = Files.readString(BatchTally.DATA.resolve("EXPECTED.txt")).trim().split(",");
        long expectedGrand = Long.parseLong(e[0]);
        long expectedPoolFares = Long.parseLong(e[1]);
        int expectedNotes = Integer.parseInt(e[2]);

        BatchTally.Settlement reference = new BatchTally().tally(1);
        assertEquals(expectedGrand, reference.grandTotal());
        Map<String, Long> perDriver = new TreeMap<>(reference.totals());

        for (int attempt = 0; attempt < 50; attempt++) {
            for (int threads : new int[] {4, 16, 64}) {
                BatchTally.Settlement job = new BatchTally().tally(threads);
                assertEquals(expectedGrand, job.grandTotal(), "grand total, " + threads + " threads");
                assertEquals(perDriver, new TreeMap<>(job.totals()), "per-driver totals, " + threads + " threads");
                assertEquals(expectedPoolFares, job.poolFares(), "pool fares, " + threads + " threads");
                assertEquals(expectedNotes, job.poolNotes().size(), "pool notes, " + threads + " threads");
            }
        }
    }
}
