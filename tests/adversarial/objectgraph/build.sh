#!/usr/bin/env bash
# Build the T02 object-graph / existing-instance oracle probe.
#
# Compiles, with no Gradle and no network:
#   1. the production engine (api/src + core/src) straight from this checkout into b/prod,
#   2. every fixture version (og.*) into b/<version>/,
#   3. the out-of-batch callers and the probe itself into b/probe/ + b/agent.jar.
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
  # The Gradle cache may live in this checkout (restricted HOME fallback) or in the main checkout
  # when this tree is a linked worktree; both are searched before giving up.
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
mkdir -p "$B/prod" "$B/probe" "$B/logs"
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


# ---- wording contract gate: the retired "reset every surviving instance" claim must stay out of the product
# sources, and the measured assignability wording must be present (docs/status.md row "类型改变字段的补值").
wording_gate() {
  local retired="will be reset from the new constructor initializer"
  local current="still assignable to the new type"
  local hits cur
  hits="$(grep -rF "$retired" "$ROOT/core/src" "$ROOT/api/src" 2>/dev/null | wc -l | tr -d ' ')"
  cur="$(grep -rF "$current" "$ROOT/core/src" "$ROOT/api/src" 2>/dev/null | wc -l | tr -d ' ')"
  if [ "$hits" != "0" ]; then
    echo "WORDING GATE FAILED: the retired claim \"$retired\" is back in core/src|api/src ($hits hit(s))" >&2
    grep -rnF "$retired" "$ROOT/core/src" "$ROOT/api/src" | head -5 >&2
    return 1
  fi
  if [ "$cur" = "0" ]; then
    echo "WORDING GATE FAILED: the assignability wording \"$current\" is missing from core/src|api/src" >&2
    return 1
  fi
  echo "   wording gate ok: retired claim absent, assignability wording present ($cur hit(s))"
}

wording_gate || exit 1

echo "== fixtures =="
compile_version() { # <version> [extra classpath]
  local v="$1" cp="${2:-}"
  mkdir -p "$B/$v"
  # shellcheck disable=SC2046
  "$JAVAC" -nowarn ${cp:+-cp "$cp"} -d "$B/$v" $(find "src/$v" -name '*.java')
  echo "   $v: $(find "$B/$v" -name '*.class' | wc -l) classes"
}
# v1 first: every later version and the callers are compiled against it where a class is shared.
compile_version v1
compile_version v2 "$B/v1"
compile_version v3
compile_version add2
compile_version cursorq2
compile_version flaghost2 "$B/v1"
compile_version v1x "$B/v1"
compile_version flagx
compile_version boxed2ann "$B/prod"
compile_version boxed2plain

echo "== probe + out-of-batch callers =="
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

echo "== shape gate (the reader-scan input must be honest) =="
JAVAP=""
for cand in "$(dirname "$JAR")/javap$EXE" "$(command -v javap 2>/dev/null || true)"; do
  if [ -n "$cand" ] && [ -x "$cand" ]; then JAVAP="$cand"; break; fi
done
[ -n "$JAVAP" ] || {
  echo "missing javap; cannot assert the out-of-batch reader shape" >&2
  exit 1
}
"$JAVAP" -p -c "$B/probe/probe/ReaderLegacy.class" > "$B/logs/shape-readerlegacy.txt"
"$JAVAP" -p -c "$B/probe/probe/Reader.class" > "$B/logs/shape-reader.txt"
if ! grep -q 'og/Cursor.legacy' "$B/logs/shape-readerlegacy.txt"; then
  echo "SHAPE GATE FAILED: probe.ReaderLegacy must reference og/Cursor.legacy" >&2
  exit 1
fi
if grep -q 'Cursor.legacy' "$B/logs/shape-reader.txt"; then
  echo "SHAPE GATE FAILED: probe.Reader must not reference the removed field" >&2
  exit 1
fi
echo "   ReaderLegacy references og/Cursor.legacy; Reader does not"

echo "== field shape of the fixtures =="
for pair in "v1/og/Meter.class:Meter v1" "v2/og/Meter.class:Meter v2" \
            "v1/og/Tagged.class:Tagged v1" "v2/og/Tagged.class:Tagged v2" \
            "v1/og/Cursor.class:Cursor v1" "v2/og/Cursor.class:Cursor v2" \
            "cursorq2/og/Cursor.class:Cursor delete+add" \
            "v1/og/Node.class:Node v1" "v2/og/Node.class:Node v2" "v3/og/Node.class:Node v3"; do
  file="${pair%%:*}"; label="${pair##*:}"
  echo "-- $label"
  "$JAVAP" -p "$B/$file" 2>/dev/null | grep -E '^  public|^  private' | sed 's/^/     /' || true
done

echo "build ok: $B (javac: $("$JBR_HOME/bin/java$EXE" -version 2>&1 | head -1))"
