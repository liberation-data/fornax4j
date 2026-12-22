#!/usr/bin/env bash
# update-verification-metadata.sh on a scratch tree, with stand-ins for gradlew and on-central.sh, and no network: a run
# that rewrites the components and keeps the configuration, with the release's combinations Central decides and the
# platform directories it made removed; then a run that fails part-way, one stopped by a signal, one where it couldn't
# tell what Central has, and ones with no version or platform to ask about, each leaving the file as it was.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
t=$d/tree
mkdir -p "$t/scripts" "$t/gradle" "$t/native/onnxruntime" "$t/native/ffmpeg"
cp "$here/update-verification-metadata.sh" "$t/scripts/"
echo "version=1.2.3-SNAPSHOT" > "$t/gradle.properties"
printf 'platforms=linux-x86_64-vulkan,macos-aarch64-metal\nartifact.version=0.4.7\n' > "$t/native/natives.properties"
printf 'platforms=linux-x86_64,macos-aarch64\nartifact.version=1.29.0-1\n' > "$t/native/onnxruntime/onnxruntime.properties"
printf 'platforms=linux-x86_64\nartifact.version=9.1-1\n' > "$t/native/ffmpeg/ffmpeg.properties"
cat > "$d/before.xml" <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<verification-metadata>
   <configuration>
      <trusted-artifacts>
         <trust file=".*-sources[.]jar" regex="true" reason="kept"/>
      </trusted-artifacts>
   </configuration>
   <components>
      <component group="old" name="gone" version="1"/>
   </components>
</verification-metadata>
EOF

# Merges a component into the file as Gradle would, and logs its flags and the platform directories there; fails on
# try $d/fail-on, and on try $d/term-on signals the script, as a Ctrl-C would
cat > "$t/gradlew" <<EOF
#!/bin/sh
n=\$(( \$(cat "$d/tries" 2> /dev/null || echo 0) + 1 )); echo "\$n" > "$d/tries"
echo "\$* dirs:\$(cd build 2> /dev/null && find . -mindepth 2 -type d | sort | tr '\n' ' ')" >> "$d/args"
[ "\$n" != "\$(cat "$d/fail-on" 2> /dev/null)" ] || exit 1
[ "\$n" != "\$(cat "$d/term-on" 2> /dev/null)" ] || { kill -TERM "\$PPID"; exit 0; }
sed -i.bak "s|</components>|      <component group=\"new\" name=\"try\$n\"/>\\\\
   </components>|" gradle/verification-metadata.xml; rm -f gradle/verification-metadata.xml.bak
EOF
# on-central.sh's answers: 0 for the artifacts named in $d/there, 1 for the rest; 2 for all when $d/throttled exists
cat > "$d/on-central" <<EOF
#!/bin/sh
echo "\$*" >> "$d/asked"
[ -e "$d/throttled" ] && exit 2
grep -qx "\$2" "$d/there"
EOF
chmod +x "$t/gradlew" "$d/on-central"

fail=0
run() {   # run <expected exit>: the script on a fresh file and tree
  rm -rf "$t/build" "$d/tries" "$d/args" "$d/asked"
  cp "$d/before.xml" "$t/gradle/verification-metadata.xml"
  local rc=0
  out=$(ON_CENTRAL=$d/on-central "$t/scripts/update-verification-metadata.sh" 2>&1) || rc=$?
  [ "$rc" = "$1" ] || { echo "FAILED: exit $rc, not $1: $out"; fail=1; }
}
unchanged() {   # <name>
  cmp -s "$d/before.xml" "$t/gradle/verification-metadata.xml" || { echo "FAILED: $1 changed the file"; fail=1; }
  [ ! -e "$t/build" ] || { echo "FAILED: $1 left build/: $(find "$t/build")"; fail=1; }
}

# Central has the engines' and ffmpeg's jars, not ONNX Runtime's: the root build, then four release combinations
printf 'fornax-natives-linux-x86_64-vulkan\nfornax-ffmpeg-linux-x86_64\n' > "$d/there"
: > "$d/fail-on"; : > "$d/term-on"
run 0
[ "$(cat "$d/tries")" = 5 ] || { echo "FAILED: $(cat "$d/tries") Gradle runs, not 5: $(cat "$d/args")"; fail=1; }
grep -q 'reason="kept"' "$t/gradle/verification-metadata.xml" || { echo "FAILED: the configuration went"; fail=1; }
grep -q 'name="gone"' "$t/gradle/verification-metadata.xml" && { echo "FAILED: a component nothing resolves stayed"; fail=1; }
for n in 1 2 3 4 5; do
  grep -q "name=\"try$n\"" "$t/gradle/verification-metadata.xml" || { echo "FAILED: run $n's component is missing"; fail=1; }
done
head -1 "$d/args" | grep -q -- '--refresh-dependencies .*--write-verification-metadata sha256 .*publishToMavenLocal -Dmaven.repo.local=[^ ]* dirs:./native/linux-x86_64-vulkan $' \
  || { echo "FAILED: the root build: $(head -1 "$d/args")"; fail=1; }
grep -q -- '-Pversion=1.2.3 -Pfornax.natives.central=true -Pfornax.onnxruntime.central=false -Pfornax.ffmpeg.central=true resolveDependencies spotlessCheck dirs:./onnxruntime/linux-x86_64 ./onnxruntime/macos-aarch64 $' "$d/args" \
  || { echo "FAILED: no release run that builds only ONNX Runtime: $(cat "$d/args")"; fail=1; }
grep -q -- '-Pfornax.natives.central=false -Pfornax.onnxruntime.central=false -Pfornax.ffmpeg.central=false resolveDependencies spotlessCheck dirs:./ffmpeg/linux-x86_64 ./native/linux-x86_64-vulkan ./native/macos-arm64-metal ./onnxruntime/linux-x86_64 ./onnxruntime/macos-aarch64 $' "$d/args" \
  || { echo "FAILED: no release run that builds them all: $(cat "$d/args")"; fail=1; }
[ ! -e "$t/build" ] || { echo "FAILED: left build/: $(find "$t/build")"; fail=1; }
grep -q 'Wrote gradle/verification-metadata.xml (5 components)' <<< "$out" || { echo "FAILED: no count: $out"; fail=1; }
want='org.fornax4j fornax-natives-linux-x86_64-vulkan 0.4.7 pom
org.fornax4j fornax-onnxruntime-linux-x86_64 1.29.0-1 pom
org.fornax4j fornax-ffmpeg-linux-x86_64 9.1-1 pom'
[ "$(cat "$d/asked")" = "$want" ] || { echo "FAILED: Central asked, not once for each natives' first platform: $(cat "$d/asked")"; fail=1; }

# A machine that built the natives keeps its own directory
cp "$d/before.xml" "$t/gradle/verification-metadata.xml"
mkdir -p "$t/build/native/linux-x86_64-vulkan" && touch "$t/build/native/linux-x86_64-vulkan/libllama.so"
rm -f "$d/tries"; ON_CENTRAL=$d/on-central "$t/scripts/update-verification-metadata.sh" > /dev/null 2>&1 \
  || { echo "FAILED: a run with natives built"; fail=1; }
[ -e "$t/build/native/linux-x86_64-vulkan/libllama.so" ] || { echo "FAILED: the built natives went"; fail=1; }

# Part-way, by a failure or a signal: the file as it was, the directories gone
echo 3 > "$d/fail-on"; run 1; unchanged "a failed run"
grep -q 'is left as it was' <<< "$out" || { echo "FAILED: no word of the restore: $out"; fail=1; }
: > "$d/fail-on"; echo 2 > "$d/term-on"; run 143; unchanged "a signalled run"
: > "$d/term-on"

# Couldn't tell what Central has: fails, rather than leave the release's Central combinations out of the file
touch "$d/throttled"; run 1; unchanged "a run that couldn't ask Central"
grep -q "couldn't tell" <<< "$out" || { echo "FAILED: no word of Central: $out"; fail=1; }
[ "$(wc -l < "$d/asked")" = 1 ] && [ ! -e "$d/tries" ] || { echo "FAILED: asked on, or ran Gradle, after Central couldn't tell"; fail=1; }
rm -f "$d/throttled"
# A properties file with no artifact.version (or no platforms) to ask about: fails, rather than call it not on Central
cp "$t/native/ffmpeg/ffmpeg.properties" "$d/ffmpeg.properties"
echo 'platforms=linux-x86_64' > "$t/native/ffmpeg/ffmpeg.properties"; run 1; unchanged "a run with no artifact.version"
grep -q 'has no artifact.version' <<< "$out" || { echo "FAILED: no word of the version: $out"; fail=1; }
printf 'artifact.version=9.1-1\n' > "$t/native/ffmpeg/ffmpeg.properties"; run 1; unchanged "a run with no platforms"
[ ! -e "$d/tries" ] || { echo "FAILED: ran Gradle with nothing to ask Central"; fail=1; }
cp "$d/ffmpeg.properties" "$t/native/ffmpeg/ffmpeg.properties"

[ "$fail" = 0 ] && echo "update-verification-metadata-test.sh: all passed"
exit "$fail"
