#!/usr/bin/env bash
# Build the T12 runtime-matrix probe (campaign batch O).
#
#   bash tests/adversarial/runtime-matrix/build.sh
#
# Pure javac + jar: the probe drives raw Instrumentation.redefineClasses, so there is no Gradle task and
# no Remold agent JAR involved (the product-path column is a separate, explicitly requested run).
#
# Fixtures are compiled with --release 11 on purpose: the same class files must load on every runtime in
# the matrix (JDK 11 through 25), and major 55 is also what the product emits for legacy targets.
set -euo pipefail
cd "$(dirname "$0")"

ROOT="$(cd ../../.. && pwd)"
# Build JDK resolution (portable): MATRIX_JDK, then the setup-java convention (JAVA_HOME_17_X64 /
# JAVA_HOME_11_X64), then JDK17_HOME / JDK11_HOME, then JAVA_HOME, then javac on PATH. The probe bytecode is
# compiled once for a >= 11 target, so the first candidate with a javac wins; nothing is hardcoded to this host.
resolve_build_jdk() {
  local candidate
  for candidate in "${MATRIX_JDK:-}" "${JAVA_HOME_17_X64:-}" "${JAVA_HOME_11_X64:-}" \
                   "${JDK17_HOME:-}" "${JDK11_HOME:-}" "${JAVA_HOME:-}"; do
    [ -n "$candidate" ] || continue
    [ -x "$candidate/bin/javac" ] && { echo "$candidate"; return 0; }
    [ -x "$candidate/bin/javac.exe" ] && { echo "$candidate"; return 0; }
  done
  candidate=$(command -v javac 2>/dev/null || true)
  [ -n "$candidate" ] && { dirname "$(dirname "$candidate")"; return 0; }
  return 1
}

BUILD_JDK="$(resolve_build_jdk || echo "${MATRIX_JDK:-}")"
B=build
FX="$B/fixtures"

case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) EXE=".exe"; SEP=";";;
  *)                    EXE="";    SEP=":";;
esac

[ -x "$BUILD_JDK/bin/javac$EXE" ] || {
  echo "missing $BUILD_JDK/bin/javac$EXE (set MATRIX_JDK to a JDK >= 11 with javac)" >&2
  exit 1
}

JAVAC=("$BUILD_JDK/bin/javac$EXE" -J-Duser.language=en -J-Duser.country=US -nowarn --release 11)
JAR="${BUILD_JDK}/bin/jar$EXE"

rm -rf "$B"
mkdir -p "$B/probe" "$B/logs" "$FX"

echo "== fixtures: baseline + per-scenario variants (major 55) =="
for variant in v1 v2body v3addfield v4fieldtype v5delmethod v6delfield v7staticfield \
               v8staticfinal v9super v10signature v11lambda v12sigchange enumv1 enumv2 apiv1 apiv2; do
  mkdir -p "$FX/$variant"
  if [ -d "fixtures/$variant/probe" ]; then
    # Variants reference the baseline's Base/OtherBase, so V1 goes on the compile classpath first.
    if [ "$variant" = "v1" ]; then
      "${JAVAC[@]}" -d "$FX/$variant" $(find "fixtures/$variant" -name '*.java')
    else
      "${JAVAC[@]}" -cp "$FX/v1" -d "$FX/$variant" $(find "fixtures/$variant" -name '*.java')
    fi
  fi
done
# The pre-existing constant caller must be compiled against V1 so the constant is inlined in it.
"${JAVAC[@]}" -cp "$FX/v1" -d "$FX/v1" fixtures/v1/probe/matrix/Uses.java

echo "== probe (default package + premain agent) =="
"${JAVAC[@]}" -d "$B/probe" src/matrix/RawAgent.java src/matrix/RawProbe.java
cat > "$B/manifest.txt" <<'MANIFEST'
Premain-Class: matrix.RawAgent
Can-Redefine-Classes: true
Can-Retransform-Classes: true
MANIFEST
"$JAR" --create --file "$B/raw-agent.jar" --manifest "$B/manifest.txt" -C "$B/probe" matrix || {
  echo "cannot package $B/raw-agent.jar with $JAR" >&2
  exit 1
}

echo "build ok: $B (javac: $("$BUILD_JDK/bin/java$EXE" -version 2>&1 | head -1))"
echo "class file major of fixture Host = $(od -An -tu1 -j6 -N2 "$FX/v1/probe/matrix/Host.class" | awk '{print $1*256+$2}')"
