#!/usr/bin/env bash
# T10 malformed class/package input runner (campaign battle-20261129133653-1ed8, batch B).
#
# Feeds the committed corpus (categories A/B/C/D/E/F + CTRL controls) to the *real* Remold redefine
# path — one JVM per entry — and then runs the JBR crash-regression group G on two enhanced runtimes.
#
#   bash tests/adversarial/reject/run.sh               # default: 2 repeats (determinism check)
#   bash tests/adversarial/reject/run.sh --repeat 1    # faster iteration
#   bash tests/adversarial/reject/run.sh --strict      # a known defect counts as FAIL (use after a fix)
#   bash tests/adversarial/reject/run.sh --skip-jbr    # corpus only (no JBR runtime present)
#   bash tests/adversarial/reject/run.sh --skip-jbr --once --entries B01-illegal-opcode,B03-stackmap-inconsistent
#                                                      # exact id list, used by the :tests:check gate
#   bash tests/adversarial/reject/run.sh --update-corpus  # accept fixture drift (review the diff!)
#
# Termination: 0 when every entry reached its declared verdict (PASS/REJECT), non-zero on any
# FAIL/CRASH. Known product defects (see README §5) are reported loudly as KNOWN-DEFECT instead of
# being folded into FAIL; `--strict` promotes them back to failures.
set -uo pipefail
cd "$(dirname "$0")"

ROOT="$(cd ../../.. && pwd)"
# JDK resolution (portable): REJECT_JDK, then JDK21_HOME / JAVA_HOME_21_X64 (setup-java convention),
# then JDK25_HOME / JAVA_HOME, then javac on PATH. The committed corpus is a byte-for-byte function of the
# fixture .class files, so the check gate must use a JDK 21+ javac; when none is available the caller
# (Gradle task rejectCorpusJvm) skips with a reason.
#
# The same JDK also runs the corpus children. Pinning matters: three entries (B04 max_stack, C04 bad bootstrap
# index, E01 wrong return type) behave differently on a JDK 25 child (measured on a GitHub runner), so the corpus
# is calibrated and must be judged on JDK 21; other runtimes are recorded as findings, never as verdicts.
resolve_jdk21() {
  local candidate version
  for candidate in "${REJECT_JDK:-}" "${JDK21_HOME:-}" "${JAVA_HOME_21_X64:-}" "${JDK25_HOME:-}" "${JAVA_HOME:-}"; do
    [ -n "$candidate" ] || continue
    [ -x "$candidate/bin/javac" ] || continue
    version=$("$candidate/bin/javac" -version 2>&1 | sed -n 's/^javac \([0-9][0-9]*\).*/\1/p')
    [ -n "$version" ] && [ "$version" -ge 21 ] && { echo "$candidate"; return 0; }
  done
  candidate=$(command -v javac 2>/dev/null || true)
  if [ -n "$candidate" ]; then
    version=$("$candidate" -version 2>&1 | sed -n 's/^javac \([0-9][0-9]*\).*/\1/p')
    if [ -n "$version" ] && [ "$version" -ge 21 ]; then dirname "$(dirname "$candidate")"; return 0; fi
  fi
  return 1
}

JDK="$(resolve_jdk21)" || {
  echo "no JDK 21+ javac found (set REJECT_JDK; the corpus bytes are tied to the javac version)" >&2
  exit 1
}
# Name the runtime the corpus will be judged on: "judged on JDK 25" and "judged on JDK 21" are not the same
# claim, and a silent upgrade changes three entries (see the header note).
JDK_VERSION="$("$JDK/bin/java" -version 2>&1 | sed -n 's/^.*version "\([^"]*\)".*/\1/p')"
echo "corpus runtime JDK=$JDK ($JDK_VERSION)"
JBR21="${JBR_HOME:-/opt/idea/jbr}"
JBR25="${JBR25_HOME:-/home/ubuntu/deopt-study/jbr/ext25}"
AGENT="${REJECT_AGENT_JAR:-$ROOT/core/build/libs/remold-agent.jar}"
B=build
CORPUS=corpus

REPEAT=2
STRICT=0
SKIP_JBR=0
UPDATE_CORPUS=0
ONLY=""
ENTRIES=""
while [ $# -gt 0 ]; do
  case "$1" in
    --repeat) REPEAT="${2:?--repeat needs a number}"; shift 2;;
    --once) REPEAT=1; shift;;
    --strict) STRICT=1; shift;;
    --skip-jbr) SKIP_JBR=1; shift;;
    --update-corpus) UPDATE_CORPUS=1; shift;;
    --only) ONLY="${2:?--only needs a pattern}"; shift 2;;
    --entries) ENTRIES="${2:?--entries needs a comma separated id list}"; shift 2;;
    *) echo "unknown argument: $1" >&2; exit 2;;
  esac
done

case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) EXE=".exe"; SEP=";";;
  *)                    EXE="";    SEP=":";;
esac

# The agent JAR is a real build artifact; build it on demand with the repo-local Gradle home (the
# worktree has no gradle.properties of its own and the sandbox HOME is not the one Gradle expects).
if [ ! -f "$AGENT" ]; then
  echo "== agent JAR missing, building :core:shadowJar =="
  ( cd "$ROOT" && GRADLE_USER_HOME="${GRADLE_USER_HOME:-$ROOT/.gradle-user}" \
      ./gradlew :core:shadowJar --console=plain -q ) || {
    echo "cannot build $AGENT (run: GRADLE_USER_HOME=$ROOT/.gradle-user ./gradlew :core:shadowJar)" >&2
    exit 1
  }
fi

bash build.sh || exit 1

GEN_CLASSPATH="$B/classes"
CORPUS_CHECK=0
if [ "$UPDATE_CORPUS" -eq 1 ]; then
  "$JDK/bin/java$EXE" -cp "$GEN_CLASSPATH" remold.adversarial.reject.CorpusGenerator \
    --fixtures "$B/fixtures" --out "$CORPUS" || exit 1
fi
"$JDK/bin/java$EXE" -cp "$GEN_CLASSPATH" remold.adversarial.reject.CorpusGenerator \
  --fixtures "$B/fixtures" --out "$CORPUS" --verify > "$B/logs/corpus-verify.log" 2>&1 || {
  cat "$B/logs/corpus-verify.log" >&2
  echo "corpus digest check FAILED: rerun with --update-corpus and review the diff" >&2
  CORPUS_CHECK=1
}
[ "$CORPUS_CHECK" -eq 0 ] || exit 1

mkdir -p "$B/logs" "$B/tmp"
rm -rf "$B/runs"; mkdir -p "$B/runs"
: > "$B/logs/all.log"

# ---------------------------------------------------------------- one entry, one JVM
# run_entry <jdk> <runtime-tag> <mode> <entry-id> [extra probe args...]
# echoes "rc=<rc> verdict=<V> final=<v> hs=<yes|no> path"
run_entry() {
  local jdk="$1" tag="$2" mode="$3" id="$4"; shift 4
  local work="$B/tmp/$tag.$id.$mode"
  local log="$B/runs/$tag.$id.$mode.log"
  local hsflag=""
  local errfile="$B/logs/hs_${tag}_${id}_${mode}.log"
  rm -rf "$work"; mkdir -p "$work"
  rm -f "$errfile"
  "$jdk/bin/java$EXE" \
    -XX:+IgnoreUnrecognizedVMOptions -XX:+AllowEnhancedClassRedefinition \
    -Xbootclasspath/a:"$B/classes" -javaagent:"$AGENT" \
    -XX:ErrorFile="$errfile" \
    -Djava.io.tmpdir="$work" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
    -cp "$B/fixtures/v1" remold.RejectProbe --corpus "$CORPUS" --entry "$id" --mode "$mode" "$@" \
    > "$log" 2>&1
  local rc=$?
  if [ -f "$errfile" ]; then hsflag="yes"; else hsflag="no"; fi
  local verdict final
  verdict=$(grep -m1 '^RESULT ' "$log" | sed -n 's/.*verdict=\([A-Z]*\).*/\1/p')
  final=$(grep -m1 '^RESULT ' "$log" | sed -n 's/.*final=\([^ ]*\).*/\1/p')
  [ -n "$verdict" ] || verdict="NO-RESULT"
  [ -n "$final" ] || final="-"
  # Any unexpected exit code (other than the probe's own 0=ok / 3=FAIL) or an hs_err file means the
  # JVM died: the verdict is CRASH regardless of what the last stdout line says.
  if [ "$hsflag" = "yes" ] || { [ "$rc" -ne 0 ] && [ "$rc" -ne 3 ]; }; then verdict="CRASH"; fi
  # A refused entry must never claim a successful hotswap. Only the lines the probe printed for the
  # refused round count: the probe reports `hotsuccess=1` when that round itself logged the line (the
  # follow-up retry applies a valid payload and logs it legitimately).
  if [ "$mode" = "prod" ] && [ "$verdict" = "REJECT" ] \
     && grep -m1 '^RESULT ' "$log" | grep -q 'hotsuccess=1'; then
    verdict="FAIL"
  fi
  echo "rc=$rc verdict=$verdict final=$final hs=$hsflag errfile=$errfile"
}

# ---------------------------------------------------------------- corpus (A-F, CTRL)
declare -A CAT_TOTAL CAT_PASS CAT_REJECT CAT_FAIL CAT_CRASH CAT_KNOWN
declare -A ENTRY_VERDICT ENTRY_FINAL
GAPS=()
FAILED=0
KNOWN_DEFECTS=()
CRASHES=()

run_corpus() {
  local jdk="$1" jdk_tag="$2"
  local ids
  ids=$(cut -f1 "$CORPUS/manifest.tsv" | tail -n +2)
  for id in $ids; do
    local category expect
    category=$(awk -F'\t' -v id="$id" '$1==id {print $2}' "$CORPUS/manifest.tsv")
    expect=$(awk -F'\t' -v id="$id" '$1==id {print $3}' "$CORPUS/manifest.tsv")
    [ "$category" = "G-jbr-crash" ] && continue
    if [ -n "$ONLY" ] && [[ "$id" != *"$ONLY"* ]]; then continue; fi
    if [ -n "$ENTRIES" ] && [[ ",$ENTRIES," != *",$id,"* ]]; then continue; fi
    local first=""
    local repeat_ok=1
    for r in $(seq 1 "$REPEAT"); do
      local line
      line=$(run_entry "$jdk" "$jdk_tag" prod "$id")
      local verdict final
      verdict=$(echo "$line" | sed -n 's/.*verdict=\([^ ]*\).*/\1/p')
      final=$(echo "$line" | sed -n 's/.*final=\([^ ]*\).*/\1/p')
      if [ "$r" = "1" ]; then
        first="$verdict/$final"
        ENTRY_VERDICT[$id]="$verdict"
        ENTRY_FINAL[$id]="$final"
      else
        if [ "$verdict/$final" != "$first" ]; then
          repeat_ok=0
        fi
      fi
    done
    local verdict="${ENTRY_VERDICT[$id]}" final="${ENTRY_FINAL[$id]}"
    if [ "$repeat_ok" -eq 0 ]; then
      verdict="FAIL"
      echo "  NON-DETERMINISTIC: $id (repeat verdict/final differ: $first vs $verdict/$final)" | tee -a "$B/logs/all.log"
    fi
    ENTRY_VERDICT[$id]="$verdict"
    CAT_TOTAL[$category]=$(( ${CAT_TOTAL[$category]:-0} + 1 ))
    case "$verdict" in
      PASS)    CAT_PASS[$category]=$(( ${CAT_PASS[$category]:-0} + 1 ));;
      REJECT)  CAT_REJECT[$category]=$(( ${CAT_REJECT[$category]:-0} + 1 ));;
      CRASH)   CAT_CRASH[$category]=$(( ${CAT_CRASH[$category]:-0} + 1 )); CRASHES+=("$id");;
      FAIL)    CAT_FAIL[$category]=$(( ${CAT_FAIL[$category]:-0} + 1 ));;
      *)       CAT_FAIL[$category]=$(( ${CAT_FAIL[$category]:-0} + 1 ));;
    esac
    if [ "$verdict" = "FAIL" ] || [ "$verdict" = "CRASH" ] || [ "$verdict" = "NO-RESULT" ]; then
      echo "  BAD $id: $verdict (log: $B/runs/$jdk_tag.$id.prod.log)" | tee -a "$B/logs/all.log"
      FAILED=1
    fi
    if grep -q 'REPORT-GAP' "$CORPUS/manifest.tsv" && grep -q "REPORT-GAP" <(awk -F'\t' -v id="$id" '$1==id {print $11}' "$CORPUS/manifest.tsv"); then
      GAPS+=("$id")
    fi
  done
}

echo "== corpus: $(($(wc -l < "$CORPUS/manifest.tsv") - 1)) entries, repeat=$REPEAT, strict=$STRICT =="
run_corpus "$JDK" "jdk21"

# ---------------------------------------------------------------- group G: enhanced-JBR crash regression
# Expectation matrix (documented in README §4):
#   payload                         runtime  prod              bypass control
#   G01-truncated-one-byte          jbr21    REJECT            NO-CRASH-WARN
#   G01-truncated-one-byte          jbr25    REJECT            EXPECTED-CRASH
#   CTRL-name-mismatch              jbr21    REJECT            NO-CRASH-WARN
#   CTRL-name-mismatch              jbr25    REJECT            EXPECTED-CRASH
#   B01-illegal-opcode              jbr21    REJECT            EXPECTED-CRASH
#   B01-illegal-opcode              jbr25    REJECT            EXPECTED-CRASH
declare -A G_TOTAL=() G_PASS=() G_REJECT=() G_FAIL=() G_CRASH=() G_CONTROL=()
G_LINES=()
REPORT_LINES=()

g_matrix() { # g_matrix <runtime> <payload> <mode> -> expectation
  local runtime="$1" payload="$2" mode="$3"
  case "$payload" in
    B01-illegal-opcode)
      # Fixed by BytecodeCodeCheck (instruction-stream gate): the production path now refuses the class before
      # redefineClasses, so only the deliberate gate-bypass control is still expected to kill the VM.
      if [ "$mode" = "bypass" ]; then echo "EXPECTED-CRASH"; else echo "REJECT"; fi;;
    *)
      if [ "$mode" = "bypass" ]; then
        if [ "$runtime" = "jbr25" ]; then echo "EXPECTED-CRASH"; else echo "NO-CRASH-WARN"; fi
      else
        echo "REJECT"
      fi;;
  esac
}

run_group_g() {
  local runtime="$1" jdk="$2"
  [ -x "$jdk/bin/java$EXE" ] || { echo "  SKIP $runtime: missing $jdk/bin/java$EXE" | tee -a "$B/logs/all.log"; return; }
  "$jdk/bin/java$EXE" -version > "$B/logs/$runtime.version" 2>&1
  local payloads=(G01-truncated-one-byte CTRL-name-mismatch B01-illegal-opcode)
  local payload
  for payload in "${payloads[@]}"; do
    local sha
    sha=$(sha256sum "$CORPUS/payloads/$payload.class" 2>/dev/null | cut -d' ' -f1)
    local mode
    for mode in prod bypass; do
      local expect line verdict hs errfile rc
      expect=$(g_matrix "$runtime" "$payload" "$mode")
      line=$(run_entry "$jdk" "$runtime" "$mode" "$payload")
      verdict=$(echo "$line" | sed -n 's/.*verdict=\([^ ]*\).*/\1/p')
      hs=$(echo "$line" | sed -n 's/.*hs=\([^ ]*\).*/\1/p')
      errfile=$(echo "$line" | sed -n 's/.*errfile=\([^ ]*\).*/\1/p')
      rc=$(echo "$line" | sed -n 's/.*rc=\([0-9]*\).*/\1/p')
      local outcome
      if [ "$mode" = "bypass" ]; then
        if [ "$verdict" = "CRASH" ]; then outcome="CRASH(control)"; else outcome="SURVIVED(control)"; fi
      else
        outcome="$verdict"
      fi
      G_LINES+=("$runtime|$payload|$mode|$expect|$outcome|sha256=$sha|hs_err=${errfile:-none}")
      case "$expect|$outcome" in
        "REJECT|REJECT")
          G_REJECT+=("$runtime/$payload/prod");;
        "EXPECTED-CRASH|CRASH(control)")
          G_CONTROL+=("$runtime/$payload/bypass");;
        "NO-CRASH-WARN|SURVIVED(control)")
          echo "  WARN: $runtime $payload bypass control did NOT crash — the entry gate's protection for this"
          echo "        payload cannot be attributed to the gate on this runtime (it is harmless there)."
          G_CONTROL+=("$runtime/$payload/bypass-no-crash");;
        "KNOWN-DEFECT|CRASH"|"KNOWN-DEFECT|CRASH(control)")
          G_CRASH+=("$runtime/$payload/prod")
          KNOWN_DEFECTS+=("$runtime/$payload/prod")
          REPORT_LINES+=("KNOWN-DEFECT $runtime/$payload/prod crashed the VM (rc=$rc, hs_err=$errfile, sha256=$sha)")
          ;;
        "KNOWN-DEFECT|REJECT")
          # The product got fixed (gate now refuses this payload): count as pass, keep the note.
          G_REJECT+=("$runtime/$payload/prod")
          REPORT_LINES+=("FIXED $runtime/$payload/prod is now refused by the product (was a known defect)")
          ;;
        *)
          G_FAIL+=("$runtime/$payload/$mode")
          FAILED=1
          echo "  BAD G row: runtime=$runtime payload=$payload mode=$mode expect=$expect outcome=$outcome" \
               "(log: $B/runs/$runtime.$payload.$mode.log)" | tee -a "$B/logs/all.log"
          ;;
      esac
    done
  done
}

if [ "$SKIP_JBR" -eq 0 ]; then
  echo "== group G: malformed input must not kill an enhanced JBR (prod path vs gate-bypassing control) =="
  run_group_g jbr21 "$JBR21"
  run_group_g jbr25 "$JBR25"
else
  echo "== group G skipped: needs an enhanced JBR runtime (--skip-jbr); A-F + CTRL decide the exit code =="
fi

# ---------------------------------------------------------------- summary
echo
echo "############ T10 REJECT CORPUS SUMMARY (runtime: $("$JDK/bin/java$EXE" -version 2>&1 | head -1)) ############"
printf '%-12s %6s %6s %6s %6s %6s\n' "category" "total" "PASS" "REJECT" "FAIL" "CRASH"
TOTAL=0; TPASS=0; TREJECT=0; TFAIL=0; TCRASH=0
for cat in A-structure B-bytecode C-metadata D-resource E-semantic F-package CTRL-control G-jbr-crash; do
  t=${CAT_TOTAL[$cat]:-0}; p=${CAT_PASS[$cat]:-0}; r=${CAT_REJECT[$cat]:-0}
  f=${CAT_FAIL[$cat]:-0}; c=${CAT_CRASH[$cat]:-0}
  [ "$t" -eq 0 ] && continue
  printf '%-12s %6s %6s %6s %6s %6s\n' "$cat" "$t" "$p" "$r" "$f" "$c"
  TOTAL=$((TOTAL+t)); TPASS=$((TPASS+p)); TREJECT=$((TREJECT+r)); TFAIL=$((TFAIL+f)); TCRASH=$((TCRASH+c))
done
printf '%-12s %6s %6s %6s %6s %6s\n' "TOTAL" "$TOTAL" "$TPASS" "$TREJECT" "$TFAIL" "$TCRASH"

if [ "${#G_LINES[@]}" -gt 0 ]; then
  echo
  echo "---- group G: enhanced-JBR crash regression ----"
  printf '%-6s %-26s %-7s %-14s %-16s %s\n' "rt" "payload" "mode" "expect" "outcome" "sha256"
  for row in "${G_LINES[@]}"; do
    IFS='|' read -r rt payload mode expect outcome sha info <<< "$row"
    printf '%-6s %-26s %-7s %-14s %-16s %s\n' "$rt" "$payload" "$mode" "$expect" "$outcome" "${sha#sha256=}"
  done
  echo "G counts: REJECT=${#G_REJECT[@]} EXPECTED-CRASH-CONTROL=${#G_CONTROL[@]}" \
       "KNOWN-DEFECT=${#G_CRASH[@]} FAIL=${#G_FAIL[@]}"
fi

if [ "${#GAPS[@]}" -gt 0 ]; then
  echo
  echo "---- documented gaps (accepted, see README §5) ----"
  for id in "${GAPS[@]}"; do
    echo "  GAP $id: $(awk -F'\t' -v id="$id" '$1==id {print $11}' "$CORPUS/manifest.tsv")"
  done
fi

if [ "${#REPORT_LINES[@]}" -gt 0 ]; then
  echo
  echo "---- REPORT: product findings observed by this run (no product code changed by batch B) ----"
  for line in "${REPORT_LINES[@]}"; do echo "  $line"; done
fi

echo
if [ "$STRICT" -eq 1 ]; then
  for defect in "${KNOWN_DEFECTS[@]:-}"; do
    [ -z "$defect" ] && continue
    echo "STRICT: known defect counted as FAIL: $defect"
    FAILED=1
  done
fi

if [ "$FAILED" -ne 0 ]; then
  echo "T10 REJECT PROBE FAILED (see $B/logs/all.log and $B/runs/)"
  exit 1
fi
if [ "${#KNOWN_DEFECTS[@]}" -gt 0 ]; then
  echo "T10 REJECT PROBE OK with ${#KNOWN_DEFECTS[@]} known product defect(s) — reported above, not hidden;"
  echo "re-run with --strict once the defect is fixed (that mode turns them into failures)."
  exit 0
fi
echo "T10 REJECT PROBE OK"
exit 0
