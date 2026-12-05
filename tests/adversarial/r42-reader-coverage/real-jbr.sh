#!/usr/bin/env bash
# Real-JVM run of the reader scan: a real agent, a real Instrumentation, one scenario per process.
#
# The sibling run.sh drives the same scan with a minimal Instrumentation stub - enough to vary the batch-to-file
# mapping, and useless for the question this script asks, which is whether the three states really appear when the
# reader universe is a live JVM's loaded classes.
#
#   -javaagent:core/build/libs/remold-agent.jar   loads the real agent, so premain installs the Instrumentation and
#                                                appends the jar to the bootstrap search path;
#   -Xbootclasspath/a:$PROBE                      puts the probe in the same loader (the bootstrap one) as `remold.*`,
#                                                which is what keeps it in the same runtime package - the scan entry
#                                                point is package-private;
#   one process per scenario                      the scan reads the loaded classes, so a shared JVM would leak one
#                                                scenario's reader universe into the next.
#
#   bash tests/adversarial/r42-reader-coverage/real-jbr.sh
set -uo pipefail
cd "$(dirname "$0")"
ROOT="$(cd ../../.. && pwd)"
JBR="${JBR_HOME:-/opt/idea/jbr}"
JAR="$ROOT/core/build/libs/remold-agent.jar"
OUT="results/real-jbr"
PB="$OUT/probe"
FIX="$OUT/fixtures"
WORK="$OUT/work"

[ -x "$JBR/bin/java" ] || { echo "INCONCLUSIVE: no JBR at $JBR" >&2; exit 3; }
[ -f "$JAR" ] || { echo "INCONCLUSIVE: missing $JAR (run :core:shadowJar first)" >&2; exit 3; }

# The scenarios that lock a directory must be undone even on failure: a mode-000 directory makes the checkout
# undeletable long after this run.
restore_all() {
  [ -d "$WORK" ] || return 0
  chmod -R u+rwX "$WORK" 2>/dev/null || true
  find "$WORK" -type d -exec chmod u+rwx {} + 2>/dev/null || true
}
trap 'restore_all' EXIT
trap 'restore_all; exit 130' INT TERM

restore_all
rm -rf "$OUT"; mkdir -p "$PB" "$FIX" "$WORK" "$OUT/logs"

# --- fixtures: each variant in its own tree, because they share one FQCN ---
for variant in v1 v2 v2b ra rb other locked; do
  mkdir -p "$FIX/$variant"
  "${JBR}/bin/javac" -proc:none -nowarn -d "$FIX/$variant" -cp "$JAR:$FIX/v1" \
    src/fixtures/"$variant"/r42real/*.java 2>"$OUT/logs/javac-$variant.log" \
    || { echo "INCONCLUSIVE: fixtures ($variant) do not compile" >&2; exit 3; }
done
# Readers and Other need the baseline Victim on the compile classpath, so compile them a second time against v1.
for variant in ra rb other locked; do
  "${JBR}/bin/javac" -proc:none -nowarn -d "$FIX/$variant" -cp "$JAR:$FIX/v1" \
    src/fixtures/"$variant"/r42real/*.java 2>>"$OUT/logs/javac-$variant.log" \
    || { echo "INCONCLUSIVE: fixtures ($variant) do not compile against the baseline" >&2; exit 3; }
done

# --- the probe itself ---
"${JBR}/bin/javac" -proc:none -nowarn -d "$PB" -cp "$JAR" \
  src/remold/RealJbrProbe.java 2>"$OUT/logs/javac-probe.log" \
  || { echo "INCONCLUSIVE: probe does not compile" >&2; exit 3; }

head_sha="$(git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo unknown)"
stamp_git="$(unzip -p "$JAR" META-INF/remold-build-stamp 2>/dev/null | sed -n 's/^stamp\.git\.sha=//p')"
stamp_fp="$(unzip -p "$JAR" META-INF/remold-build-stamp 2>/dev/null | sed -n 's/^stamp\.sources\.fingerprint=//p')"
java_version="$("${JBR}/bin/java" -version 2>&1 | tr '\n' ' ')"
echo "jbr.version: $java_version"
echo "artefacts: checkout.head=$head_sha jar.sha256=$(sha256sum "$JAR" | cut -c1-16) stamp.git.sha=${stamp_git:-unknown} stamp.sources.fingerprint=${stamp_fp:-unknown} via=javaagent"

# prepare <mode>: assemble the scenario's root and work tree
prepare() {
  local mode="$1" w="$WORK/$1"
  rm -rf "$w"; mkdir -p "$w/root/r42real" "$w/fixtures"
  cp -r "$FIX/v1" "$FIX/v2" "$FIX/v2b" "$FIX/ra" "$FIX/rb" "$FIX/other" "$FIX/locked" "$w/fixtures/" 2>/dev/null
  cp "$FIX/v1/r42real/Victim.class" "$w/root/r42real/"
  case "$mode" in
    scanned-with-readers)  cp "$FIX/ra/r42real/ReaderA.class" "$w/root/r42real/";;
    scanned-no-readers)    cp "$FIX/rb/r42real/ReaderB.class" "$w/root/r42real/";;
    no-removal)            cp "$FIX/rb/r42real/ReaderB.class" "$w/root/r42real/";;
    not-scanned-unmapped)  cp "$FIX/rb/r42real/ReaderB.class" "$w/root/r42real/"
                           cp "$FIX/other/r42real/Other.class" "$w/root/r42real/";;
    unreadable-subtree)
                           cp "$FIX/ra/r42real/ReaderA.class" "$w/root/r42real/"
                           # A root the scan cannot enumerate. ReaderA sits in the readable part and Locked in the
                           # locked one, so a scan that reported "no readers" would be claiming to have looked
                           # everywhere: the verdict has to be a refusal with the walk's own failure in the log.
                           mkdir -p "$w/root/locked/r42real"
                           cp "$FIX/locked/r42real/Locked.class" "$w/root/locked/r42real/"
                           chmod 000 "$w/root/locked";;
    *) : ;;
  esac
}

MODES="scanned-with-readers scanned-no-readers not-scanned-empty-roots not-scanned-unmapped unreadable-subtree decision-unscanned no-removal"
fail=0
inconclusive=0
printf '%-26s %-6s %-18s %-11s %-9s %s\n' scenario instr verdict scanned readers coverage
for mode in $MODES; do
  prepare "$mode"
  w="$WORK/$mode"
  log="$OUT/logs/$mode.log"
  "${JBR}/bin/java" -javaagent:"$JAR" -Xbootclasspath/a:"$PB" -cp "$PB" \
    remold.RealJbrProbe "$mode" "$w" > "$log" 2>&1
  rc=$?
  restore_all
  pick() { sed -n "s/^OBS $1 = //p" "$log" | tail -1; }
  instr="$(pick instrumentation.kind)"
  verdict="$(pick verdict)"
  scanned="$(pick scan.scanned)"
  readers="$(pick scan.readers)"
  reason="$(pick reason)"
  source="$(pick reasonSource)"
  # Two product lines carry the coverage: the stage line (what was looked at) and the provable line (whether the set
  # difference could be completed, with its reason). Read both; a stage line alone cannot answer the question.
  stage_line="$(grep -o 'coverage stage=[a-z-]* roots=[0-9]* post=[0-9]* mapped=[0-9]* unmapped=[0-9]* scanned=[0-9]*' "$log" | tail -1)"
  # Take the rest of the line: the coverage line now carries the walk's failure kinds, and a bracket expression
  # like [^\n] stops at an 'n' (it excludes the two characters, not the newline) - that would truncate the reading.
  provable_line="$(sed -n 's/^.*\[LAYOUT-READERS\] coverage provable=/coverage provable=/p' "$log" | tail -1)"
  coverage="${stage_line:-stage=absent} | ${provable_line:-provable=absent}"

  case "$rc" in
    0) ;;
    2) inconclusive=1;;   # the probe refuses to judge without a real Instrumentation
    *) echo "INCONCLUSIVE: $mode probe exited $rc" >&2; inconclusive=1;;
  esac
  printf '%-26s %-6s %-18s %-11s %-9s %s\n' "$mode" "${instr:-?}" "${verdict:-?}" "${scanned:-?}" \
    "$(echo "${readers:-?}" | cut -c1-22)" "$coverage"

  # What each scenario must show. The declarations are the batch's, not the code's: a green row that disagrees with
  # them is a finding, not a pass.
  case "$mode" in
    scanned-with-readers)
      { [ "$verdict" = REJECT ] && [ "$scanned" = true ] && echo "$readers" | grep -q ReaderA; } \
        || { echo "  MISMATCH: expected REJECT naming ReaderA with scanned=true" >&2; fail=1; };;
    scanned-no-readers)
      { [ "$verdict" = WAIVE_NO_READERS ] && [ "$scanned" = true ] && echo "$coverage" | grep -q 'provable=true'; } \
        || { echo "  MISMATCH: expected WAIVE_NO_READERS with scanned=true and coverage provable=true" >&2; fail=1; };;
    not-scanned-empty-roots|not-scanned-unmapped|decision-unscanned)
      { case "$verdict" in REJECT*) true;; *) false;; esac; } && [ "$scanned" != true ] \
        || { echo "  MISMATCH: expected REJECT on an unprovable scan (scanned=$scanned, verdict=$verdict)" >&2; fail=1; }
      case "$mode" in
        not-scanned-empty-roots|not-scanned-unmapped)
          echo "$reason" | grep -q 'could not complete' \
            || { echo "  MISMATCH: the refusal must come from the incomplete-scan branch (reason=$reason)" >&2; fail=1; };;
      esac;;
    unreadable-subtree)
      # Declaration: a subtree the process cannot enumerate means the reader universe is incomplete, so the
      # removal must be refused and the reading must name which failure kept it from being provable.
      { case "$verdict" in REJECT*) true;; *) false;; esac; } && [ "$scanned" != true ] \
        || { echo "  MISMATCH: expected REJECT on an unfinished walk (scanned=$scanned, verdict=$verdict)" >&2; fail=1; }
      echo "$coverage" | grep -q 'provable=false' \
        || { echo "  MISMATCH: coverage must be unprovable (coverage=$coverage)" >&2; fail=1; }
      echo "$coverage" | grep -q 'walkComplete=false' \
        || { echo "  MISMATCH: the coverage line must report walkComplete=false (coverage=$coverage)" >&2; fail=1; }
      echo "$coverage" | grep -q 'kind=subtree-unreadable' \
        || { echo "  MISMATCH: the coverage line must name the walk failure kind (coverage=$coverage)" >&2; fail=1; }
      echo "$reason" | grep -q 'could not complete' \
        || { echo "  MISMATCH: the refusal must come from the incomplete-scan branch (reason=$reason)" >&2; fail=1; };;
    no-removal)
      case "$verdict" in
        PASS|WAIVE|WAIVE_REINIT) ;;
        *) echo "  MISMATCH: an update with no removed members must be accepted (got $verdict)" >&2; fail=1;;
      esac;;
  esac
  echo "  reason: ${reason:-none}"
  echo "  reasonSource: ${source:-none}"
  [ -n "$(pick loaded.victim.codeSource)" ] && echo "  victim.codeSource: $(pick loaded.victim.codeSource)"
done

echo
echo "== discriminating pair: the same path accepts the harmless update and refuses the removal =="
pair_ok=0
accept="$(sed -n 's/^OBS verdict = //p' "$OUT/logs/no-removal.log" | tail -1)"
reject="$(sed -n 's/^OBS verdict = //p' "$OUT/logs/scanned-with-readers.log" | tail -1)"
accept_src="$(sed -n 's/^OBS reasonSource = //p' "$OUT/logs/no-removal.log" | tail -1)"
reject_src="$(sed -n 's/^OBS reasonSource = //p' "$OUT/logs/scanned-with-readers.log" | tail -1)"
echo "  harmless update (no member removed): $accept  <- $accept_src"
echo "  member removal with a reader:        $reject  <- $reject_src"
case "$accept" in PASS|WAIVE|WAIVE_REINIT) pair_ok=1;; esac
[ "$reject" = REJECT ] || pair_ok=0
[ "$pair_ok" -eq 1 ] || { echo "  PAIR MISMATCH: only a paired accept/reject attributes the refusal to the scan" >&2; fail=1; }

echo
echo "== the waive row must be a completed scan with no readers, not a scan that never ran =="
waive_scanned="$(sed -n 's/^OBS scan.scanned = //p' "$OUT/logs/scanned-no-readers.log" | tail -1)"
waive_readers="$(sed -n 's/^OBS scan.readers = //p' "$OUT/logs/scanned-no-readers.log" | tail -1)"
waive_provable="$(grep -o 'coverage provable=[a-z]*' "$OUT/logs/scanned-no-readers.log" | head -1)"
echo "  scanned=$waive_scanned readers=$waive_readers $waive_provable verdict=$(sed -n 's/^OBS verdict = //p' "$OUT/logs/scanned-no-readers.log" | tail -1)"
[ "$waive_scanned" = true ] && [ -n "$waive_provable" ] && echo "$waive_provable" | grep -q 'provable=true' \
  || { echo "  WAIVE-ATTRIBUTION FAILED: the waiver is not backed by a completed, provable scan" >&2; fail=1; }

echo
if [ "$inconclusive" -ne 0 ]; then echo "R42-REAL-JBR INCONCLUSIVE"; exit 3; fi
if [ "$fail" -ne 0 ]; then echo "R42-REAL-JBR FAILED"; exit 1; fi
echo "R42-REAL-JBR OK (seven states + the paired control, under a real agent and a real Instrumentation;"
echo "  the unreadable-subtree row is a declaration: an unfinished walk refuses, and the reading names the failure)"
