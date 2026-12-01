#!/usr/bin/env bash
# Single-point mutation: remove the relocation normalisation from the canonical digest. A normally relocated release
# jar must then be judged STALE - i.e. the relocated-jar row goes red, proving that the row is what carries the
# relocation immunity rather than the raw-byte comparison.
set -uo pipefail
cd "$(dirname "$0")"
ROOT="$(cd ../../.. && pwd)"
SRC="$ROOT/tests/src/AgentFreshness.java"
BACKUP="$(mktemp -d)"; trap 'cp "$BACKUP/orig.java" "$SRC" 2>/dev/null; rm -rf "$BACKUP"' EXIT
cp "$SRC" "$BACKUP/orig.java"
BEFORE="$(sha256sum "$SRC" | cut -d' ' -f1)"
python3 - "$SRC" <<'PY'
import io, sys
p = sys.argv[1]
s = io.open(p, encoding="utf-8").read()
anchor = '''			text = text.replace("remold/internal/asm", "org/objectweb/asm");
			text = text.replace("remold.internal/asm", "org.objectweb.asm");'''
if anchor in s:
    s = s.replace(anchor, "			// MUTATED: relocation normalisation removed.", 1)
else:
    old = '''			text = text.replace("remold/internal/asm", "org/objectweb/asm");
			text = text.replace("remold.internal.asm", "org.objectweb.asm");'''
    if old not in s:
        raise SystemExit("anchor not found")
    s = s.replace(old, "			// MUTATED: relocation normalisation removed.", 1)
io.open(p, "w", encoding="utf-8").write(s)
PY
# The probe runs against tests/build/classes, so the mutated source must be recompiled - otherwise the mutation is
# invisible and would survive for the wrong reason (that exact trap cost a batch already: mut-20261201082127-367d).
( cd "$ROOT" && ./gradlew :tests:compileJava --console=plain -q ) || { echo "HARNESS: recompile failed" >&2; exit 3; }
bash run.sh --only relocated-jar > "$BACKUP/mut.log" 2>&1
rc=$?
cp "$BACKUP/orig.java" "$SRC"
( cd "$ROOT" && ./gradlew :tests:compileJava --console=plain -q ) || { echo "HARNESS: restore recompile failed" >&2; exit 3; }
[ "$(sha256sum "$SRC" | cut -d' ' -f1)" = "$BEFORE" ] || { echo "HARNESS: restore mismatch" >&2; exit 3; }
tail -4 "$BACKUP/mut.log"
if [ "$rc" = "1" ]; then echo "MUTATION KILLED (relocated-jar went red)"; exit 0; fi
echo "MUTATION SURVIVED (exit=$rc)" >&2; exit 1
