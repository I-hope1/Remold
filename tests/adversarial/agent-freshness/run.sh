#!/usr/bin/env bash
# AF-X01: does AgentFreshness judge the product the JVM actually loaded, by the stamp the build wrote into it?
#   bash tests/adversarial/agent-freshness/run.sh --strict
#
# Two readings per row are printed separately: `stamp` (the judgement under test) and `canonical` (the older
# relocation-normalised text comparison, now diagnostic only - it cannot see method bodies, so "stamp STALE +
# canonical FRESH" is what proves a red was produced by the stamp and not by a weaker gate).
set -uo pipefail
cd "$(dirname "$0")"
HERE="$PWD"; ROOT="$(cd ../../.. && pwd)"
OUT="$HERE/results"; B="$HERE/b"
JBR="${JBR_HOME:-/opt/idea/jbr}"
AGENT="$ROOT/core/build/libs/remold-agent.jar"
STRICT=0; ONLY=""
while [ $# -gt 0 ]; do
  case "$1" in
    --strict) STRICT=1; shift;;
    --only) ONLY="${2:?}"; shift 2;;
    --list-modes) ONLY="__list__"; shift;;
    *) echo "unknown argument: $1" >&2; exit 2;;
  esac
done
[ -x "$JBR/bin/java" ] || { echo "AF1-SKIP: no JBR" >&2; exit 3; }
# The agent jar is the product under test; a missing or stale one makes every row meaningless.
#
# The tests/src side matters just as much and used to be missed: the probe is compiled against
# tests/build/classes/java/main, so an edit to tests/src/AgentFreshness.java that is never recompiled makes every
# row judge the OLD implementation - a mutation of the judgement itself then survives as a false green. The only
# tests/src class this carrier consumes is AgentFreshness (the carrier's own probe lives in src/ and is always
# recompiled), so its class file is the freshness marker here; a row that starts consuming another tests/src class
# must extend this check.
#
# The stamp is written by core/build.gradle, so an edit to that build file invalidates the product too.
TESTS_CLASSES="$ROOT/tests/build/classes/java/main"
TESTS_MARKER="$TESTS_CLASSES/AgentFreshness.class"
stale=0
[ -f "$AGENT" ] || stale=1
[ -f "$TESTS_MARKER" ] || stale=1
[ -n "$(find "$ROOT/api/src" "$ROOT/core/src" -name '*.java' -newer "$AGENT" -print -quit 2>/dev/null)" ] && stale=1
[ -n "$(find "$ROOT/tests/src" -name '*.java' -newer "$TESTS_MARKER" -print -quit 2>/dev/null)" ] && stale=1
[ "$ROOT/core/build.gradle" -nt "$AGENT" ] && stale=1
if [ "$stale" = "1" ]; then
  ( cd "$ROOT" && ./gradlew :core:shadowJar :tests:compileJava --console=plain -q ) || {
    echo "AF1-INCONCLUSIVE: cannot build the product" >&2; exit 3; }
fi

ASM="$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches" -name 'asm-9*.jar' 2>/dev/null | grep -v sources | head -1)"
[ -n "$ASM" ] || { echo "AF1-INCONCLUSIVE: no asm jar for the probe classpath" >&2; exit 3; }
CP="$ROOT/tests/build/classes/java/main:$AGENT:$ASM"
mkdir -p "$B/probe" "$OUT/logs"
# Pre-flight gate: the products this carrier must judge (agent only, per REQUIRED_PRODUCTS) are judged once by the
# single implementation (tests/src/CarrierStampGate -> AgentFreshness.checkRequiredProducts). A carrier-local copy of
# this judgement is what lets two implementations drift; there is exactly one now.
"$JBR/bin/javac" -proc:none -nowarn -d "$B/probe" -cp "$AGENT:$ASM" "$ROOT/tests/src/CarrierStampGate.java" \
  "$ROOT/tests/src/AgentFreshness.java" 2>"$OUT/logs/gate-javac.log" || {
  echo "AF1-INCONCLUSIVE: the shared stamp gate does not compile (see results/logs/gate-javac.log)" >&2; exit 3; }
"$JBR/bin/java" -javaagent:"$AGENT" -cp "$B/probe:$AGENT:$ASM" CarrierStampGate preflight agent-freshness \
  > "$OUT/logs/gate.log" 2>&1
gate_rc=$?
gate_verdict="$(sed -n 's/^OBS preflight\.gate\.verdict = //p' "$OUT/logs/gate.log" | tail -1)"
case "$gate_rc" in
  0) echo "stamp gate: ${gate_verdict} ($(sed -n 's/^OBS preflight\.gate\.required = //p' "$OUT/logs/gate.log" | tail -1))";;
  126|127) echo "AF1-INCONCLUSIVE: the stamp gate could not start (exit $gate_rc)" >&2; exit 3;;
  *) echo "AF1-INCONCLUSIVE: ${gate_verdict:-unknown}: $(sed -n 's/^OBS preflight\.gate\.reason = //p' "$OUT/logs/gate.log" | tail -1)" >&2; exit 3;;
esac
mkdir -p "$B/probe" "$OUT/logs"
"$JBR/bin/javac" -nowarn -d "$B/probe" -cp "$CP" src/*.java 2>"$OUT/logs/probe-javac.log" || {
  echo "AF1-FAIL: probe does not compile" >&2; exit 3; }
MODES="relocated-jar source-newer-than-jar jar-rebuilt-stale-content jar-replaced wrong-product-loaded unknown-product stale-stamp raw-byte-control"
PROBE="$("$JBR/bin/java" -cp "$B/probe:$CP" AgentFreshnessProbe --list-modes | awk '{print $2}' | tr '\n' ' ' | sed 's/ $//')"
[ "$(printf '%s\n' $PROBE | tr ' ' '\n' | sort | tr '\n' ' ')" = "$(printf '%s\n' $MODES | tr ' ' '\n' | sort | tr '\n' ' ')" ] || {
  echo "AF1-FAIL: probe rows and script rows disagree: probe=[$PROBE]" >&2; exit 1; }
[ "$ONLY" = "__list__" ] && { printf '%s\n' $MODES; exit 0; }
[ -n "$ONLY" ] && MODES="$ONLY"
printf '%-30s %-8s %-8s %-10s %-6s %s\n' row declared stamp canonical result reason
worst=0
for mode in $MODES; do
  log="$OUT/logs/$mode.log"
  timeout 120 "$JBR/bin/java" -cp "$B/probe:$CP" AgentFreshnessProbe "$mode" "$ROOT" > "$log" 2>&1
  rc=$?
  declared=$(sed -n "s/^OBS $mode\.declared = //p" "$log" | tail -1); [ -z "$declared" ] && declared="green"
  observed=$(sed -n "s/^OBS $mode\.VERDICT = //p" "$log" | tail -1)
  fails=$(sed -n "s/^OBS $mode\.failures = //p" "$log" | tail -1)
  stamp=$(sed -n "s/^OBS $mode\.stamp = //p" "$log" | tail -1)
  canon=$(sed -n "s/^OBS $mode\.canonical = //p" "$log" | tail -1)
  reason=$(sed -n "s/^OBS $mode\.reason = //p" "$log" | tail -1)
  case "$rc" in
    0) result="OK";;
    1) result="MISMATCH";;
    2) result="INCONCLUSIVE";;
    124) result="TIMEOUT"; observed="TIMEOUT";;
    126|127) result="HARNESS($rc)";;
    *) result="CRASH($rc)";;
  esac
  printf '%-30s %-8s %-8s %-10s %-6s %s %s\n' "$mode" "$declared" "${stamp:--}" "${canon:--}" \
    "${fails:--}" "${reason:--}" "$result"
  case "$result" in OK) ;; INCONCLUSIVE) [ "$worst" -eq 0 ] && worst=3;; *) worst=1;; esac
done
echo
case "$worst" in
  0) echo "AGENT-FRESHNESS OK";;
  1) echo "AGENT-FRESHNESS FAILED";;
  *) echo "AGENT-FRESHNESS INCONCLUSIVE";;
esac
[ "$STRICT" -eq 1 ] && [ "$worst" -ne 0 ] && exit "$worst"
exit "$worst"
