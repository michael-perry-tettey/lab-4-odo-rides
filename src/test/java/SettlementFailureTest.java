import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

// A settlement that cannot account for every trip must fail, never return partial totals.
class SettlementFailureTest {

    @TempDir Path dir;

    private void log(String name, String content) throws Exception {
        Files.writeString(dir.resolve(name), content);
    }

    @Test
    void goodFilesSettle() throws Exception {
        log("a.log", "DRIVER_01,T1,STANDARD,1000\nDRIVER_01,T2,POOL,1000\n");
        log("b.log", "DRIVER_02,T3,STANDARD,2500\n\n");
        BatchTally.Settlement s = new BatchTally(dir).tally(4);
        assertEquals(800 + 700 + 2000, s.grandTotal());
        assertEquals(1000, s.poolFares());
        assertEquals(1, s.poolNotes().size());
    }

    @Test
    void malformedLineFailsTheWholeRunAndNamesFileAndLine() throws Exception {
        log("a.log", "DRIVER_01,T1,STANDARD,1000\n");
        log("b.log", "DRIVER_02,T2,STANDARD,2500\nDRIVER_02,T3,STANDARD\n");
        var e = assertThrows(BatchTally.SettlementException.class, () -> new BatchTally(dir).tally(4));
        assertTrue(e.getMessage().contains("b.log line 2"), e.getMessage());
    }

    @Test
    void nonNumericFareFails() throws Exception {
        log("a.log", "DRIVER_01,T1,STANDARD,12.50\n");
        var e = assertThrows(BatchTally.SettlementException.class, () -> new BatchTally(dir).tally(2));
        assertTrue(e.getMessage().contains("a.log line 1"), e.getMessage());
    }

    @Test
    void unreadableFileFails() throws Exception {
        log("a.log", "DRIVER_01,T1,STANDARD,1000\n");
        Files.createDirectory(dir.resolve("b.log"));   // matches *.log but cannot be read as a file
        assertThrows(BatchTally.SettlementException.class, () -> new BatchTally(dir).tally(2));
    }

    @Test
    void emptyOrMissingDirectoryFails() {
        assertThrows(BatchTally.SettlementException.class, () -> new BatchTally(dir).tally(2));
        assertThrows(BatchTally.SettlementException.class,
                () -> new BatchTally(dir.resolve("missing")).tally(2));
    }
}
