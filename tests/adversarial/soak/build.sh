#!/usr/bin/env bash
# Build the T11/T09 continuous-hotswap soak probe (campaign batch J).
#
#   JBR_HOME=/opt/idea/jbr bash tests/adversarial/soak/build.sh
#
# Needs: a JDK with javac (JBR SDK ships one) and the real Remold agent JAR
# (core/build/libs/remold-agent.jar, produced by `:core:shadowJar`; run.sh builds it on demand).
#
# The probe lives in package `remold` and is loaded through -Xbootclasspath/a so it shares the runtime
# package with the agent and can call the production entry RemoldAgent.applyRedefinitions(...) plus read
# the agent's own ledgers. Fixtures are compiled with --release 11 (major 55): same bootstrap as the
# first-wave carriers, and every redefinition still carries a StackMapTable.
set -euo pipefail
cd "$(dirname "$0")"

ROOT="$(cd ../../.. && pwd)"
JBR_HOME="${JBR_HOME:-/opt/idea/jbr}"
AGENT="${REJECT_AGENT_JAR:-${SOAK_AGENT_JAR:-$ROOT/core/build/libs/remold-agent.jar}}"
B=build

case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) EXE=".exe"; SEP=";";;
  *)                    EXE="";    SEP=":";;
esac

[ -x "$JBR_HOME/bin/javac$EXE" ] || {
  echo "missing $JBR_HOME/bin/javac$EXE (set JBR_HOME to a JBR/JDK that ships javac)" >&2
  exit 1
}
[ -f "$AGENT" ] || {
  echo "missing agent JAR $AGENT (run: GRADLE_USER_HOME=$ROOT/.gradle-user ./gradlew :core:shadowJar)" >&2
  exit 1
}

JAVAC=("$JBR_HOME/bin/javac$EXE" -J-Duser.language=en -J-Duser.country=US -nowarn --release 11)
FX="$B/payloads"
WORK="$B/work"
rm -rf "$FX" "$WORK" "$B/probe"
mkdir -p "$B/probe" "$B/logs"

# Version payloads: the bytes fed to the agent round by round (never loaded directly from here).
echo "== payload versions: V1..V5 + incompatible variant + unrelated-input control =="
for version in v1 v2 v3 v4 v5 vdel; do
  mkdir -p "$FX/$version"
  "${JAVAC[@]}" -d "$FX/$version" "fixtures/$version/probe/soak/Host.java"
done
mkdir -p "$FX/bystander2"
"${JAVAC[@]}" -d "$FX/bystander2" fixtures/bystander2/probe/soak/Bystander.java

# Live classpath root: this is what the probe loads *and* what the per-round changed file overwrites.
# The agent's removed-member reader scan only treats a loaded class as a project class when its code
# source is under the changed file's project root, so fixtures and the hot-swap target must live in the
# same directory tree (exactly like an IDE overwriting its build output).
echo "== live classpath root: $WORK (V1 host, reader, unrelated control) =="
mkdir -p "$WORK"
"${JAVAC[@]}" -d "$WORK" fixtures/v1/probe/soak/Host.java
"${JAVAC[@]}" -cp "$WORK" -d "$WORK" fixtures/reader/probe/soak/Reader.java
"${JAVAC[@]}" -d "$WORK" fixtures/bystander1/probe/soak/Bystander.java

echo "== probe (package remold, compiled against the agent JAR) =="
"${JAVAC[@]}" -cp "$AGENT" -d "$B/probe" src/remold/SoakProbe.java

echo "build ok: $B (javac: $("$JBR_HOME/bin/java$EXE" -version 2>&1 | head -1))"
