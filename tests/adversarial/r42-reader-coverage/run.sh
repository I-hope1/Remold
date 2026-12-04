#!/usr/bin/env bash
# Runs the R42 reader-coverage probe once per scenario, in its own JVM, and prints the readings the batch records.
#
# The carrier touches permissions on purpose (a root the scan cannot enumerate, a class file it cannot read), so it
# also owns the cleanup: a directory left at mode 200 makes the whole worktree undeletable long after the run, and
# that is not something a later reader can repair. Three layers, each covering an exit path the others cannot:
#   - the probe restores permissions and deletes its own work tree (success / assertion failure / exception,
#     plus a shutdown hook for System.exit and signals),
#   - this script repairs the tree through EXIT/INT/TERM so an interrupted or half-dead run still leaves it cleanable,
#   - before the first scenario and after every scenario the script repairs and then asserts there is no residue.
set -uo pipefail
cd "$(dirname "$0")"
# The carrier is fail-closed on its own: it refuses to judge when the artefacts are stale (exit 3) and exits non-zero
# when any scenario is red. --strict is accepted so the merge gate can call the same command as the other carriers.
for arg in "$@"; do
  case "$arg" in
    --strict) : ;;
    *) echo "usage: $0 [--strict]" >&2; exit 2 ;;
  esac
done
ROOT="$(cd ../../.. && pwd)"
JBR="${JBR_HOME:-/opt/idea/jbr}"
JAR="$ROOT/core/build/libs/remold-agent.jar"
OUT="results"
SRC="src/remold/CoverageProbe.java"
B="$OUT/build"

# Any path that made something unreadable must be undone: a directory at mode 200 makes the checkout undeletable.
# `chmod -R u+rwX` alone is not enough for directories that lost u+x, hence the explicit directory pass.
restore_all() {
  [ -d "$OUT" ] || return 0
  chmod -R u+rwX "$OUT" 2>/dev/null || true
  find "$OUT" -type d -exec chmod u+rwx {} + 2>/dev/null || true
}
trap 'restore_all' EXIT
trap 'restore_all; exit 130' INT TERM

mkdir -p "$OUT/logs"

# Freshness is a precondition, not a formality: the probe must read the classes and the log line that this checkout
# produced. If core sources moved on and the jar was not rebuilt, the readings belong to different bytes.
[ -f "$JAR" ] || { echo "INCONCLUSIVE: missing $JAR" >&2; exit 3; }
stale="$(find "$ROOT/core/src" -name '*.java' -newer "$JAR" -print -quit 2>/dev/null)"
[ -z "$stale" ] || { echo "INCONCLUSIVE: $stale is newer than $JAR" >&2; exit 3; }

# A run that was SIGKILLed cannot clean up after itself, so repair the tree before the first scenario as well: that
# is what makes the next run succeed instead of inheriting an unreadable directory.
restore_all
rm -rf "$B"; mkdir -p "$B"
"${JBR}/bin/javac" -proc:none -nowarn -d "$B" -cp "$JAR" "$SRC" \
  2>"$OUT/logs/javac.log" || { echo "INCONCLUSIVE: probe does not compile" >&2; exit 3; }

echo "artefacts: jar mtime=$(date -r "$JAR" '+%Y-%m-%d %H:%M:%S') sha256=$(sha256sum "$JAR" | cut -c1-12)"

fail=0
printf '%-22s %-10s %-10s %-28s %s\n' scenario declared observed cleanup note
for mode in $("${JBR}/bin/java" -cp "$B:$JAR" remold.CoverageProbe --list-modes | awk '{print $2}'); do
  work="$OUT/work/$mode"
  restore_all
  rm -rf "$work"; mkdir -p "$work"
  log="$OUT/logs/$mode.log"
  "${JBR}/bin/java" -cp "$B:$JAR" remold.CoverageProbe "$mode" "$work" > "$log" 2>&1
  rc=$?
  coverage="$(grep -o 'stage=completed[^\n]*' "$log" | head -1)"
  note="$coverage"
  if grep -q 'neverScanned=\[[^]]' "$log"; then
    note="$note neverScanned=$(grep -o 'neverScanned=\[[^]]*\]' "$log" | head -1)"
  fi
  [ -n "$coverage" ] || note="$(grep -o 'stage=abort[^\n]*' "$log" | head -1)"
  [ -n "$note" ] || note="(no coverage line)"
  # The probe reports its own cleanup; do not take it on faith - repair, then check nothing survived.
  cleanup="$(grep -o 'cleanup=[a-z]* removal=[a-z-]*' "$log" | head -1)"
  case "$cleanup" in
    cleanup=ok*) ;;
    "") echo "RESIDUE-CHECK: $mode printed no cleanup reading" >&2; fail=1; cleanup="(none reported)";;
    *) echo "RESIDUE-CHECK: $mode could not clean up ($cleanup)" >&2; fail=1;;
  esac
  restore_all
  if [ -e "$work" ]; then
    echo "RESIDUE-CHECK: $work survived the $mode run (permissions were not restored)" >&2
    fail=1
  fi
  if [ "$rc" -eq 0 ]; then observed=GREEN; else observed=RED; fail=1; fi
  printf '%-22s %-10s %-10s %-28s %s\n' "$mode" green "$observed" "$cleanup" "$note"
done

restore_all
leftover="$(find "$OUT/work" -mindepth 1 -maxdepth 1 2>/dev/null | head -1)"
[ -z "$leftover" ] || { echo "RESIDUE-CHECK: $leftover was left behind" >&2; fail=1; }

# Self-check, end to end: copy everything this run produced and delete the copy. Copying preserves the modes, so a
# directory left at 200 makes `cp -a` fail and a directory left unwritable makes `rm -rf` fail - the two forms of
# residue that made the integration worktree undeletable. This is a real removal, not a chmod call.
copy_root="$(mktemp -d)"
copy="$copy_root/results-copy"
if cp -a "$OUT" "$copy" 2>/dev/null; then
  rm -rf "$copy"
  if [ -e "$copy" ]; then
    echo "DELETABLE: FAIL - a copy of $OUT survived rm -rf" >&2
    fail=1
  else
    echo "DELETABLE: ok - a copy of $OUT was removed with rm -rf"
  fi
else
  echo "DELETABLE: FAIL - cannot copy $OUT (an unreadable directory is still in it)" >&2
  fail=1
fi
rm -rf "$copy_root" 2>/dev/null || true

[ "$fail" -eq 0 ] || { echo "R42-COVERAGE FAILED"; exit 1; }
echo "R42-COVERAGE OK"
