#!/usr/bin/env bash
# IF-X06-BATCH: is the *batch* instance scan (`LibTool.getInstancesBatch` -> one `IterateThroughHeap` with a
# class-bitmask tag per target) correct when 8/16/32 host classes are scanned in one call - and what happens when
# instances are published while that scan runs?
#
#   bash tests/adversarial/initfix-batch/run.sh --strict
#   bash tests/adversarial/initfix-batch/run.sh --list-modes
#   bash tests/adversarial/initfix-batch/run.sh --strict --only static-32
#   SEED=7 bash tests/adversarial/initfix-batch/run.sh --strict
#   REBUILD=1 bash tests/adversarial/initfix-batch/run.sh --strict      # rebuild the agent jar first
#
# One real JBR child JVM per scenario and seed. The probe builds a ledger of every object it constructs (strong
# reference + owning host + business id) and compares the scan result against that ledger by reference identity
# only - never equals/hashCode/class name. Per host it prints expected / actual / missing / duplicate / foreign.
#
# "We really used the batch entry" is measured, not claimed: LibTool.heapWalkCount() counts real heap walks in
# native code, so 8 or 16 targets must cost 1 walk and 32 must cost 2 (BATCH_TARGET_LIMIT=16), while the
# `unbatched-control` row performs the per-class loop and must cost 8. A silently degraded batch path cannot pass.
#
# Verdicts: PASS / FAIL / INCONCLUSIVE (precondition missing, e.g. no native batch entry) / CRASH / TIMEOUT.
# Exit: 0 all rows held, 1 a row failed, 3 a row was inconclusive, 2 usage error.
set -uo pipefail
cd "$(dirname "$0")"

HERE="$PWD"
ROOT="$(cd ../../.. && pwd)"
OUT="$HERE/results"
B="$HERE/b"
JBR="${JBR_HOME:-/opt/idea/jbr}"
AGENT="${BATCHSCAN_AGENT_JAR:-$ROOT/core/build/libs/remold-agent.jar}"
TIMEOUT="${BATCHSCAN_TIMEOUT:-300}"
STRICT=0
ONLY=""
SEED="${SEED:-20261201}"

while [ $# -gt 0 ]; do
  case "$1" in
    --strict) STRICT=1; shift;;
    --only) ONLY="${2:?--only needs a scenario}"; shift 2;;
    --seed) SEED="$2"; shift 2;;
    --list-modes) ONLY="__list__"; shift;;
    -h|--help) sed -n '2,20p' "$0"; exit 0;;
    *) echo "unknown argument: $1" >&2; exit 2;;
  esac
done

if [ ! -x "$JBR/bin/java" ]; then
  echo "BATCHSCAN-SKIP: no JBR at $JBR (set JBR_HOME); this probe needs a real JBR child" >&2
  echo "VERDICT INCONCLUSIVE"
  [ "$STRICT" -eq 1 ] && exit 3
  exit 3
fi

if [ "${REBUILD:-0}" = "1" ] || [ ! -f "$AGENT" ]; then
  echo "== building :core:shadowJar (REBUILD=${REBUILD:-0}) =="
  ( cd "$ROOT" && GRADLE_USER_HOME="$ROOT/.gradle-user" ./gradlew :core:shadowJar --console=plain -q ) || {
    echo "BATCHSCAN-INCONCLUSIVE: cannot build $AGENT" >&2; exit 3; }
fi

mkdir -p "$B/probe" "$OUT/logs"
JAVAC="$JBR/bin/javac"
[ -x "$JAVAC" ] || JAVAC="javac"
echo "   (probe javac: $JAVAC)"
"$JAVAC" -nowarn -d "$B/probe" -cp "$AGENT" src/batchscan/*.java 2> "$OUT/logs/probe-javac.log" || {
  echo "BATCHSCAN-FAIL: probe does not compile (see $OUT/logs/probe-javac.log)" >&2; exit 3; }

probe_modes() {
  "$JBR/bin/java" -cp "$B/probe:$AGENT" batchscan.BatchScanProbe --list-modes | sed -n 's/^MODE //p'
}

if [ "$ONLY" = "__list__" ]; then
  probe_modes
  exit 0
fi

# One list, two consumers: the script's table and the probe's --list-modes must agree, so a typo can never turn a
# scenario into a different experiment (and a scenario can never silently stop running).
SCRIPT_MODES="static-8 static-16 static-32 zero-host unrelated dual-loader concurrent-8 concurrent-32 unbatched-control no-scan-control"
PROBE_MODES="$(probe_modes | sort | tr '\n' ' ' | sed 's/ $//')"
SCRIPT_SORTED="$(printf '%s\n' $SCRIPT_MODES | sort | tr '\n' ' ' | sed 's/ $//')"
if [ "$PROBE_MODES" != "$SCRIPT_SORTED" ]; then
  echo "BATCHSCAN-FAIL: probe modes and script modes disagree" >&2
  echo "  probe : $PROBE_MODES" >&2
  echo "  script: $SCRIPT_SORTED" >&2
  exit 1
fi

if [ -n "$ONLY" ]; then
  found=0
  for m in $SCRIPT_MODES; do [ "$m" = "$ONLY" ] && found=1; done
  if [ "$found" -eq 0 ]; then
    echo "unknown scenario '$ONLY' (known: $SCRIPT_MODES)" >&2
    exit 2
  fi
  SCRIPT_MODES="$ONLY"
fi

# An unknown mode must be INCONCLUSIVE with a non-zero exit, never silently downgraded to a working scenario.
self_check_unknown_mode() {
  local log="$OUT/logs/selfcheck-unknown-mode.log"
  "$JBR/bin/java" -XX:+IgnoreUnrecognizedVMOptions -XX:ErrorFile="$OUT/logs/selfcheck.hs_err" \
    -javaagent:"$AGENT=$B/work" -Dremold.plugins=__probe_none__ -Dremold.agent.debug=false \
    -cp "$B/probe:$AGENT" batchscan.BatchScanProbe definitely-not-a-mode "$SEED" "$B/work" > "$log" 2>&1
  local rc=$?
  local state; state=$(sed -n 's/^OBS .*VERDICT = //p' "$log" | tail -1)
  echo "  unknown mode: verdict=${state:-<none>} rc=$rc (expect INCONCLUSIVE / 2)"
  [ "$state" = "INCONCLUSIVE" ] && [ "$rc" = "2" ]
}

if [ -z "$ONLY" ]; then
  echo "########## self-checks ##########"
  self_check_unknown_mode || { echo "BATCHSCAN-FAIL: unknown mode was not INCONCLUSIVE" >&2; exit 1; }
fi

seeds_for() {
  case "$1" in
    concurrent-8|concurrent-32) echo "$SEED $((SEED + 1))";;
    *) echo "$SEED $((SEED + 1)) $((SEED + 2))";;
  esac
}

printf '%-19s %-9s %-6s %-6s %-9s %-6s %-9s %-8s %-8s %-8s %s\n' \
  scenario seed hosts walks exp-walk secs instances missing duplicate foreign verdict
: > "$OUT/summary.tsv"

worst=0
rows=0
for mode in $SCRIPT_MODES; do
  for seed in $(seeds_for "$mode"); do
    tag="$mode-s$seed"
    log="$OUT/logs/$tag.log"
    hs="$OUT/logs/$tag.hs_err"
    start=$(date +%s)
    timeout "$TIMEOUT" "$JBR/bin/java" \
      -XX:+IgnoreUnrecognizedVMOptions -XX:+AllowEnhancedClassRedefinition \
      -XX:ErrorFile="$hs" \
      -javaagent:"$AGENT=$B/work" \
      -Dremold.plugins=__probe_none__ \
      -Dremold.agent.debug=false \
      -Dremold.agent.file_shake_ms=200 \
      -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
      -cp "$B/probe:$AGENT" batchscan.BatchScanProbe "$mode" "$seed" "$B/work" > "$log" 2>&1
    rc=$?
    secs=$(( $(date +%s) - start ))
    obs() { sed -n "s/^OBS ${mode}\.$1 = //p" "$log" | tail -1; }
    verdict="$(obs 'VERDICT')"
    [ -f "$hs" ] && verdict="VM_FATAL"
    case "$rc" in
      0) [ -n "$verdict" ] || verdict="NO-VERDICT";;
      1) verdict="${verdict:-FAIL}";;
      2) verdict="${verdict:-INCONCLUSIVE}";;
      124) verdict="TIMEOUT";;
      126|127) verdict="HARNESS($rc)";;
      *) verdict="${verdict:-CRASH($rc)}";;
    esac
    hosts="$(obs 'hosts')"; [ -z "$hosts" ] && hosts="-"
    walks="$(obs 'scan.heapsWalks')"; [ -z "$walks" ] && walks="$(obs 'control.unbatched.heapsWalks')"
    [ -z "$walks" ] && walks="$(obs 'control.noScan.heapsWalks')"; [ -z "$walks" ] && walks="-"
    expected="$(obs 'scan.heapsWalks.expected')"; [ -z "$expected" ] && expected="-"
    instances="$(obs 'instances.total')"; [ -z "$instances" ] && instances="-"
    missing="$(sed -n "s/^OBS ${mode}\..*\.totalMissing = //p" "$log" | tail -1)"
    duplicate="$(sed -n "s/^OBS ${mode}\..*\.totalDuplicate = //p" "$log" | tail -1)"
    foreign="$(sed -n "s/^OBS ${mode}\..*\.totalForeign = //p" "$log" | tail -1)"
    printf '%-19s %-9s %-6s %-6s %-9s %-6s %-9s %-8s %-8s %-8s %s\n' \
      "$mode" "$seed" "$hosts" "$walks" "$expected" "${secs}s" "$instances" "${missing:--}" \
      "${duplicate:--}" "${foreign:--}" "$verdict"
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$mode" "$seed" "$hosts" "$walks" "$expected" "$secs" \
      "$instances" "${missing:--}" "${duplicate:--}" "${foreign:--}" "$verdict" >> "$OUT/summary.tsv"
    rows=$((rows + 1))
    case "$verdict" in
      PASS) ;;
      FAIL|ERROR|VM_FATAL|NO-VERDICT|TIMEOUT|HARNESS*|CRASH*) worst=1 ;;
      *) [ "$worst" -eq 0 ] && worst=3 ;;
    esac
  done
done

echo
echo "rows=$rows worst=$worst logs=$OUT"
if [ "$worst" -eq 1 ]; then
  echo "BATCHSCAN-FAILED (see $OUT/logs)"
elif [ "$worst" -eq 3 ]; then
  echo "BATCHSCAN-INCONCLUSIVE (a precondition was not met; --strict treats this as red)"
fi
if [ "$STRICT" -eq 1 ] && [ "$worst" -ne 0 ]; then
  exit "$worst"
fi
exit "$worst"
