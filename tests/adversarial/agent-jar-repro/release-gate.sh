set -u

HERE=$(cd "$(dirname "$0")" && pwd)
OUT=${1:?usage: release-gate.sh <outdir> <expected-commit> [rounds]}
EXPECTED=${2:?usage: release-gate.sh <outdir> <expected-commit> [rounds]}
ROUNDS=${3:-${ROUNDS:-3}}

mkdir -p "$OUT"
GATE_RECORD="$OUT/gate-record.txt"

# 1. The rounds themselves. A non-zero exit here is already a failure of the release: the three forced
#    rebuilds are not advisory. rc=2 (could not produce evidence) is kept distinct from rc=1 (evidence says
#    the bytes differ) so the CI log never reads "no evidence" as "stable".
bash "$HERE/verify-reproducibility.sh" "$OUT" "$ROUNDS"
rounds_rc=$?
if [ "$rounds_rc" -ne 0 ]; then
	echo "FAIL: the forced rebuild rounds did not pass (rc=$rounds_rc); not publishing"
	printf 'GATE-GATE-PASS false\nGATE-FAILURE rounds_rc=%s\n' "$rounds_rc" > "$GATE_RECORD"
	exit $((rounds_rc == 1 ? 1 : 2))
fi

# 2. The judging rules live in their own script so they can be exercised on fabricated evidence.
exec bash "$HERE/judge-release-evidence.sh" "$OUT" "$EXPECTED"
