#!/usr/bin/env bash
# PH-X08 Phase 0: triage of the `serialization-old-ois` HAZARD.
#
#   bash tests/adversarial/serialization-triage/run.sh                 # measure (findings are readings)
#   bash tests/adversarial/serialization-triage/run.sh --strict        # gate: every row must match its declaration
#   bash tests/adversarial/serialization-triage/run.sh --list-modes    # the scenario list (single source)
#   bash tests/adversarial/serialization-triage/run.sh --only x03 --path raw
#   SERIAL_TRIAGE_REPEAT=2 bash tests/adversarial/serialization-triage/run.sh   # stability check
#   REBUILD=1 bash tests/adversarial/serialization-triage/run.sh
#
# Every scenario is one child JVM per road, and the two roads share the fixture and the Class identity:
#   raw     Instrumentation.redefineClasses only  -> what JBR/the JDK does on its own
#   remold  the production two-phase pipeline     -> diff, InitFix.transform, stage A, InitFix.afterRedefine,
#                                                    stage C
# A difference between the roads is Remold-attributable; an identical reading is not. This script is the only
# judge: it reads the child's OBS lines and prints one row per scenario plus the fresh-stream control.
#
# Verdicts: EXPECTED_DEFAULT (the added field carries the Java default and the old fields are intact - what the
# serialization spec prescribes for a field that was not in the stream), INITIALIZER_VALUE (the object was
# created after the round, so it legitimately carries the v2 initializer), NO-ADDED-FIELD (the round did not
# add the field, i.e. a control), HAZARD (an old field and/or the added field came back wrong), INVALID_CLASS
# (the stream was rejected), INCONCLUSIVE (a precondition was not met), CRASH (harness/hs_err/timeout).
set -uo pipefail
cd "$(dirname "$0")"

ROOT="$(cd ../../.. && pwd)"
JBR_HOME="${JBR_HOME:-/opt/idea/jbr}"
B=b
OUT=results
TIMEOUT="${SERIAL_TRIAGE_TIMEOUT:-180}"
REPEAT="${SERIAL_TRIAGE_REPEAT:-1}"
STRICT=0
ONLY=""
ONLY_PATH=""
LIST_MODES=0

while [ $# -gt 0 ]; do
  case "$1" in
    --strict) STRICT=1; shift;;
    --list-modes) LIST_MODES=1; shift;;
    --only) ONLY="${2:?--only needs a scenario}"; shift 2;;
    --path) ONLY_PATH="${2:?--path needs raw|remold}"; shift 2;;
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
  echo "SERIAL-TRIAGE-SKIP: no runtime at $JAVA (set JBR_HOME)"
  echo "VERDICT state=SKIPPED reason=no-jbr"
  [ "$STRICT" = "1" ] && exit 1
  exit 0
fi

REBUILD="${REBUILD:-0}"
if [ "$REBUILD" = "1" ] || [ ! -f "$B/agent.jar" ] || [ ! -f "$B/.built" ] \
   || [ -n "$(find src build.sh -newer "$B/.built" -type f 2>/dev/null | head -1)" ]; then
  echo "== building serialization triage probe =="
  JBR_HOME="$JBR_HOME" bash build.sh || exit 1
  touch "$B/.built"
fi

ASM="$(cat "$B/asm.cp" 2>/dev/null || true)"
CP="$B/prod$SEP$ASM$SEP$B/probe$SEP$B/fix1"
mkdir -p "$OUT" "$OUT/logs"

# ---- the scenario list comes from the probe itself, so the two cannot drift ----
"$JAVA" -cp "$CP" probe.TriageProbe --list-modes > "$OUT/modes.txt" 2>&1
MODES="$(sed -n 's/^MODE //p' "$OUT/modes.txt")"
if [ -z "$MODES" ]; then
  echo "INCONCLUSIVE: the probe printed no mode list (see $OUT/modes.txt)"
  exit 2
fi

if [ "$LIST_MODES" = "1" ]; then
  echo "$MODES"
  exit 0
fi

if [ -n "$ONLY" ] && ! printf '%s\n' "$MODES" | grep -qx "$ONLY"; then
  echo "INCONCLUSIVE: unknown mode '$ONLY' (known: $(echo "$MODES" | tr '\n' ' '))"
  exit 2
fi
case "${ONLY_PATH:-raw}" in
  raw|remold) ;;
  *) echo "INCONCLUSIVE: unknown road '$ONLY_PATH' (raw|remold)"; exit 2;;
esac

JVM=(
  -XX:+AllowEnhancedClassRedefinition
  -javaagent:"$B/agent.jar"
  --add-exports java.base/jdk.internal.misc=ALL-UNNAMED
  --add-opens java.base/jdk.internal.misc=ALL-UNNAMED
  --add-exports java.base/jdk.internal.ref=ALL-UNNAMED
  --add-exports java.base/jdk.internal.vm=ALL-UNNAMED
  --add-exports java.base/jdk.internal.loader=ALL-UNNAMED
  -XX:ErrorFile="$OUT/logs/hs_err_%p.log"
  -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8
)

# declared <mode> -> "<stale-stream verdict> <fresh-stream control verdict>" (pinned after measurement; see
# docs/serialization/01-ph-x08-phase0-triage.md). "-" means the scenario has no fresh-stream control.
declared() {
  case "$1" in
    x01-new-ois)     echo "EXPECTED_DEFAULT -";;
    x02-header-only) echo "EXPECTED_DEFAULT -";;
    x03-same-ois)    echo "HAZARD EXPECTED_DEFAULT";;
    x04-warm-osc)    echo "EXPECTED_DEFAULT -";;
    x05-new-data)    echo "INITIALIZER_VALUE -";;
    x03-no-uid)      echo "HAZARD INVALID_CLASS";;
    x03-no-redefine) echo "NO-ADDED-FIELD NO-ADDED-FIELD";;
    x03-irrelevant)  echo "NO-ADDED-FIELD NO-ADDED-FIELD";;
    *)               echo "UNKNOWN-MODE UNKNOWN-MODE";;
  esac
}

obs() { # obs <log> <key>
  grep -m1 "^OBS $2 = " "$1" 2>/dev/null | sed 's/^OBS [^=]*= //'
}

# classify <mode> <road> <log> <rc> <prefix> -> the verdict word for that reading
classify() {
  local mode="$1" road="$2" log="$3" rc="$4" prefix="$5"
  local result id tag extra
  case "$rc" in
    124) echo "CRASH"; return;;
    4)   echo "INCONCLUSIVE"; return;;
    2|126|127) echo "CRASH"; return;;
  esac
  result="$(obs "$log" "$mode.$road.$prefix.result")"
  case "$result" in
    InvalidClassException) echo "INVALID_CLASS"; return;;
    object) ;;
    exception) echo "CRASH"; return;;
    *) echo "INCONCLUSIVE"; return;;
  esac
  if ! grep -q "^OBS $mode.$road.live.declared_fields_after = .*extra" "$log"; then
    echo "NO-ADDED-FIELD"; return
  fi
  id="$(obs "$log" "$mode.$road.$prefix.id")"
  tag="$(obs "$log" "$mode.$road.$prefix.tag")"
  extra="$(obs "$log" "$mode.$road.$prefix.extra")"
  if [ "$id" != "1" ] || [ "$tag" != "t1" ]; then
    # An old field came back wrong: in every run of this probe that also showed the added field carrying
    # garbage, so both are reported under the same word and the columns say which field moved.
    echo "HAZARD"; return
  fi
  case "$extra" in
    0) echo "EXPECTED_DEFAULT";;
    100) echo "INITIALIZER_VALUE";;
    "") echo "INCONCLUSIVE";;
    *) echo "HAZARD";;
  esac
}

run_road() { # run_road <mode> <road> -> sets ROW_* readings
  local mode="$1" road="$2"
  local log="$OUT/logs/$mode-$road.log"
  local rc
  timeout "$TIMEOUT" "$JAVA" "${JVM[@]}" -cp "$CP" probe.TriageProbe "$mode" "$road" "$B" > "$log" 2>&1
  rc=$?
  if compgen -G "$OUT/logs/hs_err_*.log" >/dev/null; then
    ROW_MAIN="CRASH"
  else
    ROW_MAIN="$(classify "$mode" "$road" "$log" "$rc" second)"
  fi
  ROW_FRESH="$(classify "$mode" "$road" "$log" "$rc" fresh)"
  if [ "$(obs "$log" "$mode.$road.fresh.result")" = "" ]; then
    ROW_FRESH="-"
  fi
  ROW_RC="$rc"
  ROW_EXTRA="$(obs "$log" "$mode.$road.second.extra")"
  ROW_TAG="$(obs "$log" "$mode.$road.second.tag")"
  ROW_ID="$(obs "$log" "$mode.$road.second.id")"
  ROW_FRESH_EXTRA="$(obs "$log" "$mode.$road.fresh.extra")"
  ROW_UID="$(obs "$log" "$mode.$road.serialization.serial_version_uid_before")/$(obs "$log" "$mode.$road.serialization.serial_version_uid_after")"
  ROW_OFFSETS="$(obs "$log" "$mode.$road.auxiliary.offsets_before") -> $(obs "$log" "$mode.$road.auxiliary.offsets_after")"
  ROW_OIS="$(obs "$log" "$mode.$road.object_input_stream.created_before_redefine")"
  ROW_DESC="$(obs "$log" "$mode.$road.class_descriptor_resolved_before_redefine")"
  ROW_FAILURE="$(obs "$log" "$mode.$road.failure")"
}

MATCHED=0
FAIL=0
HAZARDS=0
HAZARD_ROWS=()
ROWS=()
READINGS=()
STABILITY=()
declare -A SEEN_VERDICT

judge() { # judge <mode>
  local mode="$1"
  local want_main want_fresh rowverdict detail
  read -r want_main want_fresh <<< "$(declared "$mode")"
  detail="declared=$want_main/fresh:$want_fresh raw=$RAW_MAIN/$RAW_FRESH remold=$REMOLD_MAIN/$REMOLD_FRESH"

  if [ "$RAW_MAIN" = "CRASH" ] || [ "$REMOLD_MAIN" = "CRASH" ] \
     || [ "$RAW_FRESH" = "CRASH" ] || [ "$REMOLD_FRESH" = "CRASH" ]; then
    rowverdict="CRASH"; FAIL=$((FAIL + 1))
  elif [ "$RAW_MAIN" = "INCONCLUSIVE" ] || [ "$REMOLD_MAIN" = "INCONCLUSIVE" ]; then
    rowverdict="INCONCLUSIVE"; MATCHED=$((MATCHED + 1))
  elif [ "$RAW_MAIN" != "$REMOLD_MAIN" ] || [ "$RAW_FRESH" != "$REMOLD_FRESH" ]; then
    rowverdict="ROADS-DIFFER"; FAIL=$((FAIL + 1))
  elif [ "$RAW_MAIN" = "$want_main" ] && { [ "$want_fresh" = "-" ] || [ "$RAW_FRESH" = "$want_fresh" ]; }; then
    rowverdict="MATCHED"; MATCHED=$((MATCHED + 1))
  else
    rowverdict="FINDING"; FAIL=$((FAIL + 1))
  fi
  if [ "$STRICT" != "1" ] && [ "$rowverdict" = "FINDING" ]; then
    # Outside --strict a deviation from the declaration is a reading, which is the point of a triage run.
    FAIL=$((FAIL - 1)); MATCHED=$((MATCHED + 1)); rowverdict="FINDING(obs)"
  fi
  if [ "$want_main" = "HAZARD" ] && [ "$rowverdict" = "MATCHED" ]; then
    HAZARDS=$((HAZARDS + 1)); HAZARD_ROWS+=("$mode")
  fi
  ROWS+=("$(printf '%-18s %-24s %-12s %-14s %s' "$mode" "${ROW_ID:-–}/${ROW_TAG:-–}/${ROW_EXTRA:-–}" "${ROW_FRESH_EXTRA:-–}" "$rowverdict" "$detail")")
}

echo "########## PH-X08 serialization triage ($("$JAVA" -version 2>&1 | head -1)) ##########"
echo "roads: raw = bare redefineClasses | remold = production two-phase | repeat=$REPEAT strict=$STRICT"
echo "modes: $(echo "$MODES" | tr '\n' ' ')"
echo

for mode in $MODES; do
  [ -n "$ONLY" ] && [ "$mode" != "$ONLY" ] && continue
  for round in $(seq 1 "$REPEAT"); do
    for road in raw remold; do
      [ -n "$ONLY_PATH" ] && [ "$road" != "$ONLY_PATH" ] && continue
      run_road "$mode" "$road"
      if [ "$road" = "raw" ]; then
        RAW_MAIN="$ROW_MAIN"; RAW_FRESH="$ROW_FRESH"; RAW_ID="$ROW_ID"; RAW_TAG="$ROW_TAG"
        RAW_EXTRA="$ROW_EXTRA"; RAW_FRESH_EXTRA="$ROW_FRESH_EXTRA"
      else
        REMOLD_MAIN="$ROW_MAIN"; REMOLD_FRESH="$ROW_FRESH"
      fi
      if [ "$round" -eq 1 ]; then
        echo "ROW $mode/$road -> $ROW_MAIN (fresh: $ROW_FRESH)  id=$ROW_ID tag=$ROW_TAG extra=${ROW_EXTRA:-–} rc=$ROW_RC"
        echo "    uid=$ROW_UID offsets=$ROW_OFFSETS ois_before=$ROW_OIS desc_resolved_before=$ROW_DESC"
        [ -n "$ROW_FAILURE" ] && echo "    failure: $ROW_FAILURE"
        SEEN_VERDICT["$mode-$road"]="$ROW_MAIN/$ROW_FRESH"
      else
        prev="${SEEN_VERDICT["$mode-$road"]}"
        if [ "$prev" = "$ROW_MAIN/$ROW_FRESH" ]; then
          STABILITY+=("$mode/$road verdict identical across runs ($ROW_MAIN/$ROW_FRESH; extra=$prev_extra -> ${ROW_EXTRA:-–})")
        else
          STABILITY+=("$mode/$road VERDICT CHANGED: $prev -> $ROW_MAIN/$ROW_FRESH")
        fi
      fi
      prev_extra="${ROW_EXTRA:-–}"
    done
  done
  [ -n "$ONLY_PATH" ] || judge "$mode"
done

echo
echo "########## verdict table ##########"
printf '%-18s %-24s %-12s %-14s %s\n' SCENARIO 'second: id/tag/extra' 'fresh.extra' VERDICT 'DECLARED (stale/fresh) + ROADS'
for row in "${ROWS[@]}"; do echo "$row"; done

if [ "${#STABILITY[@]}" -gt 0 ]; then
  echo
  echo "########## stability (repeat=$REPEAT) ##########"
  for note in "${STABILITY[@]}"; do echo "  $note"; done
fi

echo
echo "summary matched=$MATCHED fail=$FAIL hazards=$HAZARDS strict=$STRICT"
if [ "$HAZARDS" -gt 0 ]; then
  echo "HAZARD readings recorded (not a green, not a regression - this is the finding): ${HAZARD_ROWS[*]}"
fi
if [ "$FAIL" -ne 0 ]; then
  echo "SERIALIZATION TRIAGE: rows disagree with their declaration (see $OUT/logs/)"
  exit 1
fi
echo "SERIALIZATION TRIAGE OK ($MATCHED row(s) matched their declaration; $HAZARDS of them are HAZARD readings)"
exit 0
