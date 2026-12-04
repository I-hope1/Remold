#!/usr/bin/env bash
# Reverse controls for the stamp gate itself. Each control answers a different question, and running only the first
# one would prove only "a broken jar is refused" - not "the gate can name the product the JVM really loaded".
#
#   bash tests/adversarial/mixin-capture/gate-control.sh
#
#   fresh                    positive control: the real jar, loaded the way the carrier loads it      -> FRESH / rc 0
#   stale-fingerprint    (1) the stamp claims a different source tree than the workspace             -> STALE / rc 2
#   missing-stamp        (2) the stamp entry is gone entirely                                        -> INCONCLUSIVE / rc 2
#   different-product    (3) the loaded jar is not the jar at the expected build path; the stamp's
#                            own class hashes do not describe the loaded bytes                       -> STALE / rc 2
#
# Control (3) is the one that separates "reads the loaded product" from "reads the expected path": the GOOD jar stays
# at core/build/libs/remold-agent.jar the whole time, so a gate that trusted that path would report FRESH.
#
# Nothing here touches the repository's jar or sources: every doctored jar is a copy under results/gate-control/.
set -uo pipefail
cd "$(dirname "$0")"
HERE="$PWD"; ROOT="$(cd ../../.. && pwd)"
OUT="$HERE/results/gate-control"; B="$HERE/b"
JBR="${JBR_HOME:-/opt/idea/jbr}"
JAR="$ROOT/core/build/libs/remold-agent.jar"
PROBE="$B/probe"

[ -x "$JBR/bin/java" ] || { echo "GATE-SKIP: no JBR at $JBR" >&2; exit 3; }
[ -f "$JAR" ] || { echo "GATE-INCONCLUSIVE: missing $JAR (run run.sh once to build it)" >&2; exit 3; }
[ -f "$PROBE/MixinCaptureProbe.class" ] || {
  echo "GATE-INCONCLUSIVE: the probe is not compiled ($PROBE); run run.sh --strict once first" >&2; exit 3; }
CP="$ROOT/tests/build/classes/java/main:$ROOT/plugin-mixin/build/classes/java/main:$ROOT/core/build/classes/java/main:$ROOT/api/build/classes/java/main"
C="${GRADLE_USER_HOME:-$HOME/.gradle}/caches"
for pat in mixin-0.8.5.jar asm-9*.jar gson-*.jar log4j-api-*.jar guava-*.jar; do
  j="$(find "$C" -name "$pat" 2>/dev/null | grep -v sources | head -1)"
  [ -n "$j" ] && CP="$CP:$j"
done

mkdir -p "$OUT"

# doctor <source jar> <target jar> <mode>
#   mode = drop-stamp   : remove the stamp entry (control 2)
#          stale-source : the stamp claims a different source fingerprint (control 1)
#          wrong-product: the stamp's class hashes do not describe this jar's classes (control 3)
doctor() {
  python3 - "$1" "$2" "$3" <<'PY'
import io, sys, zipfile
src, dst, mode = sys.argv[1], sys.argv[2], sys.argv[3]
STAMP = "META-INF/remold-build-stamp"
with zipfile.ZipFile(src) as zin, zipfile.ZipFile(dst, "w", zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        data = zin.read(item.filename)
        if item.filename == STAMP:
            if mode == "drop-stamp":
                continue
            text = data.decode("utf-8")
            lines = text.split("\n")
            out = []
            for line in lines:
                if mode == "stale-source" and line.startswith("stamp.sources.fingerprint="):
                    # A fingerprint this workspace cannot have: the jar claims another tree.
                    out.append("stamp.sources.fingerprint=" + "0" * 64)
                    continue
                if mode == "wrong-product" and line.startswith("stamp.class.remold/RemoldAgent.class.post="):
                    # The stamp describes bytes that are not in this jar; the classes themselves stay loadable.
                    out.append("stamp.class.remold/RemoldAgent.class.post=" + "0" * 64)
                    continue
                out.append(line)
            data = "\n".join(out).encode("utf-8")
        zout.writestr(item, data)
PY
}

# judge <label> <jar-to-load>  -> prints "verdict reason via rc"
judge() {
  local label agent log rc
  label="$1"; agent="$2"; log="$OUT/$label.log"
  timeout 120 "$JBR/bin/java" -javaagent:"$agent" -cp "$PROBE:$CP" \
    MixinCaptureProbe --gate-only "$label" > "$log" 2>&1
  rc=$?
  local verdict reason via
  verdict="$(sed -n "s/^OBS $label\.gate\.verdict = //p" "$log" | tail -1)"
  reason="$(sed -n "s/^OBS $label\.gate\.reason = //p" "$log" | tail -1)"
  via="$(sed -n "s/^OBS $label\.gate\.via = //p" "$log" | tail -1)"
  printf '%s\t%s\t%s\t%s\n' "${verdict:-unknown}" "${reason:-none}" "${via:-none}" "$rc"
}

printf '%-20s %-14s %-9s %-4s %s\n' control observed expected rc reason
worst=0
row() { # row <control> <expected-verdict> <expected-rc> <verdict> <reason> <via> <rc>
  local control="$1" expect_verdict="$2" expect_rc="$3" verdict="$4" reason="$5" via="$6" rc="$7"
  local state=OK
  [ "$verdict" = "$expect_verdict" ] || state=MISMATCH
  [ "$rc" = "$expect_rc" ] || state=MISMATCH
  printf '%-20s %-14s %-9s %-4s %s%s\n' "$control" "$verdict" "$expect_verdict" "$rc" \
    "$(echo "$reason" | cut -c1-70)" "$([ "$state" = OK ] && echo "" || echo "  <-- MISMATCH")"
  [ "$state" = OK ] || worst=1
}

IFS=$'\t' read -r v r via rc <<< "$(judge fresh "$JAR")"
row fresh FRESH 0 "$v" "$r" "$via" "$rc"

cp "$JAR" "$OUT/stale-fingerprint.jar"
doctor "$JAR" "$OUT/stale-fingerprint.jar" stale-source
IFS=$'\t' read -r v r via rc <<< "$(judge stale-fingerprint "$OUT/stale-fingerprint.jar")"
row stale-fingerprint STALE 2 "$v" "$r" "$via" "$rc"

cp "$JAR" "$OUT/missing-stamp.jar"
doctor "$JAR" "$OUT/missing-stamp.jar" drop-stamp
IFS=$'\t' read -r v r via rc <<< "$(judge missing-stamp "$OUT/missing-stamp.jar")"
row missing-stamp INCONCLUSIVE 2 "$v" "$r" "$via" "$rc"

# Control 3 loads a doctored jar while the good one stays at the expected build path.
cp "$JAR" "$OUT/different-product.jar"
doctor "$JAR" "$OUT/different-product.jar" wrong-product
IFS=$'\t' read -r v r via rc <<< "$(judge different-product "$OUT/different-product.jar")"
row different-product STALE 2 "$v" "$r" "$via" "$rc"

echo
if [ "$worst" -eq 0 ]; then
  echo "GATE-CONTROL OK (fresh accepted; stale / missing stamp / wrong loaded product all refused)"
else
  echo "GATE-CONTROL MISMATCH (the gate disagreed with its declared readings)"
fi
exit "$worst"
