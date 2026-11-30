#!/usr/bin/env bash
# Build the PH-X08 serialization triage probe.
#
#   bash tests/adversarial/serialization-triage/build.sh
#
# Compiles, with no Gradle and no network:
#   1. the production engine (api/src + core/src) straight from this checkout into b/prod, so the "remold"
#      road runs the bytes of the commit under test (not a stale build/libs jar),
#   2. three fixture directories that are NEVER on the same classpath:
#        fix1   what the running JVM loads (v1 shape),
#        fix2   only its .class files are read, to be handed to redefineClasses (v2 shape, one added field),
#        fix2d  the same for the unrelated-class control,
#   3. the probe plus the minimal premain agent (b/agent.jar) that only supplies Instrumentation.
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
mkdir -p "$B/prod" "$B/probe" "$B/logs" "$B/fix1" "$B/fix2" "$B/fix2d"
printf '%s' "$ASM" > "$B/asm.cp"

echo "== production engine (api/src + core/src from $ROOT) =="
# shellcheck disable=SC2046
"$JAVAC" -nowarn -d "$B/prod" \
  --add-exports java.base/jdk.internal.misc=ALL-UNNAMED \
  --add-exports java.base/jdk.internal.ref=ALL-UNNAMED \
  --add-exports java.base/jdk.internal.vm=ALL-UNNAMED \
  --add-exports java.base/jdk.internal.loader=ALL-UNNAMED \
  -cp "$ASM" \
  $(find "$ROOT/api/src" "$ROOT/core/src" -name '*.java') 2> "$B/logs/engine-compile.log" || {
    echo "engine compile FAILED (see $B/logs/engine-compile.log)" >&2
    tail -20 "$B/logs/engine-compile.log" >&2
    exit 1
  }
echo "   engine classes: $(find "$B/prod" -name '*.class' | wc -l)"

echo "== fixtures (fix1 on the runtime classpath; fix2/fix2d only supply bytes) =="
for pair in fix1:src/fix1 fix2:src/fix2 fix2d:src/fix2d; do
  dir="${pair%%:*}"; src="${pair#*:}"
  # shellcheck disable=SC2046
  "$JAVAC" -nowarn -d "$B/$dir" $(find "$src" -name '*.java')
  echo "   $dir: $(find "$B/$dir" -name '*.class' | wc -l) classes"
done

echo "== probe + agent =="
# shellcheck disable=SC2046
"$JAVAC" -nowarn -cp "$B/prod$SEP$ASM$SEP$B/fix1" -d "$B/probe" \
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

echo "== fixture shapes (javap) =="
JAVAP=""
for cand in "$(dirname "$JAR")/javap$EXE" "$(command -v javap 2>/dev/null || true)"; do
  if [ -n "$cand" ] && [ -x "$cand" ]; then JAVAP="$cand"; break; fi
done
if [ -n "$JAVAP" ]; then
  for pair in "fix1/so/Tick.class:Tick v1" "fix2/so/Tick.class:Tick v2" \
              "fix1/so/NoUid.class:NoUid v1" "fix2/so/NoUid.class:NoUid v2"; do
    file="${pair%%:*}"; label="${pair##*:}"
    echo "-- $label"
    "$JAVAP" -p "$B/$file" 2>/dev/null | grep -E '^  (public|private|protected|java|static)' | sed 's/^/     /' || true
  done
else
  echo "   (javap not found; skipping the fixture shape listing)"
fi

echo "build ok: $B (javac: $("$JBR_HOME/bin/java$EXE" -version 2>&1 | head -1))"
