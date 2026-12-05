import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TripModelTest {

    // Guards the one place the compiler cannot check: every permitted kind of Trip must
    // be reachable from its log type code. Adding a record without a parse case fails here.
    @Test
    void everyKindOfTripCanBeParsedFromItsOwnTypeCode() throws Exception {
        for (Class<?> kind : Trip.class.getPermittedSubclasses()) {
            Trip sample = (Trip) kind.getDeclaredConstructor(String.class, String.class, long.class)
                    .newInstance("DRIVER_01", "T001-01", 1000L);
            Trip parsed = BatchTally.parseLine("DRIVER_01,T001-01," + sample.typeCode() + ",1000");
            assertEquals(sample, parsed, "parse round-trip for " + kind.getSimpleName());
        }
    }

    @Test
    void parsesKnownTypes() {
        assertInstanceOf(Trip.Standard.class, BatchTally.parseLine("DRIVER_01,T1,STANDARD,2000"));
        assertInstanceOf(Trip.Pool.class, BatchTally.parseLine("DRIVER_01,T1,POOL,2000"));
    }

    @TempDir Path dir;

    // The bug that cost a week: an unknown type used to be skipped without a word.
    @Test
    void unknownTripTypeStopsTheRunInsteadOfBeingSkipped() throws Exception {
        Files.writeString(dir.resolve("a.log"), "DRIVER_01,T1,STANDARD,1000\nDRIVER_01,T2,DELIVERY,1500\n");
        var e = assertThrows(BatchTally.SettlementException.class, () -> new BatchTally(dir).tally(2));
        assertTrue(e.getMessage().contains("a.log line 2"), e.getMessage());
        assertTrue(e.getMessage().contains("unknown trip type \"DELIVERY\""), e.getMessage());
    }

    @Test
    void sharesTruncateToWholePesewasPerTripLikeTheOriginal() throws Exception {
        Files.writeString(dir.resolve("a.log"), "D,T1,STANDARD,1999\nD,T2,POOL,1999\n");
        BatchTally.Settlement s = new BatchTally(dir).tally(1);
        assertEquals(1599 + 1399, s.totals().get("D"));   // 1599.2 -> 1599, 1399.3 -> 1399
    }
}
