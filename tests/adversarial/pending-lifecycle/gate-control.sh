#!/usr/bin/env bash
# Controls for the pending-lifecycle carrier's freshness gate. Two questions, kept apart on purpose:
#
#   A. Is the stamp the ONLY thing that decides?  A product whose stamp matches but whose mtime is ancient must get
#      the SAME verdict as a fresh-mtime product. If mtime still participated, that pair would differ - and a
#      "stamp_ok && mtime_ok" variant would fail this row while passing every other one.
#
#   B. Do the two dimensions cross, or is the gate only reading what it expects to find?
#        stamp correct?   loaded product is the one on disk?   expected
#        ① yes            yes                                    FRESH      (both fine)
#        ② no             yes                                    STALE(sources|build-output)
#        ③ yes            NO                                     STALE(product)
#        ④ no             NO                                     STALE
#      Cell ③ is the one that matters: the stamp is truthful about the sources, but the JVM loaded a different jar
#      than the one at the expected build path. A gate that trusts the expected path reports FRESH there, so this
#      cell separates "judged the loaded product" from "judged the path we assume".
#
#   bash tests/adversarial/pending-lifecycle/gate-control.sh
set -uo pipefail
cd "$(dirname "$0")"
ROOT="$(cd ../../.. && pwd)"
JBR="${JBR_HOME:-/opt/idea/jbr}"
JAR="$ROOT/core/build/libs/remold-agent.jar"
OUT="results/gate-control"
B="b"
TESTS_CLASSES="$ROOT/tests/build/classes/java/main"

[ -x "$JBR/bin/java" ] || { echo "GATE-SKIP: no JBR at $JBR" >&2; exit 3; }
[ -f "$JAR" ] || { echo "GATE-INCONCLUSIVE: missing $JAR (run run.sh once)" >&2; exit 3; }
[ -d "$B/probe" ] && [ -f "$B/probe/CarrierStampGate.class" ] || {
  echo "GATE-INCONCLUSIVE: the carrier is not compiled ($B/probe); run run.sh --strict once first" >&2; exit 3; }
ASM="$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches" -name 'asm-9*.jar' 2>/dev/null | grep -v sources | head -1)"
[ -n "$ASM" ] || { echo "GATE-INCONCLUSIVE: no asm-9*.jar in the Gradle cache" >&2; exit 3; }

mkdir -p "$OUT"
head_sha="$(git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo unknown)"
real_sha="$(sha256sum "$JAR" | cut -d' ' -f1)"
echo "context: checkout.head=$head_sha jar.sha256=${real_sha:0:16}"
# This carrier can REBUILD, which is the extra hole the sibling carrier does not have: if mtime still triggers a
# rebuild, a run could "pass" because the product was regenerated rather than because the stamp was judged. The
# reading below is printed by run.sh; 0 here means the judgements on this page were made without rebuilding, so the
# verdict cannot have come from the rebuild path.
rebuilt="$(sed -n 's/^diagnostic: rebuild.triggered=//p' results/logs/last-run.log 2>/dev/null | head -1)"
echo "context: last run rebuild.triggered=${rebuilt:-unknown} (0 = it judged a product it did not build)"

# doctor <src> <dst> <mode>
#   sources-lie : the stamp claims a source tree this workspace is not (sources axis)
#   product-lie : one stamped class' bytes differ from what the stamp says they are (product axis); the stamp itself
#                 stays truthful about the sources, and the JVM can still load the class we touch is not loaded here.
doctor() {
  python3 - "$1" "$2" "$3" <<'PY'
import sys, zipfile
src, dst, mode = sys.argv[1], sys.argv[2], sys.argv[3]
STAMP = "META-INF/remold-build-stamp"
TAMPER = "remold/ref/InitFix.class"
with zipfile.ZipFile(src) as zin, zipfile.ZipFile(dst, "w", zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        data = zin.read(item.filename)
        if item.filename == STAMP and mode in ("sources-lie", "both-lie"):
            text = data.decode("utf-8").replace(
                next(l for l in data.decode("utf-8").split("\n") if l.startswith("stamp.sources.fingerprint=")),
                "stamp.sources.fingerprint=" + "0" * 64)
            data = text.encode("utf-8")
        if item.filename == TAMPER and mode in ("product-lie", "both-lie"):
            raw = bytearray(data)
            raw[len(raw) // 2] ^= 0xFF
            data = bytes(raw)
        zout.writestr(item, data)
PY
}

# judge <label> <jar-to-load>  -> "verdict<TAB>reason<TAB>via<TAB>rc"
judge() {
  local label agent log rc verdict reason via
  label="$1"; agent="$2"; log="$OUT/$label.log"
  # The agent jar goes on the classpath so the gate locates the product through the CodeSource of a class that lives
  # in it - the same path the carrier's own preflight uses when it is started with -javaagent.
  timeout 120 "$JBR/bin/java" -cp "$B/probe:$TESTS_CLASSES:$agent:$ASM" CarrierStampGate "$label" pending-lifecycle > "$log" 2>&1
  rc=$?
  verdict="$(sed -n "s/^OBS $label\.gate\.verdict = //p" "$log" | tail -1)"
  reason="$(sed -n "s/^OBS $label\.gate\.reason = //p" "$log" | tail -1)"
  via="$(sed -n "s/^OBS $label\.gate\.via = //p" "$log" | tail -1)"
  printf '%s\t%s\t%s\t%s\n' "${verdict:-unknown}" "${reason:-none}" "${via:-none}" "$rc"
}

# print_identity <label> <jar>  -> the product identity this control judged, for the record
print_identity() {
  local label log
  label="$1"; log="$OUT/$1.log"
  printf '    identity: product.sha256=%s stamp.git.sha=%s stamp.sources.fingerprint=%s\n' \
    "$(sha256sum "$2" | cut -c1-16)" \
    "$(sed -n "s/^OBS $label\.gate\.reading\.stamp\.git\.sha = //p" "$log" | tail -1)" \
    "$(sed -n "s/^OBS $label\.gate\.reading\.stamp\.sources\.fingerprint = //p" "$log" | tail -1)"
}

worst=0
row() { # row <cell> <expect-verdict> <expect-rc> <verdict> <reason> <via> <rc>
  local cell expect_v expect_rc verdict reason via rc state
  cell="$1"; expect_v="$2"; expect_rc="$3"; verdict="$4"; reason="$5"; via="$6"; rc="$7"
  state=OK
  [ "$verdict" = "$expect_v" ] || state=MISMATCH
  [ "$rc" = "$expect_rc" ] || state=MISMATCH
  printf '%-38s %-13s %-9s rc=%-2s %-8s %s%s\n' "$cell" "${verdict}" "$expect_v" "$rc" "$reason" "$via" \
    "$([ "$state" = OK ] && echo "" || echo "  <-- MISMATCH")"
  [ "$state" = OK ] || worst=1
}

echo
echo "== A. the stamp must be the only thing that decides =="
# A product whose stamp matches but whose mtime is ancient: same verdict as the fresh-mtime product, or mtime is
# still vetoing. The old mtime gate is run alongside to show what it would have said about the same file.
cp "$JAR" "$OUT/old-mtime.jar"
touch -d '2001-02-03 04:05:06' "$OUT/old-mtime.jar"
IFS=$'\t' read -r v r via rc <<< "$(judge fresh-mtime "$JAR")"
row "stamp ok + mtime fresh" FRESH 0 "$v" "$r" "$via" "$rc"
print_identity fresh-mtime "$JAR"
IFS=$'\t' read -r v2 r2 via2 rc2 <<< "$(judge old-mtime "$OUT/old-mtime.jar")"
row "stamp ok + mtime ancient" FRESH 0 "$v2" "$r2" "$via2" "$rc2"
print_identity old-mtime "$OUT/old-mtime.jar"
mtime_old="$(find "$ROOT/core/src" -name '*.java' -newer "$OUT/old-mtime.jar" -print -quit 2>/dev/null)"
echo "    mtime-gate on the same file: $( [ -n "$mtime_old" ] && echo "STALE ($mtime_old)" || echo fresh ) - diagnostic only"
# Same verdict, byte for byte, once the product path (which differs by construction) is dropped.
strip='s/^OBS [a-z-]*\.gate\./OBS gate./; /gate\.product = /d; /gate\.reading\.product = /d; /gate\.via = /d'
a="$(sed -E "$strip" "$OUT/fresh-mtime.log" | sort)"
b="$(sed -E "$strip" "$OUT/old-mtime.log" | sort)"
if [ "$a" = "$b" ]; then
  echo "    verdict lines identical apart from the product path: YES (mtime did not decide anything)"
else
  echo "    verdict lines identical apart from the product path: NO  <-- mtime still participates" >&2
  diff <(printf '%s\n' "$a") <(printf '%s\n' "$b") | head -6 >&2
  worst=1
fi

echo
echo "== B. stamp correctness x is-the-loaded-product-the-expected-one =="
IFS=$'\t' read -r v r via rc <<< "$(judge cell1-fresh "$JAR")"
row "① stamp ok   + loaded = expected" FRESH 0 "$v" "$r" "$via" "$rc"

# Cell ②: the jar at the expected path carries a stamp that lies about the sources. Swapped in temporarily, restored
# byte-for-byte afterwards, and the restore is verified because a silently broken build dir is worse than a red row.
cp "$JAR" "$OUT/expected-backup.jar"
doctor "$JAR" "$OUT/sources-lie.jar" sources-lie
cp "$OUT/sources-lie.jar" "$JAR"
trap 'cp "$OUT/expected-backup.jar" "$JAR" 2>/dev/null' EXIT
IFS=$'\t' read -r v r via rc <<< "$(judge cell2-stamp-wrong "$JAR")"
cp "$OUT/expected-backup.jar" "$JAR"
[ "$(sha256sum "$JAR" | cut -d' ' -f1)" = "$real_sha" ] || {
  echo "GATE-INCONCLUSIVE: could not restore $JAR (sha256 mismatch)" >&2; exit 3; }
row "② stamp wrong + loaded = expected" STALE 2 "$v" "$r" "$via" "$rc"

# Cell ③: stamp truthful about the sources, but the loaded jar is not the expected one and its bytes do not match
# what the stamp says they are. The real jar stays at the expected path the whole time.
doctor "$JAR" "$OUT/loaded-elsewhere.jar" product-lie
IFS=$'\t' read -r v r via rc <<< "$(judge cell3-wrong-product "$OUT/loaded-elsewhere.jar")"
row "③ stamp ok    + loaded != expected" STALE 2 "$v" "$r" "$via" "$rc"
echo "    (the expected path still holds the real jar: $(sha256sum "$JAR" | cut -c1-16))"

# Cell ④: both wrong.
doctor "$JAR" "$OUT/both-wrong.jar" both-lie
IFS=$'\t' read -r v r via rc <<< "$(judge cell4-both-wrong "$OUT/both-wrong.jar")"
row "④ stamp wrong + loaded != expected" STALE 2 "$v" "$r" "$via" "$rc"

echo
echo "context: checkout.head=$head_sha stamp.git.sha=$(sed -n 's/^OBS cell1-fresh\.gate\.reading\.stamp\.git\.sha = //p' "$OUT/cell1-fresh.log" | tail -1)"
if [ "$worst" -eq 0 ]; then
  echo "GATE-CONTROL OK (stamp decides alone; the 2x2 cross matches its declarations; rebuild.triggered=${rebuilt:-unknown})"
else
  echo "GATE-CONTROL MISMATCH"
fi
exit "$worst"
