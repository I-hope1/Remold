#!/usr/bin/env bash
# TX-CRIT: what is left after the stage C redefine really fails?
#
#   bash tests/adversarial/txcrit/run.sh             # both fault sources + control
#   bash tests/adversarial/txcrit/run.sh --strict     # CI-gate form: no green unless a real verdict landed
#   bash tests/adversarial/txcrit/run.sh --only control
#
# Fault sources (kept apart on purpose, never mixed into one number):
#   control          - no injection; the plain two-phase path must still hot-swap.
#   injected         - `redefineClasses` itself fails at stage C through the test seam
#                      (-Dremold.test.stageCInjectedFailure). Proves *transaction-state handling only*;
#                      it is NOT evidence about how JBR behaves when it really refuses a redefinition.
#   real-jvm-reject  - a change the JVM itself refuses at stage C (removing a method: stage A installs a
#                      skeleton that keeps it, stage C's bytes no longer declare it).
#
# Verdict states: RECOVERABLE / POISONED / VM_FATAL / INCONCLUSIVE. INCONCLUSIVE is never green.
# Requires a JBR-able runtime (enhanced redefine). Without one this script SKIPs loudly and, in --strict
# mode, exits non-zero - a missing runtime must never look like a pass.
set -uo pipefail
cd "$(dirname "$0")"
ROOT="$(cd ../../.. && pwd)"
OUT=results
AGENT="${REJECT_AGENT_JAR:-$ROOT/core/build/libs/remold-agent.jar}"
STRICT=0
ONLY=""
while [ $# -gt 0 ]; do
  case "$1" in
    --strict) STRICT=1; shift;;
    --only) ONLY="${2:?--only needs a mode}"; shift 2;;
    *) echo "unknown argument: $1" >&2; exit 2;;
  esac
done

# ---------------------------------------------------------------- runtime
JBR="${JBR_HOME:-/opt/idea/jbr}"
if [ ! -x "$JBR/bin/java" ]; then
  echo "TXCRIT-SKIP: no enhanced JBR runtime at $JBR/bin/java (set JBR_HOME); stage C behaviour needs"
  echo "             -XX:+AllowEnhancedClassRedefinition, a plain JVM cannot exercise this path."
  echo "TXCRIT-VERDICT state=SKIPPED reason=no-jbr"
  [ "$STRICT" -eq 1 ] && exit 1
  exit 2
fi
if [ ! -f "$AGENT" ]; then
  echo "== agent JAR missing, building :core:shadowJar =="
  ( cd "$ROOT" && ./gradlew :core:shadowJar --console=plain -q ) || {
    echo "TXCRIT-SKIP: cannot build $AGENT" >&2; [ "$STRICT" -eq 1 ] && exit 1; exit 2; }
fi

rm -rf "$OUT"; mkdir -p "$OUT/logs" "$OUT/classes"
CP="$ROOT/core/build/libs/remold-agent.jar"
mkdir -p "$OUT/probe-classes"
# Compile the probe with the SAME runtime it will run on: a newer system javac emits a class file version
# the child JBR cannot load, and the failure would look like a probe bug instead of a toolchain mismatch.
JAVAC="$JBR/bin/javac"
[ -x "$JAVAC" ] || JAVAC="javac"
echo "   (probe javac: $JAVAC)"
"$JAVAC" -nowarn -d "$OUT/probe-classes" -cp "$CP" src/txcrit/*.java 2> "$OUT/logs/probe-javac.log" || {
  echo "TXCRIT-FAIL: probe does not compile (see $OUT/logs/probe-javac.log)" >&2; exit 1; }

run_mode() { # run_mode <mode> <extra -D args...>
  local mode="$1"; shift
  local work="$OUT/classes/$mode"
  mkdir -p "$work/src/txcrit/fixture"
  local hs="$OUT/logs/$mode.hs_err"
  local log="$OUT/logs/$mode.log"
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
    -Dtxcrit.mode="$mode" -Dtxcrit.work="$work" -Dtxcrit.deadlineMs=30000 \
    -Dtxcrit.armFile="$OUT/logs/$mode.arm" \
    -Dtxcrit.criteriaDir="$OUT/criteria" \
    "$@" \
    --add-exports java.base/jdk.internal.misc=ALL-UNNAMED \
    --add-exports java.base/jdk.internal.loader=ALL-UNNAMED \
    --add-exports java.base/jdk.internal.reflect=ALL-UNNAMED \
    -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
    -cp "$OUT/probe-classes:$work:$CP" txcrit.TxCritProbe > "$log" 2>&1
  local rc=$?
  local secs=$(( $(date +%s) - start ))
  local state hsflag="no"
  state=$(sed -n 's/^TXCRIT-VERDICT .*state=\([A-Z_]*\).*/\1/p' "$log" | tail -1)
  [ -f "$hs" ] && hsflag="yes"
  if [ "$hsflag" = "yes" ]; then state="VM_FATAL"; fi
  [ -n "$state" ] || state="NO-VERDICT"
  printf '%s\t%s\t%s\t%s\t%s\n' "$mode" "$state" "$rc" "$secs" "$hsflag" >> "$OUT/summary.tsv"
  echo "  $mode: state=$state rc=$rc ${secs}s hs_err=$hsflag"
}

: > "$OUT/summary.tsv"
echo "== TX-CRIT: stage C redefine failure -> can the runtime still be trusted? (runtime: $("$JBR/bin/java" -version 2>&1 | head -1)) =="

if [ -z "$ONLY" ] || [ "$ONLY" = "control" ]; then
  echo "---- control (no injection; the real two-phase path must work)"
  run_mode control
fi
if [ -z "$ONLY" ] || [ "$ONLY" = "injected" ]; then
  echo "---- injected (stage C redefine throws at the call boundary; transaction handling only)"
  run_mode injected \
    -Dremold.test.stageCInjectedFailure=txcrit.InjectedStageCFailure \
    -Dremold.test.stageCInjectedRounds=1
fi
if [ -z "$ONLY" ] || [ "$ONLY" = "injected-persistent" ]; then
  echo "---- injected-persistent (stage C keeps failing; the class stays at stage A, then one legal swap)"
  run_mode injected-persistent \
    -Dremold.test.stageCInjectedFailure=txcrit.InjectedStageCFailure \
    -Dremold.test.stageCInjectedRounds=99 \
    -Dremold.test.stageCInjectedSinglePhase=true
fi
if [ -z "$ONLY" ] || [ "$ONLY" = "group" ]; then
  echo "---- group (control: a host + renumbered anonymous group really applies)"
  run_mode group
fi
if [ -z "$ONLY" ] || [ "$ONLY" = "group-inject" ]; then
  echo "---- group-inject (stage C fails for the group; it must NOT be counted as applied)"
  run_mode group-inject \
    -Dremold.test.stageCInjectedFailure=txcrit.InjectedStageCFailure \
    -Dremold.test.stageCInjectedRounds=99 \
    -Dremold.test.stageCInjectedSinglePhase=true
fi
if [ -z "$ONLY" ] || [ "$ONLY" = "group-stuck" ]; then
  echo "---- group-stuck (group + failure never clears: nothing may be counted as applied)"
  run_mode group-stuck \
    -Dremold.test.stageCInjectedFailure=txcrit.InjectedStageCFailure \
    -Dremold.test.stageCInjectedRounds=99 \
    -Dremold.test.stageCInjectedSinglePhase=true \
    -Dtxcrit.neverDisarm=true
fi
if [ -z "$ONLY" ] || [ "$ONLY" = "injected-stuck" ]; then
  echo "---- injected-stuck (negative control: the failure never clears, so nothing may recover)"
  run_mode injected-stuck \
    -Dremold.test.stageCInjectedFailure=txcrit.InjectedStageCFailure \
    -Dremold.test.stageCInjectedRounds=99 \
    -Dremold.test.stageCInjectedSinglePhase=true \
    -Dtxcrit.neverDisarm=true
fi
if [ -z "$ONLY" ] || [ "$ONLY" = "real-jvm-reject" ]; then
  echo "---- real-jvm-reject (the JVM itself refuses stage C: method removal)"
  run_mode real-jvm-reject
fi

# ---------------------------------------------------------------- summary
echo
echo "############ TX-CRIT SUMMARY ############"
echo "hs_err search: $OUT/logs/<scenario>.hs_err (child runs with -XX:ErrorFile); 'no' = no fatal"
echo "               error report existed after the child exited, so nothing points at a dead JVM."
printf '%-18s %-48s %-6s %-6s %s\n' "scenario" "state" "exit" "secs" "hs_err"
# Expected state per scenario. POISONED is written where the product really leaves the runtime inconsistent -
# it is a finding, not a failure of the harness; what must never happen is a hard criterion breaking, or a
# scenario drifting away from its declared expectation.
expected_state() {
  case "$1" in
    control|injected|injected-persistent|group|real-jvm-reject) echo "RECOVERABLE";;
    group-inject) echo "POISONED";;   # host keeps the old body while its anonymous classes took the new one
    group-stuck) echo "POISONED";;    # same, and the failure never clears
    injected-stuck) echo "POISONED";; # negative control: the failure never clears
    *) echo "?";;
  esac
}

fail=0
while IFS=$'\t' read -r mode state rc secs hs; do
  want=$(expected_state "$mode")
  printf '%-18s %-14s (expected %-11s) %-6s %-6s %s\n' "$mode" "$state" "$want" "$rc" "$secs" "$hs"
  if [ "$state" != "$want" ]; then
    echo "  !! $mode: observed $state but the scenario declares $want"
    fail=1
  fi
  # Hard criteria are the invariants of this batch; they must hold whatever the expected state is, so a
  # mutation that makes a rolled-back group count as applied cannot hide behind an expected POISONED.
  if [ -f "$OUT/criteria/$mode.tsv" ]; then
    # Table layout: <name>\t<true|false>\t<hard|hazard|info>
    if grep -q $'\tfalse\thard$' "$OUT/criteria/$mode.tsv"; then
      echo "  !! $mode: hard criteria violated:"
      grep $'\tfalse\thard$' "$OUT/criteria/$mode.tsv" | sed 's/^/     - /'
      fail=1
    fi
  else
    echo "  !! $mode: no criteria table was written (the probe could not report its verdict)"
    fail=1
  fi
done < "$OUT/summary.tsv"
if grep -q '^injected' "$OUT/summary.tsv"; then
  echo "note: the 'injected' row proves transaction-state handling, NOT how JBR behaves when it really"
  echo "      refuses a redefinition; 'real-jvm-reject' is the JVM-produced failure and is reported separately."
fi
if [ "$fail" -ne 0 ]; then
  echo "TXCRIT RESULT: NOT as declared - see $OUT/logs/ and the per-scenario OBS lines"
  echo "               (INCONCLUSIVE = the probe could not judge - never green)."
  exit 1
fi
echo "TXCRIT RESULT: every scenario matches its declared state and no hard criterion broke."
echo "               RECOVERABLE = the runtime kept working; POISONED = the runtime must be restarted."
exit 0
