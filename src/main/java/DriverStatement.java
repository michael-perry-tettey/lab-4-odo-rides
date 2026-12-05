import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

// One driver's settlement for the day: how many trips of each kind, the fares those trips
// collected, and what the driver earned from them. Finance can answer "why was I paid this?"
// from this line instead of recomputing by hand. Immutable; two statements combine with plus().
record DriverStatement(String driver, Map<String, Integer> tripsByKind, long grossFares, long earned) {

    DriverStatement {
        tripsByKind = Map.copyOf(tripsByKind);
    }

    static DriverStatement of(Trip trip, long earned) {
        return new DriverStatement(trip.driver(), Map.of(trip.typeCode(), 1), trip.fare(), earned);
    }

    DriverStatement plus(DriverStatement other) {
        if (!driver.equals(other.driver)) {
            throw new IllegalArgumentException("cannot combine " + driver + " with " + other.driver);
        }
        Map<String, Integer> kinds = new HashMap<>(tripsByKind);
        other.tripsByKind.forEach((kind, n) -> kinds.merge(kind, n, Integer::sum));
        return new DriverStatement(driver, kinds, Math.addExact(grossFares, other.grossFares),
                Math.addExact(earned, other.earned));
    }

    int totalTrips() {
        return tripsByKind.values().stream().mapToInt(Integer::intValue).sum();
    }

    // CSV: one row per driver plus a TOTAL row. Kind columns are taken from the data, so a
    // new kind of trip gets its own column without touching this code.
    static List<String> toCsv(Collection<DriverStatement> statements) {
        TreeSet<String> kinds = new TreeSet<>();
        statements.forEach(s -> kinds.addAll(s.tripsByKind().keySet()));
        List<String> rows = new ArrayList<>();
        StringBuilder header = new StringBuilder("driver");
        kinds.forEach(k -> header.append(",trips_").append(k));
        header.append(",total_trips,gross_fares_pesewas,earned_pesewas");
        rows.add(header.toString());

        Map<String, Integer> kindTotals = new TreeMap<>();
        long gross = 0, earned = 0;
        int trips = 0;
        for (DriverStatement s : new TreeMap<>(byDriver(statements)).values()) {
            StringBuilder row = new StringBuilder(s.driver());
            for (String k : kinds) {
                int n = s.tripsByKind().getOrDefault(k, 0);
                row.append(',').append(n);
                kindTotals.merge(k, n, Integer::sum);
            }
            row.append(',').append(s.totalTrips()).append(',').append(s.grossFares()).append(',').append(s.earned());
            rows.add(row.toString());
            trips += s.totalTrips();
            gross += s.grossFares();
            earned += s.earned();
        }
        StringBuilder total = new StringBuilder("TOTAL");
        for (String k : kinds) total.append(',').append(kindTotals.getOrDefault(k, 0));
        total.append(',').append(trips).append(',').append(gross).append(',').append(earned);
        rows.add(total.toString());
        return rows;
    }

    static void writeCsv(Path file, Collection<DriverStatement> statements) {
        try {
            Files.write(file, toCsv(statements), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write driver statement " + file, e);
        }
    }

    private static Map<String, DriverStatement> byDriver(Collection<DriverStatement> statements) {
        Map<String, DriverStatement> m = new HashMap<>();
        statements.forEach(s -> m.merge(s.driver(), s, DriverStatement::plus));
        return m;
    }
}
