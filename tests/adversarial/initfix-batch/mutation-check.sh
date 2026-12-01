#!/usr/bin/env bash
# Mutation check for the IF-X06-BATCH probe.
#
# The batch scan lives in core/, which this batch must not modify, so the two defects that matter are injected at
# the probe's single contact point with the product - the batch result it receives - and the probe's own
# assertions must notice:
#
#   M1  drop one object from one host's slot        -> the "missing" assertions must go red
#   M2  append a second copy of an object to a slot -> the "duplicate" assertions must go red
#
# Both are applied to a backup copy of the probe source, rebuilt, run, then restored byte for byte (sha256 is
# checked). Exit 0 only when both are killed; 1 when one survives; 3 on a harness problem.
#
#   bash tests/adversarial/initfix-batch/mutation-check.sh
set -uo pipefail
cd "$(dirname "$0")"

SRC="$PWD/src/batchscan/BatchScanProbe.java"
JBR="${JBR_HOME:-/opt/idea/jbr}"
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
anchor = """    static Object[][] scanBatch(List<Class<?>> targets, long[] timings) {
        return LibTool.getInstancesBatch(targets.toArray(new Class<?>[0]), timings);
    }"""
if anchor not in text:
    raise SystemExit("scanBatch anchor not found - update mutation-check.sh")
if which == "M1":
    mutant = """    static Object[][] scanBatch(List<Class<?>> targets, long[] timings) {
        Object[][] result = LibTool.getInstancesBatch(targets.toArray(new Class<?>[0]), timings);
        // MUTATED: one collected instance is dropped, i.e. the batch scan lost an object.
        for (int i = 0; i < result.length; i++) {
            if (result[i] != null && result[i].length > 1) {
                Object[] trimmed = new Object[result[i].length - 1];
                System.arraycopy(result[i], 1, trimmed, 0, trimmed.length);
                result[i] = trimmed;
                break;
            }
        }
        return result;
    }"""
else:
    mutant = """    static Object[][] scanBatch(List<Class<?>> targets, long[] timings) {
        Object[][] result = LibTool.getInstancesBatch(targets.toArray(new Class<?>[0]), timings);
        // MUTATED: one collected instance is reported twice, i.e. the batch scan duplicated an object.
        for (int i = 0; i < result.length; i++) {
            if (result[i] != null && result[i].length > 1) {
                Object[] padded = java.util.Arrays.copyOf(result[i], result[i].length + 1);
                padded[padded.length - 1] = result[i][0];
                result[i] = padded;
                break;
            }
        }
        return result;
    }"""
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

run_case() { # <id> <scenario> <expect-red>
  local name="$1" scenario="$2"
  apply "$name"
  bash run.sh --only "$scenario" > "$BACKUP/$name.log" 2>&1
  local rc=$?
  restore
  local table verdict
  table="$(grep -E "^$scenario " "$BACKUP/$name.log" | tail -1)"
  verdict="$(printf '%s' "$table" | awk '{print $NF}')"
  local failed
  failed="$(grep -h ' = FAIL: ' results/logs/$scenario-*.log 2>/dev/null | sed 's/^OBS [^ ]* = FAIL: //' | head -2)"
  echo "MUTATION $name ($scenario) exit=$rc verdict=${verdict:-none}"
  echo "  $table"
  printf '%s\n' "$failed" | sed 's/^/  red: /'
  if [ "$rc" -eq 1 ] && [ "$verdict" = "FAIL" ]; then
    echo "MUTATION $name KILLED (the probe went red)"
    return 0
  fi
  echo "MUTATION $name SURVIVED - the scenario stayed green with the defect injected" >&2
  return 1
}

killed=0
survived=0
run_case M1 static-8 && killed=$((killed + 1)) || survived=$((survived + 1))
run_case M2 static-8 && killed=$((killed + 1)) || survived=$((survived + 1))

echo "mutation-check: killed=$killed survived=$survived"
[ "$survived" -eq 0 ] || exit 1
exit 0
