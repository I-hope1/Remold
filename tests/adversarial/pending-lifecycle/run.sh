#!/usr/bin/env bash
# IF-X11: the lifecycle of the PENDING weak-keyed patch table.
#
#   bash tests/adversarial/pending-lifecycle/run.sh --strict
#   bash tests/adversarial/pending-lifecycle/run.sh --list-modes
#   bash tests/adversarial/pending-lifecycle/run.sh --strict --only ttl-expired
#   REBUILD=1 bash tests/adversarial/pending-lifecycle/run.sh --strict
#
# One child JVM per row, always: the two GC experiments need a heap where the only reference to the host class is
# the one under test, and every other row is cheaper to keep isolated than to reason about.
#
# Each row declares its expected verdict in the probe (`green`, or `red` for a documented product observation).
# --strict fails when the observed verdict differs from the declared one, in either direction: a green row that
# turns red breaks the build, and a declared-red row that silently goes green also breaks it (that would mean the
# observation is stale and its documentation is lying).
#
# Exit: 0 every row matched its declaration, 1 a row disagreed, 3 a row was inconclusive, 2 usage error.
set -uo pipefail
cd "$(dirname "$0")"

HERE="$PWD"
ROOT="$(cd ../../.. && pwd)"
OUT="$HERE/results"
B="$HERE/b"
JBR="${JBR_HOME:-/opt/idea/jbr}"
AGENT="${PENDING_AGENT_JAR:-$ROOT/core/build/libs/remold-agent.jar}"
TIMEOUT="${PENDING_TIMEOUT:-240}"
STRICT=0
ONLY=""

while [ $# -gt 0 ]; do
  case "$1" in
    --strict) STRICT=1; shift;;
    --only) ONLY="${2:?--only needs a row}"; shift 2;;
    --list-modes) ONLY="__list__"; shift;;
    -h|--help) sed -n '2,18p' "$0"; exit 0;;
    *) echo "unknown argument: $1" >&2; exit 2;;
  esac
done

if [ ! -x "$JBR/bin/java" ]; then
  echo "PENDING-SKIP: no JBR at $JBR (set JBR_HOME); these rows need a real JBR child" >&2
  echo "VERDICT INCONCLUSIVE"
  exit 3
fi

# Freshness, in two deliberately separate parts.
#
# 1. REBUILD TRIGGER (a convenience): if a core source looks newer than the jar, rebuild once. This is mtime, and it
#    is allowed to influence *whether we build*, never *whether the product counts*. It is printed as `diagnostic:`
#    so nobody can mistake it for the judgement.
#
# 2. JUDGEMENT (the only thing that decides): ask the JVM that will actually load the agent which product it loaded
#    (CodeSource first, a unique -javaagent candidate second) and read the stamp from *that* file. mtime takes no
#    part. Before this migration the same `find ... -newer` line decided the verdict, which is exactly the heuristic
#    AF-X01 replaced: a jar copied from elsewhere with a fresh mtime passed, and a correctly built jar with an old
#    mtime was refused.
# gate-control.sh quotes this run's rebuild reading, so this file is created (and truncated) before the first
# diagnostic line - truncating later would wipe exactly the lines it needs.
mkdir -p "$OUT/logs"
: > "$OUT/logs/last-run.log"

MTIME_HINT=""
if [ -f "$AGENT" ] && [ -n "$(find "$ROOT/core/src" -name '*.java' -newer "$AGENT" -print -quit 2>/dev/null)" ]; then
  MTIME_HINT="a core source is newer than the jar"
fi
REBUILD_TRIGGERED=0
if [ "${REBUILD:-0}" = "1" ] || [ ! -f "$AGENT" ] || [ -n "$MTIME_HINT" ]; then
  echo "diagnostic: rebuild trigger = ${MTIME_HINT:-${REBUILD:+REBUILD=$REBUILD}}${REBUILD:+}${MTIME_HINT:+}" | tee -a "$OUT/logs/last-run.log"
  [ -n "$MTIME_HINT" ] || [ "${REBUILD:-0}" = "1" ] || echo "diagnostic: the jar is missing"
  echo "== building :core:shadowJar (this is a convenience, not the judgement) =="
  ( cd "$ROOT" && ./gradlew :core:shadowJar --console=plain -q ) || {
    echo "PENDING-INCONCLUSIVE: cannot build $AGENT" >&2; exit 3; }
  REBUILD_TRIGGERED=1
else
  echo "diagnostic: mtime says fresh (${MTIME_HINT:-no core source is newer than the jar}) - not a judgement" | tee -a "$OUT/logs/last-run.log"
fi
echo "diagnostic: rebuild.triggered=$REBUILD_TRIGGERED (0 means this run judged a product it did not build, which is the only way to prove mtime was not what decided)" | tee -a "$OUT/logs/last-run.log"

mkdir -p "$B/probe" "$OUT/logs"
JAVAC="$JBR/bin/javac"
[ -x "$JAVAC" ] || JAVAC="javac"
"$JAVAC" -nowarn -d "$B/probe" -cp "$AGENT" src/pending/*.java 2> "$OUT/logs/probe-javac.log" || {
  echo "PENDING-FAIL: probe does not compile (see $OUT/logs/probe-javac.log)" >&2; exit 3; }

# ---- judgement: the product the JVM really loads, by its stamp ----
TESTS_CLASSES="$ROOT/tests/build/classes/java/main"
[ -f "$TESTS_CLASSES/AgentFreshness.class" ] || {
  echo "== building :tests:compileJava (the judgement itself lives in tests/src) =="
  ( cd "$ROOT" && ./gradlew :tests:compileJava --console=plain -q ) || {
    echo "PENDING-INCONCLUSIVE: cannot compile the judgement" >&2; exit 3; }
}
"$JAVAC" -nowarn -d "$B/probe" -cp "$TESTS_CLASSES:$AGENT" "$ROOT/tests/src/CarrierStampGate.java" \
  2> "$OUT/logs/stampgate-javac.log" || {
  echo "PENDING-INCONCLUSIVE: the stamp gate helper does not compile (see $OUT/logs/stampgate-javac.log)" >&2; exit 3; }
# AgentFreshness reads attribute tables, so the judgement needs ASM on its own classpath.
ASM="$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches" -name 'asm-9*.jar' 2>/dev/null | grep -v sources | head -1)"
[ -n "$ASM" ] || { echo "PENDING-INCONCLUSIVE: no asm-9*.jar in the Gradle cache" >&2; exit 3; }
STAMP_LOG="$OUT/logs/stamp-gate.log"
"$JBR/bin/java" -javaagent:"$AGENT" -cp "$B/probe:$TESTS_CLASSES:$AGENT:$ASM" CarrierStampGate preflight pending-lifecycle > "$STAMP_LOG" 2>&1
STAMP_RC=$?
read_gate() { sed -n "s/^OBS preflight\.gate\.$1 = //p" "$STAMP_LOG" | tail -1; }
STAMP_VERDICT="$(read_gate verdict)"
STAMP_VIA="$(read_gate via)"
echo "checkout.head=$(git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo unknown)"
echo "stamp.git.sha=$(read_gate 'reading.stamp\.git\.sha')"
echo "stamp.sources.fingerprint=$(read_gate 'reading.stamp\.sources\.fingerprint')"
echo "stamp.via=${STAMP_VIA:-none} product=$(read_gate product)"
echo "stamp.verdict=${STAMP_VERDICT:-unknown} reason=$(read_gate reason)"
# Only FRESH may proceed. STALE and INCONCLUSIVE both refuse, and they refuse for different reasons on purpose:
# "the product is not these sources" is a rebuild; "I cannot tell which product was loaded" is not.
case "${STAMP_VERDICT:-}" in
  FRESH) ;;
  STALE)
    echo "PENDING-STALE: the loaded product is not the output of this workspace: $(read_gate reason)" >&2
    echo "VERDICT INCONCLUSIVE"
    exit 3 ;;
  *)
    echo "PENDING-INCONCLUSIVE: the loaded product could not be identified: $(read_gate reason)" >&2
    echo "VERDICT INCONCLUSIVE"
    exit 3 ;;
esac

MODE_LINES="$(sed -n 's/^MODE //p' <<< "$("$JBR/bin/java" -cp "$B/probe:$AGENT" pending.PendingLifecycleProbe --list-modes)")"
if [ -z "$MODE_LINES" ]; then
  echo "PENDING-FAIL: the probe listed no rows" >&2
  exit 3
fi

if [ "$ONLY" = "__list__" ]; then
  printf '%s\n' "$MODE_LINES"
  exit 0
fi

# The script's own list must match the probe's: a typo or a renamed row otherwise turns into a quietly skipped
# experiment instead of a failure.
SCRIPT_MODES="indirect-graph weakkey-map-cleanup ttl-expired ttl-live-control redefine-failed re-registration concurrent-terminal dual-loader supersede-multifield supersede-chain supersede-reason-precedence supersede-not-applied supersede-race no-registration-control unrelated-loader-control"
PROBE_MODES="$(printf '%s\n' "$MODE_LINES" | awk '{print $1}' | sort | tr '\n' ' ' | sed 's/ $//')"
if [ "$PROBE_MODES" != "$(printf '%s\n' $SCRIPT_MODES | sort | tr '\n' ' ' | sed 's/ $//')" ]; then
  echo "PENDING-FAIL: probe rows and script rows disagree" >&2
  echo "  probe : $PROBE_MODES" >&2
  exit 1
fi

if [ -n "$ONLY" ]; then
  found=0
  for m in $SCRIPT_MODES; do [ "$m" = "$ONLY" ] && found=1; done
  if [ "$found" -eq 0 ]; then
    echo "unknown row '$ONLY' (known: $SCRIPT_MODES)" >&2
    exit 2
  fi
  SCRIPT_MODES="$ONLY"
fi

JVM=(-XX:+IgnoreUnrecognizedVMOptions
  --add-exports java.base/jdk.internal.misc=ALL-UNNAMED
  --add-opens java.base/jdk.internal.misc=ALL-UNNAMED
  --add-exports java.base/jdk.internal.ref=ALL-UNNAMED
  --add-opens java.base/jdk.internal.ref=ALL-UNNAMED
  --add-exports java.base/jdk.internal.loader=ALL-UNNAMED
  --add-opens java.base/jdk.internal.loader=ALL-UNNAMED
  -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8)

# An unknown row must be INCONCLUSIVE with a non-zero exit, never silently mapped onto a working experiment.
self_check_unknown_row() {
  local log="$OUT/logs/selfcheck-unknown-row.log"
  "$JBR/bin/java" "${JVM[@]}" -cp "$B/probe:$AGENT" pending.PendingLifecycleProbe definitely-not-a-row "$B/work" \
    > "$log" 2>&1
  local rc=$?
  local verdict; verdict=$(sed -n 's/^OBS .*VERDICT = //p' "$log" | tail -1)
  echo "  unknown row: verdict=${verdict:-<none>} rc=$rc (expect INCONCLUSIVE / 2)"
  [ "$verdict" = "INCONCLUSIVE" ] && [ "$rc" = "2" ]
}

if [ -z "$ONLY" ]; then
  echo "########## self-check ##########"
  self_check_unknown_row || { echo "PENDING-FAIL: unknown row was not INCONCLUSIVE" >&2; exit 1; }
fi

printf '%-26s %-9s %-12s %-8s %-9s %-9s %s\n' row declared observed matches gc-wait checks/fails verdict
: > "$OUT/summary.tsv"

worst=0
rows=0
for mode in $SCRIPT_MODES; do
  log="$OUT/logs/$mode.log"
  # Each row gets its own working directory: a leftover fixture from another row must never be readable here.
  rm -rf "$B/work-$mode"
  mkdir -p "$B/work-$mode"
  start=$(date +%s)
  timeout "$TIMEOUT" "$JBR/bin/java" "${JVM[@]}" -cp "$B/probe:$AGENT" pending.PendingLifecycleProbe "$mode" \
    "$B/work-$mode" > "$log" 2>&1
  rc=$?
  secs=$(( $(date +%s) - start ))
  obs() { sed -n "s/^OBS ${mode}\.$1 = //p" "$log" | tail -1; }
  declared="$(obs declared)"; observed="$(obs VERDICT)"; matches="$(obs verdictMatchesDeclaration)"
  checks="$(obs checks)"; fails="$(obs failures)"
  gcMs="$(obs 'gc\.waitedMs')"; [ -z "$gcMs" ] && gcMs="$(obs 'dual\.gcWaitedMs')"
  case "$rc" in
    0) verdict="OK" ;;
    1) verdict="MISMATCH" ;;
    2) verdict="INCONCLUSIVE" ;;
    124) verdict="TIMEOUT"; observed="TIMEOUT" ;;
    126|127) verdict="HARNESS($rc)" ;;
    *) verdict="CRASH($rc)" ;;
  esac
  [ -f "$OUT/logs/$mode.hs_err" ] && verdict="VM_FATAL"
  printf '%-26s %-9s %-12s %-8s %-9s %-9s %s\n' "$mode" "${declared:--}" "${observed:--}" "${matches:--}" \
    "${gcMs:--}ms" "${checks:--}/${fails:--}" "$verdict"
  printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$mode" "${declared:--}" "${observed:--}" "${matches:--}" \
    "${secs}s" "${checks:--}" "${fails:--}" "$verdict" >> "$OUT/summary.tsv"
  rows=$((rows + 1))
  case "$verdict" in
    OK) ;;
    INCONCLUSIVE) [ "$worst" -eq 0 ] && worst=3 ;;
    *) worst=1 ;;
  esac
done

echo
echo "rows=$rows worst=$worst logs=$OUT/logs"
case "$worst" in
  0) echo "PENDING-LIFECYCLE OK (every row matched its declaration)" ;;
  1) echo "PENDING-LIFECYCLE FAILED (a row disagreed with its declaration)" ;;
  *) echo "PENDING-LIFECYCLE INCONCLUSIVE (a precondition was not met; not a pass, not a leak)" ;;
esac
if [ "$STRICT" -eq 1 ] && [ "$worst" -ne 0 ]; then
  exit "$worst"
fi
exit "$worst"
