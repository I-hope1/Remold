#!/usr/bin/env bash
# MX-INV-3-R3 row dispatcher: each row owns its own directory and its own declared exit code.
#   0 = the row holds, 4 = NOT_CONSTRUCTED, 5 = INCONCLUSIVE, 1 = the row failed.
# Usage: run.sh [--list] [--only <row>]
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
ROWS="c7 c6 m7"

case "${1:-}" in
	--list) printf '%s\n' $ROWS; exit 0 ;;
	--only) ROWS="${2:-}"; [ -n "$ROWS" ] || { echo "RESULT FAIL: --only needs a row name"; exit 1; } ;;
	"") ;;
	*) echo "RESULT FAIL: unknown argument $1"; exit 1 ;;
esac

worst=0
for row in $ROWS; do
	script="$HERE/$row/check.sh"
	if [ ! -x "$script" ]; then
		echo "NOT_CONSTRUCTED $row: no check.sh in $HERE/$row"
		[ "$worst" -lt 4 ] && worst=4
		continue
	fi
	"$script"; rc=$?
	case $rc in
		0) echo "ROW $row: PROVEN" ;;
		4) echo "ROW $row: NOT_CONSTRUCTED"; [ "$worst" -lt 4 ] && worst=4 ;;
		5) echo "ROW $row: INCONCLUSIVE"; [ "$worst" -eq 0 ] && worst=5 ;;
		*) echo "ROW $row: FAILED (rc=$rc)"; worst=1 ;;
	esac
done

case $worst in
	0) echo "RESULT PASS"; exit 0 ;;
	1) echo "RESULT FAIL"; exit 1 ;;
	4) echo "RESULT NOT_CONSTRUCTED"; exit 4 ;;
	*) echo "RESULT INCONCLUSIVE"; exit 5 ;;
esac
