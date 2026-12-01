#!/usr/bin/env bash
# The load-bearing thing in this carrier is the fail-closed gate: a Tier B row must NEVER report a judgement it did
# not measure. This mutation makes the blocked row report "judged" anyway (returns no blocker), i.e. it fabricates a
# verdict without a transformer. The row must then leave its declared INCONCLUSIVE outcome and the gate must fail.
set -uo pipefail
cd "$(dirname "$0")"
ROOT="$(cd ../../.. && pwd)"
SRC="$PWD/src/MixinAtProbe.java"
BACKUP="$(mktemp -d)"; trap 'cp "$BACKUP/orig.java" "$SRC" 2>/dev/null; rm -rf "$BACKUP"' EXIT
cp "$SRC" "$BACKUP/orig.java"
BEFORE="$(sha256sum "$SRC" | cut -d' ' -f1)"
python3 - "$SRC" <<'PY'
import io, sys
p = sys.argv[1]
s = io.open(p, encoding="utf-8").read()
old = '''            note("an unrun judgement is never a pass; the declared outcome here is INCONCLUSIVE");
            return why;'''
new = '''            note("an unrun judgement is never a pass; the declared outcome here is INCONCLUSIVE");
            return null;   // MUTATED: report a judgement that was never measured'''
if old not in s:
    raise SystemExit("anchor not found")
io.open(p, "w", encoding="utf-8").write(s.replace(old, new, 1))
PY
bash run.sh --only at-changed-body-same > "$BACKUP/mut.log" 2>&1
rc=$?
cp "$BACKUP/orig.java" "$SRC"
[ "$(sha256sum "$SRC" | cut -d' ' -f1)" = "$BEFORE" ] || { echo "HARNESS: restore mismatch" >&2; exit 3; }
tail -3 "$BACKUP/mut.log"
# The probe is recompiled by run.sh on every invocation, so the mutation is really executed (the AF-X01 trap).
if [ "$rc" != "0" ]; then echo "MUTATION KILLED (the row left its declared inconclusive outcome)"; exit 0; fi
echo "MUTATION SURVIVED (exit=$rc)" >&2; exit 1
