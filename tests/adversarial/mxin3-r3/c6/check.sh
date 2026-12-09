#!/usr/bin/env bash
# C6: three hosts in one flush, order taken from the flush's own per-target execution line.
#   exit 0  the four scenarios hold (order follows the declared trigger order, dedup keeps first appearance)
#   exit 1  an assertion failed
#   exit 5  the harness could not produce the reading (kept for the case where the product stops processing)
set -u
REPO_ROOT="$(cd "$(dirname "$0")/../../../.." && pwd)"
C6="$(cd "$(dirname "$0")" && pwd)"
B="${C6_TMP:-/tmp/c6run}"

AGENT="$REPO_ROOT/core/build/libs/remold-agent.jar"
# The glob also matches the -sources jar, and lexicographically "…-sources.jar" sorts before "….jar":
# picking the first match silently put the sources jar on the classpath and the probe died with
# ClassNotFoundException for the very class it means to drive. Prefer the binary jar explicitly, and
# fail closed on the harness rather than turning this into an assertion failure.
PLUGIN=$(ls "$REPO_ROOT"/plugin-mixin/build/libs/remold-plugin-mixin-*.jar 2>/dev/null | grep -v -- '-sources' | head -1)
[ -f "$AGENT" ] || { echo "NOT_BUILT: $AGENT (run :core:shadowJar first)"; exit 5; }
[ -n "$PLUGIN" ] || { echo "NOT_BUILT: plugin-mixin jar (run :plugin-mixin:jar first)"; exit 5; }
if ! unzip -l "$PLUGIN" 2>/dev/null | grep -q 'remold/mixin/MixinHotSwap.class'; then
	echo "NOT_BUILT: $PLUGIN does not carry remold/mixin/MixinHotSwap.class (harness problem, not an assertion)"
	exit 5
fi

deps() {
	find "$HOME/.gradle/caches" -name "$1" 2>/dev/null | grep -v sources | head -1
}
CP="$AGENT:$PLUGIN"
for p in 'asm-9*.jar' 'asm-tree-9*.jar' 'asm-commons-9*.jar' 'asm-util-9*.jar' 'asm-analysis-9*.jar' \
         'mixin-0.8.5.jar' 'guava-32*.jar' 'gson-2*.jar' 'log4j-api-2*.jar' 'log4j-core-2*.jar' 'jopt-simple-5*.jar'; do
	j=$(deps "$p")
	[ -n "$j" ] && CP="$CP:$j"
done

mkdir -p "$B/classes"
JAVAC=/opt/idea/jbr/bin/javac
JAVA=/opt/idea/jbr/bin/java
"$JAVAC" -nowarn -d "$B/classes" -cp "$CP" "$C6"/src/c6/*.java || { echo "ASSERTION FAILED: fixture does not compile"; exit 1; }

declare -a SPECS=("c6.HostA,c6.HostB,c6.HostQ" "c6.HostQ,c6.HostB,c6.HostA" "c6.HostB,c6.HostA,c6.HostQ" "c6.HostA,c6.HostB,c6.HostA,c6.HostQ")
declare -a EXPECT=("c6.HostA,c6.HostB,c6.HostQ" "c6.HostQ,c6.HostB,c6.HostA" "c6.HostB,c6.HostA,c6.HostQ" "c6.HostA,c6.HostB,c6.HostQ")

fail=0
for i in "${!SPECS[@]}"; do
	spec="${SPECS[$i]}"
	want="${EXPECT[$i]}"
	log="$B/scenario-$((i + 1)).log"
	"$JAVA" -javaagent:"$AGENT" -cp "$CP:$B/classes" c6.FlushOrderProbe "$spec" > "$log" 2>&1
	rc=$?
	got=$({ grep -oE '\[Mixin\] Target class [^ ]+ re-woven' "$log" || true; } | sed -E 's/.*Target class ([^ ]+) .*/\1/' | paste -sd, -)
	declared=$({ grep -m1 '^OBS declared.order=' "$log" || true; } | cut -d= -f2)
	jvm=$({ grep -m1 '^OBS observed.count = ' "$log" || true; } | awk -F'= ' '{print $2}')
	echo "scenario $((i + 1)): declared=$declared processed=$got expected=$want jvmCallbacks=${jvm:-?} probe_exit=$rc"
	if [ "$got" != "$want" ]; then
		echo "ASSERTION FAILED: scenario $((i + 1)) processed order '$got' != expected '$want'"
		fail=1
	fi
	if [ "$rc" -ne 0 ]; then
		echo "ASSERTION FAILED: scenario $((i + 1)) probe exited $rc"
		fail=1
	fi
done

echo "note: jvmCallbacks is the JVMTI class-file-load hook count; it is 0 here because the product's redefine is a"
echo "  byte-level no-op for a target whose bytes did not change ('runtime bytecode equals the baseline'), so no"
echo "  redefinition event is emitted. The order reading therefore comes from the flush's own per-target execution"
echo "  line, which is the order the batch snapshot was iterated - not a read of the pending set."

[ "$fail" -eq 0 ] || exit 1
echo "C6 ORDER HOLDS: order follows the declared trigger order in all four scenarios; dedup keeps first appearance."
exit 0
