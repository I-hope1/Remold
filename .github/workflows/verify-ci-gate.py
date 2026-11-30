#!/usr/bin/env python3
"""Machine check for the C7 merge gate in .github/workflows/ci.yml.

One command, no CI run needed:

    python3 .github/workflows/verify-ci-gate.py

It answers three questions and exits 0 only when all of them hold:

  1. STRUCTURE — the gate job exists and is shaped so that "skipped" can never pass:
     `needs` includes `adversarial`, its `if` uses `always()` (so the job survives the
     adversarial job being skipped), it has no workflow-level `paths:` filter, and none of
     its steps carries an `if:` that could turn the verdict into a silent skip.

  2. BEHAVIOUR — the shell text embedded in the two gate steps is extracted from the YAML and
     executed for real (the `git diff` step against a throw-away repository, the verdict step
     against simulated `needs` results):
       a. core/** change  + adversarial skipped   -> gate fails
       b. core/** change  + adversarial success   -> gate passes
       c. no core change  + adversarial skipped   -> gate passes
       d. core/** change  + adversarial cancelled -> gate fails
       e. unknown core-changed signal             -> gate fails (fail-closed)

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
REGULAR_JOBS = ["test", "test-dcevm", "p05-probe", "build-jars", "verify-macos", "verify-windows"]
# The only label expression that survives to the next push: the PR carries its labels, so the array is populated
# on every event that has a pull_request object, while `github.event.label.name` is populated on `labeled` only.
LABEL_ARRAY_EXPR = "contains(github.event.pull_request.labels.*.name, 'ci:adversarial')"
DEFAULT_YAML = os.path.join(
    os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))),
    ".github", "workflows", "ci.yml")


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
    v.check(ADVERSARIAL_JOB in needs,
            "%s.needs must include %r (got %r)" % (GATE_JOB, ADVERSARIAL_JOB, needs))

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

    # The remedy the gate prints has to be reachable: labelled runs must actually be dispatched.
    pr = pr_trigger(doc)
    if v.check(isinstance(pr, dict), "on.pull_request must be a mapping (got %r)" % type(pr).__name__):
        types = pr.get("types") or []
        v.check("labeled" in types,
                "on.pull_request.types must include 'labeled', otherwise labelling a PR dispatches "
                "nothing and the gate's remedy is a dead end (got %r)" % (types,))

    adv_if = str((jobs.get(ADVERSARIAL_JOB) or {}).get("if", ""))
    adv_if_norm = " ".join(adv_if.replace('"', "'").split())
    v.check(LABEL_ARRAY_EXPR in adv_if_norm,
            "%s.if must gate on the PR label ARRAY (%s): `github.event.label.name` only exists on "
            "`labeled` events, so a label that was added once would never run the probes again on the "
            "following pushes (got %r)" % (ADVERSARIAL_JOB, LABEL_ARRAY_EXPR, adv_if))
    v.check("github.event.label.name" not in adv_if_norm,
            "%s.if must not read `github.event.label.name`: on synchronize/opened/reopened it is empty, so "
            "the label would be consumed by the single `labeled` event (got %r)"
            % (ADVERSARIAL_JOB, adv_if))
    v.check("github.event_name == 'schedule'" in adv_if_norm
            and "github.event_name == 'workflow_dispatch'" in adv_if_norm,
            "%s.if must keep the schedule and workflow_dispatch channels (got %r)"
            % (ADVERSARIAL_JOB, adv_if))
    v.check("github.event_name == 'pull_request'" in adv_if_norm,
            "%s.if must keep the PR channel scoped to pull_request events (got %r)"
            % (ADVERSARIAL_JOB, adv_if))

    conc = doc.get("concurrency")
    if v.check(isinstance(conc, dict), "top-level concurrency must be a mapping"):
        group = str(conc.get("group", ""))
        cancel = str(conc.get("cancel-in-progress", ""))
        v.check("github.event.label.name" in group,
                "concurrency.group must include the label name so a labelled run gets its own group "
                "(got %r)" % group)
        v.check("github.event.label.name" in cancel,
                "concurrency.cancel-in-progress must depend on the label name so a labelled run does "
                "not cancel the regular run (got %r)" % cancel)

    for name in REGULAR_JOBS:
        job = jobs.get(name)
        if not v.check(job is not None, "missing regular job %r" % name):
            continue
        job_if = str(job.get("if", ""))
        v.check("github.event.label.name" in job_if,
                "%s.if must skip labelled runs (only build-native + %s should run then); got %r"
                % (name, ADVERSARIAL_JOB, job_if))


# --------------------------------------------------------------------------- behaviour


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

    scenarios = [
        ("core changed + adversarial skipped", "true", "skipped", False),
        ("core changed + adversarial success", "true", "success", True),
        ("no core change + adversarial skipped", "false", "skipped", True),
        ("core changed + adversarial cancelled", "true", "cancelled", False),
        ("core changed + adversarial failure", "true", "failure", False),
        ("unknown scope signal + adversarial success", "unknown", "success", False),
    ]
    for title, core_changed, result, want_pass in scenarios:
        out_path = os.path.join(workdir, "verdict_%s_%s.txt" % (core_changed, result))
        open(out_path, "w").close()
        res = run_shell(verdict["run"], {"CORE_CHANGED": core_changed,
                                         "ADVERSARIAL_RESULT": result,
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
ADVERSARIAL_IF_TABLE = [
    ("label present + synchronize (a follow-up push after labelling)",
     {"event": "pull_request", "label_name": "", "labels": ["ci:adversarial"]}, True),
    ("label present + opened", {"event": "pull_request", "label_name": "", "labels": ["ci:adversarial"]}, True),
    ("labelled event with the ci label",
     {"event": "pull_request", "label_name": "ci:adversarial", "labels": ["ci:adversarial"]}, True),
    ("no ci label + synchronize", {"event": "pull_request", "label_name": "", "labels": ["bug"]}, False),
    ("no labels at all + synchronize", {"event": "pull_request", "label_name": "", "labels": []}, False),
    ("nightly", {"event": "schedule", "label_name": "", "labels": []}, True),
    ("manual dispatch", {"event": "workflow_dispatch", "label_name": "", "labels": []}, True),
    ("push to main (no pull_request context)",
     {"event": "push", "label_name": "", "labels": ["ci:adversarial"]}, False),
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


def check_label_semantics(doc, v):
    jobs = doc.get("jobs") or {}
    adv_if = str((jobs.get(ADVERSARIAL_JOB) or {}).get("if", ""))
    for description, context, expected in ADVERSARIAL_IF_TABLE:
        try:
            actual = eval_github_if(adv_if, context)
        except ValueError as error:
            v.append("behaviour: cannot evaluate %s.if for %r: %s" % (ADVERSARIAL_JOB, description, error))
            continue
        v.check(actual == expected,
                "%s.if must be %s for %r (label semantics: a label is a persistent requirement, not a "
                "one-shot trigger); got %r from %r"
                % (ADVERSARIAL_JOB, expected, description, actual, adv_if))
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
    """A gate that treats `skipped` as success: exactly the C7 failure mode."""
    mutant = copy.deepcopy(doc)
    verdict = step_by_id(mutant["jobs"][GATE_JOB], "verdict")
    original = verdict["run"]
    marker = 'if [ "$adversarial_result" = "skipped" ]; then'
    if marker not in original:
        return None
    verdict["run"] = original.replace(marker, 'if [ "$adversarial_result" = "skipped" ]; then\n            exit 0')
    return mutant


def mutate_types_without_labeled(doc):
    mutant = copy.deepcopy(doc)
    pr = pr_trigger(mutant)
    pr["types"] = [t for t in (pr.get("types") or []) if t != "labeled"]
    return mutant


def mutate_gate_if_without_always(doc):
    mutant = copy.deepcopy(doc)
    gate = mutant["jobs"][GATE_JOB]
    gate["if"] = "success() && github.event_name == 'pull_request'"
    return mutant


def mutate_workflow_paths_filter(doc):
    mutant = copy.deepcopy(doc)
    pr_trigger(mutant)["paths"] = ["docs/**"]
    return mutant


def mutate_adversarial_if_uses_label_name(doc):
    """The defect PR #106 exposed: read `github.event.label.name` instead of the PR's label array."""
    mutant = copy.deepcopy(doc)
    mutant["jobs"][ADVERSARIAL_JOB]["if"] = (
        "github.event_name == 'schedule'\n"
        "|| github.event_name == 'workflow_dispatch'\n"
        "|| (github.event_name == 'pull_request' && github.event.label.name == 'ci:adversarial')")
    return mutant


def mutate_cancel_always(doc):
    mutant = copy.deepcopy(doc)
    mutant["concurrency"]["cancel-in-progress"] = "true"
    return mutant


def mutate_regular_job_without_guard(doc):
    mutant = copy.deepcopy(doc)
    mutant["jobs"]["test"]["if"] = "github.event_name != 'schedule'"
    return mutant


NEGATIVE_CONTROLS = [
    ("verdict accepts `skipped` as pass", mutate_verdict_accepts_skipped),
    ("pull_request.types without `labeled`", mutate_types_without_labeled),
    ("gate if: without always()", mutate_gate_if_without_always),
    ("workflow-level paths filter on pull_request", mutate_workflow_paths_filter),
    ("cancel-in-progress unconditionally true", mutate_cancel_always),
    ("regular job without the label guard", mutate_regular_job_without_guard),
    ("adversarial if reads event.label.name instead of the PR label array",
     mutate_adversarial_if_uses_label_name),
]

# --------------------------------------------------------------------------- main


def audit(doc, workdir):
    violations = Violations()
    check_structure(doc, violations)
    check_behaviour(doc, violations, workdir)
    check_label_semantics(doc, violations)
    return violations


def main(argv):
    yaml_path = DEFAULT_YAML
    if "--yaml" in argv:
        yaml_path = argv[argv.index("--yaml") + 1]
    with open(yaml_path, encoding="utf-8") as handle:
        doc = yaml.safe_load(handle)
    if not isinstance(doc, dict) or "jobs" not in doc:
        print("FAIL: %s is not a workflow mapping" % yaml_path)
        return 1

    workdir = tempfile.mkdtemp(prefix="verify-ci-gate-")
    try:
        violations = audit(doc, workdir)
        if violations:
            for item in violations:
                print("VIOLATION %s" % item)
            print("CI GATE FAILED (%d violation(s))" % len(violations))
            return 1

        # Negative controls: the checker itself must reject both known defects.
        for title, make_mutant in NEGATIVE_CONTROLS:
            mutant = make_mutant(doc)
            if mutant is None:
                print("VIOLATION negative control %r could not be built from %s" % (title, yaml_path))
                print("CI GATE FAILED (1 violation(s))")
                return 1
            control_dir = tempfile.mkdtemp(dir=workdir)
            if not audit(mutant, control_dir):
                print("VIOLATION negative control %r was accepted: the checker cannot tell a broken "
                      "gate from a working one" % title)
                print("CI GATE FAILED (1 violation(s))")
                return 1

        print("CI GATE OK (structure + behaviour, %d negative controls rejected: %s)"
              % (len(NEGATIVE_CONTROLS), "; ".join(title for title, _ in NEGATIVE_CONTROLS)))
        return 0
    finally:
        shutil.rmtree(workdir, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
