#!/usr/bin/env bash
# Single-point mutations of the *judgement itself*: what carries each row's verdict?
#
#   M1  drop the sources axis      -> `source-newer-than-jar` must go red (a jar built before the sources
#                                     moved on is only visible through the source fingerprint);
#   M2  drop the product axis      -> `stale-stamp` must go red (a stamp that does not describe the product
#                                     it shipped in is only visible by hashing the product's own bytes).
#
# Both rounds recompile tests/src first: the probe is compiled against tests/build/classes, so a mutated
# judgement that is never recompiled would "survive" for the wrong reason (that exact trap cost a batch
# already: mut-20261201082127-367d). The source is restored byte-for-byte and verified by sha256.
set -uo pipefail
cd "$(dirname "$0")"
ROOT="$(cd ../../.. && pwd)"
SRC="$ROOT/tests/src/AgentFreshness.java"
BACKUP="$(mktemp -d)"
trap 'cp "$BACKUP/orig.java" "$SRC" 2>/dev/null; rm -rf "$BACKUP"' EXIT
cp "$SRC" "$BACKUP/orig.java"
BEFORE="$(sha256sum "$SRC" | cut -d' ' -f1)"

recompile() {
  ( cd "$ROOT" && ./gradlew :tests:compileJava --console=plain -q ) || return 1
}

# mutate <label> <python replacement snippet>; then run one row and require exit 1 (MISMATCH).
mutate() {
  local label="$1" row="$2" script="$3"
  cp "$BACKUP/orig.java" "$SRC"
  python3 - "$SRC" <<PY
import io, sys
p = sys.argv[1]
s = io.open(p, encoding="utf-8").read()
$script
io.open(p, "w", encoding="utf-8").write(s)
PY
  if [ $? -ne 0 ]; then
    echo "HARNESS: $label mutation anchor not found" >&2
    cp "$BACKUP/orig.java" "$SRC"
    return 3
  fi
  recompile || { echo "HARNESS: $label recompile failed" >&2; cp "$BACKUP/orig.java" "$SRC"; return 3; }
  bash run.sh --only "$row" > "$BACKUP/$label.log" 2>&1
  local rc=$?
  cp "$BACKUP/orig.java" "$SRC"
  recompile || { echo "HARNESS: $label restore recompile failed" >&2; return 3; }
  [ "$(sha256sum "$SRC" | cut -d' ' -f1)" = "$BEFORE" ] || {
    echo "HARNESS: $label restore mismatch" >&2; return 3; }
  tail -3 "$BACKUP/$label.log"
  if [ "$rc" = "1" ]; then
    echo "$label: KILLED ($row went red)"
    return 0
  fi
  echo "$label: SURVIVED ($row exit=$rc)" >&2
  return 1
}

SOURCES_AXIS='
old = """\t\t} else if (!workspaceFingerprint.equals(fields.get(\"stamp.sources.fingerprint\"))) {
\t\t\tstale.add(\"sources\");
\t\t}"""
new = """\t\t}
\t\t// MUTATED: the sources axis was removed."""
if old not in s:
    raise SystemExit("anchor not found")
s = s.replace(old, new, 1)'

PRODUCT_AXIS='
old = """\t\t\t\tif (!declaredProduct.equals(actual)) stale.add(\"product\");"""
new = """\t\t\t\t// MUTATED: the product axis was removed."""
if old not in s:
    raise SystemExit("anchor not found")
s = s.replace(old, new, 1)'

failures=0
mutate "m1-sources-axis" "source-newer-than-jar" "$SOURCES_AXIS" || failures=$((failures + 1))
mutate "m2-product-axis" "stale-stamp" "$PRODUCT_AXIS" || failures=$((failures + 1))

echo "mutation-check: killed=$((2 - failures)) survived=$failures"
[ "$failures" -eq 0 ] || exit 1
