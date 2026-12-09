#!/usr/bin/env bash
# M7: is a second JVM ever mistaken for the first JVM's session?
#
# The negative control only means something if the product has a channel through which one process can enter another
# process's recovery criterion. This row checks whether such a channel exists at all, because if it does not, then
# "process B is not mistaken for A" is not a property that could be wrong - it is a property nothing can violate.
#
# Exit codes: 0 = PROVEN, 4 = NOT_CONSTRUCTED (declared), 5 = INCONCLUSIVE, 1 = a checked fact failed.
set -u

ROOT="$(cd "$(dirname "$0")/../../../.." && pwd)"
MIXIN_SRC="$ROOT/plugin-mixin/src/remold/mixin"
CORE_SRC="$ROOT/core/src"

fail=0
say_fail() { echo "FAIL m7: $1"; fail=1; }

# 1. bootCount: the identity item the campaign names. Does the product have it?
boot=$(grep -rn "bootCount\|boot_count\|boot\.count" --include=*.java "$CORE_SRC" "$MIXIN_SRC" | wc -l)
echo "READOUT m7: bootCount occurrences in product sources = $boot"

# 2. Session-scoped state: where does it live?
echo "READOUT m7: session-scoped state owners:"
grep -rn "private static final Map<\|private static final Set<" --include=*.java "$MIXIN_SRC" \
	| sed 's/:.*private static final /: /' | head -6

# 3. Cross-process channel from the mixin side: the only channel that could carry one process's session state into
# another's recovery criterion. Write sites elsewhere in core belong to other subsystems and are reported, not judged.
mixin_persist=$(grep -rn "Files.write\|FileOutputStream\|RandomAccessFile\|MappedByteBuffer\|ServerSocket" \
	--include=*.java "$MIXIN_SRC" | wc -l)
core_persist=$(grep -rn "Files.write\|FileOutputStream\|RandomAccessFile\|MappedByteBuffer\|ServerSocket" \
	--include=*.java "$CORE_SRC" | wc -l)
echo "READOUT m7: persistence/IPC sites in mixin sources = $mixin_persist (core, other subsystems = $core_persist)"

# 4. Every mention of "session" in the mixin sources sits inside a message string, i.e. it is wording, not a mechanism.
session_total=$(grep -rn "session" --include=*.java "$MIXIN_SRC" | wc -l)
session_mech=$(grep -rn "session" --include=*.java "$MIXIN_SRC" | grep -v '"' | wc -l)
echo "READOUT m7: 'session' mentions = $session_total, of which not inside a string literal = $session_mech"

[ "$fail" = 0 ] || { echo "RESULT FAIL"; exit 1; }
if [ "$boot" != "0" ] || [ "$mixin_persist" != "0" ] || [ "$session_mech" != "0" ]; then
	echo "INCONCLUSIVE m7: the audit found something the negative control must account for (bootCount=$boot mixin persistence=$mixin_persist"
	echo "INCONCLUSIVE m7: non-log session mentions=$session_mech); re-run the feasibility audit before declaring anything"
	echo "RESULT INCONCLUSIVE"
	exit 5
fi
echo "PASS m7: no bootCount, no persistence/IPC, session state is in-process statics only"
echo "NOT_CONSTRUCTED m7: with no channel from process B into process A's state, a second JVM cannot enter A's recovery"
echo "NOT_CONSTRUCTED m7: criterion at all - the negative control cannot fail, so running it would prove nothing. It needs a"
echo "NOT_CONSTRUCTED m7: product-side cross-process handoff (or a boot identity the product itself records), which does not"
echo "NOT_CONSTRUCTED m7: exist here; a test-side session checker would be a stand-in for the product, not evidence (exit 4)"
echo "RESULT NOT_CONSTRUCTED"
exit 4
