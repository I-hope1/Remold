#!/usr/bin/env bash
# MX-INV-3-R2 mixed-batch carrier.
#
# Honest scope: the per-target product contract is checked against the sources below, but the "one rejected, one
# merged" fixture is NOT_CONSTRUCTED - the only reachable rejection in a bare JVM is the layout rejection from core,
# while the Rejected target this batch needs is the synthetic-inner-class gate, which only runs for a synthetic class
# the platform already defined and loaded. See docs/adversarial/29-mxin3-r2-mixed-batch.md.
#
# Exit codes: 0 = every row holds; 3 = at least one row is NOT_CONSTRUCTED (fail-closed, never green); 1 = a checked
# row failed.
set -u

ROOT="$(cd "$(dirname "$0")/../../.." && pwd)"
HOTSWAP="$ROOT/plugin-mixin/src/remold/mixin/MixinHotSwap.java"
INNER="$ROOT/plugin-mixin/src/remold/mixin/MixinInnerClassHotSwap.java"
ONLY=""
[ "${1:-}" = "--only" ] && ONLY="${2:-}"
[ "${1:-}" = "--list" ] && { printf '%s\n' contract-per-target contract-round-reset gate-needs-loaded-synthetic m2-kill m5-kill m6-kill m7-process-split; exit 0; }

fail=0
not_constructed=0
run_row() {
	name="$1"; shift
	[ -n "$ONLY" ] && [ "$ONLY" != "$name" ] && return 0
	"$@"
}

# 1. The batch is processed target by target: one rejected target must not stop the rest.
row_contract_per_target() {
	grep -q 'for (String name : batch)' "$HOTSWAP" || { echo "FAIL $1: no per-target loop"; return 1; }
	grep -q 'boolean ok = RemoldAgent.redefineDynamic(targetClass, originalBytes)' "$HOTSWAP" \
		|| { echo "FAIL $1: redefine is not issued per target"; return 1; }
	echo "PASS contract-per-target: the batch loop redefines each target independently"
}

# 2. Every round re-evaluates a blocked host instead of inheriting the block.
row_contract_round_reset() {
	grep -q 'if (MixinInnerClassHotSwap.isBlocked(name)) {' "$HOTSWAP" || { echo "FAIL $1: no per-round block check"; return 1; }
	grep -q 'MixinInnerClassHotSwap.clearBlocked(name);' "$HOTSWAP" || { echo "FAIL $1: no per-round unblock"; return 1; }
	grep -q 'private static final Set<String> PENDING = new LinkedHashSet<>()' "$HOTSWAP" \
		|| { echo "FAIL $1: PENDING is not a LinkedHashSet, so repeated captures would no longer be a no-op"; return 1; }
	echo "PASS contract-round-reset: blocked is re-evaluated per round and repeated captures dedupe"
}

# 3. The gate that rejects is the one this batch needs - and it needs a loaded synthetic class.
row_gate_needs_loaded_synthetic() {
	grep -q 'static boolean redefineSyntheticSafely(Instrumentation inst, Class<?> live, String name, byte\[\] bytes,' "$INNER" \
		|| { echo "FAIL $1: the synthetic gate signature changed"; return 1; }
	grep -q 'if (inst == null || live == null || bytes == null) {' "$INNER" \
		|| { echo "FAIL $1: the gate's precondition on 'live' changed"; return 1; }
	grep -q 'private static void blockHost(String hostDotName, String syntheticName, String why)' "$INNER" \
		|| { echo "FAIL $1: BLOCKED is no longer set from here"; return 1; }
	echo "PASS gate-needs-loaded-synthetic: rejection requires a synthetic class the platform defined and loaded"
}

row_not_constructed() {
	echo "NOT_CONSTRUCTED $1: $2"
	not_constructed=$((not_constructed + 1))
}

results=0
run_row contract-per-target row_contract_per_target || results=1
run_row contract-round-reset row_contract_round_reset || results=1
run_row gate-needs-loaded-synthetic row_gate_needs_loaded_synthetic || results=1
run_row m2-kill row_not_constructed m2-kill "needs a Rejected target, which needs the synthetic gate above to run on a loaded synthetic class"
run_row m5-kill row_not_constructed m5-kill "same precondition as m2-kill"
run_row m6-kill row_not_constructed m6-kill "same precondition as m2-kill"
run_row m7-process-split row_not_constructed m7-process-split "its first step is the rejection the rows above cannot construct; two bare processes differing in pid alone would prove nothing about session identity"

if [ "$results" != 0 ]; then
	echo "RESULT FAIL"
	exit 1
fi
if [ "$not_constructed" != 0 ]; then
	echo "RESULT INCONCLUSIVE ($not_constructed row(s) NOT_CONSTRUCTED; this is not a pass)"
	exit 3
fi
echo "RESULT PASS"
