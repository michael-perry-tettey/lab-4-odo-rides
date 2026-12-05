# Diagnosis check-in: observations before any code change

Written after running the stress harness against the original `BatchTally.java`, before
changing any code. The raw output is in [`evidence/before/`](evidence/before/).

Expected answer (`data/EXPECTED.txt`): total paid to drivers **31,961,066** pesewas,
pool fares **2,916,834**, **662** pool settlement notes.

## What the harness shows

| Command | Wrong runs | Runs with a crashed worker | Readers opened / closed |
|---|---|---|---|
| `stress 20 1` (1 thread) | 0 / 20 | 0 | 3,000 / **0** |
| `stress 500 8` | **500 / 500** | 210 | 75,000 / **0** |
| `stress 200 16` | **200 / 200** | 65 | 30,000 / **0** |
| `stress 200 32` | **200 / 200** | 62 | 30,000 / **0** |

The normal `run` command (8 threads), run three times, printed three different totals:
20,586,163, 21,788,674 and 18,271,403. All three are millions below the correct figure, and
each run dumped dozens of stack traces while still printing a "Total paid to drivers" line.

## Observations, sorted by how they fail

### Only under load (correct on 1 thread, wrong every time on 8 or more)
1. **Totals per driver come out too low.** The grand total misses by anywhere from about
   2 million to 25 million pesewas, and by a different amount on every run. Drivers would be
   underpaid, and nothing on screen says so.
2. **Pool fares come out too low**, by a different amount on every run.
3. **Pool settlement notes are missing** (for example 17, 246 or 458 instead of 662).

### Intermittent (some runs under load, not all)
4. **A worker thread crashes in roughly a third of runs** (65 of 200 at 16 threads, 210 of
   500 at 8 threads). Every trace in the evidence is the same:
   `java.util.ConcurrentModificationException` thrown from `addWarning`, called from
   `processFile`. The job does not stop: it prints a total anyway, and the rest of the file
   that crashed is never counted.

### Deterministic (every run, any thread count)
5. **No log reader is ever closed:** opened = 3,000 / 30,000 / 75,000, closed = 0 every time,
   even on 1 thread. A long-running process will run out of file handles, which matches
   "after a while it starts failing to read new trip files".

## First hypotheses (to confirm while fixing)
- 1 and 2 are lost updates: `totals` is a plain `HashMap` updated with a get-then-put
  that is not atomic, and `poolFares = poolFares + value` is an unsynchronised
  read-modify-write. When two threads update the same driver at the same moment, one of the
  two additions is lost. There are only 12 drivers spread over 150 files, so collisions are
  near certain with 8 or more threads. On 1 thread nothing overlaps, which is why it
  "works most days".
- 3 and 4: `warnings` is a plain `ArrayList`. `addWarning` loops over the list while other
  threads append to it, which throws `ConcurrentModificationException`. The check-then-add
  dedup also races.
- The crashes are hidden: `ExecutorService.execute` lets a worker die without the caller
  hearing about it, and the return value of `awaitTermination` is ignored. Partial results
  get reported as if they were final.
- 5: `processFile` opens a `BufferedReader` and never closes it (no try-with-resources).
- Not yet seen at run time, but it will matter: an unknown trip type (for example the
  coming `DELIVERY`) falls through the `if / else if` with no `else`, so the trip is skipped
  without any warning. Malformed lines would crash the file they are in.

Most dangerous for Odo so far: the silent underpayment (1). It is wrong on every busy run,
it is never flagged, and drivers get paid from it.
