import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;

// Where the job reads and writes, and how long it may take. Every value has a default that
// matches the original behaviour and can be overridden at deployment with a system property,
// for example:
//   java -Dodo.dataDir=/srv/odo/logs/2026-12-05 -Dodo.statementFile=/srv/odo/out/statement.csv \
//        -Dodo.timeout=PT10M -cp target/classes BatchTally run
record SettlementSettings(Path dataDir, Path statementFile, Duration timeout) {

    static final String DATA_DIR_PROPERTY = "odo.dataDir";
    static final String STATEMENT_FILE_PROPERTY = "odo.statementFile";
    static final String TIMEOUT_PROPERTY = "odo.timeout";

    static final Path DEFAULT_DATA_DIR = Path.of("data");
    static final Path DEFAULT_STATEMENT_FILE = Path.of("settlement-statement.csv");
    // The original's one-minute cap. A bigger day can raise it rather than being abandoned.
    static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(1);

    SettlementSettings {
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException(TIMEOUT_PROPERTY + " must be positive, got " + timeout);
        }
    }

    static SettlementSettings defaults() {
        return new SettlementSettings(DEFAULT_DATA_DIR, DEFAULT_STATEMENT_FILE, DEFAULT_TIMEOUT);
    }

    static SettlementSettings fromSystemProperties() {
        return from(System.getProperties());
    }

    // timeout is an ISO-8601 duration (PT90S, PT10M).
    static SettlementSettings from(Properties props) {
        String dataDir = props.getProperty(DATA_DIR_PROPERTY);
        String statementFile = props.getProperty(STATEMENT_FILE_PROPERTY);
        String timeout = props.getProperty(TIMEOUT_PROPERTY);
        return new SettlementSettings(
                dataDir == null ? DEFAULT_DATA_DIR : Path.of(dataDir),
                statementFile == null ? DEFAULT_STATEMENT_FILE : Path.of(statementFile),
                timeout == null ? DEFAULT_TIMEOUT : Duration.parse(timeout));
    }
}
