#!/usr/bin/env bash
# Judge a reproducibility evidence directory: is it enough to release from, and if so, which jar?
#
# Split out of release-gate.sh on purpose. The rounds need three real builds and take minutes; the judging
# rules are pure text-and-hash arithmetic over the evidence and can therefore be exercised on fabricated
# evidence by selftest.py. A failure rule that is only ever run against good evidence has not been tested.
#
# Usage: judge-release-evidence.sh <outdir> <expected-commit>
# Exit: 0 = may publish <outdir>/gate-out/remold-agent.jar, 1 = a reading is negative, 2 = evidence unusable
set -u

OUT=${1:?usage: judge-release-evidence.sh <outdir> <expected-commit>}
EXPECTED=${2-}

GATE_RECORD="$OUT/gate-record.txt"
GATE_OUT="$OUT/gate-out"

die() { # die <code> <failure-line> <message...>
	code=$1
	line=$2
	shift 2
	printf 'GATE-GATE-PASS false\n%s\n' "$line" > "$GATE_RECORD"
	echo "FAIL: $*"
	exit "$code"
}

case "$EXPECTED" in
	'' | unknown | UNKNOWN)
		die 2 "GATE-FAILURE expected-commit-unknown" \
			"the expected commit is unknown; refusing to certify a release against no commit"
		;;
esac

rm -rf "$GATE_OUT"
mkdir -p "$GATE_OUT"

[ -f "$OUT/record.txt" ] || die 2 "GATE-FAILURE no-record" \
	"$OUT/record.txt is missing; the record is the only carrier of VALIDATED-SHA"

VALIDATED=$(sed -n 's/^VALIDATED-SHA //p' "$OUT/record.txt" | head -n 1)
case "$VALIDATED" in
	'' | unknown)
		die 2 "GATE-FAILURE no-validated-sha" \
			"VALIDATED-SHA is missing from $OUT/record.txt; the evidence cannot identify its commit"
		;;
esac
[ "$VALIDATED" = "$EXPECTED" ] || die 1 \
	"GATE-FAILURE validated-sha-mismatch validated=$VALIDATED expected=$EXPECTED" \
	"VALIDATED-SHA ($VALIDATED) is not the release commit ($EXPECTED). A stable archive built from another commit says nothing about this release."

ROUND_JAR="$OUT/r1/agent.jar"
[ -f "$ROUND_JAR" ] || die 2 "GATE-FAILURE no-round-jar" \
	"$ROUND_JAR is missing; there is no round-1 artefact to publish"

ROUND_SHA=$(sha256sum "$ROUND_JAR" | cut -d' ' -f1)
RECORDED_R1=$(sed -n 's/.*ROUND r1 whole_sha256=\([0-9a-f]\{64\}\).*/\1/p' "$OUT/record.txt" | head -n 1)
if [ -z "$RECORDED_R1" ]; then
	# record.py prints `ROUND rN whole_sha256=...`; fall back to facts.txt if that layout ever moves, and fail
	# closed rather than quietly skipping the comparison.
	RECORDED_R1=$(sed -n 's/^\([0-9a-f]\{64\}\) agent\.jar$/\1/p' "$OUT/r1/facts.txt" 2>/dev/null | head -n 1)
fi
[ -n "$RECORDED_R1" ] || die 2 "GATE-FAILURE no-recorded-round-hash" \
	"could not read round 1's whole-archive SHA-256 out of the record; refusing to promote a jar whose identity nothing independently states"

[ "$ROUND_SHA" = "$RECORDED_R1" ] || die 1 \
	"GATE-FAILURE round-jar-hash-mismatch r1=$ROUND_SHA recorded=$RECORDED_R1" \
	"r1/agent.jar hashes to $ROUND_SHA but the record says $RECORDED_R1"

cp "$ROUND_JAR" "$GATE_OUT/remold-agent.jar"
cp "$OUT/record.txt" "$GATE_OUT/record.txt"
[ -f "$OUT/entry-content.tsv" ] && cp "$OUT/entry-content.tsv" "$GATE_OUT/entry-content.tsv"

PROMOTED_SHA=$(sha256sum "$GATE_OUT/remold-agent.jar" | cut -d' ' -f1)
[ "$PROMOTED_SHA" = "$ROUND_SHA" ] || die 1 \
	"GATE-FAILURE promoted-copy-mismatch promoted=$PROMOTED_SHA r1=$ROUND_SHA" \
	"the promoted copy hashes to $PROMOTED_SHA, not $ROUND_SHA"

ROUND_LINES=$(grep -c '^ROUND r[0-9]* whole_sha256=' "$OUT/record.txt" 2>/dev/null || true)
ROUND_LINES=${ROUND_LINES:-0}
# The release gate needs the full three rounds. Two rounds that happen to agree still cannot distinguish a
# stable archive from one that only repeated because something was cached; the count is part of the evidence,
# not a detail of how it was collected.
if [ "$ROUND_LINES" -lt 3 ]; then
	die 1 "GATE-FAILURE rounds-too-few rounds=$ROUND_LINES required=3" \
		"the record carries $ROUND_LINES round(s); the release gate requires 3 forced rebuilds"
fi
{
	echo "GATE-GATE-PASS true"
	echo "EXPECTED-SHA $EXPECTED"
	echo "VALIDATED-SHA $VALIDATED"
	echo "ROUNDS ${ROUND_LINES:-0}"
	echo "AGENT-JAR-SHA256 $PROMOTED_SHA"
	echo "AGENT-JAR-PATH gate-out/remold-agent.jar"
	grep '^ROUND r[0-9]* whole_sha256=' "$OUT/record.txt" || true
} > "$GATE_RECORD"

cat "$GATE_RECORD"
echo "RELEASE-GATE PASS: publishing gate-out/remold-agent.jar (sha256=$PROMOTED_SHA) built from $EXPECTED"
