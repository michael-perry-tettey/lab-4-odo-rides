import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReconciliationTest {

    @TempDir Path dir;

    // A re-sent or copied log would otherwise pay every trip in it twice.
    @Test
    void sameTripInTwoFilesIsRefused() throws Exception {
        Files.writeString(dir.resolve("trips_003.log"), "DRIVER_01,T003-01,STANDARD,1000\n");
        Files.writeString(dir.resolve("trips_003_resent.log"), "DRIVER_01,T003-01,STANDARD,1000\n");
        var e = assertThrows(BatchTally.SettlementException.class, () -> new BatchTally(dir).tally(4));
        assertTrue(e.getMessage().contains("T003-01"), e.getMessage());
        assertTrue(e.getMessage().contains("refusing to pay it twice"), e.getMessage());
    }

    @Test
    void sameTripTwiceInOneFileIsRefused() throws Exception {
        Files.writeString(dir.resolve("a.log"), "D1,T1,POOL,1000\nD1,T1,POOL,1000\n");
        var e = assertThrows(BatchTally.SettlementException.class, () -> new BatchTally(dir).tally(1));
        assertTrue(e.getMessage().contains("a.log line 2"), e.getMessage());
    }

    @Test
    void statementsBreakDownExactlyWhatEachDriverIsPaid() throws Exception {
        Files.writeString(dir.resolve("a.log"), "D1,T1,STANDARD,1000\nD1,T2,POOL,2000\nD2,T3,POOL,1500\n");
        Files.writeString(dir.resolve("b.log"), "D1,T4,STANDARD,500\n");
        BatchTally.Settlement s = new BatchTally(dir).tally(2);

        DriverStatement d1 = s.statements().get("D1");
        assertEquals(Map.of("STANDARD", 2, "POOL", 1), d1.tripsByKind());
        assertEquals(3500, d1.grossFares());
        assertEquals(s.totals().get("D1"), d1.earned());

        assertEquals(List.of(
                "driver,trips_POOL,trips_STANDARD,total_trips,gross_fares_pesewas,earned_pesewas",
                "D1,1,2,3,3500,2600",
                "D2,1,0,1,1500,1050",
                "TOTAL,2,2,4,5000,3650"), DriverStatement.toCsv(s.statements().values()));
    }

    // On the real day's data the statement must agree with the reported totals, driver by driver,
    // and account for every trip line in the logs.
    @Test
    void statementsAgreeWithTotalsOnTheSampleData() throws Exception {
        Path day = TestData.sampleDay();
        BatchTally.Settlement s = new BatchTally(day).tally(16);
        assertEquals(s.totals().keySet(), s.statements().keySet());
        s.totals().forEach((driver, pesewas) -> assertEquals(pesewas, s.statements().get(driver).earned(), driver));

        long tripLines = 0;
        for (Path log : BatchTally.listData(day)) {
            try (var lines = Files.lines(log)) {
                tripLines += lines.filter(line -> !line.isBlank()).count();
            }
        }
        int settledTrips = s.statements().values().stream().mapToInt(DriverStatement::totalTrips).sum();
        assertEquals(tripLines, settledTrips);
    }
}
