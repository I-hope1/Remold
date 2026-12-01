#!/usr/bin/env bash
# Two single-point mutations of the carrier, both aimed at the claim this batch actually makes: the judgement only
# holds if the second weave really re-applies Mixin with the *new* mixin bytes.
#
#   M1  reuse the old injection point   - skip the IMixinTransformer.reload, so Mixin keeps the cached v1 mixin
#   M2  skip the second redefinition    - weave the new bytes but never apply them to the loaded class
#
# Each mutation must turn `run.sh --only at-changed-body-same` red. The source is restored byte-for-byte afterwards and
# the carrier must be green again, which also proves the kill did not come from a broken tree.
#
# Note what is *not* mutated: nothing under core/ or plugin-mixin/. The production re-weave path is the system under
# test, so weakening it would prove nothing about this batch; the probe is the thing that could be lying.
set -uo pipefail
cd "$(dirname "$0")"
SRC="$PWD/src/MixinAtProbe.java"
BACKUP="$(mktemp -d)"
trap 'cp "$BACKUP/orig.java" "$SRC" 2>/dev/null; rm -rf "$BACKUP"' EXIT
cp "$SRC" "$BACKUP/orig.java"
BEFORE="$(sha256sum "$SRC" | cut -d' ' -f1)"

run_case() {
  local name="$1" rc
  bash run.sh --only at-changed-body-same > "$BACKUP/$name.log" 2>&1
  rc=$?
  cp "$BACKUP/orig.java" "$SRC"
  [ "$(sha256sum "$SRC" | cut -d' ' -f1)" = "$BEFORE" ] || { echo "HARNESS: restore mismatch after $name" >&2; exit 3; }
  if [ "$rc" = "0" ]; then
    echo "$name: MUTATION SURVIVED (carrier still reported OK)" >&2
    return 1
  fi
  echo "$name: MUTATION KILLED (row exit=$rc)"
  grep -m2 -E "^(at-changed-body-same|MIXIN-AT)" "$BACKUP/$name.log" | sed 's/^/    /'
  return 0
}

# M1: keep Mixin's cached mixin (no reload) - the hot swap then re-weaves with the old @At.
python3 - "$SRC" <<'PY'
import io, sys
p = sys.argv[1]
s = io.open(p, encoding="utf-8").read()
old = """		if (!"Target".equals(simpleName)) {"""
new = """		if (false && !"Target".equals(simpleName)) {   // MUTATED M1: never reload the mixin, so the old @At survives"""
if old not in s:
    raise SystemExit("M1 anchor not found")
io.open(p, "w", encoding="utf-8").write(s.replace(old, new, 1))
PY
run_case "m1-reuse-old-injection-point" || exit 1

# M2: weave but do not apply - the bytes are thrown away, so the loaded class keeps its v1 injection.
python3 - "$SRC" <<'PY'
import io, sys
p = sys.argv[1]
s = io.open(p, encoding="utf-8").read()
old = """		if (inst != null && woven.length > 0) {
			inst.redefineClasses(new ClassDefinition(target, woven));
		}"""
new = """		if (false && inst != null && woven.length > 0) {   // MUTATED M2: woven bytes are never applied
			inst.redefineClasses(new ClassDefinition(target, woven));
		}"""
if old not in s:
    raise SystemExit("M2 anchor not found")
io.open(p, "w", encoding="utf-8").write(s.replace(old, new, 1))
PY
run_case "m2-skip-redefinition" || exit 1

# Control: the untouched carrier must be green, otherwise the kills above prove nothing.
bash run.sh --only at-changed-body-same > "$BACKUP/control.log" 2>&1 || {
  echo "HARNESS: clean tree is not green" >&2; exit 3; }
echo "control: clean tree green"
echo "MUTATION CHECK OK (2/2 killed, tree restored)"
