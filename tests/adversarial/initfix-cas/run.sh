#!/usr/bin/env bash
# IF-X10: does the production conditional write (InitFix's KIND_CONDITIONAL CAS) survive a race on the
# same field, and does a business write that happened first survive the patch?
#
#   bash tests/adversarial/initfix-cas/run.sh            # all legs + controls
#   bash tests/adversarial/initfix-cas/run.sh --strict    # CI gate: INCONCLUSIVE is not green either
#   bash tests/adversarial/initfix-cas/run.sh --only cas-race
#   IC_ROUNDS=50 bash tests/adversarial/initfix-cas/run.sh   # faster iteration
#
# Each row is (scenario, control, expected exit). Rows that are negative controls expect a RED exit: if a
# control unexpectedly passes, the oracle it guards is vacuous and the run fails.
#
# Verdicts: PASS / FAIL (a real assertion broke) / CONTROL-BAD (a control was not red) / CRASH (harness,
# hs_err or timeout) / INCONCLUSIVE (a precondition such as "an enhanced JBR is present" was not met).
# Only field values of published instances decide PASS/FAIL; the engine's [written, skipped] counters and
# arrival counts are printed as precondition evidence.
set -uo pipefail
cd "$(dirname "$0")"

ROOT="$(cd ../../.. && pwd)"
JBR_HOME="${JBR_HOME:-/opt/idea/jbr}"
B=b
OUT=results
TIMEOUT="${IC_TIMEOUT:-600}"
STRICT=0
ONLY=""

while [ $# -gt 0 ]; do
  case "$1" in
    --strict) STRICT=1; shift;;
    --only) ONLY="${2:?--only needs a scenario}"; shift 2;;
    *) echo "unknown argument: $1" >&2; exit 2;;
  esac
done

EXE=""
SEP=":"
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) EXE=".exe"; SEP=";";;
esac

JAVA="$JBR_HOME/bin/java$EXE"
if [ ! -x "$JAVA" ]; then
  echo "INITFIX-CAS-SKIP: no runtime at $JAVA (set JBR_HOME)"
  echo "VERDICT state=SKIPPED reason=no-jbr"
  [ "$STRICT" = "1" ] && exit 1
  exit 0
fi

REBUILD="${REBUILD:-0}"
if [ "$REBUILD" = "1" ] || [ ! -f "$B/agent.jar" ] || [ ! -f "$B/.built" ] \
   || [ -n "$(find src build.sh -newer "$B/.built" -type f 2>/dev/null | head -1)" ]; then
  echo "== building initfix-cas probe =="
  bash build.sh || exit 1
  touch "$B/.built"
fi

ASM="$(cat "$B/asm.cp" 2>/dev/null || true)"
CP="$B/prod$SEP${ASM}${ASM:+$SEP}$B/probe$SEP$B/v1$SEP$B/v2"
mkdir -p "$OUT" "$B/logs"
: > "$B/logs/hs_err_.log"

JVM=(
  -XX:+AllowEnhancedClassRedefinition
  -javaagent:"$B/agent.jar"
  --add-exports java.base/jdk.internal.misc=ALL-UNNAMED
  --add-opens java.base/jdk.internal.misc=ALL-UNNAMED
  --add-exports java.base/jdk.internal.ref=ALL-UNNAMED
  --add-exports java.base/jdk.internal.vm=ALL-UNNAMED
  --add-exports java.base/jdk.internal.loader=ALL-UNNAMED
  -XX:ErrorFile="$B/logs/hs_err_%p.log"
  -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8
  -Dic.rounds="${IC_ROUNDS:-200}"
  -Dic.instances="${IC_INSTANCES:-20}"
  -Dic.bizWindowMs="${IC_BIZ_WINDOW_MS:-80}"
)

PASS=0; FAIL=0; CONTROL_BAD=0; CRASH=0; INCONCLUSIVE=0
ROWS=()

hs_err_count() {
  compgen -G "$B/logs/hs_err_*.log" >/dev/null && ls "$B"/logs/hs_err_*.log 2>/dev/null | wc -l | tr -d ' ' || echo 0
}

# run_row <scenario> <control> <expect: green|red> <note>
run_row() {
  local scenario="$1" control="$2" expect="$3" note="$4"
  local log="$OUT/$scenario-$control.log"
  local hs_before hs_after rc verdict detail
  hs_before="$(hs_err_count)"
  timeout "$TIMEOUT" "$JAVA" "${JVM[@]}" -cp "$CP" probe.InitFixCasProbe \
    "$scenario" "$control" "$B" > "$log" 2>&1
  rc=$?
  hs_after="$(hs_err_count)"

  case "$rc" in
    0) verdict="GREEN"; detail="exit 0";;
    1) verdict="RED"; detail="exit 1 (assertion failed: $(grep -m1 '^CHECK FAILED: ' "$log" | sed 's/^CHECK FAILED: //'))";;
    2) verdict="CRASH"; detail="exit 2 (usage/harness error)";;
    3) verdict="INCONCLUSIVE"; detail="exit 3 (precondition not met: $(grep -m1 '^FAILURE ' "$log" | sed 's/^FAILURE //'))";;
    124) verdict="CRASH"; detail="timeout after ${TIMEOUT}s";;
    126|127) verdict="CRASH"; detail="harness error (exit $rc)";;
    *) verdict="CRASH"; detail="exit $rc";;
  esac
  if [ "$hs_after" -gt "$hs_before" ]; then
    verdict="CRASH"; detail="hs_err written during the run"
  fi
  if [ "$verdict" = "RED" ] && [ -z "$(grep -m1 '^CHECK FAILED: ' "$log")" ]; then
    # A red without an assertion message is not attributable to a broken oracle.
    detail="exit 1 without a CHECK FAILED line ($(grep -m1 '^FAILURE ' "$log" || echo 'no FAILURE line'))"
  fi

  local rowverdict
  if [ "$expect" = "green" ]; then
    case "$verdict" in
      GREEN) rowverdict="PASS"; PASS=$((PASS + 1));;
      RED) rowverdict="FAIL"; FAIL=$((FAIL + 1));;
      CRASH) rowverdict="CRASH"; CRASH=$((CRASH + 1));;
      *) rowverdict="INCONCLUSIVE"; INCONCLUSIVE=$((INCONCLUSIVE + 1));;
    esac
  else
    case "$verdict" in
      RED) rowverdict="CONTROL-RED(ok)"; PASS=$((PASS + 1));;
      GREEN) rowverdict="CONTROL-BAD"; CONTROL_BAD=$((CONTROL_BAD + 1));;
      CRASH) rowverdict="CRASH"; CRASH=$((CRASH + 1));;
      *) rowverdict="INCONCLUSIVE"; INCONCLUSIVE=$((INCONCLUSIVE + 1));;
    esac
  fi
  ROWS+=("$(printf '%-20s %-14s %-17s %s' "$scenario" "$control" "$rowverdict" "$detail")")
  echo "ROW $scenario/$control -> $rowverdict ($detail) [$note]"
}

# <scenario> <control> <expect> <note>
rows() {
  if [ -n "$ONLY" ] && [ "$1" != "$ONLY" ]; then return; fi
  run_row "$@"
}

echo "########## IF-X10 conditional-CAS race (JBR=$("$JAVA" -version 2>&1 | head -1)) ##########"
echo "rounds=${IC_ROUNDS:-200} instances=${IC_INSTANCES:-20} bizWindowMs=${IC_BIZ_WINDOW_MS:-80} strict=$STRICT"
echo "production path: remold.ref.HotswapBridge KIND_CONDITIONAL / KIND_CONDITIONAL_BATCH call sites"

rows cas-race            main        green "two competitors, same old value, different new values"
rows cas-race            plain-write red   "control: without the CAS both writes land, exclusion must break"
rows cas-race            loser-overwrite red "control: the loser ignores its CAS result -> it must overwrite the winner"
rows cas-business-first  main        green "business wrote first; the patch must not overwrite it"
rows cas-business-first  force-write red   "control: an unconditional write must overwrite (oracle guard)"
rows two-phase-race      main        green "real two-phase hot swap, business writes during the window"
rows two-phase-race      no-business green "control: no business writes -> every instance gets the initializer"
rows two-phase-race      no-patch    red   "de-trigger control: without the patch step no initializer lands"

echo
echo "########## verdict table ##########"
printf '%-20s %-14s %-17s %s\n' SCENARIO CONTROL VERDICT DETAIL
for row in "${ROWS[@]}"; do echo "$row"; done

echo
echo "########## readings ##########"
for key in \
  cas-race-main:race.i\(int\).aWins cas-race-main:race.i\(int\).bWins \
  cas-race-main:race.l\(long\).aWins cas-race-main:race.l\(long\).bWins \
  cas-race-main:race.f\(float\).aWins cas-race-main:race.f\(float\).bWins \
  cas-race-main:race.d\(double\).aWins cas-race-main:race.d\(double\).bWins \
  cas-race-main:race.o\(Object\).aWins cas-race-main:race.o\(Object\).bWins \
  cas-race-main:race.si\(static\ int\).aWins cas-race-main:race.si\(static\ int\).bWins \
  cas-business-first-main:business.i.preserved cas-business-first-main:business.i.engine_skipped \
  cas-business-first-main:business.f.negative_zero_kept \
  two-phase-race-main:instances.patched_clean two-phase-race-main:instances.carried_business \
  two-phase-race-main:instances.third_value two-phase-race-main:business.writes; do
  file="${key%%:*}"; obs="${key#*:}"
  line="$(grep -m1 -E "^OBS $(echo "$obs" | sed 's/[][\.*^$()]/\\&/g') = " "$OUT/$file.log" 2>/dev/null || true)"
  [ -n "$line" ] && echo "  [$file] $line"
done

echo
echo "summary pass=$PASS fail=$FAIL control_bad=$CONTROL_BAD crash=$CRASH inconclusive=$INCONCLUSIVE strict=$STRICT"
if [ "$FAIL" -ne 0 ] || [ "$CONTROL_BAD" -ne 0 ] || [ "$CRASH" -ne 0 ]; then
  echo "INITFIX-CAS PROBE FAILED (see $OUT/)"
  exit 1
fi
if [ "$INCONCLUSIVE" -ne 0 ] && [ "$STRICT" = "1" ]; then
  echo "INITFIX-CAS PROBE INCONCLUSIVE (--strict: a precondition was not met; see the rows above)"
  exit 1
fi
echo "INITFIX-CAS PROBE OK ($PASS row(s) green)"
exit 0
