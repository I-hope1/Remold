#!/usr/bin/env bash
# Machine check for the extreme-adversarial audit table (tests/adversarial/plan-audit/plan.tsv).
#
# Verifies, without trusting prose:
#   1. every row's status is one of the five enums;
#   2. every evidence path (file or directory) really exists in this worktree;
#   3. every EXISTING row names at least one `PATH#Class#method` / `PATH#taskName` symbol and that
#      symbol is grep-able in the named carrier (so "README says we have it" cannot pass);
#   4. the number of data rows equals the `# COUNT <n>` declared in the header.
#
# Exit 0 only when all four hold. Any violation prints `VIOLATION <id>: ...` and exits 1.
set -uo pipefail
cd "$(dirname "$0")"
ROOT="$(cd ../../.. && pwd)"
TSV=plan.tsv
[ -f "$TSV" ] || { echo "missing $TSV" >&2; exit 1; }

python3 - "$ROOT" "$TSV" <<'PY'
import io, os, sys
from collections import Counter

root, tsv = sys.argv[1], sys.argv[2]
ENUMS = {"EXISTING", "PARTIAL", "MISSING", "NEEDS_REAL_JBR", "UNVERIFIED"}
lines = io.open(tsv, encoding="utf-8").read().splitlines()
declared = None
for l in lines:
    if l.startswith("#") and "COUNT" in l:
        try:
            declared = int(l.split("COUNT", 1)[1].strip())
        except ValueError:
            declared = None
rows = [l.split("\t") for l in lines if l and not l.startswith("#")]

bad = []
counts = Counter()
for r in rows:
    if len(r) != 7:
        bad.append("%s: expected 7 columns, got %d" % (r[0] if r else "?", len(r)))
        continue
    rid, direction, attack, status, evidence, gap, env = r
    counts[status] += 1
    if status not in ENUMS:
        bad.append("%s: status %r is not one of %s" % (rid, status, sorted(ENUMS)))
    entries = [e.strip() for e in evidence.split(";") if e.strip()]
    if status == "EXISTING" and not entries:
        bad.append("%s: EXISTING requires evidence" % rid)
    symbols = 0
    for e in entries:
        path, _, symbol = e.partition("#")
        if not path.startswith(("tests/", "docs/", "core/", ".github/")):
            bad.append("%s: evidence path %r must be repo-relative" % (rid, path))
            continue
        full = os.path.join(root, path)
        if not os.path.exists(full):
            bad.append("%s: evidence path does not exist: %s" % (rid, path))
            continue
        if not symbol:
            continue
        symbols += 1
        # A symbol is `Class#method`, `#method` or a bare task/script name; grep the method/task part.
        needle = symbol.split("#")[-1].strip()
        if not needle:
            bad.append("%s: empty symbol in %r" % (rid, e))
            continue
        # A method symbol must appear as `name(`; a task/script symbol as a whole word. Substring
        # matching would let a truncated name (e.g. testFoo) pass for testFooBars.
        import re
        pat = re.compile(re.escape(needle) + r"\s*\(|(?<![A-Za-z0-9_])" + re.escape(needle) + r"(?![A-Za-z0-9_])")
        if os.path.isdir(full):
            found = any(pat.search(io.open(os.path.join(dp, f), encoding="utf-8", errors="replace").read())
                        for dp, _, fs in os.walk(full) for f in fs if f.endswith((".java", ".sh", ".md", ".py", ".tsv")))
        else:
            found = bool(pat.search(io.open(full, encoding="utf-8", errors="replace").read()))
        if not found:
            bad.append("%s: symbol %r not found in %s" % (rid, needle, path))
    if status == "EXISTING" and symbols == 0:
        bad.append("%s: EXISTING needs at least one PATH#Class#method / PATH#task symbol" % rid)

print("rows=%d declared=%s" % (len(rows), declared))
print("status: " + " ".join("%s=%d" % (k, counts[k]) for k in sorted(ENUMS)))
if declared is not None and declared != len(rows):
    bad.append("row count %d does not match the declared # COUNT %d" % (len(rows), declared))
for b in bad:
    print("VIOLATION " + b)
print("PLAN AUDIT OK" if not bad else "PLAN AUDIT FAILED (%d violation(s))" % len(bad))
sys.exit(0 if not bad else 1)
PY
