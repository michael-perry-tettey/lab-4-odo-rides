import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

// Odo Rides: daily driver settlement.
// Reads the day's trip logs, split across many files, and totals what each driver
// earned, in pesewas. On a standard ride the driver keeps 80% of the fare; on a pool
// ride, where the fare is split between riders, the driver keeps 70%.
//
// Commands: run (default), stress [runs] [threads], generate. Locations and the timeout are
// configured through SettlementSettings (system properties), not hard-coded here.
public class BatchTally {

    // The job holds no mutable tallies. The original kept them in shared fields marked
    // final, but final fixes the reference, not the contents, so it never made them safe
    // to share. Each run now returns its result as an immutable Settlement instead.
    final Path dataDir;
    final Duration timeout;

    BatchTally(Path dataDir, Duration timeout) {
        this.dataDir = dataDir;
        this.timeout = timeout;
    }

    BatchTally(Path dataDir) {
        this(dataDir, SettlementSettings.DEFAULT_TIMEOUT);
    }

    BatchTally(SettlementSettings settings) {
        this(settings.dataDir(), settings.timeout());
    }

    // The day's result: pesewas earned per driver, pool fares collected, and one
    // settlement note per pool trip. Immutable, so it is safe to hand to any thread.
    // statements: the per-driver breakdown behind totals, for finance and driver queries.
    record Settlement(Map<String, Long> totals, long poolFares, Set<String> poolNotes,
                      Map<String, DriverStatement> statements) {
        Settlement {
            totals = Map.copyOf(totals);
            poolNotes = Set.copyOf(poolNotes);
            statements = Map.copyOf(statements);
        }

        long grandTotal() {
            long grand = 0;
            for (long v : totals.values()) grand = Math.addExact(grand, v);
            return grand;
        }
    }

    // Counts every log reader opened and closed, so the stress harness can prove none leak.
    static final AtomicInteger READERS_OPENED = new AtomicInteger();
    static final AtomicInteger READERS_CLOSED = new AtomicInteger();

    public static void main(String[] args) throws Exception {
        SettlementSettings settings = SettlementSettings.fromSystemProperties();
        String cmd = args.length > 0 ? args[0] : "run";
        switch (cmd) {
            case "generate" -> SampleDataGenerator.generate(settings.dataDir());
            case "stress" -> StressHarness.stress(settings,
                    args.length > 1 ? Integer.parseInt(args[1]) : 200,
                    args.length > 2 ? Integer.parseInt(args[2]) : 16);
            default -> {
                try {
                    new BatchTally(settings).runOnce(settings.statementFile());
                } catch (SettlementException e) {
                    // Nothing has been printed to stdout yet: a failed run produces no
                    // payout figures at all, only this message and a non-zero exit code.
                    System.err.println("SETTLEMENT FAILED, no payout figures produced: " + e.getMessage());
                    System.exit(1);
                }
            }
        }
    }

    // Settlement could not produce a complete, trustworthy result. Never caught and
    // ignored: the only safe response is to report nothing and fail the run.
    static final class SettlementException extends Exception {
        private static final long serialVersionUID = 1L;
        SettlementException(String message) { super(message); }
        SettlementException(String message, Throwable cause) { super(message, cause); }
    }

    // What one log file contributes. Built by exactly one worker thread from local state,
    // then handed back through a Future: nothing here is ever shared while it is mutable.
    // tripSources maps each trip id to where it was read ("file line n"), so a trip that
    // appears twice can be reported with both locations.
    record FileTally(Map<String, Long> earnings, long poolFares, Set<String> poolNotes,
                     Map<String, String> tripSources, Map<String, DriverStatement> statements) {}

    // Read one log file and return its tally. Touches no shared state. Any problem (an
    // unreadable file, a malformed line, an unknown trip type) is thrown, never printed and
    // skipped: a skipped file or line is money missing from someone's pay.
    static FileTally processFile(Path f) throws IOException {
        FileAccumulator acc = new FileAccumulator();
        try (BufferedReader r = openLog(f)) {
            String line;
            int lineNo = 0;
            while ((line = r.readLine()) != null) {
                lineNo++;
                if (line.isBlank()) continue;   // carries no trip, so no money
                String location = f.getFileName() + " line " + lineNo;
                try {
                    Trip trip = parseLine(line);
                    acc.add(trip, settle(trip), location);
                } catch (IllegalArgumentException | ArithmeticException e) {
                    throw new IllegalArgumentException(location + ": " + e.getMessage(), e);
                }
            }
        }
        return acc.toTally();
    }

    // driver,tripId,TYPE,farePesewas
    static Trip parseLine(String line) {
        String[] fields = line.split(",", -1);
        if (fields.length != 4) {
            throw new IllegalArgumentException("expected 4 fields, found " + fields.length + ": \"" + line + "\"");
        }
        long fare;
        try {
            fare = Long.parseLong(fields[3]);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("fare is not a whole number of pesewas: \"" + fields[3] + "\"", e);
        }
        return Trip.of(fields[2], fields[0], fields[1], fare);
    }

    // What settling one trip produces: the driver's share, the fare it adds to the pool
    // report (0 if none), and its pool settlement note, if it has one.
    record TripSettlement(long driverShare, long poolFare, Optional<String> poolNote) {}

    // The settlement rules: a pure function from a trip to what it pays and reports.
    // No default branch, on purpose: a new kind of Trip does not compile until it has a rule
    // here. Shares are truncated to whole pesewas per trip, exactly as the original did;
    // multiplyExact turns an absurd fare that would overflow into an error, not a wrong number.
    static TripSettlement settle(Trip trip) {
        return switch (trip) {
            case Trip.Standard s -> new TripSettlement(percentOf(s.fare(), 80), 0, Optional.empty());
            case Trip.Pool p -> new TripSettlement(percentOf(p.fare(), 70), p.fare(), Optional.of(
                    "Pool trip " + p.tripId() + " for " + p.driver() + ": fare " + p.fare() + ", driver share 70%"));
        };
    }

    // percent% of pesewas, truncated to whole pesewas.
    static long percentOf(long pesewas, int percent) {
        return Math.multiplyExact(pesewas, percent) / 100;
    }

    // Running totals for one file. Confined to the single worker thread that reads that
    // file, then frozen into a FileTally. It stores results; the rules live in settle().
    static final class FileAccumulator {
        private final Map<String, Long> earnings = new HashMap<>();
        private long poolFares;
        private final Set<String> poolNotes = new HashSet<>();
        private final Map<String, String> tripSources = new HashMap<>();
        private final Map<String, DriverStatement> statements = new HashMap<>();

        // A trip id may be settled once. A repeated id means a repeated or re-sent log, and
        // paying it again would pay the driver twice for one ride.
        void add(Trip trip, TripSettlement settled, String location) {
            String earlier = tripSources.putIfAbsent(trip.tripId(), location);
            if (earlier != null) {
                throw new IllegalArgumentException("trip " + trip.tripId() + " was already read at " + earlier
                        + "; refusing to pay it twice");
            }
            earnings.merge(trip.driver(), settled.driverShare(), Math::addExact);
            statements.merge(trip.driver(), DriverStatement.of(trip, settled.driverShare()), DriverStatement::plus);
            poolFares = Math.addExact(poolFares, settled.poolFare());
            settled.poolNote().ifPresent(poolNotes::add);
        }

        FileTally toTally() {
            return new FileTally(Map.copyOf(earnings), poolFares, Set.copyOf(poolNotes),
                    Map.copyOf(tripSources), Map.copyOf(statements));
        }
    }

    // Fan the files out to a pool, then merge each file's tally on this thread only.
    // Future.get() gives the happens-before edge that makes each worker's result visible,
    // and rethrows anything a worker threw instead of letting it die silently. The result
    // is all or nothing: one failed or unfinished file fails the whole settlement.
    Settlement tally(int threads) throws SettlementException, InterruptedException {
        List<Path> files;
        try {
            files = listData(dataDir);
        } catch (IOException e) {
            throw new SettlementException("cannot list trip logs in " + dataDir + ": " + e, e);
        }
        if (files.isEmpty()) {
            throw new SettlementException("no trip logs (*.log) found in " + dataDir.toAbsolutePath());
        }
        List<Callable<FileTally>> work = new ArrayList<>();
        for (Path f : files) work.add(() -> processFile(f));

        Map<String, Long> totals = new HashMap<>();
        long poolFares = 0;
        Set<String> poolNotes = new HashSet<>();
        Map<String, String> tripSources = new HashMap<>();
        Map<String, DriverStatement> statements = new HashMap<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            // invokeAll cancels any task still running when the timeout expires.
            List<Future<FileTally>> results = pool.invokeAll(work, timeout.toNanos(), TimeUnit.NANOSECONDS);
            for (int i = 0; i < results.size(); i++) {
                FileTally t;
                try {
                    t = results.get(i).get();
                } catch (CancellationException e) {
                    throw new SettlementException(files.get(i).getFileName() + " was not finished within "
                            + timeout + " (set " + SettlementSettings.TIMEOUT_PROPERTY
                            + " to allow longer); settlement abandoned", e);
                } catch (ExecutionException e) {
                    throw new SettlementException("failed on " + files.get(i).getFileName() + ": "
                            + e.getCause().getMessage(), e.getCause());
                }
                t.earnings().forEach((driver, pesewas) -> totals.merge(driver, pesewas, Math::addExact));
                poolFares = Math.addExact(poolFares, t.poolFares());
                poolNotes.addAll(t.poolNotes());
                for (Map.Entry<String, String> trip : t.tripSources().entrySet()) {
                    String earlier = tripSources.putIfAbsent(trip.getKey(), trip.getValue());
                    if (earlier != null) {
                        throw new SettlementException("trip " + trip.getKey() + " appears at " + earlier
                                + " and again at " + trip.getValue() + "; refusing to pay it twice");
                    }
                }
                t.statements().forEach((driver, st) -> statements.merge(driver, st, DriverStatement::plus));
            }
        } catch (ArithmeticException e) {
            throw new SettlementException("day's totals overflow: " + e.getMessage(), e);
        }
        return new Settlement(totals, poolFares, poolNotes, statements);
    }

    // Settles the day, writes the per-driver statement, then prints the report. The
    // statement is written before anything is printed: if it cannot be written, no figures
    // are reported without the breakdown that explains them. stdout carries the report only.
    void runOnce(Path statementFile) throws SettlementException, InterruptedException {
        Settlement s = tally(8);
        try {
            DriverStatement.writeCsv(statementFile, s.statements().values());
        } catch (UncheckedIOException e) {
            throw new SettlementException(e.getMessage(), e);
        }
        System.out.println("Earnings per driver (pesewas):");
        new TreeMap<>(s.totals()).forEach((k, v) -> System.out.println("  " + k + ": " + v));
        System.out.println("Pool fares collected: " + s.poolFares() + " (" + s.poolNotes().size() + " pool trips)");
        System.out.println("Total paid to drivers: " + s.grandTotal());
    }

    static BufferedReader openLog(Path f) throws IOException {
        READERS_OPENED.incrementAndGet();
        return new BufferedReader(new FileReader(f.toFile(), StandardCharsets.UTF_8)) {
            @Override public void close() throws IOException {
                READERS_CLOSED.incrementAndGet();
                super.close();
            }
        };
    }

    static List<Path> listData(Path dir) throws IOException {
        List<Path> out = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.log")) {
            for (Path p : ds) out.add(p);
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }
}
