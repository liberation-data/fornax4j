#!/usr/bin/env bash
# build.sh's check, against probe reports made up here: it passes what an LGPL-only build of allowlist.properties
# reports (the report below is what linux-x86_64's printed), and fails each way a build could go wrong: a GPL, nonfree
# or LGPL 3 build, an encoder, muxer, bitstream filter or protocol, a decoder, demuxer or parser beyond the allowlist,
# or one of the allowlist's missing. And that check fails closed (on Linux): probe.c not compiling, the probe failing
# or printing nothing, a library missing from the folder or there twice, needing one neither beside it (through
# $ORIGIN) nor the system's C runtime, or (the shim too) needing one the dynamic loader can't find. Also: build.sh
# flags turns the allowlist into configure's flags. Needs no ffmpeg.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
configuration='--disable-gpl --disable-nonfree --disable-version3 --disable-autodetect --enable-shared --enable-decoder=opus'
good() {
  for lib in avutil avcodec avformat swresample; do
    echo "license $lib LGPL version 2.1 or later"
    echo "configuration $lib $configuration"
  done
  cat <<'EOF'
version avutil 61.19.100
decoder flac flac
decoder mp3float mp3
decoder mp3 mp3
decoder opus opus
decoder vorbis vorbis
decoder pcm_alaw pcm_alaw
decoder pcm_f32le pcm_f32le
decoder pcm_f64le pcm_f64le
decoder pcm_mulaw pcm_mulaw
decoder pcm_s16be pcm_s16be
decoder pcm_s16le pcm_s16le
decoder pcm_s24le pcm_s24le
decoder pcm_s32le pcm_s32le
decoder pcm_u8 pcm_u8
demuxer flac
demuxer matroska,webm
demuxer mp3
demuxer ogg
demuxer wav
parser flac
parser mp1 mp2 mp3 mp3adu
parser opus
parser vorbis
bsf source
bsf sink
EOF
}
expect() {   # expect <exit> <text in the output> <report>
  local want=$1 text=$2 got=0 out
  printf '%s\n' "$3" > "$d/report.txt"
  out=$("$here/build.sh" verify "$d/report.txt" 2>&1) || got=$?
  [ "$got" = "$want" ] && [[ $out == *"$text"* ]] || { echo "FAILED: expected $want and '$text', got $got: $out"; exit 1; }
}
report=$(good)

expect 0 "" "$report"
# not LGPL 2.1+: what each licence-changing flag makes *_license() say, and the flag itself in *_configuration()
expect 1 "libavcodec's licence is 'GPL version 2 or later'" "${report/license avcodec LGPL version 2.1 or later/license avcodec GPL version 2 or later}"
expect 1 "libavformat's licence is 'nonfree and unredistributable'" "${report/license avformat LGPL version 2.1 or later/license avformat nonfree and unredistributable}"
expect 1 "libswresample's licence is 'LGPL version 3 or later'" "${report/license swresample LGPL version 2.1 or later/license swresample LGPL version 3 or later}"
for flag in --enable-gpl --enable-nonfree --enable-version3; do
  expect 1 "libavutil was configured with $flag" "${report/configuration avutil /configuration avutil $flag }"
done
expect 1 "libavcodec reports no configuration" "$(grep -v '^configuration avcodec' <<< "$report")"
# nothing that writes or fetches
expect 1 "the build has encoders, and should have none: pcm_s16le" "$report"$'\n'"encoder pcm_s16le pcm_s16le"
expect 1 "the build has muxers, and should have none: wav" "$report"$'\n'"muxer wav"
expect 1 "the build has protocols, and should have none: input file" "$report"$'\n'"protocol input file"
expect 1 "the build has bsfs, and should have none: aac_adtstoasc" "$report"$'\n'"bsf aac_adtstoasc"
# beyond the allowlist, or short of it
expect 1 "the build has the decoder aac, which allowlist.properties doesn't list" "$report"$'\n'"decoder aac aac"
expect 1 "the build has the decoder h264, which allowlist.properties doesn't list" "$report"$'\n'"decoder h264 h264"
expect 1 "the build lacks the decoder pcm_alaw, which allowlist.properties lists" "$(grep -v '^decoder pcm_alaw' <<< "$report")"
expect 1 "the build has the demuxer mov, which allowlist.properties doesn't list" "$report"$'\n'"demuxer mov,mp4,m4a,3gp,3g2,mj2"
expect 1 "the build lacks the demuxer wav, which allowlist.properties lists" "$(grep -v '^demuxer wav' <<< "$report")"
expect 1 "the build has 5 parsers, not the 4" "$report"$'\n'"parser h264"
expect 1 "the build has a parser for h264, which none of the allowed decoders decodes" "${report/parser flac/parser h264}"
expect 1 "the build has 3 parsers, not the 4" "$(grep -v '^parser opus' <<< "$report")"

# check fails closed: probe.c not compiling, or its run failing part way (whatever it printed before), fails the build,
# as do Windows' line ends passing. On Linux, with empty files for the libraries and a stand-in compiler whose "probe"
# prints the report above.
if [ "$(uname -s)" = Linux ]; then
  mkdir -p "$d/libs" "$d/include" "$d/tmp"
  for f in libavutil.so.61 libswresample.so.7 libavcodec.so.63 libavformat.so.63; do : > "$d/libs/$f"; done
  cat > "$d/cc" <<'EOF'
#!/usr/bin/env bash
while [ "$1" != -o ]; do shift; done
printf '#!/bin/sh\nsed "s/$/$CR/" %s\nexit %s\n' "$REPORT_FILE" "${PROBE_EXIT:-0}" > "$2"; chmod +x "$2"
exit "${CC_EXIT:-0}"
EOF
  chmod +x "$d/cc"
  printf '%s\n' "$report" > "$d/good.txt"
  check() {   # check <exit> <text in the output> [env...]
    local want=$1 text=$2 got=0 out; shift 2
    out=$(env CC="$d/cc" REPORT_FILE="$d/good.txt" CR= TMPDIR="$d/tmp" "$@" "$here/build.sh" check "$d/libs" "$d/include" 2>&1) || got=$?
    [ "$got" = "$want" ] && [[ $out == *"$text"* ]] || { echo "FAILED: check expected $want and '$text', got $got: $out"; exit 1; }
  }
  check 0 "ffmpeg check: passed"
  check 0 "ffmpeg check: passed" CR=$'\r'
  check 1 "probe.c didn't compile" CC_EXIT=1
  check 1 "the probe failed" PROBE_EXIT=1
  check 1 "ffmpeg check: FAILED" REPORT_FILE=/dev/null   # a probe that prints nothing
  # each library exactly once in the folder
  rm "$d/libs/libavcodec.so.63"
  check 1 "0 files of libavcodec"
  : > "$d/libs/libavcodec.so.63"; : > "$d/libs/libavcodec.so.62"
  check 1 "2 files of libavcodec"
  # what each library needs, with real (tiny) libraries: the others found beside it through $ORIGIN, and nothing but
  # the system's C runtime besides
  rm -f "$d/libs"/*
  echo 'int f(void) { return 1; }' > "$d/a.c"; echo 'int f(void); int g(void) { return f(); }' > "$d/b.c"
  lib() {   # lib <file> [cc args...]: a shared library of that name in $d/libs, needing what the args link
    # --no-as-needed: Ubuntu's gcc links --as-needed by default and would drop a library no symbol is taken from
    local f=$1; shift
    cc -shared -fPIC -o "$d/libs/$f" -Wl,-soname,"$f" -Wl,--no-as-needed "$@"
  }
  lib libavutil.so.61 "$d/a.c"
  for f in libswresample.so.7 libavformat.so.63 libavcodec.so.63; do lib "$f" "$d/b.c" -L"$d/libs" -l:libavutil.so.61 -Wl,-rpath,'$ORIGIN'; done
  check 0 "ffmpeg check: passed"
  lib libavcodec.so.63 "$d/b.c" -L"$d/libs" -l:libavutil.so.61
  check 1 "libavcodec.so.63 needs libavutil.so.61 but has no \$ORIGIN rpath"
  cc -shared -fPIC -o "$d/libfoo.so.1" -Wl,-soname,libfoo.so.1 "$d/a.c"
  lib libavcodec.so.63 "$d/b.c" -L"$d/libs" -l:libavutil.so.61 -L"$d" -l:libfoo.so.1 -Wl,-rpath,'$ORIGIN'
  check 1 "libavcodec.so.63 needs libfoo.so.1, which isn't the system's C runtime"
  # each file is looked at where it is, the shim beside the libraries too: one needing a library the loader can't find
  # (named as the C runtime's, so only that finds it) fails, as one finding ffmpeg's beside it through $ORIGIN passes
  lib libavcodec.so.63 "$d/b.c" -L"$d/libs" -l:libavutil.so.61 -Wl,-rpath,'$ORIGIN'
  lib libfornax_av.so "$d/b.c" -L"$d/libs" -l:libavutil.so.61 -Wl,-rpath,'$ORIGIN'
  check 0 "ffmpeg check: passed"
  cc -shared -fPIC -o "$d/librt.so.99" -Wl,-soname,librt.so.99 "$d/a.c"
  lib libfornax_av.so "$d/b.c" -L"$d/libs" -l:libavutil.so.61 -L"$d" -l:librt.so.99 -Wl,-rpath,'$ORIGIN'
  check 1 "libfornax_av.so can't find a library it needs"
  rm "$d/libs/libfornax_av.so"
  # and leaves no folder behind, passed or failed
  [ -z "$(ls -A "$d/tmp")" ] || { echo "FAILED: check left $(ls -A "$d/tmp") in its temp folder"; exit 1; }
fi

# the flags: every platform's configure flags, then one --enable-<kind>=<name> per name in the allowlist
flags=$("$here/build.sh" flags)
grep -qx -- --disable-gpl <<< "$flags" && grep -qx -- --disable-everything <<< "$flags" || { echo "FAILED: flags lack ffmpeg.properties' configure: $flags"; exit 1; }
for kind in demuxer decoder parser; do
  names=$(sed -n "s/^${kind}s=//p" "$here/allowlist.properties" | tr ',' ' ')
  [ -n "$names" ] || { echo "FAILED: allowlist.properties lists no ${kind}s"; exit 1; }
  for name in $names; do grep -qx -- "--enable-$kind=$name" <<< "$flags" || { echo "FAILED: no --enable-$kind=$name in flags"; exit 1; }; done
  [ "$(grep -c -- "^--enable-$kind=" <<< "$flags")" = "$(wc -w <<< "$names" | tr -d ' ')" ] || { echo "FAILED: flags enable ${kind}s the allowlist doesn't list"; exit 1; }
done
# never an --enable- for anything but the three kinds and the libraries: no encoder, muxer, protocol or library
others=$(grep -- '^--enable-' <<< "$flags" | grep -v -e '^--enable-demuxer=' -e '^--enable-decoder=' -e '^--enable-parser=' \
    -e '^--enable-shared$' -e '^--enable-avformat$' -e '^--enable-avcodec$' -e '^--enable-swresample$' || true)
[ -z "$others" ] || { echo "FAILED: flags enable more: $others"; exit 1; }

# each key build.sh reads is on one line of its own, as key=value: Gradle reads the files as Java properties (the last
# of a key's lines; a line ending in \ joined to the next; "key = value"), so anything else would build what
# artifact.inputs doesn't pin, or other formats than formats.properties lists
# (a copy laid out as the repository is: build.sh takes winpthreads.sh from the native/ above it)
mkdir -p "$d/native/ffmpeg"
cp "$here/../winpthreads.sh" "$d/native/"
cp "$here/build.sh" "$here/allowlist.properties" "$d/native/ffmpeg/"
odd() {   # odd <file> <text in the output> <sed script for the file>
  cp "$here/ffmpeg.properties" "$here/allowlist.properties" "$d/native/ffmpeg/"
  sed -i.bak "$3" "$d/native/ffmpeg/$1"
  local got=0 out; out=$("$d/native/ffmpeg/build.sh" flags 2>&1) || got=$?
  [ "$got" = 1 ] && [[ $out == *"$2"* ]] || { echo "FAILED: flags with $1 edited by '$3': expected 1 and '$2', got $got: $out"; exit 1; }
}
cp "$here/ffmpeg.properties" "$d/native/ffmpeg/"; "$d/native/ffmpeg/build.sh" flags > /dev/null || { echo "FAILED: flags from a copy of native/ffmpeg"; exit 1; }
odd ffmpeg.properties "configure should be on one line of its own" '/^configure=/{p;s/=.*/=--enable-gpl/;}'
odd ffmpeg.properties "configure should be on one line of its own" 's/^configure=.*/& \\/'
odd ffmpeg.properties "version should be on one line of its own" 's/^version=/version = /'
odd ffmpeg.properties "source.sha256 should be on one line of its own" '/^source.sha256=/d'
odd allowlist.properties "decoders should be on one line of its own" '/^decoders=/{p;s/=.*/=h264/;}'
odd allowlist.properties "parsers should be on one line of its own" 's/^parsers=/parsers:/'

# build.sh fails closed: any failure exits non-zero and leaves no SOURCE.txt, so nothing makes a jar of it. That holds
# for the shell's own failures too, an unbound variable as much as a failing step: with set -e and an EXIT trap, macOS's
# bash 3.2 exits a script that set -u stops with the status of the command before the one that stopped it (here a test
# that passed: 0). Through build.sh shim, in a copy laid out as the repository is, whose shim() starts with an unbound
# variable when FAIL_UNBOUND is set; and a stand-in compiler that fails. Run it under bash 3.2 too: macOS's bash, or
# one first on PATH.
os=$(uname -s | tr '[:upper:]' '[:lower:]'); arch=$(uname -m)
[ "$os" != darwin ] || os=macos
[ "$arch" != arm64 ] || arch=aarch64
case $os in mingw*|msys*|cygwin*) ;; *)
  repo=$d/repo; out=$repo/build/ffmpeg/$os-$arch
  mkdir -p "$repo/native/ffmpeg" "$out" "$repo/build/ffmpeg/work/$os-$arch/install/include"
  cp "$here"/* "$repo/native/ffmpeg/"; cp "$here/../winpthreads.sh" "$repo/native/"
  awk '{ print } /^shim\(\) \{/ { print "    if [ -n \"${FAIL_UNBOUND:-}\" ]; then : \"$no_such_variable\"; fi" }' "$here/build.sh" > "$repo/native/ffmpeg/build.sh"
  grep -q no_such_variable "$repo/native/ffmpeg/build.sh" || { echo "FAILED: no shim() in build.sh to put the failure in"; exit 1; }
  fails() {   # fails <text in the output> [env...]
    local text=$1 got=0 said; shift
    echo "an earlier build's" > "$out/SOURCE.txt"
    said=$(env CC=false "$@" "$repo/native/ffmpeg/build.sh" shim 2>&1) || got=$?
    [ "$got" != 0 ] && [[ $said == *"$text"* ]] || { echo "FAILED: build.sh shim $* expected a failure and '$text', got $got: $said"; exit 1; }
    [ ! -e "$out/SOURCE.txt" ] || { echo "FAILED: build.sh shim $* failed and left SOURCE.txt"; exit 1; }
  }
  fails "libfornax_av didn't compile"
  fails "no_such_variable: unbound variable" FAIL_UNBOUND=1
  ;;
esac
echo "native/ffmpeg/build-test.sh: all pass"
