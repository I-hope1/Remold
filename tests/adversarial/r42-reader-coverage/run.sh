#!/usr/bin/env bash
# Runs the R42 reader-coverage probe once per scenario, in its own JVM, and prints the readings the batch records.
set -uo pipefail
cd "$(dirname "$0")"
# The carrier is fail-closed on its own: it refuses to judge when the artefacts are stale (exit 3) and exits non-zero
# when any scenario is red. --strict is accepted so the merge gate can call the same command as the other carriers.
for arg in "$@"; do
  case "$arg" in
    --strict) : ;;
    *) echo "usage: $0 [--strict]" >&2; exit 2 ;;
  esac
done
ROOT="$(cd ../../.. && pwd)"
JBR="${JBR_HOME:-/opt/idea/jbr}"
JAR="$ROOT/core/build/libs/remold-agent.jar"
OUT="results"
SRC="src/remold/CoverageProbe.java"
B="$OUT/build"

mkdir -p "$OUT/logs"

# Freshness is a precondition, not a formality: the probe must read the classes and the log line that this checkout
# produced. If core sources moved on and the jar was not rebuilt, the readings belong to different bytes.
[ -f "$JAR" ] || { echo "INCONCLUSIVE: missing $JAR" >&2; exit 3; }
stale="$(find "$ROOT/core/src" -name '*.java' -newer "$JAR" -print -quit 2>/dev/null)"
[ -z "$stale" ] || { echo "INCONCLUSIVE: $stale is newer than $JAR" >&2; exit 3; }

rm -rf "$B"; mkdir -p "$B"
"${JBR}/bin/javac" -proc:none -nowarn -d "$B" -cp "$JAR" "$SRC" \
  2>"$OUT/logs/javac.log" || { echo "INCONCLUSIVE: probe does not compile" >&2; exit 3; }

echo "artefacts: jar mtime=$(date -r "$JAR" '+%Y-%m-%d %H:%M:%S') sha256=$(sha256sum "$JAR" | cut -c1-12)"

fail=0
printf '%-22s %-10s %-10s %s\n' scenario declared observed note
for mode in $("${JBR}/bin/java" -cp "$B:$JAR" remold.CoverageProbe --list-modes | awk '{print $2}'); do
  work="$OUT/work/$mode"
  chmod -R u+rwX "$work" 2>/dev/null || true
  rm -rf "$work"; mkdir -p "$work"
  log="$OUT/logs/$mode.log"
  "${JBR}/bin/java" -cp "$B:$JAR" remold.CoverageProbe "$mode" "$work" > "$log" 2>&1
  rc=$?
  coverage="$(grep -o 'stage=completed[^\n]*' "$log" | head -1)"
  note="$coverage"
  if grep -q 'neverScanned=\[[^]]' "$log"; then
    note="$note neverScanned=$(grep -o 'neverScanned=\[[^]]*\]' "$log" | head -1)"
  fi
  [ -n "$coverage" ] || note="$(grep -o 'stage=abort[^\n]*' "$log" | head -1)"
  [ -n "$note" ] || note="(no coverage line)"
  if [ "$rc" -eq 0 ]; then observed=GREEN; else observed=RED; fail=1; fi
  printf '%-22s %-10s %-10s %s\n' "$mode" green "$observed" "$note"
done

[ "$fail" -eq 0 ] || { echo "R42-COVERAGE FAILED"; exit 1; }
echo "R42-COVERAGE OK"
