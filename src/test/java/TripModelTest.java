import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TripModelTest {

    // One sample of every kind of trip. When a kind is added to Trip's permits list,
    // sampleCoversEveryKindOfTrip fails until a sample is added here, and the sample then
    // proves the new kind is wired into parsing.
    static final List<Trip> ONE_OF_EACH_KIND = List.of(
            new Trip.Standard("DRIVER_01", "T001-01", 1000),
            new Trip.Pool("DRIVER_01", "T001-02", 1000));

    @Test
    void sampleCoversEveryKindOfTrip() {
        Set<Class<?>> sampled = ONE_OF_EACH_KIND.stream().map(Object::getClass).collect(Collectors.toSet());
        Set<Class<?>> permitted = Set.of(Trip.class.getPermittedSubclasses());
        assertEquals(permitted, sampled, "add a sample of every kind of Trip to ONE_OF_EACH_KIND");
    }

    // Guards the one place the compiler cannot check: text in a log file -> kind of trip.
    @Test
    void everyKindParsesFromItsOwnTypeCode() {
        for (Trip sample : ONE_OF_EACH_KIND) {
            String line = sample.driver() + "," + sample.tripId() + "," + sample.typeCode() + "," + sample.fare();
            assertEquals(sample, BatchTally.parseLine(line), "parse round-trip for " + sample.typeCode());
        }
    }

    // The settlement rules are a pure function, so they can be checked directly.
    @Test
    void settlementRules() {
        assertEquals(new BatchTally.TripSettlement(1599, 0, Optional.empty()),
                BatchTally.settle(new Trip.Standard("D", "T1", 1999)));   // 1599.2 -> 1599
        assertEquals(new BatchTally.TripSettlement(1399, 1999,
                        Optional.of("Pool trip T2 for D: fare 1999, driver share 70%")),
                BatchTally.settle(new Trip.Pool("D", "T2", 1999)));       // 1399.3 -> 1399
    }

    @Test
    void aFareTooLargeToSettleIsAnErrorNotAWrongNumber() {
        assertThrows(ArithmeticException.class,
                () -> BatchTally.settle(new Trip.Standard("D", "T1", Long.MAX_VALUE / 10)));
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
    void overflowingFareStopsTheRunWithItsLocation() throws Exception {
        Files.writeString(dir.resolve("a.log"), "D,T1,STANDARD," + Long.MAX_VALUE + "\n");
        var e = assertThrows(BatchTally.SettlementException.class, () -> new BatchTally(dir).tally(1));
        assertTrue(e.getMessage().contains("a.log line 1"), e.getMessage());
    }
}
