#!/usr/bin/env bash
# AF-X01 reverse control, one product per JVM (no Gradle in the loop, so nothing can quietly rebuild):
#
#   1. the jar this build just produced              -> FRESH        (exit 0)
#   2. the same jar with one method body rewritten   -> STALE        (exit 1)
#      (its stamp was left alone, exactly like a jar replaced or rebuilt behind the build's back)
#   3. the same jar with its stamp entry removed     -> INCONCLUSIVE (exit 2)
#
# The load-bearing reading is #2: `canonical=FRESH` on the very same product. The older relocation-normalised
# text comparison cannot see a method body, so a red there can only come from the stamp - that is what proves
# the verdict is produced by the new gate instead of by a weaker gate that rejected first.
set -uo pipefail
cd "$(dirname "$0")"
HERE="$PWD"; ROOT="$(cd ../../.. && pwd)"
B="$HERE/b"; OUT="$HERE/results"
JBR="${JBR_HOME:-/opt/idea/jbr}"
AGENT="$ROOT/core/build/libs/remold-agent.jar"
[ -x "$JBR/bin/java" ] || { echo "RC-SKIP: no JBR" >&2; exit 3; }
[ -f "$AGENT" ] || { echo "RC-SKIP: no agent jar (build :core:shadowJar first)" >&2; exit 3; }
ASM="$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches" -name 'asm-9*.jar' 2>/dev/null | grep -v sources | head -1)"
[ -n "$ASM" ] || { echo "RC-SKIP: no asm jar" >&2; exit 3; }
CP="$ROOT/tests/build/classes/java/main:$AGENT:$ASM"
mkdir -p "$B/probe" "$OUT/logs"
"$JBR/bin/javac" -nowarn -d "$B/probe" -cp "$CP" src/*.java 2>"$OUT/logs/rc-javac.log" || {
  echo "RC-FAIL: probe does not compile" >&2; exit 3; }

WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
STALE="$WORK/body-edited.jar"
STRIPPED="$WORK/stamp-stripped.jar"

"$JBR/bin/java" -cp "$B/probe:$CP" AgentFreshnessProbe --craft-body-edit "$AGENT" "$STALE" \
  > "$OUT/logs/rc-craft.log" 2>&1 || { echo "RC-INCONCLUSIVE: cannot craft the edited jar" >&2; exit 3; }
cat "$OUT/logs/rc-craft.log"

# Strip the stamp with python (no product classes involved: only one archive entry is dropped).
python3 - "$AGENT" "$STRIPPED" <<'PY'
import sys, zipfile
src, dst = sys.argv[1], sys.argv[2]
STAMP = 'META-INF/remold-build-stamp'
with zipfile.ZipFile(src) as zin, zipfile.ZipFile(dst, 'w', zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        if item.filename == STAMP:
            continue
        zout.writestr(item, zin.read(item.filename))
PY

worst=0
run_case() { # run_case <label> <expected-exit> <expected-stamp> <product>
  local label="$1" expected="$2" want="$3" product="$4"
  local log="$OUT/logs/rc-$label.log"
  timeout 120 "$JBR/bin/java" -cp "$B/probe:$CP" AgentFreshnessProbe --inspect "$product" "$ROOT" > "$log" 2>&1
  local rc=$?
  local stamp canonical reason
  stamp=$(sed -n 's/^OBS inspect\.stamp = //p' "$log" | tail -1)
  reason=$(sed -n 's/^OBS inspect\.reason = //p' "$log" | tail -1)
  canonical=$(sed -n 's/^OBS inspect\.canonical = //p' "$log" | tail -1)
  printf '%-22s product=%-28s stamp=%-13s canonical=%-13s reason=%-22s exit=%s\n' \
    "$label" "$(basename "$product")" "${stamp:--}" "${canonical:--}" "${reason:--}" "$rc"
  if [ "$rc" != "$expected" ] || [ "$stamp" != "$want" ]; then
    echo "RC-FAIL: $label expected exit=$expected stamp=$want, got exit=$rc stamp=$stamp" >&2
    worst=1
  fi
}

run_case "1-built-product" 0 FRESH "$AGENT"
run_case "2-body-edited" 1 STALE "$STALE"
run_case "3-stamp-stripped" 2 INCONCLUSIVE "$STRIPPED"

# Attribution: the edited product is green under the canonical diagnostic and red under the stamp.
edited_canonical=$(sed -n 's/^OBS inspect\.canonical = //p' "$OUT/logs/rc-2-body-edited.log" | tail -1)
if [ "$edited_canonical" = "FRESH" ]; then
  echo "RC-ATTRIBUTION OK: the edited product is canonical=FRESH but stamp=STALE, so the red is the stamp's"
else
  echo "RC-ATTRIBUTION LOST: canonical on the edited product is $edited_canonical (expected FRESH)" >&2
  worst=1
fi

echo
[ "$worst" -eq 0 ] && { echo "REVERSE-CONTROL OK"; exit 0; }
echo "REVERSE-CONTROL FAILED"; exit 1
