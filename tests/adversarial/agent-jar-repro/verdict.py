#!/usr/bin/env python3
"""Final word on one CI run of the agent-jar reproducibility gate: did the run produce the evidence
its own verdict line claims?

The job is built from conditional steps on purpose - a workflow-level `paths:` filter would leave a
required check waiting forever, so the scope decision happens inside the job. The cost of that design
is the classic failure mode of conditional CI: when the conditions are wrong, *both* branches are
skipped and the job is green with no reading behind it. This script closes that hole. It reads the
evidence directory only, never the workflow, and it fails closed:

  scope.txt missing / unreadable / ambiguous (0 or 2+ verdicts, or a SCOPE-DECISION that does not
  match the verdict line)                                        -> FAIL
  IN-SCOPE          record.txt must exist, carry `VALIDATED-SHA <head>`, `ROUNDS 3` (the number of
                    independent builds the release gate requires) and `RESULT PASS`   -> else FAIL
  NOT-IN-SCOPE      record.txt must NOT exist (no rebuild may have run), and the verdict line must
                    name a reason                                     -> else FAIL

Usage: verdict.py --evidence DIR --head <commit> [--rounds 3]
Exit codes: 0 = the record supports the verdict, 1 = it does not (the step fails), 2 = usage error.
"""
import argparse
import os
import re
import sys

DECISION_RE = re.compile(r"^SCOPE-DECISION (\S+)\s*$")
VERDICT_RE = re.compile(r"^(NOT-IN-SCOPE|IN-SCOPE) (.*)$")


def read_text(path):
    try:
        with open(path, encoding="utf-8", errors="replace") as handle:
            return handle.read()
    except OSError:
        return None


def parse_scope(text):
    """Returns (decision, verdict_line) or raises ValueError describing why it is unusable."""
    if text is None:
        raise ValueError("scope.txt is missing (the scope step left no record)")
    decisions = []
    verdicts = []
    for line in text.splitlines():
        match = DECISION_RE.match(line)
        if match:
            decisions.append(match.group(1))
            continue
        match = VERDICT_RE.match(line)
        if match:
            verdicts.append((match.group(1), line))
    if len(decisions) != 1:
        raise ValueError("expected exactly 1 SCOPE-DECISION line, found %d" % len(decisions))
    if len(verdicts) != 1:
        raise ValueError("expected exactly 1 verdict line (IN-SCOPE / NOT-IN-SCOPE), found %d"
                         % len(verdicts))
    decision, line = verdicts[0]
    if decisions[0] != decision:
        raise ValueError("SCOPE-DECISION %s contradicts the verdict line %r"
                         % (decisions[0], line))
    if decision not in ("IN-SCOPE", "NOT-IN-SCOPE"):
        raise ValueError("unknown decision %r" % decision)
    return decision, line


def check_record(text, head, rounds):
    """Returns a list of violations for an IN-SCOPE run."""
    if text is None:
        return ["an IN-SCOPE run left no record.txt: no rebuild evidence, no verification"]
    violations = []
    validated = re.search(r"^VALIDATED-SHA (\S+)\s*$", text, re.MULTILINE)
    if not validated:
        violations.append("record.txt has no VALIDATED-SHA line")
    elif head and validated.group(1) != head:
        violations.append("record.txt validated %r but this run checked out %r: the evidence is about "
                          "different bytes" % (validated.group(1), head))
    declared = re.search(r"^ROUNDS (\d+)\s*$", text, re.MULTILINE)
    if not declared:
        violations.append("record.txt does not declare how many rounds ran")
    elif int(declared.group(1)) < rounds:
        violations.append("record.txt declares %s round(s); the release gate requires %d independent "
                          "builds" % (declared.group(1), rounds))
    if not re.search(r"^RESULT PASS\s*$", text, re.MULTILINE):
        violations.append("record.txt does not end in RESULT PASS")
    return violations


def main(argv):
    ap = argparse.ArgumentParser(description="fail-closed verdict for the agent-jar-repro job")
    ap.add_argument("--evidence", required=True, help="directory holding scope.txt and record.txt")
    ap.add_argument("--head", default=None, help="commit this run was built from (git rev-parse HEAD)")
    ap.add_argument("--rounds", type=int, default=3, help="independent builds the release gate requires")
    args = ap.parse_args(argv)

    scope_path = os.path.join(args.evidence, "scope.txt")
    record_path = os.path.join(args.evidence, "record.txt")
    try:
        decision, line = parse_scope(read_text(scope_path))
    except ValueError as error:
        print("VERDICT FAIL reason=scope-record-unusable detail=%s" % error)
        print("::error::agent-jar-repro: %s" % error)
        return 1

    if decision == "NOT-IN-SCOPE":
        if not re.search(r"reason=\S+", line):
            print("VERDICT FAIL reason=not-in-scope-without-reason")
            print("::error::agent-jar-repro: a NOT-IN-SCOPE verdict must name why it is out of scope")
            return 1
        if os.path.exists(record_path):
            print("VERDICT FAIL reason=record-present-for-not-in-scope: %s" % line)
            print("::error::agent-jar-repro: the run recorded NOT-IN-SCOPE yet left rebuild evidence; "
                  "the wiring and the record disagree")
            return 1
        print("VERDICT PASS verdict=not-in-scope %s" % line)
        return 0

    violations = check_record(read_text(record_path), args.head, args.rounds)
    if violations:
        print("VERDICT FAIL verdict=in-scope violations=%d" % len(violations))
        for violation in violations:
            print("::error::agent-jar-repro: %s" % violation)
        return 1
    print("VERDICT PASS verdict=in-scope rounds=%d head=%s" % (args.rounds, args.head or "unknown"))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
