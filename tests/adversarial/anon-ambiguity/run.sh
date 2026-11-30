#!/usr/bin/env bash
# LA-X03: do N same-shape anonymous class candidates get rejected (fail-closed), or does the aligner
# invent a bijection from physical names / ordinals / traversal order?
#
#   bash tests/adversarial/anon-ambiguity/run.sh             # all rows
#   bash tests/adversarial/anon-ambiguity/run.sh --strict     # CI gate: INCONCLUSIVE is not green
#   bash tests/adversarial/anon-ambiguity/run.sh --only live  # one layer
#
# Each row is (layer, control, expected exit). Three layers are judged separately - analysis verdict,
# commit stage, live-instance behaviour - and each row asserts only its own layer. Rows marked "red" are
# controls: they are expected to FAIL, because they replace the fail-closed behaviour with the naive
# behaviour this batch guards against (or because they must prove the gate does not over-reject).
#
# Verdicts: PASS / FAIL / CONTROL-BAD (a control was not red) / CRASH / INCONCLUSIVE (a precondition was
# not met). Only business-observable end state decides PASS/FAIL; tier counters, ambiguity counts,
# rename maps and log text are printed as diagnostics.
set -uo pipefail
cd "$(dirname "$0")"

ROOT="$(cd ../../.. && pwd)"
JBR_HOME="${JBR_HOME:-/opt/idea/jbr}"
B=b
OUT=results
TIMEOUT="${AA_TIMEOUT:-300}"
STRICT=0
ONLY=""

while [ $# -gt 0 ]; do
  case "$1" in
    --strict) STRICT=1; shift;;
    --only) ONLY="${2:?--only needs a layer}"; shift 2;;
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
  echo "ANON-AMBIGUITY-SKIP: no runtime at $JAVA (set JBR_HOME)"
  echo "VERDICT state=SKIPPED reason=no-jbr"
  [ "$STRICT" = "1" ] && exit 1
  exit 0
fi

if [ "${REBUILD:-0}" = "1" ] || [ ! -f "$B/agent.jar" ] || [ ! -f "$B/.built" ] \
   || [ -n "$(find src build.sh -newer "$B/.built" -type f 2>/dev/null | head -1)" ]; then
  echo "== building anon-ambiguity probe =="
  bash build.sh || exit 1
  touch "$B/.built"
fi

ASM="$(cat "$B/asm.cp" 2>/dev/null || true)"
CP="$B/prod$SEP${ASM}${ASM:+$SEP}$B/probe$SEP$B/v1$SEP$B/v2"
mkdir -p "$OUT"
rm -f "$B/logs/hs_err_"*.log

JVM=(
  -XX:+AllowEnhancedClassRedefinition
  -javaagent:"$B/agent.jar"
  --add-exports java.base/jdk.internal.misc=ALL-UNNAMED
  --add-opens java.base/jdk.internal.misc=ALL-UNNAMED
  --add-exports java.base/jdk.internal.ref=ALL-UNNAMED
  -XX:ErrorFile="$B/logs/hs_err_%p.log"
  -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8
)

PASS=0; FAIL=0; CONTROL_BAD=0; CRASH=0; INCONCLUSIVE=0
ROWS=()

hs_err_count() {
  compgen -G "$B/logs/hs_err_*.log" >/dev/null && ls "$B"/logs/hs_err_*.log 2>/dev/null | wc -l | tr -d ' ' || echo 0
}

# run_row <layer> <control> <expect: green|red> <note>
run_row() {
  local layer="$1" control="$2" expect="$3" note="$4"
  local log="$OUT/$layer-$control.log"
  local hs_before hs_after rc verdict detail rowverdict
  hs_before="$(hs_err_count)"
  timeout "$TIMEOUT" "$JAVA" "${JVM[@]}" -cp "$CP" probe.AnonAmbiguityProbe \
    "$layer" "$control" "$B" > "$log" 2>&1
  rc=$?
  hs_after="$(hs_err_count)"

  case "$rc" in
    0) verdict="GREEN"; detail="exit 0";;
    1) verdict="RED"; detail="exit 1: $(grep -m1 '^CHECK FAILED: ' "$log" | sed 's/^CHECK FAILED: //')";;
    2) verdict="CRASH"; detail="exit 2 (usage/harness error)";;
    3) verdict="INCONCLUSIVE"; detail="exit 3: $(grep -m1 '^FAILURE ' "$log" | sed 's/^FAILURE //')";;
    124) verdict="CRASH"; detail="timeout after ${TIMEOUT}s";;
    126|127) verdict="CRASH"; detail="harness error (exit $rc)";;
    *) verdict="CRASH"; detail="exit $rc";;
  esac
  if [ "$hs_after" -gt "$hs_before" ]; then
    verdict="CRASH"; detail="hs_err written during the run"
  fi
  if [ "$verdict" = "RED" ] && [ -z "$(grep -m1 '^CHECK FAILED: ' "$log")" ]; then
    verdict="INCONCLUSIVE"; detail="exit 1 without a CHECK FAILED line"
  fi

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
  ROWS+=("$(printf '%-10s %-14s %-17s %s' "$layer" "$control" "$rowverdict" "$detail")")
  echo "ROW $layer/$control -> $rowverdict ($detail) [$note]"
}

rows() { # <layer> <control> <expect> <note>
  if [ -n "$ONLY" ] && [ "$1" != "$ONLY" ]; then return; fi
  run_row "$@"
}

echo "########## LA-X03 anonymous-class ambiguity (JBR=$("$JAVA" -version 2>&1 | head -1)) ##########"
echo "strict=$STRICT seed=none(deterministic) aligner=remold.AnonClassAligner (built from source)"

# ---- layer 1: analysis verdict
rows analysis main   green "3 same-shape candidates: strict must refuse the host group"
rows analysis unique green "control: unique structural evidence must NOT be over-rejected"

# ---- layer 2: what the commit stage would do
rows commit   main   green "no old candidate is redefined; new classes get fresh numbers"
rows commit   unique green "control: proven counterparts are committed"

# ---- layer 3: live-instance business behaviour
rows live     main         green "rejected group -> old instances keep their own version"
rows live     naive-ordinal red  "control: ordinal pseudo-bijection must break instance identity"
rows live     unique       green "control: proven pairing rebinds each instance to its own counterpart"

echo
echo "########## verdict table ##########"
printf '%-10s %-14s %-17s %s\n' LAYER CONTROL VERDICT DETAIL
for row in "${ROWS[@]}"; do echo "$row"; done

echo
echo "########## diagnostics (not used as verdicts) ##########"
for pair in \
  "analysis-main:strict.rejected" "analysis-main:strict.reason" \
  "analysis-main:evidence.distinct_shapes" "analysis-main:evidence.distinct_hashes" \
  "analysis-main:loose.stats" "analysis-main:loose.ambiguousPairs" \
  "analysis-main:loose.topologyMatches" "analysis-main:loose.orphanOld" \
  "analysis-unique:strict.renameMap" "analysis-unique:loose.tier3" \
  "commit-main:renameMap" "commit-main:orphanOld" \
  "live-main:kept" "live-naive-ordinal:kept" "live-unique:kept"; do
  file="${pair%%:*}"; key="${pair#*:}"
  line="$(grep -m1 -E "^OBS $(echo "$key" | sed 's/[][\\.*^$()]/\\&/g') = " "$OUT/$file.log" 2>/dev/null || true)"
  [ -n "$line" ] && echo "  [$file] $line"
done

echo
echo "summary pass=$PASS fail=$FAIL control_bad=$CONTROL_BAD crash=$CRASH inconclusive=$INCONCLUSIVE strict=$STRICT"
if [ "$FAIL" -ne 0 ] || [ "$CONTROL_BAD" -ne 0 ] || [ "$CRASH" -ne 0 ]; then
  echo "ANON-AMBIGUITY PROBE FAILED (see $OUT/)"
  exit 1
fi
if [ "$INCONCLUSIVE" -ne 0 ] && [ "$STRICT" = "1" ]; then
  echo "ANON-AMBIGUITY PROBE INCONCLUSIVE (--strict: a precondition was not met)"
  exit 1
fi
echo "ANON-AMBIGUITY PROBE OK ($PASS row(s) green)"
exit 0
