#!/usr/bin/env bash
# T12 runtime matrix runner (campaign batch O).
#
#   JBR_HOME=/opt/idea/jbr bash tests/adversarial/runtime-matrix/run.sh
#   JBR25_HOME=/home/ubuntu/deopt-study/jbr/ext25 bash tests/adversarial/runtime-matrix/run.sh
#   JBR17_HOME=... JDK17_HOME=... JDK11_HOME=... bash tests/adversarial/runtime-matrix/run.sh
#
# Every runtime runs the *same* scenario sequence through raw Instrumentation.redefineClasses, one JVM
# per scenario, with the *same* business end-state assertions. A runtime difference is recorded as a
# reading (verdict column); it never changes the assertion. Crashes and VM-level rejections are their own
# columns and are never folded into PASS counts.
#
# Columns: RUNTIME (id/home/version), FEATURE (enhanced redefinition supported?), one row per scenario,
# DIVERGENCE rows where the runtimes disagree, and the product artifact target read from the build file.
set -uo pipefail
cd "$(dirname "$0")"

ROOT="$(cd ../../.. && pwd)"
B=build
# Build JDK resolution (portable): MATRIX_JDK, then the setup-java convention (JAVA_HOME_17_X64 /
# JAVA_HOME_11_X64), then JDK17_HOME / JDK11_HOME, then JAVA_HOME, then javac on PATH. The probe bytecode is
# compiled once for a >= 11 target, so the first candidate with a javac wins; nothing is hardcoded to this host.
resolve_build_jdk() {
  local candidate
  for candidate in "${MATRIX_JDK:-}" "${JAVA_HOME_17_X64:-}" "${JAVA_HOME_11_X64:-}" \
                   "${JDK17_HOME:-}" "${JDK11_HOME:-}" "${JAVA_HOME:-}"; do
    [ -n "$candidate" ] || continue
    [ -x "$candidate/bin/javac" ] && { echo "$candidate"; return 0; }
    [ -x "$candidate/bin/javac.exe" ] && { echo "$candidate"; return 0; }
  done
  candidate=$(command -v javac 2>/dev/null || true)
  [ -n "$candidate" ] && { dirname "$(dirname "$candidate")"; return 0; }
  return 1
}

BUILD_JDK="$(resolve_build_jdk || echo "${MATRIX_JDK:-}")"
WATCHDOG="${WATCHDOG:-120}"
ONLY=""
JIT_MODE="${JIT_MODE:-1}"

while [ $# -gt 0 ]; do
  case "$1" in
    --only) ONLY="${2:?--only needs a scenario name}"; shift 2;;
    --no-jit) JIT_MODE=0; shift;;
    *) echo "unknown argument: $1" >&2; exit 2;;
  esac
done
SCENARIOS=(body add-field field-type del-method del-field static-field static-final enum-const
           superclass iface-method signature lambda noop major-old major-future)
# T12 gap #12: interpretation-only (-Xint) and compile-only (-Xcomp) must not change the judgements.
JIT_SCENARIOS=(body add-field static-final lambda)
# Deliberately malformed class-file input (declared major inconsistent with the content). These rows ask
# "what does this runtime do with bytes it must refuse" - a VM-level refusal OR a VM crash is the reading,
# never a business-terminus claim. They are reported as FINDING rows and kept out of the failure counters;
# crashes in every other scenario stay failures.
MALFORMED_SCENARIOS=" major-old major-future "

case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) EXE=".exe"; SEP=";";;
  *)                    EXE="";    SEP=":";;
esac

bash build.sh || exit 1

mkdir -p "$B/logs"
LOG="$B/logs/matrix.log"
TSV="$B/logs/matrix.tsv"
: > "$LOG"
: > "$TSV"

# ---- collect runtimes: <id> <home>. Missing ones are recorded as ABSENT, never silently skipped.
RUNTIMES=()
add_runtime() { # add_runtime <id> <home>
  local id="$1" home="$2"
  [ -n "$home" ] || return 0
  RUNTIMES+=("$id|$home")
}

add_runtime "JBR_HOME" "${JBR_HOME:-}"
add_runtime "JBR25_HOME" "${JBR25_HOME:-}"
add_runtime "JBR17_HOME" "${JBR17_HOME:-}"
add_runtime "JDK17_HOME" "${JDK17_HOME:-}"
add_runtime "JDK11_HOME" "${JDK11_HOME:-}"
add_runtime "JDK25_HOME" "${JDK25_HOME:-}"

if [ "${#RUNTIMES[@]}" -eq 0 ]; then
  echo "no runtime given: set JBR_HOME (and optionally JBR25_HOME / JBR17_HOME / JDK17_HOME / JDK11_HOME)" >&2
  exit 2
fi

runtime_version() { # runtime_version <home>
  "$1/bin/java$EXE" -version 2>&1 | head -3 | tr '\n' ' ' | sed 's/  */ /g'
}

supports_enhanced() { # supports_enhanced <home> — must NOT use IgnoreUnrecognizedVMOptions, otherwise
  # a plain JDK "accepts" the flag and the column would silently claim enhanced support it does not have.
  "$1/bin/java$EXE" -XX:+AllowEnhancedClassRedefinition -version >/dev/null 2>&1
}

runtime_id() { # runtime_id <home> -> jbr-21.0.8 / temurin-17.0.21.1 ...
  local version vendor
  version="$("$1/bin/java$EXE" -version 2>&1 | tr '\n' ' ')"
  vendor="$(echo "$version" | sed -n 's/.*version "\([^"]*\)".*/\1/p')"
  case "$version" in
    *JBR*) echo "jbr-$vendor" ;;
    *Temurin*) echo "temurin-$vendor" ;;
    *) echo "jdk-$vendor" ;;
  esac
}

declare -a IDS=()
declare -a VERDICTS=()   # "id|scenario|verdict|error|facts"
CRASHES=0
CORRUPT=0
MISSING=0
FINDINGS=0

echo "########## T12 runtime matrix ##########" | tee -a "$LOG"
echo "SEED = none (fixed fixture sequence; no randomness)" | tee -a "$LOG"
# Product artifact reading: measure the shipped agent JAR, never infer it from build files. The root
# build.gradle sets the compile toolchain to 21 but also runs an annotation processor with
# -AtargetVersion=11, so the build file alone says nothing about the emitted class-file version.
agent_jar="$ROOT/core/build/libs/remold-agent.jar"
if [ -f "$agent_jar" ] && command -v python3 >/dev/null 2>&1; then
  python3 - "$agent_jar" <<'PYEOF' | tee -a "$LOG"
import sys, zipfile, collections
z = zipfile.ZipFile(sys.argv[1])
majors = collections.Counter()
spot = {}
for name in z.namelist():
    if not name.endswith('.class'):
        continue
    head = z.read(name)[:8]
    major = head[6] << 8 | head[7]
    majors[major] += 1
    if name in ('remold/RemoldAgent.class', 'remold/RedefineEntryGate.class'):
        spot[name] = major
print("PRODUCT agent-jar=%s classEntries=%d majors=%s spot=%s" %
      (sys.argv[1], sum(majors.values()), dict(sorted(majors.items())), spot))
PYEOF
else
  echo "PRODUCT agent-jar=ABSENT ($agent_jar not built; this carrier measures the JVM layer only)" | tee -a "$LOG"
fi
echo "PROBE artifacts: probe=$(od -An -tu1 -j6 -N2 "$B/probe/matrix/RawProbe.class" | awk '{print $1*256+$2}') fixture=$(od -An -tu1 -j6 -N2 "$B/fixtures/v1/probe/matrix/Host.class" | awk '{print $1*256+$2}') (compiled --release 11 with "$BUILD_JDK")" | tee -a "$LOG"

for entry in "${RUNTIMES[@]}"; do
  env_name="${entry%%|*}"
  home="${entry#*|}"
  if [ ! -x "$home/bin/java$EXE" ]; then
    echo "RUNTIME $env_name ABSENT home=$home (no bin/java$EXE)" | tee -a "$LOG"
    echo -e "RUNTIME\t$env_name\tABSENT\t-\t-" >> "$TSV"
    MISSING=$((MISSING + 1))
    continue
  fi
  id="$(runtime_id "$home")"
  IDS+=("$id")
  version="$(runtime_version "$home")"
  if supports_enhanced "$home"; then enhanced="yes"; else enhanced="no"; fi
  echo "RUNTIME $env_name id=$id home=$home enhanced=$enhanced version=$version" | tee -a "$LOG"
  echo -e "RUNTIME\t$id\t$enhanced\t$home\t$version" >> "$TSV"

  FLAGS=()
  if [ "$enhanced" = "yes" ]; then FLAGS+=(-XX:+AllowEnhancedClassRedefinition); fi

  for scenario in "${SCENARIOS[@]}"; do
    if [ -n "$ONLY" ] && [ "$scenario" != "$ONLY" ]; then continue; fi
    case "$scenario" in
      enum-const)     extra_cp="$SEP$B/fixtures/enumv1" ;;
      iface-method)   extra_cp="$SEP$B/fixtures/apiv1" ;;
      *)              extra_cp="" ;;
    esac
    runlog="$B/logs/$id-$scenario.log"
    errfile="$B/logs/hs_$id-$scenario.log"
    rm -f "$errfile"
    timeout --signal=KILL "$WATCHDOG" "$home/bin/java$EXE" "${FLAGS[@]}" -XX:ErrorFile="$errfile" \
      -javaagent:"$B/raw-agent.jar" -Dfile.encoding=UTF-8 \
      -cp "$B/probe$SEP$B/fixtures/v1$extra_cp" matrix.RawProbe \
      --runtime "$id" --scenario "$scenario" --fixtures "$B/fixtures" > "$runlog" 2>&1
    rc=$?
    row="$(grep -E '^ROW ' "$runlog" | tail -1)"
    if [ -f "$errfile" ] || [ -z "$row" ]; then
      if [ -f "$errfile" ]; then
        verdict="crash"
        note="hs_err=$errfile exit=$rc"
      else
        verdict="no-verdict"
        note="exit=$rc"
      fi
      case "$MALFORMED_SCENARIOS" in
        *" $scenario "*)
          echo "FINDING crash-on-malformed-input $id $scenario ($note) — VM-level refusal/abort is the reading for deliberately malformed bytes" | tee -a "$LOG"
          echo -e "SCENARIO\t$id\t$scenario\tcrash\t-\t$note" >> "$TSV"
          VERDICTS+=("$id|$scenario|crash|$note|-")
          FINDINGS=$((FINDINGS + 1))
          continue;;
        *)
          echo "RESULT $id $scenario = CRASH ($note)" | tee -a "$LOG"
          echo -e "SCENARIO\t$id\t$scenario\t$verdict\t-\t$note" >> "$TSV"
          VERDICTS+=("$id|$scenario|$verdict|$note|-")
          CRASHES=$((CRASHES + 1))
          continue;;
      esac
    fi
    verdict="$(echo "$row" | sed -n 's/.* verdict=\([^ ]*\).*/\1/p')"
    error_type="$(echo "$row" | sed -n 's/.* error=\([^ ]*\).*/\1/p')"
    facts="$(echo "$row" | sed -n 's/.* facts=\([^ ]*\) .*/\1/p')"
    if [ "$verdict" = "corrupt" ]; then
      CORRUPT=$((CORRUPT + 1))
      echo "RESULT $id $scenario = CORRUPT ($(echo "$row" | sed -n 's/.* note=//p'))" | tee -a "$LOG"
    fi
    echo -e "SCENARIO\t$id\t$scenario\t$verdict\t$error_type\t$facts" >> "$TSV"
    VERDICTS+=("$id|$scenario|$verdict|$error_type|$facts")
    echo "ROW $id $scenario $verdict $error_type $facts" >> "$LOG"
  done

  # ---- -Xint / -Xcomp dimension: same assertions, different execution mode (gap #12)
  [ "$JIT_MODE" = "1" ] || continue
  for mode in -Xint -Xcomp; do
    for scenario in "${JIT_SCENARIOS[@]}"; do
      if [ -n "$ONLY" ] && [ "$scenario" != "$ONLY" ]; then continue; fi
      runlog="$B/logs/$id-$scenario$mode.log"
      errfile="$B/logs/hs_$id-$scenario$mode.log"
      rm -f "$errfile"
      timeout --signal=KILL "$WATCHDOG" "$home/bin/java$EXE" "${FLAGS[@]}" "$mode" -XX:ErrorFile="$errfile" \
        -javaagent:"$B/raw-agent.jar" -Dfile.encoding=UTF-8 \
        -cp "$B/probe$SEP$B/fixtures/v1" matrix.RawProbe \
        --runtime "$id" --scenario "$scenario" --suffix "$mode" --fixtures "$B/fixtures" > "$runlog" 2>&1
      rc=$?
      row="$(grep -E '^ROW ' "$runlog" | tail -1)"
      if [ -z "$row" ]; then
        echo -e "SCENARIO\t$id\t$scenario$mode\tno-verdict\t-\texit=$rc" >> "$TSV"
        echo "RESULT $id $scenario$mode = CRASH (exit=$rc)" | tee -a "$LOG"
        VERDICTS+=("$id|$scenario$mode|no-verdict|exit=$rc|-")
        CRASHES=$((CRASHES + 1))
        continue
      fi
      verdict="$(echo "$row" | sed -n 's/.* verdict=\([^ ]*\).*/\1/p')"
      error_type="$(echo "$row" | sed -n 's/.* error=\([^ ]*\).*/\1/p')"
      facts="$(echo "$row" | sed -n 's/.* facts=\([^ ]*\) .*/\1/p')"
      [ "$verdict" = "corrupt" ] && CORRUPT=$((CORRUPT + 1))
      echo -e "SCENARIO\t$id\t$scenario$mode\t$verdict\t$error_type\t$facts" >> "$TSV"
      VERDICTS+=("$id|$scenario$mode|$verdict|$error_type|$facts")
      echo "ROW $id $scenario$mode $verdict $error_type $facts" >> "$LOG"
    done
  done
done

# ---- matrix table: one row per scenario, one column per runtime
echo "" | tee -a "$LOG"
echo "########## matrix (verdict per runtime) ##########" | tee -a "$LOG"
printf '%-14s' "scenario" | tee -a "$LOG"
for id in "${IDS[@]}"; do printf '%-26s' "$id" | tee -a "$LOG"; done
echo "" | tee -a "$LOG"
for scenario in "${SCENARIOS[@]}"; do
  printf '%-14s' "$scenario" | tee -a "$LOG"
  for id in "${IDS[@]}"; do
    cell="ABSENT"
    for entry in "${VERDICTS[@]}"; do
      IFS='|' read -r rid rscenario rverdict rerror rfacts <<< "$entry"
      if [ "$rid" = "$id" ] && [ "$rscenario" = "$scenario" ]; then
        case "$rverdict" in
          applied)  cell="applied" ;;
          rejected) cell="rejected:$rerror" ;;
          *)        cell="$rverdict" ;;
        esac
      fi
    done
    printf '%-26s' "$cell" | tee -a "$LOG"
  done
  echo "" | tee -a "$LOG"
done

# ---- divergence rows: same scenario, different verdict across runtimes (reading only)
echo "" | tee -a "$LOG"
echo "########## divergences (verdict differs across runtimes; readings, not failures) ##########" | tee -a "$LOG"
if [ "${#IDS[@]}" -lt 2 ]; then
  echo "n/a (a single runtime in this invocation)" | tee -a "$LOG"
else
  for scenario in "${SCENARIOS[@]}"; do
    first_verdict=""
    first_id=""
    diverged=""
    for id in "${IDS[@]}"; do
      for entry in "${VERDICTS[@]}"; do
        IFS='|' read -r rid rscenario rverdict rerror rfacts <<< "$entry"
        if [ "$rid" = "$id" ] && [ "$rscenario" = "$scenario" ]; then
          if [ -z "$first_verdict" ]; then
            first_verdict="$rverdict"
            first_id="$id"
          elif [ "$rverdict" != "$first_verdict" ]; then
            diverged="$diverged $id=$rverdict"
          fi
        fi
      done
    done
    if [ -n "$diverged" ]; then
      echo "DIVERGENCE $scenario $first_id=$first_verdict$diverged" | tee -a "$LOG"
    fi
  done
fi

# ---- coverage of the declared runtime set
echo "" | tee -a "$LOG"
echo "########## coverage ##########" | tee -a "$LOG"
echo "runtimes measured: ${IDS[*]:-none}" | tee -a "$LOG"
echo "absent (declared but not supplied): $MISSING (see RUNTIME ABSENT rows; this is reported, not hidden)" | tee -a "$LOG"
echo "crash rows (unexpected): $CRASHES · corrupt rows: $CORRUPT · finding rows (malformed input, crash expected/allowed): $FINDINGS · scenarios/runtime: ${#SCENARIOS[@]}" | tee -a "$LOG"

if [ "$FINDINGS" -ne 0 ]; then
  echo "FINDING-SUMMARY $FINDINGS malformed-input row(s) ended in a VM abort instead of a reported refusal (see FINDING lines and hs_err files)" | tee -a "$LOG"
fi
if [ "$CORRUPT" -ne 0 ] || [ "$CRASHES" -ne 0 ]; then
  echo "MATRIX FAILED: corrupt=$CORRUPT crash=$CRASHES (see $LOG)" | tee -a "$LOG"
  exit 2
fi
echo "MATRIX OK (${#IDS[@]} runtime(s) × ${#SCENARIOS[@]} scenarios, $LOG)" | tee -a "$LOG"
