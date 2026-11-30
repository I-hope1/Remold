#!/usr/bin/env bash
# Mutation red map: apply one temporary behavioural mutation at a time to core/, run the JUnit/HSTest
# suite, record which test cases turned red, restore the file byte-for-byte, and emit one row per mutation.
#
#   bash tests/adversarial/mutation-redmap/run.sh              # full sweep (mutations.tsv, serial)
#   bash tests/adversarial/mutation-redmap/run.sh --only m05-pending-weakkey
#   bash tests/adversarial/mutation-redmap/run.sh --summary    # report from results/ (no mutation, fast)
#
# Why serial: the suite is CPU-bound and timing-sensitive; two sweeps at once would pollute the verdicts.
# Why `git checkout` for restore: the mutation must leave no trace - the sweep asserts `git diff` is empty
# after every single mutation, and the whole sweep refuses to start on a dirty tree.
#
# Authoritative red signal: the JUnit XML under tests/build/test-results/test/*.xml (parsed by collect.py).
# The console log is only read to tell "the test task really ran" from "UP-TO-DATE / compile failure".
set -uo pipefail
cd "$(dirname "$0")"
ROOT="$(cd ../../.. && pwd)"
MAP=mutations.tsv
OUT=results
RUN_TIMEOUT="${RUN_TIMEOUT:-900}"
GRADLE_ARGS=(":tests:test" "--console=plain" "--no-daemon")

MODE=full
ONLY=""
while [ $# -gt 0 ]; do
  case "$1" in
    --summary) MODE=summary; shift;;
    --full) MODE=full; shift;;
    --only) ONLY="${2:?--only needs a comma separated id list}"; shift 2;;
    *) echo "unknown argument: $1" >&2; exit 2;;
  esac
done

if [ "$MODE" = "summary" ]; then
  [ -f "$OUT/map.tsv" ] || {
    echo "no sweep recorded yet: $OUT/map.tsv is missing (run: bash tests/adversarial/mutation-redmap/run.sh)" >&2
    exit 1
  }
  exec python3 analyze.py "$OUT"
fi

[ -f "$MAP" ] || { echo "missing $MAP" >&2; exit 1; }

# The sweep's own output directory is the only tracked path allowed to differ: everything else means a
# source mutation (or a stray edit) is already in the tree and the red map would be measuring that.
clean_except_results() {
  local dirty
  dirty=$(git -C "$ROOT" diff --name-only | grep -v '^tests/adversarial/mutation-redmap/results/' || true)
  if [ -n "$dirty" ]; then
    echo "worktree has tracked modifications outside the sweep output; refusing to run:" >&2
    echo "$dirty" >&2
    return 1
  fi
  return 0
}
clean_except_results || exit 1

mkdir -p "$OUT/logs" "$OUT/failed" "$OUT/diffs"
[ -f "$OUT/map.tsv" ] || printf 'id\tstatus\tfailed\tjudged\ttask\texit\tsecs\n' > "$OUT/map.tsv"

echo "== mutation red map: $(($(wc -l < "$MAP") - 2)) mutations, serial, timeout ${RUN_TIMEOUT}s per run =="

while IFS=$'\t' read -r id file find replace mechanism; do
  case "$id" in ''|'#'*) continue;; esac
  if [ -n "$ONLY" ] && [[ ",$ONLY," != *",$id,"* ]]; then continue; fi
  # Resumable: a row that already carries a terminal verdict is not re-run (the sweep can be
  # interrupted and restarted without losing or duplicating work).
  if awk -F'\t' -v id="$id" '$1==id && ($2=="killed" || $2=="survived") {found=1} END {exit !found}' "$OUT/map.tsv"; then
    echo
    echo "---- $id: already recorded, skipping"
    continue
  fi
  echo
  echo "---- $id: $mechanism"
  if ! git -C "$ROOT" diff --quiet -- "$file"; then
    echo "  dirty target file before mutation; skipping" >&2
    printf '%s\tDIRTY\t0\t0\t-\t-\t0\n' "$id" >> "$OUT/map.tsv"
    continue
  fi
  if ! python3 mutate.py apply "$ROOT/$file" "$find" "$replace"; then
    printf '%s\tANCHOR-MISS\t0\t0\t-\t-\t0\n' "$id" >> "$OUT/map.tsv"
    echo "  anchor did not resolve exactly once; skipped" >&2
    continue
  fi
  python3 mutate.py diff "$ROOT/$file" > "$OUT/diffs/$id.diff"
  # The XML set must belong to *this* run: an aborted predecessor leaves a partial/stale tree behind.
  rm -rf "$ROOT/tests/build/test-results/test"
  start=$(date +%s)
  timeout "$RUN_TIMEOUT" "$ROOT/gradlew" -p "$ROOT" "${GRADLE_ARGS[@]}" > "$OUT/logs/$id.log" 2>&1
  rc=$?
  elapsed=$(( $(date +%s) - start ))
  # Restore first: nothing below may leave the tree mutated even if parsing fails.
  git -C "$ROOT" checkout -- "$file"
  if ! clean_except_results; then
    echo "  RESTORE FAILED for $file - stopping" >&2
    printf '%s\tRESTORE-FAIL\t0\t0\t-\t%s\t%s\n' "$id" "$rc" "$elapsed" >> "$OUT/map.tsv"
    exit 1
  fi
  task=$(grep -m1 '^> Task :tests:test' "$OUT/logs/$id.log" || true)
  case "$task" in
    "")            taskstate="NOT-RUN";;
    *UP-TO-DATE*)  taskstate="UP-TO-DATE";;
    *FROM-CACHE*)  taskstate="FROM-CACHE";;
    *FAILED*)      taskstate="FAILED";;
    *)             taskstate="EXECUTED";;
  esac
  if [ "$taskstate" = "NOT-RUN" ] && grep -q 'compileJava FAILED\|Compilation failed' "$OUT/logs/$id.log"; then
    printf '%s\tBUILD-FAIL\t0\t0\t%s\t%s\t%s\n' "$id" "$taskstate" "$rc" "$elapsed" >> "$OUT/map.tsv"
    echo "  BUILD-FAIL (mutation must compile; excluded from killed/survived)" >&2
    continue
  fi
  if [ "$rc" -eq 124 ]; then
    printf '%s\tHANG\t0\t0\t%s\t%s\t%s\n' "$id" "$taskstate" "$rc" "$elapsed" >> "$OUT/map.tsv"
    echo "  HANG after ${RUN_TIMEOUT}s; restored and continuing" >&2
    continue
  fi
  python3 collect.py "$ROOT/tests/build/test-results/test" > "$OUT/failed/$id.txt" 2> "$OUT/failed/$id.err"
  read -r nfailed njudged nskipped < "$OUT/failed/$id.txt" || true
  tail -n +2 "$OUT/failed/$id.txt" > "$OUT/failed/$id.names"
  if [ "$taskstate" != "EXECUTED" ]; then
    status="NOT-RERUN"
  elif [ "${nfailed:-0}" -gt 0 ]; then
    status="killed"
  elif [ "$rc" -ne 0 ]; then
    # No failing test case but the build failed: the suite never really judged this mutation
    # (worker crash, XML loss, ...). Never report that as "survived".
    status="INCONCLUSIVE"
  elif ! grep -q 'BUILD SUCCESSFUL' "$OUT/logs/$id.log"; then
    status="INCONCLUSIVE"
  else
    status="survived"
  fi
  printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$id" "$status" "${nfailed:-0}" "${njudged:-0}" "$taskstate" "$rc" "$elapsed" >> "$OUT/map.tsv"
  echo "  $status: failed=${nfailed:-0} judged=${njudged:-0} task=$taskstate rc=$rc ${elapsed}s"
done < "$MAP"

echo
python3 analyze.py "$OUT"
