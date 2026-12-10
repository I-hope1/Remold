#!/usr/bin/env bash
# Build the agent jar three times on the same HEAD and copy each result out, never overwriting a previous round.
# Read-only with respect to the build: no product edits, no Gradle changes, default flags only.
set -u
ROOT=$(cd "$(dirname "$0")/../../.." && pwd)
OUT=${1:-/tmp/jarrepro}
JAVA_HOME=${JAVA_HOME:-/home/ubuntu/.jdks/temurin-25.0.5}
export JAVA_HOME GRADLE_USER_HOME=${GRADLE_USER_HOME:-/home/ubuntu/.gradle}
mkdir -p "$OUT"
cd "$ROOT" || exit 1
for r in r1 r2 r3; do
  mkdir -p "$OUT/$r"
  ./gradlew :core:shadowJar :plugin-mixin:jar --rerun-tasks --console=plain -q > "$OUT/$r/gradle.log" 2>&1
  echo "gradle_rc=$? round=$r" > "$OUT/$r/rc.txt"
  # precise task paths: the shadow jar of core, and the plugin jar; verify the agent class is inside
  agent="$ROOT/core/build/libs"; plug="$ROOT/plugin-mixin/build/libs"
  ajar=$(ls "$agent"/remold-agent*.jar 2>/dev/null | grep -v sources | head -1)
  pjar=$(ls "$plug"/plugin-mixin*.jar 2>/dev/null | grep -v sources | head -1)
  [ -n "$ajar" ] && cp "$ajar" "$OUT/$r/agent.jar"
  [ -n "$pjar" ] && cp "$pjar" "$OUT/$r/plugin.jar"
  { echo "agent_path=$ajar"; echo "plugin_path=$pjar"
    sha256sum "$OUT/$r/agent.jar" "$OUT/$r/plugin.jar" 2>/dev/null
    unzip -l "$OUT/$r/agent.jar" 2>/dev/null | grep -c 'class' ; } > "$OUT/$r/facts.txt"
  echo "== round $r"; grep -E 'agent_path|^[0-9a-f]{64}' "$OUT/$r/facts.txt"
done
