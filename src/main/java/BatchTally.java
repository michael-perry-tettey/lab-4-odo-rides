import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

// Odo Rides: daily driver settlement.
// Reads the day's trip logs, split across many files, and totals what each driver
// earned, in pesewas. On a standard ride the driver keeps 80% of the fare; on a pool
// ride, where the fare is split between riders, the driver keeps 70%. It works most
// days. Run "stress" to see the trouble the finance team keeps hitting.
public class BatchTally {

    static final int FILES = 150;
    static final int RECORDS_PER_FILE = 60;
    static final Path DATA = Paths.get("data");

    // The job holds no mutable tallies. The original kept them in shared fields marked
    // final, but final fixes the reference, not the contents, so it never made them safe
    // to share. Each run now returns its result as an immutable Settlement instead.
    final Path dataDir;

    BatchTally() { this(DATA); }
    BatchTally(Path dataDir) { this.dataDir = dataDir; }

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
            for (long v : totals.values()) grand += v;
            return grand;
        }
    }

    // Counts every log reader opened and closed. The stress mode reports them.
    static final AtomicInteger READERS_OPENED = new AtomicInteger();
    static final AtomicInteger READERS_CLOSED = new AtomicInteger();

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "run";
        switch (cmd) {
            case "generate" -> generate();
            case "stress" -> stress(args.length > 1 ? Integer.parseInt(args[1]) : 200,
                                    args.length > 2 ? Integer.parseInt(args[2]) : 16);
            default -> {
                try {
                    new BatchTally().runOnce();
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

    // How long the whole day's settlement may take before it is abandoned.
    static final long TIMEOUT_MINUTES = 1;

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
                    acc.recordTrip(trip, location);
                    settle(trip, acc);
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException(location + ": " + e.getMessage(), e);
                }
            }
        }
        return acc.toTally();
    }

    // driver,tripId,TYPE,farePesewas
    static Trip parseLine(String line) {
        String[] p = line.split(",", -1);
        if (p.length != 4) {
            throw new IllegalArgumentException("expected 4 fields, found " + p.length + ": \"" + line + "\"");
        }
        long fare;
        try {
            fare = Long.parseLong(p[3]);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("fare is not a whole number of pesewas: \"" + p[3] + "\"", e);
        }
        return Trip.of(p[2], p[0], p[1], fare);
    }

    // The settlement rules: what each kind of trip pays its driver and adds to the reports.
    // No default branch, on purpose: a new kind of Trip does not compile until it has a rule
    // here. Shares are truncated to whole pesewas per trip, exactly as the original did.
    static void settle(Trip trip, FileAccumulator acc) {
        switch (trip) {
            case Trip.Standard s -> acc.pay(s, s.fare() * 80 / 100);
            case Trip.Pool p -> {
                acc.pay(p, p.fare() * 70 / 100);
                acc.poolFares += p.fare();
                acc.poolNotes.add("Pool trip " + p.tripId() + " for " + p.driver() + ": fare " + p.fare()
                        + ", driver share 70%");
            }
        }
    }

    // Running totals for one file. Confined to the single worker thread that reads that
    // file, then frozen into a FileTally.
    static final class FileAccumulator {
        final Map<String, Long> earnings = new HashMap<>();
        long poolFares;
        final Set<String> poolNotes = new HashSet<>();
        final Map<String, String> tripSources = new HashMap<>();
        final Map<String, DriverStatement> statements = new HashMap<>();

        // A trip id may be settled once. A repeated id means a repeated or re-sent log, and
        // paying it again would pay the driver twice for one ride.
        void recordTrip(Trip trip, String location) {
            String earlier = tripSources.putIfAbsent(trip.tripId(), location);
            if (earlier != null) {
                throw new IllegalArgumentException("trip " + trip.tripId() + " was already read at " + earlier
                        + "; refusing to pay it twice");
            }
        }

        void pay(Trip trip, long pesewas) {
            earnings.merge(trip.driver(), pesewas, Long::sum);
            statements.merge(trip.driver(), DriverStatement.of(trip, pesewas), DriverStatement::plus);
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
            List<Future<FileTally>> results = pool.invokeAll(work, TIMEOUT_MINUTES, TimeUnit.MINUTES);
            for (int i = 0; i < results.size(); i++) {
                FileTally t;
                try {
                    t = results.get(i).get();
                } catch (CancellationException e) {
                    throw new SettlementException(files.get(i).getFileName() + " was not finished within "
                            + TIMEOUT_MINUTES + " minute(s); settlement abandoned", e);
                } catch (ExecutionException e) {
                    throw new SettlementException("failed on " + files.get(i).getFileName() + ": "
                            + e.getCause().getMessage(), e.getCause());
                }
                t.earnings().forEach((driver, pesewas) -> totals.merge(driver, pesewas, Long::sum));
                poolFares += t.poolFares();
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
        }
        return new Settlement(totals, poolFares, poolNotes, statements);
    }

    // Where run writes the per-driver statement that backs the printed totals.
    static final Path STATEMENT = Paths.get("settlement-statement.csv");

    void runOnce() throws Exception {
        Settlement s = tally(8);
        // Written before anything is printed: if the statement cannot be written, no
        // figures are reported without the breakdown that explains them.
        try {
            DriverStatement.writeCsv(STATEMENT, s.statements().values());
        } catch (UncheckedIOException e) {
            throw new SettlementException(e.getMessage(), e);
        }
        System.err.println("Driver statement written to " + STATEMENT.toAbsolutePath());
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

    // ---------------------------------------------------------------- generate
    static void generate() throws IOException {
        Files.createDirectories(DATA);
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(DATA, "*.log")) {
            for (Path p : ds) Files.delete(p);
        }
        Random rnd = new Random(42);
        long expectedGrand = 0, expectedScalar = 0;
        Set<String> expectedWarnings = new HashSet<>();
        for (int i = 0; i < FILES; i++) {
            StringBuilder sb = new StringBuilder();
            int hour = i % 15 + 6;
            for (int j = 0; j < RECORDS_PER_FILE; j++) {
                String driver = String.format("DRIVER_%02d", rnd.nextInt(12) + 1);
                String trip = String.format("T%03d-%02d", i + 1, j + 1);
                long fare = 1500 + rnd.nextInt(6000);
                if (rnd.nextInt(14) == 0) {
                    sb.append(driver).append(',').append(trip).append(",POOL,").append(fare).append('\n');
                    expectedGrand += fare * 70 / 100;
                    expectedScalar += fare;
                    expectedWarnings.add("Pool trip " + trip + " for " + driver + ": fare " + fare + ", driver share 70%");
                } else {
                    sb.append(driver).append(',').append(trip).append(",STANDARD,").append(fare).append('\n');
                    expectedGrand += fare * 80 / 100;
                }
            }
            Files.writeString(DATA.resolve(String.format("trips_%03d_h%02d.log", i + 1, hour)), sb.toString());
        }
        Files.writeString(DATA.resolve("EXPECTED.txt"),
                expectedGrand + "," + expectedScalar + "," + expectedWarnings.size() + "\n");
        System.out.println("Generated " + FILES + " files. Expected: grand total " + expectedGrand
                + ", pool fares " + expectedScalar + ", " + expectedWarnings.size() + " pool settlement notes.");
    }

    // ---------------------------------------------------------------- stress
    static void stress(int runs, int threads) throws Exception {
        String[] e = Files.readString(DATA.resolve("EXPECTED.txt")).trim().split(",");
        long expGrand = Long.parseLong(e[0]), expScalar = Long.parseLong(e[1]);
        int expWarnings = Integer.parseInt(e[2]);
        AtomicInteger crashedWorkers = new AtomicInteger();
        Thread.setDefaultUncaughtExceptionHandler((t, ex) -> crashedWorkers.incrementAndGet());
        READERS_OPENED.set(0);
        READERS_CLOSED.set(0);
        int wrong = 0, crashedRuns = 0, shown = 0;
        for (int i = 0; i < runs; i++) {
            int before = crashedWorkers.get();
            Settlement job = new BatchTally().tally(threads);
            long grand = job.grandTotal();
            boolean crashed = crashedWorkers.get() > before;
            boolean bad = grand != expGrand || job.poolFares() != expScalar || job.poolNotes().size() != expWarnings;
            if (crashed) crashedRuns++;
            if (bad) wrong++;
            if ((crashed || bad) && shown++ < 10) {
                System.out.println("run " + i + ": grand " + grand + " (expected " + expGrand + "), pool fares "
                        + job.poolFares() + " (expected " + expScalar + "), pool settlement notes " + job.poolNotes().size()
                        + " (expected " + expWarnings + ")" + (crashed ? ", a worker thread crashed" : ""));
            }
        }
        System.out.println("--- " + runs + " runs on " + threads + " threads: " + wrong + " wrong, "
                + crashedRuns + " with a crashed worker, " + (runs - wrong) + " correct");
        System.out.println("--- log readers opened: " + READERS_OPENED.get() + ", closed: " + READERS_CLOSED.get());
    }
}
