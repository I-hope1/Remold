#!/usr/bin/env bash
# MX-X02: does a changed @At injection point actually move the handler on a mixin hot swap?
#
#   bash tests/adversarial/mixin-at/run.sh --strict
#   bash tests/adversarial/mixin-at/run.sh --list-modes
#   bash tests/adversarial/mixin-at/run.sh --only at-changed-body-same
#
# One child JVM per row. The row's own class directory is first on that JVM's classpath and is also the root the
# Mixin host service (src/mxat/TestMixinService.java) serves resources from, so each row weaves a target nobody else
# touched. Weaving goes through the production entry (remold.mixin.MixinReWeaver.reweave) and the result is applied
# with Instrumentation.redefineClasses - the same two steps the production hot swap performs.
set -uo pipefail
cd "$(dirname "$0")"
HERE="$PWD"; ROOT="$(cd ../../.. && pwd)"
OUT="$HERE/results"; B="$HERE/b"
JBR="${JBR_HOME:-/opt/idea/jbr}"
STRICT=0; ONLY=""
while [ $# -gt 0 ]; do
  case "$1" in
    --strict) STRICT=1; shift;;
    --only) ONLY="${2:?}"; shift 2;;
    --list-modes) ONLY="__list__"; shift;;
    *) echo "unknown argument: $1" >&2; exit 2;;
  esac
done
[ -x "$JBR/bin/java" ] || { echo "MX3-SKIP: no JBR at $JBR" >&2; exit 3; }

# The production re-weave entry lives in plugin-mixin; the agent classes come from :tests. Both are built here rather
# than assumed, and the freshness of the build output is checked so a stale tree cannot produce a stale verdict.
need_build=0
[ -d "$ROOT/tests/build/classes/java/main" ] || need_build=1
[ -d "$ROOT/plugin-mixin/build/classes/java/main" ] || need_build=1
[ -d "$ROOT/core/build/classes/java/main" ] || need_build=1
[ -n "$(find "$ROOT/core/src" "$ROOT/plugin-mixin/src" "$ROOT/tests/src" -name '*.java' \
        -newer "$ROOT/plugin-mixin/build/classes/java/main/remold/mixin/MixinReWeaver.class" -print -quit 2>/dev/null)" ] && need_build=1
if [ "$need_build" = "1" ]; then
  echo "== building :plugin-mixin:classes :tests:compileJava =="
  ( cd "$ROOT" && ./gradlew :core:classes :api:jar :plugin-mixin:classes :tests:compileJava --console=plain -q ) || {
    echo "MX3-INCONCLUSIVE: cannot build the classes under test" >&2; exit 3; }
fi

SEP=":"; EXE=""
mkdir -p "$B/probe" "$B/agent" "$B/fx" "$B/res-base/mxat" "$OUT/logs"

# ---- classpath: the classes under test + Mixin + its dependencies (asm-commons is needed by MixinTransformer itself)
# the production re-weaver reaches core classes (RemoldAgent, BytecodeTransformerBridge), so core/api output is
# part of the classpath under test
CP="$ROOT/tests/build/classes/java/main:$ROOT/plugin-mixin/build/classes/java/main:$ROOT/core/build/classes/java/main:$ROOT/api/build/classes/java/main"
C="${GRADLE_USER_HOME:-$HOME/.gradle}/caches"
for pat in mixin-0.8.5.jar asm-9*.jar asm-tree-9*.jar asm-util-9*.jar asm-analysis-9*.jar asm-commons-9*.jar \
           gson-*.jar log4j-api-*.jar guava-*.jar; do
  j="$(find "$C" -name "$pat" 2>/dev/null | grep -v sources | head -1)"
  [ -n "$j" ] && CP="$CP:$j"
done
echo "$CP" > "$OUT/logs/classpath.txt"
for required in mixin-0.8.5.jar asm-commons-9; do
  case "$CP" in *"$required"*) ;; *) echo "MX3-INCONCLUSIVE: missing dependency $required" >&2; exit 3;; esac
done

# ---- the carrier's own premain agent (Instrumentation only)
if [ ! -f "$B/agent.jar" ] || [ -n "$(find src -name '*.java' -newer "$B/agent.jar" -print -quit 2>/dev/null)" ]; then
  "$JBR/bin/javac" -proc:none -nowarn -d "$B/agent" -cp "$CP" src/mxat/AgentMain.java 2>"$OUT/logs/agent-javac.log" || {
    echo "MX3-INCONCLUSIVE: cannot compile the carrier agent" >&2; exit 3; }
  JAR=""
  for cand in "${JAR_TOOL:-}" "$(dirname "$JBR")/bin/jar" /home/ubuntu/.jdks/ms-25.0.4.1/bin/jar \
              "$(command -v jar 2>/dev/null || true)"; do
    [ -n "$cand" ] && [ -x "$cand" ] && { JAR="$cand"; break; }
  done
  [ -n "$JAR" ] || { echo "MX3-INCONCLUSIVE: no jar tool (set JAR_TOOL)" >&2; exit 3; }
  printf 'Premain-Class: mxat.AgentMain\nCan-Redefine-Classes: true\nCan-Retransform-Classes: true\n' > "$B/agent-manifest.txt"
  "$JAR" cfm "$B/agent.jar" "$B/agent-manifest.txt" -C "$B/agent" mxat/AgentMain.class
fi

# ---- the probe, plus the Mixin host service it registers through META-INF/services
"$JBR/bin/javac" -proc:none -nowarn -d "$B/probe" -cp "$CP" src/*.java src/mxat/*.java 2>"$OUT/logs/probe-javac.log" || {
  echo "MX3-INCONCLUSIVE: probe does not compile (see results/logs/probe-javac.log)" >&2; exit 3; }
mkdir -p "$B/probe/META-INF/services"
printf 'mxat.TestMixinService\n' > "$B/probe/META-INF/services/org.spongepowered.asm.service.IMixinService"
printf 'mxat.TestGlobalPropertyService\n' > "$B/probe/META-INF/services/org.spongepowered.asm.service.IGlobalPropertyService"

# ---- fixtures: same target body in both versions unless the control asks for a body change
for v in v1 v2; do
  rm -rf "$B/fx/$v"; mkdir -p "$B/fx/$v"
  "$JBR/bin/javac" -proc:none -nowarn --release 13 -d "$B/fx/$v" -cp "$CP" $(find "src/fixture/$v" -name '*.java') 2>"$OUT/logs/fixture-$v.log" || {
    echo "MX3-INCONCLUSIVE: fixtures do not compile (see results/logs/fixture-$v.log)" >&2; exit 3; }
done
cp b/res-base-mixins.json "$B/res-base/mxat.mixins.json" 2>/dev/null || true
# minVersion is mandatory: without it Mixin refuses the config with "does not specify minVersion property" (measured),
# and the refusal is silent unless the shim's console logger is on.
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

MODES="host-service at-changed-body-same body-changed-at-same no-hotswap no-mixin-control"
PROBE="$("$JBR/bin/java" -cp "$B/probe:$CP" MixinAtProbe --list-modes | awk '{print $2}' | tr '\n' ' ')"
[ "$(printf '%s\n' $PROBE | tr ' ' '\n' | sort | tr '\n' ' ')" = "$(printf '%s\n' $MODES | tr ' ' '\n' | sort | tr '\n' ' ')" ] || {
  echo "MX3-FAIL: probe rows and script rows disagree: [$PROBE]" >&2; exit 1; }
[ "$ONLY" = "__list__" ] && { printf '%s\n' $MODES; exit 0; }
[ -n "$ONLY" ] && MODES="$ONLY"

JVM_ARGS=(-XX:+AllowEnhancedClassRedefinition
          -javaagent:"$B/agent.jar"
          -XX:ErrorFile="$OUT/logs/hs_err_%p.log"
          -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8
          -Dmxat.fixtures="$B/fx")

printf '%-24s %-13s %-13s %s\n' row declared observed verdict
worst=0
for mode in $MODES; do
  row="$B/rows/$mode"
  rm -rf "$row"; mkdir -p "$row/mxat/app" "$row/mxat/mixin"
  cp -r "$B/fx/v1/." "$row/" 2>/dev/null
  if [ "$mode" != "no-mixin-control" ]; then cp "$B/res-base/mxat.mixins.json" "$row/"; fi
  log="$OUT/logs/$mode.log"
  timeout 180 "$JBR/bin/java" "${JVM_ARGS[@]}" -Dmxat.resources="$row" -cp "$row:$B/probe:$CP" \
    MixinAtProbe "$mode" > "$log" 2>&1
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
  printf '%-24s %-13s %-13s %s\n' "$mode" "${declared:--}" "${observed:--}" "$result"
  case "$result" in
    OK\(matched\)) ;;
    *) [ "$worst" -eq 0 ] && worst=1;;
  esac
done

echo
if [ "$worst" -eq 0 ]; then
  echo "MIXIN-AT OK (real Mixin weave through the production re-weaver; see results/logs/*.log for traces)"
else
  echo "MIXIN-AT FAILED"
fi
[ "$STRICT" -eq 1 ] && [ "$worst" -ne 0 ] && exit "$worst"
exit "$worst"
