#!/usr/bin/env bash
# Plugin product identity carrier (battle I4): does the product identity gate judge the plugin product, and does it
# judge it by what the JVM really loaded?
#
# Every row prints the judgement and an INDEPENDENT Oracle side by side. The Oracle never calls the judgement:
# it is the stamp text (grep), a zip entry enumeration, a sha256 of one entry's bytes, or a CodeSource string.
# A row whose judgement agrees with its Oracle is the only kind of row that counts as evidence.
#
# Row 0 is the gate's own control, and it comes first on purpose: a gate that refuses a clean product of this very
# workspace is a defect in the gate, not a finding about an old artefact. Only after the clean product is accepted
# may the rows below say anything about stale/tampered products.
#
#   bash tests/adversarial/plugin-stamp/run.sh            # run every row, report, exit 0 unless a row is red
#   bash tests/adversarial/plugin-stamp/run.sh --strict   # exit non-zero when any row disagrees with its Oracle
#
# Exit codes: 0 all rows agree, 1 at least one row disagrees (or --strict and a row is red), 3 the carrier could not
# run at all (no product, no JBR, probe does not compile) - never "green by absence".
set -uo pipefail

STRICT=0
for arg in "$@"; do
	case "$arg" in
		--strict) STRICT=1;;
		--list) printf 'row0 row1 row2 row3 row4 row5 row6 row7 row8 row9 row10 row11 row12 row13 wiring\n'; exit 0;;
		*) echo "unknown argument: $arg" >&2; exit 64;;
	esac
done

HERE="$(cd "$(dirname "$0")" && pwd)"
cd "$HERE" || exit 3
ROOT="$(cd "$HERE/../../.." && pwd)"
JBR="${JBR:-/opt/idea/jbr}"
AGENT="$ROOT/core/build/libs/remold-agent.jar"
PLUGIN_CLASSES="$ROOT/plugin-mixin/build/classes/java/main"
B="$(mktemp -d "${TMPDIR:-/tmp}/i4-plugin-stamp.XXXXXX")"
OUT="$B/results"
mkdir -p "$OUT/logs"
[ "${I4_KEEP:-0}" = "1" ] || trap 'rm -rf "$B"' EXIT

[ -x "$JBR/bin/java" ] || { echo "INCONCLUSIVE: no JBR at $JBR (set JBR=...)" >&2; exit 3; }
# Prepare: rebuild both products first. The control below must judge a product this run produced, otherwise a leftover
# tampered or stamp-less jar from an earlier control would be blamed on the gate.
echo "== prepare: ./gradlew :core:shadowJar :plugin-mixin:jar"
(cd "$ROOT" && ./gradlew :core:shadowJar :plugin-mixin:jar --console=plain > "$OUT/logs/prepare.log" 2>&1) || {
	echo "INCONCLUSIVE: the products do not build (see results/logs/prepare.log)" >&2; exit 3; }
[ -f "$AGENT" ] || { echo "INCONCLUSIVE: $AGENT is missing; run ./gradlew :core:shadowJar" >&2; exit 3; }
PLUGIN_JAR="$(ls "$ROOT"/plugin-mixin/build/libs/*.jar 2>/dev/null | grep -v -- '-sources.jar' | head -1)"
[ -n "$PLUGIN_JAR" ] && [ -f "$PLUGIN_JAR" ] || {
	echo "INCONCLUSIVE: no plugin jar under plugin-mixin/build/libs; run ./gradlew :plugin-mixin:jar" >&2; exit 3; }
ASM="$(ls "$HOME"/.gradle/caches/modules-2/files-2.1/org.ow2.asm/asm/*/*/asm-*.jar 2>/dev/null | head -1)"
[ -n "$ASM" ] || { echo "INCONCLUSIVE: no asm-9*.jar in the Gradle cache (needed to compile tests/src/AgentFreshness.java)" >&2; exit 3; }

# The judgement library is compiled here, never re-implemented: same file the other carriers consume.
"$JBR/bin/javac" -proc:none -nowarn -d "$B" -cp "$AGENT:$ASM" \
	src/PluginStampProbe.java "$ROOT/tests/src/AgentFreshness.java" "$ROOT/tests/src/CarrierStampGate.java" \
	2> "$OUT/logs/probe-javac.log" || {
	echo "INCONCLUSIVE: the probe does not compile (see results/logs/probe-javac.log)" >&2; exit 3; }

CP="$B:$AGENT:$ASM"
probe() { "$JBR/bin/java" -cp "$CP" PluginStampProbe "$@"; }
gate() { "$JBR/bin/java" -javaagent:"$AGENT" ${PLUGIN_JARS:-} -cp "$CP" CarrierStampGate "$@"; }
obs() { awk -v k="OBS $2 = " 'index($0, k) == 1 { print substr($0, length(k) + 1); last = substr($0, length(k) + 1) } END { if (last != "") print last }' "$1" | tail -1; }
field() { awk -v k="stamp.$2=" 'index($0, k) == 1 { print substr($0, length(k) + 1); exit }' <<< "$1"; }
stamp_of() { unzip -p "$1" META-INF/remold-build-stamp 2>/dev/null; }
# A copy that keeps the jar layout but not the original bytes: every tampering below works on one of these.
copy_jar() { cp "$1" "$2"; }
rewrite_stamp() { # <jar> <new stamp text file>
	python3 - "$1" "$2" <<'PY'
import sys, zipfile, shutil
jar, stamp_path = sys.argv[1], sys.argv[2]
stamp = open(stamp_path, 'rb').read()
src = zipfile.ZipFile(jar)
items = [(i, src.read(i.filename)) for i in src.infolist()]
src.close()
out = zipfile.ZipFile(jar + '.tmp', 'w', zipfile.ZIP_DEFLATED)
for info, data in items:
    out.writestr(info, stamp if info.filename == 'META-INF/remold-build-stamp' else data)
out.close()
shutil.move(jar + '.tmp', jar)
PY
}
rewrite_entry() { # <jar> <entry> <bytes file>
	python3 - "$1" "$2" "$3" <<'PY'
import sys, zipfile, shutil
jar, entry, payload = sys.argv[1], sys.argv[2], sys.argv[3]
data = open(payload, 'rb').read()
src = zipfile.ZipFile(jar)
items = [(i, src.read(i.filename)) for i in src.infolist()]
src.close()
out = zipfile.ZipFile(jar + '.tmp', 'w', zipfile.ZIP_DEFLATED)
for info, payload_bytes in items:
    out.writestr(info, data if info.filename == entry else payload_bytes)
out.close()
shutil.move(jar + '.tmp', jar)
PY
}
drop_entry() { # <jar> <entry>
	python3 - "$1" "$2" <<'PY'
import sys, zipfile, shutil
jar, entry = sys.argv[1], sys.argv[2]
src = zipfile.ZipFile(jar)
items = [(i, src.read(i.filename)) for i in src.infolist()]
src.close()
out = zipfile.ZipFile(jar + '.tmp', 'w', zipfile.ZIP_DEFLATED)
for info, data in items:
    if info.filename == entry: continue
    out.writestr(info, data)
out.close()
shutil.move(jar + '.tmp', jar)
PY
}
add_entry() { # <jar> <entry> <bytes file>
	python3 - "$1" "$2" "$3" <<'PY'
import sys, zipfile
jar, entry, payload = sys.argv[1], sys.argv[2], sys.argv[3]
with zipfile.ZipFile(jar, 'a') as z:
    z.writestr(entry, open(payload, 'rb').read())
PY
}

ANCHOR="remold/mixin/MixinHotSwap.class"
rows=0; red=0; skipped=0
printf '%-6s %-9s %-16s %-16s %s\n' row declared observed oracle result

# ---------------------------------------------------------------- row 0: the gate accepts a clean product
clean_ok=1
probe judge plugin "$PLUGIN_JAR" > "$OUT/logs/r0-jar.log" 2>&1
probe judge plugin "$PLUGIN_CLASSES" > "$OUT/logs/r0-dir.log" 2>&1
probe judge agent "$AGENT" > "$OUT/logs/r0-agent.log" 2>&1
for pair in "r0-jar:jar:$PLUGIN_JAR" "r0-dir:dir:$PLUGIN_CLASSES" "r0-agent:agent:$AGENT"; do
	log="${pair%%:*}"; kind="${pair#*:}"; kind="${kind%%:*}"
	v="$(obs "$OUT/logs/$log.log" judge.verdict)"
	if [ "$v" != "FRESH" ]; then
		clean_ok=0
		printf '%-6s %-9s %-16s %-16s %s\n' "row0" "FRESH" "${v:-no-output}" \
			"$(obs "$OUT/logs/$log.log" judge.reason)" "GATE-DEFECT ($kind)"
	fi
done
if [ "$clean_ok" -ne 1 ]; then
	echo "GATE-DEFECT: this gate refuses a clean product of this very workspace." >&2
	echo "  A red row below would say nothing about stale artefacts until that is fixed." >&2
	exit 3
fi
printf '%-6s %-9s %-16s %-16s %s\n' "row0" "FRESH" "FRESH" "jar+dir+agent accepted" "PASS"

# ---------------------------------------------------------------- row 1: the jar, judged by its own stamp
rows=$((rows+1))
jar_stamp="$(stamp_of "$PLUGIN_JAR")"
stamp_anchor_post="$(field "$jar_stamp" "class.$ANCHOR.post")"
entry_sha="$(probe entrysha "$PLUGIN_JAR" "$ANCHOR" | sed -n 's/^OBS entry.sha256 = //p')"
judged_anchor="$(obs "$OUT/logs/r0-jar.log" "judge.reading.product.$ANCHOR")"
declared="FRESH"; observed="$(obs "$OUT/logs/r0-jar.log" judge.verdict)"
if [ "$observed" = "$declared" ] && [ "$stamp_anchor_post" = "$entry_sha" ] && [ "$entry_sha" = "$judged_anchor" ]; then
	result=PASS; else result="FAIL"; red=$((red+1)); fi
printf '%-6s %-9s %-16s %-16s %s\n' "row1" "$declared" "$observed" "entry.sha256=${entry_sha:0:16}" "$result"

# ---------------------------------------------------------------- row 2: the directory form
rows=$((rows+1))
dir_stamp_file="$PLUGIN_CLASSES/META-INF/remold-build-stamp"
declared="FRESH"; observed="$(obs "$OUT/logs/r0-dir.log" judge.verdict)"
dir_form="$(sed -n 's/^stamp.form=//p' "$dir_stamp_file" 2>/dev/null)"
dir_entry_sha="$(probe entrysha "$PLUGIN_CLASSES" "$ANCHOR" | sed -n 's/^OBS entry.sha256 = //p')"
dir_judged="$(obs "$OUT/logs/r0-dir.log" "judge.reading.product.$ANCHOR")"
if [ "$observed" = "$declared" ] && [ "$dir_form" = "dir" ] && [ "$dir_entry_sha" = "$dir_judged" ]; then
	result=PASS; else result="FAIL"; red=$((red+1)); fi
printf '%-6s %-9s %-16s %-16s %s\n' "row2" "$declared" "$observed" "form=$dir_form entry=${dir_entry_sha:0:12}" "$result"

# ---------------------------------------------------------------- row 3: sources newer than the product
rows=$((rows+1))
fp_before="$(field "$jar_stamp" sources.fingerprint)"
ROW3_SRC="$ROOT/plugin-mixin/src/remold/mixin/MixinHotSwap.java"
row3_mtime="$(stat -c %y "$ROW3_SRC")"
printf '\n// i4 row3: a comment that changes no bytecode but does change the sources\n' >> "$ROW3_SRC"
probe judge plugin "$PLUGIN_JAR" > "$OUT/logs/r3.log" 2>&1
git -C "$ROOT" checkout -- plugin-mixin/src/remold/mixin/MixinHotSwap.java
# Restore the mtime as well: the sibling carriers compare source mtimes against compiled classes, and a source that
# is newer than its class makes them refuse the round for a reason this carrier caused.
touch -d "$row3_mtime" "$ROW3_SRC"
declared="STALE"; observed="$(obs "$OUT/logs/r3.log" judge.verdict)"; reason="$(obs "$OUT/logs/r3.log" judge.reason)"
fp_after="$(field "$jar_stamp" sources.fingerprint)"
if [ "$observed" = "$declared" ] && [[ "$reason" == *sources* ]] && [ "$fp_before" = "$fp_after" ]; then
	result=PASS; else result="FAIL"; red=$((red+1)); fi
printf '%-6s %-9s %-16s %-16s %s\n' "row3" "$declared" "$observed" "stamp.sources.fp unchanged" "$result"

# ---------------------------------------------------------------- row 4: another artefact's bytes, our stamp
rows=$((rows+1))
copy_jar "$PLUGIN_JAR" "$B/foreign.jar"
unzip -p "$AGENT" "remold/RemoldAgent.class" > "$B/foreign.class"
rewrite_entry "$B/foreign.jar" "$ANCHOR" "$B/foreign.class"
probe judge plugin "$B/foreign.jar" > "$OUT/logs/r4.log" 2>&1
foreign_sha="$(probe entrysha "$B/foreign.jar" "$ANCHOR" | sed -n 's/^OBS entry.sha256 = //p')"
declared="STALE"; observed="$(obs "$OUT/logs/r4.log" judge.verdict)"; reason="$(obs "$OUT/logs/r4.log" judge.reason)"
if [ "$observed" = "$declared" ] && [[ "$reason" == *product* ]] && [ "$foreign_sha" != "$stamp_anchor_post" ]; then
	result=PASS; else result="FAIL"; red=$((red+1)); fi
printf '%-6s %-9s %-16s %-16s %s\n' "row4" "$declared" "$observed" "entry.sha256=${foreign_sha:0:16}" "$result"

# ---------------------------------------------------------------- row 5: no stamp at all
rows=$((rows+1))
copy_jar "$PLUGIN_JAR" "$B/nostamp.jar"; drop_entry "$B/nostamp.jar" "META-INF/remold-build-stamp"
probe judge plugin "$B/nostamp.jar" > "$OUT/logs/r5.log" 2>&1
declared="INCONCLUSIVE"; observed="$(obs "$OUT/logs/r5.log" judge.verdict)"
present="$(probe stamp "$B/nostamp.jar" | sed -n 's/^OBS stamp.present = //p')"
if [ "$observed" = "$declared" ] && [ "$present" = "false" ]; then result=PASS; else result="FAIL"; red=$((red+1)); fi
printf '%-6s %-9s %-16s %-16s %s\n' "row5" "$declared" "$observed" "stamp.present=$present" "$result"

# ---------------------------------------------------------------- row 6: product.id missing
rows=$((rows+1))
copy_jar "$PLUGIN_JAR" "$B/noid.jar"
grep -v '^stamp.product.id=' <<< "$jar_stamp" > "$B/noid.stamp"; rewrite_stamp "$B/noid.jar" "$B/noid.stamp"
probe judge plugin "$B/noid.jar" > "$OUT/logs/r6.log" 2>&1
declared="INCONCLUSIVE"; observed="$(obs "$OUT/logs/r6.log" judge.verdict)"; reason="$(obs "$OUT/logs/r6.log" judge.reason)"
id_count="$(probe stamp "$B/noid.jar" | grep -c 'stamp.product.id=')"
if [ "$observed" = "$declared" ] && [ "$id_count" = "0" ] && [[ "$reason" == *product-id-missing* ]]; then
	result=PASS; else result="FAIL"; red=$((red+1)); fi
printf '%-6s %-9s %-16s %-16s %s\n' "row6" "$declared" "$observed" "product.id.count=$id_count" "$result"

# ---------------------------------------------------------------- row 7: product.id of the other product
rows=$((rows+1))
copy_jar "$PLUGIN_JAR" "$B/wrongid.jar"
sed 's/^stamp.product.id=.*/stamp.product.id=agent/' <<< "$jar_stamp" > "$B/wrongid.stamp"
rewrite_stamp "$B/wrongid.jar" "$B/wrongid.stamp"
probe judge plugin "$B/wrongid.jar" > "$OUT/logs/r7.log" 2>&1
declared="STALE"; observed="$(obs "$OUT/logs/r7.log" judge.verdict)"; reason="$(obs "$OUT/logs/r7.log" judge.reason)"
literal="$(probe stamp "$B/wrongid.jar" | grep 'stamp.product.id=' | head -1)"
if [ "$observed" = "$declared" ] && [[ "$reason" == *product* ]] && [[ "$literal" == *"=agent"* ]]; then
	result=PASS; else result="FAIL"; red=$((red+1)); fi
printf '%-6s %-9s %-16s %-16s %s\n' "row7" "$declared" "$observed" "literal=${literal#*stamp.product.id=}" "$result"

# ---------------------------------------------------------------- row 8: one class entry replaced
rows=$((rows+1))
copy_jar "$PLUGIN_JAR" "$B/class.jar"
printf '\xca\xfe\xba\xbeI4-REPLACED-ENTRY' > "$B/tampered.class"
rewrite_entry "$B/class.jar" "$ANCHOR" "$B/tampered.class"
probe judge plugin "$B/class.jar" > "$OUT/logs/r8.log" 2>&1
tampered_sha="$(probe entrysha "$B/class.jar" "$ANCHOR" | sed -n 's/^OBS entry.sha256 = //p')"
declared="STALE"; observed="$(obs "$OUT/logs/r8.log" judge.verdict)"; reason="$(obs "$OUT/logs/r8.log" judge.reason)"
if [ "$observed" = "$declared" ] && [[ "$reason" == *product* ]] && [ "$tampered_sha" != "$stamp_anchor_post" ]; then
	result=PASS; else result="FAIL"; red=$((red+1)); fi
printf '%-6s %-9s %-16s %-16s %s\n' "row8" "$declared" "$observed" "entry.sha256=${tampered_sha:0:16}" "$result"

# ---------------------------------------------------------------- row 9: the entry set changes (add / drop)
rows=$((rows+1))
copy_jar "$PLUGIN_JAR" "$B/added.jar"
printf 'i4 extra entry\n' > "$B/extra.txt"; add_entry "$B/added.jar" "META-INF/i4-extra.txt" "$B/extra.txt"
probe judge plugin "$B/added.jar" > "$OUT/logs/r9.log" 2>&1
copy_jar "$PLUGIN_JAR" "$B/dropped.jar"; drop_entry "$B/dropped.jar" "remold/mixin/MixinHotswapPlugin.class"
probe judge plugin "$B/dropped.jar" > "$OUT/logs/r9b.log" 2>&1
declared_entries="$(field "$jar_stamp" product.entries.sha256)"
added_digest="$(probe entries "$B/added.jar" | sed -n 's/^OBS entries.digest = //p')"
dropped_digest="$(probe entries "$B/dropped.jar" | sed -n 's/^OBS entries.digest = //p')"
observed="$(obs "$OUT/logs/r9.log" judge.verdict)/$(obs "$OUT/logs/r9b.log" judge.verdict)"
# Both must be STALE, the digest must be the thing that moved, and every per-class hash must still agree (that is
# what separates this row from row 8: only the entry set changed).
perclass_mismatch=$(grep -c 'does not match the jar entry' "$OUT/logs/r9.log" || true)
if [ "$observed" = "STALE/STALE" ] && [ "$added_digest" != "$declared_entries" ] \
	&& [ "$dropped_digest" != "$declared_entries" ] && [ "$perclass_mismatch" = "0" ]; then
	result=PASS; else result="FAIL"; red=$((red+1)); fi
printf '%-6s %-9s %-16s %-16s %s\n' "row9" "STALE/STALE" "$observed" "entries=${added_digest:0:12}≠${declared_entries:0:8}" "$result"

# ---------------------------------------------------------------- row 10: a stamp written before product ids
rows=$((rows+1))
agent_stamp="$(stamp_of "$AGENT")"
copy_jar "$AGENT" "$B/oldagent.jar"
grep -v '^stamp.product.id=' <<< "$agent_stamp" > "$B/oldagent.stamp"
rewrite_stamp "$B/oldagent.jar" "$B/oldagent.stamp"
probe judge agent "$B/oldagent.jar" > "$OUT/logs/r10.log" 2>&1
probe judge agent "$AGENT" > "$OUT/logs/r10-control.log" 2>&1
declared="INCONCLUSIVE"; observed="$(obs "$OUT/logs/r10.log" judge.verdict)"
control="$(obs "$OUT/logs/r10-control.log" judge.verdict)"
old_id_count="$(grep -c '^stamp.product.id=' <<< "$(stamp_of "$B/oldagent.jar")" || true)"
if [ "$observed" = "$declared" ] && [ "$control" = "FRESH" ] && [ "$old_id_count" = "0" ]; then
	result=PASS; else result="FAIL"; red=$((red+1)); fi
printf '%-6s %-9s %-16s %-16s %s\n' "row10" "$declared" "$observed" "old.id.count=0 real=$control" "$result"

# ---------------------------------------------------------------- row 11: three statements of one identity
rows=$((rows+1))
PLUGIN_JARS="-Dremold.plugin.jars=$PLUGIN_JAR"
"$JBR/bin/java" -javaagent:"$AGENT" $PLUGIN_JARS -cp "$CP" PluginStampProbe locate > "$OUT/logs/r11.log" 2>&1
rc11=$?
code_source="$(obs "$OUT/logs/r11.log" locate.codeSource)"
resource_url="$(obs "$OUT/logs/r11.log" locate.resourceUrl)"
origin="$(obs "$OUT/logs/r11.log" locate.origin)"
artifact_sha="$(obs "$OUT/logs/r11.log" locate.artifact.class.entry.sha256)"
verdict11="$(obs "$OUT/logs/r11.log" locate.verdict)"
same=0
[ -n "$code_source" ] && [[ "$code_source" == *"$(basename "$PLUGIN_JAR")"* ]] && same=$((same+1))
[ -n "$resource_url" ] && [[ "$resource_url" == *"$(basename "$PLUGIN_JAR")"* ]] && same=$((same+1))
[ -n "$origin" ] && [ "$origin" = "$PLUGIN_JAR" ] && same=$((same+1))
[ "$artifact_sha" = "$entry_sha" ] && same=$((same+1))
declared="FRESH"; observed="${verdict11:-no-output}"
if [ "$rc11" -eq 0 ] && [ "$observed" = "$declared" ] && [ "$same" -eq 4 ]; then result=PASS; else result="FAIL"; red=$((red+1)); fi
printf '%-6s %-9s %-16s %-16s %s\n' "row11" "$declared" "$observed" "codeSource=resource=origin=sha($same/4)" "$result"

# ---------------------------------------------------------------- row 12: up-to-date, and a SHA-only change
rows=$((rows+1))
sha_before="$(sha256sum "$PLUGIN_JAR" | cut -d' ' -f1)"
(cd "$ROOT" && ./gradlew :plugin-mixin:jar --console=plain > "$OUT/logs/r12-up.log" 2>&1)
rc12a=$?
up_to_date="$(grep -c '^> Task :plugin-mixin:jar UP-TO-DATE$' "$OUT/logs/r12-up.log")"
sha_after="$(sha256sum "$PLUGIN_JAR" | cut -d' ' -f1)"
(cd "$ROOT" && git -c user.name=remold-batch -c user.email=batch@remold.local commit -q --allow-empty \
	-m "chore: i4 sha-only probe")
new_head="$(git -C "$ROOT" rev-parse HEAD)"
(cd "$ROOT" && ./gradlew :plugin-mixin:jar --console=plain > "$OUT/logs/r12-sha.log" 2>&1)
rc12b=$?
git -C "$ROOT" reset -q --soft HEAD~1
regen="$(grep -c '^> Task :plugin-mixin:generatePluginStamp$' "$OUT/logs/r12-sha.log")"
stamp_sha="$(field "$(stamp_of "$PLUGIN_JAR")" git.sha)"
declared="UP-TO-DATE + new sha"; observed="up=${up_to_date} regen=${regen}"
if [ "$rc12a" -eq 0 ] && [ "$rc12b" -eq 0 ] && [ "$up_to_date" -ge 1 ] && [ "$sha_before" = "$sha_after" ] \
	&& [ "$regen" -ge 1 ] && [ "$stamp_sha" = "$new_head" ]; then result=PASS; else result="FAIL"; red=$((red+1)); fi
printf '%-6s %-9s %-16s %-16s %s\n' "row12" "stable/sha" "$observed" "stamp.sha=${stamp_sha:0:12}" "$result"

# ---------------------------------------------------------------- row 13: check/assemble cannot be bypassed
rows=$((rows+1))
(cd "$ROOT" && ./gradlew :plugin-mixin:check :plugin-mixin:assemble --console=plain > "$OUT/logs/r13.log" 2>&1)
rc13=$?
verify_runs="$(grep -c '^> Task :plugin-mixin:verifyPluginStamp' "$OUT/logs/r13.log")"
# Detector half: a product that no longer matches its stamp is refused. `-x jar` keeps Gradle from rebuilding the
# tampered file (a modified output is detected and re-run otherwise), so the verifier has to be the one that refuses.
copy_jar "$PLUGIN_JAR" "$B/r13-backup.jar"
rewrite_entry "$PLUGIN_JAR" "$ANCHOR" "$B/tampered.class"
(cd "$ROOT" && ./gradlew :plugin-mixin:verifyPluginStamp -x jar --console=plain > "$OUT/logs/r13-red.log" 2>&1)
rc13red=$?
cp "$B/r13-backup.jar" "$PLUGIN_JAR"
refused="$(grep -c 'does not match the archive\|does not match the jar entry' "$OUT/logs/r13-red.log")"
# Wiring half: when the product pipeline stops producing a stamp, `check` must go red on its own (no -x anywhere),
# which is what "the gate cannot be bypassed" actually means.
cp "$ROOT/plugin-mixin/build.gradle" "$B/build.gradle.bak"
python3 - "$ROOT/plugin-mixin/build.gradle" <<'PYEDIT'
import io, sys
p = sys.argv[1]
s = io.open(p, encoding='utf-8').read()
io.open(p, 'w', encoding='utf-8').write(s.replace('sourceSets.main.resources.srcDir(stampDir)',
    '// sourceSets.main.resources.srcDir(stampDir)  // i4 row13 wiring control', 1))
PYEDIT
(cd "$ROOT" && ./gradlew :plugin-mixin:check --console=plain > "$OUT/logs/r13-wiring.log" 2>&1)
rc13wiring=$?
cp "$B/build.gradle.bak" "$ROOT/plugin-mixin/build.gradle"
wiring_refused="$(grep -c 'carries no META-INF/remold-build-stamp' "$OUT/logs/r13-wiring.log")"
# The wiring control left a stamp-less jar behind: rebuild it and require the clean product to judge FRESH again, so
# the rows below (and the next reader of this worktree) do not inherit the control's residue.
(cd "$ROOT" && ./gradlew :plugin-mixin:jar --console=plain > "$OUT/logs/r13-restore.log" 2>&1)
rc13restore=$?
probe judge plugin "$PLUGIN_JAR" > "$OUT/logs/r13-restored.log" 2>&1
restored_verdict="$(obs "$OUT/logs/r13-restored.log" judge.verdict)"
declared="wired + refuses"; observed="verify=${verify_runs} tamper=${rc13red} nostamp=${rc13wiring}"
if [ "$rc13" -eq 0 ] && [ "$verify_runs" -ge 1 ] && [ "$rc13red" -ne 0 ] && [ "$refused" -ge 1 ] \
	&& [ "$rc13wiring" -ne 0 ] && [ "$wiring_refused" -ge 1 ] && [ "$rc13restore" -eq 0 ] \
	&& [ "$restored_verdict" = "FRESH" ]; then
	result=PASS; else result="FAIL"; red=$((red+1)); fi
printf '%-6s %-9s %-16s %-16s %s\n' "row13" "wired+red" "$observed" "refused=$refused restored=$restored_verdict" "$result"

# ---------------------------------------------------------------- wiring: what each carrier must judge
rows=$((rows+1))
gate preflight mixin-capture > "$OUT/logs/w1.log" 2>&1; rc_w1=$?
w1_verdict="$(obs "$OUT/logs/w1.log" preflight.gate.verdict)"
w1_required="$(obs "$OUT/logs/w1.log" preflight.gate.required)"
PLUGIN_JARS="" gate preflight mixin-capture > "$OUT/logs/w2.log" 2>&1; rc_w2=$?
w2_verdict="$(obs "$OUT/logs/w2.log" preflight.gate.verdict)"
gate preflight agent-freshness > "$OUT/logs/w3.log" 2>&1; rc_w3=$?
w3_verdict="$(obs "$OUT/logs/w3.log" preflight.gate.verdict)"
PLUGIN_JARS="" gate preflight agent-freshness > "$OUT/logs/w4.log" 2>&1; rc_w4=$?
w4_verdict="$(obs "$OUT/logs/w4.log" preflight.gate.verdict)"
declared="FRESH/INC/FRESH/FRESH"
observed="$w1_verdict/$w2_verdict/$w3_verdict/$w4_verdict"
if [ "$rc_w1" -eq 0 ] && [ "$w1_verdict" = "FRESH" ] && [ "$w2_verdict" = "INCONCLUSIVE" ] \
	&& [ "$w3_verdict" = "FRESH" ] && [ "$w4_verdict" = "FRESH" ]; then result=PASS; else result="FAIL"; red=$((red+1)); fi
printf '%-6s %-9s %-16s %-16s %s\n' "wiring" "$declared" "$observed" "required=$w1_required" "$result"

echo
echo "rows=$rows red=$red plugin=$(basename "$PLUGIN_JAR") sha256=$(sha256sum "$PLUGIN_JAR" | cut -c1-16)"
echo "agent sha256=$(sha256sum "$AGENT" | cut -c1-16) stamp.product.id=$(field "$(stamp_of "$AGENT")" product.id)"
echo "plugin stamp.product.id=$(field "$jar_stamp" product.id) form=$(field "$jar_stamp" form) classes=$(field "$jar_stamp" classes.count)"
if [ "$red" -ne 0 ]; then echo "PLUGIN-STAMP-FAIL: $red row(s) disagree with their Oracle (logs in results/logs)"; exit 1; fi
if [ "$STRICT" -eq 1 ] && [ "$skipped" -ne 0 ]; then echo "PLUGIN-STAMP-FAIL: $skipped row(s) not obtained"; exit 1; fi
echo "PLUGIN-STAMP-OK: every row agrees with its independent Oracle"
exit 0
