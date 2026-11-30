#!/usr/bin/env bash
# IF-X06: while business threads keep constructing and publishing instances, does InitFix migrate every instance
# it promised to migrate during the stage A -> heap scan -> stage B -> stage C window?
#
#   bash tests/adversarial/initfix-heap/run.sh                 # all scenarios
#   bash tests/adversarial/initfix-heap/run.sh --strict         # CI gate: declared states must hold
#   bash tests/adversarial/initfix-heap/run.sh --strict --only heap-window-8
#   bash tests/adversarial/initfix-heap/run.sh --strict --only heap-window --threads 32
#   SEED=123 bash tests/adversarial/initfix-heap/run.sh --strict   # fixed-seed regression
#
# One JBR child JVM per scenario. Every verdict is read from the objects themselves (added field, a field only the
# new constructor can write, and the initialisation payload); nothing is judged from Remold's own reports or logs.
set -uo pipefail
cd "$(dirname "$0")"

STRICT=0
ONLY=""
THREADS=""
SEED="${SEED:-20261130}"
while [ $# -gt 0 ]; do
  case "$1" in
    --strict) STRICT=1; shift;;
    --only) ONLY="$2"; shift 2;;
    --threads) THREADS="$2"; shift 2;;
    --seed) SEED="$2"; shift 2;;
    -h|--help) sed -n '2,12p' "$0"; exit 0;;
    *) echo "unknown argument: $1" >&2; exit 2;;
  esac
done

ROOT="$(cd ../../.. && pwd)"
OUT="$PWD/results"
JBR="${JBR_HOME:-/opt/idea/jbr}"
if [ ! -x "$JBR/bin/java" ]; then
  echo "HEAPSCAN-SKIP: no JBR at $JBR (set JBR_HOME); this probe needs a real JBR child"
  echo "state=SKIPPED"
  [ "$STRICT" -eq 1 ] && exit 1
  exit 2
fi

AGENT="${HEAPSCAN_AGENT_JAR:-$ROOT/core/build/libs/remold-agent.jar}"
# REBUILD=1 rebuilds the agent even when a jar is present: without it a stale jar would silently be measured,
# which is the difference between evidence and a story (mutation checks in particular need the fresh jar).
if [ "${REBUILD:-0}" = "1" ] || [ ! -f "$AGENT" ]; then
  echo "== building :core:shadowJar (REBUILD=${REBUILD:-0}) =="
  ( cd "$ROOT" && ./gradlew :core:shadowJar --console=plain -q ) || {
    echo "HEAPSCAN-SKIP: cannot build $AGENT" >&2; [ "$STRICT" -eq 1 ] && exit 1; exit 2; }
fi

rm -rf "$OUT"; mkdir -p "$OUT/logs" "$OUT/classes" "$OUT/criteria" "$OUT/probe-classes"
JAVAC="$JBR/bin/javac"
[ -x "$JAVAC" ] || JAVAC="javac"
echo "   (probe javac: $JAVAC)"
"$JAVAC" -nowarn -d "$OUT/probe-classes" -cp "$AGENT" src/heapscan/*.java 2> "$OUT/logs/probe-javac.log" || {
  echo "HEAPSCAN-FAIL: probe does not compile (see $OUT/logs/probe-javac.log)" >&2; exit 1; }

run_mode() { # run_mode <mode> <threads> [extra -D args...]
  local mode="$1" nthreads="$2"; shift 2
  local work="$OUT/classes/$mode-$nthreads"
  mkdir -p "$work/src/heapscan/fixture"
  local hs="$OUT/logs/$mode-$nthreads.hs_err"
  local log="$OUT/logs/$mode-$nthreads.log"
  local start; start=$(date +%s)
  "$JBR/bin/java" \
    -XX:+IgnoreUnrecognizedVMOptions -XX:+AllowEnhancedClassRedefinition \
    -XX:ErrorFile="$hs" \
    -javaagent:"$AGENT=$work" \
    -Dremold.agent.file_shake_ms=200 \
    -Dremold.plugins=__probe_none__ \
    -Dremold.agent.debug=false \
    -Dremold.agent.two_phase=true \
    -Dremold.vcs.enabled=true \
    -Dheapscan.mode="$mode" -Dheapscan.work="$work" \
    -Dheapscan.threads="$nthreads" -Dheapscan.seed="$SEED" \
    -Dheapscan.deadlineMs=30000 -Dheapscan.criteriaDir="$OUT/criteria" \
    "$@" \
    --add-exports java.base/jdk.internal.misc=ALL-UNNAMED \
    --add-exports java.base/jdk.internal.loader=ALL-UNNAMED \
    -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
    -cp "$OUT/probe-classes:$work:$AGENT" heapscan.HeapScanProbe > "$log" 2>&1
  local rc=$?
  local secs=$(( $(date +%s) - start ))
  local state hsflag="no"
  state=$(sed -n 's/^HEAPSCAN-VERDICT .*state=\([A-Za-z_-]*\).*/\1/p' "$log" | tail -1)
  [ -f "$hs" ] && hsflag="yes"
  if [ "$hsflag" = "yes" ]; then state="VM_FATAL"; fi
  [ -n "$state" ] || state="NO-VERDICT"
  printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$mode-$nthreads" "$state" "$rc" "$secs" "$hsflag" "$SEED" \
    >> "$OUT/summary.tsv"
  echo "  $mode-$nthreads: state=$state rc=$rc ${secs}s hs_err=$hsflag"
}

# One list, two consumers: the probe prints the same names through -Dheapscan.listModes=true and the check below
# fails when they disagree, so a typo can never turn a scenario into a different experiment.
SCENARIOS="heap-window-8 heap-window-32 heap-no-trigger-8 heap-bystander-8"

probe_modes() {
  "$JBR/bin/java" -Dheapscan.listModes=true -cp "$OUT/probe-classes:$AGENT" heapscan.HeapScanProbe \
    | sed -n 's/^HEAPSCAN-MODE //p'
}

self_check_modes() {
  local from_probe from_script
  from_probe=$(probe_modes | sort | tr '\n' ' ')
  from_script=$(printf '%s\n' heap-window heap-no-trigger heap-bystander | sort | tr '\n' ' ')
  echo "probe modes : $from_probe"
  echo "script modes: $from_script"
  [ "$from_probe" = "$from_script" ]
}

# An unknown mode has to be INCONCLUSIVE with a non-zero exit, never silently downgraded to a working scenario.
self_check_unknown_mode() {
  local log="$OUT/logs/selfcheck-unknown-mode.log"
  "$JBR/bin/java" -XX:+IgnoreUnrecognizedVMOptions \
    -javaagent:"$AGENT=$OUT/classes/selfcheck" \
    -Dheapscan.mode=definitely-not-a-mode -Dheapscan.work="$OUT/classes/selfcheck" \
    -Dheapscan.criteriaDir="$OUT/criteria" \
    -cp "$OUT/probe-classes:$OUT/classes/selfcheck:$AGENT" heapscan.HeapScanProbe > "$log" 2>&1
  local rc=$?
  local state; state=$(sed -n 's/^HEAPSCAN-VERDICT .*state=\([A-Za-z_-]*\).*/\1/p' "$log" | tail -1)
  echo "  unknown mode: state=${state:-<none>} rc=$rc (expect INCONCLUSIVE / 2)"
  printf 'selfcheck-unknown-mode\t%s\t%s\t%s\t%s\t%s\n' "${state:-NO-VERDICT}" "$rc" "0" "no" "$SEED" \
    >> "$OUT/summary.tsv"
  [ "$state" = "INCONCLUSIVE" ] && [ "$rc" = "2" ]
}

# A thread count outside 8..32 is a precondition failure, not a smaller experiment.
self_check_thread_bounds() {
  local log="$OUT/logs/selfcheck-thread-bounds.log"
  "$JBR/bin/java" -XX:+IgnoreUnrecognizedVMOptions \
    -javaagent:"$AGENT=$OUT/classes/selfcheck" \
    -Dheapscan.mode=heap-window -Dheapscan.work="$OUT/classes/selfcheck" \
    -Dheapscan.threads=4 -Dheapscan.criteriaDir="$OUT/criteria" \
    -cp "$OUT/probe-classes:$OUT/classes/selfcheck:$AGENT" heapscan.HeapScanProbe > "$log" 2>&1
  local rc=$?
  local state; state=$(sed -n 's/^HEAPSCAN-VERDICT .*state=\([A-Za-z_-]*\).*/\1/p' "$log" | tail -1)
  echo "  threads=4: state=${state:-<none>} rc=$rc (expect INCONCLUSIVE / 2)"
  [ "$state" = "INCONCLUSIVE" ] && [ "$rc" = "2" ]
}

mkdir -p "$OUT/classes/selfcheck/src/heapscan/fixture"
printf 'mode\tstate\texit\tsecs\ths_err\tseed\n' > "$OUT/summary.tsv"
echo "== IF-X06: concurrent instance creation across the stage A / heap scan / stage B / stage C window =="
echo "   runtime: $("$JBR/bin/java" -version 2>&1 | head -1)  seed: $SEED"

if ! self_check_modes; then
  echo "HEAPSCAN RESULT: mode lists disagree - refusing to run a scenario set that cannot be trusted"
  exit 1
fi
if ! self_check_unknown_mode; then
  echo "HEAPSCAN RESULT: an unknown mode was not INCONCLUSIVE - the dispatch falls back to a real scenario"
  exit 1
fi
if ! self_check_thread_bounds; then
  echo "HEAPSCAN RESULT: a thread count outside 8..32 was accepted - the parameter bounds are not enforced"
  exit 1
fi

run() { # run <scenario> <mode> <threads>
  local scenario="$1" mode="$2" nthreads="$3"
  if [ -n "$ONLY" ] && [ "$ONLY" != "$scenario" ] && [ "$ONLY" != "$mode" ]; then return 0; fi
  echo "---- $scenario (threads=$nthreads)"
  run_mode "$mode" "$nthreads"
}

run heap-window-8 heap-window 8
run heap-window-32 heap-window 32
run heap-no-trigger-8 heap-no-trigger 8
run heap-bystander-8 heap-bystander 8

# ---------------------------------------------------------------- summary
echo
echo "############ IF-X06 SUMMARY ############"
echo "hs_err search: $OUT/logs/<scenario>.hs_err (child runs with -XX:ErrorFile); 'no' = no fatal report"
printf '%-22s %-13s %-6s %-6s %s\n' "scenario" "state" "exit" "secs" "hs_err"
expected_state() {
  case "$1" in
    heap-window-8|heap-window-32) echo "MIGRATED";;   # every promised instance migrated, none silently missed
    heap-no-trigger-8) echo "NO-PATCH";;              # control: with no round nothing may be migrated
    heap-bystander-8) echo "BOUNDED";;                # control: an unrelated class migrated, the target untouched
    selfcheck-unknown-mode) echo "INCONCLUSIVE";;
    *) echo "?";;
  esac
}

fail=0
while IFS=$'\t' read -r scenario state rc secs hs seed; do
  [ "$scenario" = "mode" ] && continue
  want=$(expected_state "$scenario")
  printf '%-22s %-13s %-6s %-6s %s\n' "$scenario" "$state" "$rc" "$secs" "$hs"
  if [ "$scenario" = "selfcheck-unknown-mode" ]; then
    continue
  fi
  if [ "$state" != "$want" ]; then
    echo "  !! $scenario: observed $state but the scenario declares $want"
    fail=1
  fi
  if [ -f "$OUT/criteria/$([ "${scenario%-*}" = "heap" ] && echo "$scenario" || echo "$scenario" | sed 's/-\(8\|32\)$//').tsv" ]; then
    crit="$OUT/criteria/$(echo "$scenario" | sed 's/-\(8\|32\)$//').tsv"
  else
    crit="$OUT/criteria/$(echo "$scenario" | sed 's/-\(8\|32\)$//').tsv"
  fi
  if [ -f "$crit" ]; then
    if grep -q $'\tfalse\thard$' "$crit"; then
      echo "  !! $scenario: hard criteria violated:"
      grep $'\tfalse\thard$' "$crit" | sed 's/^/     - /'
      fail=1
    fi
  else
    echo "  !! $scenario: no criteria table was written (the probe could not report its verdict)"
    fail=1
  fi
done < "$OUT/summary.tsv"

if [ "$fail" -ne 0 ]; then
  echo "HEAPSCAN RESULT: NOT as declared - see $OUT/logs/ and the per-scenario OBS lines"
  echo "                 (INCONCLUSIVE = the probe could not judge - never green)."
  exit 1
fi
echo "HEAPSCAN RESULT: every scenario matches its declared state and no hard criterion broke."
echo "                 MIGRATED = promised instances were all migrated; NO-PATCH/BOUNDED = negative controls."
