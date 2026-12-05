# Odo Rides: Daily Driver Settlement

Starter repository for the **Java Advanced** applied lab. Read the lab brief
alongside this repository; it explains the business, what you must deliver, and how
your work is assessed.

## What this is

The settlement job that reads the day's trip logs and totals what each driver earned, at
different shares for standard and pool rides. The original passed casual use but was
unreliable under load: totals were wrong, it crashed now and then, and it leaked file handles.
This version is correct under load and reports exactly what the original reported.

- **[NOTES.md](NOTES.md)**: the full diagnosis ranked by business risk, the fixes and design
  decisions, how to add a new trip type (DELIVERY) safely, the improvement, and the evidence.
- **[DIAGNOSIS.md](DIAGNOSIS.md)**: the observation check-in, committed before any code change.
- **[evidence/](evidence/)**: stress-harness output before and after the fixes.

## Running it

Plain Java, no runtime dependencies. You need JDK 21 or newer. Sample data is already in `data/`.

```bash
javac -d target/classes src/main/java/*.java

# run the job once and print the driver earnings
# (also writes settlement-statement.csv, the per-driver breakdown behind the totals)
java -cp target/classes BatchTally run

# reproduce the original failures / prove they are gone: runs the job many times and
# compares each result with the known correct answer (default 200 runs on 16 threads)
java -cp target/classes BatchTally stress
java -cp target/classes BatchTally stress 500 8     # runs, then threads

# the same, but exit non-zero on any wrong run, crashed worker or leaked reader
scripts/stress-gate.sh 500 16

# regenerate the sample data (optional; rewrites data/ and the expected answer)
java -cp target/classes BatchTally generate
```

## Configuration

Each setting defaults to the original behaviour and can be overridden with a system property:

| Property | Default | Meaning |
|---|---|---|
| `odo.dataDir` | `data` | Directory of the day's `*.log` files (and `EXPECTED.txt` for `stress`) |
| `odo.statementFile` | `settlement-statement.csv` | Where `run` writes the per-driver statement |
| `odo.timeout` | `PT1M` | ISO-8601 duration the whole settlement may take before it is abandoned |

```bash
java -Dodo.dataDir=/srv/odo/logs/2026-12-05 -Dodo.statementFile=/srv/odo/out/statement.csv \
     -Dodo.timeout=PT10M -cp target/classes BatchTally run
```

## When settlement fails

If the day's data cannot be settled completely (an unreadable file, a malformed line, an
unknown trip type, a trip that appears twice, an overflowing fare, a timeout), `run` prints **no** figures. It
writes `SETTLEMENT FAILED, no payout figures produced: <reason>` to stderr, naming the file
and line, and exits with status 1.

## Tests and CI

```bash
mvn verify      # compile, unit tests, SpotBugs
```

GitHub Actions ([.github/workflows/ci.yml](.github/workflows/ci.yml)) runs `mvn verify`, diffs
the `run` output byte for byte against the original program's correct output
([evidence/golden_run_output.txt](evidence/golden_run_output.txt)), and runs the stress
harness at 1, 8, 16 and 32 threads on every pull request.

## Layout

| File | Role |
|---|---|
| `src/main/java/BatchTally.java` | The job: parallel per-file tally, merge, settlement rules (`settle`), report |
| `src/main/java/Trip.java` | Sealed trip model: one record per kind of trip, and parsing of type codes |
| `src/main/java/DriverStatement.java` | Per-driver statement and its CSV |
| `src/main/java/SettlementSettings.java` | Data directory, statement file and timeout, with defaults |
| `src/main/java/StressHarness.java` | The provided stress harness (`stress` command) |
| `src/main/java/SampleDataGenerator.java` | Sample day and its expected answer (`generate` command) |
| `src/test/java/` | Concurrency, failure, trip-model, reconciliation and settings tests |
