#!/usr/bin/env bash
# MX-X02: can a real Mixin host judge an @At change here?
#   bash tests/adversarial/mixin-at/run.sh --strict
set -uo pipefail
cd "$(dirname "$0")"
HERE="$PWD"; ROOT="$(cd ../../.. && pwd)"
OUT="$HERE/results"; B="$HERE/b"
JBR="${JBR_HOME:-/opt/idea/jbr}"
STRICT=0; ONLY=""
while [ $# -gt 0 ]; do
  case "$1" in
    --strict) STRICT=1; shift;;
    --only) ONLY="${2:?}"; shift 2;;
    --list-modes) ONLY="__list__"; shift;;
    *) echo "unknown argument: $1" >&2; exit 2;;
  esac
done
[ -x "$JBR/bin/java" ] || { echo "MX2-SKIP: no JBR" >&2; exit 3; }
CPFILE="$OUT/logs/classpath.txt"
mkdir -p "$B/probe" "$OUT/logs"
if [ ! -s "$CPFILE" ]; then
  CP="$ROOT/tests/build/classes/java/main"; C="$HOME/.gradle/caches"
  for pat in mixin-0.8.5.jar asm-9*.jar asm-tree-9*.jar asm-util-9*.jar asm-analysis-9*.jar gson-*.jar log4j-api-*.jar guava-*.jar; do
    j="$(find "$C" -name "$pat" 2>/dev/null | grep -v sources | head -1)"
    [ -n "$j" ] && CP="$CP:$j"
  done
  echo "$CP" > "$CPFILE"
fi
CP="$(cat "$CPFILE")"
"$JBR/bin/javac" -proc:none -nowarn -d "$B/probe" -cp "$CP" src/*.java 2>"$OUT/logs/probe-javac.log" || {
  echo "MX2-FAIL: probe does not compile (see results/logs/probe-javac.log)" >&2; exit 3; }
MODES="host-service at-changed-body-same body-changed-at-same no-hotswap no-mixin-control"
PROBE="$("$JBR/bin/java" -cp "$B/probe:$CP" MixinAtProbe --list-modes | awk '{print $2}' | tr '\n' ' ')"
[ "$(printf '%s\n' $PROBE | tr ' ' '\n' | sort | tr '\n' ' ')" = "$(printf '%s\n' $MODES | tr ' ' '\n' | sort | tr '\n' ' ')" ] || {
  echo "MX2-FAIL: probe rows and script rows disagree: [$PROBE]" >&2; exit 1; }
[ "$ONLY" = "__list__" ] && { printf '%s\n' $MODES; exit 0; }
[ -n "$ONLY" ] && MODES="$ONLY"
printf '%-24s %-13s %-13s %s\n' row declared observed verdict
worst=0
for mode in $MODES; do
  log="$OUT/logs/$mode.log"
  timeout 180 "$JBR/bin/java" -cp "$B/probe:$CP" MixinAtProbe "$mode" > "$log" 2>&1
  rc=$?
  declared=$(sed -n "s/^OBS $mode\.declared = //p" "$log" | tail -1)
  case "$mode" in host-service) declared="green";; *) declared="inconclusive";; esac
  observed=$(sed -n "s/^OBS $mode\.VERDICT = //p" "$log" | tail -1)
  case "$rc" in
    0) verdict="OK";;
    1) verdict="MISMATCH";;
    2) verdict="INCONCLUSIVE";;
    124) verdict="TIMEOUT"; observed="TIMEOUT";;
    126|127) verdict="HARNESS($rc)";;
    *) verdict="CRASH($rc)";;
  esac
  match=$(sed -n "s/^OBS $mode\.verdictMatchesDeclaration = //p" "$log" | tail -1)
  [ "$match" = "true" ] && verdict="$verdict(matched)" || verdict="$verdict(UNMATCHED)"
  printf '%-24s %-13s %-13s %s\n' "$mode" "$declared" "${observed:--}" "$verdict"
  case "$verdict" in
    OK\(matched\)|INCONCLUSIVE\(matched\)) ;;
    INCONCLUSIVE\(UNMATCHED\)|OK\(UNMATCHED\)) [ "$worst" -eq 0 ] && worst=1;;
    *) worst=1;;
  esac
done
echo
case "$worst" in
  0) echo "MIXIN-AT OK (declared outcomes matched; see README for the blocked tier)";;
  *) echo "MIXIN-AT FAILED";;
esac
[ "$STRICT" -eq 1 ] && [ "$worst" -ne 0 ] && exit "$worst"
exit "$worst"
