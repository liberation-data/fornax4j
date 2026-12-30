#!/usr/bin/env bash
# update-verification-metadata.sh on a scratch tree, with a stand-in for gradlew and no network: the root build, then
# the release's fetch with every natives jar built here and with the combination this tree's pins choose; a Gradle home
# of its own, cold, with the distribution copied in and the caller's left alone; the platform directories it made, and
# those settings.gradle makes for them, removed; then a run that fails part-way, one stopped by a signal, and ones with
# no version or platforms, each leaving the file as it was.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
t=$d/tree
mkdir -p "$t/scripts" "$t/gradle/wrapper" "$t/native/onnxruntime" "$t/native/ffmpeg"
cp "$here/update-verification-metadata.sh" "$t/scripts/"
echo "version=1.2.3-SNAPSHOT" > "$t/gradle.properties"
echo 'distributionUrl=https\://services.gradle.org/distributions/gradle-9.1.0-bin.zip' > "$t/gradle/wrapper/gradle-wrapper.properties"
# the caller's Gradle home: its distribution, which the script copies in, and a gradle.properties it must not read
caller=$d/caller-home
mkdir -p "$caller/wrapper/dists/gradle-9.1.0-bin" && echo dist > "$caller/wrapper/dists/gradle-9.1.0-bin/marker"
echo 'fornax.onnxruntime.source=microsoft' > "$caller/gradle.properties"
caller_before=$(cd "$caller" && find . | sort)
# props <natives pinned> <onnxruntime pinned> <ffmpeg pinned>: the three properties files, pinned (artifact.sha256
# lines) or not; the engines' platforms are $NPLATFORMS when set
props() {
  printf 'platforms=%s\nartifact.version=0.4.7\n' "${NPLATFORMS:-linux-x86_64-vulkan,macos-aarch64-metal}" > "$t/native/natives.properties"
  printf 'platforms=linux-x86_64,macos-aarch64\nartifact.version=1.29.0-1\n' > "$t/native/onnxruntime/onnxruntime.properties"
  printf 'platforms=linux-x86_64\nartifact.version=9.1-1\n' > "$t/native/ffmpeg/ffmpeg.properties"
  [ "$1" = no ] || echo 'artifact.sha256.linux-x86_64-vulkan=aa' >> "$t/native/natives.properties"
  [ "$2" = no ] || echo 'artifact.sha256.linux-x86_64=bb' >> "$t/native/onnxruntime/onnxruntime.properties"
  [ "$3" = no ] || echo 'artifact.sha256.linux-x86_64=cc' >> "$t/native/ffmpeg/ffmpeg.properties"
}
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

# Merges a component into the file as Gradle would, and logs its flags, the platform directories there and its Gradle
# home; makes settings.gradle's project directory for each platform directory there, as settings.gradle would; fails
# on try $d/fail-on, and on try $d/term-on signals the script, as a Ctrl-C would. --stop only stops.
cat > "$t/gradlew" <<EOF
#!/bin/sh
[ "\$1" = --stop ] && exit 0
n=\$(( \$(cat "$d/tries" 2> /dev/null || echo 0) + 1 )); echo "\$n" > "$d/tries"
echo "\$* dirs:\$(cd build 2> /dev/null && find native onnxruntime ffmpeg -mindepth 1 -maxdepth 1 -type d 2> /dev/null | sort | tr '\n' ' ')" >> "$d/args"
echo "\$GRADLE_USER_HOME \$(cat "\$GRADLE_USER_HOME/wrapper/dists/gradle-9.1.0-bin/marker" 2> /dev/null) \$(ls "\$GRADLE_USER_HOME" | tr '\n' ' ')" >> "$d/homes"
for k in native onnxruntime ffmpeg; do
  for p in \$(cd build/\$k 2> /dev/null && ls); do
    case \$k in native) mkdir -p "build/fornax-natives/\$p" ;; *) mkdir -p "build/fornax-\$k/\$p" ;; esac
  done
done
[ "\$n" != "\$(cat "$d/fail-on" 2> /dev/null)" ] || exit 1
[ "\$n" != "\$(cat "$d/term-on" 2> /dev/null)" ] || { kill -TERM "\$PPID"; exit 0; }
sed -i.bak "s|</components>|      <component group=\"new\" name=\"try\$n\"/>\\\\
   </components>|" gradle/verification-metadata.xml; rm -f gradle/verification-metadata.xml.bak
EOF
chmod +x "$t/gradlew"

fail=0
bad() { echo "FAILED: $*"; fail=1; }
run() {   # run <expected exit>: the script on a fresh file, with a fresh build/ unless $keep_build
  [ -n "${keep_build:-}" ] || rm -rf "$t/build"
  rm -f "$d/tries" "$d/args" "$d/homes"
  cp "$d/before.xml" "$t/gradle/verification-metadata.xml"
  local rc=0
  out=$(HOME=$d/home GRADLE_USER_HOME=$caller "$t/scripts/update-verification-metadata.sh" 2>&1) || rc=$?
  [ "$rc" = "$1" ] || bad "exit $rc, not $1: $out"
}
unchanged() {   # <name>
  cmp -s "$d/before.xml" "$t/gradle/verification-metadata.xml" || bad "$1 changed the file"
  [ ! -e "$t/build" ] || bad "$1 left build/: $(find "$t/build")"
}
line() { sed -n "${1}p" "$d/args"; }

# Every kind pinned, as this tree is: the root build, every natives jar built here, then all from Central
props yes yes yes; : > "$d/fail-on"; : > "$d/term-on"
run 0
[ "$(cat "$d/tries")" = 3 ] || bad "$(cat "$d/tries") Gradle runs, not 3: $(cat "$d/args")"
grep -q 'reason="kept"' "$t/gradle/verification-metadata.xml" || bad "the configuration went"
! grep -q 'name="gone"' "$t/gradle/verification-metadata.xml" || bad "a component nothing resolves stayed"
for n in 1 2 3; do grep -q "name=\"try$n\"" "$t/gradle/verification-metadata.xml" || bad "run $n's component is missing"; done
grep -q 'Wrote gradle/verification-metadata.xml (3 components)' <<< "$out" || bad "no count: $out"
[[ $(line 1) =~ ^--no-daemon\ .*--write-verification-metadata\ sha256\ resolveDependencies\ spotlessCheck\ build\ -x\ test\ publishToMavenLocal\ -Dmaven.repo.local=[^\ ]+\ dirs:native/linux-x86_64-vulkan\ $ ]] \
  || bad "the root build: $(line 1)"
! grep -q -- --refresh-dependencies "$d/args" || bad "--refresh-dependencies, with a cold Gradle home of its own: $(cat "$d/args")"
[[ $(line 2) == *'-Pversion=1.2.3 -Pfornax.natives.central=false -Pfornax.onnxruntime.central=false -Pfornax.ffmpeg.central=false resolveDependencies spotlessCheck dirs:ffmpeg/linux-x86_64 native/linux-x86_64-vulkan native/macos-arm64-metal onnxruntime/linux-x86_64 onnxruntime/macos-aarch64 ' ]] \
  || bad "the release with every natives jar built here: $(line 2)"
[[ $(line 3) == *'-Pversion=1.2.3 -Pfornax.natives.central=true -Pfornax.onnxruntime.central=true -Pfornax.ffmpeg.central=true resolveDependencies spotlessCheck dirs:' ]] \
  || bad "the release the pins choose: $(line 3)"
[ ! -e "$t/build" ] || bad "left build/: $(find "$t/build")"
# ... in a Gradle home of its own: not the caller's, the distribution copied in, nothing else there, and gone after
home=$(head -1 "$d/homes" | cut -d' ' -f1)
[ "$home" != "$caller" ] && [[ $home == */gradle-home ]] || bad "Gradle's home is $home"
[ "$(sort -u "$d/homes" | wc -l)" = 1 ] && [[ $(head -1 "$d/homes") == "$home dist wrapper " ]] || bad "the Gradle home's contents: $(cat "$d/homes")"
[ ! -e "$home" ] || bad "the Gradle home is left: $home"
[ "$(cd "$caller" && find . | sort)" = "$caller_before" ] || bad "the caller's Gradle home changed"
[ "$(cat "$caller/wrapper/dists/gradle-9.1.0-bin/marker")" = dist ] || bad "the caller's distribution changed"
# ... without the caller's distribution: none copied, the wrapper downloads its own
mv "$caller/wrapper/dists/gradle-9.1.0-bin" "$d/dist-aside"
run 0; [[ $(head -1 "$d/homes") == *"/gradle-home  "* ]] || bad "a distribution from nowhere: $(head -1 "$d/homes")"
mv "$d/dist-aside" "$caller/wrapper/dists/gradle-9.1.0-bin"
# ... with no GRADLE_USER_HOME set: the caller's is ~/.gradle, as the wrapper's is
mkdir -p "$d/home/.gradle/wrapper/dists/gradle-9.1.0-bin" && echo home-dist > "$d/home/.gradle/wrapper/dists/gradle-9.1.0-bin/marker"
rm -f "$d/tries" "$d/homes"; cp "$d/before.xml" "$t/gradle/verification-metadata.xml"
env -u GRADLE_USER_HOME HOME="$d/home" "$t/scripts/update-verification-metadata.sh" > /dev/null 2>&1 || bad "a run with no GRADLE_USER_HOME failed"
[[ $(head -1 "$d/homes") == *"/gradle-home home-dist wrapper "* ]] || bad "the distribution not from ~/.gradle: $(head -1 "$d/homes")"
rm -rf "$d/home/.gradle"

# ONNX Runtime not pinned (a new artifact.version): its jars built here in the release's run too
props yes no yes; run 0
[ "$(cat "$d/tries")" = 3 ] || bad "$(cat "$d/tries") runs with ONNX Runtime unpinned"
[[ $(line 3) == *'-Pfornax.natives.central=true -Pfornax.onnxruntime.central=false -Pfornax.ffmpeg.central=true resolveDependencies spotlessCheck dirs:onnxruntime/linux-x86_64 onnxruntime/macos-aarch64 ' ]] \
  || bad "the release with ONNX Runtime built here: $(line 3)"
# The engines' natives not pinned (their sources changed): each kind's flag follows its own properties file
props no yes yes; run 0
[[ $(line 3) == *'-Pfornax.natives.central=false -Pfornax.onnxruntime.central=true -Pfornax.ffmpeg.central=true resolveDependencies spotlessCheck dirs:native/linux-x86_64-vulkan native/macos-arm64-metal ' ]] \
  || bad "the release with the engines' natives built here: $(line 3)"
# ... with Windows' listed (#121): a directory for each of its backends too
NPLATFORMS=linux-x86_64-vulkan,macos-aarch64-metal,windows-x86_64-vulkan,windows-x86_64-cpu props no yes yes; run 0
[[ $(line 3) == *'-Pfornax.natives.central=false -Pfornax.onnxruntime.central=true -Pfornax.ffmpeg.central=true resolveDependencies spotlessCheck dirs:native/linux-x86_64-vulkan native/macos-arm64-metal native/windows-x86_64-cpu native/windows-x86_64-vulkan ' ]] \
  || bad "the release with Windows' natives built here: $(line 3)"
# Nothing pinned: the run with every natives jar built here is the release's, so no third
props no no no; run 0
[ "$(cat "$d/tries")" = 2 ] || bad "$(cat "$d/tries") runs with nothing pinned, not 2: $(cat "$d/args")"

# A machine that built the natives keeps its own directory, and the project directories it had already
props yes yes yes
mkdir -p "$t/build/native/linux-x86_64-vulkan" "$t/build/fornax-natives/linux-x86_64-vulkan"
touch "$t/build/native/linux-x86_64-vulkan/libllama.so" "$t/build/fornax-natives/linux-x86_64-vulkan/kept"
keep_build=1 run 0
[ -e "$t/build/native/linux-x86_64-vulkan/libllama.so" ] || bad "the built natives went"
[ -e "$t/build/fornax-natives/linux-x86_64-vulkan/kept" ] || bad "a project directory that was there went"
[ "$(cd "$t/build" && find . -mindepth 2 -maxdepth 2 | sort | tr '\n' ' ')" = "./fornax-natives/linux-x86_64-vulkan ./native/linux-x86_64-vulkan " ] \
  || bad "left behind: $(cd "$t/build" && find . -mindepth 2 -maxdepth 2 | sort | tr '\n' ' ')"
rm -rf "$t/build"

# Part-way, by a failure or a signal: the file as it was, the directories gone
echo 2 > "$d/fail-on"; run 1; unchanged "a failed run"
grep -q 'is left as it was' <<< "$out" || bad "no word of the restore: $out"
: > "$d/fail-on"; echo 2 > "$d/term-on"; run 143; unchanged "a signalled run"
: > "$d/term-on"

# A properties file with no artifact.version (or no platforms): fails before Gradle runs
echo 'platforms=linux-x86_64' > "$t/native/ffmpeg/ffmpeg.properties"; run 1; unchanged "a run with no artifact.version"
grep -q 'has no artifact.version or platforms' <<< "$out" || bad "no word of the version: $out"
[ ! -e "$d/tries" ] || bad "ran Gradle with no artifact.version"
printf 'artifact.version=9.1-1\nartifact.sha256.linux-x86_64=cc\n' > "$t/native/ffmpeg/ffmpeg.properties"; run 1; unchanged "a run with no platforms"
[ ! -e "$d/tries" ] || bad "ran Gradle with no platforms"

[ "$fail" = 0 ] && echo "update-verification-metadata-test.sh: all passed"
exit "$fail"
