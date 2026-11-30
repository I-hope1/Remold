#!/usr/bin/env bash
# Run the T03 concurrency / GC / serialization adversarial probe: one JVM per (scenario, control mode).
#
#   JBR_HOME=/opt/idea/jbr bash run.sh              # acceptance command (builds first if needed)
#   SEED=12345 bash run.sh                          # reproduce a seed
#   bash run.sh --seed 12345                        # same, as an argument
#   REBUILD=1 bash run.sh                           # force a rebuild of the engine + probe
#   ONLY=rw-hotswap bash run.sh                     # single scenario (fast iteration)
#
# Verdicts per scenario (see README.md):
#   PASS      main run exited 0                       -> the round behaved as the documented contract
#   REJECT    main run exited 3 (expected refusal)    -> the round was refused and nothing changed
#   FAIL      any other main exit                     -> assertion failed / contract changed
#   CRASH     harness error, timeout or hs_err        -> not evidence
# Every scenario also runs two negative controls:
#   no-trigger  the redefine is removed; the terminal assertion must go red (non-zero exit required)
#   irrelevant  a same-shaped but semantically unrelated round; the main predicate must stay false
set -uo pipefail
cd "$(dirname "$0")"

JBR_HOME="${JBR_HOME:-/opt/idea/jbr}"
B=b
SEED="${SEED:-20261129}"
if [ "${1:-}" = "--seed" ] && [ -n "${2:-}" ]; then
  SEED="$2"
  shift 2
fi
LOG="$B/logs/all.log"
RUN_TIMEOUT_EXPLICIT=0
[ -n "${RUN_TIMEOUT:-}" ] && RUN_TIMEOUT_EXPLICIT=1
RUN_TIMEOUT="${RUN_TIMEOUT:-180}"
# Wall-clock budget of the gc-storm raw phase (see README §判定表). The phase is bounded by this budget, but
# the budget is only checked *between* rounds and one round is a single non-interruptible redefineClasses call,
# so the watchdog for that scenario is derived from the budget plus a headroom instead of reusing RUN_TIMEOUT:
#   gc-storm watchdog = GC_STORM_BUDGET_MS/1000 + GC_STORM_HEADROOM_S   (default 60s + 240s = 300s)
# A slow runner then still finishes with a real verdict (rounds/budget/elapsed) instead of a false CRASH, while
# a hang is still a hang. An explicitly set RUN_TIMEOUT keeps overriding everything (operator escape hatch).
GC_STORM_BUDGET_MS="${GC_STORM_BUDGET_MS:-60000}"
GC_STORM_HEADROOM_S="${GC_STORM_HEADROOM_S:-240}"

derived_timeout() { # <scenario> -> watchdog seconds for that scenario
  if [ "$1" = "gc-storm" ] && [ "$RUN_TIMEOUT_EXPLICIT" -eq 0 ]; then
    echo $(( GC_STORM_BUDGET_MS / 1000 + GC_STORM_HEADROOM_S ))
  else
    echo "$RUN_TIMEOUT"
  fi
}

timeout_note() { # <scenario> -> readable description used in the verdict line
  if [ "$1" = "gc-storm" ] && [ "$RUN_TIMEOUT_EXPLICIT" -eq 0 ]; then
    printf 'timeout after %ss; derived watchdog: budget %ss + %ss headroom' \
      "$(derived_timeout "$1")" "$(( GC_STORM_BUDGET_MS / 1000 ))" "$GC_STORM_HEADROOM_S"
  elif [ "$1" = "gc-storm" ]; then
    printf 'timeout after %ss; explicit RUN_TIMEOUT overrides the derived gc-storm watchdog' "$RUN_TIMEOUT"
  else
    printf 'timeout after %ss' "$RUN_TIMEOUT"
  fi
}

EXE=""
SEP=":"
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) EXE=".exe"; SEP=";";;
esac

JAVA="$JBR_HOME/bin/java$EXE"
[ -x "$JAVA" ] || { echo "missing $JAVA (set JBR_HOME)" >&2; exit 1; }

# ---- build when missing / stale / forced ----
need_build=0
[ -f "$B/probe/probe/ConcurrencyProbe.class" ] || need_build=1
[ -f "$B/.built" ] || need_build=1
if [ "$need_build" -eq 0 ] && [ -z "$(find src build.sh -newer "$B/.built" -type f 2>/dev/null | head -1)" ]; then
  need_build=0
else
  need_build=1
fi
[ "${REBUILD:-0}" = "1" ] && need_build=1
if [ "$need_build" -eq 1 ]; then
  echo "== building concurrency probe =="
  JBR_HOME="$JBR_HOME" bash build.sh || exit 1
  touch "$B/.built"
fi

[ -d "$B/prod" ] || { echo "missing $B/prod (run: JBR_HOME=$JBR_HOME bash build.sh)" >&2; exit 1; }

ASM=""
[ -f "$B/asm.cp" ] && ASM="$(cat "$B/asm.cp")"
[ -n "$ASM" ] || { echo "missing ASM jars (run build.sh first)" >&2; exit 1; }

CP="$B/prod$SEP$ASM$SEP$B/probe$SEP$B/v1"
mkdir -p "$B/logs"
: > "$LOG"

JVM=(
  -XX:+AllowEnhancedClassRedefinition
  -javaagent:"$B/agent.jar"
  --add-exports java.base/jdk.internal.misc=ALL-UNNAMED
  --add-opens java.base/jdk.internal.misc=ALL-UNNAMED
  --add-exports java.base/jdk.internal.ref=ALL-UNNAMED
  --add-exports java.base/jdk.internal.vm=ALL-UNNAMED
  --add-exports java.base/jdk.internal.loader=ALL-UNNAMED
  --add-exports java.base/sun.nio.ch=ALL-UNNAMED
  -XX:ErrorFile="$B/logs/hs_err_%p.log"
  -Dcg.seed="$SEED"
  -Dcg.gcStormBudgetMs="$GC_STORM_BUDGET_MS"
  -Dfile.encoding=UTF-8
)

CUR_TIMEOUT_NOTE=""
PASS=0
UPSTREAM=0
REJECT=0
FAIL=0
CRASH=0
HAZARD=0
CONTROL_BAD=0
ROWS=()

# obs <scenario> <control> <key> -> the OBS value, or "-" when the run died before printing it (e.g. a timeout)
obs() {
  local v
  v="$(grep -m1 "^OBS $1.$2.$3 = " "$B/logs/$1-$2.log" 2>/dev/null | sed 's/.*= //')"
  [ -n "$v" ] || v="-"
  printf '%s' "$v"
}

hs_err_count() {
  compgen -G "$B/logs/hs_err_*.log" >/dev/null && ls "$B"/logs/hs_err_*.log 2>/dev/null | wc -l | tr -d ' ' || echo 0
}

# run_one <scenario> <control> -> writes $B/logs/<scenario>-<control>.log, returns the harness exit code
run_one() {
  local scenario="$1" control="$2"
  local log="$B/logs/$scenario-$control.log"
  local limit
  limit="$(derived_timeout "$scenario")"
  CUR_TIMEOUT_NOTE="$(timeout_note "$scenario")"
  timeout "$limit" "$JAVA" "${JVM[@]}" -cp "$CP" probe.ConcurrencyProbe "$scenario" "$control" "$B" > "$log" 2>&1
  local rc=$?
  {
    echo "########## $scenario / $control (exit $rc) ##########"
    grep -E '^OBS ' "$log" || true
    echo ""
  } >> "$LOG"
  return $rc
}

verdict_of() { # <expected: pass|reject> <rc> -> VERDICT / DETAIL
  local expected="$1" rc="$2"
  case "$rc" in
    0)
      if [ "$expected" = "pass" ]; then VERDICT="PASS"; DETAIL="exit 0";
      else VERDICT="FAIL"; DETAIL="exit 0, but a rejection was expected"; fi ;;
    3)
      if [ "$expected" = "reject" ]; then VERDICT="REJECT"; DETAIL="exit 3 (refusal confirmed)";
      else VERDICT="FAIL"; DETAIL="unexpected rejection"; fi ;;
    1)  VERDICT="FAIL"; DETAIL="assertion failed (exit 1)";;
    2)  VERDICT="CRASH"; DETAIL="harness usage error (exit 2)";;
    124) VERDICT="CRASH"; DETAIL="$CUR_TIMEOUT_NOTE (possible deadlock)";;
    126|127) VERDICT="CRASH"; DETAIL="harness error (exit $rc)";;
    *)  VERDICT="CRASH"; DETAIL="exit $rc";;
  esac
}

# check_controls <scenario> <has-irrelevant: yes|no> -> echoes control notes
check_controls() {
  local scenario="$1" with_irrelevant="$2" notes=""
  local hs_before hs_after rc
  hs_before="$(hs_err_count)"
  run_one "$scenario" no-trigger
  rc=$?
  hs_after="$(hs_err_count)"
  if [ "$rc" -eq 0 ]; then
    notes="$notes no-trigger=GREEN-BAD"
    CONTROL_BAD=$((CONTROL_BAD + 1))
  elif [ "$rc" -eq 124 ] || [ "$hs_after" -gt "$hs_before" ]; then
    notes="$notes no-trigger=CRASH"
    CONTROL_BAD=$((CONTROL_BAD + 1))
  else
    notes="$notes no-trigger=red(ok)"
  fi
  if [ "$with_irrelevant" = "yes" ]; then
    hs_before="$(hs_err_count)"
    run_one "$scenario" irrelevant
    rc=$?
    hs_after="$(hs_err_count)"
    if [ "$rc" -ne 0 ]; then
      notes="$notes irrelevant=BAD(exit $rc)"
      CONTROL_BAD=$((CONTROL_BAD + 1))
    elif [ "$hs_after" -gt "$hs_before" ]; then
      notes="$notes irrelevant=CRASH"
      CONTROL_BAD=$((CONTROL_BAD + 1))
    else
      notes="$notes irrelevant=held(ok)"
    fi
  fi
  echo "$notes"
}

# scenario <id> <expected> <has-irrelevant> <roles: e.g. "rw-hotswap reflection ...">
scenario() {
  local id="$1" expected="$2" irrelevant_ctl="$3" roles="${4:-}"
  local hs_before hs_after rc notes
  hs_before="$(hs_err_count)"
  run_one "$id" main
  rc=$?
  hs_after="$(hs_err_count)"
  if [ "$expected" = "hazard" ]; then
    case "$rc" in
      0) VERDICT="PASS"; DETAIL="exit 0 (no stale-descriptor corruption on this run)";;
      5) VERDICT="HAZARD"; DETAIL="exit 5 (stale ObjectInputStream -> non-deterministic added field)";;
      1) VERDICT="FAIL"; DETAIL="assertion failed (exit 1)";;
      124) VERDICT="CRASH"; DETAIL="$CUR_TIMEOUT_NOTE";;
      126|127) VERDICT="CRASH"; DETAIL="harness error (exit $rc)";;
      *) VERDICT="CRASH"; DETAIL="exit $rc";;
    esac
  elif [ "$expected" = "upstream" ]; then
    case "$rc" in
      0) VERDICT="PASS"; DETAIL="exit 0 (storm tolerated)";;
      4) VERDICT="UPSTREAM"; DETAIL="exit 4 (raw control reproduced the same JBR InternalError)";;
      1) VERDICT="FAIL"; DETAIL="probe FAILURE (exit 1; reason in the FAILURE line of b/logs/$id-main.log)";;
      124) VERDICT="CRASH"; DETAIL="$CUR_TIMEOUT_NOTE";;
      126|127) VERDICT="CRASH"; DETAIL="harness error (exit $rc)";;
      *) VERDICT="CRASH"; DETAIL="exit $rc";;
    esac
  else
    verdict_of "$expected" "$rc"
  fi
  if [ "$hs_after" -gt "$hs_before" ]; then
    VERDICT="CRASH"; DETAIL="hs_err written during the run"
  fi
  case "$VERDICT" in
    PASS)    PASS=$((PASS + 1));;
    UPSTREAM) UPSTREAM=$((UPSTREAM + 1));;
    HAZARD)   HAZARD=$((HAZARD + 1));;
    REJECT)  REJECT=$((REJECT + 1));;
    FAIL)    FAIL=$((FAIL + 1));;
    CRASH)   CRASH=$((CRASH + 1));;
  esac
  notes="$(check_controls "$id" "$irrelevant_ctl")"
  if [ "$roles" = "pause" ]; then
    notes="$notes calib=$(grep -m1 'calibration.maxGapMs' "$B/logs/$id-main.log" | sed 's/.*= //')ms maxgap=$(grep -m1 'maxProgressGapMs' "$B/logs/$id-main.log" | sed 's/.*= //')ms"
  fi
  if [ "$roles" = "upstream-note" ]; then
    notes="$notes rounds=$(obs "$id" main raw.rounds)/$(obs "$id" main raw.budgetMs)ms elapsed=$(obs "$id" main raw.elapsedMs)ms rawErrors=$(obs "$id" main raw.errors) attribution=$(obs "$id" main attribution | cut -c1-40)"
  fi
  if [ "$roles" = "trigger" ]; then
    notes="$notes peak=$(grep -m1 'peakConcurrentHotswaps' "$B/logs/$id-main.log" | sed 's/.*= //') reloads=$(grep -m1 'reloads ' "$B/logs/$id-main.log" | sed 's/.*= //')"
  fi
  ROWS+=("$(printf '%-22s %-7s %-46s%s' "$id" "$VERDICT" "$DETAIL" "$notes")")
  echo "SCENARIO $id verdict=$VERDICT ($DETAIL)$notes"
}

echo "########## T03 concurrency / GC / serialization probe (JBR_HOME=$JBR_HOME, seed=$SEED) ##########"
if [ "$RUN_TIMEOUT_EXPLICIT" -eq 1 ]; then
  echo "TIMEOUT POLICY: RUN_TIMEOUT=${RUN_TIMEOUT}s for every scenario (explicit override; gc-storm watchdog is derived as $(( GC_STORM_BUDGET_MS / 1000 + GC_STORM_HEADROOM_S ))s when unset)"
else
  echo "TIMEOUT POLICY: default ${RUN_TIMEOUT}s; gc-storm $(derived_timeout gc-storm)s (derived: budget $(( GC_STORM_BUDGET_MS / 1000 ))s + ${GC_STORM_HEADROOM_S}s headroom for the non-interruptible single round)"
fi

run_all() {
  scenario rw-hotswap         pass   yes
  scenario reflection         pass   yes
  scenario enummaps           pass   yes
  scenario enum-append-reject reject yes
  scenario gc-pressure        pass   yes
  scenario gc-storm           upstream yes upstream-note
  scenario concurrent-trigger pass   yes trigger
  scenario serialization      pass   yes
  scenario serialization-old-ois hazard yes
  scenario pause-protocol     pass   yes pause
}

if [ -n "${ONLY:-}" ]; then
  case "$ONLY" in
    rw-hotswap)            scenario rw-hotswap            pass     yes ;;
    reflection)            scenario reflection            pass     yes ;;
    enummaps)              scenario enummaps              pass     yes ;;
    enum-append-reject)    scenario enum-append-reject    reject   yes ;;
    gc-pressure)           scenario gc-pressure           pass     yes ;;
    gc-storm)              scenario gc-storm              upstream yes upstream-note ;;
    concurrent-trigger)    scenario concurrent-trigger    pass     yes trigger ;;
    serialization)         scenario serialization         pass     yes ;;
    serialization-old-ois) scenario serialization-old-ois hazard   yes ;;
    pause-protocol)        scenario pause-protocol        pass     yes pause ;;
    *) echo "unknown ONLY=$ONLY" >&2; exit 2 ;;
  esac
else
  run_all
fi

# ---- C3 determinism: the same seed must produce the same judgement for the concurrency scenario.
sig_of() { grep -hE "^OBS rw-hotswap\\.main\\.(result|checks) " "$B/logs/rw-hotswap-main.log" 2>/dev/null | tr '\n' '|'; }
if { [ -z "${ONLY:-}" ] || [ "$ONLY" = "rw-hotswap" ]; } && [ "$FAIL" -eq 0 ] && [ "$CRASH" -eq 0 ]; then
  sig_a="$(sig_of)"
  cp "$B/logs/rw-hotswap-main.log" "$B/logs/rw-hotswap-main.first.log" 2>/dev/null || true
  run_one rw-hotswap main >/dev/null 2>&1
  sig_b="$(sig_of)"
  if [ -n "$sig_a" ] && [ "$sig_a" = "$sig_b" ]; then
    echo "DETERMINISM rw-hotswap seed=$SEED: identical judgement across two runs ($sig_a)"
  else
    echo "DETERMINISM rw-hotswap seed=$SEED: MISMATCH (a='$sig_a' b='$sig_b')"
    FAIL=$((FAIL + 1))
  fi
fi

# ---- readings table: the compressed evidence the report quotes.
echo "########## readings ##########"
for key in \
  rw-hotswap.main.reads rw-hotswap.main.writes rw-hotswap.main.torn \
  rw-hotswap.main.added.zero rw-hotswap.main.added.seven rw-hotswap.main.after \
  rw-hotswap.main.prefixes rw-hotswap.main.twoPhase rw-hotswap.main.roundMs \
  reflection.main.invokes reflection.main.invokePrefixes reflection.main.oldHandleAfter \
  reflection.main.declaredFieldsAfter \
  enummaps.main.iterations enummaps.main.entries enummaps.main.labelAfter \
  enum-append-reject.main.decision enum-append-reject.main.reason \
  gc-pressure.main.gcBefore gc-pressure.main.gcAfter gc-pressure.main.gcInWindow gc-pressure.main.after \
  concurrent-trigger.main.peakConcurrentHotswaps concurrent-trigger.main.reloads \
  concurrent-trigger.main.applied concurrent-trigger.main.genAfter \
  serialization.main.record.describe serialization.main.record.b serialization.main.safe.describe \
  serialization.main.safe.b serialization.main.oisBefore.outcome \
  serialization-old-ois.main.second.a serialization-old-ois.main.second.b \
  serialization-old-ois.main.hazard.reproduced \
  pause-protocol.main.instances pause-protocol.main.twoPhase pause-protocol.main.patchedInstances \
  pause-protocol.main.progressDuringRound pause-protocol.main.progressDuringWindow \
  pause-protocol.main.maxProgressGapMs pause-protocol.main.calibration.maxGapMs; do
  line="$(grep -hE "^OBS ${key//./\\.} " "$B"/logs/*.log 2>/dev/null | head -1 || true)"
  [ -n "$line" ] && echo "  $line"
done

echo "########## verdict table ##########"
printf '%-22s %-7s %-46s%s\n' SCENARIO VERDICT DETAIL CONTROLS
for row in "${ROWS[@]}"; do echo "$row"; done

echo "########## summary ##########"
echo "pass=$PASS reject=$REJECT hazard=$HAZARD upstream=$UPSTREAM fail=$FAIL crash=$CRASH control_bad=$CONTROL_BAD seed=$SEED gc_storm_watchdog=$(derived_timeout gc-storm)s budget=$(( GC_STORM_BUDGET_MS / 1000 ))s"

if [ "$FAIL" -ne 0 ] || [ "$CRASH" -ne 0 ] || [ "$CONTROL_BAD" -ne 0 ]; then
  echo "CONCURRENCY PROBE FAILED (see $LOG)"
  exit 1
fi
echo "CONCURRENCY PROBE OK ($((PASS + REJECT + HAZARD)) scenarios: $PASS pass, $REJECT reject, $HAZARD hazard)"
exit 0
