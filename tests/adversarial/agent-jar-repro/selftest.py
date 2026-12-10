#!/usr/bin/env python3
"""Self-test for the three scripts that decide, record and judge the agent-jar reproducibility gate.

Run: python3 tests/adversarial/agent-jar-repro/selftest.py    (no build, no network, exit 0 = all cases hold)

The suites are negative as well as positive on purpose. A scope rule set that can only say IN-SCOPE
would run the expensive gate everywhere; one that can only say NOT-IN-SCOPE would never verify
anything, and neither would ever be noticed. Same for the record: "all layers agree" has to be a
reading taken from the archives, so each case breaks exactly one layer (timestamp, order, content,
compression) and requires the record to catch that one.
"""
import contextlib
import hashlib
import importlib.util
import io
import os
import subprocess
import sys
import tempfile
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
# loading the gate scripts must not leave __pycache__ inside the repository
sys.dont_write_bytecode = True
FIXED_TIME = (1980, 2, 1, 0, 0, 0)
OTHER_TIME = (2026, 12, 10, 4, 56, 34)
ENTRIES = [("META-INF/MANIFEST.MF", b"Manifest-Version: 1.0\n"),
           ("remold/AgentBootstrap.class", b"\xca\xfe\xba\xbe bootstrap"),
           ("remold/RemoldAgent.class", b"\xca\xfe\xba\xbe agent")]

FAILURES = []
CASES = [0]


def load(name):
    path = os.path.join(HERE, name + ".py")
    spec = importlib.util.spec_from_file_location("jarrepro_" + name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def case(name, ok, detail=""):
    CASES[0] += 1
    print("SELFTEST CASE %-56s %s%s" % (name, "ok" if ok else "FAIL", "" if ok else "  " + detail))
    if not ok:
        FAILURES.append(name)


def make_jar(path, entries=ENTRIES, date_time=FIXED_TIME, compress=zipfile.ZIP_DEFLATED):
    """Writes a jar whose entry order, timestamps and compression are exactly what was asked for."""
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as zf:
        for name, data in entries:
            info = zipfile.ZipInfo(name, date_time=date_time)
            info.compress_type = compress if isinstance(compress, int) else compress.get(name, zipfile.ZIP_DEFLATED)
            zf.writestr(info, data)


def rounds_dir(root, jars):
    """jars: list of kwargs dicts; returns the round directories."""
    dirs = []
    for index, kwargs in enumerate(jars, start=1):
        directory = os.path.join(root, "r%d" % index)
        os.makedirs(directory, exist_ok=True)
        make_jar(os.path.join(directory, "agent.jar"), **kwargs)
        dirs.append(directory)
    return dirs


# --------------------------------------------------------------------------- scope


def scope_suite(scope):
    table = [
        # (title, event, status, changed files, expected decision, expected reason, must match)
        ("docs-only PR is out of scope", "pull_request", "diff",
         ["docs/status.md", "README.md"], "NOT-IN-SCOPE", "no-build-input-change", None),
        ("empty diff is out of scope", "pull_request", "diff", [], "NOT-IN-SCOPE",
         "no-build-input-change", None),
        ("source-only change is out of scope (content, not archive format)", "pull_request", "diff",
         ["core/src/remold/RemoldAgent.java", "tests/src/TwoPhaseProbe.java"], "NOT-IN-SCOPE",
         "no-build-input-change", None),
        ("core/build.gradle (shadowJar + writeStampIntoJar) is in scope", "pull_request", "diff",
         ["core/build.gradle"], "IN-SCOPE", "build-input-change", "release-archive-script:core/build.gradle"),
        ("plugin-mixin archive script is in scope", "pull_request", "diff",
         ["plugin-mixin/build.gradle"], "IN-SCOPE", "build-input-change",
         "release-archive-script:plugin-mixin/build.gradle"),
        ("gradle wrapper is in scope", "pull_request", "diff",
         ["gradle/wrapper/gradle-wrapper.properties"], "IN-SCOPE", "build-input-change",
         "gradle-wrapper:gradle/wrapper/gradle-wrapper.properties"),
        ("gradlew script is in scope", "pull_request", "diff", ["gradlew"], "IN-SCOPE",
         "build-input-change", "gradle-wrapper:gradlew"),
        ("buildSrc is in scope", "pull_request", "diff", ["buildSrc/src/main/java/Repro.java"],
         "IN-SCOPE", "build-input-change", "buildsrc:buildSrc/src/main/java/Repro.java"),
        ("the gate's own scripts are in scope", "pull_request", "diff",
         ["tests/adversarial/agent-jar-repro/record.py"], "IN-SCOPE", "build-input-change",
         "repro-gate-itself:tests/adversarial/agent-jar-repro/record.py"),
        ("the CI wiring itself is in scope (cannot switch the gate off silently)", "pull_request",
         "diff", [".github/workflows/ci.yml"], "IN-SCOPE", "build-input-change",
         "ci-wiring:.github/workflows/ci.yml"),
        ("gradle.properties version is in scope", "pull_request", "diff", ["gradle.properties"],
         "IN-SCOPE", "build-input-change", "root-build-logic:gradle.properties"),
        ("unreadable diff fails closed to in scope", "pull_request", "unknown",
         ["docs/status.md"], "IN-SCOPE", "scope-unknown-fail-closed", None),
        ("push channel always verifies", "push", "diff", ["docs/status.md"], "IN-SCOPE",
         "channel-push-requires-full-verification", None),
        ("nightly channel always verifies", "schedule", "diff", [], "IN-SCOPE",
         "channel-schedule-requires-full-verification", None),
        ("manual dispatch always verifies", "workflow_dispatch", "diff", ["docs/status.md"], "IN-SCOPE",
         "channel-workflow_dispatch-requires-full-verification", None),
    ]
    for title, event, status, files, decision, reason, must_match in table:
        verdict = scope.decide(event, status, files)
        ok = verdict.decision == decision and verdict.reason == reason
        if ok and must_match is not None:
            ok = must_match in verdict.matched
        if ok and must_match is None and decision == "NOT-IN-SCOPE":
            ok = verdict.matched == []
        if ok and decision == "IN-SCOPE" and verdict.reason == "build-input-change":
            # only the matching file may be named; an unrelated changed file must not appear
            ok = all(entry.split(":", 1)[1] in files for entry in verdict.matched)
        case(title, ok, "got decision=%s reason=%s matched=%s" % (
            verdict.decision, verdict.reason, verdict.matched))

    # the record line shape the CI wiring greps for, and the channel/scope split it relies on
    line = scope.decide("pull_request", "diff", ["core/build.gradle"]).line()
    case("verdict line starts with the decision and carries reason/event/changed_files",
         line.startswith("IN-SCOPE reason=build-input-change event=pull_request changed_files=1 matched="),
         line)
    case("full_required is only true for IN-SCOPE",
         scope.decide("pull_request", "diff", ["core/build.gradle"]).full_required
         and not scope.decide("pull_request", "diff", ["docs/status.md"]).full_required)
    with tempfile.TemporaryDirectory() as root:
        changed = os.path.join(root, "changed.txt")
        with open(changed, "w", encoding="utf-8") as handle:
            handle.write("docs/status.md\ncore/build.gradle\n")
        gh_out = os.path.join(root, "gh_output.txt")
        out = os.path.join(root, "scope.txt")
        with contextlib.redirect_stdout(io.StringIO()) as buffer:
            rc = scope.main(["--event", "pull_request", "--files-file", changed,
                             "--github-output", gh_out, "--out", out])
        text = buffer.getvalue()
        outputs = dict(line.split("=", 1) for line in open(gh_out, encoding="utf-8").read().splitlines())
        case("cli records the verdict, the outputs and the file",
             rc == 0 and outputs.get("decision") == "IN-SCOPE"
             and outputs.get("full_required") == "true"
             and outputs.get("matched") == "release-archive-script:core/build.gradle"
             and "SCOPE-DECISION IN-SCOPE" in text
             and open(out, encoding="utf-8").read() == text,
             "rc=%s outputs=%s text=%r" % (rc, outputs, text))


# --------------------------------------------------------------------------- record


def record_suite(record):
    base = {"entries": ENTRIES}
    scenarios = [
        # (title, round kwargs list, expected RESULT, expected line holding "no")
        ("three identical rounds pass", [base, base, base], "PASS", None),
        ("one round with a fresh timestamp fails", [base, {"entries": ENTRIES, "date_time": OTHER_TIME}, base],
         "FAIL", "ZIP-TIMESTAMPS-SAME no"),
        ("entry order drift fails",
         [base, {"entries": [ENTRIES[1], ENTRIES[0], ENTRIES[2]]}, base], "FAIL", "ENTRY-ORDER-SAME no"),
        ("content drift fails (same names, different bytes)",
         [base, {"entries": [ENTRIES[0], (ENTRIES[1][0], b"\xca\xfe\xba\xbe other"), ENTRIES[2]]}, base],
         "FAIL", "ENTRY-CONTENT-HASHES-SAME no"),
        ("compression drift fails (stored instead of deflated)",
         [base, {"entries": ENTRIES, "compress": {ENTRIES[0][0]: zipfile.ZIP_STORED}}, base],
         "FAIL", "COMPRESSION-METADATA-SAME no"),
    ]
    for title, jars, expected, needle in scenarios:
        with tempfile.TemporaryDirectory() as root:
            dirs = rounds_dir(root, jars)
            entries_out = os.path.join(root, "entry-content.tsv")
            buffer = io.StringIO()
            with contextlib.redirect_stdout(buffer):
                rc = record.main(["--dirs"] + dirs + ["--sha", "deadbeef", "--entries", entries_out])
            text = buffer.getvalue()
            ok = text.strip().endswith("RESULT " + expected)
            if ok and needle:
                ok = needle in text
            if ok and expected == "PASS":
                ok = (rc == 0 and "ZIP-TIMESTAMPS-SAME yes" in text
                      and "COMPRESSION-METADATA-SAME yes" in text
                      and "ZIP-TIMESTAMP-VALUES 1 (1980-02-01T00:00:00)" in text
                      and "VALIDATED-SHA deadbeef" in text and "ROUNDS 3" in text
                      and text.count("ROUND r") == 3)
                manifest = open(entries_out, encoding="utf-8").read().splitlines()
                ok = ok and len(manifest) == len(ENTRIES)
                ok = ok and manifest[0].endswith("\tMETA-INF/MANIFEST.MF")
                ok = ok and manifest[0].split("\t")[0] != manifest[1].split("\t")[0]
            else:
                ok = ok and rc == 1
            case(title, ok, "rc=%s text=%r" % (rc, text))

    with tempfile.TemporaryDirectory() as root:
        dirs = rounds_dir(root, [base])
        with contextlib.redirect_stdout(io.StringIO()):
            rc = record.main(["--dirs"] + dirs)
        case("a single round is not a comparison (exit 2)", rc == 2, "rc=%s" % rc)
    with tempfile.TemporaryDirectory() as root:
        dirs = rounds_dir(root, [base, base])
        os.remove(os.path.join(dirs[1], "agent.jar"))
        with contextlib.redirect_stdout(io.StringIO()):
            rc = record.main(["--dirs"] + dirs)
        case("a round without its artefact is unusable (exit 2)", rc == 2, "rc=%s" % rc)


# --------------------------------------------------------------------------- verdict

IN_SCOPE_SCOPE = ("SCOPE-RULES count=6 ids=x\nSCOPE-DECISION IN-SCOPE\n"
                  "IN-SCOPE reason=build-input-change event=pull_request changed_files=1 "
                  "matched=release-archive-script:core/build.gradle\n")
NOT_IN_SCOPE_SCOPE = ("SCOPE-RULES count=6 ids=x\nSCOPE-DECISION NOT-IN-SCOPE\n"
                      "NOT-IN-SCOPE reason=no-build-input-change event=pull_request changed_files=2 "
                      "matched=none\n")
HEAD = "0123456789abcdef0123456789abcdef01234567"
GOOD_RECORD = ("VALIDATED-SHA %s\nROUNDS 3\nROUND r1 whole_sha256=aa entries=3 content_hash_set=bb\n"
               "ENTRY-CONTENT-HASHES-SAME yes (3 entries in r1)\nENTRY-ORDER-SAME yes\n"
               "ZIP-TIMESTAMP-VALUES 1 (1980-02-01T00:00:00)\nZIP-TIMESTAMPS-SAME yes (differing entries: 0)\n"
               "COMPRESSION-METADATA-SAME yes (differing entries per field: compress_type=0, crc=0)\n"
               "RESULT PASS\n" % HEAD)


def verdict_suite(verdict):
    scenarios = [
        # (title, scope text or None, record text or None, expected exit)
        ("in-scope run with matching evidence passes", IN_SCOPE_SCOPE, GOOD_RECORD, 0),
        ("in-scope run without evidence fails", IN_SCOPE_SCOPE, None, 1),
        ("in-scope run with two rounds fails (release gate needs three)", IN_SCOPE_SCOPE,
         GOOD_RECORD.replace("ROUNDS 3", "ROUNDS 2"), 1),
        ("in-scope evidence about another commit fails", IN_SCOPE_SCOPE,
         GOOD_RECORD.replace(HEAD, "f" * 40), 1),
        ("in-scope record that is not PASS fails", IN_SCOPE_SCOPE,
         GOOD_RECORD.replace("RESULT PASS", "RESULT FAIL"), 1),
        ("out-of-scope run passes without rebuilds", NOT_IN_SCOPE_SCOPE, None, 0),
        ("out-of-scope run that nevertheless left evidence fails", NOT_IN_SCOPE_SCOPE, GOOD_RECORD, 1),
        ("missing scope record fails closed", None, None, 1),
        ("two decisions in one record fail closed",
         IN_SCOPE_SCOPE + "SCOPE-DECISION IN-SCOPE\n", GOOD_RECORD, 1),
        ("decision line contradicting the verdict line fails closed",
         IN_SCOPE_SCOPE.replace("SCOPE-DECISION IN-SCOPE", "SCOPE-DECISION NOT-IN-SCOPE"), GOOD_RECORD, 1),
        ("verdict line without a reason fails closed",
         NOT_IN_SCOPE_SCOPE.replace("reason=no-build-input-change", "reason="), None, 1),
    ]
    for title, scope_text, record_text, expected in scenarios:
        with tempfile.TemporaryDirectory() as evidence:
            if scope_text is not None:
                with open(os.path.join(evidence, "scope.txt"), "w", encoding="utf-8") as handle:
                    handle.write(scope_text)
            if record_text is not None:
                with open(os.path.join(evidence, "record.txt"), "w", encoding="utf-8") as handle:
                    handle.write(record_text)
            buffer = io.StringIO()
            with contextlib.redirect_stdout(buffer):
                rc = verdict.main(["--evidence", evidence, "--head", HEAD])
            text = buffer.getvalue()
            ok = rc == expected
            if ok and expected == 0:
                ok = text.startswith("VERDICT PASS")
            if ok and expected != 0:
                ok = "VERDICT FAIL" in text and "::error::" in text
            case(title, ok, "rc=%s (expected %s) text=%r" % (rc, expected, text))


# --------------------------------------------------------------------------- wiring


def wiring_suite(wiring):
    """The wiring in ci.yml is the part that decides whether the gate runs: audit it, and prove the
    audit rejects the ways it can be switched off while the file still looks plausible."""
    path = os.path.join(HERE, "..", "..", "..", ".github", "workflows", "ci.yml")
    with open(os.path.abspath(path), encoding="utf-8") as handle:
        text = handle.read()
    case("ci.yml wiring satisfies the gate contract", wiring.check(text) == [],
         str(wiring.check(text))[:400])

    def mutate(title, mutate_text):
        mutant = mutate_text(text)
        ok = mutant != text and wiring.check(mutant) != []
        case(title, ok, "the audit accepted a wiring defect" if ok is False else "mutation was a no-op")

    mutate("audit rejects a workflow-level paths-ignore on pull_request",
           lambda t: t.replace("  pull_request:\n    types:",
                               "  pull_request:\n    paths-ignore:\n      - 'docs/**'\n    types:", 1))
    mutate("audit rejects a job-level paths filter",
           lambda t: t.replace("  agent-jar-repro:\n", "  agent-jar-repro:\n    paths:\n      - 'core/**'\n", 1))
    mutate("audit rejects a job-level if: (event-gated into silence)",
           lambda t: t.replace("  agent-jar-repro:\n",
                               "  agent-jar-repro:\n    if: github.event_name == 'schedule'\n", 1))
    mutate("audit rejects dropping the three-round gate command",
           lambda t: t.replace("tests/adversarial/agent-jar-repro/verify-reproducibility.sh", "true"))
    mutate("audit rejects a shrunken checkout (fetch-depth 1)",
           lambda t: t.replace("fetch-depth: 0", "fetch-depth: 1"))
    mutate("audit rejects dropping the NOT-IN-SCOPE record step",
           lambda t: t.replace("- name: Record NOT-IN-SCOPE", "- name: Record nothing"))
    mutate("audit rejects a verdict step that is not always()",
           lambda t: t.replace("if: always()", "if: success()"))
    mutate("audit rejects deleting the job", lambda t: t.replace("  agent-jar-repro:\n", "  agent-jar-nope:\n", 1))
    mutate("audit rejects a scope value the script's argparse would refuse",
           lambda t: t.replace("status=channel", "status=bogus", 1))
    mutate("audit rejects a scope call whose variable is never assigned",
           lambda t: t.replace('--status "$status"', '--status "$decision"', 1))
    mutate("audit rejects a missing nightly channel",
           lambda t: t.replace("  schedule:\n    - cron: '0 18 * * *'\n", "", 1))


def release_gate_suite():
    """The release judge: which evidence is enough to publish from, and which jar it hands over.

    Every case fabricates the evidence directory, so no build runs. The point is that each refusal has its
    own trigger — a wrong commit, a jar that is not the one the record describes, too few rounds, no record
    at all — because a release block that only ever sees good evidence has not been tested at all.
    """
    judge = os.path.join(HERE, "judge-release-evidence.sh")
    gate = os.path.join(HERE, "release-gate.sh")

    def evidence(root, validated="abc123", rounds=3, jar=b"AAAA", recorded_sha=None):
        os.makedirs(os.path.join(root, "r1"), exist_ok=True)
        jar_path = os.path.join(root, "r1", "agent.jar")
        with open(jar_path, "wb") as handle:
            handle.write(jar)
        sha = hashlib.sha256(jar).hexdigest()
        if rounds:
            with open(os.path.join(root, "record.txt"), "w", encoding="utf-8") as handle:
                handle.write("VALIDATED-SHA %s\n" % validated)
                for index in range(1, rounds + 1):
                    handle.write("ROUND r%d whole_sha256=%s\n" % (index, recorded_sha or sha))
        return root, sha

    def run(script, args):
        proc = subprocess.run(["bash", script] + args, capture_output=True, text=True)
        return proc.returncode, proc.stdout + proc.stderr

    with tempfile.TemporaryDirectory() as tmp:
        root, sha = evidence(os.path.join(tmp, "ok"))
        rc, out = run(judge, [root, "abc123"])
        case("release judge accepts matching evidence", rc == 0, "rc=%d %s" % (rc, out[-200:]))
        record = os.path.join(root, "gate-record.txt")
        text = open(record, encoding="utf-8").read() if os.path.exists(record) else ""
        case("release judge records the promoted jar's sha", ("AGENT-JAR-SHA256 %s" % sha) in text, text[:200])
        case("release judge marks the record as passable", "GATE-GATE-PASS true" in text, text[:200])
        promoted = os.path.join(root, "gate-out", "remold-agent.jar")
        case("release judge promotes exactly one jar",
             os.path.exists(promoted) and hashlib.sha256(open(promoted, "rb").read()).hexdigest() == sha)

    with tempfile.TemporaryDirectory() as tmp:
        root, _ = evidence(os.path.join(tmp, "other-commit"), validated="deadbeef")
        rc, out = run(judge, [root, "abc123"])
        case("release judge refuses evidence built from another commit", rc == 1, "rc=%d" % rc)
        case("release judge names the commit mismatch",
             "validated-sha-mismatch" in open(os.path.join(root, "gate-record.txt"), encoding="utf-8").read())
        case("release judge promotes nothing when it refuses",
             not os.path.exists(os.path.join(root, "gate-out", "remold-agent.jar")))

    with tempfile.TemporaryDirectory() as tmp:
        root, _ = evidence(os.path.join(tmp, "wrong-hash"),
                           recorded_sha="0" * 64)
        rc, out = run(judge, [root, "abc123"])
        case("release judge refuses a jar that is not the recorded one", rc == 1, "rc=%d" % rc)
        case("release judge names the hash mismatch",
             "round-jar-hash-mismatch" in open(os.path.join(root, "gate-record.txt"), encoding="utf-8").read())

    with tempfile.TemporaryDirectory() as tmp:
        root, _ = evidence(os.path.join(tmp, "two-rounds"), rounds=2)
        rc, _ = run(judge, [root, "abc123"])
        case("release judge refuses fewer than three rounds", rc == 1, "rc=%d" % rc)

    with tempfile.TemporaryDirectory() as tmp:
        root, _ = evidence(os.path.join(tmp, "no-record"), rounds=0)
        rc, _ = run(judge, [root, "abc123"])
        case("release judge refuses evidence without a record", rc == 2, "rc=%d" % rc)

    with tempfile.TemporaryDirectory() as tmp:
        root, _ = evidence(os.path.join(tmp, "no-jar"))
        os.remove(os.path.join(root, "r1", "agent.jar"))
        rc, _ = run(judge, [root, "abc123"])
        case("release judge refuses evidence without a round-1 jar", rc == 2, "rc=%d" % rc)

    with tempfile.TemporaryDirectory() as tmp:
        root, _ = evidence(os.path.join(tmp, "no-commit"))
        rc, _ = run(judge, [root, ""])
        case("release judge refuses an empty expected commit", rc == 2, "rc=%d" % rc)

    text = open(gate, encoding="utf-8").read()
    with tempfile.TemporaryDirectory() as tmp:
        empty = os.path.join(tmp, "empty.txt")
        open(empty, "w", encoding="utf-8").close()
        out = os.path.join(tmp, "out.txt")
        proc = subprocess.run(
            ["python3", os.path.join(HERE, "scope.py"), "--event", "push", "--status", "channel",
             "--files-file", empty, "--github-output", out],
            capture_output=True, text=True)
        case("scope CLI accepts the value the workflow passes on a push (status=channel)",
             proc.returncode == 0 and "SCOPE-DECISION IN-SCOPE" in proc.stdout,
             "rc=%d %s" % (proc.returncode, (proc.stderr or proc.stdout)[-160:]))
        case("a push channel decision is recorded as requiring the full verification",
             os.path.exists(out) and "full_required=true" in open(out, encoding="utf-8").read())

    case("release gate runs the shared judge instead of its own copy",
         "judge-release-evidence.sh" in text)
    case("release gate keeps the round failure distinct from a stable archive",
         "rounds_rc == 1 ? 1 : 2" in text)


def main():
    scope = load("scope")
    record = load("record")
    verdict = load("verdict")
    wiring = load("wiring_check")
    scope_suite(scope)
    record_suite(record)
    verdict_suite(verdict)
    wiring_suite(wiring)
    release_gate_suite()
    if FAILURES:
        print("SELFTEST FAIL (%d of %d cases)" % (len(FAILURES), CASES[0]))
        for name in FAILURES:
            print("SELFTEST FAILED-CASE %s" % name)
        return 1
    print("SELFTEST PASS (%d cases: scope decision, record layers, fail-closed verdict, CI wiring, release judge, push channel)"
          % CASES[0])
    return 0


if __name__ == "__main__":
    sys.exit(main())
