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
exit 4
