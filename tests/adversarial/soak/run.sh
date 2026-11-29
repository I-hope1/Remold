#!/usr/bin/env bash
# T11/T09 continuous-hotswap soak runner (campaign batch J).
#
#   JBR_HOME=/opt/idea/jbr bash tests/adversarial/soak/run.sh            # 100-round tier (default)
#   FULL=1 JBR_HOME=/opt/idea/jbr bash tests/adversarial/soak/run.sh     # adds the 1000-round tier
#   ... --rounds N --seed S --only <scenario-substring>
#
# Every scenario is one JVM (a soak may end in a JVM-level failure that is not recoverable in-process),
# guarded by a wall-clock watchdog; the probe inside prints one `VERDICT <scenario> = PASS|FAIL` line
# plus `OBS key = value` readings, and this script fails when a verdict is missing/unexpected or the
# process exits non-zero. Failed rounds keep their scenario log in build/logs/.
#
# Tiers (measured wall-clock is printed per scenario; the README records the readings):
#   100 rounds      default acceptance tier
#   1000 rounds     FULL=1 (long tier)
#   50 rounds       constrained heap / constrained Metaspace (T09 gap #9)
#   controls        de-trigger (business loop only) and unrelated-input (hotswap another class)
set -uo pipefail
cd "$(dirname "$0")"

ROOT="$(cd ../../.. && pwd)"
JBR_HOME="${JBR_HOME:-/opt/idea/jbr}"
AGENT="${SOAK_AGENT_JAR:-$ROOT/core/build/libs/remold-agent.jar}"
B=build
ROUNDS=100
SEED=20261129
FULL="${FULL:-0}"
ONLY=""
WATCHDOG="${WATCHDOG:-600}"
STRICT=0

while [ $# -gt 0 ]; do
  case "$1" in
    --rounds) ROUNDS="${2:?--rounds needs a number}"; shift 2;;
    --seed) SEED="${2:?--seed needs a number}"; shift 2;;
    --full) FULL=1; shift;;
    --only) ONLY="${2:?--only needs a substring}"; shift 2;;
    --watchdog) WATCHDOG="${2:?--watchdog needs seconds}"; shift 2;;
    --strict) STRICT=1; shift;;
    *) echo "unknown argument: $1" >&2; exit 2;;
  esac
done

case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) EXE=".exe"; SEP=";";;
  *)                    EXE="";    SEP=":";;
esac

[ -x "$JBR_HOME/bin/java$EXE" ] || {
  echo "missing $JBR_HOME/bin/java$EXE (set JBR_HOME to a JBR with enhanced redefinition)" >&2
  exit 1
}

# The real agent JAR is a build artifact; build it on demand with the repo-local Gradle home.
if [ ! -f "$AGENT" ]; then
  echo "== agent JAR missing, building :core:shadowJar =="
  ( cd "$ROOT" && GRADLE_USER_HOME="${GRADLE_USER_HOME:-$ROOT/.gradle-user}" \
      ./gradlew :core:shadowJar --console=plain -q ) || {
    echo "cannot build $AGENT (run: GRADLE_USER_HOME=$ROOT/.gradle-user ./gradlew :core:shadowJar)" >&2
    exit 1
  }
fi

bash build.sh || exit 1

mkdir -p "$B/logs" "$B/tmp"
LOG="$B/logs/all.log"
: > "$LOG"

PROBE_EXTRA=""
if [ "$STRICT" = "1" ]; then PROBE_EXTRA="--strict"; fi

COMMON=(
  -XX:+IgnoreUnrecognizedVMOptions
  -XX:+AllowEnhancedClassRedefinition
  -javaagent:"$AGENT"
  -Xbootclasspath/a:"$B/probe"
  -cp "$B/work"
  -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8
)

declare -a SUMMARY=()
FAILED=0

verdict_ok() { # verdict_ok <verdict>
  case "$1" in
    PASS*|REJECT*) return 0;;
    *) return 1;;
  esac
}

run_scenario() { # run_scenario <name> <expected-verdict-prefix> <probe-scenario> <rounds> [extra jvm flags...]
  local name="$1" expected="$2" scenario="$3" rounds="$4"
  shift 4
  if [ -n "$ONLY" ] && [[ "$name" != *"$ONLY"* ]]; then return 0; fi
  local runlog="$B/logs/$name.log"
  local errfile="$B/logs/hs_$name.log"
  local tmpdir="$B/tmp/$name"
  rm -rf "$tmpdir"; mkdir -p "$tmpdir"; rm -f "$errfile"
  echo "########## $name (scenario=$scenario rounds=$rounds expect=$expected*) ##########" | tee -a "$LOG"
  local started
  started=$(date +%s)
  timeout --signal=KILL "$WATCHDOG" "$JBR_HOME/bin/java$EXE" "${COMMON[@]}" \
    -XX:ErrorFile="$errfile" -Djava.io.tmpdir="$tmpdir" \
    -Xlog:gc:file="$B/logs/gc-$name.log" \
    "$@" remold.SoakProbe --scenario "$scenario" --rounds "$rounds" --seed "$SEED" $PROBE_EXTRA \
    --fixtures "$B/payloads" --work "$B/work" --first-wave "../reject/corpus/payloads" \
    > "$runlog" 2>&1
  local rc=$?
  local elapsed=$(( $(date +%s) - started ))
  cat "$runlog" >> "$LOG"
  local verdict
  verdict="$(grep -E "^VERDICT " "$runlog" | tail -1 | sed 's/^VERDICT [^ ]* = //')"
  if [ -f "$errfile" ]; then
    echo "RESULT $name = CRASH hs_err=$errfile (exit $rc)" | tee -a "$LOG"
    SUMMARY+=("$name CRASH exit=$rc elapsed=${elapsed}s")
    FAILED=1
    return 0
  fi
  if [ "$rc" -eq 137 ] || [ "$rc" -eq 124 ]; then
    echo "RESULT $name = WATCHDOG-TIMEOUT after ${elapsed}s" | tee -a "$LOG"
    SUMMARY+=("$name WATCHDOG-TIMEOUT elapsed=${elapsed}s")
    FAILED=1
    return 0
  fi
  if [ -z "$verdict" ]; then
    echo "RESULT $name = NO-VERDICT (exit $rc, elapsed ${elapsed}s)" | tee -a "$LOG"
    SUMMARY+=("$name NO-VERDICT exit=$rc elapsed=${elapsed}s")
    FAILED=1
    return 0
  fi
  case "$verdict" in
    $expected*) ;;
    *)
      echo "RESULT $name = UNEXPECTED-VERDICT $verdict (expected $expected*)" | tee -a "$LOG"
      SUMMARY+=("$name $verdict UNEXPECTED elapsed=${elapsed}s")
      FAILED=1
      return 0;;
  esac
  if [ "$rc" -ne 0 ]; then
    echo "RESULT $name = FAIL exit=$rc verdict=$verdict elapsed=${elapsed}s" | tee -a "$LOG"
    SUMMARY+=("$name $verdict FAILED-ASSERTION exit=$rc elapsed=${elapsed}s")
    FAILED=1
  else
    echo "RESULT $name = PASS (verdict=$verdict, exit 0, elapsed ${elapsed}s)" | tee -a "$LOG"
    SUMMARY+=("$name PASS elapsed=${elapsed}s")
  fi
  echo "" | tee -a "$LOG"
}

# Positive soak: valid / no-change / incompatible / malformed rounds mixed, old objects read by two
# business threads the whole time.
run_scenario soak-100 PASS soak "$ROUNDS"
run_scenario soak-failmix-100 PASS failmix "$ROUNDS"

# Negative controls (C3): de-trigger and unrelated-input.
run_scenario control-notrigger-100 PASS control-notrigger "$ROUNDS"
run_scenario control-unrelated-100 PASS control-unrelated "$ROUNDS"

# Plain-JBR ablation (no Remold pipeline): attributes resource growth to the product or to the JVM.
run_scenario ablation-raw-60 PASS ablation-raw 60

# T09 gap #9: constrained heap / Metaspace — a failure must be reportable, not a SIGSEGV in JNI/JVMTI.
run_scenario soak-constrained-heap-50 PASS soak 50 -Xmx64m
run_scenario soak-constrained-metaspace-50 PASS soak 50 -XX:MaxMetaspaceSize=64m

# Long tier.
if [ "$FULL" = "1" ]; then
  run_scenario soak-1000 PASS soak 1000
  run_scenario soak-failmix-1000 PASS failmix 1000
else
  echo "SKIP soak-1000 tier (set FULL=1 to run it; measured cost is recorded in README §4)" | tee -a "$LOG"
fi

echo "########## summary ##########" | tee -a "$LOG"
printf '%s\n' "${SUMMARY[@]}" | tee -a "$LOG"
echo "SEED = $SEED (round shapes are deterministic; the seed only selects malformed-payload variants)" | tee -a "$LOG"

crashes=$(printf '%s\n' "${SUMMARY[@]}" | grep -c ' CRASH ' || true)
timeouts=$(printf '%s\n' "${SUMMARY[@]}" | grep -c ' WATCHDOG-TIMEOUT ' || true)
echo "COUNTS scenarios=${#SUMMARY[@]} failed=$FAILED crashes=$crashes timeouts=$timeouts" | tee -a "$LOG"

if [ "$FAILED" -ne 0 ]; then
  echo "SOAK PROBE FAILED (see $LOG and $B/logs/)" | tee -a "$LOG"
  exit 1
fi
echo "SOAK PROBE OK (${#SUMMARY[@]} scenarios, $LOG)" | tee -a "$LOG"
