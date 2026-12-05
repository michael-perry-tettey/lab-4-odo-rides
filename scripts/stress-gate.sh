#!/usr/bin/env bash
# Runs the provided stress harness and fails unless every run is correct, no worker
# crashed, and every log reader that was opened was also closed.
# Usage: scripts/stress-gate.sh [runs] [threads]   (classes must be in target/classes)
set -euo pipefail
runs="${1:-200}"
threads="${2:-16}"
out="$(java -cp target/classes BatchTally stress "$runs" "$threads" 2>&1)"
echo "$out"

summary="$(grep -E '^--- [0-9]+ runs on' <<<"$out" || true)"
readers="$(grep -E '^--- log readers opened' <<<"$out" || true)"
if [[ -z "$summary" || -z "$readers" ]]; then
  echo "FAIL: stress harness did not print its summary" >&2
  exit 1
fi

wrong="$(sed -E 's/.*: ([0-9]+) wrong.*/\1/' <<<"$summary")"
crashed="$(sed -E 's/.*, ([0-9]+) with a crashed worker.*/\1/' <<<"$summary")"
opened="$(sed -E 's/.*opened: ([0-9]+).*/\1/' <<<"$readers")"
closed="$(sed -E 's/.*closed: ([0-9]+).*/\1/' <<<"$readers")"

status=0
[[ "$wrong" -eq 0 ]]   || { echo "FAIL: $wrong of $runs runs were wrong" >&2; status=1; }
[[ "$crashed" -eq 0 ]] || { echo "FAIL: $crashed runs had a crashed worker" >&2; status=1; }
[[ "$opened" -eq "$closed" ]] || { echo "FAIL: readers leaked ($opened opened, $closed closed)" >&2; status=1; }
[[ $status -eq 0 ]] && echo "PASS: $runs runs on $threads threads, all correct, no crashes, no leaked readers"
exit $status
