#!/usr/bin/env bash
# LA-X02: 100 similar anonymous classes, massively reordered, verified instance by instance.
#
#   bash tests/adversarial/anon-bulk/run.sh --strict          # all scenarios, 3 fixed seeds
#   bash tests/adversarial/anon-bulk/run.sh --list-modes      # print the scenario names
#   bash tests/adversarial/anon-bulk/run.sh --only bulk-delete --seeds 3
#   REBUILD=1 bash tests/adversarial/anon-bulk/run.sh --strict
#
# What this proves and what it refuses to claim is documented in README.md. Every row is one child JVM: the probe
# generates real Java sources, compiles them with the real javac, creates live instances of every anonymous class,
# runs one round through the real aligner plus a real redefineClasses call, and then asks every object that was
# created before the round to report its own identity. A verdict line is only ORACLE-HELD when the objects
# themselves behaved; the aligner's counters are printed as diagnostics and never decide the verdict.
#
# Exit codes: 0 every row held, 1 at least one row broke the oracle, 3 a row was inconclusive (missing capability),
# 2 usage error.
set -u -o pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JBR_HOME="${JBR_HOME:-/opt/idea/jbr}"
JAVA="$JBR_HOME/bin/java"
BUILD="$HERE/b"
RESULTS="$HERE/results"
SEEDS=(1 7 42)
ONLY=""
STRICT=0
TIMEOUT_S="${TIMEOUT_S:-420}"

usage() {
  sed -n '2,20p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
}

while [ $# -gt 0 ]; do
  case "$1" in
    --strict) STRICT=1 ;;
    --list-modes)
      if [ -x "$JAVA" ]; then
        "$JAVA" -cp "$BUILD/prod:$BUILD/probe" probe.BulkProbe --list-modes
      else
        echo "MODE bulk-reorder-t1"; echo "MODE bulk-reorder-modified"; echo "MODE bulk-delete"
        echo "MODE bulk-prepend"; echo "MODE bulk-multi-round"; echo "MODE bulk-edit-distinct"
        echo "MODE bulk-no-redefine"; echo "MODE bulk-irrelevant"
      fi
      exit 0 ;;
    --only) shift; ONLY="${1:-}" ;;
    --seeds) shift; read -r -a SEEDS <<< "${1:-}" ;;
    -h|--help) usage; exit 0 ;;
    *) echo "unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
  shift
done

if [ ! -x "$JAVA" ]; then
  echo "INCONCLUSIVE no JBR at $JAVA (set JBR_HOME)" >&2
  exit 3
fi

if [ "${REBUILD:-0}" = "1" ] || [ ! -f "$BUILD/probe/probe/BulkProbe.class" ] || [ ! -f "$BUILD/agent.jar" ]; then
  echo "== building (REBUILD=${REBUILD:-0}) =="
  JBR_HOME="$JBR_HOME" bash "$HERE/build.sh" || { echo "INCONCLUSIVE build failed" >&2; exit 3; }
fi

ASM="$(cat "$BUILD/asm.cp")"
AGENT_CP="$BUILD/prod:$ASM:$BUILD/probe"
JVM_ARGS=(-XX:+AllowEnhancedClassRedefinition
  -javaagent:"$BUILD/agent.jar"
  --add-exports java.base/jdk.internal.misc=ALL-UNNAMED
  --add-opens java.base/jdk.internal.misc=ALL-UNNAMED
  --add-exports java.base/jdk.internal.ref=ALL-UNNAMED
  --add-exports java.base/jdk.internal.vm=ALL-UNNAMED
  --add-exports java.base/jdk.internal.loader=ALL-UNNAMED)

MODES=()
while IFS= read -r line; do
  case "$line" in MODE\ *) MODES+=("${line#MODE }") ;; esac
done < <("$JAVA" -cp "$AGENT_CP" probe.BulkProbe --list-modes 2>/dev/null)

if [ "${#MODES[@]}" -eq 0 ]; then
  echo "INCONCLUSIVE the probe listed no scenarios" >&2
  exit 3
fi

if [ -n "$ONLY" ]; then
  keep=()
  for m in "${MODES[@]}"; do
    [ "$m" = "$ONLY" ] && keep+=("$m")
  done
  if [ "${#keep[@]}" -eq 0 ]; then
    echo "unknown scenario '$ONLY' (known: ${MODES[*]})" >&2
    exit 2
  fi
  MODES=("${keep[@]}")
fi

mkdir -p "$RESULTS"
printf '%-24s %-5s %-6s %-6s %-7s %-7s %-6s %-6s %-6s %-6s %s\n' \
  scenario seed live wrong T1 T3 ambig refused newSlot newBody verdict | tee "$RESULTS/summary.txt"

worst=0
rows=0
for mode in "${MODES[@]}"; do
  for seed in "${SEEDS[@]}"; do
    log="$RESULTS/${mode}-seed${seed}.log"
    timeout "$TIMEOUT_S" "$JAVA" "${JVM_ARGS[@]}" -cp "$AGENT_CP" probe.BulkProbe "$mode" "$seed" "$BUILD" \
      >"$log" 2>"$RESULTS/${mode}-seed${seed}.err"
    rc=$?
    obs() { sed -n "s/^OBS ${mode}\.$1 = //p" "$log" | tail -1; }
    case "$rc" in
      0) verdict="$([ -n "$(obs verdict)" ] && obs verdict || echo MISSING-VERDICT)" ;;
      1) verdict="ORACLE-BROKEN" ;;
      2) verdict="USAGE" ;;
      3) verdict="INCONCLUSIVE" ;;
      124) verdict="TIMEOUT" ;;
      *) verdict="CRASH($rc)" ;;
    esac
    live="$(obs 'v1\.instances')"; [ -z "$live" ] && live="-"
    # wrong mappings are a hard failure in the probe; its checks print the count they measured
    wrong="$(grep -o 'foreign=[0-9]*' "$log" | head -1 | cut -d= -f2)"
    [ -z "$wrong" ] && wrong="-"
    printf '%-24s %-5s %-6s %-6s %-7s %-7s %-6s %-6s %-6s %-6s %s\n' \
      "$mode" "$seed" "$live" "$wrong" "$(obs 'diag\.tier1Matches' || true)" "$(obs 'diag\.tier3Matches' || true)" \
      "$(obs 'diag\.ambiguousPairs' || true)" "$(obs 'diag\.orphanOldClasses' || true)" \
      "$(obs 'diag\.unmatchedNewClasses' || true)" \
      "$(sed -n "s/^OBS ${mode}\.round[0-9][0-9]*\.carryingNewBody = //p" "$log" | tail -1)" "$verdict" | tee -a "$RESULTS/summary.txt"
    rows=$((rows + 1))
    case "$verdict" in
      ORACLE-HELD) ;;
      ORACLE-BROKEN) worst=1 ;;
      *) [ "$worst" -eq 0 ] && worst=3 ;;
    esac
  done
done

echo
echo "rows=$rows worst=$worst logs=$RESULTS"
if [ "$STRICT" = "1" ] && [ "$worst" -ne 0 ]; then
  echo "STRICT: at least one row did not hold the oracle"
fi
if [ "$worst" -eq 0 ] && [ "$rows" -eq 0 ]; then
  echo "INCONCLUSIVE no row ran"
  exit 3
fi
exit "$worst"
