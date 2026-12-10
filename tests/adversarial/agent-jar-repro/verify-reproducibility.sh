#!/usr/bin/env bash
# Reproducibility gate for the shipped agent jar (`core/build/libs/remold-agent.jar`).
#
# What it does: on one HEAD, force N real builds of the two release tasks (`--rerun-tasks`, so an
# UP-TO-DATE / cache hit can never masquerade as a stable archive), copy each artefact out of the
# repository before the next round can overwrite it, then compare the archives entry by entry -
# whole-file sha256, entry names, entry order, decompressed content, compressed bytes and ZIP
# metadata. A build that produces the same bytes twice by not rebuilding is the one failure mode
# this script is built to exclude, hence `--rerun-tasks` instead of `--rerun`.
#
# Read-only with respect to the product: it builds, copies and reads; it edits no source and no
# build script.
#
# Usage: verify-reproducibility.sh <outdir> [rounds]
#   outdir   evidence directory OUTSIDE the repository (rounds are never overwritten)
#   rounds   number of forced rebuilds (default 3, may also come from $ROUNDS)
# Optional env:
#   BASELINE   path to a jar from a previous build to compare entry content against
#              (used to prove "content did not change", only timestamps/metadata did)
#   PRINT_TASK_PROPS  when non-empty, an init script prints the archive task's own
#              preserveFileTimestamps / reproducibleFileOrder on round 1, so the reading comes from
#              the task that actually writes remold-agent.jar rather than from grepping the build file.
#
# Exit 0 only when every round is byte-identical (and, with BASELINE set, entry content is unchanged).
#
# Evidence written into <outdir> (this is what the CI job uploads and the release record cites):
#   environment.txt       the fingerprint the readings are only comparable under
#   r*/agent.jar etc.     one copy per round, taken before the next round can overwrite it
#   comparison.txt        entry-by-entry comparison (compare_archives.py)
#   record.txt            validated SHA, per-round whole SHA-256, per-entry content hash set, ZIP
#                         timestamps, entry order, compression metadata (record.py)
#   entry-content.tsv     the canonical `sha256<TAB>entry` manifest of round 1
set -u
ROOT=$(cd "$(dirname "$0")/../../.." && pwd)
OUT=${1:?usage: verify-reproducibility.sh <outdir> [rounds]}
ROUNDS=${2:-${ROUNDS:-3}}
VERSION=$(sed -n 's/^remoldVersion=//p' "$ROOT/gradle.properties")
# Precise task outputs - no glob: the previous investigation lost a plugin control reading to
# `ls plugin-mixin*.jar` matching nothing, so the paths are spelled out and their absence is fatal.
AGENT_JAR="$ROOT/core/build/libs/remold-agent.jar"
PLUGIN_JAR="$ROOT/plugin-mixin/build/libs/remold-plugin-mixin-${VERSION}.jar"
HERE=$(cd "$(dirname "$0")" && pwd)

mkdir -p "$OUT" || exit 2
cd "$ROOT" || exit 2

# One environment fingerprint for the whole run: the readings are only comparable if these hold.
{
	echo "git.head=$(git rev-parse HEAD)"
	echo "git.branch=$(git rev-parse --abbrev-ref HEAD)"
	echo "git.dirty_files=$(git status --porcelain | wc -l)"
	echo "build.version=${VERSION}"
	echo "java.vendor=$(java -XshowSettings:properties -version 2>&1 | sed -n 's/.*java.vendor = //p')"
	echo "java.version=$(java -XshowSettings:properties -version 2>&1 | sed -n 's/.*java.version = //p')"
	echo "java.vm.version=$(java -XshowSettings:properties -version 2>&1 | sed -n 's/.*java.vm.version = //p')"
	echo "java.home=$JAVA_HOME"
	echo "gradle=$("$ROOT/gradlew" --version 2>/dev/null | sed -n 's/^Gradle //p')"
	echo "os=$(uname -srsm)"
	echo "locale.LANG=${LANG:-unset} LC_ALL=${LC_ALL:-unset} TZ=${TZ:-unset}"
	echo "tasks=:core:shadowJar :plugin-mixin:jar --rerun-tasks --no-build-cache"
	echo "agent.jar=$AGENT_JAR"
	echo "plugin.jar=$PLUGIN_JAR"
	echo "rounds=$ROUNDS"
	echo "started=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
} > "$OUT/environment.txt"

INIT_SCRIPT=""
if [ -n "${PRINT_TASK_PROPS:-}" ]; then
	INIT_SCRIPT="$OUT/print-archive-props.gradle"
	cat > "$INIT_SCRIPT" <<'GRADLE'
// Reads the properties off the task that actually produces remold-agent.jar, instead of trusting
// whatever the build file appears to say. Added from an init script so the repository is untouched.
gradle.projectsEvaluated {
	def shadow = gradle.rootProject.project(':core').tasks.named('shadowJar')
	shadow.configure { t ->
		t.doFirst {
			println "TASK-PROPS task=:core:shadowJar preserveFileTimestamps=${t.preserveFileTimestamps}"
			println "TASK-PROPS task=:core:shadowJar reproducibleFileOrder=${t.reproducibleFileOrder}"
			println "TASK-PROPS task=:core:shadowJar archiveFile=${t.archiveFile.get().asFile}"
		}
	}
}
GRADLE
fi

fail=0
for _ in $(seq 1 "$ROUNDS"); do
	r="r$(( $(ls -d "$OUT"/r[0-9]* 2>/dev/null | wc -l) + 1 ))"
	mkdir -p "$OUT/$r"
	# --no-build-cache as well as --rerun-tasks: a build-cache hit would hand back a previously
	# built jar, and three cache restores of the same entry look exactly like three identical builds.
	args=(:core:shadowJar :plugin-mixin:jar --rerun-tasks --no-build-cache --console=plain -q)
	[ -n "$INIT_SCRIPT" ] && args+=(--init-script "$INIT_SCRIPT")
	"$ROOT/gradlew" "${args[@]}" > "$OUT/$r/build.log" 2>&1
	rc=$?
	echo "gradle_rc=$rc" > "$OUT/$r/rc.txt"
	if [ "$rc" -ne 0 ]; then
		echo "FAIL round $r: build failed (rc=$rc); see $OUT/$r/build.log"
		tail -5 "$OUT/$r/build.log"
		exit 2
	fi
	for pair in "agent:$AGENT_JAR" "plugin:$PLUGIN_JAR"; do
		name=${pair%%:*}
		src=${pair#*:}
		if [ ! -f "$src" ]; then
			echo "FAIL round $r: expected task output missing: $src"
			exit 2
		fi
		cp "$src" "$OUT/$r/$name.jar" || exit 2
	done
	# The agent product must contain the class the release manifest names, otherwise "stable bytes"
	# could be a reading about a sources jar that never shipped the agent.
	unzip -l "$OUT/$r/agent.jar" remold/AgentBootstrap.class > "$OUT/$r/contains-agent-class.txt" 2>&1
	{
		echo "round=$r finished=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
		sha256sum "$OUT/$r/agent.jar" | sed 's# .*# agent.jar#'
		sha256sum "$OUT/$r/plugin.jar" | sed 's# .*# plugin.jar#'
		unzip -l "$OUT/$r/agent.jar" | tail -1
		grep -E 'TASK-PROPS' "$OUT/$r/build.log"
	} > "$OUT/$r/facts.txt"
	grep -q 'remold/AgentBootstrap.class' "$OUT/$r/contains-agent-class.txt" \
		|| { echo "FAIL round $r: agent.jar does not contain remold/AgentBootstrap.class"; exit 2; }
	echo "round $r: $(sed -n 's/^\([0-9a-f]\{64\}\) agent.jar/\1/p' "$OUT/$r/facts.txt")"
done

mapfile -t ROUND_DIRS < <(ls -d "$OUT"/r[0-9]* 2>/dev/null | sort -V)
[ "${#ROUND_DIRS[@]}" -ge 2 ] || { echo "FAIL: need at least 2 rounds to compare"; exit 2; }

baseline_args=()
[ -n "${BASELINE:-}" ] && baseline_args=(--baseline "$BASELINE")

python3 "$HERE/compare_archives.py" --dirs "${ROUND_DIRS[@]}" "${baseline_args[@]}" | tee "$OUT/comparison.txt"
rc=${PIPESTATUS[0]}
echo "comparison_rc=$rc" >> "$OUT/facts.txt"
[ "$rc" -eq 0 ] || fail=1

# The record is the part that outlives the run: validated commit, per-round whole-archive SHA-256,
# per-entry content hashes (written to entry-content.tsv), distinct ZIP timestamps, entry order and
# compression metadata. It re-derives the same verdict from the archives, so it cannot claim a
# stability the bytes do not support; a non-zero exit here is a failure, not a note.
python3 "$HERE/record.py" --dirs "${ROUND_DIRS[@]}" \
	--sha "$(git rev-parse HEAD)" \
	--entries "$OUT/entry-content.tsv" | tee "$OUT/record.txt"
record_rc=${PIPESTATUS[0]}
echo "record_rc=$record_rc" >> "$OUT/facts.txt"
if [ "$record_rc" -eq 1 ]; then
	fail=1
elif [ "$record_rc" -ne 0 ]; then
	echo "FAIL: could not record the readings (record.py rc=$record_rc); the evidence cannot be produced"
	exit 2
fi
exit "$fail"
