#!/usr/bin/env bash
# Control experiment for the watchdog path (opt-in, never part of run.sh or CI).
#
# Why it exists: on a GitHub runner the gc-storm no-trigger control twice hit the 300s watchdog, and there was
# nothing in the uploaded artifact to look at. The harness now dumps the child's threads and prints
# `stalledIn=<category>` when the watchdog fires; this script proves that path really works by *making* a child
# stall (CG_STALL_MS) under a deliberately tiny watchdog (RUN_TIMEOUT=5).
#
# What it asserts (fail-closed):
#   1. the harness exits 1 - a timeout must stay a failure, never PASS/UPSTREAM (C1);
#   2. the row still says no-trigger=CRASH and the summary counts control_bad=1 (the counter is not decoration);
#   3. the scenario log carries a watchdog kill line, a thread dump with real threads, and stalledIn=<category>.
set -uo pipefail
cd "$(dirname "$0")"
OUT="${TMPDIR:-/tmp}/concurrency-timeout-control.out"
ONLY=gc-storm RUN_TIMEOUT="${RUN_TIMEOUT:-5}" CG_STALL_MS="${CG_STALL_MS:-60000}" \
  bash run.sh > "$OUT" 2>&1
rc=$?
log="b/logs/gc-storm-no-trigger.log"
ok=1

echo "watchdog policy: RUN_TIMEOUT=${RUN_TIMEOUT:-5}s, injected stall ${CG_STALL_MS:-60000}ms"
grep -m1 '^SCENARIO gc-storm' "$OUT" || true
grep -m1 '^pass=' "$OUT" || true
echo "harness exit        : $rc   (expect 1)"
echo "watchdog kill lines : $(grep -c 'WATCHDOG: child killed' "$log")   (expect 1)"
echo "dump headers        : $(grep -c 'THREAD DUMP' "$log")   (expect 1)"
echo "threads in dump     : $(grep -cE '^\"' "$log")   (expect >= 10)"
echo "attribution         : $(grep -m1 'OBS gc-storm.no-trigger.stalledIn' "$log")"

[ "$rc" -eq 1 ] || ok=0
grep -q 'no-trigger=CRASH' "$OUT" || ok=0
grep -q 'control_bad=1' "$OUT" || ok=0
grep -q 'WATCHDOG: child killed after' "$log" || ok=0
grep -qE 'OBS gc-storm\.no-trigger\.stalledIn = (probe-sleep|probe-hotswap|vm-redefine|initfix-patch|unknown)' \
  "$log" || ok=0
[ "$(grep -cE '^\"' "$log")" -ge 10 ] || ok=0

if [ "$ok" -eq 1 ]; then
  echo "TIMEOUT CONTROL OK: bounded kill + thread dump + attribution, verdict stayed CRASH"
  exit 0
fi
echo "TIMEOUT CONTROL FAILED: the watchdog path did not behave (see $OUT and $log)"
exit 1
