#!/usr/bin/env bash
# Build the runtime-cache / stale-call-path adversarial probe (campaign batch D).
#
# Pure javac + java: no Gradle task, no Remold agent jar. The probe drives a real
# Instrumentation.redefineClasses, so the only runtime requirement is an enhanced-redefinition
# capable JDK (JBR 21 with -XX:+AllowEnhancedClassRedefinition, applied by run.sh).
#
#   JBR_HOME    JBR/JDK with bin/javac (default /opt/idea/jbr)
#   JAR_TOOL    optional bin/jar for packaging the premain agent (JBR SDK ships no jar)
set -euo pipefail
cd "$(dirname "$0")"

JBR_HOME="${JBR_HOME:-/opt/idea/jbr}"
case "$(uname -s)" in
	MINGW* | MSYS* | CYGWIN*)
		EXE=".exe"
		SEP=";"
		;;
	*)
		EXE=""
		SEP=":"
		;;
esac

if [ ! -x "$JBR_HOME/bin/javac$EXE" ]; then
	echo "missing $JBR_HOME/bin/javac$EXE (set JBR_HOME to a JBR/JDK that ships javac)" >&2
	exit 1
fi

B=build
rm -rf "$B"
mkdir -p "$B/v1" "$B/v2" "$B/v2body" "$B/v2app" "$B/v2sig" "$B/probe" "$B/logs"
JAVAC=("$JBR_HOME/bin/javac$EXE" -J-Duser.language=en -J-Duser.country=US -nowarn)

echo "== fixtures: V1 (loaded by the probe) =="
"${JAVAC[@]}" -d "$B/v1" src/v1/probe/*.java

echo "== fixtures: V2 / controls (fed to redefineClasses as bytes) =="
"${JAVAC[@]}" -cp "$B/v1" -d "$B/v2" src/v2/probe/*.java
"${JAVAC[@]}" -cp "$B/v1" -d "$B/v2body" src/v2body/probe/Refl.java
"${JAVAC[@]}" -cp "$B/v1" -d "$B/v2app" src/v2app/probe/Color.java
"${JAVAC[@]}" -cp "$B/v1" -d "$B/v2sig" src/v2sig/probe/Sig.java

echo "== probe (needs jdk.internal.misc.Unsafe for offset readings) =="
"${JAVAC[@]}" --add-exports java.base/jdk.internal.misc=ALL-UNNAMED \
	-cp "$B/v1" -d "$B/probe" src/probe/*.java

# -javaagent only accepts a jar. The JBR SDK has no bin/jar, so try a local jar tool, then python3.
cat >"$B/manifest.txt" <<'MANIFEST'
Premain-Class: probe.Agent
Can-Redefine-Classes: true
Can-Retransform-Classes: true
MANIFEST

mkjar() {
	local out="$1" cand=""
	for cand in "${JAR_TOOL:-}" "$JBR_HOME/bin/jar$EXE" \
		/home/ubuntu/.jdks/temurin-21.0.13/bin/jar \
		/home/ubuntu/.jdks/ms-25.0.4.1/bin/jar \
		"$(command -v jar 2>/dev/null || true)"; do
		if [ -n "$cand" ] && [ -x "$cand" ]; then
			"$cand" cfm "$out" "$B/manifest.txt" -C "$B/probe" probe/Agent.class
			echo "agent jar: $out (jar tool: $cand)"
			return 0
		fi
	done
	if command -v python3 >/dev/null 2>&1; then
		python3 - "$out" "$B/manifest.txt" "$B/probe" <<'PY'
import os
import sys
import zipfile

out, manifest, root = sys.argv[1], sys.argv[2], sys.argv[3]
with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
    z.write(manifest, "META-INF/MANIFEST.MF")
    for base, _, files in os.walk(root):
        for name in files:
            path = os.path.join(base, name)
            z.write(path, os.path.relpath(path, root))
PY
		echo "agent jar: $out (python3 zipfile)"
		return 0
	fi
	echo "no jar tool available: JBR SDK has no bin/jar; set JAR_TOOL=<full JDK>/bin/jar" >&2
	return 1
}
mkjar "$B/agent.jar"

echo "== environment =="
"$JBR_HOME/bin/java$EXE" -version 2>&1 | head -1
echo "classpath separator: '$SEP'"
echo "build ok: $B"
