import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SettlementSettingsTest {

    @Test
    void defaultsMatchTheOriginalBehaviour() {
        SettlementSettings s = SettlementSettings.from(new Properties());
        assertEquals(Path.of("data"), s.dataDir());
        assertEquals(Path.of("settlement-statement.csv"), s.statementFile());
        assertEquals(Duration.ofMinutes(1), s.timeout());
    }

    @Test
    void everyLocationAndTheTimeoutCanBeOverridden() {
        Properties p = new Properties();
        p.setProperty(SettlementSettings.DATA_DIR_PROPERTY, "/srv/odo/logs");
        p.setProperty(SettlementSettings.STATEMENT_FILE_PROPERTY, "/srv/odo/out/statement.csv");
        p.setProperty(SettlementSettings.TIMEOUT_PROPERTY, "PT10M");
        SettlementSettings s = SettlementSettings.from(p);
        assertEquals(Path.of("/srv/odo/logs"), s.dataDir());
        assertEquals(Path.of("/srv/odo/out/statement.csv"), s.statementFile());
        assertEquals(Duration.ofMinutes(10), s.timeout());
    }

    @Test
    void nonPositiveTimeoutIsRejected() {
        Properties p = new Properties();
        p.setProperty(SettlementSettings.TIMEOUT_PROPERTY, "PT0S");
        assertThrows(IllegalArgumentException.class, () -> SettlementSettings.from(p));
    }

    @TempDir Path dir;

    @Test
    void aDayThatOutlivesTheTimeoutFailsInsteadOfReportingPartialTotals() throws Exception {
        for (int i = 0; i < 400; i++) {
            Files.writeString(dir.resolve("f" + i + ".log"), "D,T" + i + ",STANDARD,1000\n");
        }
        var e = assertThrows(BatchTally.SettlementException.class,
                () -> new BatchTally(dir, Duration.ofNanos(1)).tally(1));
        assertTrue(e.getMessage().contains("not finished within"), e.getMessage());
    }
}
