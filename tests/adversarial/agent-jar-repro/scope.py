#!/usr/bin/env python3
"""Decides whether a CI run has to reproduce the shipped agent jar, and says so on one line.

Why this exists: the three-round reproducibility gate (verify-reproducibility.sh) costs three
forced rebuilds, so it must not run on every push. A workflow-level `paths:` filter would be the
cheap answer, but a filtered-out required check is worse than a red one: the run never happens and
the status sits on "Expected" forever. So the filter lives *inside* the job: this script reads the
changed-file list and prints exactly one verdict line, and the caller records it either way.

  IN-SCOPE      the archive format or its build inputs changed -> the gate really runs
  NOT-IN-SCOPE  nothing that shapes the archive changed      -> no rebuild, and the record says so

Fail-closed: whenever the changed-file list cannot be trusted (unreadable diff, missing SHAs) the
verdict is IN-SCOPE, because "we could not tell" must never read as "not affected". Every event
other than `pull_request` (push, schedule, workflow_dispatch, ...) is IN-SCOPE unconditionally:
those are the channels that gate a release, and a release must not be able to skip the gate.

Usage:
  scope.py --event pull_request --status diff --files-file changed.txt
  scope.py --event push --status channel --files-file changed.txt --github-output "$GITHUB_OUTPUT"

Exit codes: 0 = a verdict was produced (both values are legitimate), 2 = usage/environment error.
"""
import argparse
import re
import sys

# Build inputs whose change can move the bytes or the ZIP layout of the release archives. Path
# prefixes only; a source-file change is *content*, not archive format, so it stays out of scope
# (the ordinary check/test legs cover content, this gate covers reproducibility given the sources).
BUILD_INPUT_RULES = (
    # shadowJar configuration + writeStampIntoJar() both live in core/build.gradle; plugin-mixin's
    # archive is the control archive the same run rebuilds.
    ("release-archive-script", r"^(core|plugin-mixin)/build\.gradle(\.kts)?$"),
    # version string (archive name and stamp), root build logic, module layout.
    ("root-build-logic", r"^(build\.gradle(\.kts)?|settings\.gradle(\.kts)?|gradle\.properties)$"),
    # Gradle distribution and wrapper scripts: the archive writer itself.
    ("gradle-wrapper", r"^(gradlew|gradlew\.bat)$|^gradle/"),
    # build logic compiled into the build itself.
    ("buildsrc", r"^buildSrc/"),
    # the gate's own scripts: changing the measurement must re-run the measurement.
    ("repro-gate-itself", r"^tests/adversarial/agent-jar-repro/"),
    # the wiring that decides whether this gate runs at all. A PR that could switch the gate off
    # has to run it, otherwise "related change" could bypass the check by editing the workflow.
    ("ci-wiring", r"^\.github/workflows/(ci|release)\.yml$|^\.github/workflows/verify-ci-gate\.py$"),
)

_FULL_CHANNEL_EVENTS = ("push", "schedule", "workflow_dispatch", "release", "workflow_run", "other")


class Verdict(object):
    def __init__(self, decision, reason, event, changed_files, matched):
        self.decision = decision
        self.reason = reason
        self.event = event
        self.changed_files = changed_files
        self.matched = matched

    @property
    def full_required(self):
        return self.decision == "IN-SCOPE"

    def line(self):
        """"IN-SCOPE reason=... event=... changed_files=N matched=..." (one machine-read line)."""
        matched = ",".join(self.matched) if self.matched else "none"
        return "%s reason=%s event=%s changed_files=%d matched=%s" % (
            self.decision, self.reason, self.event, self.changed_files, matched)


def classify(path):
    """Returns the rule id that puts `path` in scope, or None."""
    for rule_id, pattern in BUILD_INPUT_RULES:
        if re.search(pattern, path):
            return rule_id
    return None


def decide(event, status, changed):
    """
    event   github.event_name ('pull_request' or anything else)
    status  'diff' when the file list is trustworthy, 'unknown' when it is not (fail-closed),
            'channel' for an event with no path diff (only reached from the CLI spelling)
    changed iterable of repository-relative paths (git diff --name-only output)
    """
    files = [line.strip() for line in changed if line and line.strip()]
    if event != "pull_request":
        # push / schedule / workflow_dispatch / ... : the release-gating channels never skip it.
        reason = "channel-%s-requires-full-verification" % (event or "unknown")
        return Verdict("IN-SCOPE", reason, event, len(files), [])
    if status != "diff":
        return Verdict("IN-SCOPE", "scope-unknown-fail-closed", event, len(files), [])
    matched = []
    for path in files:
        rule_id = classify(path)
        if rule_id is None:
            continue
        entry = "%s:%s" % (rule_id, path)
        if entry not in matched:
            matched.append(entry)
    if matched:
        return Verdict("IN-SCOPE", "build-input-change", event, len(files), sorted(matched))
    return Verdict("NOT-IN-SCOPE", "no-build-input-change", event, len(files), [])


def main(argv):
    ap = argparse.ArgumentParser(description="agent-jar-repro scope decision")
    ap.add_argument("--event", required=True, help="github.event_name")
    ap.add_argument("--status", choices=("diff", "unknown", "channel"), default="diff",
                    help="'unknown' means the changed-file list cannot be trusted (fail-closed); "
                         "'channel' means the event has no path diff at all (push/schedule/dispatch), "
                         "which the workflow passes and decide() maps to an unconditional IN-SCOPE")
    ap.add_argument("--files-file", default=None,
                    help="file with one changed path per line ('-' = stdin); absent means empty list")
    ap.add_argument("--github-output", default=None,
                    help="append decision / full_required / reason / matched to this file ($GITHUB_OUTPUT)")
    ap.add_argument("--out", default=None, help="also write the record lines to this file")
    args = ap.parse_args(argv)

    changed = []
    if args.files_file == "-":
        changed = sys.stdin.read().splitlines()
    elif args.files_file:
        try:
            with open(args.files_file, encoding="utf-8", errors="replace") as handle:
                changed = handle.read().splitlines()
        except OSError as error:
            print("scope.py: cannot read %r (%s); treating the scope as unknown"
                  % (args.files_file, error), file=sys.stderr)
            args.status = "unknown"

    verdict = decide(args.event, args.status, changed)
    lines = [
        "SCOPE-RULES count=%d ids=%s" % (len(BUILD_INPUT_RULES),
                                         ",".join(rule_id for rule_id, _ in BUILD_INPUT_RULES)),
        "SCOPE-DECISION %s" % verdict.decision,
        verdict.line(),
    ]
    text = "\n".join(lines) + "\n"
    sys.stdout.write(text)
    if args.out:
        with open(args.out, "w", encoding="utf-8") as handle:
            handle.write(text)
    if args.github_output:
        with open(args.github_output, "a", encoding="utf-8") as handle:
            handle.write("decision=%s\n" % verdict.decision)
            handle.write("full_required=%s\n" % ("true" if verdict.full_required else "false"))
            handle.write("reason=%s\n" % verdict.reason)
            handle.write("matched=%s\n" % (",".join(verdict.matched) if verdict.matched else "none"))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
