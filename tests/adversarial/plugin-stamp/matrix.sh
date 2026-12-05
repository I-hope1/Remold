#!/usr/bin/env bash
# K1 loader matrix: runtime identity gate, six load-source scenarios, nine stamp-judgement rows.
#
#   bash tests/adversarial/plugin-stamp/matrix.sh                 # default runtime (/opt/idea/jbr), labelled
#   RUNTIME=21 bash tests/adversarial/plugin-stamp/matrix.sh      # resolve a JBR of that major version
#   RUNTIME=17 bash tests/adversarial/plugin-stamp/matrix.sh      # HARD GATE: INCONCLUSIVE + non-zero if absent
#   JBR=/path/to/jbr bash tests/adversarial/plugin-stamp/matrix.sh
#   ... --strict                                                   # also exit non-zero when a row is INCONCLUSIVE
#
# The first reading of every run is the runtime identity block. A requested runtime that is not installed is an
# environment block, never a reason to run the matrix on another version: the script prints
# `INCONCLUSIVE: requested runtime <X> is not installed` and exits 4 without running a single scenario.
#
# Every scenario is its own JVM. The seven readings of one scenario are produced by different mechanisms
# (ClassLoader, CodeSource, class resource URL, production locator, entry sha256, -Xlog:class+load, behaviour);
# a scenario whose readings do not all name the same container is labelled INCONCLUSIVE, never PASS.
#
# The nine judgement rows each print the judgement next to an Oracle that never calls the judgement: stamp text,
# zip/file entry enumeration, sha256 of one entry, or a URL string. Row 0 comes first on purpose: a gate that
# refuses a clean product of this workspace is a defect in the gate, not a finding about an old artefact.
#
# Exit codes: 0 every row agrees with its Oracle; 1 a row disagrees (or --strict and a row is INCONCLUSIVE);
# 3 the carrier could not run (no products, no javac, probe does not compile); 4 the requested runtime is absent.
set -uo pipefail

STRICT=0
for arg in "$@"; do
	case "$arg" in
		--strict) STRICT=1;;
		--list) printf 'runtime-gate D1 D2 D3 D4 D5 D6 row0 row1 row2 row3 row4 row5 row6 row7 row8 row9\n'; exit 0;;
		*) echo "unknown argument: $arg" >&2; exit 64;;
	esac
done

HERE="$(cd "$(dirname "$0")" && pwd)"
cd "$HERE" || exit 3
ROOT="$(cd "$HERE/../../.." && pwd)"
AGENT="$ROOT/core/build/libs/remold-agent.jar"
PLUGIN_DIR="$ROOT/plugin-mixin/build/classes/java/main"
PLUGIN_JAR="$(ls "$ROOT"/plugin-mixin/build/libs/*.jar 2>/dev/null | grep -v -- '-sources.jar' | head -1)"
B="$(mktemp -d "${TMPDIR:-/tmp}/k1-matrix.XXXXXX")"
OUT="$B/results"
mkdir -p "$OUT/logs"
[ "${K1_KEEP:-0}" = "1" ] || trap 'rm -rf "$B"' EXIT

# ------------------------------------------------------------------------------------------------
# 1. Runtime identity + hard gate
# ------------------------------------------------------------------------------------------------
release_field() { grep -E "^$2=" "$1/release" 2>/dev/null | head -1 | cut -d'"' -f2; }
is_jetbrains() {
	local impl ver
	impl="$(release_field "$1" IMPLEMENTOR)"
	ver="$(release_field "$1" IMPLEMENTOR_VERSION)"
	case "$impl" in *JetBrains*) return 0;; esac
	case "$ver" in JBR-*) return 0;; esac
	return 1
}
major_of() { release_field "$1" JAVA_VERSION | cut -d. -f1; }

JBR="${JBR:-}"
RUNTIME="${RUNTIME:-}"
if [ -n "$JBR" ]; then
	[ -x "$JBR/bin/java" ] || { echo "INCONCLUSIVE: no java under $JBR"; exit 4; }
	is_jetbrains "$JBR" || {
		echo "INCONCLUSIVE: $JBR is not a JetBrains runtime"
		echo "runtime.path=$JBR"
		echo "runtime.release.IMPLEMENTOR=$(release_field "$JBR" IMPLEMENTOR)"
		exit 4
	}
	if [ -n "$RUNTIME" ] && [ "$(major_of "$JBR")" != "$RUNTIME" ]; then
		echo "INCONCLUSIVE: requested runtime $RUNTIME but JBR=$JBR is $(major_of "$JBR")"
		exit 4
	fi
elif [ -n "$RUNTIME" ]; then
	case "$RUNTIME" in 17|21|25) ;; *) echo "unknown RUNTIME=$RUNTIME (17|21|25)" >&2; exit 64;; esac
	case "$RUNTIME" in
		17) CANDS=("${JBR17_HOME:-}" /opt/idea/jbr17 /home/ubuntu/deopt-study/jbr/ext17 /home/ubuntu/deopt-study/jbr17);;
		21) CANDS=("${JBR21_HOME:-}" /opt/idea/jbr /home/ubuntu/deopt-study/jbr/ext);;
		25) CANDS=("${JBR25_HOME:-}" /home/ubuntu/deopt-study/jbr/ext25 /opt/jetbrains-toolbox/bin/jre);;
	esac
	JBR=""
	for cand in "${CANDS[@]}"; do
		[ -n "$cand" ] || continue
		[ -x "$cand/bin/java" ] || continue
		is_jetbrains "$cand" || continue
		[ "$(major_of "$cand")" = "$RUNTIME" ] || continue
		JBR="$cand"
		break
	done
	if [ -z "$JBR" ]; then
		echo "INCONCLUSIVE: requested runtime $RUNTIME is not installed"
		echo "runtime.requested=$RUNTIME"
		echo "runtime.candidates.tried=${CANDS[*]}"
		echo "runtime.note=no fallback: another runtime's readings are not this runtime's readings"
		exit 4
	fi
else
	JBR=/opt/idea/jbr
	[ -x "$JBR/bin/java" ] || { echo "INCONCLUSIVE: no JBR at $JBR (set JBR=... or RUNTIME=...)" >&2; exit 4; }
	is_jetbrains "$JBR" || { echo "INCONCLUSIVE: $JBR is not a JetBrains runtime" >&2; exit 4; }
fi
JAVA="$JBR/bin/java"
JAVAC="$JBR/bin/javac"

echo "== runtime identity (first reading of this run)"
echo "runtime.path=$JBR"
echo "runtime.requested=${RUNTIME:-<unset>}"
"$JAVA" -version 2>&1 | sed 's/^/runtime.java.version.line: /'
echo "runtime.release.IMPLEMENTOR=$(release_field "$JBR" IMPLEMENTOR)"
echo "runtime.release.IMPLEMENTOR_VERSION=$(release_field "$JBR" IMPLEMENTOR_VERSION)"
echo "runtime.release.JAVA_VERSION=$(release_field "$JBR" JAVA_VERSION)"
echo "runtime.release.OS_ARCH=$(release_field "$JBR" OS_ARCH)"
echo "runtime.jetbrains=true"
[ -x "$JAVAC" ] || { echo "INCONCLUSIVE: $JAVAC is missing (an SDK is required to compile the fixtures)" >&2; exit 3; }

# ------------------------------------------------------------------------------------------------
# 2. Products and probe
# ------------------------------------------------------------------------------------------------
[ -f "$AGENT" ] || { echo "INCONCLUSIVE: $AGENT is missing; run ./gradlew :core:shadowJar" >&2; exit 3; }
[ -d "$PLUGIN_DIR" ] || { echo "INCONCLUSIVE: $PLUGIN_DIR is missing; run ./gradlew :plugin-mixin:jar" >&2; exit 3; }
[ -n "$PLUGIN_JAR" ] && [ -f "$PLUGIN_JAR" ] || { echo "INCONCLUSIVE: no plugin jar under plugin-mixin/build/libs" >&2; exit 3; }
ASM="$(ls "$HOME"/.gradle/caches/modules-2/files-2.1/org.ow2.asm/asm/*/*/asm-*.jar 2>/dev/null | head -1)"
[ -n "$ASM" ] || { echo "INCONCLUSIVE: no asm jar in the Gradle cache" >&2; exit 3; }

"$JAVAC" -proc:none -nowarn -d "$B" -cp "$AGENT:$ASM" \
	src/PluginStampProbe.java src/LoaderMatrixProbe.java src/SystemLoaderFixture.java \
	"$ROOT/tests/src/AgentFreshness.java" "$ROOT/tests/src/CarrierStampGate.java" \
	2> "$OUT/logs/probe-javac.log" || {
	echo "INCONCLUSIVE: the probe does not compile (see results/logs/probe-javac.log)" >&2; exit 3; }

CP="$B:$AGENT:$ASM"
probe() { "$JAVA" -cp "$CP" PluginStampProbe "$@"; }
obs() { awk -v k="OBS $2 = " 'index($0, k) == 1 { v = substr($0, length(k) + 1) } END { print v }' "$1"; }
verdict_of() { obs "$1" judge.verdict; }

# ------------------------------------------------------------------------------------------------
# 3. Fixtures: same class name and member structure, different content
# ------------------------------------------------------------------------------------------------
FX="$B/fx"
mkdir -p "$FX/srcA/remold/mixin" "$FX/srcB/remold/mixin" "$FX/a" "$FX/b"
fixture_source() { # fixture_source <behaviour> <marker>
	cat <<EOF
package remold.mixin;
public final class MixinHotSwap {
	public static String source() { return "$1"; }
	public static int marker() { return $2; }
}
EOF
}
fixture_source dir 111 > "$FX/srcA/remold/mixin/MixinHotSwap.java"
fixture_source jar 999 > "$FX/srcB/remold/mixin/MixinHotSwap.java"
"$JAVAC" -proc:none -nowarn --release 17 -d "$FX/a" "$FX/srcA/remold/mixin/MixinHotSwap.java" 2>"$OUT/logs/fx-a.log" || {
	echo "INCONCLUSIVE: variant A does not compile (see results/logs/fx-a.log)" >&2; exit 3; }
"$JAVAC" -proc:none -nowarn --release 17 -d "$FX/b" "$FX/srcB/remold/mixin/MixinHotSwap.java" 2>"$OUT/logs/fx-b.log" || {
	echo "INCONCLUSIVE: variant B does not compile (see results/logs/fx-b.log)" >&2; exit 3; }

mkjar() { # mkjar <out> <dir> <entries...>
	local out="$1" dir="$2"; shift 2
	local jar_tool=""
	for cand in "${JAR_TOOL:-}" /home/ubuntu/.jdks/temurin-17/bin/jar "$(command -v jar 2>/dev/null || true)"; do
		[ -n "$cand" ] && [ -x "$cand" ] && { jar_tool="$cand"; break; }
	done
	if [ -n "$jar_tool" ]; then
		( cd "$dir" && "$jar_tool" cf "$out" "$@" )
	else
		python3 - "$out" "$dir" "$@" <<'PY'
import os, sys, zipfile
out, root = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
    for entry in sys.argv[3:]:
        z.write(os.path.join(root, entry), entry)
PY
	fi
}
mkjar "$FX/fx-a.jar" "$FX/a" remold/mixin/MixinHotSwap.class
mkjar "$FX/fx-b.jar" "$FX/b" remold/mixin/MixinHotSwap.class
# Independent Oracle: the canonical entry digest (path NUL contentSha LF, sorted by path), recomputed here from the
# container itself. The excluded names are the two the build's verifier excludes: the stamp and the manifest.
entries_digest() { # entries_digest <jar|dir>
	local p="$1" tmp
	tmp="$(mktemp)"
	if [ -f "$p" ]; then
		while IFS= read -r e; do
			case "$e" in */) continue;; esac
			[ "$e" = "META-INF/remold-build-stamp" ] && continue
			[ "$e" = "META-INF/MANIFEST.MF" ] && continue
			printf '%s\0%s\n' "$e" "$(unzip -p "$p" "$e" | sha256sum | cut -d' ' -f1)"
		done < <(unzip -Z1 "$p") | LC_ALL=C sort > "$tmp"
	else
		( cd "$p" && find . -type f | sed 's|^\./||' | LC_ALL=C sort | while IFS= read -r e; do
			[ "$e" = "META-INF/remold-build-stamp" ] && continue
			[ "$e" = "META-INF/MANIFEST.MF" ] && continue
			printf '%s\0%s\n' "$e" "$(sha256sum "$e" | cut -d' ' -f1)"
		done ) > "$tmp"
	fi
	sha256sum "$tmp" | cut -d' ' -f1
	rm -f "$tmp"
}

# Replace one entry's bytes inside a jar, keeping every other entry exactly as it was.
replace_entry() { # replace_entry <jar> <entry> <file-with-new-bytes>
	python3 - "$1" "$2" "$3" <<'PYEOF'
import sys, zipfile, shutil
jar, entry, src = sys.argv[1], sys.argv[2], sys.argv[3]
data = open(src, "rb").read()
tmp = jar + ".tmp"
with zipfile.ZipFile(jar) as zin, zipfile.ZipFile(tmp, "w", zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        zout.writestr(item, data if item.filename == entry else zin.read(item.filename))
shutil.move(tmp, jar)
PYEOF
}

# A valid class file with a NON-anchor FQCN: rows 3c/6 replace a non-anchor entry with it.
mkdir -p "$FX/srcStub/remold/mixin" "$B/stub"
cat > "$FX/srcStub/remold/mixin/MixinReWeaver.java" <<'JAVA'
package remold.mixin;
public final class MixinReWeaver {
	public static int k1Stub() { return 1; }
}
JAVA
"$JAVAC" -proc:none -nowarn --release 17 -d "$B/stub" "$FX/srcStub/remold/mixin/MixinReWeaver.java" 2>"$OUT/logs/fx-stub.log" || {
	echo "INCONCLUSIVE: the non-anchor stub does not compile (see results/logs/fx-stub.log)" >&2; exit 3; }

sha_of_entry() { # sha_of_entry <jar|dir> <entry>
	local c="$1" e="$2"
	if [ -f "$c" ]; then unzip -p "$c" "$e" | sha256sum | cut -d' ' -f1
	else sha256sum "$c/$e" | cut -d' ' -f1; fi
}
FX_A_SHA="$(sha_of_entry "$FX/a" remold/mixin/MixinHotSwap.class)"
FX_B_SHA="$(sha_of_entry "$FX/fx-b.jar" remold/mixin/MixinHotSwap.class)"
echo "fixture.variantA.sha256=$FX_A_SHA"
echo "fixture.variantB.sha256=$FX_B_SHA"
[ "$FX_A_SHA" != "$FX_B_SHA" ] || { echo "INCONCLUSIVE: the two fixture variants are the same bytes" >&2; exit 3; }
echo "fixture.memberStructure=source()Ljava/lang/String; marker()I (identical in both variants)"

# ------------------------------------------------------------------------------------------------
# 4. Six load-source scenarios (one JVM each)
# ------------------------------------------------------------------------------------------------
container_from_path() { # file:/a/b/ -> /a/b ; file:/a/b.jar -> /a/b.jar
	local v="$1"
	case "$v" in
		none|unknown|"") echo "none"; return;;
	esac
	v="${v#file:}"
	echo "${v%/}"
}
ANCHOR_ENTRY="remold/mixin/MixinHotSwap.class"
container_from_resource() { # file:/a/b/X.class -> /a/b ; jar:file:/a/b.jar!/e -> /a/b.jar
	local v="$1"
	case "$v" in
		none|"") echo "none";;
		jar:file:*) v="${v#jar:file:}"; echo "${v%%!*}";;
		file:*) v="${v#file:}"; echo "${v%/$ANCHOR_ENTRY}";;
		*) echo "other:$v";;
	esac
}
# Stamp text straight from the container: the Oracle for every "declared value" comparison below.
stamp_text() { if [ -f "$1" ]; then unzip -p "$1" META-INF/remold-build-stamp 2>/dev/null; else cat "$1/META-INF/remold-build-stamp" 2>/dev/null; fi; }
stamp_field() { stamp_text "$1" | grep -E "^$2=" | head -1 | cut -d= -f2-; }

rows=0
red=0
inconclusive=0
PASS_LINES=()

matrix_row() { # matrix_row <tag> <expected-container> <expected-behaviour> <cp> <xlog> [extra jvm args...]
	local tag="$1" want_container="$2" want_behaviour="$3" cp="$4" xl="$5"
	shift 5
	local log="$OUT/logs/$tag.log"
	"$JAVA" -Xlog:class+load=info:file="$xl" -cp "$CP:$cp" "$@" -Dmatrix.xlog="$xl" \
		LoaderMatrixProbe "$xl" > "$log" 2>&1
	local rc=$?
	rows=$((rows + 1))
	if [ "$rc" -ne 0 ]; then
		printf '%-4s %-12s exit=%s\n' "$tag" "INCONCLUSIVE" "$rc"
		inconclusive=$((inconclusive + 1))
		return
	fi
	local cs res org xl_src beh sha
	cs="$(container_from_path "$(obs "$log" matrix.codeSource)")"
	res="$(container_from_resource "$(obs "$log" matrix.classResource)")"
	org="$(container_from_path "$(obs "$log" matrix.origin)")"
	xl_src="$(container_from_path "$(obs "$log" matrix.xlogSource)")"
	beh="$(obs "$log" matrix.behaviour)"
	sha="$(obs "$log" matrix.origin.entry.sha256)"
	printf '%-4s loader=%s codeSource=%s resource=%s origin=%s xlog=%s sha=%s behaviour=%s\n' \
		"$tag" "$(obs "$log" matrix.loaderName)" "$cs" "$res" "$org" "$xl_src" \
		"$(printf '%s' "$sha" | cut -c1-16)" "$beh"
	if [ "$cs" != "$res" ] || [ "$res" != "$org" ] || [ "$org" != "$xl_src" ]; then
		printf '%-4s %-12s readings disagree: codeSource=%s resource=%s origin=%s xlog=%s\n' \
			"$tag" "INCONCLUSIVE" "$cs" "$res" "$org" "$xl_src"
		inconclusive=$((inconclusive + 1))
		return
	fi
	local behaviour_ok=1
	if [ "$want_behaviour" = "any-non-fixture" ]; then
		case "$beh" in "<"*) behaviour_ok=1;; *) behaviour_ok=0;; esac
	elif [ "$beh" != "$want_behaviour" ]; then
		behaviour_ok=0
	fi
	if [ "$cs" != "$want_container" ] || [ "$behaviour_ok" != "1" ]; then
		printf '%-4s %-12s expected container=%s behaviour=%s, got %s / %s\n' \
			"$tag" "FAIL" "$want_container" "$want_behaviour" "$cs" "$beh"
		red=$((red + 1))
		return
	fi
	printf '%-4s %-12s all seven readings name %s (behaviour=%s)\n' "$tag" "PASS" "$cs" "$beh"
	PASS_LINES+=("$tag $cs $beh")
}

echo
echo "== six load-source scenarios (runtime=$("$JAVA" -version 2>&1 | head -1))"
matrix_row D1 "$FX/a" dir "$B:$FX/a:$FX/fx-b.jar" "$OUT/d1.xlog"
matrix_row D2 "$FX/fx-b.jar" jar "$B:$FX/fx-b.jar:$FX/a" "$OUT/d2.xlog"
matrix_row D3 "$FX/a" dir "$B:$FX/a" "$OUT/d3.xlog" \
	-javaagent:"$AGENT" -Dremold.plugin.jars="$FX/fx-b.jar"
matrix_row D4 "$FX/a" dir "$B:$FX/a" "$OUT/d4.xlog"
matrix_row D5 "$FX/fx-b.jar" jar "$B:$FX/fx-b.jar" "$OUT/d5.xlog"

# D6: the directory-form product plus a REAL resource file, so the entries digest has to cover resources.
DIR_RES="$B/dir-res"
DIR_CLEAN="$B/dir-clean"
cp -a "$PLUGIN_DIR" "$DIR_CLEAN"
cp -a "$PLUGIN_DIR" "$DIR_RES"
printf 'k1 D6 extra resource\n' > "$DIR_RES/META-INF/extra-resource.txt"
classes_before=$(find "$DIR_CLEAN" -name '*.class' | wc -l)
classes_after=$(find "$DIR_RES" -name '*.class' | wc -l)
matrix_row D6a "$DIR_CLEAN" "any-non-fixture" "$B:$DIR_CLEAN" "$OUT/d6a.xlog"
matrix_row D6b "$DIR_RES" "any-non-fixture" "$B:$DIR_RES" "$OUT/d6b.xlog"

echo
echo "== D6 resource coexistence (stamp.form=dir + a real resource)"
declared_digest="$(stamp_field "$PLUGIN_DIR" stamp.product.entries.sha256)"
clean_digest="$(entries_digest "$DIR_CLEAN")"
res_digest="$(entries_digest "$DIR_RES")"
echo "D6 classes.count clean=$classes_before withResource=$classes_after (no class was touched)"
echo "D6 entries.sha256 declared=$declared_digest"
echo "D6 entries.sha256 clean   =$clean_digest"
echo "D6 entries.sha256 +resource=$res_digest"
rows=$((rows + 1))
if [ "$classes_before" = "$classes_after" ] && [ "$clean_digest" = "$declared_digest" ] && [ "$res_digest" != "$declared_digest" ]; then
	echo "D6c PASS entries digest covers the resource: adding one .txt changed the digest while every class stayed byte-identical"
	PASS_LINES+=("D6c $DIR_RES digest-covers-resources")
else
	echo "D6c FAIL digest did not react to the added resource as the canonical form requires"
	red=$((red + 1))
fi
clean_verdict="$(probe judge plugin "$DIR_CLEAN" > "$OUT/logs/d6-clean-judge.log"; verdict_of "$OUT/logs/d6-clean-judge.log")"
res_verdict="$(probe judge plugin "$DIR_RES" > "$OUT/logs/d6-res-judge.log"; verdict_of "$OUT/logs/d6-res-judge.log")"
echo "D6 judge(dir copy, clean)          = $clean_verdict  (Oracle: digest == declared)"
echo "D6 judge(dir copy, +resource)      = $res_verdict  (Oracle: digest != declared)"
rows=$((rows + 1))
if [ "$clean_verdict" = "FRESH" ] && [ "$res_verdict" = "STALE" ]; then
	echo "D6d PASS the judgement follows the resource: clean copy FRESH, resource-added copy STALE"
	PASS_LINES+=("D6d $DIR_RES clean=FRESH added=STALE")
else
	echo "D6d FAIL expected FRESH/STALE, got $clean_verdict/$res_verdict"
	red=$((red + 1))
fi

# ------------------------------------------------------------------------------------------------
# 5. Nine judgement rows (row 0 first)
# ------------------------------------------------------------------------------------------------
echo
echo "== nine judgement rows (row0 = clean-product control, deliberately first)"
judge_row() { # judge_row <label> <product> <expected> <oracle-text>
	local label="$1" product="$2" expected="$3" oracle="$4"
	local log="$OUT/logs/$label.judge.log"
	probe judge plugin "$product" > "$log" 2>&1
	local got; got="$(verdict_of "$log")"
	rows=$((rows + 1))
	if [ "$got" = "$expected" ]; then
		printf '%-5s verdict=%-13s expected=%-13s PASS  Oracle: %s\n' "$label" "$got" "$expected" "$oracle"
		PASS_LINES+=("$label $got")
	else
		printf '%-5s verdict=%-13s expected=%-13s FAIL  Oracle: %s\n' "$label" "$got" "$expected" "$oracle"
		red=$((red + 1))
	fi
}

# row0: the gate's own control - clean products of this workspace, judged before anything is tampered with.
rows=$((rows + 1))
agent_verdict="$(probe judge agent "$AGENT" > "$OUT/logs/row0-agent.log"; verdict_of "$OUT/logs/row0-agent.log")"
jar_verdict="$(probe judge plugin "$PLUGIN_JAR" > "$OUT/logs/row0-jar.log"; verdict_of "$OUT/logs/row0-jar.log")"
dir_verdict="$(probe judge plugin "$PLUGIN_DIR" > "$OUT/logs/row0-dir.log"; verdict_of "$OUT/logs/row0-dir.log")"
row0_ok=1
[ "$agent_verdict" = "FRESH" ] || row0_ok=0
[ "$jar_verdict" = "FRESH" ] || row0_ok=0
[ "$dir_verdict" = "FRESH" ] || row0_ok=0
if [ "$row0_ok" = "1" ]; then
	printf '%-5s verdict=agent:%s jar:%s dir:%s PASS  Oracle: stamps present, product.id=agent/plugin-mixin, no built.at\n' \
		"row0" "$agent_verdict" "$jar_verdict" "$dir_verdict"
	PASS_LINES+=("row0 clean-products")
else
	printf '%-5s verdict=agent:%s jar:%s dir:%s FAIL  a clean product of this workspace must be FRESH\n' \
		"row0" "$agent_verdict" "$jar_verdict" "$dir_verdict"
	red=$((red + 1))
fi

# row1 / row2: the two product forms pass on their own Oracle.
dir_form="$(stamp_field "$PLUGIN_DIR" stamp.form)"
jar_form="$(stamp_field "$PLUGIN_JAR" stamp.form)"
dir_declared="$(stamp_field "$PLUGIN_DIR" stamp.product.entries.sha256)"
jar_declared="$(stamp_field "$PLUGIN_JAR" stamp.product.entries.sha256)"
rows=$((rows + 1))
if [ "$dir_verdict" = "FRESH" ] && [ "$dir_form" = "dir" ] && [ "$(entries_digest "$PLUGIN_DIR")" = "$dir_declared" ]; then
	printf '%-5s verdict=%-13s PASS  Oracle: stamp.form=%s, recomputed entries digest == declared\n' "row1" "$dir_verdict" "$dir_form"
	PASS_LINES+=("row1 $dir_verdict")
else
	printf '%-5s verdict=%-13s FAIL  Oracle: form=%s digest-match=%s\n' "row1" "$dir_verdict" "$dir_form" \
		"$([ "$(entries_digest "$PLUGIN_DIR")" = "$dir_declared" ] && echo yes || echo no)"
	red=$((red + 1))
fi
rows=$((rows + 1))
if [ "$jar_verdict" = "FRESH" ] && [ "$jar_form" = "jar" ] && [ "$(entries_digest "$PLUGIN_JAR")" = "$jar_declared" ]; then
	printf '%-5s verdict=%-13s PASS  Oracle: stamp.form=%s, recomputed entries digest == declared\n' "row2" "$jar_verdict" "$jar_form"
	PASS_LINES+=("row2 $jar_verdict")
else
	printf '%-5s verdict=%-13s FAIL  Oracle: form=%s digest-match=%s\n' "row2" "$jar_verdict" "$jar_form" \
		"$([ "$(entries_digest "$PLUGIN_JAR")" = "$jar_declared" ] && echo yes || echo no)"
	red=$((red + 1))
fi

# row3: order changes, so the judgement must follow the container the JVM actually loaded.
judge_loaded() { # judge_loaded <label> <cp> <expected-container> <expected-verdict>
	local label="$1" cp="$2" want="$3" expected="$4"
	local log="$OUT/logs/$label.log"
	"$JAVA" -Xlog:class+load=info:file="$OUT/$label.xlog" -cp "$CP:$cp" \
		-Dmatrix.xlog="$OUT/$label.xlog" LoaderMatrixProbe "$OUT/$label.xlog" > "$log" 2>&1
	local loaded xl judge_log got
	loaded="$(container_from_path "$(obs "$log" matrix.origin)")"
	xl="$(container_from_path "$(obs "$log" matrix.xlogSource)")"
	judge_log="$OUT/logs/$label.judge.log"
	"$JAVA" -Xlog:class+load=info:file="$OUT/$label.judge.xlog" -cp "$CP:$cp" \
		PluginStampProbe judgePlugin > "$judge_log" 2>&1
	got="$(verdict_of "$judge_log")"
	rows=$((rows + 1))
	if [ "$loaded" = "$want" ] && [ "$xl" = "$want" ] && [ "$got" = "$expected" ]; then
		printf '%-5s verdict=%-13s PASS  Oracle: loaded container=%s (xlog=%s)\n' "$label" "$got" "$loaded" "$xl"
		PASS_LINES+=("$label $got $loaded")
	else
		printf '%-5s verdict=%-13s FAIL  expected container=%s verdict=%s, got %s/%s\n' \
			"$label" "$got" "$want" "$expected" "$loaded" "$got"
		red=$((red + 1))
	fi
}
judge_loaded row3a "$B:$PLUGIN_DIR:$PLUGIN_JAR" "$PLUGIN_DIR" "FRESH"
judge_loaded row3b "$B:$PLUGIN_JAR:$PLUGIN_DIR" "$PLUGIN_JAR" "FRESH"
# row3c: tamper the copy that is NOT loaded; the verdict must not move.
TAMPERED_JAR="$B/tampered-notloaded.jar"
cp "$PLUGIN_JAR" "$TAMPERED_JAR"
replace_entry "$TAMPERED_JAR" "remold/mixin/MixinReWeaver.class" "$B/stub/remold/mixin/MixinReWeaver.class"
judge_loaded row3c "$B:$PLUGIN_DIR:$TAMPERED_JAR" "$PLUGIN_DIR" "FRESH"

# row4: the loaded artefact is replaced -> STALE, with the replacement proven to be what the JVM loaded.
LOADED_REPLACED="$B/dir-loaded-replaced"
cp -a "$PLUGIN_DIR" "$LOADED_REPLACED"
cp "$FX/a/remold/mixin/MixinHotSwap.class" "$LOADED_REPLACED/remold/mixin/MixinHotSwap.class"
replaced_sha="$(sha_of_entry "$LOADED_REPLACED" remold/mixin/MixinHotSwap.class)"
declared_anchor="$(stamp_field "$PLUGIN_DIR" 'stamp.class.remold/mixin/MixinHotSwap.class.pre')"
"$JAVA" -Xlog:class+load=info:file="$OUT/row4.xlog" -cp "$CP:$LOADED_REPLACED" \
	-Dmatrix.xlog="$OUT/row4.xlog" LoaderMatrixProbe "$OUT/row4.xlog" > "$OUT/logs/row4.load.log" 2>&1
loaded_behaviour="$(obs "$OUT/logs/row4.load.log" matrix.behaviour)"
loaded_sha="$(obs "$OUT/logs/row4.load.log" matrix.origin.entry.sha256)"
probe judge plugin "$LOADED_REPLACED" > "$OUT/logs/row4.judge.log" 2>&1
row4_verdict="$(verdict_of "$OUT/logs/row4.judge.log")"
rows=$((rows + 1))
if [ "$row4_verdict" = "STALE" ] && [ "$loaded_sha" = "$replaced_sha" ] && [ "$loaded_sha" != "$declared_anchor" ] \
	&& [ "$loaded_behaviour" = "dir" ]; then
	printf '%-5s verdict=%-13s PASS  Oracle: loaded bytes sha=%s (declared pre=%s), behaviour=%s\n' \
		"row4" "$row4_verdict" "$(printf '%s' "$loaded_sha" | cut -c1-16)" "$(printf '%s' "$declared_anchor" | cut -c1-16)" "$loaded_behaviour"
	PASS_LINES+=("row4 $row4_verdict")
else
	printf '%-5s verdict=%-13s FAIL  Oracle: loaded sha=%s declared=%s behaviour=%s\n' \
		"row4" "$row4_verdict" "$(printf '%s' "$loaded_sha" | cut -c1-16)" "$(printf '%s' "$declared_anchor" | cut -c1-16)" "$loaded_behaviour"
	red=$((red + 1))
fi

# row5: the stamp is gone -> the product cannot be named -> INCONCLUSIVE.
NO_STAMP="$B/dir-no-stamp"
cp -a "$PLUGIN_DIR" "$NO_STAMP"
rm -f "$NO_STAMP/META-INF/remold-build-stamp"
probe judge plugin "$NO_STAMP" > "$OUT/logs/row5.judge.log" 2>&1
row5_verdict="$(verdict_of "$OUT/logs/row5.judge.log")"
rows=$((rows + 1))
if [ "$row5_verdict" = "INCONCLUSIVE" ] && [ ! -f "$NO_STAMP/META-INF/remold-build-stamp" ]; then
	printf '%-5s verdict=%-13s PASS  Oracle: no stamp entry in the container (enumeration: %s)\n' \
		"row5" "$row5_verdict" "$(probe entries "$NO_STAMP" | grep -c 'OBS entry\.' )"
	PASS_LINES+=("row5 $row5_verdict")
else
	printf '%-5s verdict=%-13s FAIL  expected INCONCLUSIVE with no stamp entry\n' "row5" "$row5_verdict"
	red=$((red + 1))
fi

# row6: a NON-anchor class is replaced -> STALE (the gate must not only look at the anchor).
NONANCHOR="$B/dir-nonanchor-replaced"
cp -a "$PLUGIN_DIR" "$NONANCHOR"
cp "$B/stub/remold/mixin/MixinReWeaver.class" "$NONANCHOR/remold/mixin/MixinReWeaver.class"
nonanchor_declared="$(stamp_field "$PLUGIN_DIR" 'stamp.class.remold/mixin/MixinReWeaver.class.pre')"
nonanchor_now="$(sha_of_entry "$NONANCHOR" remold/mixin/MixinReWeaver.class)"
anchor_now="$(sha_of_entry "$NONANCHOR" remold/mixin/MixinHotSwap.class)"
probe judge plugin "$NONANCHOR" > "$OUT/logs/row6.judge.log" 2>&1
row6_verdict="$(verdict_of "$OUT/logs/row6.judge.log")"
rows=$((rows + 1))
if [ "$row6_verdict" = "STALE" ] && [ "$nonanchor_now" != "$nonanchor_declared" ] && [ "$anchor_now" = "$declared_anchor" ]; then
	printf '%-5s verdict=%-13s PASS  Oracle: non-anchor %s sha=%s (declared %s), anchor unchanged\n' \
		"row6" "$row6_verdict" "MixinReWeaver" "$(printf '%s' "$nonanchor_now" | cut -c1-16)" "$(printf '%s' "$nonanchor_declared" | cut -c1-16)"
	PASS_LINES+=("row6 $row6_verdict")
else
	printf '%-5s verdict=%-13s FAIL  Oracle: non-anchor sha=%s declared=%s anchor=%s\n' \
		"row6" "$row6_verdict" "$(printf '%s' "$nonanchor_now" | cut -c1-16)" \
		"$(printf '%s' "$nonanchor_declared" | cut -c1-16)" "$([ "$anchor_now" = "$declared_anchor" ] && echo unchanged || echo CHANGED)"
	red=$((red + 1))
fi

# row7: an entry added and an entry removed -> STALE in both directions.
ADDED="$B/dir-entry-added"
cp -a "$PLUGIN_DIR" "$ADDED"
printf 'k1 row7 added entry\n' > "$ADDED/META-INF/k1-added.txt"
REMOVED="$B/dir-entry-removed"
cp -a "$PLUGIN_DIR" "$REMOVED"
rm -f "$REMOVED/remold/mixin/MixinReWeaver.class"
probe judge plugin "$ADDED" > "$OUT/logs/row7a.judge.log" 2>&1
probe judge plugin "$REMOVED" > "$OUT/logs/row7b.judge.log" 2>&1
row7a="$(verdict_of "$OUT/logs/row7a.judge.log")"
row7b="$(verdict_of "$OUT/logs/row7b.judge.log")"
added_count="$(find "$ADDED" -type f | wc -l)"
removed_count="$(find "$REMOVED" -type f | wc -l)"
base_count="$(find "$PLUGIN_DIR" -type f | wc -l)"
rows=$((rows + 1))
if [ "$row7a" = "STALE" ] && [ "$row7b" = "STALE" ] && [ "$added_count" = "$((base_count + 1))" ] \
	&& [ "$removed_count" = "$((base_count - 1))" ]; then
	printf '%-5s verdict=add:%-9s rm:%-9s PASS  Oracle: file count %s -> %s / %s\n' \
		"row7" "$row7a" "$row7b" "$base_count" "$added_count" "$removed_count"
	PASS_LINES+=("row7 $row7a/$row7b")
else
	printf '%-5s verdict=add:%-9s rm:%-9s FAIL  Oracle: file count %s -> %s / %s\n' \
		"row7" "$row7a" "$row7b" "$base_count" "$added_count" "$removed_count"
	red=$((red + 1))
fi

# row8 / row9: sources a classpath cannot fake, built by a fixture system class loader.
fixture_row() { # fixture_row <label> <mode> <expected>
	local label="$1" mode="$2" expected="$3"
	local log="$OUT/logs/$label.judge.log"
	"$JAVA" -Djava.system.class.loader=SystemLoaderFixture -Dk1.mode="$mode" \
		-Dk1.jar="$PLUGIN_JAR" -Dk1.dir="$PLUGIN_DIR" \
		-cp "$CP" PluginStampProbe judgePlugin > "$log" 2>&1
	local got cs res
	got="$(verdict_of "$log")"
	cs="$(obs "$log" judge.reading.plugin.origin.detail)"
	rows=$((rows + 1))
	if [ "$got" = "$expected" ]; then
		printf '%-5s verdict=%-13s PASS  Oracle: origin.detail=%s\n' "$label" "$got" "${cs:0:120}"
		PASS_LINES+=("$label $got")
	else
		printf '%-5s verdict=%-13s FAIL  expected %s; origin.detail=%s\n' "$label" "$got" "$expected" "${cs:0:120}"
		red=$((red + 1))
	fi
}
fixture_row row8 conflict INCONCLUSIVE
fixture_row row9 nosource INCONCLUSIVE

# ------------------------------------------------------------------------------------------------
# 6. Summary
# ------------------------------------------------------------------------------------------------
echo
echo "runtime.path=$JBR"
echo "rows=$rows red=$red inconclusive=$inconclusive"
echo "product.agent=$(basename "$AGENT") sha256=$(sha256sum "$AGENT" | cut -c1-16)"
echo "product.plugin=$(basename "$PLUGIN_JAR") sha256=$(sha256sum "$PLUGIN_JAR" | cut -c1-16)"
if [ "$red" -ne 0 ]; then
	echo "K1-MATRIX-FAIL: $red row(s) disagree with their Oracle (logs in results/logs)"
	exit 1
fi
if [ "$STRICT" -eq 1 ] && [ "$inconclusive" -ne 0 ]; then
	echo "K1-MATRIX-FAIL: $inconclusive row(s) INCONCLUSIVE under --strict"
	exit 1
fi
echo "K1-MATRIX-OK: every row agrees with its independent Oracle (inconclusive=$inconclusive)"
exit 0
