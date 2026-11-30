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
# txcrit needs the TEST-ONLY seam jar; the release jar cannot be armed (and must not be).
AGENT="${TXCRIT_AGENT_JAR:-$ROOT/core/build/libs/remold-agent-testseam.jar}"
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
  echo "== testseam agent JAR missing, building :core:testSeamJar =="
  ( cd "$ROOT" && ./gradlew :core:testSeamJar :core:verifyReleaseAgentHasNoTestSeam --console=plain -q ) || {
    echo "TXCRIT-SKIP: cannot build $AGENT" >&2; [ "$STRICT" -eq 1 ] && exit 1; exit 2; }
fi

rm -rf "$OUT"; mkdir -p "$OUT/logs" "$OUT/classes"
CP="$AGENT"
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
  at_failure=$(sed -n 's/^TXCRIT-VERDICT .*stateAtFailure=\([A-Za-z_]*\).*/\1/p' "$log" | tail -1)
  [ -n "$at_failure" ] || at_failure="none"
  [ -f "$hs" ] && hsflag="yes"
  if [ "$hsflag" = "yes" ]; then state="VM_FATAL"; fi
  [ -n "$state" ] || state="NO-VERDICT"
  printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$mode" "$at_failure" "$state" "$rc" "$secs" "$hsflag" >> "$OUT/summary.tsv"
  echo "  $mode: state=$state stateAtFailure=$at_failure rc=$rc ${secs}s hs_err=$hsflag"
}

# Header row: the column order here is the column order on screen (stateAtFailure before finalState), so a human
# reading the TSV cannot mistake the two axes for a swapped pair.
printf 'mode\tstateAtFailure\tfinalState\texit\tsecs\ths_err\n' > "$OUT/summary.tsv"
echo "== TX-CRIT: stage C redefine failure -> can the runtime still be trusted? (runtime: $("$JBR/bin/java" -version 2>&1 | head -1)) =="

# One list, two consumers: the probe prints the same set via -Dtxcrit.listModes=true and the check below fails
# when the two disagree, so a name typo can never again turn a scenario into a different experiment.
SCRIPT_MODES="control injected injected-persistent group group-inject group-stuck injected-stuck real-jvm-reject"

probe_modes() {
  "$JBR/bin/java" -Dtxcrit.listModes=true -cp "$OUT/probe-classes:$CP" txcrit.TxCritProbe \
    | sed -n 's/^TXCRIT-MODE //p'
}

self_check_modes() {
  local from_probe from_script
  from_probe=$(probe_modes | sort | tr '\n' ' ')
  from_script=$(printf '%s\n' $SCRIPT_MODES | sort | tr '\n' ' ')
  echo "probe modes : $from_probe"
  echo "script modes: $from_script"
  if [ "$from_probe" != "$from_script" ]; then
    echo "TXCRIT-FAIL: the probe's mode list and the script's mode list disagree"; return 1
  fi
  return 0
}

# An unknown mode must be INCONCLUSIVE with a non-zero exit, never silently downgraded to a working scenario.
self_check_unknown_mode() {
  local log="$OUT/logs/selfcheck-unknown-mode.log"
  "$JBR/bin/java" -XX:+IgnoreUnrecognizedVMOptions -XX:+AllowEnhancedClassRedefinition \
    -javaagent:"$AGENT=$OUT/classes/control" \
    -Dtxcrit.mode=definitely-not-a-mode -Dtxcrit.work="$OUT/classes/control" \
    -Dtxcrit.criteriaDir="$OUT/criteria" \
    --add-exports java.base/jdk.internal.misc=ALL-UNNAMED \
    -cp "$OUT/probe-classes:$OUT/classes/control:$CP" txcrit.TxCritProbe > "$log" 2>&1
  local rc=$?
  local state; state=$(sed -n 's/^TXCRIT-VERDICT .*state=\([A-Z_]*\).*/\1/p' "$log" | tail -1)
  echo "  unknown mode: state=${state:-<none>} rc=$rc (expect INCONCLUSIVE / 2)"
  printf 'selfcheck-unknown-mode\tnone\t%s\t%s\t%s\tno\n' "${state:-NO-VERDICT}" "$rc" "0" \
    >> "$OUT/summary.tsv"
  [ "$state" = "INCONCLUSIVE" ] && [ "$rc" = "2" ]
}

mkdir -p "$OUT/classes/control"
if ! self_check_modes; then
  echo "TXCRIT RESULT: mode lists disagree - refusing to run a scenario set that cannot be trusted"
  exit 1
fi
if ! self_check_unknown_mode; then
  echo "TXCRIT RESULT: an unknown mode was not INCONCLUSIVE - the dispatch falls back to a real scenario"
  exit 1
fi

for mode in $SCRIPT_MODES; do
  if [ -n "$ONLY" ] && [ "$ONLY" != "$mode" ]; then continue; fi
  case "$mode" in
    control)              echo "---- control (no injection; the real two-phase path must work)";;
    injected)             echo "---- injected (stage C fails for exactly one round; transaction handling only)";;
    injected-persistent)  echo "---- injected-persistent (stage C keeps failing; stage-A-consistent state, then one legal swap)";;
    group)                echo "---- group (control: a host + renumbered anonymous group really applies)";;
    group-inject)         echo "---- group-inject (stage C fails for the group; historical vs final state)";;
    group-stuck)          echo "---- group-stuck (group + failure never clears while armed)";;
    injected-stuck)       echo "---- injected-stuck (negative control: the failure never clears)";;
    real-jvm-reject)      echo "---- real-jvm-reject (the JVM itself refuses stage C: method removal)";;
  esac
  run_mode "$mode"
done

# ---------------------------------------------------------------- summary
echo
echo "############ TX-CRIT SUMMARY ############"
echo "hs_err search: $OUT/logs/<scenario>.hs_err (child runs with -XX:ErrorFile); 'no' = no fatal"
echo "               error report existed after the child exited, so nothing points at a dead JVM."
printf '%-22s %-13s %-13s %-6s %-6s %s\n' "scenario" "stateAtFailure" "finalState" "exit" "secs" "hs_err"
# Two axes per scenario: the state observed right after the failure (historical) and the state after the
# recovery attempt (final). POISONED is a finding about the failure moment, not a claim that the runtime is
# still broken after a legal changeset landed.
expected_axes() {
  case "$1" in
    control)             echo "RECOVERABLE RECOVERABLE";;
    injected)            echo "RECOVERABLE RECOVERABLE";;
    injected-persistent) echo "RECOVERABLE RECOVERABLE";;
    group)               echo "RECOVERABLE RECOVERABLE";;
    group-inject)        echo "POISONED RECOVERABLE";;
    group-stuck)         echo "POISONED RECOVERABLE";;
    injected-stuck)      echo "POISONED POISONED";;
    real-jvm-reject)     echo "RECOVERABLE RECOVERABLE";;
    selfcheck-unknown-mode) echo "none INCONCLUSIVE";;
    *) echo "? ?";;
  esac
}

fail=0
while IFS=$'\t' read -r mode at_failure state rc secs hs; do
  [ "$mode" = "mode" ] && continue   # header row
  read -r want_at want_final <<< "$(expected_axes "$mode")"
  printf '%-22s %-13s %-13s %-6s %-6s %s\n' "$mode" "$at_failure" "$state" "$rc" "$secs" "$hs"
  if [ "$mode" = "selfcheck-unknown-mode" ]; then
    [ "$state" = "INCONCLUSIVE" ] || { echo "  !! unknown mode did not report INCONCLUSIVE"; fail=1; }
    continue
  fi
  if [ "$at_failure" != "$want_at" ]; then
    echo "  !! $mode: stateAtFailure $at_failure != declared $want_at"
    fail=1
  fi
  if [ "$state" != "$want_final" ]; then
    echo "  !! $mode: finalState $state != declared $want_final"
    fail=1
  fi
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
