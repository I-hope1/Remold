#!/usr/bin/env bash
# RISK-41 carrier: boot a minimal, genuinely real LaunchWrapper platform and read what the production synthetic
# inner class gate does there. Nothing here defines class bytes by hand, stubs Instrumentation, or fakes a
# transformer; if the platform premise does not hold the script exits 4 and says INCONCLUSIVE.
#
#   ./run.sh                 all rows
#   ./run.sh --only <row>    one row: platform | main | counter-a | counter-b | counter-c
#
# Exit codes: 0 = the premise held and every reading matched, 4 = premise not met (INCONCLUSIVE), 1 = a reading
# came back different from what the premise predicts.
set -uo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../../.." && pwd)   # tests/adversarial/risk41 -> repository root
cd "$REPO" || exit 1
B=${R41B_DIR:-/tmp/r41b}
mkdir -p "$B"
ONLY=""
while [ $# -gt 0 ]; do
  case "$1" in
    --only) ONLY="$2"; shift 2 ;;
    *) echo "unknown argument: $1"; exit 64 ;;
  esac
done
JAVA=/opt/idea/jbr/bin/java; JAVAC=/opt/idea/jbr/bin/javac
LW=/tmp/lw.jar
MIXIN=$(find ~/.gradle/caches -name 'mixin-0.8.5.jar' | grep -v sources | head -1)
ASMS=""; for m in asm asm-tree asm-commons asm-util asm-analysis; do f=$(ls -1 ~/.gradle/caches/modules-2/files-2.1/org.ow2.asm/$m/9.11/*/$m-9.11.jar 2>/dev/null | head -1); ASMS="$ASMS:$f"; done
JOPT=$(find ~/.gradle/caches -name "jopt-simple-5.0.4.jar" | head -1)
GUAVA=$(find ~/.gradle/caches -name "guava-32.0.1-jre.jar" | grep -v sources | head -1)
GSON=$(find ~/.gradle/caches -name "gson-2.11.0.jar" | grep -v sources | head -1)
L4J=$GSON:$(find ~/.gradle/caches -path "*log4j-api/2.26.1*" -name "*.jar" | head -1):$(find ~/.gradle/caches -path "*log4j-core/2.26.1*" -name "*.jar" | head -1)
CORE=core/build/libs/remold-agent.jar
echo "== artifacts (:core:shadowJar :plugin-mixin:jar)"
./gradlew :core:shadowJar :plugin-mixin:jar --console=plain > "$B/build.log" 2>&1
[ $? -eq 0 ] || { echo "INCONCLUSIVE: could not build the artifacts"; exit 4; }
PMJAR=$(ls plugin-mixin/build/libs/*.jar | grep -v sources | head -1)
CP="$MIXIN$ASMS:$CORE:$PMJAR:$JOPT:$GUAVA:$L4J:/tmp/lw.jar"
"$JAVAC" -proc:none -nowarn -d "$B/classes" -cp "$CP" $(find tests/adversarial/risk41/src/mxat/r41/app tests/adversarial/risk41/src/mxat/r41/mixin -name '*.java') 2>&1 | head -5
"$JAVAC" -proc:none -nowarn -d "$B/probe-classes" -cp "$B/classes:$CP" tests/adversarial/risk41/src/mxat/r41/PlatformProbe.java 2>&1 | head -5
mkdir -p "$B/fixture/mxat/r41" "$B/cfg"
mkdir -p "$B/fixture/mxat/r41/app" "$B/fixture/mxat/r41/mixin"
cp "$B/classes/mxat/r41/app/AnonTarget.class" "$B/fixture/mxat/r41/app/"
cp "$B/classes/mxat/r41/mixin/AnonTargetMixin.class" "$B/fixture/mxat/r41/mixin/"
cp tests/adversarial/risk41/src/mxat/r41/r41.mixins.json "$B/cfg/mxat.r41.mixins.json"
# a decoy copy of the generated name for counterexample (a): same name, system loader
mkdir -p "$B/decoy/mxat/r41/app" && cp "$B/classes/mxat/r41/app/AnonTarget.class" "$B/decoy/mxat/r41/app/AnonTarget\$1.class"
(cd "$B/decoy" && jar cf "$B/decoy.jar" .)
# The config must live in the container the platform loader exposes: the service scans
# Launch.classLoader.getSources() manifests for MixinConfigs.
cp tests/adversarial/risk41/src/mxat/r41/r41.mixins.json "$B/fixture/mxat.r41.mixins.json"
printf 'Manifest-Version: 1.0\nMixinConfigs: mxat.r41.mixins.json\n\n' > "$B/fixture/MANIFEST.MF"
(cd "$B/fixture" && jar cfm "$B/fixtures.jar" MANIFEST.MF .)
echo "fixtures: $(unzip -l "$B/fixtures.jar" | grep -c class) class(es)"
row="${ONLY:-main}"
echo "== platform probe: $row"
"$JAVA" -javaagent:"$CORE" -cp "$B/probe-classes:$CP" mxat.r41.PlatformProbe "$row" "$B/fixtures.jar" "$B/decoy.jar" \
  > "$B/probe.log" 2>&1
rc=$?
grep -E "^OBS|^PROBLEM|^PROBE" "$B/probe.log" | grep -vE "^OBS platform\.(classLoaderExceptions|transformerExceptions|urls)"
readings=$(grep -c "^OBS " "$B/probe.log")

# The premise is "the platform loader defined the woven target, so a Mixin-generated inner class exists in the
# JVM". Nothing below is worth reading when that is false, and the honest answer is INCONCLUSIVE - never 0.
poke=$(sed -n 's/^OBS R7\.poke = //p' "$B/probe.log" | tail -1)
generated=$(sed -n 's/^OBS R8\.generated\.names = //p' "$B/probe.log" | tail -1)
if [ "$poke" != "hook-anon" ] || [ "$generated" != "[]" ]; then
  echo "INCONCLUSIVE: the platform booted (real LaunchClassLoader + MixinServiceLaunchWrapper + MixinTweaker,"
  echo "  transformer weaves when called directly) but the loader path defined the target un-woven:"
  echo "  R7.poke=${poke:-<none>} R8.generated.names=${generated:-<none>} probe_exit=$rc readings=$readings"
  echo "  until this holds, R1-R6 and R8 have no subject and must not be reported as passed."
  exit 4
fi
[ "$rc" -eq 0 ] || { echo "reading mismatch: probe exit=$rc"; exit 1; }
echo "R41B-OK: every reading matched on a platform-defined synthetic inner class"
exit 0
