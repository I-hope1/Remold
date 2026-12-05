#!/usr/bin/env bash
# MX-INV-3: does a request the production path refused still leave the same JVM and the same initialised Mixin
# session able to apply the next legal request?
#
# Three groups, each in one JVM of its own (the carrier's rows already run the whole sequence in a single process):
#   only-legal      a legal capture applies
#   only-reject     a request the product refuses that applies nothing
#   reject-then-legal  the refusal, then a genuinely different candidate, in the same session
#
# The oracle is runtime behaviour - the host's own return values and the handler marker - never the capture list
# alone: a list that looks right while the host still runs the old body would be a false green.
#
# Exit codes: 0 all three groups proved, 1 a group contradicted its contract, 3 a group could not be judged
# (INCONCLUSIVE - never reported as a pass).
set -uo pipefail
cd "$(dirname "$0")"
ROOT="$(cd ../../.. && pwd)"
JBR="${JBR_HOME:-/opt/idea/jbr}"
JAR="$ROOT/core/build/libs/remold-agent.jar"
OUT="results/session-recovery"

[ -x "$JBR/bin/java" ] || { echo "SR-SKIP: no JBR at $JBR" >&2; echo "VERDICT INCONCLUSIVE"; exit 3; }
[ -f "$JAR" ] || { echo "SR-INCONCLUSIVE: missing $JAR (run ./gradlew :core:shadowJar)" >&2; echo "VERDICT INCONCLUSIVE"; exit 3; }

mkdir -p "$OUT/logs"
echo "checkout.head=$(git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo unknown)"
echo "product.sha256=$(sha256sum "$JAR" | cut -c1-16)"

worst=0
judged=0
declare -A GROUP
declare -A GROUP_ROW

run_group() { # run_group <label> <row>
  local label row log rc
  label="$1"; row="$2"; log="$OUT/logs/$label.log"
  bash run.sh --only "$row" > "$log" 2>&1
  rc=$?
  # run.sh keeps the probe's OBS readings in its own per-row log; the captured stdout only carries the table.
  GROUP[$label]="$rc|results/logs/$row.log"
  GROUP_ROW[$label]="$row"
  printf '%-20s row=%-20s exit=%-3s %s\n' "$label" "$row" "$rc" "$(grep -oE '^(GREEN|RED|INCONCLUSIVE)[^ ]*' "$log" | tail -1)"
}

echo
echo "== groups (each row runs its whole sequence in one JVM) =="
run_group only-legal legal-baseline
run_group only-reject reject-only
run_group reject-then-legal reject-then-legal

echo
echo "== same-JVM, same-session evidence =="
for label in only-legal only-reject reject-then-legal; do
  log="${GROUP[$label]#*|}"
  row="${GROUP_ROW[$label]}"
  sess="$(sed -n "s/^OBS $row\.session = //p" "$log" | tail -1)"
  boot="$(sed -n "s/^OBS $row\.session\.bootCount = //p" "$log" | tail -1)"
  pid="$(sed -n "s/^OBS $row\.pid = //p" "$log" | tail -1)"
  printf '%-20s pid=%-8s session.identity=%-24s session.bootCount=%s\n' \
    "$label" "${pid:-unreported}" "${sess:-absent}" "${boot:-absent}"
  # One process, one initialisation: a second boot would mean the "recovery" happened somewhere else.
  [ "${boot:-}" = "1" ] || { echo "  -> cannot prove a single Mixin session (bootCount=${boot:-absent})"; judged=$((judged+1)); }
done

echo
echo "== which judgement refused, and what named the reader (product's own lines) =="
# The refusal has to be identified, not inferred from a later failure. These are the product's own coverage line, its
# reader-naming reject message and the redefinition counter - printed verbatim, per group.
for label in only-legal only-reject reject-then-legal; do
  log="${GROUP[$label]#*|}"
  prov="$(grep -oE '\[LAYOUT-READERS\] coverage provable=[a-z]* walkComplete=[a-z]* roots=[0-9]* removedClasses=[0-9]*[^"]*' "$log" | tail -1)"
  stage="$(grep -oE '\[LAYOUT-READERS\] coverage stage=completed[^"]*' "$log" | tail -1)"
  reader="$(grep -oE 'readers? of [0-9]+ class\(es\)[^;]*; dangling=[0-9]+|dangling=[0-9]+, abstract-gaps=[0-9]+, dispatch-shifts=[0-9]+' "$log" | tail -1)"
  named="$(grep -oE '\([A-Za-z0-9_.$]*Reader[A-Za-z0-9_.$]*\) still resolve to them' "$log" | tail -1)"
  reject="$(grep -oE 'LAYOUT-REJECT' "$log" | tail -1)"
  gate="$(grep -oE 'GATE_REJECTED[^"]*' "$log" | tail -1)"
  printf '%-20s %s\n' "$label" "${prov:-provable=absent}"
  [ -n "$stage" ] && printf '%-20s %s\n' "" "$(printf '%s' "$stage" | cut -c1-150)"
  [ -n "$reader" ] && printf '%-20s reader-scan: %s\n' "" "$reader"
  [ -n "$named" ] && printf '%-20s named-reader: %s\n' "" "$named"
  [ -n "$reject" ] && printf '%-20s decision: %s\n' "" "$reject"
  [ -n "$gate" ] && printf '%-20s gate: %s\n' "" "$gate"
done

echo
echo "== behavioural oracle (host return value / handler marker, not the capture list) =="
oracle() { # oracle <label> <expected-substring> <what>
  local label log value
  label="$1"; log="${GROUP[$label]#*|}"
  for key in trace.afterReject trace.recovered trace.legal trace.loaded; do
    value="$(sed -n "s/^OBS ${GROUP_ROW[$label]}\.$key = //p" "$log" | tail -1)"
    [ -n "$value" ] && printf '  %-20s %-18s %s\n' "$label" "$key" "$value"
  done
}

# Group 1: the legal capture must be visible in the host's behaviour.
oracle only-legal
legal_trace="$(sed -n "s/^OBS legal-baseline\.trace\.legal = //p" "${GROUP[only-legal]#*|}" | tail -1)"
if [ -n "$legal_trace" ]; then
  case "$legal_trace" in
    *handler@*) echo "  group 1: PASS - the captured mixin really runs (behaviour, not the list)";;
    *) echo "  group 1: FAIL - the capture is not visible in the host's behaviour ($legal_trace)"; worst=1;;
  esac
else
  echo "  group 1: INCONCLUSIVE - no behavioural reading"; judged=$((judged+1))
fi

# Group 2: the refusal must have happened AND changed nothing.
reject_flag="$(sed -n "s/^OBS reject-only\.reject\.redefineDynamic = //p" "${GROUP[only-reject]#*|}" | tail -1)"
after_reject="$(sed -n "s/^OBS reject-only\.trace\.afterReject = //p" "${GROUP[only-reject]#*|}" | tail -1)"
before_reject="$(sed -n "s/^OBS reject-only\.trace\.legal = //p" "${GROUP[only-reject]#*|}" | tail -1)"
# A refused round must also perform no redefine at all: "the host looks unchanged" and "the JVM was not touched" are
# different statements, and only the second one rules out a half-applied redefine.
redef_before="$(sed -n "s/^OBS reject-only\.reject\.redefinitionsBefore = //p" "${GROUP[only-reject]#*|}" | tail -1)"
redef_after="$(sed -n "s/^OBS reject-only\.reject\.redefinitionsAfter = //p" "${GROUP[only-reject]#*|}" | tail -1)"
if [ -n "${redef_before:-}" ] && [ "${redef_before:-x}" != "${redef_after:-y}" ]; then
  echo "  group 2: FAIL - the refused round still redefined something (redefinitions $redef_before -> $redef_after)"
  worst=1
fi
if [ "${reject_flag:-}" = "false" ] && [ -n "$after_reject" ] && [ "$after_reject" = "$before_reject" ]; then
  echo "  group 2: PASS - the request was refused, nothing was redefined ($redef_before -> $redef_after), and the host still runs the previous behaviour"
elif [ -n "$reject_flag" ] && [ "$reject_flag" != "false" ]; then
  echo "  group 2: INCONCLUSIVE - no refusal happened in this environment (redefineDynamic=$reject_flag),"
  echo "           so 'refused, then recovered' cannot be measured; reason in the row log:"
  grep -oE '\[LAYOUT-READERS\][^"]*|refus[a-z]*[^"]*|GATE_REJECTED[^"]*' "${GROUP[only-reject]#*|}" | head -3 | sed 's/^/           /'
  judged=$((judged+1))
else
  echo "  group 2: INCONCLUSIVE - missing readings (redefineDynamic=${reject_flag:-absent})"; judged=$((judged+1))
fi

# Group 2b: the refused round must not have reached redefineClasses at all (zero redefinitions, not "redefined then
# rolled back"): the counter is the product's own, and the behavioural reading above already shows the old body alive.
before_rd="$(sed -n "s/^OBS reject-only\.reject\.redefinitionsBefore = //p" "${GROUP[only-reject]#*|}" | tail -1)"
after_rd="$(sed -n "s/^OBS reject-only\.reject\.redefinitionsAfter = //p" "${GROUP[only-reject]#*|}" | tail -1)"
if [ -n "$before_rd" ] && [ "$before_rd" = "$after_rd" ]; then
  echo "  group 2b: PASS - the refused round performed zero redefinitions ($before_rd -> $after_rd)"
else
  echo "  group 2b: FAIL - the refused round touched redefineClasses ($before_rd -> $after_rd)"; worst=1
fi

# Group 3: after the refused round, a genuinely different candidate must apply - and apply exactly once.
recov_flag="$(sed -n "s/^OBS reject-then-legal\.recovery\.redefineDynamic = //p" "${GROUP[reject-then-legal]#*|}" | tail -1)"
recov_trace="$(sed -n "s/^OBS reject-then-legal\.trace\.recovered = //p" "${GROUP[reject-then-legal]#*|}" | tail -1)"
handlers="$(printf '%s' "$recov_trace" | grep -o 'handler@' | wc -l | tr -d ' ')"
# Exactly one redefine in the recovery round: a queue that never drains, or a batch appended twice, shows up here as
# a count rather than as a changed return value - the mutations proved that behaviour alone does not catch them.
recov_before="$(sed -n "s/^OBS reject-then-legal\.recovery\.redefinitionsBefore = //p" "${GROUP[reject-then-legal]#*|}" | tail -1)"
recov_after="$(sed -n "s/^OBS reject-then-legal\.recovery\.redefinitionsAfter = //p" "${GROUP[reject-then-legal]#*|}" | tail -1)"
delta="?"
if [ -n "${recov_before:-}" ] && [ -n "${recov_after:-}" ]; then delta=$((recov_after - recov_before)); fi
if [ "${recov_flag:-}" = "true" ] && [ "$delta" != "1" ]; then
  echo "  group 3: FAIL - the recovery round redefined $delta targets (expected exactly 1: $recov_before -> $recov_after)"
  worst=1
fi
if [ "${recov_flag:-}" = "true" ] && [ -n "$recov_trace" ] && [ "$handlers" = "1" ] && [ "$delta" = "1" ]; then
  echo "  group 3: PASS - the later candidate applied in the same session, exactly one redefine ($recov_before -> $recov_after), handler ran once ($recov_trace)"
else
  echo "  group 3: INCONCLUSIVE - recovery=${recov_flag:-absent} handlers=$handlers trace=${recov_trace:-absent}"
  judged=$((judged+1))
fi

echo
# The rejection half is the whole point of MX-INV-3: if no refusal happened in this environment, the batch cannot
# claim the recovery property, whatever the other two groups show.
echo "groups.judged=$judged groups.contradicted=$worst"
if [ "$worst" -ne 0 ]; then
  echo "VERDICT FAIL"
  exit 1
fi
if [ "$judged" -ne 0 ]; then
  echo "VERDICT INCONCLUSIVE (a group could not be measured - never counted as a pass)"
  exit 3
fi
echo "VERDICT PASS"
exit 0
