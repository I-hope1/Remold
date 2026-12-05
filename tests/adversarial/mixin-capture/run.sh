#!/usr/bin/env bash
# MX-INV-3 / second batch: after one round is refused, does the SAME JVM and the SAME Mixin session still apply a
# genuinely different, legal candidate?
#
#   bash tests/adversarial/mixin-capture/run.sh --strict
#   bash tests/adversarial/mixin-capture/run.sh --list-modes
#   bash tests/adversarial/mixin-capture/run.sh --only reject-then-legal
#
# One child JVM per row, and inside a row everything happens in one JVM: the Mixin host service is booted once, the
# transformer is installed once, and the three groups (legal / refused / recovered) are separate capture rounds on the
# production entry `MixinHotSwap.handleIfMixin`. The real Remold agent is attached so the production redefinition path
# (`RemoldAgent.redefineDynamic` -> `MixinReWeaver.reweave` -> synthetic-class gate) is the code that runs.
set -uo pipefail
cd "$(dirname "$0")"
HERE="$PWD"; ROOT="$(cd ../../.. && pwd)"
OUT="$HERE/results"; B="$HERE/b"
JBR="${JBR_HOME:-/opt/idea/jbr}"
SHIM="$(cd ../mixin-at/src/mxat 2>/dev/null && pwd)"
STRICT=0; ONLY=""
while [ $# -gt 0 ]; do
  case "$1" in
    --strict) STRICT=1; shift;;
    --only) ONLY="${2:?}"; shift 2;;
    --list-modes) ONLY="__list__"; shift;;
    *) echo "unknown argument: $1" >&2; exit 2;;
  esac
done
[ -x "$JBR/bin/java" ] || { echo "INV3B-SKIP: no JBR at $JBR" >&2; exit 3; }
[ -n "$SHIM" ] && [ -d "$SHIM" ] || { echo "INV3B-INCONCLUSIVE: the mixin-at host service is missing" >&2; exit 3; }

mkdir -p "$B/probe" "$B/fx" "$B/res-base" "$OUT/logs"

# ---- build the classes under test when they are older than their sources.
# This is a BUILD TRIGGER, not a verdict: mtime only decides when to rebuild and concludes nothing.
# Whether the bytes this JVM really loaded are this tree's output is decided by the product's own
# build stamp inside the row JVM (the gate below) and re-checked per row in the probe.
need_build=0
for pair in "core/src:core/build/classes/java/main" "plugin-mixin/src:plugin-mixin/build/classes/java/main" \
            "tests/src:tests/build/classes/java/main"; do
  src="$ROOT/${pair%%:*}"; out="$ROOT/${pair##*:}"
  [ -d "$out" ] || { need_build=1; continue; }
  newest="$(find "$src" -name '*.java' -newer "$out" -print -quit 2>/dev/null)"
  [ -n "$newest" ] && need_build=1
done
[ -f "$ROOT/core/build/libs/remold-agent.jar" ] || need_build=1
if [ "$need_build" = "1" ]; then
  echo "== building :core:shadowJar :plugin-mixin:classes :tests:compileJava =="
  ( cd "$ROOT" && ./gradlew :core:shadowJar :plugin-mixin:classes :tests:compileJava --console=plain -q ) || {
    echo "INV3B-INCONCLUSIVE: cannot build the classes under test" >&2; exit 3; }
fi

# ---- the row must run this round's artefacts; otherwise the verdict is INCONCLUSIVE, never PASS (AF-X01's lesson)
AGENT_JAR="$ROOT/core/build/libs/remold-agent.jar"
# The agent jar is judged by its own build stamp, read from the product the row JVM actually loaded - not from a
# source directory and not from the expected build path (see `gate()` in the probe, and gate-control.sh, which proves
# the difference with three reverse controls). The gate runs twice: once here as a pre-flight, once inside each row
# JVM, so a row whose own classpath resolved a different product cannot produce a verdict either.
[ -f "$AGENT_JAR" ] || { echo "INV3B-INCONCLUSIVE: missing agent jar $AGENT_JAR" >&2; exit 3; }
JAR_SHA="$(sha256sum "$AGENT_JAR" | cut -d' ' -f1)"
# plugin-mixin and tests are compiled separately from the agent jar, so each is checked against its own sources;
# comparing them to the jar would fail on a tree that is perfectly fresh.
# sentinels, not directories: a directory's mtime does not move when a file inside it is rewritten
for pair in "plugin-mixin/src:plugin-mixin/build/classes/java/main/remold/mixin/MixinReWeaver.class" \
            "tests/src:tests/build/classes/java/main/remold/RemoldAgent.class"; do
  src="$ROOT/${pair%%:*}"; out="$ROOT/${pair##*:}"
  [ -f "$out" ] || continue
  stale="$(find "$src" -name '*.java' -newer "$out" -print -quit 2>/dev/null)"
  [ -z "$stale" ] || { echo "INV3B-INCONCLUSIVE: $stale is newer than $out" >&2; exit 3; }
done
# ---- classpath: classes under test + Mixin + its dependencies
CP="$ROOT/tests/build/classes/java/main:$ROOT/plugin-mixin/build/classes/java/main:$ROOT/core/build/classes/java/main:$ROOT/api/build/classes/java/main"
C="${GRADLE_USER_HOME:-$HOME/.gradle}/caches"
for pat in mixin-0.8.5.jar asm-9*.jar asm-tree-9*.jar asm-util-9*.jar asm-analysis-9*.jar asm-commons-9*.jar \
           gson-*.jar log4j-api-*.jar guava-*.jar; do
  j="$(find "$C" -name "$pat" 2>/dev/null | grep -v sources | head -1)"
  [ -n "$j" ] && CP="$CP:$j"
done
echo "$CP" > "$OUT/logs/classpath.txt"

# ---- candidates (a = baseline, reject = field-table change, c = same shape, new body) and their host
# the mixin compiles against the host, so the host candidates go first
for v in v1 reject c; do
  rm -rf "$B/fx/$v"; mkdir -p "$B/fx/$v"
  "$JBR/bin/javac" -proc:none -nowarn --release 13 -d "$B/fx/$v" -cp "$CP" $(find "src/fixture/$v" -name '*.java') \
    2>"$OUT/logs/fixture-$v.log" || {
    echo "INV3B-INCONCLUSIVE: fixture $v does not compile" >&2; exit 3; }
done
# The batch-outside reader compiles against the baseline host: it must reference the member the refused candidate
# deletes, and it must live inside the row root (see the fixture's Javadoc for why the probe's own call site cannot).
rm -rf "$B/fx/reader"; mkdir -p "$B/fx/reader"
"$JBR/bin/javac" -proc:none -nowarn --release 13 -d "$B/fx/reader" -cp "$CP:$B/fx/v1" \
  $(find "src/fixture/reader" -name '*.java') 2>"$OUT/logs/fixture-reader.log" || {
  echo "INV3B-INCONCLUSIVE: the batch-outside reader does not compile" >&2; exit 3; }
for v in mixin mixin2; do
rm -rf "$B/fx/$v"; mkdir -p "$B/fx/$v"
"$JBR/bin/javac" -proc:none -nowarn --release 13 -d "$B/fx/$v" -cp "$CP:$B/fx/v1" \
  $(find "src/fixture/$v" -name '*.java') 2>"$OUT/logs/fixture-$v.log" || {
  echo "INV3B-INCONCLUSIVE: the $v fixture does not compile" >&2; exit 3; }
done
cat > "$B/res-base/mxat.mixins.json" <<'JSON'
{
  "required": true,
  "minVersion": "0.8",
  "package": "mxat.mixin",
  "compatibilityLevel": "JAVA_13",
  "mixins": ["TargetMixin"],
  "injectors": { "defaultRequire": 1 }
}
JSON

# ---- probe + the reused host service (compiled here, never modified in place)
"$JBR/bin/javac" -proc:none -nowarn -d "$B/probe" -cp "$CP:$B/fx/v1" src/*.java "$SHIM"/*.java \
  2>"$OUT/logs/probe-javac.log" || {
  echo "INV3B-INCONCLUSIVE: probe does not compile (see results/logs/probe-javac.log)" >&2; exit 3; }
mkdir -p "$B/probe/META-INF/services"
printf 'mxat.TestMixinService\n' > "$B/probe/META-INF/services/org.spongepowered.asm.service.IMixinService"
printf 'mxat.TestGlobalPropertyService\n' > "$B/probe/META-INF/services/org.spongepowered.asm.service.IGlobalPropertyService"

# Pre-flight stamp gate: judge the loaded product once and refuse the round when it cannot be named.
gate_log="$OUT/logs/gate.log"
timeout 120 "$JBR/bin/java" -javaagent:"$AGENT_JAR" -cp "$B/probe:$CP" \
  MixinCaptureProbe --gate-only preflight > "$gate_log" 2>&1
gate_rc=$?
gate_verdict="$(sed -n 's/^OBS preflight\.gate\.verdict = //p' "$gate_log" | tail -1)"
gate_reason="$(sed -n 's/^OBS preflight\.gate\.reason = //p' "$gate_log" | tail -1)"
gate_via="$(sed -n 's/^OBS preflight\.gate\.via = //p' "$gate_log" | tail -1)"
case "$gate_rc" in
  0) ;;
  124) echo "INV3B-INCONCLUSIVE: the freshness gate timed out (see results/logs/gate.log)" >&2; exit 3;;
  126|127) echo "INV3B-INCONCLUSIVE: the freshness gate could not start (exit $gate_rc)" >&2; exit 3;;
  *) echo "INV3B-INCONCLUSIVE: loaded product is ${gate_verdict:-unknown} via ${gate_via:-unknown} (${gate_reason:-no reason}); refusing to judge bytes nobody can name" >&2; exit 3;;
esac
echo "artefacts: agent.jar sha256=${JAR_SHA:0:16} stamp=${gate_verdict} via=${gate_via}"

MODES="legal-baseline reject-only reject-then-legal capture-lifecycle"
PROBE="$("$JBR/bin/java" -cp "$B/probe:$CP" MixinCaptureProbe --list-modes | awk '{print $2}' | tr '\n' ' ')"
[ "$(printf '%s\n' $PROBE | tr ' ' '\n' | sort | tr '\n' ' ')" = "$(printf '%s\n' $MODES | tr ' ' '\n' | sort | tr '\n' ' ')" ] || {
  echo "INV3B-FAIL: probe rows and script rows disagree: [$PROBE]" >&2; exit 1; }
[ "$ONLY" = "__list__" ] && { printf '%s\n' $MODES; exit 0; }
[ -n "$ONLY" ] && MODES="$ONLY"

JVM_ARGS=(-XX:+AllowEnhancedClassRedefinition
          -javaagent:"$AGENT_JAR"
          -XX:ErrorFile="$OUT/logs/hs_err_%p.log"
          -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8
          -Dmxat.fixtures="$B/fx")

printf '%-20s %-10s %-13s %s\n' row declared observed verdict
worst=0
for mode in $MODES; do
  row="$B/rows/$mode"
  rm -rf "$row"; mkdir -p "$row/mxat/app" "$row/mxat/mixin"
  cp "$B/fx/v1/mxat/app/Target.class" "$row/mxat/app/"
  cp "$B/fx/reader/mxat/app/OutsideReader.class" "$row/mxat/app/"
  cp "$B/fx/mixin/mxat/mixin/"*.class "$row/mxat/mixin/"
  cp "$B/res-base/mxat.mixins.json" "$row/"
  log="$OUT/logs/$mode.log"
  timeout 240 "$JBR/bin/java" "${JVM_ARGS[@]}" -Dmxat.resources="$row" -cp "$row:$B/probe:$CP" \
    MixinCaptureProbe "$mode" > "$log" 2>&1
  rc=$?
  declared=$(sed -n "s/^OBS $mode\.declared = //p" "$log" | tail -1)
  observed=$(sed -n "s/^OBS $mode\.VERDICT = //p" "$log" | tail -1)
  case "$rc" in
    0) result="OK";;
    1) result="MISMATCH";;
    2) result="INCONCLUSIVE";;
    124) result="TIMEOUT"; observed="TIMEOUT";;
    126|127) result="HARNESS($rc)";;
    *) result="CRASH($rc)";;
  esac
  match=$(sed -n "s/^OBS $mode\.verdictMatchesDeclaration = //p" "$log" | tail -1)
  [ "$match" = "true" ] && result="$result(matched)" || result="$result(UNMATCHED)"
  printf '%-20s %-10s %-13s %s\n' "$mode" "${declared:--}" "${observed:--}" "$result"
  case "$result" in
    OK\(matched\)) ;;
    *) [ "$worst" -eq 0 ] && worst=1;;
  esac
done

echo
if [ "$worst" -eq 0 ]; then
  echo "MIXIN-CAPTURE OK (same session: refused round applied nothing, later different candidate applied)"
else
  echo "MIXIN-CAPTURE FAILED"
fi
[ "$STRICT" -eq 1 ] && [ "$worst" -ne 0 ] && exit "$worst"
exit "$worst"
