#!/usr/bin/env bash
# Run every runtime-cache / stale-call-path scenario in its own JVM.
#
#   JBR_HOME=/opt/idea/jbr bash tests/adversarial/runtimecache/run.sh
#
# Each scenario calls a real Instrumentation.redefineClasses, which is irreversible in-process, so
# one scenario == one JVM (campaign invariant A3). Assertions live in the probe: a scenario exits 0
# only when every business-observable terminus matches, and prints exactly one
# "VERDICT <scenario> = <verdict>" line. This script fails when a verdict is missing, unexpected, or
# the JVM exits non-zero, and records every OBS reading in build/logs/all.log.
set -uo pipefail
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

B=build
if [ ! -x "$JBR_HOME/bin/java$EXE" ]; then
	echo "missing $JBR_HOME/bin/java$EXE (set JBR_HOME to a JBR with enhanced redefinition)" >&2
	exit 1
fi
if [ ! -f "$B/agent.jar" ] || [ ! -f "$B/probe/probe/Probe.class" ]; then
	echo "== build artifacts missing, running build.sh =="
	bash build.sh || exit 1
fi
mkdir -p "$B/logs"
LOG="$B/logs/all.log"
: >"$LOG"

FLAGS=(
	-XX:+AllowEnhancedClassRedefinition
	-javaagent:"$B/agent.jar"
	--add-exports java.base/jdk.internal.misc=ALL-UNNAMED
	--add-opens java.base/jdk.internal.misc=ALL-UNNAMED
	-cp "$B/probe$SEP$B/v1"
)

FAILED=0
SUMMARY=()

verdict_matches() { # <verdict> <expected prefixes, '|' separated>
	local verdict="$1" expected="$2" candidate
	local -a wanted
	IFS='|' read -r -a wanted <<<"$expected"
	for candidate in "${wanted[@]}"; do
		case "$verdict" in
			$candidate*) return 0 ;;
		esac
	done
	return 1
}

run() { # run <scenario> <expected-verdict-prefixes> [extra jvm flags...]
	local scenario="$1" expected="$2"
	shift 2
	local runlog="$B/logs/$scenario.log"
	echo "########## $scenario (expect: $expected) ##########" | tee -a "$LOG"
	"$JBR_HOME/bin/java$EXE" "${FLAGS[@]}" "$@" probe.Probe "$scenario" "$B" 2>&1 |
		tee "$runlog" >>"$LOG"
	local rc=${PIPESTATUS[0]}
	local verdict
	verdict="$(grep -E "^VERDICT $scenario = " "$runlog" | tail -1 | sed "s/^VERDICT $scenario = //")"
	if [ -z "$verdict" ]; then
		echo "RESULT $scenario = NO-VERDICT (exit $rc)" | tee -a "$LOG"
		SUMMARY+=("$scenario NO-VERDICT exit=$rc")
		FAILED=1
		return 0
	fi
	if ! verdict_matches "$verdict" "$expected"; then
		echo "RESULT $scenario = UNEXPECTED-VERDICT $verdict (expected $expected*)" | tee -a "$LOG"
		SUMMARY+=("$scenario $verdict UNEXPECTED exit=$rc")
		FAILED=1
		return 0
	fi
	if [ "$rc" -ne 0 ]; then
		echo "RESULT $scenario = FAIL exit=$rc verdict=$verdict" | tee -a "$LOG"
		SUMMARY+=("$scenario $verdict FAILED-ASSERTION exit=$rc")
		FAILED=1
	else
		echo "RESULT $scenario = $verdict (exit 0)" | tee -a "$LOG"
		SUMMARY+=("$scenario $verdict")
	fi
	echo "" | tee -a "$LOG"
}

# ---- gap #5: Class.getDeclaredFields() content after a layout-changing redefine (+ two controls)
run fields-declared PASS
run fields-control-noop PASS
run fields-control-unrelated PASS

# ---- reflection method cache (getDeclaredMethods + pre-existing Method handle)
run methods-cache PASS
run methods-control-noop PASS

# ---- enum caches: enumConstants / values / valueOf / EnumMap / EnumSet
run enum-constants PASS
run enum-control-noop PASS
run enum-append "PASS|REJECT"

# ---- MethodHandle (self-healing claim) and VarHandle (documented victim)
run methodhandle PASS
run mh-control-noop PASS
run varhandle "PASS|EXPECTED-VICTIM"

# ---- gap #7: ConstantCallSite / MutableCallSite / VolatileCallSite
run callsite PASS
run callsite-control-noop PASS

# ---- gap #8: real dynamic proxy dispatch and interface evolution
run proxy-dispatch PASS
run proxy-control-noop PASS
run proxy-evolve "PASS|REJECT"

# ---- lambda call site: does a pre-existing / freshly created lambda see the new body?
run lambda PASS
run lambda-control-noop PASS

# ---- gap #6: class-level generic Signature detection (pure bytes) + runtime reading
run classsig-detect KNOWN-GAP
run classsig-runtime PASS

scenarios="${#SUMMARY[@]}"
passes=0
rejects=0
victims=0
gaps=0
for line in "${SUMMARY[@]}"; do
	case "$line" in
		*" PASS"*) passes=$((passes + 1)) ;;
	esac
	case "$line" in
		*" REJECT"*) rejects=$((rejects + 1)) ;;
	esac
	case "$line" in
		*" EXPECTED-VICTIM"*) victims=$((victims + 1)) ;;
	esac
	case "$line" in
		*" KNOWN-GAP"*) gaps=$((gaps + 1)) ;;
	esac
done

echo "########## summary ##########" | tee -a "$LOG"
printf '%s\n' "${SUMMARY[@]}" | tee -a "$LOG"
echo "COUNTS scenarios=$scenarios pass=$passes reject=$rejects expected-victim=$victims known-gap=$gaps failed=$FAILED" | tee -a "$LOG"
echo "SEED = 0 (every scenario is deterministic: fixed fixtures, no randomness)" | tee -a "$LOG"

echo "########## stale / old-call-path readings ##########" | tee -a "$LOG"
grep -E '^OBS .*(STALE|stale|oldInstance|newInstance|oldProxy|newProxy|proxyClass|offset\.staleFlag|enum\.append\.(redefine|valuesLen|BLUEField|valueOfBLUE))' "$LOG" |
	sed 's/^/  /' | tee -a "$LOG"
echo "########## all readings ##########" | tee -a "$LOG"
grep -E '^OBS ' "$LOG" | sed 's/^/  /' | tee -a "$LOG"

if [ "$FAILED" -ne 0 ]; then
	echo "RUNTIMECACHE PROBE FAILED (see $LOG)" | tee -a "$LOG"
	exit 1
fi
echo "RUNTIMECACHE PROBE OK ($scenarios scenarios, $LOG)" | tee -a "$LOG"
