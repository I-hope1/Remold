#!/usr/bin/env bash
# Run the T02 object-graph / existing-instance oracle: one JVM per (scenario, control mode).
#
#   bash build.sh                                   # first (compiles the engine from source)
#   JBR_HOME=/opt/idea/jbr bash run.sh              # acceptance command
#   SEED=12345 bash run.sh                          # reproduce a random graph shape
#
# Verdicts per scenario (see README.md):
#   PASS      main run exited 0                        -> the round behaved as the documented semantics
#   REJECT    main run exited 3 (expected rejection)   -> the round was refused and nothing changed
#   BY-DESIGN main run exited 4                        -> the documented by-design contract still holds
#                                                        (assignable survivors keep their value)
#   FAIL      any other exit                           -> assertion failed / contract changed
#   CRASH     harness error / hs_err produced
# Every scenario also runs two negative controls:
#   no-trigger  the trigger is removed; the assertions must go red (non-zero exit is required)
#   irrelevant  a same-shaped but semantically unrelated round; the main predicate must stay false
# Raw/counterfactual runs (upstream baselines) are executed where a scenario declares one.
set -uo pipefail
cd "$(dirname "$0")"

JBR_HOME="${JBR_HOME:-/opt/idea/jbr}"
B=b
SEED="${SEED:-20261129}"
LOG="$B/logs/all.log"

EXE=""
SEP=":"
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) EXE=".exe"; SEP=";";;
esac

JAVA="$JBR_HOME/bin/java$EXE"
[ -x "$JAVA" ] || { echo "missing $JAVA (set JBR_HOME)" >&2; exit 1; }
[ -f "$B/agent.jar" ] || { echo "missing $B/agent.jar (run: JBR_HOME=$JBR_HOME bash build.sh)" >&2; exit 1; }
[ -d "$B/prod" ] || { echo "missing $B/prod (run: JBR_HOME=$JBR_HOME bash build.sh)" >&2; exit 1; }

ASM=""
[ -f "$B/asm.cp" ] && ASM="$(cat "$B/asm.cp")"
# b/prod is the compiled engine; ASM must still be on the runtime classpath.
for cand in "${ASM_JARS:-}" "$(dirname "$B")/_libs" "$HOME/.gradle/caches/modules-2/files-2.1/org.ow2.asm" \
            "$(cd ../../.. && pwd)/.gradle-user/caches/modules-2/files-2.1/org.ow2.asm"; do
  [ -n "$ASM" ] && break
  [ -d "$cand" ] || continue
  found="$(find "$cand" -name 'asm-*.jar' 2>/dev/null | sort | tr '\n' "$SEP")"
  if [ -n "$found" ]; then ASM="$found"; break; fi
done
[ -n "$ASM" ] || { echo "missing ASM jars on the runtime classpath (set ASM_JARS)" >&2; exit 1; }

CP="$B/prod$SEP$ASM$SEP$B/probe$SEP$B/v1"
mkdir -p "$B/logs"
: > "$LOG"

JVM=(
  -XX:+AllowEnhancedClassRedefinition
  -javaagent:"$B/agent.jar"
  --add-exports java.base/jdk.internal.misc=ALL-UNNAMED
  --add-opens java.base/jdk.internal.misc=ALL-UNNAMED
  --add-exports java.base/jdk.internal.ref=ALL-UNNAMED
  -XX:ErrorFile="$B/logs/hs_err_%p.log"
  -Dog.seed="$SEED"
)

PASS=0
REJECT=0
BYDESIGN=0
FAIL=0
CRASH=0
CONTROL_BAD=0
ROWS=()

# run_one <scenario> <control> -> writes $B/logs/<scenario>-<control>.log, echoes the exit code
run_one() {
  local scenario="$1" control="$2"
  local log="$B/logs/$scenario-$control.log"
  "$JAVA" "${JVM[@]}" -cp "$CP" probe.Probe "$scenario" "$control" "$B" > "$log" 2>&1
  local rc=$?
  {
    echo "########## $scenario / $control (exit $rc) ##########"
    grep -E '^OBS ' "$log" || true
    echo ""
  } >> "$LOG"
  return $rc
}

# verdict_of <scenario> <expected: pass|reject|defect> -> sets VERDICT / DETAIL
verdict_of() {
  local scenario="$1" expected="$2" rc="$3"
  if compgen -G "$B/logs/hs_err_*.log" >/dev/null; then
    VERDICT="CRASH"; DETAIL="hs_err present"; return
  fi
  case "$rc" in
    0)
      if [ "$expected" = "pass" ]; then VERDICT="PASS"; DETAIL="exit 0";
      else VERDICT="FAIL"; DETAIL="exit 0, but a rejection/by-design outcome was expected"; fi ;;
    3)
      if [ "$expected" = "reject" ]; then VERDICT="REJECT"; DETAIL="exit 3 (rejection confirmed)";
      else VERDICT="FAIL"; DETAIL="unexpected rejection"; fi ;;
    4)
      if [ "$expected" = "by-design" ]; then VERDICT="BY-DESIGN"; DETAIL="exit 4 (contract confirmed)";
      else VERDICT="FAIL"; DETAIL="unexpected by-design exit"; fi ;;
    1)  VERDICT="FAIL"; DETAIL="assertion failed (exit 1)";;
    126|127) VERDICT="CRASH"; DETAIL="harness error (exit $rc)";;
    *)  VERDICT="CRASH"; DETAIL="exit $rc";;
  esac
}

# check_controls <scenario> <has-irrelevant: yes|no>
check_controls() {
  local scenario="$1" with_irrelevant="$2" notes=""
  run_one "$scenario" no-trigger
  local rc=$?
  if [ "$rc" -eq 0 ]; then
    notes="$notes no-trigger=GREEN-BAD"
    CONTROL_BAD=$((CONTROL_BAD + 1))
  else
    notes="$notes no-trigger=red(ok)"
  fi
  if [ "$with_irrelevant" = "yes" ]; then
    run_one "$scenario" irrelevant
    rc=$?
    if [ "$rc" -ne 0 ]; then
      notes="$notes irrelevant=BAD(exit $rc)"
      CONTROL_BAD=$((CONTROL_BAD + 1))
    else
      notes="$notes irrelevant=held(ok)"
    fi
  fi
  echo "$notes"
}

# scenario <id> <expected> <has-irrelevant> [<has-raw>]
scenario() {
  local id="$1" expected="$2" irrelevant_ctl="$3" raw_ctl="${4:-no}"
  local notes
  run_one "$id" main
  local rc=$?
  verdict_of "$id" "$expected" "$rc"
  local verdict="$VERDICT" detail="$DETAIL"
  case "$verdict" in
    PASS)    PASS=$((PASS + 1));;
    REJECT)  REJECT=$((REJECT + 1));;
    BY-DESIGN) BYDESIGN=$((BYDESIGN + 1));;
    FAIL)    FAIL=$((FAIL + 1));;
    CRASH)   CRASH=$((CRASH + 1));;
  esac
  notes="$(check_controls "$id" "$irrelevant_ctl")"
  if [ "$raw_ctl" = "yes" ]; then
    run_one "$id" raw
    rc=$?
    if [ "$rc" -eq 0 ]; then
      notes="$notes raw(ok)"
    else
      notes="$notes raw=BAD(exit $rc)"
      FAIL=$((FAIL + 1))
    fi
  fi
  ROWS+=("$(printf '%-26s %-7s %-30s%s' "$id" "$verdict" "$detail" "$notes")")
  echo "SCENARIO $id verdict=$verdict ($detail)$notes"
}

ROOT="$(cd ../../.. && pwd)"

# ---- wording contract gate: the retired "reset every surviving instance" claim must stay out of the product
# sources, and the measured assignability wording must be present (docs/status.md row "类型改变字段的补值").
wording_gate() {
  local retired="will be reset from the new constructor initializer"
  local current="still assignable to the new type"
  local hits cur
  hits="$(grep -rF "$retired" "$ROOT/core/src" "$ROOT/api/src" 2>/dev/null | wc -l | tr -d ' ')"
  cur="$(grep -rF "$current" "$ROOT/core/src" "$ROOT/api/src" 2>/dev/null | wc -l | tr -d ' ')"
  if [ "$hits" != "0" ]; then
    echo "WORDING GATE FAILED: the retired claim \"$retired\" is back in core/src|api/src ($hits hit(s))" >&2
    grep -rnF "$retired" "$ROOT/core/src" "$ROOT/api/src" | head -5 >&2
    return 1
  fi
  if [ "$cur" = "0" ]; then
    echo "WORDING GATE FAILED: the assignability wording \"$current\" is missing from core/src|api/src" >&2
    return 1
  fi
  echo "   wording gate ok: retired claim absent, assignability wording present ($cur hit(s))"
}

wording_gate || exit 1

echo "########## T02 object-graph oracle (JBR_HOME=$JBR_HOME, seed=$SEED) ##########"

if [ -n "${ONLY:-}" ]; then
  case "$ONLY" in
    typechange-prim)          scenario typechange-prim          pass   yes ;;
    typechange-ref)           scenario typechange-ref           pass   yes ;;
    typechange-reset-matrix)  scenario typechange-reset-matrix  by-design yes yes ;;
    typechange-unextractable) scenario typechange-unextractable reject yes  yes ;;
    addfield)                 scenario addfield                 pass   yes ;;
    delete-reject)            scenario delete-reject            reject yes  yes ;;
    delete-waive)             scenario delete-waive             pass   yes ;;
    delete-noreuse)           scenario delete-noreuse           pass   yes ;;
    graph-multiround)         scenario graph-multiround         pass   yes ;;
    mixed-generation)         scenario mixed-generation         pass   yes ;;
    shadow-attribution)       scenario shadow-attribution       pass   yes  yes ;;
    enum-reject-recover)      scenario enum-reject-recover      reject yes ;;
    *) echo "unknown ONLY=$ONLY" >&2; exit 2 ;;
  esac
  echo "########## summary ##########"
  echo "pass=$PASS reject=$REJECT bydesign=$BYDESIGN fail=$FAIL crash=$CRASH control_bad=$CONTROL_BAD"
  if [ "$FAIL" -ne 0 ] || [ "$CRASH" -ne 0 ] || [ "$CONTROL_BAD" -ne 0 ]; then
    echo "OBJECT-GRAPH ORACLE FAILED (ONLY=$ONLY, see $LOG)"
    exit 1
  fi
  echo "OBJECT-GRAPH ORACLE OK (ONLY=$ONLY)"
  exit 0
fi

scenario typechange-prim            pass   yes
scenario typechange-ref             pass   yes
scenario typechange-reset-matrix    by-design yes yes
scenario typechange-unextractable   reject yes  yes
scenario addfield                   pass   yes
scenario delete-reject              reject yes  yes
scenario delete-waive               pass   yes
scenario delete-noreuse             pass   yes
scenario graph-multiround           pass   yes
scenario mixed-generation           pass   yes
scenario shadow-attribution         pass   yes  yes
scenario enum-reject-recover        reject yes

# ---- A3 determinism: the same seed must produce the same judgement and the same graph signature.
run_one graph-multiround main >/dev/null 2>&1
sig_a="$(grep -E '^OBS graph-multiround\.main\.identity\.v1' "$B/logs/graph-multiround-main.log" || true)"
cp "$B/logs/graph-multiround-main.log" "$B/logs/graph-multiround-main.first.log"
run_one graph-multiround main >/dev/null 2>&1
sig_b="$(grep -E '^OBS graph-multiround\.main\.identity\.v1' "$B/logs/graph-multiround-main.log" || true)"
if [ -n "$sig_a" ] && [ "$sig_a" = "$sig_b" ]; then
  echo "DETERMINISM graph-multiround seed=$SEED: identical identity signature across two runs"
else
  echo "DETERMINISM graph-multiround seed=$SEED: MISMATCH (a='$sig_a' b='$sig_b')"
  FAIL=$((FAIL + 1))
fi

# ---- Upstream attribution: the shadowing parent-slot reading must be identical with and without Remold.
attrib() { # <key> <raw-log> <remold-log>
  local key="$1" raw rem
  raw="$(grep -E "^OBS shadow-attribution\.raw\.$key" "$B/logs/shadow-attribution-raw.log" | sed 's/.* = //')"
  rem="$(grep -E "^OBS shadow-attribution\.main\.$key" "$B/logs/shadow-attribution-main.log" | sed 's/.* = //')"
  echo "ATTRIB shadow.$key raw='$raw' remold='$rem'"
  if [ "$raw" != "$rem" ]; then
    echo "ATTRIB-MISMATCH shadow.$key: Remold changes an upstream reading (raw='$raw' remold='$rem')"
    FAIL=$((FAIL + 1))
  fi
}
attrib parentRead
attrib parentMethod
attrib leafRead

# ---- Readings table (the compressed evidence the report quotes).
echo "########## readings ##########"
for key in \
  typechange-prim.main.after.gen typechange-prim.main.window.gen \
  typechange-ref.main.after.label \
  typechange-reset-matrix.main.after.assignable typechange-reset-matrix.main.after.untouched \
  typechange-reset-matrix.main.after.incompatible typechange-reset-matrix.main.after.reverse \
  typechange-reset-matrix.main.window.assignable typechange-reset-matrix.main.window.incompatible \
  typechange-reset-matrix.raw.assignable typechange-reset-matrix.raw.untouched \
  typechange-reset-matrix.raw.incompatible typechange-reset-matrix.raw.reverse \
  typechange-reset-matrix.main.baseline.retiredWording \
  typechange-reset-matrix.main.contractState \
  typechange-reset-matrix.main.log.claimsReset typechange-reset-matrix.main.log.claimsSkip \
  typechange-unextractable.main.decision typechange-unextractable.raw.val \
  addfield.main.after.added addfield.main.window.added \
  delete-reject.main.decision delete-reject.raw.error \
  delete-waive.main.after.q delete-waive.main.decision \
  delete-noreuse.main.after.q delete-noreuse.main.decision \
  graph-multiround.main.identity.v2 graph-multiround.main.identity.v3 \
  mixed-generation.main.old mixed-generation.main.fresh \
  shadow-attribution.main.parentRead shadow-attribution.main.extra \
  enum-reject-recover.main.decision enum-reject-recover.main.recovery.epoch ; do
  line="$(grep -hE "^OBS ${key//./\\.} " "$B"/logs/*.log 2>/dev/null | head -1 || true)"
  [ -n "$line" ] && echo "  $line"
done

echo "########## verdict table ##########"
printf '%-26s %-7s %-30s%s\n' SCENARIO VERDICT DETAIL CONTROLS
for row in "${ROWS[@]}"; do echo "$row"; done

echo "########## summary ##########"
echo "pass=$PASS reject=$REJECT bydesign=$BYDESIGN fail=$FAIL crash=$CRASH control_bad=$CONTROL_BAD"

if [ "$CRASH" -ne 0 ] || [ "$FAIL" -ne 0 ] || [ "$CONTROL_BAD" -ne 0 ]; then
  echo "OBJECT-GRAPH ORACLE FAILED (see $LOG)"
  exit 1
fi
echo "OBJECT-GRAPH ORACLE OK ($((PASS + REJECT + BYDESIGN)) scenarios: $PASS pass, $REJECT reject, $BYDESIGN by-design contract confirmed)"
