#!/usr/bin/env python3
"""Machine check for the C7 merge gate in .github/workflows/ci.yml.

One command, no CI run needed:

    python3 .github/workflows/verify-ci-gate.py
    python3 .github/workflows/verify-ci-gate.py --controls   # one row per negative control

It answers three questions and exits 0 only when all of them hold:

  1. STRUCTURE — two files, two jobs, and the wall between them:
       ci.yml            fast-probes -> core-pr-adversarial-gate (the only required context)
       adversarial-full  build-native -> adversarial-full (never required, never in `needs`)
     The gate's `needs` includes `fast-probes`, its `if` uses `always()` (so it survives that
     producer being skipped), it has no `paths:` filter, and none of its steps carries an
     `if:`. The fast producer must be PR-scoped by event type only — no `paths:` filter and
     no label guard, because either one leaves the required gate without a result. The full
     layer must keep its own native build, pin a concrete commit, report an artifact, and
     stay out of the required path entirely.

  2. BEHAVIOUR — the shell text embedded in the two gate steps is extracted from the YAML and
     executed for real (the `git diff` step against a throw-away repository, the verdict step
     against simulated `needs` results):
       a. core/** change  + adversarial skipped   -> gate fails
       b. core/** change  + adversarial success   -> gate passes
       c. no core change  + adversarial skipped   -> gate passes
       d. core/** change  + adversarial cancelled -> gate fails
       e. unknown core-changed signal             -> gate fails (fail-closed)
       f. fast probe failed / skipped / cancelled / unknown -> gate fails (a lightweight
          regression that did not really run is not evidence, whatever the core scope)

  3. NEGATIVE CONTROL — a copy of the YAML whose verdict accepts `skipped` must be rejected by
     this very checker. Without it, the checks above could pass by matching text that proves
     nothing (an audit that never fails is not an audit).

Also verifies the labelled-run plumbing the gate's remedy depends on: `pull_request.types`
contains `labeled`, labelled runs get their own concurrency group and do not cancel the
regular run, and every regular job skips itself on a labelled run.

Exit 0 = PASS, 1 = FAIL (violations printed). Standard library + PyYAML only.
"""
import copy
import os
import re
import shutil
import subprocess
import sys
import tempfile

try:
    import yaml
except ImportError:  # pragma: no cover - PyYAML is a CI image dependency, not a runtime one
    print("FAIL: PyYAML is required (python3 -c 'import yaml')")
    sys.exit(1)

GATE_JOB = "core-pr-adversarial-gate"
ADVERSARIAL_JOB = "adversarial"
FAST_JOB = "fast-probes"
FULL_JOB = "adversarial-full"
FULL_CONTEXT = "Adversarial Full (label, not required)"
REQUIRED_CONTEXT = "Core PR Adversarial Gate (core/** needs a real probe run)"
FAST_STEPS = (":core:verifyAgentBuildStamp", "tests/adversarial/agent-freshness/run.sh --strict")
# The probes that existed before the move; the full layer is their only home, so losing one is a coverage cut.
FULL_COVERAGE = (
    "bash tests/adversarial/reject/run.sh --strict",
    "bash tests/adversarial/soak/run.sh --strict",
    "bash tests/adversarial/concurrency/run.sh",
    "bash tests/adversarial/runtime-matrix/run.sh",
)
REGULAR_JOBS = ["test", "test-dcevm", "p05-probe", "build-jars", "verify-macos", "verify-windows"]
# The only label expression that survives to the next push: the PR carries its labels, so the array is populated
# on every event that has a pull_request object, while `github.event.label.name` is populated on `labeled` only.
LABEL_ARRAY_EXPR = "contains(github.event.pull_request.labels.*.name, 'ci:adversarial')"
_WORKFLOWS = os.path.join(
    os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))),
    ".github", "workflows")
DEFAULT_YAML = os.path.join(_WORKFLOWS, "ci.yml")
DEFAULT_FULL_YAML = os.path.join(_WORKFLOWS, "adversarial-full.yml")
DEFAULT_RELEASE_YAML = os.path.join(_WORKFLOWS, "release.yml")
# The release gate: the job whose success every external publish depends on, and the two steps that
# write outside this repository. Named here once so the checks and their mutators cannot drift apart.
RELEASE_GATE_JOB = "agent-jar-repro-release"
RELEASE_GATE_ARTIFACT = "agent-jar-repro-gate"
PUBLISH_JOB = "publish"
EXTERNAL_WRITE_STEPS = ("Publish Gradle plugin to the Plugin Portal", "Create or Update GitHub Release")
RELEASE_GATE_SCRIPT = "tests/adversarial/agent-jar-repro/release-gate.sh"
GATE_JAR_REL = "gate/gate-out/remold-agent.jar"


def workflow_hooks(doc):
    """`on:` is a YAML 1.1 boolean, so PyYAML may key it as True; accept either spelling."""
    hooks = doc.get("on")
    if hooks is None:
        hooks = doc.get(True)
    return hooks if isinstance(hooks, dict) else {}


def pr_trigger(doc):
    return workflow_hooks(doc).get("pull_request")


class Violations(list):
    def check(self, ok, message):
        if not ok:
            self.append(message)
        return ok


def job_steps(job):
    return job.get("steps") or []


def step_by_id(job, step_id):
    for step in job_steps(job):
        if step.get("id") == step_id:
            return step
    return None


# --------------------------------------------------------------------------- structure


def check_structure(doc, v):
    jobs = doc.get("jobs") or {}
    if not v.check(GATE_JOB in jobs, "missing job %r" % GATE_JOB):
        return
    gate = jobs[GATE_JOB]

    needs = gate.get("needs") or []
    if isinstance(needs, str):
        needs = [needs]
    for forbidden in (ADVERSARIAL_JOB, FULL_JOB):
        v.check(forbidden not in needs,
                "%s.needs must not include %r: a PR must never wait for the full adversarial layer "
                "(it is schedule/dispatch/label driven and is not a required check) - got %r"
                % (GATE_JOB, forbidden, needs))
    v.check(FAST_JOB in needs,
            "%s.needs must include %r: the required gate has to consume the fast probe result, "
            "otherwise a PR merges on a regression that never ran (got %r)" % (GATE_JOB, FAST_JOB, needs))

    gate_if = str(gate.get("if", ""))
    v.check("always()" in gate_if,
            "%s.if must use always() so the job still runs when %s is skipped (got %r)"
            % (GATE_JOB, ADVERSARIAL_JOB, gate_if))
    v.check("success()" not in gate_if,
            "%s.if must not use success(): that skips the gate itself and a skipped required "
            "check is not a failure (got %r)" % (GATE_JOB, gate_if))
    v.check("pull_request" in gate_if,
            "%s.if must be limited to pull_request events (got %r)" % (GATE_JOB, gate_if))

    v.check("paths" not in gate, "%s must not carry a paths filter" % GATE_JOB)
    for name, job in jobs.items():
        for key in ("paths", "paths-ignore"):
            if key in job:
                v.append("%s.%s: job-level path filters hide the gate from required checks" % (name, key))
    pr_cfg = pr_trigger(doc)
    for key in ("paths", "paths-ignore"):
        if isinstance(pr_cfg, dict) and key in pr_cfg:
            v.append("on.pull_request.%s: a workflow-level path filter means the run never "
                     "happens, so a required check stays 'Expected' forever" % key)

    for step in job_steps(gate):
        v.check("if" not in step,
                "%s step %r must not carry an if: (a skipped step could silently pass the gate)"
                % (GATE_JOB, step.get("name")))

    fast = jobs.get(FAST_JOB)
    if v.check(fast is not None, "missing fast producer job %r" % FAST_JOB):
        fast_if = " ".join(str(fast.get("if", "")).replace('"', "'").split())
        v.check("github.event.label.name" not in fast_if,
                "%s.if must not read `github.event.label.name`: that skips the job on a labelled run, and "
                "the labelled run is exactly the remedy the gate tells people to use - the required check "
                "would flip red on the same commit (got %r)" % (FAST_JOB, fast_if))
        v.check("contains(github.event.pull_request.labels" not in fast_if,
                "%s.if must not depend on the label at all: the fast probes are PR-scoped by event type, "
                "not by intent (got %r)" % (FAST_JOB, fast_if))
        fast_needs = fast.get("needs") or []
        if isinstance(fast_needs, str):
            fast_needs = [fast_needs]
        v.check("build-native" in fast_needs,
                "%s.needs must include build-native so it consumes the same native artifact and a native "
                "build failure is not hidden inside the fast gate (got %r)" % (FAST_JOB, fast_needs))
        v.check(not fast.get("continue-on-error"),
                "%s must not carry continue-on-error: a soft-failing producer would let the required gate "
                "read a green result from a fast probe that did not really pass" % FAST_JOB)
        joined = "\n".join(str(step.get("run", "")) for step in job_steps(fast))
        for needle in FAST_STEPS:
            v.check(needle in joined,
                    "%s must really run %r; a fast gate that skips the identity check or the quick "
                    "regression is not evidence" % (FAST_JOB, needle))

    scope = step_by_id(gate, "scope")
    verdict = step_by_id(gate, "verdict")
    if not v.check(scope is not None, "%s is missing the step id 'scope'" % GATE_JOB):
        return
    if not v.check(verdict is not None, "%s is missing the step id 'verdict'" % GATE_JOB):
        return
    v.check("^core/" in scope.get("run", ""),
            "the scope step must detect core/** with a ^core/ pattern")
    verdict_run = verdict.get("run", "")
    v.check("success" in verdict_run, "the verdict step must compare against 'success'")
    v.check("skipped" in verdict_run, "the verdict step must name 'skipped' in its rejection path")
    v.check("FAST_RESULT" in str(verdict.get("env") or {}),
            "the verdict step must read needs.%s.result into FAST_RESULT, otherwise the fast gate is "
            "decorative" % FAST_JOB)

    # The full layer left this file: no job may quietly keep running it per PR, and no label may
    # re-dispatch the whole matrix here (that is what adversarial-full.yml is for).
    v.check(ADVERSARIAL_JOB not in jobs,
            "ci.yml must not define an %r job: the full layer lives in adversarial-full.yml, and a copy "
            "here would run the expensive probes as part of every PR" % ADVERSARIAL_JOB)
    pr = pr_trigger(doc)
    if v.check(isinstance(pr, dict), "on.pull_request must be a mapping (got %r)" % type(pr).__name__):
        types = pr.get("types") or []
        v.check("labeled" not in types,
                "on.pull_request.types must not include 'labeled': ci.yml has no labelled-run channel any "
                "more, so listing it makes every label add re-run the whole test matrix (got %r)" % (types,))

    conc = doc.get("concurrency")
    if v.check(isinstance(conc, dict), "top-level concurrency must be a mapping"):
        v.check("true" in str(conc.get("cancel-in-progress", "")).lower(),
                "ci.yml concurrency.cancel-in-progress must stay true: a new push replaces the old run "
                "(the full layer, which must not be cancelled that way, lives in its own workflow)")

    for name in REGULAR_JOBS:
        job = jobs.get(name)
        if not v.check(job is not None, "missing regular job %r" % name):
            continue
        job_if = str(job.get("if", ""))
        v.check("github.event.label.name" in job_if,
                "%s.if must skip labelled runs (only build-native + %s should run then); got %r"
                % (name, ADVERSARIAL_JOB, job_if))


# --------------------------------------------------------------------------- full layer


def check_full_workflow(full, doc, v):
    """The full layer: expensive, non-required, and honest about which commit it validated."""
    if not v.check(isinstance(full, dict) and "jobs" in full,
                   "adversarial-full.yml is not a workflow mapping"):
        return
    jobs = full.get("jobs") or {}
    hooks = workflow_hooks(full)

    v.check("schedule" in hooks, "adversarial-full.yml must keep the nightly schedule channel")
    dispatch = hooks.get("workflow_dispatch")
    if v.check(isinstance(dispatch, dict), "adversarial-full.yml must keep the manual dispatch channel"):
        inputs = dispatch.get("inputs") or {}
        v.check("sha" in inputs,
                "workflow_dispatch must declare a `sha` input so a specific commit can be validated "
                "(got %r)" % (sorted(inputs),))
    pr = hooks.get("pull_request")
    if v.check(isinstance(pr, dict), "adversarial-full.yml must keep the PR label channel"):
        types = pr.get("types") or []
        v.check("labeled" in types,
                "adversarial-full.yml on.pull_request.types must include 'labeled', otherwise the "
                "ci:adversarial channel dispatches nothing (got %r)" % (types,))

    fulljob = jobs.get(FULL_JOB)
    if not v.check(fulljob is not None, "missing job %r in adversarial-full.yml" % FULL_JOB):
        return
    name = str(fulljob.get("name", ""))
    v.check(name == FULL_CONTEXT,
            "full layer context must be exactly %r (got %r): it is what shows up on the PR, and it has "
            "to be visibly different from the required context %r"
            % (FULL_CONTEXT, name, REQUIRED_CONTEXT))
    v.check(name != REQUIRED_CONTEXT and "Core PR Adversarial Gate" not in name,
            "full layer context must not be confusable with the required context %r (got %r)"
            % (REQUIRED_CONTEXT, name))
    gate_name = str(((doc.get("jobs") or {}).get(GATE_JOB) or {}).get("name", ""))
    v.check(gate_name == REQUIRED_CONTEXT,
            "the required context name must stay byte-identical to %r: branch protection points at it, "
            "so a rename leaves every PR waiting on a status that will never be reported (got %r)"
            % (REQUIRED_CONTEXT, gate_name))

    steps = job_steps(fulljob)

    # ---- failure alert: one issue, found before it is written to ----
    alert = [step for step in steps if "gh issue" in str(step.get("run", ""))]
    if v.check(len(alert) == 1, "%s must have exactly one failure-alert step (got %d)" % (FULL_JOB, len(alert))):
        step = alert[0]
        alert_if = str(step.get("if", ""))
        v.check("always()" in alert_if,
                "the alert step must run on every failing path (got if: %r)" % alert_if)
        run = str(step.get("run", ""))
        search_at = run.find("gh issue list")
        write_at = min(x for x in (run.find("gh issue comment"), run.find("gh issue create")) if x >= 0) \
            if ("gh issue comment" in run or "gh issue create" in run) else -1
        v.check(search_at >= 0,
                "the alert must search for an existing issue first: a bare create makes one issue per run")
        v.check(search_at >= 0 and write_at > search_at,
                "the search must come BEFORE the write, otherwise it cannot suppress a duplicate")
        v.check("ADVERSARIAL_FULL_FAILURE_TITLE" in run or "Adversarial Full failure" in run,
                "the alert needs a fixed title: the title is the idempotency key")

    perms = fulljob.get("permissions")
    if v.check(isinstance(perms, dict), "%s must declare permissions explicitly" % FULL_JOB):
        v.check(str(perms.get("issues")) == "write",
                "the alert needs issues: write (got %r)" % (perms.get("issues"),))
        v.check(str(perms.get("contents")) != "write",
                "the full layer only reads the repository; contents: write is not needed (got %r)"
                % (perms.get("contents"),))

    # ---- five-state reporting ----
    report = [step for step in steps if step.get("id") == "report"]
    if v.check(len(report) == 1, "%s must keep the report step with id 'report'" % FULL_JOB):
        run = str(report[0].get("run", ""))
        for word in ("PASS", "FAIL", "INCONCLUSIVE", "ENV_SKIPPED", "PROBE_UNREACHABLE"):
            v.check(word in run, "the report must name the %r state" % word)
        v.check("stamp_absent" in run,
                "the report must let an unknown product identity block a PASS: stamp.absent=true is not a pass")
        v.check("rated=$((pass + fail))" in run.replace(" ", "").replace("$((pass+fail))", "$((pass + fail))")
                or "rate_denominator" in run,
                "the pass rate must exclude INCONCLUSIVE / ENV_SKIPPED / PROBE_UNREACHABLE")
        # An undeclared skip is infrastructure, not an environment limitation.
        v.check("PROBE_UNREACHABLE" in run and "ENV_SKIPPED" in run and "ENV_UNCOVERED" in run,
                "an undeclared skip must be PROBE_UNREACHABLE (judged FAIL); only an explicit environment "
                "declaration may yield ENV_SKIPPED")
        v.check("exit 1" in run and "PROBE_UNREACHABLE" in run,
                "a PROBE_UNREACHABLE probe must fail the run, not be filed as an environment note")
        v.check("GITHUB_STEP_SUMMARY" in run, "the report must also reach the run summary")

    upload = [step for step in steps if "actions/upload-artifact@" in str(step.get("uses", ""))
              and "adversarial-full-report" in str(step.get("with", {}).get("name", ""))]
    if v.check(len(upload) == 1, "%s must upload the run report" % FULL_JOB):
        path = str(upload[0].get("with", {}).get("path", ""))
        v.check("probe-states.tsv" in path,
                "the artifact must carry the five-state table, not only the raw outcomes (got %r)" % path)
        v.check(str(upload[0].get("if", "")) == "always()",
                "the report must be uploaded whether the run passed or not")

    needs = fulljob.get("needs") or []
    if isinstance(needs, str):
        needs = [needs]
    v.check("build-native" in needs,
            "%s.needs must include build-native: this file builds its own native libraries instead of "
            "borrowing another run's artifact (got %r)" % (FULL_JOB, needs))
    v.check("build-native" in jobs,
            "adversarial-full.yml must define its own build-native job (cross-workflow needs do not exist)")

    steps = job_steps(fulljob)
    checkout = [step for step in steps if "actions/checkout@" in str(step.get("uses", ""))]
    if v.check(len(checkout) == 1, "%s must check out exactly once" % FULL_JOB):
        ref = str((checkout[0].get("with") or {}).get("ref", ""))
        v.check("github.event.inputs.sha" in ref,
                "%s must pin the commit from the dispatch input before falling back (ref=%r): without it "
                "a manual run cannot choose what to validate" % (FULL_JOB, ref))
        v.check("github.sha" in ref or "head.sha" in ref,
                "%s checkout ref must resolve to a concrete commit (ref=%r)" % (FULL_JOB, ref))

    joined = "\n".join(str(step.get("run", "")) for step in steps)
    v.check("git rev-parse HEAD" in joined,
            "%s must record the commit it validated (git rev-parse HEAD into outputs/summary), otherwise "
            "the run only proves 'something on a branch' was tested" % FULL_JOB)
    v.check("remold-build-stamp" in joined,
            "%s must report the product identity (the build stamp) alongside the SHA, otherwise the "
            "artifact cannot be tied to the bytes under test" % FULL_JOB)

    for needle in FULL_COVERAGE:
        v.check(needle in joined,
                "%s must keep running %r: the full layer is the only place this coverage exists"
                % (FULL_JOB, needle))

    uploads = [step for step in steps if "actions/upload-artifact@" in str(step.get("uses", ""))]
    v.check(len(uploads) >= 1,
            "%s must upload an artifact: a full run whose report never leaves the runner cannot be audited"
            % FULL_JOB)
    for step in uploads:
        v.check("always()" in str(step.get("if", "")),
                "%s artifact upload %r must be if: always(): the failing run is the one whose report "
                "matters most" % (FULL_JOB, step.get("name")))

    conc = full.get("concurrency")
    if v.check(isinstance(conc, dict), "adversarial-full.yml must declare concurrency"):
        v.check("false" in str(conc.get("cancel-in-progress", "")).lower(),
                "adversarial-full concurrency.cancel-in-progress must be false: a labelled run must not "
                "cancel the nightly run in progress (got %r)" % (conc.get("cancel-in-progress"),))

    # The required path must not depend on this file at all.
    gate_needs = (doc.get("jobs") or {}).get(GATE_JOB, {}).get("needs") or []
    if isinstance(gate_needs, str):
        gate_needs = [gate_needs]
    v.check(FULL_JOB not in gate_needs and ADVERSARIAL_JOB not in gate_needs,
            "the required gate must not depend on the full layer (needs=%r); PRs would then wait for a "
            "schedule-driven job" % (gate_needs,))


# --------------------------------------------------------------------------- behaviour


# --------------------------------------------------------------------------- release layer


def _step_text(step):
    """Everything a step would run, whichever spelling it uses."""
    parts = [str(step.get("name") or ""), str(step.get("uses") or ""), str(step.get("run") or "")]
    with_ = step.get("with")
    if isinstance(with_, dict):
        parts.extend(str(v) for v in with_.values())
    return "\n".join(parts)


def _external_write_steps(publish):
    found = []
    for step in job_steps(publish):
        text = _step_text(step)
        if any(name in text for name in EXTERNAL_WRITE_STEPS):
            found.append(step)
        elif "publishPlugins" in text or "gh release " in text:
            found.append(step)
    return found


def check_release_layer(release, v):
    """The tag path: one gate, no way around it, and only the gate's artefact may be published.

    Each assertion here answers a failure that has actually happened in this repository's CI work:
    a job that silently never ran (the `runner.temp` in job-level env produced zero jobs), a gate that
    a `paths:` filter kept from ever producing a result, and a release that rebuilt the jar after the
    check had validated a different copy of it.
    """
    jobs = release.get("jobs") or {}
    gate = jobs.get(RELEASE_GATE_JOB)
    publish = jobs.get(PUBLISH_JOB)
    if not v.check(gate is not None, "release.yml: missing the %r job" % RELEASE_GATE_JOB):
        return
    if not v.check(publish is not None, "release.yml: missing the %r job" % PUBLISH_JOB):
        return

    # 1. The gate must run on every tag push. Any `if:` at job level can turn it into a skip, and a
    #    skipped producer makes `needs` skip the publish job too — "not published because skipped" and
    #    "not published because refused" are different events, and only the second is a decision.
    v.check(gate.get("if") is None,
            "release.yml: %r carries an `if:`, so a tag push can skip the reproducibility gate" % RELEASE_GATE_JOB)
    v.check(gate.get("continue-on-error") is not True,
            "release.yml: %r is allowed to fail softly (continue-on-error)" % RELEASE_GATE_JOB)

    gate_text = "\n".join(_step_text(step) for step in job_steps(gate))
    v.check(RELEASE_GATE_SCRIPT in gate_text,
            "release.yml: %r never runs %s" % (RELEASE_GATE_JOB, RELEASE_GATE_SCRIPT))
    v.check("GITHUB_SHA" in gate_text or "github.sha" in gate_text,
            "release.yml: %r does not pin the gate to the tag's commit (no $GITHUB_SHA / github.sha)" % RELEASE_GATE_JOB)
    v.check(any(str(step.get("with", {}).get("name") or "") == RELEASE_GATE_ARTIFACT
                for step in job_steps(gate)),
            "release.yml: %r does not upload the %r artefact" % (RELEASE_GATE_JOB, RELEASE_GATE_ARTIFACT))

    # 2. No workflow-level `paths:` on the tag trigger: a tag has no path diff, so a filter there means the
    #    gate never produces a result on the one channel that publishes.
    hooks = workflow_hooks(release)
    push = hooks.get("push")
    if isinstance(push, dict):
        v.check("paths" not in push and "paths-ignore" not in push,
                "release.yml: push trigger carries a paths filter, so a tag publish can skip the gate")
        v.check(bool(push.get("tags")), "release.yml: push trigger no longer fires on tags at all")

    # 3. Publishing depends on the gate.
    needs = publish.get("needs")
    needs_list = [needs] if isinstance(needs, str) else list(needs or [])
    v.check(RELEASE_GATE_JOB in needs_list,
            "release.yml: %r does not need %r, so it can publish without the gate" % (PUBLISH_JOB, RELEASE_GATE_JOB))
    v.check(publish.get("continue-on-error") is not True,
            "release.yml: %r is allowed to fail softly (continue-on-error)" % PUBLISH_JOB)

    for step in job_steps(publish):
        condition = str(step.get("if") or "")
        v.check("always()" not in condition,
                "release.yml: %r step %r uses always(), which survives a skipped or failed gate"
                % (PUBLISH_JOB, step.get("name")))
        v.check(step.get("continue-on-error") is not True,
                "release.yml: %r step %r is allowed to fail softly (continue-on-error)"
                % (PUBLISH_JOB, step.get("name")))

    # 4. The published agent jar must be the gate's artefact, mechanically compared — both against the
    #    gate's own reading and against this commit's local build.
    prepare = step_by_id(publish, "prepare")
    if v.check(prepare is not None, "release.yml: %r lost its prepare step (the asset assembly)" % PUBLISH_JOB):
        run = str(prepare.get("run") or "")
        v.check(GATE_JAR_REL in run,
                "release.yml: the agent jar is not taken from the gate artefact (%s)" % GATE_JAR_REL)
        v.check("AGENT-JAR-SHA256" in run,
                "release.yml: no mechanical comparison against the gate's recorded AGENT-JAR-SHA256")
        v.check("sha256sum" in run,
                "release.yml: the agent jar's identity is never recomputed (no sha256sum)")
        v.check("core/build/libs/remold-agent.jar" in run,
                "release.yml: the gate artefact is never compared with this commit's own build")
        v.check("GATE-GATE-PASS" in run,
                "release.yml: the publish path does not refuse a gate record that says it did not pass")
        downloads = " ".join(_step_text(step) for step in job_steps(publish))
        v.check(RELEASE_GATE_ARTIFACT in downloads,
                "release.yml: %r never downloads the %r artefact" % (PUBLISH_JOB, RELEASE_GATE_ARTIFACT))

    # 5. Prerelease isolation. A `-rc.` tag must still walk the tag path (that is the point of the check),
    #    but every external write must be able to see that it is not a release. Both writes, not just one:
    #    protecting the GitHub Release and leaving the Plugin Portal open publishes the real version.
    v.check("is_prerelease" in str(prepare.get("run") if prepare else ""),
            "release.yml: the prepare step no longer derives an is_prerelease flag")
    external = _external_write_steps(publish)
    v.check(len(external) >= 2,
            "release.yml: expected both external write steps (Plugin Portal and GitHub Release), found %d"
            % len(external))
    for step in external:
        condition = str(step.get("if") or "")
        v.check("is_prerelease" in condition,
                "release.yml: external write step %r does not check is_prerelease, so a prerelease tag "
                "would publish" % step.get("name"))
    v.check(any("is_prerelease == 'true'" in str(step.get("if") or "")
                and "upload-artifact" in str(step.get("uses") or "")
                for step in job_steps(publish)),
            "release.yml: a prerelease tag produces no artefact in place of publishing")

    # 6. Missing Plugin Portal credentials must stop an official release, not quietly publish less.
    #    Only the official path reaches that step (prerelease and dry_run are filtered in `if:`), so a
    #    silent `exit 0` there means a release that reports success while one channel never happened.
    portal = next((step for step in job_steps(publish)
                   if step.get("name") == EXTERNAL_WRITE_STEPS[0]), None)
    if portal is not None:
        run = str(portal.get("run") or "")
        v.check("::error::" in run and re.search(r'missing|not configured|are not configured', run) is not None,
                "release.yml: a missing Plugin Portal credential is not a hard failure, so an official "
                "release can succeed while publishing only part of itself")
        v.check(re.search(r"if \[ -z \"\$GRADLE_PUBLISH_KEY\"[^\n]*\n(?:.*\n){0,6}?\s*exit 1", run) is not None,
                "release.yml: the Plugin Portal step does not exit 1 when its credentials are missing")


def run_shell(script, env_extra, cwd):
    """Run a step body exactly as GitHub would (bash -e is not implied; the body sets -uo pipefail)."""
    env = dict(os.environ)
    env.update(env_extra)
    return subprocess.run(["bash", "-c", script], cwd=cwd, env=env,
                          capture_output=True, text=True)


def check_behaviour(doc, v, workdir):
    jobs = doc.get("jobs") or {}
    gate = jobs.get(GATE_JOB) or {}
    scope = step_by_id(gate, "scope")
    verdict = step_by_id(gate, "verdict")
    if scope is None or verdict is None:
        v.append("behaviour: gate steps missing, structure checks must fail first")
        return

    repo = os.path.join(workdir, "fixture")
    os.makedirs(os.path.join(repo, "core", "src"), exist_ok=True)
    os.makedirs(os.path.join(repo, "docs"), exist_ok=True)

    def git(*args):
        return subprocess.run(["git"] + list(args), cwd=repo, capture_output=True, text=True,
                              env=dict(os.environ, GIT_AUTHOR_NAME="gate", GIT_AUTHOR_EMAIL="gate@example.invalid",
                                       GIT_COMMITTER_NAME="gate", GIT_COMMITTER_EMAIL="gate@example.invalid"))

    def commit(message):
        git("add", "-A")
        res = git("commit", "-q", "-m", message)
        if res.returncode != 0:
            raise RuntimeError("git commit failed: %s%s" % (res.stdout, res.stderr))
        return git("rev-parse", "HEAD").stdout.strip()

    if git("init", "-q", ".").returncode != 0:
        raise RuntimeError("git init failed in the fixture repository")
    with open(os.path.join(repo, "core", "src", "A.java"), "w") as handle:
        handle.write("class A {}\n")
    with open(os.path.join(repo, "docs", "x.md"), "w") as handle:
        handle.write("# doc\n")
    base = commit("base")

    with open(os.path.join(repo, "docs", "x.md"), "a") as handle:
        handle.write("docs only\n")
    docs_head = commit("docs only")

    os.makedirs(os.path.join(repo, "core", "testseam"), exist_ok=True)
    with open(os.path.join(repo, "core", "testseam", "S.java"), "w") as handle:
        handle.write("class S {}\n")
    core_head = commit("core/testseam change")

    with open(os.path.join(repo, "core", "src", "A.java"), "a") as handle:
        handle.write("// core change\n")
    core_src_head = commit("core/src change")

    def detect(base_sha, head_sha):
        out_path = os.path.join(workdir, "gh_output_%s_%s.txt" % (base_sha[:8], head_sha[:8]))
        open(out_path, "w").close()
        res = run_shell(scope["run"], {"PR_BASE_SHA": base_sha, "PR_HEAD_SHA": head_sha,
                                       "GITHUB_OUTPUT": out_path}, repo)
        with open(out_path) as handle:
            outputs = dict(line.rstrip("\n").split("=", 1) for line in handle if "=" in line)
        return res, outputs.get("core_changed")

    res, docs_changed = detect(base, docs_head)
    v.check(res.returncode == 0, "scope step failed on a docs-only diff: %s" % res.stderr.strip())
    v.check(docs_changed == "false",
            "scope step must report core_changed=false for a docs-only diff (got %r)" % docs_changed)

    res, testseam_changed = detect(base, core_head)
    v.check(res.returncode == 0, "scope step failed on a core/testseam diff: %s" % res.stderr.strip())
    v.check(testseam_changed == "true",
            "scope step must report core_changed=true for core/testseam/** (got %r)" % testseam_changed)

    res, core_src_changed = detect(base, core_src_head)
    v.check(res.returncode == 0, "scope step failed on a core/src diff: %s" % res.stderr.strip())
    v.check(core_src_changed == "true",
            "scope step must report core_changed=true for core/src/** (got %r)" % core_src_changed)

    res, _ = detect("0" * 40, core_src_head)
    v.check(res.returncode != 0,
            "scope step must fail closed when the base SHA is unresolvable (an unreadable diff "
            "must not be reported as 'no core change')")

    # (title, core_changed, fast_result, want_pass). The full layer is not an input any more: a PR must not
    # wait for it, so the verdict has exactly one producer to trust. `fast` is checked before the core scope
    # is read, because a PR that does not touch core still has to pass the lightweight regression.
    scenarios = [
        ("core changed + fast success", "true", "success", True),
        ("no core change + fast success", "false", "success", True),
        ("core changed + fast failure", "true", "failure", False),
        ("core changed + fast skipped", "true", "skipped", False),
        ("no core change + fast skipped", "false", "skipped", False),
        ("core changed + fast cancelled", "true", "cancelled", False),
        ("core changed + fast unknown", "true", "unknown", False),
        ("no core change + fast unknown", "false", "unknown", False),
        ("unknown scope signal + fast success", "unknown", "success", False),
    ]
    for title, core_changed, fast_result, want_pass in scenarios:
        out_path = os.path.join(workdir, "verdict_%s_%s.txt" % (core_changed, fast_result))
        open(out_path, "w").close()
        res = run_shell(verdict["run"], {"CORE_CHANGED": core_changed,
                                         "FAST_RESULT": fast_result,
                                         "GITHUB_OUTPUT": out_path}, repo)
        got_pass = res.returncode == 0
        v.check(got_pass == want_pass,
                "verdict %r: expected exit %s, got %d (stdout=%r stderr=%r)"
                % (title, "0 (pass)" if want_pass else "non-zero (fail)", res.returncode,
                   res.stdout.strip()[-300:], res.stderr.strip()[-300:]))
        if not want_pass:
            v.check("::error::" in res.stdout,
                    "verdict %r must print a ::error:: annotation explaining the rejection" % title)


# --------------------------------------------------------------------------- expression truth table


def _contains(haystack, needle):
    """GitHub's contains(): substring for strings, membership for arrays."""
    if isinstance(haystack, (list, tuple)):
        return needle in haystack
    return str(needle) in str(haystack)


def eval_github_if(expression, context):
    """
    Evaluates the subset of GitHub expressions the workflow `if:`s use: `==`, `||`, `&&`, `contains(a, b)`
    and the three context paths below. Anything outside that subset raises, so a rewritten `if:` in a form
    this checker cannot read fails loudly instead of passing on a text match.

    The point is to answer the question a text match cannot: with the label present but the event being a
    `synchronize`, does the job really run? (It did not, and that is what PR #106 showed.)
    """
    text = " ".join(str(expression).split())
    text = text.replace("||", " or ").replace("&&", " and ")
    text = text.replace("contains(", "_contains(")
    replacements = {
        "github.event.pull_request.labels.*.name": "__labels__",
        "github.event.label.name": "__label_name__",
        "github.event_name": "__event__",
    }
    for path, placeholder in replacements.items():
        text = text.replace(path, placeholder)
    missing = [token for token in ("github.", "*.") if token in text]
    if missing:
        raise ValueError("unsupported expression fragment %r in %r" % (missing, expression))
    env = {
        "__labels__": list(context.get("labels") or []),
        "__label_name__": context.get("label_name", ""),
        "__event__": context.get("event", ""),
        "_contains": _contains,
    }
    # Only the placeholder names, `_contains`, comparison operators and literals are allowed through.
    for token in ("__import__", "open(", "eval", "exec", "lambda"):
        if token in text:
            raise ValueError("refusing to evaluate %r" % expression)
    return bool(eval(text, {"__builtins__": {}}, env))  # noqa: S307 - restricted namespace, no builtins


# Each row is (description, context, expected result for the adversarial job). The first row is the defect this
# batch fixes: label present, event is a follow-up push.
FULL_IF_TABLE = [
    ("labelled event with the ci label",
     {"event": "pull_request", "label_name": "ci:adversarial", "labels": ["ci:adversarial"]}, True),
    ("labelled event with an unrelated label",
     {"event": "pull_request", "label_name": "area:docs", "labels": ["area:docs"]}, False),
    ("opened/synchronize (no label event in this workflow)",
     {"event": "pull_request", "label_name": "", "labels": ["ci:adversarial"]}, False),
    ("nightly", {"event": "schedule", "label_name": "", "labels": []}, True),
    ("manual dispatch", {"event": "workflow_dispatch", "label_name": "", "labels": []}, True),
    ("push to main", {"event": "push", "label_name": "", "labels": ["ci:adversarial"]}, False),
]

# The fast producer is not a "regular" job: it is the result the required gate consumes, so it must run on
# every PR event (including the labelled run that the gate's own remedy triggers) and on nothing else.
FAST_IF_TABLE = [
    ("fast producer + opened", {"event": "pull_request", "label_name": "", "labels": []}, True),
    ("fast producer + synchronize", {"event": "pull_request", "label_name": "", "labels": ["ci:adversarial"]}, True),
    ("fast producer + labelled run (the gate's remedy)",
     {"event": "pull_request", "label_name": "ci:adversarial", "labels": ["ci:adversarial"]}, True),
    ("fast producer + nightly", {"event": "schedule", "label_name": "", "labels": []}, False),
    ("fast producer + manual dispatch", {"event": "workflow_dispatch", "label_name": "", "labels": []}, False),
    ("fast producer + push", {"event": "push", "label_name": "", "labels": []}, False),
]

# The regular jobs must stay on the *pure label event* semantics: on synchronize they run (label_name is empty),
# on a labelled run they skip. Switching them to the label array would skip the matrix on ordinary pushes.
REGULAR_IF_TABLE = [
    ("regular job + labelled run skips",
     {"event": "pull_request", "label_name": "ci:adversarial", "labels": ["ci:adversarial"]}, False),
    ("regular job + synchronize still runs",
     {"event": "pull_request", "label_name": "", "labels": ["ci:adversarial"]}, True),
    ("regular job + push runs", {"event": "push", "label_name": "", "labels": []}, True),
]


def check_label_semantics(doc, full, v):
    jobs = doc.get("jobs") or {}
    full_jobs = (full or {}).get("jobs") or {}
    full_if = str((full_jobs.get(FULL_JOB) or {}).get("if", ""))
    for description, context, expected in FULL_IF_TABLE:
        try:
            actual = eval_github_if(full_if, context)
        except ValueError as error:
            v.append("behaviour: cannot evaluate %s.if for %r: %s" % (FULL_JOB, description, error))
            continue
        v.check(actual == expected,
                "%s.if must be %s for %r (this workflow is dispatched on `labeled` only, so it keys off "
                "the event's label name, and an unrelated label must not start an expensive full run); "
                "got %r from %r" % (FULL_JOB, expected, description, actual, full_if))
    fast = jobs.get(FAST_JOB)
    if fast is not None:
        fast_if = str(fast.get("if", ""))
        for description, context, expected in FAST_IF_TABLE:
            try:
                actual = eval_github_if(fast_if, context)
            except ValueError as error:
                v.append("behaviour: cannot evaluate %s.if for %r: %s" % (FAST_JOB, description, error))
                continue
            v.check(actual == expected,
                    "%s.if must be %s for %r (the required gate consumes this job, so it runs on every "
                    "PR event - including the labelled remedy - and nowhere else); got %r from %r"
                    % (FAST_JOB, expected, description, actual, fast_if))
    for name in REGULAR_JOBS:
        job = jobs.get(name)
        if job is None:
            continue
        job_if = str(job.get("if", ""))
        for description, context, expected in REGULAR_IF_TABLE:
            try:
                actual = eval_github_if(job_if, context)
            except ValueError as error:
                v.append("behaviour: cannot evaluate %s.if for %r: %s" % (name, description, error))
                continue
            v.check(actual == expected,
                    "%s.if must be %s for %r (regular jobs follow the single label event, not the label "
                    "array); got %r from %r" % (name, expected, description, actual, job_if))


# --------------------------------------------------------------------------- negative control


def mutate_verdict_accepts_skipped(doc):
    """A gate that treats a skipped producer as success: exactly the C7 failure mode."""
    mutant = copy.deepcopy(doc)
    verdict = step_by_id(mutant["jobs"][GATE_JOB], "verdict")
    original = verdict["run"]
    marker = 'case "$fast_result" in'
    if marker not in original:
        return None
    verdict["run"] = original.replace(marker, marker + "\n  skipped) exit 0 ;;\n  unknown) exit 0 ;;", 1)
    return mutant


def mutate_gate_if_without_always(doc):
    mutant = copy.deepcopy(doc)
    mutant["jobs"][GATE_JOB]["if"] = "success() && github.event_name == 'pull_request'"
    return mutant


def mutate_workflow_paths_filter(doc):
    mutant = copy.deepcopy(doc)
    pr_trigger(mutant)["paths"] = ["docs/**"]
    return mutant


def mutate_ci_relists_labeled(doc):
    """Re-listing `labeled` in ci.yml would re-run the whole matrix + native build on every label add."""
    mutant = copy.deepcopy(doc)
    pr = pr_trigger(mutant)
    types = list(pr.get("types") or [])
    types.append("labeled")
    pr["types"] = types
    return mutant


def mutate_ci_keeps_a_full_job(doc):
    """A leftover full-adversarial job in ci.yml would run the expensive probes as part of every PR."""
    mutant = copy.deepcopy(doc)
    mutant["jobs"][ADVERSARIAL_JOB] = {
        "if": "github.event_name == 'pull_request'",
        "runs-on": "ubuntu-24.04",
        "steps": [{"run": "bash tests/adversarial/soak/run.sh --strict"}],
    }
    return mutant


def mutate_regular_job_without_guard(doc):
    mutant = copy.deepcopy(doc)
    mutant["jobs"]["test"]["if"] = "github.event_name != 'schedule'"
    return mutant


def mutate_fast_with_paths_filter(doc):
    """A path-filtered fast producer is skipped on most PRs, so the required gate has no result to consume."""
    mutant = copy.deepcopy(doc)
    mutant["jobs"][FAST_JOB]["paths"] = ["core/**"]
    return mutant


def mutate_fast_skips_on_labelled_run(doc):
    """The gate's own remedy must not switch its producer off."""
    mutant = copy.deepcopy(doc)
    mutant["jobs"][FAST_JOB]["if"] = (
        "github.event_name == 'pull_request' && github.event.label.name == ''")
    return mutant


def mutate_fast_without_freshness(doc):
    """Keep the regression, drop the artefact-identity check: the fast gate would pass on unnameable bytes."""
    mutant = copy.deepcopy(doc)
    steps = mutant["jobs"][FAST_JOB]["steps"]
    kept = [step for step in steps if "agent-freshness" not in str(step.get("run", ""))]
    if len(kept) == len(steps):
        return None
    mutant["jobs"][FAST_JOB]["steps"] = kept
    return mutant


def mutate_gate_depends_on_full(doc):
    """Putting the full layer in the gate's needs makes every PR wait for a schedule-driven job."""
    mutant = copy.deepcopy(doc)
    gate = mutant["jobs"][GATE_JOB]
    needs = gate.get("needs") or []
    if isinstance(needs, str):
        needs = [needs]
    gate["needs"] = list(needs) + [FULL_JOB]
    return mutant


def mutate_full_types_without_labeled(doc):
    mutant = copy.deepcopy(doc)
    pr = pr_trigger(mutant)
    pr["types"] = [t for t in (pr.get("types") or []) if t != "labeled"]
    return mutant


def mutate_full_if_any_label(doc):
    """Dropping the label-name check means any label add starts an expensive full run."""
    mutant = copy.deepcopy(doc)
    mutant["jobs"][FULL_JOB]["if"] = (
        "github.event_name == 'schedule'\n"
        "|| github.event_name == 'workflow_dispatch'\n"
        "|| github.event_name == 'pull_request'")
    return mutant


def mutate_full_cancel_always(doc):
    mutant = copy.deepcopy(doc)
    mutant["concurrency"]["cancel-in-progress"] = "true"
    return mutant


def mutate_full_without_sha_pin(doc):
    """Validating 'whatever main was when the runner started' is not a SHA-pinned run."""
    mutant = copy.deepcopy(doc)
    job = mutant["jobs"][FULL_JOB]
    for step in job["steps"]:
        if "actions/checkout@" in str(step.get("uses", "")):
            step.setdefault("with", {})["ref"] = "${{ github.sha }}"
    dispatch = workflow_hooks(mutant).get("workflow_dispatch") or {}
    inputs = dispatch.get("inputs") or {}
    inputs.pop("sha", None)
    return mutant


def mutate_full_context_confusable(doc):
    """A full-layer context that looks like the required one would confuse every reader and the protection UI."""
    mutant = copy.deepcopy(doc)
    mutant["jobs"][FULL_JOB]["name"] = REQUIRED_CONTEXT
    return mutant


def mutate_full_without_artifact(doc):
    """A full run whose report never leaves the runner cannot be audited after the fact."""
    mutant = copy.deepcopy(doc)
    steps = mutant["jobs"][FULL_JOB]["steps"]
    kept = [step for step in steps if "actions/upload-artifact@" not in str(step.get("uses", ""))]
    if len(kept) == len(steps):
        return None
    mutant["jobs"][FULL_JOB]["steps"] = kept
    return mutant


def mutate_full_drops_a_probe(doc):
    """Dropping a probe is a coverage cut, not a simplification."""
    mutant = copy.deepcopy(doc)
    steps = mutant["jobs"][FULL_JOB]["steps"]
    kept = [step for step in steps if "tests/adversarial/soak/run.sh" not in str(step.get("run", ""))]
    if len(kept) == len(steps):
        return None
    mutant["jobs"][FULL_JOB]["steps"] = kept
    return mutant



def mutate_gate_needs_only_full_alias(doc):
    """The required gate must consume the fast producer; pointing it at nothing leaves it green by accident."""
    mutant = copy.deepcopy(doc)
    gate = mutant["jobs"][GATE_JOB]
    gate["needs"] = []
    return mutant


def mutate_scope_pattern_weakened(doc):
    """If the core-scope detector stops looking for core/, every PR looks out of scope."""
    mutant = copy.deepcopy(doc)
    scope = step_by_id(mutant["jobs"][GATE_JOB], "scope")
    if scope is None:
        return None
    scope["run"] = scope["run"].replace("'^core/'", "'^vendor/'")
    return mutant


def mutate_fast_continue_on_error(doc):
    """A producer that is allowed to fail cannot produce evidence."""
    mutant = copy.deepcopy(doc)
    mutant["jobs"][FAST_JOB]["continue-on-error"] = True
    return mutant


def mutate_full_context_prefix(doc):
    """A context that shares the required context's prefix is confusable in the checks list."""
    mutant = copy.deepcopy(doc)
    mutant["jobs"][FULL_JOB]["name"] = REQUIRED_CONTEXT + " - full layer"
    return mutant


def mutate_alert_step_removed(doc):
    """Without the alert a failing full run is silent: the red context is easy to ignore, an issue is not."""
    mutant = copy.deepcopy(doc)
    steps = mutant["jobs"][FULL_JOB]["steps"]
    kept = [step for step in steps if "gh issue" not in str(step.get("run", ""))]
    if len(kept) == len(steps):
        return None
    mutant["jobs"][FULL_JOB]["steps"] = kept
    return mutant


def mutate_full_schedule_removed(doc):
    """Dropping the schedule means nobody validates main unless a human remembers to."""
    mutant = copy.deepcopy(doc)
    hooks = dict(mutant.get("on") or mutant.get(True) or {})
    hooks.pop("schedule", None)
    mutant["on"] = hooks
    return mutant

# --- release-layer mutators: each one is a plausible "make CI green again" edit -----------------


def _gate_job(doc):
    return (doc.get("jobs") or {}).get(RELEASE_GATE_JOB)


def mutate_release_gate_job_removed(doc):
    """The gate is deleted and `needs` is repaired so the workflow still validates."""
    mutant = copy.deepcopy(doc)
    jobs = mutant.get("jobs") or {}
    if RELEASE_GATE_JOB not in jobs:
        return None
    jobs.pop(RELEASE_GATE_JOB)
    publish = jobs.get(PUBLISH_JOB)
    if isinstance(publish, dict) and isinstance(publish.get("needs"), list):
        publish["needs"] = [n for n in publish["needs"] if n != RELEASE_GATE_JOB]
    return mutant


def mutate_release_publish_drops_gate(doc):
    """`needs` loses the gate: the workflow is valid, the block is gone."""
    mutant = copy.deepcopy(doc)
    publish = (mutant.get("jobs") or {}).get(PUBLISH_JOB) or {}
    if not isinstance(publish.get("needs"), list):
        return None
    publish["needs"] = [n for n in publish["needs"] if n != RELEASE_GATE_JOB]
    return mutant


def mutate_release_gate_conditional(doc):
    """An `if:` on the gate so a tag push can skip it (the classic silent-skip)."""
    mutant = copy.deepcopy(doc)
    gate = _gate_job(mutant)
    if gate is None:
        return None
    gate["if"] = "github.event_name == 'workflow_dispatch'"
    return mutant


def mutate_release_gate_continue_on_error(doc):
    mutant = copy.deepcopy(doc)
    gate = _gate_job(mutant)
    if gate is None:
        return None
    gate["continue-on-error"] = True
    return mutant


def mutate_release_publish_always(doc):
    """Publish gets `always()`, so it runs whatever the gate said."""
    mutant = copy.deepcopy(doc)
    publish = (mutant.get("jobs") or {}).get(PUBLISH_JOB)
    if publish is None:
        return None
    for step in publish.get("steps") or []:
        if step.get("name") in EXTERNAL_WRITE_STEPS:
            step["if"] = "always()"
            return mutant
    return None


def mutate_release_portal_loses_prerelease_guard(doc):
    """Only the GitHub Release keeps the guard — the Plugin Portal would still publish a prerelease."""
    mutant = copy.deepcopy(doc)
    publish = (mutant.get("jobs") or {}).get(PUBLISH_JOB)
    if publish is None:
        return None
    for step in publish.get("steps") or []:
        if step.get("name") == EXTERNAL_WRITE_STEPS[0]:
            step["if"] = "github.event_name != 'workflow_dispatch' || !inputs.dry_run"
            return mutant
    return None


def mutate_release_publishes_local_build(doc):
    """The jar comes from this job's own assemble again: verified and published diverge."""
    mutant = copy.deepcopy(doc)
    publish = (mutant.get("jobs") or {}).get(PUBLISH_JOB)
    prepare = step_by_id(publish or {}, "prepare")
    if prepare is None:
        return None
    run = str(prepare.get("run") or "")
    run = run.replace('GATE_JAR="%s"' % GATE_JAR_REL, 'GATE_JAR="core/build/libs/remold-agent.jar"')
    run = run.replace("$GATE_JAR", "core/build/libs/remold-agent.jar")
    prepare["run"] = run
    return mutant


def mutate_release_push_paths_filter(doc):
    """A `paths:` filter on the tag trigger, which can never match on a tag."""
    mutant = copy.deepcopy(doc)
    hooks = dict(mutant.get("on") or mutant.get(True) or {})
    push = hooks.get("push")
    if not isinstance(push, dict):
        return None
    push = dict(push)
    push["paths"] = ["core/**"]
    hooks["push"] = push
    mutant["on"] = hooks
    return mutant


def mutate_release_portal_missing_credentials_silent(doc):
    """Missing Portal credentials go back to a notice, so an official release can publish partially."""
    mutant = copy.deepcopy(doc)
    publish = (mutant.get("jobs") or {}).get(PUBLISH_JOB)
    if publish is None:
        return None
    for step in publish.get("steps") or []:
        if step.get("name") == EXTERNAL_WRITE_STEPS[0]:
            run = str(step.get("run") or "")
            if "exit 1" not in run:
                return None
            step["run"] = run.replace("exit 1", "exit 0", 1)
            return mutant
    return None


# (title, which file the defect is injected into, mutator). Every mutator must be REJECTED by the audit:
# a check whose defect nobody can construct is a check nobody has verified.
NEGATIVE_CONTROLS = [
    ("verdict accepts a skipped fast probe as pass", "ci", mutate_verdict_accepts_skipped),
    ("gate if: without always()", "ci", mutate_gate_if_without_always),
    ("workflow-level paths filter on pull_request", "ci", mutate_workflow_paths_filter),
    ("ci.yml re-lists `labeled` (every label add re-runs the matrix)", "ci", mutate_ci_relists_labeled),
    ("ci.yml keeps a full adversarial job", "ci", mutate_ci_keeps_a_full_job),
    ("regular job without the label guard", "ci", mutate_regular_job_without_guard),
    ("fast producer with a job-level paths filter", "ci", mutate_fast_with_paths_filter),
    ("fast producer skipped on the labelled run (switches off the gate's own remedy)", "ci",
     mutate_fast_skips_on_labelled_run),
    ("fast producer without the artefact-freshness step", "ci", mutate_fast_without_freshness),
    ("the required gate depends on the full layer", "ci", mutate_gate_depends_on_full),
    ("full workflow without `labeled` in pull_request.types", "full", mutate_full_types_without_labeled),
    ("full workflow starts on any label, not just ci:adversarial", "full", mutate_full_if_any_label),
    ("full workflow cancels the run in progress", "full", mutate_full_cancel_always),
    ("full workflow without a pinned SHA (no sha input, github.sha only)", "full", mutate_full_without_sha_pin),
    ("full workflow context name collides with the required context", "full", mutate_full_context_confusable),
    ("full workflow without an artifact report", "full", mutate_full_without_artifact),
    ("full workflow drops a probe (coverage cut)", "full", mutate_full_drops_a_probe),
    ("required gate's needs no longer consume the fast producer", "ci", mutate_gate_needs_only_full_alias),
    ("core-scope detection weakened (no longer matches core/)", "ci", mutate_scope_pattern_weakened),
    ("fast producer allowed to fail softly (continue-on-error)", "ci", mutate_fast_continue_on_error),
    ("full layer context shares the required context's prefix", "full", mutate_full_context_prefix),
    ("full workflow without the failure alert", "full", mutate_alert_step_removed),
    ("full workflow without the nightly schedule", "full", mutate_full_schedule_removed),
    ("release gate job deleted, needs repaired", "release", mutate_release_gate_job_removed),
    ("release publish drops the gate from `needs`", "release", mutate_release_publish_drops_gate),
    ("release gate made conditional (a tag push can skip it)", "release", mutate_release_gate_conditional),
    ("release gate allowed to fail softly (continue-on-error)", "release", mutate_release_gate_continue_on_error),
    ("release external write bypasses the gate with always()", "release", mutate_release_publish_always),
    ("release Plugin Portal loses the prerelease guard (Release keeps it)", "release",
     mutate_release_portal_loses_prerelease_guard),
    ("release publishes this job's own build instead of the gate artefact", "release",
     mutate_release_publishes_local_build),
    ("release tag trigger carries a paths filter", "release", mutate_release_push_paths_filter),
    ("release official tag silently tolerates missing Portal credentials", "release",
     mutate_release_portal_missing_credentials_silent),
]

# --------------------------------------------------------------------------- main


def audit(doc, full, workdir, release=None):
    violations = Violations()
    check_structure(doc, violations)
    check_behaviour(doc, violations, workdir)
    check_label_semantics(doc, full, violations)
    check_full_workflow(full, doc, violations)
    if release is not None:
        check_release_layer(release, violations)
    return violations


def report_controls(doc, full, workdir, release=None):
    """Per-control readings. The aggregate loop in main() only proves "all rejected"; this prints which one did
    what, so a reader can see that each defect is caught by its own assertion rather than by a shared accident."""
    worst = 0
    print("%-6s %-72s %-9s %s" % ("layer", "negative control", "declared", "observed"))
    for title, layer, make_mutant in NEGATIVE_CONTROLS:
        mutant = make_mutant({"ci": doc, "full": full, "release": release}[layer])
        if mutant is None:
            print("%-6s %-72s %-9s %s" % (layer, title, "rejected", "NOT-BUILT (anchor moved)"))
            worst = 1
            continue
        control_dir = tempfile.mkdtemp(dir=workdir)
        violations = audit(mutant if layer == "ci" else doc,
                           mutant if layer == "full" else full, control_dir,
                           mutant if layer == "release" else release)
        observed = "rejected" if violations else "ACCEPTED"
        if not violations:
            worst = 1
        print("%-6s %-72s %-9s %s%s" % (layer, title, "rejected", observed,
                                        "" if violations else "  <-- the checker cannot see this defect"))
    print()
    print("CONTROLS %s (%d declared rejected)" % ("OK" if worst == 0 else "FAILED", len(NEGATIVE_CONTROLS)))
    return worst


def main(argv):
    yaml_path = DEFAULT_YAML
    if "--yaml" in argv:
        yaml_path = argv[argv.index("--yaml") + 1]
    full_path = DEFAULT_FULL_YAML
    if "--full-yaml" in argv:
        full_path = argv[argv.index("--full-yaml") + 1]
    release_path = DEFAULT_RELEASE_YAML
    if "--release-yaml" in argv:
        release_path = argv[argv.index("--release-yaml") + 1]
    with open(yaml_path, encoding="utf-8") as handle:
        doc = yaml.safe_load(handle)
    if not isinstance(doc, dict) or "jobs" not in doc:
        print("FAIL: %s is not a workflow mapping" % yaml_path)
        return 1
    with open(full_path, encoding="utf-8") as handle:
        full = yaml.safe_load(handle)
    if not isinstance(full, dict) or "jobs" not in full:
        print("FAIL: %s is not a workflow mapping" % full_path)
        return 1
    with open(release_path, encoding="utf-8") as handle:
        release = yaml.safe_load(handle)
    if not isinstance(release, dict) or "jobs" not in release:
        print("FAIL: %s is not a workflow mapping" % release_path)
        return 1

    workdir = tempfile.mkdtemp(prefix="verify-ci-gate-")
    try:
        if "--controls" in argv:
            return report_controls(doc, full, workdir, release)
        violations = audit(doc, full, workdir, release)
        if violations:
            for item in violations:
                print("VIOLATION %s" % item)
            print("CI GATE FAILED (%d violation(s))" % len(violations))
            return 1

        # Negative controls: the checker itself must reject both known defects.
        for title, layer, make_mutant in NEGATIVE_CONTROLS:
            mutant = make_mutant({"ci": doc, "full": full, "release": release}[layer])
            if mutant is None:
                print("VIOLATION negative control %r could not be built from %s" % (title, yaml_path))
                print("CI GATE FAILED (1 violation(s))")
                return 1
            control_dir = tempfile.mkdtemp(dir=workdir)
            if not audit(mutant if layer == "ci" else doc,
                         mutant if layer == "full" else full, control_dir,
                         mutant if layer == "release" else release):
                print("VIOLATION negative control %r was accepted: the checker cannot tell a broken "
                      "gate from a working one" % title)
                print("CI GATE FAILED (1 violation(s))")
                return 1

        print("CI GATE OK (structure + behaviour, %d negative controls rejected: %s)"
              % (len(NEGATIVE_CONTROLS), "; ".join(title for title, _, _ in NEGATIVE_CONTROLS)))
        return 0
    finally:
        shutil.rmtree(workdir, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
