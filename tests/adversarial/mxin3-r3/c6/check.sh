#!/usr/bin/env bash
# C6 order oracle (R3A). Contract text is in docs/adversarial/23-mx-inv3-state-contract.md row C6.
#
# What this row can decide today, and what it cannot:
#   * it CAN confirm the contract wording and the container facts that the current matrix row cites;
#   * it CANNOT yet produce the two independent readings C6 needs (declared order as expected, redefine call
#     order as observed), because that requires a multi-target flush harness that does not exist in this tree.
#     Rather than fake it, the row exits 4 with INCONCLUSIVE: and names the missing piece.
set -u

REPO_ROOT=$(cd "$(dirname "$0")/../../../.." && pwd)
DOC="$REPO_ROOT/docs/adversarial/23-mx-inv3-state-contract.md"
SWAP="$REPO_ROOT/plugin-mixin/src/remold/mixin/MixinHotSwap.java"
ONLY="${1:-}"

fail=0

echo "== C6 contract wording"
line=$(grep -n '^| C6 ' "$DOC" | head -1)
echo "contract.row=$line"
case "$line" in
  *去重*按首次出现顺序*) echo "contract.statesOrder=true" ;;
  *) echo "contract.statesOrder=false"; fail=1 ;;
esac

echo "== structural facts the matrix row cites"
grep -n 'PENDING = new LinkedHashSet<>' "$SWAP" | head -1
grep -n 'PENDING_INNER = new LinkedHashMap<>' "$SWAP" | head -1
p=$(grep -c 'PENDING = new LinkedHashSet<>' "$SWAP")
i=$(grep -c 'PENDING_INNER = new LinkedHashMap<>' "$SWAP")
echo "structure.pending.linkedHashSet=$p structure.pendingInner.linkedHashMap=$i"
[ "$p" -ge 1 ] && [ "$i" -ge 1 ] || fail=1

echo "== the product entry that enqueues targets (verified, not guessed)"
SWAP0="$REPO_ROOT/plugin-mixin/src/remold/mixin/MixinHotSwap.java"
entry=$(grep -c 'public static boolean handleIfMixin' "$SWAP0")
echo "product.enqueueEntry.handleIfMixin=$entry"
[ "$entry" -ge 1 ] || { echo "ASSERTION FAILED: the enqueue entry moved; re-derive the fixture driver."; exit 1; }

echo "== does the execution order equal the capture-list order?"
SWAP2="$REPO_ROOT/plugin-mixin/src/remold/mixin/MixinHotSwap.java"
snap=$(grep -c 'batch = new ArrayList<>(PENDING)' "$SWAP2")
loop=$(grep -c 'for (String name : batch)' "$SWAP2")
echo "flush.snapshotFromPending=$snap flush.executesSnapshot=$loop"
if [ "$snap" -ge 1 ] && [ "$loop" -ge 1 ]; then
  echo "flush.orderRelation=identical(the loop iterates a copy of the captured list, so the two orders cannot diverge)"
else
  echo "flush.orderRelation=changed(the loop no longer iterates the snapshot; re-derive the oracle)"
  exit 1
fi

echo "== carrier survey (paths verified, not guessed)"
for p in tests/adversarial/mx-inv3-r2/run.sh tests/adversarial/pending-lifecycle/run.sh tests/adversarial/mixin-capture/run.sh; do
  if [ -f "$REPO_ROOT/$p" ]; then echo "carrier.present=$p"; else echo "carrier.absent=$p"; fi
done
# What each one can actually do for C6, verified by reading it:
#   mx-inv3-r2        : source-grep contract rows, no runtime sequence
#   pending-lifecycle : per-row sub-JVM real agent, but it drives the CORE patch ledger, not MixinHotSwap's
#                       capture list, so it cannot observe capture-list order
#   mixin-capture     : real Mixin session, single host, no multi-target flush
echo "carrier.multiTargetFlush=none"

echo "== the input this Oracle must go red on (specified, not yet executable)"
cat <<'TXT'
declared order  : B then A
trigger order   : A first, B second
=> capture list (the subject) would read B,A while the runtime trace reads A,B
=> the assertion "trace == declared" is FALSE, so the row must exit 1. If it stays green on this input, the Oracle is
   measuring something else (e.g. the trace twice, or the capture list twice) and constrains nothing.
TXT

echo "== the two independent readings C6 still needs"
cat <<'TXT'
expected  = the order the fixture DECLARES its targets (a constant in the fixture, not read back from PENDING)
observed  = the order flushPendingTargets actually redefines them (business trace, not the internal set)
handler   = the order the patch handlers execute; kept as a THIRD column so injection order is never mistaken for
            capture order
TXT

if [ "$fail" -ne 0 ]; then
  echo "ASSERTION FAILED: the contract or the structure this row relies on changed."
  exit 1
fi

echo "INCONCLUSIVE: C6 states an order (contract.statesOrder=true) and the containers are ordered, but this tree has"
echo "  no multi-target flush harness, so neither the declared-order reading nor the redefine-order reading exists."
echo "  Building one is the next step; see docs/adversarial/39-mxin3-r3-c6-order.md."
exit 5
