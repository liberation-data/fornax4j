#!/usr/bin/env bash
# Tests release-deps.sh fetch's tries on a scratch tree, with stand-ins for both gradlews, mvn and sleep, and no
# network: a try that fails then one that passes, giving up with no wait the budget can't follow, the waits' doubling
# to their cap, a try that hangs stopped by its own limit, and a dependency verification failure, never tried again. Then key's week and prefixes, and match's naming of
# what a release restored.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
real_sleep=$(command -v sleep)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
t=$d/tree
mkdir -p "$t/.github/scripts" "$t/samples/hello-fornax" "$d/bin" "$d/runner"
cp "$here/release-deps.sh" "$here/verification-hint.sh" "$t/.github/scripts/"

# fails until its try $d/pass (with a line of what a throttle answers), passes from it; hangs when $d/hang exists, and
# fails as Gradle does on a checksum when $d/verify does
cat > "$t/gradlew" <<EOF
#!/bin/sh
n=\$(( \$(cat "$d/tries" 2> /dev/null || echo 0) + 1 )); echo "\$n" > "$d/tries"; echo "\$*" >> "$d/args"
if [ -e "$d/hang" ]; then echo \$\$ > "$d/hung"; exec "$real_sleep" 300; fi
if [ -e "$d/verify" ]; then
  echo "Dependency verification failed for configuration ':fornax-core:compileClasspath'"
  echo "One artifact failed verification: xz-1.12.jar (org.tukaani:xz:1.12) from repository MavenRepo"; exit 1
fi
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
  rm -f "$d/tries" "$d/args" "$d/sleeps" "$d/hang" "$d/hung" "$d/verify"; rm -rf "$d/runner/m2"; : > "$d/sleeps"
  echo "$3" > "$d/pass"
  [ "$3" != hang ] || touch "$d/hang"
  [ "$3" != verify ] || touch "$d/verify"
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

# natives built here (natives.central=false): a directory for each platform natives.properties lists, Windows' too
# (#121), named as native/build.sh names it (arm64 on macOS)
mkdir -p "$t/native"
echo 'platforms=linux-x86_64-vulkan,macos-aarch64-metal,windows-x86_64-vulkan,windows-x86_64-cpu' > "$t/native/natives.properties"
rm -rf "$t/build"; echo 1 > "$d/pass"; rm -f "$d/tries"
(PATH="$d/bin:$PATH" RUNNER_TEMP=$d/runner VERSION=1.2.3 RESOLVE=org.apache.maven.plugins:maven-dependency-plugin:3.8.1:resolve \
  NAT=-Pfornax.natives.central=false ORT=-Pfornax.onnxruntime.central=true FF=-Pfornax.ffmpeg.central=true \
  "$t/.github/scripts/release-deps.sh" fetch > /dev/null 2>&1) || { echo "FAILED: the fetch with natives built here"; fail=1; }
dirs=$(cd "$t/build/native" 2> /dev/null && LC_ALL=C ls | tr '\n' ' ')
[ "$dirs" = "linux-x86_64-vulkan macos-arm64-metal windows-x86_64-cpu windows-x86_64-vulkan " ] \
  && echo "ok: a directory for each platform listed" || { echo "FAILED: the platforms' directories: '$dirs'"; fail=1; }
rm -rf "$t/build" "$t/native"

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

# a verification failure: one try, no wait, verification-hint.sh's hint, with all the budget left
run "a verification failure" 100000 verify 1 "Try 1 failed dependency verification: not tried again" 1 ""
grep -q '^::error title=Dependency verification::.*scripts/update-verification-metadata.sh' <<< "$out" \
    || { echo "FAILED: a verification failure gets the hint: $out"; fail=1; }

# key: the week given, the release's prefixes each a prefix of the key, newest-first order; a bad week refused
keyed() { NAT=-Pfornax.natives.central=true ORT=-Pfornax.onnxruntime.central=false FF=-Pfornax.ffmpeg.central=true \
  RELEASE_DEPS_WEEK=$1 "$t/.github/scripts/release-deps.sh" key; }
out=$(keyed 2026w52)
key=$(sed -n 's/^key=//p' <<< "$out"); files=$(sed -n 's/^files=//p' <<< "$out"); prefix=$(sed -n 's/^prefix=//p' <<< "$out")
if [[ $key =~ ^release-deps-tft-[0-9a-f]{64}-2026w52$ ]] && [ "$files" = "${key%2026w52}" ] \
    && [ "$prefix" = release-deps-tft- ] && [ "$(wc -l <<< "$out")" = 3 ]; then
  echo "ok: the key and its prefixes"
else
  echo "FAILED: the key and its prefixes: $out"; fail=1
fi
[ "$(keyed 2027w01 | sed -n 's/^key=//p')" = "${files}2027w01" ] || { echo "FAILED: another week, the same files"; fail=1; }
for week in 2026W52 2026w5 26w52 '2026w52 x'; do
  if keyed "$week" > /dev/null 2>&1; then echo "FAILED: a bad week taken: '$week'"; fail=1; fi
done

# match: each kind of restore, in the notice and the step summary; a matched key not of the key's form isn't shown
other=$(printf '%064d' 0)
matches() {   # matches <name> <matched key> <expected text>
  local got summary=$d/summary
  : > "$summary"
  got=$(GITHUB_STEP_SUMMARY=$summary "$t/.github/scripts/release-deps.sh" match "$key" "$2" 2>&1) || true
  if [[ $got == "::notice title=Warm cache::Restored $3 (wanted $key)" ]] && grep -qF "restored: $3 (wanted" "$summary"; then
    echo "ok: match: $1"
  else
    echo "FAILED: match: $1: '$got'; summary: $(cat "$summary")"; fail=1
  fi
}
matches exact "$key" "exact: $key"
matches "an older week" "${files}2026w51" "the same files and flags from week 2026w51: ${files}2026w51"
matches "the same flags" "release-deps-tft-$other-2026w52" "the same flags, other files: release-deps-tft-$other-2026w52"
matches any "release-deps-ttt-$other-2026w50" "any, other flags: release-deps-ttt-$other-2026w50"
matches none "" "none: the fetch starts cold"
matches "an unrecognised key" "release-deps-tft-$other::error::x" "an unrecognised key: not shown"
if "$t/.github/scripts/release-deps.sh" match "not-a-key" "" > /dev/null 2>&1; then echo "FAILED: match took a bad key"; fail=1; fi
exit $fail
