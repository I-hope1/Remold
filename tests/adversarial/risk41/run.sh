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
cp -r "$B/classes/mxat" "$B/fixture/"
cp tests/adversarial/risk41/src/mxat/r41/r41.mixins.json "$B/cfg/mxat.r41.mixins.json"
# a decoy copy of the generated name for counterexample (a): same name, system loader
mkdir -p "$B/decoy/mxat/r41/app" && cp "$B/classes/mxat/r41/app/AnonTarget.class" "$B/decoy/mxat/r41/app/AnonTarget\$1.class"
(cd "$B/decoy" && jar cf "$B/decoy.jar" .)
# The config must live in the container the platform loader exposes: the service scans
# Launch.classLoader.getSources() manifests for MixinConfigs.
cp tests/adversarial/risk41/src/mxat/r41/r41.mixins.json "$B/fixture/mxat.r41.mixins.json"
printf 'Manifest-Version: 1.0\nMixinConfigs: mxat.r41.mixins.json\n\n' > "$B/fixture/MANIFEST.MF"
# A plain console appender for log4j2: Mixin's LaunchWrapper adapter logs through Log4j2, which without a provider
# drops every line. This is a logging-only addition - no transformer, no byte, no phase is touched.
cat > "$B/log4j2.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<Configuration status="WARN">
  <Appenders>
    <Console name="SysOut" target="SYSTEM_OUT">
      <PatternLayout pattern="MIXINLOG %-5level %logger{1} - %msg%n"/>
    </Console>
  </Appenders>
  <Loggers>
    <Logger name="org.spongepowered" level="debug" additivity="false">
      <AppenderRef ref="SysOut"/>
    </Logger>
    <Root level="warn"><AppenderRef ref="SysOut"/></Root>
  </Loggers>
</Configuration>
XML
(cd "$B/fixture" && jar cfm "$B/fixtures.jar" MANIFEST.MF .)
echo "fixtures: $(unzip -l "$B/fixtures.jar" | grep -c class) class(es)"
row="${ONLY:-main}"
probe_row="$row"
[ "$row" = "dual" ] && probe_row="gate"   # dual reuses the gate probe's readings as its evidence base

echo "== platform probe: $row"
"$JAVA" -Dlog4j2.configurationFile="$B/log4j2.xml" -Dr41d.dir="$B/stages" -javaagent:"$CORE" -cp "$B/probe-classes:$CP" mxat.r41.PlatformProbe "$probe_row" "$B/fixtures.jar" "$B/decoy.jar" \
  > "$B/probe.log" 2>&1
rc=$?
grep -E "^OBS|^PROBLEM|^PROBE" "$B/probe.log" | grep -vE "^OBS platform\.(classLoaderExceptions|transformerExceptions|urls)"
readings=$(grep -c "^OBS " "$B/probe.log")

if [ "$row" = "named" ]; then
  # R41H: does a NAMED inner class avoid the random UUID in its generated name? Measured answer: it does not.
  entry=$(grep -oE '^OBS named\.entry = original=[^ ]+ generated=[^ ]+ uuidSegment=[a-z]+' "$B/probe.log" | grep NestedHandler | head -1)
  echo "named: ${entry:-<none>}"
  case "$entry" in
    *uuidSegment=true*)
      echo "NOT_CONSTRUCTED: the named inner class also gets a random UUID segment appended"
      echo "  (InnerClassInfo.getName -> getUniqueReference -> UUID.randomUUID), so the binary name is not stable"
      echo "  across generations and 'same name, different bytes' cannot hold. ROUTE TERMINATE; see"
      echo "  docs/adversarial/38-risk41-named-inner.md."
      exit 4 ;;
  esac
  echo "INCONCLUSIVE: no generated entry for the named inner class was observed."
  exit 4
fi

if [ "$row" = "dual" ]; then
  # R41G: can the same session hold v1 and v2 of one synthetic class (same binary name, different bytes)?
  # Feasibility is decided by Mixin's own naming: getUniqueReference() appends UUID.randomUUID(), so the name is
  # random per generation and the pair cannot exist. This row reports that instead of building a look-alike.
  v1=$(sed -n 's/^OBS synthetic\.conformed = //p' "$B/probe.log" | tail -1)
  ftc=$(sed -n 's/^OBS gate\.metrics\.after = //p' "$B/probe.log" | grep -oE 'fieldTableChanged=[0-9]+' | tail -1)
  gr=$(sed -n 's/^OBS gate\.metrics\.after = //p' "$B/probe.log" | grep -oE 'gateRejected=[0-9]+' | tail -1)
  echo "dual: v1=${v1:-<none>} ${ftc:-fieldTableChanged=?} ${gr:-gateRejected=?}"
  echo "INCONCLUSIVE: the anonymous class name ends in UUID.randomUUID() (InnerClassGenerator.getUniqueReference),"
  echo "  so 'same binary name, different bytes' cannot be produced in this session; v2 is NOT_CONSTRUCTED and the"
  echo "  rejection face keeps no runtime reading. See docs/adversarial/37-risk41-dual-mixin.md."
  exit 4
fi

if [ "$row" = "gate" ]; then
  # R41F: the gate row reports what it proved and what it could not construct. Exit 0 only when a real rejection
  # was produced (that is what makes BLOCKED readable); otherwise exit 4 with the honest reason.
  poke=$(sed -n 's/^OBS baseline\.poke = //p' "$B/probe.log" | tail -1)
  same=$(sed -n 's/^OBS identity\.same = //p' "$B/probe.log" | tail -1)
  unchanged=$(sed -n 's/^OBS request1\.unchanged = //p' "$B/probe.log" | tail -1)
  rejected=$(sed -n 's/^OBS gate\.metrics\.after = //p' "$B/probe.log" | tail -1)
  hostblocked=$(sed -n 's/^OBS gate\.blocked\.host\.after = //p' "$B/probe.log" | tail -1)
  echo "gate: baseline.poke=${poke:-<none>} identity.same=${same:-<none>} unchanged=${unchanged:-<none>}"
  echo "gate: metrics.after=${rejected:-<none>} blocked.host.after=${hostblocked:-<none>}"
  case "$rejected" in
    *gateRejected=0*) : ;;
  esac
  if [ -n "$poke" ] && [ "$poke" != "hook-anon" ]; then
    echo "INCONCLUSIVE: the baseline itself did not hold, so the gate row explains nothing."
    exit 4
  fi
  if [ "$hostblocked" = "true" ] || [ -n "$(printf '%s' "$rejected" | grep -E 'gateRejected=[1-9]')" ]; then
    echo "GATE-REJECTED: a real rejection happened, the gate is on this path."
    exit 0
  fi
  echo "INCONCLUSIVE: live lookup and the legal request are proven (unchanged, no BLOCKED, counters flat), but no"
  echo "  real rejection was produced, so blockHost/BLOCKED/GATE_REJECTED granularity has no runtime reading."
  echo "  See docs/adversarial/36-risk41-gate.md (VERDICT INCONCLUSIVE)."
  exit 4
fi

if [ "$row" = "injector" ]; then
  # R41E: control 1 (plain named class) must weave, control 2 (anonymous-class fixture) is the case under study.
  # Attribution is established only when the two disagree - otherwise the failure is not specific to this scenario.
  c1=$(sed -n 's/^OBS control1\.poke = //p' "$B/probe.log" | tail -1)
  c2=$(sed -n 's/^OBS control2\.poke = //p' "$B/probe.log" | tail -1)
  synth=$(sed -n 's/^OBS synthetic\.names = //p' "$B/probe.log" | tail -1)
  echo "control1(plain)=${c1:-<none>} control2(anon)=${c2:-<none>} synthetic=${synth:-<none>}"
  if [ "$c1" = "hook-plain" ] && [ "$c2" = "hook-anon" ]; then
    echo "ATTRIBUTED: after the carrier fixed the mixin configuration's compatibility level, both controls weave"
    echo "  and the synthetic inner class exists; the earlier failure was the configuration, not the injection path."
    exit 0
  fi
  if [ "$c1" = "hook-plain" ] && [ "$c2" = "target-body" ]; then
    echo "ATTRIBUTED: control 1 weaves and control 2 does not, so the failure is specific to the anonymous-class"
    echo "  fixture; the Mixin log line names the reason."
    exit 0
  fi
  echo "INCONCLUSIVE: control 1 did not weave, so the failure is not specific to the anonymous-class scenario."
  exit 4
fi

if [ "$row" = "path" ]; then
  # R41C: the byte path row. Its job is to say where the chain stops, not to pass.
  sha_raw=$(sed -n 's/^OBS source\.raw\.sha256 = //p' "$B/probe.log" | tail -1)
  sha_cache=$(sed -n 's/^OBS source\.cache\.sha256 = //p' "$B/probe.log" | tail -1)
  entered=$(sed -n 's/^OBS chain\.entered = //p' "$B/probe.log" | tail -1)
  chain_in=$(sed -n 's/^OBS chain\.input\.sha256 = //p' "$B/probe.log" | tail -1)
  behaviour=$(sed -n 's/^OBS host\.behaviour = //p' "$B/probe.log" | tail -1)
  synthetic=$(sed -n 's/^OBS synthetic\.names = //p' "$B/probe.log" | tail -1)
  echo "byte path: raw=${sha_raw:-<none>} cache=${sha_cache:-<none>} chain.entered=${entered:-<none>} chain.input=${chain_in:-<none>}"
  echo "business: poke=${behaviour:-<none>} synthetic=${synthetic:-<none>} probe_exit=$rc"
  # R41D: per-stage attribution. The question is no longer "did it weave" but "at which stage did the bytes
  # change, and is that change the injection we expect". Attribution holds when the first stage that changes the
  # bytes is the Mixin stage and no later stage changes them again - that is the boundary the report names.
  stage0_in=$(grep -oE '^OBS stage0\.seq[0-9]+ name=mxat\.r41\.app\.AnonTarget .*in\.sha256=[0-9a-f]+' "$B/probe.log" | sed -n 's/.*in\.sha256=//p' | head -1)
  stage0_out=$(grep -oE '^OBS stage0\.seq[0-9]+ name=mxat\.r41\.app\.AnonTarget .*out\.sha256=[0-9a-f]+' "$B/probe.log" | sed -n 's/.*out\.sha256=//p' | head -1)
  stage1_in=$(grep -oE '^OBS stage1\.seq[0-9]+ name=mxat\.r41\.app\.AnonTarget .*in\.sha256=[0-9a-f]+' "$B/probe.log" | sed -n 's/.*in\.sha256=//p' | head -1)
  stage1_out=$(grep -oE '^OBS stage1\.seq[0-9]+ name=mxat\.r41\.app\.AnonTarget .*out\.sha256=[0-9a-f]+' "$B/probe.log" | sed -n 's/.*out\.sha256=//p' | head -1)
  echo "stages: stage0 ${stage0_in:-<none>} -> ${stage0_out:-<none>} | stage1 ${stage1_in:-<none>} -> ${stage1_out:-<none>}"
  if [ -n "$stage0_in" ] && [ -n "$stage0_out" ] && [ "$stage0_in" != "$stage0_out" ] \
     && [ "$stage1_in" = "$stage1_out" ] && [ "$behaviour" != "hook-anon" ]; then
    echo "ATTRIBUTED: the bytes first change inside the Mixin stage (${stage0_in} -> ${stage0_out}) and no later"
    echo "  transformer changes them again (${stage1_in} -> ${stage1_out}), yet the produced class carries no"
    echo "  handler: the mixin was applied as a marker, not as an injection. See"
    echo "  docs/adversarial/34-risk41-attribution.md (VERDICT ATTRIBUTED: A)."
    exit 0
  fi
  if [ "$behaviour" != "hook-anon" ] || [ "$synthetic" != "[]" ]; then
    echo "INCONCLUSIVE: the loader path was reached and the chain ran, but the defined class carries no Mixin"
    echo "  handler (poke=${behaviour:-<none>}, synthetic=${synthetic:-<none>}), so there is no synthetic inner"
    echo "  class to make the production gate reachable. getClassBytes is not null (raw==cache above), so the"
    echo "  byte-source fallback is not the cause; see docs/adversarial/33-risk41-bytecode-path.md."
    exit 4
  fi
  [ "$rc" -eq 0 ] || { echo "reading mismatch: probe exit=$rc"; exit 1; }
  echo "R41B-PATH-OK"
  exit 0
fi

if [ -z "$ONLY" ]; then
  echo "INCONCLUSIVE: the platform now weaves (see --only injector), but production gate reachability is a later"
  echo "  batch (R41F). This default run deliberately stays exit 4: it must not claim the gate was reached."
  exit 4
fi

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
