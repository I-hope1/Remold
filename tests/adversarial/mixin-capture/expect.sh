#!/usr/bin/env bash
# What this carrier is *supposed* to look like in this environment, encoded so a merge gate can judge it.
#
#   bash tests/adversarial/mixin-capture/expect.sh    # exit 0 = the carrier is in its known state
#
# `run.sh --strict` exits non-zero on purpose here: the three refusal rows are RED because the carrier asserts a
# refusal that no bare JVM can produce (docs/status.md risks 41 and 42) - the round is accepted, so the row's
# expectations fail. RED (not INCONCLUSIVE) is the honest state: the carrier did judge, and the judgement is that the
# refusal did not happen. This script asserts that state instead of asking the carrier to turn green.
#
# The assertions are deliberately two-sided. If the environment changes (a real host that defines generated inner
# classes, or a reader scan that sees out-of-batch classes), those rows stop being INCONCLUSIVE - and this script then
# FAILS, forcing someone to re-read the carrier rather than letting a stale "known red" quietly rot.
#
# NOT WIRED INTO CI: the adversarial job runs a fixed list (reject / soak / concurrency / runtime-matrix) and does not
# scan the directory, so this carrier is not part of CI yet. It stays known-red until the environment gap closes.
set -uo pipefail
cd "$(dirname "$0")"
OUT="results/logs"
LOG="$OUT/expect-strict.log"
mkdir -p "$OUT"

fail() {
  echo "EXPECT FAIL: $*" >&2
  exit 1
}

bash run.sh --strict > "$LOG" 2>&1
rc=$?
echo "carrier exit=$rc"

# 1. the carrier must stay fail-closed
[ "$rc" -ne 0 ] || fail "run.sh --strict exited 0: either the environment changed or the gate was relaxed"
[ "$rc" -ne 3 ] || fail "run.sh --strict exited 3: the artefacts are stale, so nothing was judged this round"

# 2. freshness must have been confirmed by the product's own build stamp, and nothing may have refused to judge.
# The line is produced by the pre-flight stamp gate, so `stamp=FRESH` means the loaded product named itself and agreed
# with this workspace - not that some mtime comparison happened to be quiet.
grep -q '^artefacts: agent.jar sha256=[0-9a-f]* stamp=FRESH via=' "$LOG" \
  || fail "no stamp-confirmed freshness line: the carrier refused to judge, which is not the known state"
grep -q '^INV3B-INCONCLUSIVE' "$LOG" \
  && fail "the carrier refused the round (stale product, missing stamp, ambiguous product, stale probe classes): reading unnameable bytes is not an acceptable current state"

# 3. exactly the three refusal rows are RED (refusal never happened here), and the lifecycle row is GREEN
row_state() {
  awk -v row="$1" '$1 == row { print $3 }' "$LOG" | tail -1
}
for row in legal-baseline reject-only reject-then-legal; do
  state="$(row_state "$row")"
  [ "$state" = "RED" ] \
    || fail "row $row is '$state', expected RED (refusal not constructible here: docs/status.md risks 41/42)."
    # A GREEN here means the environment can now produce a refusal - re-read the carrier instead of trusting this file.
done
state="$(row_state capture-lifecycle)"
[ "$state" = "GREEN" ] || fail "row capture-lifecycle is '$state', expected GREEN"

red="$(awk '$3 == "RED" { print $1 }' "$LOG" | wc -l | tr -d ' ')"
[ "$red" = "3" ] || fail "expected exactly 3 RED rows, saw $red"
inconclusive="$(awk '$3 == "INCONCLUSIVE" { print $1 }' "$LOG" | wc -l | tr -d ' ')"
[ "$inconclusive" = "0" ] || fail "unexpected INCONCLUSIVE rows ($inconclusive): the carrier could not judge at all"

echo "EXPECT OK: 3 rows RED (refusal not constructible here - known gap), capture-lifecycle GREEN, freshness confirmed by stamp"
