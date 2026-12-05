import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

// Regression test for the lost-update race: the result must not depend on thread count
// or scheduling. Before the fix this failed on essentially every multi-threaded attempt.
class BatchTallyConcurrencyTest {

    @Test
    void manyThreadsGiveExactlyTheSingleThreadedResult() throws Exception {
        Path day = TestData.sampleDay();
        StressHarness.Expected expected = StressHarness.Expected.read(day);

        BatchTally.Settlement reference = new BatchTally(day).tally(1);
        assertEquals(expected.grandTotal(), reference.grandTotal());
        Map<String, Long> perDriver = new TreeMap<>(reference.totals());

        for (int attempt = 0; attempt < 50; attempt++) {
            for (int threads : new int[] {4, 16, 64}) {
                BatchTally.Settlement result = new BatchTally(day).tally(threads);
                assertEquals(expected.grandTotal(), result.grandTotal(), "grand total, " + threads + " threads");
                assertEquals(perDriver, new TreeMap<>(result.totals()), "per-driver totals, " + threads + " threads");
                assertEquals(expected.poolFares(), result.poolFares(), "pool fares, " + threads + " threads");
                assertEquals(expected.poolNotes(), result.poolNotes().size(), "pool notes, " + threads + " threads");
            }
        }
    }
}
