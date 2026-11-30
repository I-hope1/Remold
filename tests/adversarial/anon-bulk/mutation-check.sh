#!/usr/bin/env bash
# Mutation check for the LA-X02 probe itself.
#
# A batch that only adds tests cannot mutate the product (that is out of its write scope), so what has to be
# proven here is that the *oracle* has teeth: break the probe's own plumbing in a way that produces the defect the
# batch hunts, and the scenarios must go red. Each mutation is applied to a backup copy, run, and then restored
# byte for byte; the working tree is verified clean afterwards.
#
#   M1  swap the class files of the first two pairs right before redefineClasses -> two live instances now run
#       somebody else's body. Must be caught as a foreign identity (ORACLE-BROKEN, exit 1).
#   M2  skip the redefineClasses call -> the round never reaches the objects. Must be caught by the causality
#       anchor (carryingNewBody > 0), because the "baseline or counterpart" rule alone would accept it.
#
# Exit 0 when both mutations are killed (the probe goes red), 1 when one survives, 3 on a harness problem.
set -u -o pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SRC="$HERE/src/probe/probe/BulkProbe.java"
JBR_HOME="${JBR_HOME:-/opt/idea/jbr}"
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
    # Hand slot A the body of slot B, renamed back to A so the JVM accepts it: byte for byte what a silently
    # mis-mapping aligner would produce. Swapping the finished ClassDefinition objects instead is rejected by the
    # JVM with InternalError, because then a definition's bytecode name no longer matches the class it defines.
    line = "            byte[] bytes = result.alignedAnonClasses.get(target);"
    if line not in text:
        raise SystemExit("applyRedefinition line not found - update mutation-check.sh")
    text = text.replace(line, "            byte[] bytes = MUTANT_SWAP(result.alignedAnonClasses, target);", 1)
    helper = """    private static final java.util.Map<String, String> MUTANT_SWAP_PAIRS = new java.util.HashMap<>();

    static byte[] MUTANT_SWAP(java.util.Map<String, byte[]> aligned, String target) {
        byte[] original = aligned.get(target);
        if (MUTANT_SWAP_PAIRS.isEmpty()) {
            java.util.List<String> keys = new java.util.ArrayList<>(aligned.keySet());
            java.util.Collections.sort(keys);
            if (keys.size() >= 2) {
                MUTANT_SWAP_PAIRS.put(keys.get(0), keys.get(1));
                MUTANT_SWAP_PAIRS.put(keys.get(1), keys.get(0));
            }
        }
        String other = MUTANT_SWAP_PAIRS.get(target);
        if (other == null) {
            return original;
        }
        ClassWriter writer = new ClassWriter(0);
        new ClassReader(aligned.get(other)).accept(new ClassRemapper(writer, new SimpleRemapper(other, target)), 0);
        return writer.toByteArray();
    }

    static Set<String> applyRedefinition("""
    text = text.replace("    static Set<String> applyRedefinition(", helper, 1)
else:
    call = "                ProbeAgent.INST.redefineClasses(defs.toArray(new ClassDefinition[0]));"
    if call not in text:
        raise SystemExit("redefineClasses call not found - update mutation-check.sh")
    text = text.replace(call, "                // mutated: the round never reaches the objects", 1)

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

run_case() {
  local name="$1" scenario="$2" expect="$3"
  apply "$name"
  JBR_HOME="$JBR_HOME" REBUILD=1 bash "$HERE/build.sh" >/dev/null 2>&1 || {
    echo "HARNESS: build failed under $name" >&2; restore; exit 3; }
  local log="$BACKUP/$name.log"
  bash "$HERE/run.sh" --only "$scenario" --seeds 1 >"$log" 2>&1
  local rc=$?
  restore
  local verdict
  verdict="$(sed -n 's/.*\(ORACLE-[A-Z]*\).*/\1/p' "$log" | head -1)"
  echo "MUTATION $name ($scenario) exit=$rc verdict=${verdict:-none}"
  if [ "$rc" -eq "$expect" ]; then
    echo "MUTATION $name KILLED (probe went red as required)"
    return 0
  fi
  echo "MUTATION $name SURVIVED - the scenario stayed green with the defect injected" >&2
  sed -n '1,6p' "$log" >&2
  return 1
}

killed=0
survived=0
run_case M1 bulk-reorder-t1 1 && killed=$((killed + 1)) || survived=$((survived + 1))
run_case M2 bulk-edit-distinct 1 && killed=$((killed + 1)) || survived=$((survived + 1))

JBR_HOME="$JBR_HOME" REBUILD=1 bash "$HERE/build.sh" >/dev/null 2>&1
echo "mutation-check: killed=$killed survived=$survived"
[ "$survived" -eq 0 ] || exit 1
exit 0
