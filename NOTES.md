# Odo Rides settlement: diagnosis, fixes and design notes

[DIAGNOSIS.md](DIAGNOSIS.md) is the check-in written before any code change: what the stress
harness showed and my first hypotheses. This document is the full write-up: the confirmed
root causes ranked by business risk, how each was fixed and why that way, how DELIVERY can
be added safely, the improvement, and the evidence.

## Result at a glance

| Provided stress harness | Original | Fixed |
|---|---|---|
| `stress 20 1` | 0 wrong, readers 3,000 opened / **0 closed** | 0 wrong, 3,000 / 3,000 |
| `stress 500 8` | **500 / 500 wrong**, 210 runs with a crashed worker, 75,000 / **0** | **0 wrong, 0 crashed**, 75,000 / 75,000 |
| `stress 200 16` | **200 / 200 wrong**, 65 crashed, 30,000 / **0** | **0 wrong, 0 crashed**, 30,000 / 30,000 |
| `stress 200 32` | **200 / 200 wrong**, 62 crashed, 30,000 / **0** | **0 wrong, 0 crashed**, 30,000 / 30,000 |
| `stress 1000 {16,32,64}` × 5 repeats | n/a | **15,000 / 15,000 correct**, 0 crashed, every reader closed |
| `run`, three times | 3 different totals (20.6M, 21.8M, 18.3M), all short | identical to the original's correct single-threaded output, every time |

Raw output: [evidence/before/](evidence/before/) and [evidence/after/](evidence/after/).
CI repeats this on every pull request (see [Evidence](#evidence)).

---

## 1. Diagnosis, ranked by risk to the business

Odo pays drivers from these numbers. A failure that is **silent** (a wrong total that looks
right) is far more dangerous than one that is **loud** (a crash someone sees), so the ranking
weighs how likely each defect is to cost a driver money without anyone noticing.

### 1. Lost earnings from the race on `totals`: the most dangerous
**What.** All worker threads updated one shared `HashMap`:
`totals.put(key, totals.getOrDefault(key, 0L) + share)`.

**Root cause.** That line is three steps: read the driver's total, add, write it back. Nothing
makes the three steps atomic. Two workers settling trips for the same driver can interleave:

```
worker A: reads DRIVER_04 = 10,000
worker B: reads DRIVER_04 = 10,000
worker A: writes 10,000 + 2,392 = 12,392
worker B: writes 10,000 + 1,606 = 11,606      <- A's 2,392 pesewas are gone
```
`HashMap` is not thread-safe at all. Concurrent inserts that trigger a resize can also lose
whole entries or corrupt the table.

**Why only under load, and why intermittent.** The race needs two threads updating the same
driver within a window of a few nanoseconds. There are only 12 drivers spread across 150
files, so with 8 or more threads that happens constantly: every multi-threaded stress run was
wrong. The amount lost depends on how the OS schedules threads, so it differs every run
(about 2M to 25M pesewas short). With one thread nothing overlaps, so the result is always
correct. That is why the job "works most days" and fails on busy ones, when there are more
trips per driver and the job runs with more threads.

**Business risk.** Drivers are **underpaid**, by a different amount every day, with no
error and no warning. The printed report looks normal. Finance only catches it by
recomputing by hand. This is the worst defect for Odo: it hits the payout figure directly,
it is silent, it gets worse as Odo grows, and underpaying drivers is the fastest way to lose them.

### 2. Failures hidden, and partial totals reported as final
**What.** Workers were started with `execute()`. The return value of
`awaitTermination(1, MINUTES)` was ignored. An unreadable file was printed to stdout and
skipped.

**Root cause.** With `execute()`, an exception thrown in a worker kills that worker and is
reported only to the thread's uncaught-exception handler. The code that sums the totals is
never told. The rest of that file is never counted. If the pool did not finish within a
minute, the code summed whatever had finished. Either way the program printed "Total paid to
drivers" as if the run were complete.

**Why it matters.** This defect turns every other defect, present or future, into a silent
one. It is ranked second because it is what makes the crashes in #4 cost money rather than
just make noise.

### 3. Unknown trip types skipped without a word (DELIVERY is coming)
**What.** `if (type.equals("STANDARD")) … else if (type.equals("POOL")) …` with no `else`.

**Root cause.** Any other type (`DELIVERY`, a typo, `pool` in lower case) matches neither
branch and the line is dropped. It is deterministic, not intermittent, and it is invisible:
the stress harness can't see it because its expected answer is generated from the same two
types.

**Business risk.** This is exactly how "the totals silently went wrong for a week" the last
time a trip type was added. With deliveries launching, this would happen on day one: every
delivery would earn its driver nothing.

### 4. Worker crashes: `ConcurrentModificationException` in `addWarning`
**What.** `addWarning` looped over a shared `ArrayList` to de-duplicate notes, while other
workers appended to it.

**Root cause.** `ArrayList`'s iterator detects that the list changed underneath it and
throws `ConcurrentModificationException`. That was every one of the 250 traces captured.
Concurrent `add` calls also race on the internal size counter, so notes are overwritten or
lost even when nothing throws. Detection is "best effort": the modification counter is not
volatile, so corruption can happen with no exception at all.

**Why intermittent.** A worker has to be mid-iteration at the moment another one appends.
Under load that hit roughly a third of runs (65 of 200 at 16 threads, 62 of 200 at 32,
210 of 500 at 8), and never on one thread.

**Business risk.** Each crash drops the rest of that worker's file, so through #2 it becomes
more silent underpayment. The pool settlement notes, the record behind pool payouts, come out
incomplete (17, 246 or 458 instead of 662).

### 5. Lost pool fares from the race on `poolFares`
**What.** `poolFares = poolFares + value` on a plain `long`, from many threads.

**Root cause.** The same read-add-write race as #1. On top of that, writes to a non-volatile
`long` are not even guaranteed atomic by the Java memory model (JLS 17.7). SpotBugs flags
both: `AT_NONATOMIC_OPERATIONS_ON_SHARED_VARIABLE` and `AT_NONATOMIC_64BIT_PRIMITIVE`.

**Business risk.** The pool fare report is wrong. That doesn't change what a driver is paid,
but it breaks reconciliation between fares collected and payouts, which is ranked below the
defects that change pay.

### 6. Log readers never closed (file handle leak)
**What.** `processFile` opened a `BufferedReader` and never closed it. Harness: opened 30,000,
closed 0, at any thread count.

**Root cause.** No `close()` and no try-with-resources. Each run leaks one OS file handle per
log file. It is deterministic, but the symptom is delayed and varies. The JDK closes a
leaked `FileInputStream` only when the garbage collector happens to reclaim it, so how many
handles are open at any moment depends on GC timing. A long-running process eventually
reaches the OS limit and every open fails: "after a while it starts failing to read new trip
files".

**Business risk.** Loud rather than silent: settlement stops. Ranked lowest of the original
defects because someone notices. But it fails exactly when the job has been busiest, and
through #2 an unreadable file was skipped rather than stopping the run.

### Found while fixing
- **A re-sent log file pays every trip twice.** Nothing stops the same trip being settled
  again. One duplicated file overpaid drivers by 216,089 pesewas on the sample day, and since
  pool notes are de-duplicated by text, the report still said "662 pool trips" while pool
  fares went up. This is fixed as the improvement (section 4).
- **Default charset.** `FileReader` used the platform default encoding, so a server with a
  different locale could read the same file differently. It is now explicit UTF-8.
- The starter comment *"These are final, so they are safe to share... right?"* is the
  misconception behind #1, #4 and #5. `final` fixes the **reference**; it says nothing about
  the **contents** of the map or list.

---

## 2. The fixes, and why each tool was chosen

Each defect was fixed in its own pull request, with CI showing which checks it turned green.

| Defect | Fix | PR |
|---|---|---|
| 6 leak | try-with-resources around every reader; explicit UTF-8 | [#2](https://github.com/michael-perry-tettey/lab-4-odo-rides/pull/2) |
| 1, 4, 5 races | Each file is tallied in isolation and returned via `Future`; merged on one thread | [#3](https://github.com/michael-perry-tettey/lab-4-odo-rides/pull/3) |
| 2 hidden failures | `invokeAll` with timeout, `Future.get()`, all-or-nothing result, exit code 1 | [#4](https://github.com/michael-perry-tettey/lab-4-odo-rides/pull/4) |
| 3 unknown types | Sealed `Trip` type, exhaustive settlement switch, strict parsing | [#5](https://github.com/michael-perry-tettey/lab-4-odo-rides/pull/5) |
| double payment | Each trip id is settled at most once; per-driver statement | [#6](https://github.com/michael-perry-tettey/lab-4-odo-rides/pull/6) |

### Concurrency: nothing shared, instead of locking what is shared
Each worker builds a `FileTally` (that file's per-driver earnings, pool fares and notes) from
**local** variables only, and returns it as the result of a `Callable`. The calling thread
merges the tallies one by one after `Future.get()`. The workers share nothing mutable, so
there is nothing to race on. `Future.get()` gives the happens-before relationship that makes
each worker's result visible to the merging thread, and it rethrows any exception a worker
threw. The day's result is an immutable `Settlement` record rather than mutable fields on the job.

Alternatives I rejected:
- **`synchronized` around the original updates.** It would be correct, but every trip would
  take the same lock, so the workers would mostly wait on each other. The rubric rightly
  calls this "correct by serialising everything".
- **`ConcurrentHashMap.merge` + `LongAdder` + a concurrent set.** Also correct and fast enough,
  and it would be my second choice. But it keeps shared mutable state that the next change
  could quietly get wrong (one plain field added later reintroduces the bug). It also makes
  every trip contend on just 12 hot keys. Keeping each file's work isolated and merging once
  is simpler to reason about, and it is what makes "a failed file fails the run" natural.
- **Parallel streams with a collector.** This is equivalent in spirit, but a stream gives no
  control over the pool or timeout, and it handles checked I/O exceptions poorly. An explicit
  `ExecutorService` keeps the thread count, the timeout and the error handling visible.

Pool notes are a `Set`, so de-duplication is an O(1) hash lookup, not an O(n) scan per note.

The work is still parallel: `stress 300` takes 1.45 s on one thread and about 0.8 s on 4 to 8
([throughput.txt](evidence/after/throughput.txt)). The workload is small and dominated by I/O
and JVM start-up, so a bigger speedup isn't expected.

### Failures: all or nothing
`tally` uses `invokeAll` with a deadline (one minute by default, as in the original, and
configurable via `odo.timeout` so a legitimately bigger day can be given longer rather than
abandoned). It cancels anything unfinished at the deadline.
A cancelled or failed file becomes a `SettlementException` naming the file (and the line, for
bad data). `run` builds the complete settlement before printing anything; on failure it
prints `SETTLEMENT FAILED, no payout figures produced: <reason>` to stderr and exits 1. A
scheduler or payout script can't mistake a failed run for a successful one, and there are
never partial totals to pay from. An empty or missing data directory also fails, rather than
paying everyone 0. Shares and totals use `Math.multiplyExact` / `Math.addExact`, so a fare
large enough to overflow a `long` stops the run at its line instead of wrapping silently into
a wrong (even negative) payout.

### Structure
- **The settlement rules are a pure function:** `settle(Trip) -> TripSettlement` (driver share,
  pool fare, optional pool note). `FileAccumulator` only stores results. The rules are tested
  directly, with no files or threads involved.
- **The job is separate from its tooling.** `BatchTally` is the settlement job. The provided
  stress harness lives in `StressHarness` and the sample-data generator in `SampleDataGenerator`.
  The `stress` and `generate` commands are unchanged.
- **Configuration is in one place.** `SettlementSettings` holds the data directory, the
  statement file and the timeout. Each defaults to the original behaviour and can be overridden
  with a system property (`odo.dataDir`, `odo.statementFile`, `odo.timeout`).

### Kept exactly as the original
- **The printed report is byte-for-byte identical.** CI diffs `run` output against
  [golden_run_output.txt](evidence/golden_run_output.txt), the original program's output at 1
  thread (where it was correct, and equal to `EXPECTED.txt`).
- **Shares truncate to whole pesewas per trip** (`fare * 80 / 100`), as before. Rounding the
  daily total instead would change what drivers are paid, which is a business decision, not a
  bug fix. A test pins the existing behaviour.
- **The stress harness checks the same three figures against `EXPECTED.txt` and prints the same
  summary.** One deliberate change: the original counted crashed workers through a JVM-wide
  default uncaught-exception handler, which would also count failures on unrelated threads, and
  which a `Future`-based pool never triggers at all. A worker failure now reaches the harness
  as the `SettlementException` from that run's `tally`, so each crash is counted for exactly the
  run it happened in, with its reason. Checked on data with one bad line: `20 wrong, 20 with a
  crashed worker`, each naming the file and line.

---

## 3. Adding DELIVERY safely

`Trip` is a `sealed interface` with one record per kind of trip. All settlement rules are in
one `switch` over `Trip` with **no `default` branch** (`BatchTally.settle`). Here is what
happens when someone adds deliveries:

1. **Add `record Delivery(...) implements Trip` and list it in `permits`.**
2. **The build breaks at every place that needs a rule.** The compiler knows every permitted
   kind and refuses a switch that doesn't handle all of them. This is real compiler output
   from adding only the record ([delivery_compile_check.txt](evidence/delivery_compile_check.txt)):
   ```
   src/main/java/BatchTally.java:161: error: the switch expression does not cover all possible input values
           return switch (trip) {
     missing patterns:
         Delivery _
   ```
   The engineer can't ship without deciding the delivery driver's share and what it adds to
   the reports.
3. **Add its type code to `Trip.of`.** This is the one mapping the compiler can't check,
   because it goes from text in a file to a type. `TripModelTest` keeps one sample of every
   kind and checks that each parses from its own code. A second test compares that list with
   `Trip.class.getPermittedSubclasses()`, so a new kind without a sample, or without a parse
   case, fails the build with a message saying what to add.
4. **If a DELIVERY line reaches an old build anyway**, it stops the run with
   `unknown trip type "DELIVERY"` and the file and line. It is never skipped.
5. **The driver statement gets a `trips_DELIVERY` column automatically** (columns come from
   the data).

Every place that needs a change is caught at compile time, by a test, or by a loud failure in
production, in that order. None of them can be silently missed.

Why this structure rather than the alternatives:
- **An enum of types with a rate field** works only while every kind is "a percentage of the
  fare". Deliveries are "settled with their own rules" (perhaps distance, a flat fee, or
  their own report line). A rate field would push those rules back into special cases, and
  special cases are where things get missed.
- **Abstract methods on `Trip`** (for example `driverShare()`) would also force every new kind
  to implement them. But it spreads the money rules across the data types. One exhaustive
  switch keeps all the settlement rules side by side, which is what finance and a reviewer
  need to check.

---

## 4. The improvement: refuse double payment, and a per-driver statement

**The problem it solves.** Two things the brief didn't ask for but the business needs:
1. A trip log delivered twice (a re-sent upload, a retried transfer, a copied file) paid
   every trip in it twice: 216,089 pesewas overpaid on the sample day from one duplicated file,
   and the report contradicted itself without anyone noticing. Overpayment is money Odo
   rarely recovers, and clawing it back from drivers damages trust as much as underpaying them.
2. Finance spot-checks every payout by hand because there is nothing to check against. When
   a driver queries their pay, someone recomputes it from raw logs.

**What it does.**
- **Each trip is paid at most once.** Every trip id is recorded with where it was read. A
  repeat, within a file or across files, stops the run with both locations:
  `trip T003-30 appears at trips_003_h08.log line 30 and again at trips_003_h08_resent.log
  line 30; refusing to pay it twice`.
- **`settlement-statement.csv`** is written on every successful run: per driver, the trips of
  each kind, the gross fares and the earnings, plus a TOTAL row that reconciles against the
  printed report (9,000 trips, 662 pool trips, 31,961,066 pesewas on the sample data). Finance
  can answer a driver's query from one row, and spot-checking becomes comparing two figures
  instead of recomputing.

**Why this one.** It closes a second, realistic path to paying drivers the wrong amount, it
gives finance something that scales as the driver base grows, and it is built on the
sealed model so it keeps working when DELIVERY arrives. The printed report is unchanged.

---

## Evidence

| File | What it shows |
|---|---|
| [evidence/before/](evidence/before/) | Original program: the stress runs in the table above, and 3 `run` outputs with different totals and stack traces |
| [evidence/after/stress_*.txt](evidence/after/) | The same commands after the fixes: 0 wrong, 0 crashed, opened = closed |
| [evidence/after/repeated_1000runs_x5.txt](evidence/after/repeated_1000runs_x5.txt) | 5 × 1,000 runs at each of 16, 32 and 64 threads: all 15,000 correct |
| [evidence/after/run_output_*.txt](evidence/after/) | 3 `run` outputs, each byte-identical to the golden output |
| [evidence/after/throughput.txt](evidence/after/throughput.txt) | Still parallel after the fix |
| [evidence/delivery_compile_check.txt](evidence/delivery_compile_check.txt) | Adding a trip kind without rules does not compile |

**CI** ([.github/workflows/ci.yml](.github/workflows/ci.yml)) runs on every pull request:
- `mvn verify`: compile, 20 unit tests, and SpotBugs at max effort.
- A byte-for-byte diff of the `run` output against the golden output.
- The stress harness at 200×1, 500×8, 500×16 and 300×32 through
  [scripts/stress-gate.sh](scripts/stress-gate.sh), which fails on any wrong run, crashed
  worker or leaked reader.

The history shows before and after in CI too: [PR #1](https://github.com/michael-perry-tettey/lab-4-odo-rides/pull/1)
added the checks against the original code and they all failed. Each fix PR then turned its
share green, and from [PR #3](https://github.com/michael-perry-tettey/lab-4-odo-rides/pull/3)
onwards everything has been green.

Unit tests ([src/test/java](src/test/java)) find the sample day on the test classpath, so they
pass from any working directory:
- `BatchTallyConcurrencyTest`: 4, 16 and 64 threads, 50 times each, give exactly the
  single-threaded per-driver result.
- `SettlementFailureTest`: a malformed line, a bad fare, an unreadable file, or an empty or
  missing directory each fail the whole run.
- `TripModelTest`: every kind is sampled and parses from its code, the settlement rules
  (including per-trip truncation), overflow is an error, and an unknown type stops the run.
- `SettlementSettingsTest`: defaults match the original, every setting can be overridden, and
  a day that outlives the timeout fails instead of reporting partial totals.
- `ReconciliationTest`: duplicates are refused, the statement is exact, and on the sample day
  the statements equal the reported totals.
