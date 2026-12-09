#!/usr/bin/env bash
# C7: does a rejected mixin template advance LAST_RELOADED_BYTES?
#
# The snapshot here is MixinHotSwap.LAST_RELOADED_BYTES: the source-level bytes of the last SUCCESSFUL reload, read by
# alreadyReloaded() to skip a reload of identical bytes. So "not advanced" is externally observable after the fact:
# resubmit the rejected candidate and watch whether the product treats it as new work or as already done.
#
# Checked here (real, mechanical): the owner, the single write site, and that the write sits after the failure paths.
# Not checked here: the rejection itself. It needs a mixin template reload refused by the redefine path's layout gate,
# which runs inside the agent against a live Mixin transformer; driving LAST_RELOADED_BYTES by hand instead would be a
# fabricated snapshot, which is exactly what this campaign forbids.
#
# Exit codes: 0 = PROVEN, 4 = NOT_CONSTRUCTED (declared), 5 = INCONCLUSIVE, 1 = a checked fact failed.
set -u

ROOT="$(cd "$(dirname "$0")/../../../.." && pwd)"
HOTSWAP="$ROOT/plugin-mixin/src/remold/mixin/MixinHotSwap.java"

fail=0
say_fail() { echo "FAIL c7: $1"; fail=1; }

# 1. Ownership and shape: one map from mixin dot name to the source-level bytes of the last successful reload.
grep -q 'private static final Map<String, byte\[\]> LAST_RELOADED_BYTES = new java.util.concurrent.ConcurrentHashMap<>();' "$HOTSWAP" \
	|| say_fail "LAST_RELOADED_BYTES is gone or no longer a ConcurrentHashMap of dot name to bytes"

# 2. Exactly one write site, and it is the success path (after the rejection-capable work, not before it).
puts=$(grep -c 'LAST_RELOADED_BYTES.put(' "$HOTSWAP")
[ "$puts" = "1" ] || say_fail "expected exactly one write site, found $puts"
put_line=$(grep -n 'LAST_RELOADED_BYTES.put(' "$HOTSWAP" | head -1 | cut -d: -f1)
report_line=$(grep -n 'recordMixinReport(dotClassName, node);' "$HOTSWAP" | head -1 | cut -d: -f1)
pending_line=$(grep -n 'PENDING.addAll(targets);' "$HOTSWAP" | head -1 | cut -d: -f1)
[ -n "$put_line" ] || say_fail "no write site found"
if [ -n "$put_line" ] && [ -n "$report_line" ] && [ "$put_line" -le "$report_line" ]; then
	say_fail "the snapshot is written before the report of a successful reload (put=$put_line report=$report_line)"
fi
if [ -n "$put_line" ] && [ -n "$pending_line" ] && [ "$put_line" -gt "$pending_line" ]; then
	say_fail "the snapshot is written after the batch is queued (put=$put_line pending=$pending_line), so a queued batch could see a stale baseline"
fi

# 3. The consumer: identical bytes are skipped, which is what makes "advanced" and "not advanced" separable.
grep -q 'private static boolean alreadyReloaded(String dotClassName, byte\[\] newMixinBytes) {' "$HOTSWAP" \
	|| say_fail "the consumer alreadyReloaded() is gone, so the snapshot has no observable effect to test"
grep -q 'return last != null && java.util.Arrays.equals(last, newMixinBytes);' "$HOTSWAP" \
	|| say_fail "alreadyReloaded() no longer compares the stored bytes with the submitted ones"

echo "READOUT c7: single write site at MixinHotSwap:$put_line (report at :$report_line, queue at :$pending_line)"
echo "READOUT c7: consumer alreadyReloaded() compares stored bytes with submitted bytes and skips on equality"

[ "$fail" = 0 ] || { echo "RESULT FAIL"; exit 1; }
echo "PASS c7: owner, single write site and consumer of the snapshot are as the C7 argument requires"
echo "NOT_CONSTRUCTED c7: producing the rejection needs a mixin template reload refused inside the agent (live Mixin"
echo "NOT_CONSTRUCTED c7: transformer + target redefine layout gate); no bare-JVM request produces it, and a hand-driven"
echo "NOT_CONSTRUCTED c7: LAST_RELOADED_BYTES would be a fabricated snapshot (exit 4)"
echo "RESULT NOT_CONSTRUCTED"
exit 4
