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
# produced. **The judgement is the product's own build stamp, read from the product this JVM really loaded** - the
# mtime comparison below is a DIAGNOSTIC reading only and never decides anything:
#   * stamp FRESH + mtime stale is a legitimate state (a jar that was rebuilt from these sources and then copied or
#     touched); refusing it would be a false negative,
#   * stamp STALE + mtime fresh is the dangerous one and mtime cannot see it at all.
# Mixing the two ("stamp_ok && mtime_ok") would leave mtime silently vetoing, so the two readings are printed side by
# side and only the stamp line gates.
[ -f "$JAR" ] || { echo "INCONCLUSIVE: missing $JAR" >&2; exit 3; }
stale="$(find "$ROOT/core/src" -name '*.java' -newer "$JAR" -print -quit 2>/dev/null)"
if [ -n "$stale" ]; then mtime_state="stale(${stale#"$ROOT"/} newer than the jar)"; else mtime_state=fresh; fi

# The judgement's canonical-text diagnostic imports ASM, and the shadow jar relocates ASM to an internal package, so
# compiling tests/src/AgentFreshness.java needs the real asm jar from the Gradle cache. Absent => refuse, never skip.
ASM="$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches" -name 'asm-9*.jar' 2>/dev/null | grep -v sources | head -1)"
[ -n "$ASM" ] || { echo "INCONCLUSIVE: no asm-9*.jar in the Gradle cache (needed to compile tests/src/AgentFreshness.java)" >&2; exit 3; }

# A run that was SIGKILLed cannot clean up after itself, so repair the tree before the first scenario as well: that
# is what makes the next run succeed instead of inheriting an unreadable directory.
restore_all
rm -rf "$B"; mkdir -p "$B"
# Compile the probe (package remold) plus the default-package stamp gate it calls, and compile the ONE judgement
# implementation (`tests/src/AgentFreshness.java`) into the same directory rather than re-implementing it: the carrier
# then needs only the jar and a JBR, and there is still exactly one copy of the rules.
"${JBR}/bin/javac" -proc:none -nowarn -d "$B" -cp "$JAR:$ASM" "$SRC" "$ROOT/tests/src/CarrierStampGate.java" "$ROOT/tests/src/AgentFreshness.java" \
  2>"$OUT/logs/javac.log" || { echo "INCONCLUSIVE: probe does not compile" >&2; exit 3; }

# Pre-flight stamp gate: judge the loaded product once and refuse the round when it cannot be named.
gate_log="$OUT/logs/gate.log"
"${JBR}/bin/java" -cp "$B:$JAR:$ASM" CarrierStampGate preflight r42-reader-coverage > "$gate_log" 2>&1
gate_rc=$?
gate_verdict="$(sed -n 's/^OBS preflight\.gate\.verdict = //p' "$gate_log" | tail -1)"
gate_reason="$(sed -n 's/^OBS preflight\.gate\.reason = //p' "$gate_log" | tail -1)"
gate_via="$(sed -n 's/^OBS preflight\.gate\.via = //p' "$gate_log" | tail -1)"
stamp_git="$(sed -n 's/^OBS preflight\.gate\.reading\.stamp\.git\.sha = //p' "$gate_log" | tail -1)"
stamp_fp="$(sed -n 's/^OBS preflight\.gate\.reading\.stamp\.sources\.fingerprint = //p' "$gate_log" | tail -1)"
head_sha="$(git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo unknown)"
case "$gate_rc" in
  0) ;;
  124) echo "INCONCLUSIVE: the stamp gate timed out (see results/logs/gate.log)" >&2; exit 3;;
  126|127) echo "INCONCLUSIVE: the stamp gate could not start (exit $gate_rc)" >&2; exit 3;;
  *) echo "INCONCLUSIVE: loaded product is ${gate_verdict:-unknown} via ${gate_via:-unknown} (${gate_reason:-no reason}); refusing to judge bytes nobody can name" >&2; exit 3;;
esac
echo "artefacts: checkout.head=$head_sha jar.sha256=$(sha256sum "$JAR" | cut -c1-12) stamp.git.sha=${stamp_git:-unknown} stamp.sources.fingerprint=${stamp_fp:-unknown} via=${gate_via:-unknown} stamp=${gate_verdict:-unknown}"
# Diagnostic only (never a verdict): does mtime agree with the stamp? Both states are legal.
echo "diagnostic: mtime-gate=$mtime_state"

fail=0
inconclusive=0
printf '%-22s %-10s %-10s %-28s %s\n' scenario declared observed cleanup note
for mode in $("${JBR}/bin/java" -cp "$B:$JAR:$ASM" remold.CoverageProbe --list-modes | awk '{print $2}'); do
  work="$OUT/work/$mode"
  restore_all
  rm -rf "$work"; mkdir -p "$work"
  log="$OUT/logs/$mode.log"
  "${JBR}/bin/java" -cp "$B:$JAR:$ASM" remold.CoverageProbe "$mode" "$work" > "$log" 2>&1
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
  # The probe gates itself too (this row's own JVM): 2 means the product could not be named, which is not a row
  # verdict - the carrier refuses the whole round instead of reporting RED (or, worse, GREEN).
  if [ "$rc" -eq 2 ]; then
    observed=INCONCLUSIVE; inconclusive=1
    note="gate refused: $(grep -o 'OBS gate\.[a-z]* = .*' "$log" | head -2 | tr '\n' ' ')${note:+ | $note}"
  elif [ "$rc" -eq 0 ]; then observed=GREEN; else observed=RED; fail=1; fi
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

[ "$inconclusive" -eq 0 ] || { echo "R42-COVERAGE INCONCLUSIVE (the loaded product could not be named)"; exit 3; }
[ "$fail" -eq 0 ] || { echo "R42-COVERAGE FAILED"; exit 1; }
echo "R42-COVERAGE OK"
