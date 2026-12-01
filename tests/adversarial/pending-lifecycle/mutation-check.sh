#!/usr/bin/env bash
# Mutation check for the IF-X11 pending-lifecycle probe.
#
# This batch must not change production semantics, so the two defects are injected at the probe's single contact
# point with the product - the sweep and the ledger writers it calls - and the rows declared green must go red:
#
#   M1  the TTL sweep drops the patch without booking the unwritten fields  -> ttl-expired must go RED
#   M2  the sweep ignores the TTL and drops a still-live patch               -> ttl-live-control must go RED
#
# Applied to a backup copy, rebuilt, run, restored byte for byte (sha256 checked).
# Exit 0 only when both are killed; 1 when one survives; 3 on a harness problem.
set -uo pipefail
cd "$(dirname "$0")"

SRC="$PWD/src/pending/PendingLifecycleProbe.java"
BACKUP="$(mktemp -d)"
trap 'cp "$BACKUP/orig.java" "$SRC" 2>/dev/null; rm -rf "$BACKUP"' EXIT

cp "$SRC" "$BACKUP/orig.java"
sha_before="$(sha256sum "$SRC" | cut -d' ' -f1)"

apply() {
  python3 - "$SRC" "$1" <<'PY'
import io
import sys

path, which = sys.argv[1], sys.argv[2]
text = io.open(path, encoding="utf-8").read()

if which == "M1":
    # Simulate "TTL expired, patch dropped, debt forgotten": the sweep is replaced by a bare removal.
    anchor = """        InitFix.setPendingTtlNanos(0L);              // expire immediately, restored in main's finally
        InitFix.sweepStalePatches();"""
    mutant = """        InitFix.setPendingTtlNanos(0L);              // expire immediately, restored in main's finally
        // MUTATED: the patch is dropped but its unwritten fields are never booked.
        try {
            Map<?, ?> map = pendingMap();
            synchronized (map) {
                map.remove(host);
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }"""
else:
    # Simulate "the sweep ignores the TTL and drops a patch that is still live" - premature cleanup, a different
    # failure mode from M1 (a forgotten booking on a legitimate expiry).
    anchor = """        InitFix.setPendingTtlNanos(DEFAULT_TTL_NANOS);   // the production default, explicitly
        InitFix.sweepStalePatches();"""
    mutant = """        InitFix.setPendingTtlNanos(DEFAULT_TTL_NANOS);   // the production default, explicitly
        // MUTATED: the sweep drops a live patch as if the TTL had already passed.
        try {
            Map<?, ?> map = pendingMap();
            synchronized (map) {
                map.remove(host);
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }"""

if anchor not in text:
    raise SystemExit("anchor not found for %s - update mutation-check.sh" % which)
text = text.replace(anchor, mutant, 1)
io.open(path, "w", encoding="utf-8").write(text)
PY
}

restore() {
  cp "$BACKUP/orig.java" "$SRC"
  if [ "$(sha256sum "$SRC" | cut -d' ' -f1)" != "$sha_before" ]; then
    echo "HARNESS: restore did not reproduce the original bytes" >&2
    exit 3
  fi
}

run_case() { # <id> <row> <expected: red|green>
  local name="$1" row="$2" expect="$3"
  apply "$name"
  bash run.sh --only "$row" > "$BACKUP/$name.log" 2>&1
  local rc=$?
  restore
  local table observed
  table="$(grep -E "^$row " "$BACKUP/$name.log" | tail -1)"
  observed="$(printf '%s' "$table" | awk '{print $3}')"
  local red
  red="$(grep -h ' = FAIL: ' results/logs/"$row".log 2>/dev/null | sed 's/^OBS [^ ]* = FAIL: //' | head -2)"
  echo "MUTATION $name ($row) exit=$rc observed=${observed:-none}"
  echo "  $table"
  printf '%s\n' "$red" | sed 's/^/  red: /'
  if [ "$observed" = "RED" ]; then
    echo "MUTATION $name KILLED (the row went red)"
    return 0
  fi
  echo "MUTATION $name SURVIVED - the row stayed $observed with the defect injected" >&2
  return 1
}

killed=0
survived=0
run_case M1 ttl-expired red && killed=$((killed + 1)) || survived=$((survived + 1))
run_case M2 ttl-live-control red && killed=$((killed + 1)) || survived=$((survived + 1))

echo "mutation-check: killed=$killed survived=$survived"
[ "$survived" -eq 0 ] || exit 1
exit 0
