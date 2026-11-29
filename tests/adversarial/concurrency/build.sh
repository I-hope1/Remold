#!/usr/bin/env bash
# Build the T03 concurrency / GC / serialization adversarial probe.
#
# Compiles, with no Gradle and no network:
#   1. the production engine (api/src + core/src) straight from this checkout into b/prod,
#   2. every fixture version (cg.*) into b/<version>/,
#   3. the probe itself into b/probe/ + a minimal b/agent.jar.
#
# The engine classes come from source (not from a stale build/libs jar) so the probe always runs the
# bytes of the commit under test. ASM jars are located through $ASM_JARS, _libs/, or the Gradle cache.
set -euo pipefail
cd "$(dirname "$0")"

JBR_HOME="${JBR_HOME:-/opt/idea/jbr}"
ROOT="$(cd ../../.. && pwd)"
B=b

EXE=""
SEP=":"
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) EXE=".exe"; SEP=";";;
esac

JAVAC="$JBR_HOME/bin/javac$EXE"
[ -x "$JAVAC" ] || {
  echo "missing $JAVAC (set JBR_HOME to a JDK/JBR that ships javac)" >&2
  exit 1
}

# ---- ASM (the engine's only third-party dependency) ----
ASM=""
if [ -n "${ASM_JARS:-}" ]; then
  ASM="$ASM_JARS"
else
  COMMON="$(git rev-parse --path-format=absolute --git-common-dir 2>/dev/null || true)"
  MAIN="${COMMON%/.git}"
  for dir in "$ROOT/_libs" "$HOME/.gradle/caches/modules-2/files-2.1/org.ow2.asm" \
             "$ROOT/.gradle-user/caches/modules-2/files-2.1/org.ow2.asm" \
             "${MAIN:-/nonexistent}/.gradle-user/caches/modules-2/files-2.1/org.ow2.asm"; do
    [ -d "$dir" ] || continue
    found="$(find "$dir" -name 'asm-*.jar' 2>/dev/null | sort | tr '\n' "$SEP")"
    if [ -n "$found" ]; then ASM="$found"; break; fi
  done
fi
[ -n "$ASM" ] || {
  echo "missing ASM jars: set ASM_JARS=<dir-or-classpath with asm*.jar> (engine dependency)" >&2
  exit 1
}

rm -rf "$B"
mkdir -p "$B/prod" "$B/probe" "$B/logs" "$B/hot/cg"
printf '%s' "$ASM" > "$B/asm.cp"

echo "== production engine (api/src + core/src from $ROOT) =="
# shellcheck disable=SC2046
"$JAVAC" -nowarn -d "$B/prod" \
  --add-exports java.base/jdk.internal.misc=ALL-UNNAMED \
  --add-exports java.base/jdk.internal.ref=ALL-UNNAMED \
  --add-exports java.base/jdk.internal.vm=ALL-UNNAMED \
  --add-exports java.base/jdk.internal.loader=ALL-UNNAMED \
  --add-exports java.base/sun.nio.ch=ALL-UNNAMED \
  -cp "$ASM" \
  $(find "$ROOT/api/src" "$ROOT/core/src" -name '*.java') 2> "$B/logs/engine-compile.log" || {
    echo "engine compile FAILED (see $B/logs/engine-compile.log)" >&2
    tail -20 "$B/logs/engine-compile.log" >&2
    exit 1
  }
echo "   engine classes: $(find "$B/prod" -name '*.class' | wc -l)"

echo "== fixtures =="
compile_version() { # <version> [extra classpath]
  local v="$1" cp="${2:-}"
  mkdir -p "$B/$v"
  # shellcheck disable=SC2046
  "$JAVAC" -nowarn ${cp:+-cp "$cp"} -d "$B/$v" $(find "src/$v" -name '*.java')
  echo "   $v: $(find "$B/$v" -name '*.class' | wc -l) classes"
}
# v1 first: every later version and the probe are compiled against it where a class is shared.
compile_version v1 "$B/prod"
compile_version v2 "$B/prod$SEP$B/v1"
compile_version append2 "$B/prod$SEP$B/v1"

echo "== probe + agent =="
# shellcheck disable=SC2046
"$JAVAC" -nowarn --add-exports java.base/jdk.internal.misc=ALL-UNNAMED \
  -cp "$B/prod$SEP$ASM$SEP$B/v1" -d "$B/probe" \
  $(find src/probe -name '*.java')

JAR=""
for cand in "${JAR_TOOL:-}" "$JBR_HOME/bin/jar$EXE" \
            "/home/ubuntu/.jdks/ms-25.0.4.1/bin/jar" \
            "$(command -v jar 2>/dev/null || true)"; do
  if [ -n "$cand" ] && [ -x "$cand" ]; then JAR="$cand"; break; fi
done
[ -n "$JAR" ] || {
  echo "missing jar tool (the JBR SDK ships none); set JAR_TOOL=<full JDK>/bin/jar" >&2
  exit 1
}
cat > "$B/manifest.txt" <<'MANIFEST'
Premain-Class: probe.ProbeAgent
Can-Redefine-Classes: true
Can-Retransform-Classes: true
MANIFEST
"$JAR" cfm "$B/agent.jar" "$B/manifest.txt" -C "$B/probe" probe/ProbeAgent.class

# ---- concurrent-trigger round: the v2 bytes of cg.Gen as a "changed file" on disk ----
cp "$B/v2/cg/Gen.class" "$B/hot/cg/Gen.class"

echo "== field shape of the fixtures =="
JAVAP=""
for cand in "$(dirname "$JAR")/javap$EXE" "$(command -v javap 2>/dev/null || true)"; do
  if [ -n "$cand" ] && [ -x "$cand" ]; then JAVAP="$cand"; break; fi
done
if [ -n "$JAVAP" ]; then
  for pair in "v1/cg/Host.class:Host v1" "v2/cg/Host.class:Host v2" \
              "v1/cg/Kind.class:Kind v1" "v2/cg/Kind.class:Kind v2" \
              "append2/cg/KindAppend.class:KindAppend append" \
              "v1/cg/Gen.class:Gen v1" "v2/cg/Gen.class:Gen v2" \
              "v1/cg/Record.class:Record v1" "v2/cg/Record.class:Record v2" \
              "v1/cg/Safe.class:Safe v1" "v2/cg/Safe.class:Safe v2"; do
    file="${pair%%:*}"; label="${pair##*:}"
    echo "-- $label"
    "$JAVAP" -p "$B/$file" 2>/dev/null | grep -E '^  (public|private|protected)' | sed 's/^/     /' || true
  done
else
  echo "   (javap not found; skipping the fixture shape listing)"
fi

echo "build ok: $B (javac: $("$JBR_HOME/bin/java$EXE" -version 2>&1 | head -1))"
