#!/usr/bin/env python3
"""Structural contract of the `agent-jar-repro` job, checked without a YAML parser.

`verify-ci-gate.py` guards the merge gate; this file guards the reproducibility wiring, because the
wiring is the part that decides whether the gate runs at all. Every rule below is a way the gate can
be switched off *while the file still looks plausible*:

  * a workflow-level `paths:` filter on `pull_request`     -> the run never happens
  * a job-level `paths:` / `paths-ignore:`                 -> same, one level deeper
  * a job-level `if:`                                      -> event-gated into silence
  * losing the "record NOT-IN-SCOPE" step                  -> out-of-scope PRs pass without a reading
  * losing the unconditional verdict step / its `if: always()` -> both conditional branches can be
    skipped and the job is green with no evidence
  * losing the three-round gate or the self-test           -> the job keeps its name, drops its content

Deliberately line-based: PyYAML is a local convenience, not something a runner image guarantees.
Indentation is the structure here - a 2-space key is a job, deeper keys are its fields.

Usage: wiring_check.py [.github/workflows/ci.yml]     exit 0 = contract holds, 1 = violations
"""
import re
import sys

JOB = "agent-jar-repro"
JOB_KEY_RE = re.compile(r"^  ([A-Za-z0-9_.-]+):\s*$")
HOOK_KEY_RE = re.compile(r"^  ([A-Za-z0-9_.-]+):\s*$")
ANCHORS = (
    "tests/adversarial/agent-jar-repro/selftest.py",
    "tests/adversarial/agent-jar-repro/scope.py",
    "tests/adversarial/agent-jar-repro/verify-reproducibility.sh",
    "tests/adversarial/agent-jar-repro/verdict.py",
)


def block(lines, key, indent=2):
    """Lines of the mapping value of `key` at the given indent (exclusive of the key line)."""
    prefix = " " * indent + key + ":"
    for index, line in enumerate(lines):
        if line.rstrip() == prefix:
            collected = []
            for following in lines[index + 1:]:
                if following.strip() and not following.startswith(" " * (indent + 1)):
                    break
                collected.append(following)
            return collected
    return []


_ASSIGN_RE = re.compile(r"^\s*([a-z_]+)=(\S+)\s*$", re.M)
_FLAG_VAR_RE = re.compile(r"--([a-z0-9-]+)\s+\"?\$(\{?)([a-z_]+)\}?\"?")


def _choices(script, flag):
    """The accepted values of one argparse option, read out of the script that declares it."""
    try:
        with open(script, encoding="utf-8") as handle:
            text = handle.read()
    except OSError:
        return None
    pattern = re.compile(r'"--%s"[^)]*?choices=\(([^)]*)\)' % re.escape(flag), re.S)
    found = pattern.search(text)
    if not found:
        return None
    return {item.strip().strip('",') for item in found.group(1).split(",") if item.strip().strip('",')}


def flag_contract_violations(job_text):
    """Values the workflow hands to a script's argparse must be values that script accepts.

    The workflow passes `--status "$status"` and sets `status=channel`. Checking the flag's literal text
    would therefore check nothing, so this follows the variable: every assignment to that name in the job
    body must be an accepted choice. That is exactly the defect it exists for - `channel` was assigned in
    the workflow and unknown to the script, so the step died on the one branch a PR never takes.
    """
    import os
    here = os.path.dirname(os.path.abspath(__file__))
    owning = {"status": os.path.join(here, "scope.py")}
    violations = []
    seen = set()
    for flag, _brace, variable in _FLAG_VAR_RE.findall(job_text):
        if flag not in owning:
            continue
        accepted = _choices(owning[flag], flag)
        if accepted is None:
            violations.append("%s: cannot read the accepted values of --%s from %s, so the workflow's "
                              "use of it is unverified"
                              % (JOB, flag, os.path.basename(owning[flag])))
            continue
        values = {value for name, value in _ASSIGN_RE.findall(job_text) if name == variable}
        if not values:
            violations.append("%s: passes --%s $%s but never assigns %s, so the value cannot be checked"
                              % (JOB, flag, variable, variable))
        for value in sorted(values - accepted):
            key = (flag, value)
            if key in seen:
                continue
            seen.add(key)
            violations.append("%s: assigns %s=%s and passes it to --%s, but %s only accepts %s; argparse "
                              "exits 2, the step writes no decision line, and the verdict then fails on "
                              "the channel that takes this branch"
                              % (JOB, variable, value, flag, os.path.basename(owning[flag]), sorted(accepted)))
    return violations


def check(text):
    lines = text.splitlines()
    violations = []

    # 1. no workflow-level path filter on pull_request (a filtered run does not exist)
    pr = block(lines, "pull_request")
    for line in pr:
        if re.match(r"^\s+(paths|paths-ignore):", line):
            violations.append("on.pull_request.%s: a workflow-level path filter means the run never "
                              "happens, so the gate cannot pass or fail - it just never reports"
                              % line.strip().split(":")[0])

    # 2. the job exists at all
    job_lines = None
    for index, line in enumerate(lines):
        if JOB_KEY_RE.match(line) and line.strip() == JOB + ":":
            job_lines = []
            for following in lines[index + 1:]:
                # a 2-space `key:` line starts the next job: that is where this job's body ends
                if JOB_KEY_RE.match(following) and not following.startswith("  #"):
                    break
                job_lines.append(following)
            break
    if job_lines is None:
        violations.append("%s: job missing from ci.yml; without it the release archives are never "
                          "verified reproducibly" % JOB)
        return violations

    joined = "\n".join(job_lines)
    # 3. no job-level path filter, no job-level if: (both silence the job)
    for line in job_lines:
        if re.match(r"^    (paths|paths-ignore):", line):
            violations.append("%s.%s: a job-level path filter hides the gate from the PR checks"
                              % (JOB, line.strip().split(":")[0]))
        if re.match(r"^    if:", line):
            violations.append("%s.if: the job must run on every PR and on every release-gating "
                              "channel; an event gate here skips it silently (got %r)"
                              % (JOB, line.strip()))

    # 4. the gate really runs: self-test, scope decision, three-round verification, verdict
    for anchor in ANCHORS:
        if anchor not in joined:
            violations.append("%s: must really run %r (a job that keeps its name and drops its "
                              "content verifies nothing)" % (JOB, anchor))
    if "fetch-depth: 0" not in joined:
        violations.append("%s: must check out with fetch-depth: 0, otherwise the PR base...head diff "
                          "cannot be computed and the scope decision is a guess" % JOB)

    # 5. the out-of-scope record and the unconditional verdict
    if "Record NOT-IN-SCOPE" not in joined:
        violations.append("%s: must keep the explicit NOT-IN-SCOPE record step; without it an "
                          "unrelated PR is indistinguishable from a broken gate" % JOB)
    for decision, condition in (("NOT-IN-SCOPE", "!= 'true'"), ("Three forced builds", "== 'true'")):
        if condition not in joined:
            violations.append("%s: the %r branch lost its condition %r"
                              % (JOB, decision, condition))
    verdict_step = None
    for index, line in enumerate(job_lines):
        if line.strip().startswith("- name:") and "Verdict" in line:
            verdict_step = job_lines[index:index + 12]
            break
    if verdict_step is None:
        violations.append("%s: must keep the final Verdict step: conditional steps can all be "
                          "skipped, and a green job with no record is a false positive" % JOB)
    elif not any("if: always()" in line for line in verdict_step):
        violations.append("%s: the Verdict step must carry `if: always()`, otherwise a failing "
                          "build step also skips the verdict" % JOB)

    # 6. the channels that gate a release must be able to run it at all
    if block(lines, "schedule") == []:
        violations.append("on.schedule: the nightly channel must stay, it is the only channel that "
                          "verifies main without a human")
    dispatch = block(lines, "workflow_dispatch")
    if dispatch == []:
        violations.append("on.workflow_dispatch: the manual channel must stay (independent execution)")

    # 7. the flags the workflow passes must be flags the scripts accept. This is not hypothetical: the
    #    scope step passed `--status channel`, scope.py only knew `diff|unknown`, argparse exited 2, the
    #    step wrote no SCOPE-DECISION line, and every push to main went red while every PR stayed green -
    #    because a PR never takes that branch. Text that runs is a contract; text that does not is a hope.
    violations.extend(flag_contract_violations(joined))
    return violations


def main(argv):
    path = argv[0] if argv else ".github/workflows/ci.yml"
    try:
        with open(path, encoding="utf-8") as handle:
            text = handle.read()
    except OSError as error:
        print("wiring_check.py: cannot read %r (%s)" % (path, error))
        return 1
    violations = check(text)
    for violation in violations:
        print("WIRING-VIOLATION %s" % violation)
    if violations:
        print("WIRING FAIL (%d violation(s))" % len(violations))
        return 1
    print("WIRING OK (%s: no path filter, unconditional verdict, three-round gate, record step)" % path)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
