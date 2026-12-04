#!/usr/bin/env bash
# R42 batch R3: six adversarial mutations against the coverage fail-closed guard.
#
#   bash tests/adversarial/r42-reader-coverage/mutation-check.sh            # all six
#   bash tests/adversarial/r42-reader-coverage/mutation-check.sh --only MX5
#
# Every trial states, before it runs, the mutation point and what it is expected to do. The trial only counts as
# KILLED when that test command really fails; a mutation that leaves the suite green is reported as SURVIVED (never
# silently dropped, never "fixed" by editing the expectation).
#
# Expectations are DECLARED here rather than derived from the run, so the matrix cannot drift:
#   MX1..MX2, MX4..MX6 -> KILLED
#   MX3                -> SURVIVED-UNREACHABLE: missingFromUniverse is implied by how the reader universe is
#                         seeded (post is built from the same batch keys), so no input can reach it. Recorded as a
#                         defensive guard in docs/adversarial/17-r42-adversarial-and-coverage.md §3.
# A row whose observed verdict differs from its declaration is a mismatch (exit 1) - including MX3 becoming
# KILLED, which would mean the guard changed reachability and the document needs updating.
#
# Freshness (invariant C8 / AF-X01): the product under judgement is the agent jar, so the jar must name itself:
#   1. it carries META-INF/remold-build-stamp, else INCONCLUSIVE;
#   2. the stamp's source fingerprint equals the fingerprint recomputed from api/src + core/src, else INCONCLUSIVE
#      (that is "the product is not the output of these sources");
#   3. after each mutation the jar is rebuilt and the same equality is re-established against the MUTATED tree,
#      otherwise the trial would be judging stale bytes and is reported INCONCLUSIVE instead of KILLED.
#
# Exit codes: 0 = every trial matched its declared verdict; 1 = at least one row disagreed with its declaration;
#             3 = at least one inconclusive (freshness, rebuild or harness) and no disagreement.
set -uo pipefail
cd "$(dirname "$0")"
HERE="$PWD"
ROOT="$(cd ../../.. && pwd)"
JBR="${JBR_HOME:-/opt/idea/jbr}"
JAR="$ROOT/core/build/libs/remold-agent.jar"
OUT="$HERE/results/mutation"
ONLY=""
while [ $# -gt 0 ]; do
  case "$1" in
    --only) ONLY="${2:?--only needs a mutant id}"; shift 2;;
    --list) printf '%s\n' MX1 MX2 MX3 MX4 MX5 MX6; exit 0;;
    *) echo "unknown argument: $1" >&2; exit 2;;
  esac
done
mkdir -p "$OUT"

fingerprint() { # fingerprint <root> -> stamp.sources.fingerprint of that tree
  python3 - "$1" <<'PY'
import hashlib, os, sys
root = sys.argv[1]
lines = []
for base in ("api/src", "core/src"):
    for dirpath, _, files in os.walk(os.path.join(root, base)):
        for name in files:
            full = os.path.join(dirpath, name)
            rel = os.path.relpath(full, root).replace(os.sep, "/")
            with open(full, "rb") as handle:
                digest = hashlib.sha256(handle.read()).hexdigest()
            lines.append(rel.encode() + b"\0" + digest.encode() + b"\n")
lines.sort()
h = hashlib.sha256()
for line in lines:
    h.update(line)
print(h.hexdigest())
PY
}

stamp_field() { # stamp_field <field> -> value from the jar's stamp (empty when absent)
  unzip -p "$JAR" META-INF/remold-build-stamp 2>/dev/null | sed -n "s/^stamp\.$1=//p" | head -1
}

inconclusive() { echo "INCONCLUSIVE: $*" >&2; exit 3; }

[ -x "$JBR/bin/java" ] || inconclusive "no JBR at $JBR"
[ -f "$JAR" ] || inconclusive "missing product $JAR (run :core:shadowJar)"
unzip -l "$JAR" 2>/dev/null | grep -q 'META-INF/remold-build-stamp' \
  || inconclusive "$JAR carries no META-INF/remold-build-stamp, so the loaded product cannot be named"
source_fp="$(fingerprint "$ROOT")"
stamped_fp="$(stamp_field sources.fingerprint)"
[ -n "$stamped_fp" ] || inconclusive "the stamp has no sources fingerprint"
[ "$source_fp" = "$stamped_fp" ] || inconclusive "the jar was not built from these sources (stamp=$stamped_fp tree=$source_fp)"
echo "product: sha256=$(sha256sum "$JAR" | cut -c1-12) stamp.sourceFingerprint=${stamped_fp:0:12} stamp.git=$(stamp_field git.short)"
echo

apply_mutation() { # apply_mutation <id> -> prints the mutation point, exits non-zero when the patch does not apply
  python3 - "$ROOT" "$1" <<'PY'
import io, os, sys
root, mid = sys.argv[1], sys.argv[2]
MUTATIONS = {
    "MX1": ("core/src/remold/RemovedMemberScanner.java",
            "\t\t} else if (roots.isEmpty()) {",
            "\t\t} else if (false && roots.isEmpty()) {",
            "empty root set treated as provable coverage"),
    "MX2": ("core/src/remold/RemovedMemberScanner.java",
            "\t\t} else if (!unmappedWithRemovals.isEmpty()) {",
            "\t\t} else if (false && !unmappedWithRemovals.isEmpty()) {",
            "batch class without a disk landing point treated as covered"),
    "MX3": ("core/src/remold/RemovedMemberScanner.java",
            "\t\t} else if (!missingFromUniverse.isEmpty()) {",
            "\t\t} else if (false && !missingFromUniverse.isEmpty()) {",
            "target class missing from the reader universe treated as covered"),
    "MX4": ("core/src/remold/RemovedMemberScanner.java",
            '\t\t\twarn("[LAYOUT-READERS] reader scan failed (" + t + "); falling back to the liveness check.");',
            '\t\t\twarn("[LAYOUT-READERS] reader scan failed (" + t + "); falling back to the liveness check.");\n'
            '\t\t\tfor (Map.Entry<String, RemovedMemberScan> failed : out.entrySet()) {\n'
            '\t\t\t\tRemovedMemberScan prev = failed.getValue();\n'
            '\t\t\t\tfailed.setValue(new RemovedMemberScan(true, List.of(), List.of(), prev.removedMethods(),\n'
            '\t\t\t\t\tprev.removedStaticFields(), prev.constantFields()));\n'
            '\t\t\t}',
            "a failed scan folded into a definitive no-reader verdict"),
    "MX5": ("core/src/remold/RemovedMemberScanner.java",
            "\t\tif (classToPath != null) unmappedWithRemovals.removeIf(c -> classToPath.get(c) != null);",
            "\t\tif (classToPath != null && classToPath.size() >= removedByClass.size()) unmappedWithRemovals.clear();\n"
            "\t\tif (classToPath != null) unmappedWithRemovals.removeIf(c -> classToPath.get(c) != null);",
            "same-size-different-set accepted as completeness (size shortcut in front of the set difference)"),
    "MX6": ("core/src/remold/LayoutDecisionEngine.java",
            "\t\tif (res.verdict() == LayoutGate.Verdict.REMOVED_FIELD && !scan.scanned()",
            "\t\tif (res.verdict() == LayoutGate.Verdict.REMOVED_FIELD && scan.scanned()",
            "third state (NOT_SCANNED) read as safe at the decision layer"),
}
path, find, replace, description = MUTATIONS[mid]
full = os.path.join(root, path)
text = io.open(full, encoding="utf-8").read()
count = text.count(find)
if count != 1:
    sys.stderr.write("mutation %s does not apply: %d occurrences of %r in %s\n" % (mid, count, find[:60], path))
    sys.exit(1)
io.open(full, "w", encoding="utf-8", newline="").write(text.replace(find, replace))
print("%s\t%s\t%s" % (path, description, find.splitlines()[0].strip()[:80]))
PY
}

restore_mutation() { # restore_mutation <id> <backup>
  python3 - "$ROOT" "$1" "$2" <<'PY'
import io, os, sys
root, mid, backup = sys.argv[1], sys.argv[2], sys.argv[3]
targets = {
    "MX1": "core/src/remold/RemovedMemberScanner.java",
    "MX2": "core/src/remold/RemovedMemberScanner.java",
    "MX3": "core/src/remold/RemovedMemberScanner.java",
    "MX4": "core/src/remold/RemovedMemberScanner.java",
    "MX5": "core/src/remold/RemovedMemberScanner.java",
    "MX6": "core/src/remold/LayoutDecisionEngine.java",
}
full = os.path.join(root, targets[mid])
io.open(full, "wb").write(io.open(os.path.join(backup, mid), "rb").read())
PY
}

rebuild_product() { # rebuild_product -> 0 when the jar was rebuilt from the current tree
  ( cd "$ROOT" && ./gradlew :core:shadowJar --console=plain -q ) > "$OUT/gradle.log" 2>&1
  [ -f "$JAR" ] || return 1
  unzip -l "$JAR" 2>/dev/null | grep -q 'META-INF/remold-build-stamp' || return 1
  [ "$(stamp_field sources.fingerprint)" = "$(fingerprint "$ROOT")" ] || return 1
  return 0
}

declare -A DECLARED=( [MX1]=KILLED [MX2]=KILLED [MX3]=SURVIVED-UNREACHABLE [MX4]=KILLED [MX5]=KILLED [MX6]=KILLED )
declare -A SEEN=()

BACKUP="$OUT/backup"
rm -rf "$BACKUP"; mkdir -p "$BACKUP"
for id in MX1 MX2 MX3 MX4 MX5 MX6; do
  case "$id" in
    MX6) cp "$ROOT/core/src/remold/LayoutDecisionEngine.java" "$BACKUP/$id";;
    *)   cp "$ROOT/core/src/remold/RemovedMemberScanner.java" "$BACKUP/$id";;
  esac
done

TESTS=("--tests" "remold.R42CoverageFailClosedTest" "--tests" "remold.R42CoverageGapTest")
worst=0
mismatch=0
printf '%-5s %-46s %-20s %-9s %s\n' id mutation point declared verdict red line
for id in MX1 MX2 MX3 MX4 MX5 MX6; do
  [ -n "$ONLY" ] && [ "$ONLY" != "$id" ] && continue
  meta="$(apply_mutation "$id")" || { printf '%-5s %-46s %-9s %s\n' "$id" "(patch did not apply)" INCONCLUSIVE "the mutation point moved"; worst=3; continue; }
  IFS=$'\t' read -r path description _ <<< "$meta"
  if ! rebuild_product; then
    restore_mutation "$id" "$BACKUP"
    printf '%-5s %-46s %-9s %s\n' "$id" "$description" INCONCLUSIVE "product could not be rebuilt from the mutated tree"
    worst=3
    continue
  fi
  log="$OUT/$id.log"
  ( cd "$ROOT" && ./gradlew :tests:test "${TESTS[@]}" --rerun --console=plain ) > "$log" 2>&1
  rc=$?
  red="$(grep -oE 'R42Coverage[A-Za-z]+Test > [^ ]+' "$log" | head -1)"
  [ -z "$red" ] && red="$(grep -oE 'R42Coverage[A-Za-z]+Test\.[A-Za-z]+' "$log" | head -1)"
  restore_mutation "$id" "$BACKUP"
  if [ "$rc" -ne 0 ] && [ "$rc" -ne 1 ]; then
    printf '%-5s %-46s %-9s %s\n' "$id" "$description" "INCONCLUSIVE" "test command exited $rc (harness error, not a kill)"
    worst=3
    continue
  fi
  if [ "$rc" -eq 1 ] && [ -n "$red" ]; then
    observed=KILLED; SEEN[$id]=KILLED
    printf '%-5s %-46s %-20s %-9s %s\n' "$id" "$description" "${DECLARED[$id]}" "$observed" "$red"
  elif [ "$rc" -eq 1 ]; then
    observed=KILLED; SEEN[$id]=KILLED
    printf '%-5s %-46s %-20s %-9s %s\n' "$id" "$description" "${DECLARED[$id]}" "$observed" "(suite failed; see $log)"
  else
    observed=SURVIVED; SEEN[$id]=SURVIVED
    printf '%-5s %-46s %-20s %-9s %s\n' "$id" "$description" "${DECLARED[$id]}" "$observed" "(suite stayed green; see $log)"
  fi
  if [ "$observed" != "${DECLARED[$id]}" ] && [ "${DECLARED[$id]}" != "SURVIVED-UNREACHABLE" ]; then
    mismatch=1
  elif [ "${DECLARED[$id]}" = "SURVIVED-UNREACHABLE" ] && [ "$observed" = "KILLED" ]; then
    # Reachability changed: the document's claim about this guard is now wrong.
    mismatch=1
  fi
done

# Leave the workspace with a product that matches its sources again.
rebuild_product || { echo "INCONCLUSIVE: could not restore a product built from the unmutated tree" >&2; exit 3; }
for id in MX1 MX2 MX3 MX4 MX5 MX6; do
  if [ "$id" = MX6 ]; then f="$ROOT/core/src/remold/LayoutDecisionEngine.java"; else f="$ROOT/core/src/remold/RemovedMemberScanner.java"; fi
  cmp -s "$f" "$BACKUP/$id" || { echo "INCONCLUSIVE: $f was not restored byte-exactly after $id" >&2; exit 3; }
done
echo
if [ "$worst" -eq 3 ]; then
  echo "R42-MUTATION INCONCLUSIVE"
  exit 3
fi
if [ "$mismatch" -ne 0 ]; then
  echo "R42-MUTATION MISMATCH (an observed verdict disagreed with its declaration; update the doc or the code)"
  exit 1
fi
echo "R42-MUTATION OK (every trial matched its declared verdict; MX3 declared SURVIVED-UNREACHABLE)"
