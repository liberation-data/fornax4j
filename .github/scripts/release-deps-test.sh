#!/usr/bin/env bash
# Tests release-deps.sh fetch's tries on a scratch tree, with stand-ins for both gradlews, mvn and sleep, and no
# network: a try that fails then one that passes, giving up with no wait the budget can't follow, the waits' doubling
# to their cap, and a try that hangs stopped by its own limit.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
real_sleep=$(command -v sleep)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
t=$d/tree
mkdir -p "$t/.github/scripts" "$t/samples/hello-fornax" "$d/bin" "$d/runner"
cp "$here/release-deps.sh" "$t/.github/scripts/"

# fails until its try $d/pass (with a line of what a throttle answers), passes from it; hangs when $d/hang exists
cat > "$t/gradlew" <<EOF
#!/bin/sh
n=\$(( \$(cat "$d/tries" 2> /dev/null || echo 0) + 1 )); echo "\$n" > "$d/tries"; echo "\$*" >> "$d/args"
if [ -e "$d/hang" ]; then echo \$\$ > "$d/hung"; exec "$real_sleep" 300; fi
[ "\$n" -ge "\$(cat "$d/pass")" ] || { echo "Could not GET 'https://repo.example/a.pom'. Received status code 429"; exit 1; }
echo "BUILD SUCCESSFUL"
EOF
printf '#!/bin/sh\necho "sample $*" >> "%s/args"\n' "$d" > "$t/samples/hello-fornax/gradlew"
# Maven's fetch: the release's own files, which the fetch deletes after, and another's, which it keeps
cat > "$d/bin/mvn" <<EOF
#!/bin/sh
echo "mvn \$*" >> "$d/args"
mkdir -p "$d/runner/m2/org/fornax4j/fornax-bom" "$d/runner/m2/org/other"
EOF
# the waits, logged and not waited
printf '#!/bin/sh\necho "$1" >> "%s/sleeps"\n' "$d" > "$d/bin/sleep"
chmod +x "$t/gradlew" "$t/samples/hello-fornax/gradlew" "$d/bin/mvn" "$d/bin/sleep"

fail=0
run() {   # run <name> <budget> <passes on try> <expected exit> <expected text> <expected tries> <expected waits>
  rm -f "$d/tries" "$d/args" "$d/sleeps" "$d/hang" "$d/hung"; rm -rf "$d/runner/m2"; : > "$d/sleeps"
  echo "$3" > "$d/pass"
  [ "$3" != hang ] || touch "$d/hang"
  local rc=0 waits
  out=$(PATH="$d/bin:$PATH" RUNNER_TEMP=$d/runner RELEASE_DEPS_BUDGET=$2 VERSION=1.2.3 \
        RESOLVE=org.apache.maven.plugins:maven-dependency-plugin:3.8.1:resolve NAT=-Pfornax.natives.central=true \
        ORT=-Pfornax.onnxruntime.central=true FF=-Pfornax.ffmpeg.central=true \
        "$t/.github/scripts/release-deps.sh" fetch 2>&1) || rc=$?
  waits=$(tr '\n' ' ' < "$d/sleeps")
  if [ "$rc" = "$4" ] && grep -q "$5" <<< "$out" && [ "$(cat "$d/tries")" = "$6" ] && [ "$waits" = "$7" ]; then
    echo "ok: $1"
  else
    echo "FAILED: $1 (exit $rc, wanted $4 and \"$5\"; tries $(cat "$d/tries"), wanted $6; waits '$waits', wanted '$7')"
    echo "$out"; fail=1
  fi
}

run "passes on try 3" 100000 3 0 "Fetched on try 3" 3 "60 120 "
grep -qx -- "--no-daemon -Pversion=1.2.3 -Pfornax.natives.central=true -Pfornax.onnxruntime.central=true -Pfornax.ffmpeg.central=true --info resolveDependencies spotlessCheck" "$d/args" \
    || { echo "FAILED: gradlew's arguments: $(cat "$d/args")"; fail=1; }
# and, after the try that passes, the sample's own wrapper and Maven, into the runner's repository
[ "$(grep -v -- -Pversion= "$d/args")" = "sample --no-daemon --info -p samples/hello-fornax help
mvn -B -ntp -f samples/hello-fornax/pom.xml org.apache.maven.plugins:maven-dependency-plugin:3.8.1:resolve-plugins -Dmaven.repo.local=$d/runner/m2" ] \
    || { echo "FAILED: the sample's and Maven's fetches: $(cat "$d/args")"; fail=1; }
[ ! -e "$d/runner/m2/org/fornax4j" ] && [ -d "$d/runner/m2/org/other" ] \
    || { echo "FAILED: the release's own Maven files, deleted, and only those"; fail=1; }
grep -q "status code 429" <<< "$out" || { echo "FAILED: a failed try shows what the servers answered"; fail=1; }

run "passes on try 1" 100000 1 0 "Fetched on try 1" 1 ""

# 200 s: waits of 60 and 120 leave a minute for a try after them; 240 wouldn't, so try 3 is the last, with no wait
run "gives up when no try fits" 200 99 1 "couldn't fetch the release's dependencies in 3 tries" 3 "60 120 "

# fast failures with all the time in the world: the waits double to 480, and eight tries is the most
run "the waits" 100000 99 1 "in 8 tries" 8 "60 120 240 480 480 480 480 "

# a try that hangs is stopped at what is left of the budget (2 s here, at most 8 minutes), and its processes with it
start=$SECONDS
run "a hung try" 2 hang 1 "Try 1 was stopped after 2 s" 1 ""
(( SECONDS - start < 20 )) || { echo "FAILED: a hung try took $((SECONDS - start)) s to stop"; fail=1; }
if [ -s "$d/hung" ] && kill -0 "$(cat "$d/hung")" 2> /dev/null; then
  echo "FAILED: the hung try's process outlived its stop"; kill "$(cat "$d/hung")"; fail=1
fi
exit $fail
