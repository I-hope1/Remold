#!/usr/bin/env bash
# Build the T10 malformed-input reject probe (fixtures + corpus generator + subprocess probe).
#
# Requirements: one JDK with javac (default /home/ubuntu/.jdks/temurin-21.0.13, override with
# REJECT_JDK) and the real Remold agent JAR (core/build/libs/remold-agent.jar, produced by
# `:core:shadowJar`; run.sh builds it on demand).
#
# Why a fixed JDK for javac: the committed corpus is a byte-for-byte function of the fixture .class
# files. Compiling the fixtures with a different javac changes those bytes (constant pool order,
# StackMapTable shapes), so the corpus digest check would report drift. `--update-corpus` exists for
# the intentional case (bump the fixtures) and the resulting diff is reviewed like any other code.
set -euo pipefail
cd "$(dirname "$0")"

ALLOW_RUNTIME_DRIFT=0
while [ $# -gt 0 ]; do
  case "$1" in
    --allow-runtime-drift) ALLOW_RUNTIME_DRIFT=1; shift;;
    *) echo "unknown argument: $1" >&2; exit 2;;
  esac
done

ROOT="$(cd ../../.. && pwd)"
# JDK resolution (portable): REJECT_JDK, then JDK21_HOME / JAVA_HOME_21_X64 (setup-java convention),
# then JDK25_HOME / JAVA_HOME, then javac on PATH. The committed corpus is a byte-for-byte function of the
# fixture .class files, so the check gate must use a JDK 21+ javac; when none is available the caller
# (Gradle task rejectCorpusJvm) skips with a reason.
#
# The same JDK also runs the corpus children. Pinning matters: three entries (B04 max_stack, C04 bad bootstrap
# index, E01 wrong return type) behave differently on a JDK 25 child (measured on a GitHub runner), so the corpus
# is calibrated and must be judged on JDK 21; other runtimes are recorded as findings, never as verdicts.
resolve_jdk21() {
  local candidate version
  for candidate in "${REJECT_JDK:-}" "${JDK21_HOME:-}" "${JAVA_HOME_21_X64:-}" "${JDK25_HOME:-}" "${JAVA_HOME:-}"; do
    [ -n "$candidate" ] || continue
    [ -x "$candidate/bin/javac" ] || continue
    version=$("$candidate/bin/javac" -version 2>&1 | sed -n 's/^javac \([0-9][0-9]*\).*/\1/p')
    [ -n "$version" ] && [ "$version" -ge 21 ] && { echo "$candidate"; return 0; }
  done
  candidate=$(command -v javac 2>/dev/null || true)
  if [ -n "$candidate" ]; then
    version=$("$candidate" -version 2>&1 | sed -n 's/^javac \([0-9][0-9]*\).*/\1/p')
    if [ -n "$version" ] && [ "$version" -ge 21 ]; then dirname "$(dirname "$candidate")"; return 0; fi
  fi
  return 1
}

JDK="$(resolve_jdk21)" || {
  echo "no JDK 21+ javac found (set REJECT_JDK; the corpus bytes are tied to the javac version)" >&2
  exit 1
}
AGENT="${REJECT_AGENT_JAR:-$ROOT/core/build/libs/remold-agent.jar}"
B=build
CORPUS=corpus

case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) EXE=".exe"; SEP=";";;
  *)                    EXE="";    SEP=":";;
esac

[ -x "$JDK/bin/javac$EXE" ] || {
  echo "missing $JDK/bin/javac$EXE (set REJECT_JDK to a JDK 21+ with javac)" >&2
  exit 1
}

# The payload bytes are a function of the javac that compiles fixtures/, so generating them with another
# javac major silently re-baselines the whole corpus. Refuse unless the caller says so explicitly; the
# record itself lives in corpus/calibration.json and is read, never written, here.
CALIBRATION="$CORPUS/calibration.json"
cal_number() { sed -n 's/.*"'"$1"'": *\([0-9][0-9]*\).*/\1/p' "$CALIBRATION" 2>/dev/null | head -1; }
[ -f "$CALIBRATION" ] || {
  echo "missing $CALIBRATION: the corpus calibration record is committed next to the payloads (see README §3.2)" >&2
  exit 1
}
CAL_JAVAC_MAJOR="$(cal_number javacMajor)"
[ -n "$CAL_JAVAC_MAJOR" ] || { echo "malformed $CALIBRATION: javacMajor is required" >&2; exit 1; }
JAVAC_MAJOR="$( "$JDK/bin/javac$EXE" -version 2>&1 | sed -n 's/^javac \([0-9][0-9]*\).*/\1/p' )"
if [ "$JAVAC_MAJOR" != "$CAL_JAVAC_MAJOR" ]; then
  if [ "$ALLOW_RUNTIME_DRIFT" -eq 1 ]; then
    echo "WARNING: generating the corpus with javac major $JAVAC_MAJOR while the calibration record says $CAL_JAVAC_MAJOR (--allow-runtime-drift); review the corpus diff and update $CALIBRATION deliberately" >&2
  else
    echo "refusing to generate the corpus: calibrated javac $CAL_JAVAC_MAJOR, got javac major $JAVAC_MAJOR — the payload bytes are a function of the javac version; re-calibrate deliberately (see README §3.2) or pass --allow-runtime-drift" >&2
    exit 1
  fi
fi

[ -f "$AGENT" ] || {
  echo "missing agent JAR $AGENT (run: ./gradlew :core:shadowJar, or let run.sh build it)" >&2
  exit 1
}

JAVAC=("$JDK/bin/javac$EXE" -J-Duser.language=en -J-Duser.country=US -nowarn --release 11)
FX="$B/fixtures"
rm -rf "$FX" "$B/classes"
mkdir -p "$FX/v1" "$FX/v2" "$FX/v3" "$B/classes" "$B/logs"

echo "== fixtures (major 55 / release 11: nest attributes + StackMapTable, no records) =="
"${JAVAC[@]}" -d "$FX/v1" \
  fixtures/v1/probe/victim/Marker.java \
  fixtures/v1/probe/victim/Victim.java \
  fixtures/v1/probe/victim/Peer.java
"${JAVAC[@]}" -cp "$FX/v1" -d "$FX/v2" \
  fixtures/v2/probe/victim/Victim.java \
  fixtures/v2/probe/victim/Peer.java
"${JAVAC[@]}" -cp "$FX/v1" -d "$FX/v3" fixtures/v3/probe/victim/Victim.java

echo "== probe classes (shared lib + generator + probe) =="
"${JAVAC[@]}" -cp "$AGENT" -d "$B/classes" \
  "$ROOT/tests/src/remold/adversarial/RejectBytes.java" \
  "$ROOT/tests/src/remold/adversarial/RejectClassFile.java" \
  "$ROOT/tests/src/remold/adversarial/RejectVerdicts.java" \
  src/remold/adversarial/reject/CorpusGenerator.java \
  src/remold/RejectProbe.java

echo "build ok: $B (javac: $("$JDK/bin/java$EXE" -version 2>&1 | head -1))"
