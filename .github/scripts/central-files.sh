#!/usr/bin/env bash
# central-files.sh <version> [<root>]: the files a release of Fornax4j <version> leaves on Maven Central, one
# "group artifact version extension" line each, the BOM first (what the sample resolves from), for central.sh
# await-served. Each natives family is listed at its own artifact.version, as the BOM and its selector POM name it:
# the engines' (native/natives.properties, #954), ONNX Runtime's and ffmpeg's. They are published only when their
# sources change, so a release reuses an earlier one's jars, and asking for them at <version> waits for files that never
# come (#1257). <root> is the repository (default: the current directory).
set -euo pipefail
[ $# -ge 1 ] && [ $# -le 2 ] && [ -n "$1" ] || { echo "usage: central-files.sh <version> [<root>]" >&2; exit 2; }
version=$1 root=${2:-.}

# key=value from a natives family's properties file; an empty or missing value is an error, never an empty version
prop() {
  local v
  v=$(sed -n "s/^$2=//p" "$root/$1")
  [ -n "$v" ] || { echo "central-files.sh: $1 has no $2" >&2; exit 1; }
  printf '%s\n' "$v"
}

# a natives family: its selector POM at the release's version, each platform's jar at the family's own
family() {
  local props=$1 name=$2 own platforms p
  own=$(prop "$props" artifact.version)
  platforms=$(prop "$props" platforms)
  echo "org.fornax4j $name $version pom"
  for p in ${platforms//,/ }; do
    echo "org.fornax4j $name-$p $own pom"; echo "org.fornax4j $name-$p $own jar"
  done
}

echo "org.fornax4j fornax-bom $version pom"
for a in fornax fornax-api fornax-gpu-arbiter fornax-core fornax-llama fornax-jitllm fornax-tts fornax-sd fornax-acestep \
         fornax-yue2 fornax-whisper fornax-demucs fornax-onnx fornax-av fornax-server fornax-cli; do
  echo "org.fornax4j $a $version pom"; echo "org.fornax4j $a $version jar"
done
family native/natives.properties fornax-natives
family native/onnxruntime/onnxruntime.properties fornax-onnxruntime
family native/ffmpeg/ffmpeg.properties fornax-ffmpeg
