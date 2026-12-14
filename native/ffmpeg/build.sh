#!/usr/bin/env bash
# Builds ffmpeg's libraries for the natives jars org.fornax4j:fornax-ffmpeg-<os>-<arch> (#894): libavutil, libavcodec,
# libavformat and libswresample as shared libraries, LGPL-only, decoding only what allowlist.properties lists; and
# beside them fornax-av's shim, libfornax_av (fornax_av.c, Apache-2.0), linked to them dynamically; and on Linux
# fornax-av-sandbox (fornax_av_sandbox.c, Apache-2.0), the program that starts fornax-av's worker JVM confined by Landlock.
#
#   native/ffmpeg/build.sh               build for this machine into build/ffmpeg/<os>-<arch>/, and check it
#   native/ffmpeg/build.sh shim          build the shim (and on Linux fornax-av-sandbox) again against the ffmpeg build
#                                        already there (its work folder), check them, and write SOURCE.txt again
#   native/ffmpeg/build.sh flags         print the configure flags every platform shares (ffmpeg.properties' configure,
#                                        and allowlist.properties' demuxers, decoders and parsers)
#   native/ffmpeg/build.sh check <dir> <include dir>
#                                        check the libraries in <dir>, built with the headers in <include dir>
#   native/ffmpeg/build.sh verify <probe report>
#                                        check what probe.c printed against allowlist.properties (build-test.sh's way in)
#
# The source is ffmpeg's release tarball, ffmpeg.properties' source.url, checked against source.sha256 before anything
# is taken from it; it is kept in build/ffmpeg/download/, and a copy goes beside the libraries for the -sources jar. The
# build happens in build/ffmpeg/work/<os>-<arch>/, from a fresh copy of the tarball each time.
#
# The check fails the build when the libraries are anything but LGPL 2.1+ (their *_license(), and --enable-gpl,
# --enable-nonfree or --enable-version3 in their *_configuration()), hold any encoder, muxer, bitstream filter or
# protocol, or hold a demuxer, decoder or parser allowlist.properties doesn't list (or lack one it does). It reads all of
# that from the built libraries, through probe.c compiled against them, not from configure's output. It also fails on a
# library that needs anything beyond the system's own libraries and each other, or that can't find the others in its
# own folder.
#
# The shim is built twice: the one for the jar, into build/ffmpeg/<os>-<arch>/, and a test copy with -DFORNAX_AV_TEST
# (an input starting FORNAX-AV-CRASH crashes it, one starting FORNAX-AV-HANG hangs it), into
# build/ffmpeg/<os>-<arch>-test/ beside copies of the libraries, for fornax-av's tests only: never in a jar.
# shim_test.c, linked to each, decodes a WAV it makes and checks the versions the shim was built for are the ones it
# loads. On Linux fornax-av-sandbox goes into both folders, and is checked: it says the kernel's Landlock ABI, refuses
# what it should, and where the kernel has Landlock ABI 4, a program it starts can't run another.
#
# Runs on Linux, macOS and, in MSYS2's MinGW-w64 UCRT64 shell, Windows. Needs a C compiler, GNU make, curl, tar with xz,
# and on x86_64 nasm (ffmpeg's assembly). Env: JOBS (default: every core).
set -euo pipefail
export LC_ALL=C   # sort and comm agree on order

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
LIBS="avutil swresample avcodec avformat"   # each needs only those before it

prop() { awk -v k="$1" 'index($0, k "=") == 1 { print substr($0, length(k) + 2) }' "$2"; }
pin() { prop "$1" "$HERE/ffmpeg.properties"; }
allowed() { prop "$1" "$HERE/allowlist.properties" | tr ',' '\n' | sed '/^$/d'; }
sha256() { if command -v sha256sum > /dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi; }
# Each key read here is one line, key=value: Gradle (settings.gradle's artifact.inputs, the binding's formats.properties)
# reads these files as Java properties, which keep a key's last line and join a line ending in \ to the next, while prop
# takes every key= line as it is. Anything else, and what is built wouldn't be what is pinned and listed.
once() {   # once <file> <key>...: fails unless each key is on one line of its own, as key=value
    local key
    for key in "${@:2}"; do
        [ "$(prop "$key" "$1" | grep -cv '\\$')" = 1 ] && [ "$(grep -c "^[[:space:]]*${key}[[:space:]=:]" "$1")" = 1 ] \
            || { echo "${1##*/}: $key should be on one line of its own, as $key=<value>" >&2; exit 1; }
    done
}
once "$HERE/ffmpeg.properties" version source.repository source.tag source.commit source.url source.sha256 configure artifact.inputs
once "$HERE/allowlist.properties" demuxers decoders parsers

OS=$(uname -s | tr '[:upper:]' '[:lower:]'); ARCH=$(uname -m)
[ "$OS" = darwin ] && OS=macos
case $OS in mingw*|msys*|cygwin*) OS=windows ;; esac
[ "$ARCH" = arm64 ] && ARCH=aarch64   # macOS says arm64; the jars say aarch64, as ONNX Runtime's do

flags() {
    local kind d
    # shellcheck disable=SC2046 # one flag a word, as ffmpeg.properties lists them
    printf '%s\n' $(pin configure)
    for kind in demuxer decoder parser; do
        for d in $(allowed "${kind}s"); do echo "--enable-$kind=$d"; done
    done
}

# The probe's compiler: MinGW's is gcc; elsewhere the system's cc.
PROBE_CC=${CC:-$([ "$OS" = windows ] && echo gcc || echo cc)}
# Fresh folders for check, removed on exit; and what a run that fails would leave half made (PARTIAL), removed then.
# Every expansion of an array that can be empty is ${a[@]+"${a[@]}"}: macOS's bash 3.2 calls an empty "${a[@]}"
# unbound under set -u.
TMPS=() PARTIAL=() DONE=
# A run fails unless it reached the end of this script (DONE). With set -e and this trap, bash 3.2 stops at an unbound
# variable with $? here the status of the command before (0, as often as not), and exits with it: so a failure the
# shell itself stops at fails the build all the same, and removes what it half made.
on_exit() {
    local rc=$? d
    [ -n "$DONE" ] || [ "$rc" != 0 ] || rc=1
    if [ "$rc" != 0 ]; then for d in ${PARTIAL[@]+"${PARTIAL[@]}"}; do rm -rf "$d"; done; fi
    for d in ${TMPS[@]+"${TMPS[@]}"}; do rm -rf "$d"; done
    exit "$rc"
}
trap on_exit EXIT

# the shim's file, as System.mapLibraryName names it
case $OS in macos) SHIM=libfornax_av.dylib ;; windows) SHIM=fornax_av.dll ;; *) SHIM=libfornax_av.so ;; esac
SHIM_SOURCES="fornax_av.c fornax_av.h shim_test.c fornax_av_sandbox.c"
SANDBOX=fornax-av-sandbox   # Linux only

library_file() {   # library_file <dir> <name>: the one file of that library in <dir>, by the platform's naming
    local f found=()
    for f in "$1"/*; do
        # by major version: libavcodec.so.63, libavcodec.63.dylib, avcodec-63.dll
        [[ ${f##*/} =~ ^(lib$2\.so\.[0-9]+|lib$2\.[0-9]+\.dylib|$2-[0-9]+\.dll)$ ]] && found+=("$f")
    done
    [ "${#found[@]}" = 1 ] || { echo "ffmpeg check: ${#found[@]} files of lib$2 in $1, not one" >&2; return 1; }
    echo "${found[0]}"
}

verify() {   # verify <probe report>
    local report=$1 bad=0 lib lic conf f name names kind want got parsers decoded line codec ok
    problem() { echo "ffmpeg check: $*" >&2; bad=1; }
    for lib in $LIBS; do
        lic=$(sed -n "s/^license $lib //p" "$report")
        [ "$lic" = "LGPL version 2.1 or later" ] || problem "lib$lib's licence is '$lic', not 'LGPL version 2.1 or later'"
        conf=$(sed -n "s/^configuration $lib //p" "$report")
        [ -n "$conf" ] || problem "lib$lib reports no configuration"
        for f in --enable-gpl --enable-nonfree --enable-version3; do
            case " $conf " in *" $f "*) problem "lib$lib was configured with $f" ;; esac
        done
    done
    # nothing that writes or fetches: no encoder, muxer, bitstream filter or protocol at all. The bitstream-filter
    # graph's two ends, source and sink, are in every build since ffmpeg 9 (configure adds them whatever it is told);
    # they filter nothing.
    for kind in encoder muxer bsf protocol; do
        names=$(sed -n "s/^$kind //p" "$report")
        [ "$kind" != bsf ] || names=$(echo "$names" | grep -vx -e source -e sink || true)
        [ -z "$names" ] || problem "the build has ${kind}s, and should have none: $(echo "$names" | tr '\n' ' ')"
    done
    # decoders and demuxers: exactly the allowlist. A demuxer's name can list several formats ("matroska,webm"); the
    # first is the one configure names it by.
    for kind in decoder demuxer; do
        want=$(allowed "${kind}s" | sort)
        got=$(awk -v k="$kind" '$1 == k { split($2, n, ","); print n[1] }' "$report" | sort)
        for name in $(comm -13 <(echo "$want") <(echo "$got")); do problem "the build has the $kind $name, which allowlist.properties doesn't list"; done
        for name in $(comm -23 <(echo "$want") <(echo "$got")); do problem "the build lacks the $kind $name, which allowlist.properties lists"; done
    done
    # parsers have no names in the library, only the codecs each parses: as many as the allowlist names, and each for a
    # codec one of the allowed decoders decodes (a parser for anything else, H.264 say, fails)
    parsers=$(grep -c '^parser' "$report" || true)
    want=$(allowed parsers | wc -l | tr -d ' ')
    [ "$parsers" = "$want" ] || problem "the build has $parsers parsers, not the $want allowlist.properties lists"
    decoded=" $(awk '$1 == "decoder" { print $3 }' "$report" | tr '\n' ' ') "
    while read -r line; do
        ok=false
        for codec in ${line#parser}; do case $decoded in *" $codec "*) ok=true ;; esac; done
        $ok || problem "the build has a parser for ${line#parser }, which none of the allowed decoders decodes"
    done < <(grep '^parser' "$report" || true)
    return "$bad"
}

check() {   # check <dir> <include dir>
    local dir=$1 include=$2 t lib file f need bad=0 files=() ours
    t=$(mktemp -d) || return 1; TMPS+=("$t")
    # the tools that read what each library needs: without them the checks below would find nothing, and pass
    case $OS in linux) need="readelf ldd" ;; macos) need=otool ;; windows) need=objdump ;; esac
    for f in $need; do command -v "$f" > /dev/null || { echo "ffmpeg check: no $f, to read what the libraries need" >&2; return 1; }; done
    for lib in $LIBS; do file=$(library_file "$dir" "$lib") || return 1; files+=("$file"); cp "$file" "$t/"; done
    ours=$(for f in "${files[@]}"; do echo "${f##*/}"; done)
    local needs=("${files[@]}")
    [ ! -f "$dir/$SHIM" ] || needs+=("$dir/$SHIM")   # the shim, where it has been built: the same rules
    [ ! -f "$dir/$SANDBOX" ] || needs+=("$dir/$SANDBOX")   # and the launcher (Linux): the C runtime alone

    # what each library needs: the system's own libraries and the others, found in its own folder
    for file in "${needs[@]}"; do
        echo "== ${file##*/}"
        case $OS in
            linux)
                readelf -d "$file" | grep -E 'NEEDED|RUNPATH|RPATH|SONAME' || true
                for need in $(readelf -d "$file" | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p'); do
                    if grep -qxF "$need" <<< "$ours"; then
                        readelf -d "$file" | grep -E '\((RUNPATH|RPATH)\).*\[\$ORIGIN\]' > /dev/null \
                            || { echo "ffmpeg check: ${file##*/} needs $need but has no \$ORIGIN rpath to find it beside itself" >&2; bad=1; }
                    elif ! [[ $need =~ ^(libc|libm|libpthread|libdl|librt|libatomic)\.so\.[0-9]+$|^ld-linux[-a-z0-9_.]*\.so\.[0-9]+$ ]]; then
                        echo "ffmpeg check: ${file##*/} needs $need, which isn't the system's C runtime" >&2; bad=1
                    fi
                done
                # the file where it is, beside the others, as at run time ($ORIGIN): nothing from LD_LIBRARY_PATH
                env -u LD_LIBRARY_PATH ldd "$file" | grep 'not found' >&2 && { echo "ffmpeg check: ${file##*/} can't find a library it needs" >&2; bad=1; } ;;
            macos)
                otool -L "$file"
                # line 1 is the file, line 2 the library's own name (its install name); then what it links
                [ "$(otool -D "$file" | tail -1)" = "@loader_path/${file##*/}" ] \
                    || { echo "ffmpeg check: ${file##*/}'s install name isn't @loader_path/${file##*/}" >&2; bad=1; }
                while read -r need; do
                    case $need in
                        /usr/lib/*|/System/Library/*) ;;
                        @loader_path/*) grep -qxF "${need#@loader_path/}" <<< "$ours" || { echo "ffmpeg check: ${file##*/} needs $need, which isn't one of ours" >&2; bad=1; } ;;
                        *) echo "ffmpeg check: ${file##*/} needs $need, outside the system" >&2; bad=1 ;;
                    esac
                done < <(otool -L "$file" | tail -n +3 | awk '{ print $1 }')
                otool -l "$file" | grep -A3 LC_BUILD_VERSION | grep minos || true ;;
            windows)
                for need in $(objdump -p "$file" | sed -n 's/^\s*DLL Name: //p'); do
                    echo "  needs $need"
                    grep -qixF "$need" <<< "$ours" && continue
                    # nothing of MinGW's or MSYS2's: the runtime (libgcc, winpthread) is linked in or not used
                    if [[ $(echo "$need" | tr '[:upper:]' '[:lower:]') =~ ^lib(gcc|stdc|winpthread|gomp) ]] || [ -e "/ucrt64/bin/$need" ]; then
                        echo "ffmpeg check: ${file##*/} needs $need from MinGW/MSYS2" >&2; bad=1
                    fi
                done ;;
        esac
    done

    # probe.c, against the headers of this build, linked to these libraries in a folder of its own, beside them
    local exe=$t/probe; [ "$OS" = windows ] && exe=$t/probe.exe
    local link=("$HERE/probe.c"); for f in "${files[@]}"; do link+=("$t/${f##*/}"); done
    [ "$OS" != linux ] || link+=("-Wl,-rpath,\$ORIGIN")   # on macOS their install names, on Windows the folder, find them
    # check runs with set -e off (build calls it in a test), so every step that could pass it by failing is tested here
    "$PROBE_CC" -std=c11 -I"$include" -o "$exe" "${link[@]}" || { echo "ffmpeg check: probe.c didn't compile against $dir" >&2; return 1; }
    # a run that fails part way may have printed only some of what the build holds; Windows' line ends dropped
    "$exe" | tr -d '\r' > "$t/report.txt" || { echo "ffmpeg check: the probe failed against $dir" >&2; return 1; }
    grep -v '^configuration' "$t/report.txt"
    verify "$t/report.txt" || bad=1
    # the report goes to SOURCE.txt with the build
    [ -z "${REPORT:-}" ] || cp "$t/report.txt" "$REPORT"
    [ "$bad" = 0 ] || { echo "ffmpeg check: FAILED for $dir" >&2; return 1; }
    echo "ffmpeg check: passed: LGPL 2.1+ only, and nothing but allowlist.properties' demuxers, decoders and parsers"
}

# shim <out dir> <ffmpeg install dir> <test dir>: libfornax_av into <out dir>, linked to the libraries there (by the
# import names the install's link libraries give them), and its test copy into <test dir> beside copies of them; then
# shim_test.c against each. Every symbol it exports is fornax_av_*: -fvisibility=hidden, and the header marks the ABI.
shim() {
    local out=$1 install=$2 test=$3 cc=$PROBE_CC lib t exe f
    local common=(-std=c11 -O2 -Wall -Wextra -Werror -fvisibility=hidden -I"$install/include" -I"$HERE")
    local link=(-L"$install/lib" -lavformat -lavcodec -lswresample -lavutil)
    case $OS in
        linux) common+=(-fPIC -shared); link+=('-Wl,--no-undefined' '-Wl,-z,noexecstack' '-Wl,-rpath,$ORIGIN') ;;
        macos) common+=(-dynamiclib) ;;
        windows) common+=(-shared); link+=('-Wl,--no-undefined' -static-libgcc) ;;
    esac
    build_one() {   # build_one <dir> [defines...]
        local dir=$1 name=()
        shift
        case $OS in linux) name=("-Wl,-soname,$SHIM") ;; macos) name=(-install_name "@loader_path/$SHIM") ;; esac
        "$cc" "${common[@]}" "$@" -o "$dir/$SHIM" "$HERE/fornax_av.c" ${name[@]+"${name[@]}"} "${link[@]}" \
            || { echo "ffmpeg: libfornax_av didn't compile" >&2; return 1; }
        case $OS in macos) strip -x "$dir/$SHIM" ;; *) strip --strip-unneeded "$dir/$SHIM" ;; esac
    }
    build_one "$out" || return 1
    rm -rf "$test"; mkdir -p "$test" || return 1
    for lib in $LIBS; do f=$(library_file "$out" "$lib") && cp "$f" "$test/" || return 1; done
    build_one "$test" -DFORNAX_AV_TEST || return 1
    if [ "$OS" = linux ]; then
        sandbox "$out" || return 1
        sandbox_test "$test" || return 1
    fi
    # shim_test.c, beside each copy (macOS finds them by @loader_path, Windows in the program's folder)
    for dir in "$out" "$test"; do
        t=$(mktemp -d) || return 1; TMPS+=("$t")
        for lib in $LIBS; do f=$(library_file "$dir" "$lib") && cp "$f" "$t/" || return 1; done
        cp "$dir/$SHIM" "$t/" || return 1
        exe=$t/shim_test; [ "$OS" = windows ] && exe=$t/shim_test.exe
        local extra=(); [ "$OS" != linux ] || extra=('-Wl,-rpath,$ORIGIN')
        "$cc" -std=c11 -Wall -Wextra -Werror -I"$HERE" -o "$exe" "$HERE/shim_test.c" "$t/$SHIM" ${extra[@]+"${extra[@]}"} -lm \
            || { echo "ffmpeg: shim_test.c didn't compile against $dir/$SHIM" >&2; return 1; }
        "$exe" "$([ "$dir" = "$test" ] && echo test || echo release)" | tr -d '\r' \
            || { echo "ffmpeg: shim_test failed against $dir/$SHIM" >&2; return 1; }
    done
}

# sandbox_build <dir> [defines...]: fornax-av-sandbox (Linux), a position-independent program needing the C runtime alone
sandbox_build() {
    local out=$1
    shift
    "$PROBE_CC" -std=c11 -O2 -Wall -Wextra -Werror "$@" -fPIE -pie -Wl,-z,noexecstack -Wl,-z,relro -Wl,-z,now \
        -o "$out/$SANDBOX" "$HERE/fornax_av_sandbox.c" || { echo "ffmpeg: $SANDBOX didn't compile" >&2; return 1; }
    strip --strip-unneeded "$out/$SANDBOX"
}

# sandbox_test <test dir>: its test copy (-DFORNAX_AV_TEST: options to cap the Landlock ABI and to set no system-call
# filter, for fornax-av's tests), beside the shim's test copy; never in a jar
sandbox_test() {
    local said
    sandbox_build "$1" -DFORNAX_AV_TEST || return 1
    # it knows them: past them, it finds no --write folder (where the jar's copy finds an option it doesn't know)
    said=$("$1/$SANDBOX" --test-filter off --test-landlock-abi 4 -- /bin/true 2>&1) && { echo "ffmpeg: $SANDBOX's test copy ran without a --write folder" >&2; return 1; }
    [[ $said == *"no --write folder"* ]] || { echo "ffmpeg: $SANDBOX's test copy doesn't know its test options: $said" >&2; return 1; }
}

# sandbox <out dir>: fornax-av-sandbox for the jar; then checked
sandbox() {
    local out=$1 t abi interp sh_ true_ bash_ sock
    sandbox_build "$out" || return 1
    abi=$("$out/$SANDBOX" --abi) || { echo "ffmpeg: $SANDBOX --abi failed" >&2; return 1; }
    [[ $abi =~ ^-?[0-9]+$ ]] || { echo "ffmpeg: $SANDBOX --abi printed '$abi', not a number" >&2; return 1; }
    t=$(mktemp -d) || return 1; TMPS+=("$t"); chmod 700 "$t"
    sandbox_expect() {   # sandbox_expect <exit> <text> <args...>
        local want=$1 text=$2 got=0 said
        shift 2
        said=$("$out/$SANDBOX" "$@" 2>&1) || got=$?
        [ "$got" = "$want" ] && [[ $said == *"$text"* ]] || { echo "ffmpeg: $SANDBOX $*: expected exit $want and '$text', got $got: $said" >&2; return 1; }
    }
    sandbox_expect 2 "no --write folder" --exec /bin/true -- /bin/true || return 1
    sandbox_expect 2 "isn't one of the --exec files" --write "$t" --exec /bin/true -- /bin/false || return 1
    sandbox_expect 2 "give a full path" --read relative --write "$t" -- /bin/true || return 1
    # the test copy's options are unknown to it: nothing it ships can be told to confine less
    sandbox_expect 2 "unknown option --test-filter" --test-filter off --write "$t" --exec /bin/true -- /bin/true || return 1
    sandbox_expect 2 "unknown option --test-landlock-abi" --test-landlock-abi 4 --write "$t" --exec /bin/true -- /bin/true || return 1
    if [ "$abi" -ge 4 ]; then
        mkdir -m 755 "$t/open"
        sandbox_expect 4 "has mode 0755, not 0700" --write "$t/open" --exec /bin/true -- /bin/true || return 1
        # a program it starts runs; one that program tries to start doesn't: nothing but the --exec files runs
        sh_=$(readlink -f /bin/sh); true_=$(readlink -f "$(type -P true)")
        interp=$(readelf -l "$sh_" | sed -n 's/.*interpreter: \(.*\)]/\1/p')
        local libs=(--read /usr --read /lib --read /lib64 --read /etc/ld.so.cache)
        sandbox_expect 0 "" "${libs[@]}" --write "$t" --exec "$true_" --exec "$interp" -- "$true_" || return 1
        sandbox_expect 126 "" "${libs[@]}" --write "$t" --exec "$sh_" --exec "$interp" -- "$sh_" -c "exec $true_" || return 1
        # the system-call filter: a confined program can't make a socket (bash's /dev/tcp makes one), whatever Landlock allows
        if bash_=$(readlink -f "$(type -P bash)") && [ -n "$bash_" ] && [ "$(readelf -l "$bash_" | sed -n 's/.*interpreter: \(.*\)]/\1/p')" = "$interp" ]; then
            sandbox_expect 1 "socket: Operation not permitted" "${libs[@]}" --write "$t" --exec "$bash_" --exec "$interp" -- "$bash_" -c 'exec 3<> /dev/tcp/127.0.0.1/9' || return 1
        fi
        # --connect: a socket that isn't there fails before anything runs
        sock=$t/none.sock
        sandbox_expect 6 "could not connect to $sock" --connect "$sock" "${libs[@]}" --write "$t" --exec "$true_" --exec "$interp" -- "$true_" || return 1
        echo "$SANDBOX check: passed: Landlock ABI $abi here; it refuses a folder that isn't private, a confined program can't run another, and can't make a socket"
    else
        echo "$SANDBOX check: passed its usage checks; this kernel's Landlock is ABI $abi, below 4, so confinement wasn't tried here"
    fi
}

# source_txt <out dir> <work dir> <platform>: SOURCE.txt, from what build left in the work folder
source_txt() {
    local out=$1 work=$2 platform=$3 version url want lib file f
    version=$(pin version); url=$(pin source.url); want=$(pin source.sha256)
    [ -f "$work/configure.args" ] || { echo "ffmpeg: no $work/configure.args: run native/ffmpeg/build.sh first" >&2; return 1; }
    {
        echo "FFmpeg $version: libavutil, libavcodec, libavformat and libswresample, LGPL 2.1 or later, for $platform."
        echo "And $SHIM, fornax-av's shim (Apache-2.0), linked to them dynamically."
        [ "$OS" != linux ] || echo "And $SANDBOX, fornax-av's launcher (Apache-2.0), which starts its worker JVM confined by Landlock and a system-call filter."
        echo "repository: $(pin source.repository)"
        echo "tag: $(pin source.tag)"
        echo "commit: $(pin source.commit)"
        echo "tarball: $url sha256 $want"
        echo "configure: $(cat "$work/configure.args")"
        echo "build script: native/ffmpeg/build.sh sha256 $(sha256 "$HERE/build.sh")"
        for f in $SHIM_SOURCES; do echo "shim source: native/ffmpeg/$f sha256 $(sha256 "$HERE/$f")"; done
        echo "inputs: $(pin artifact.inputs)"
        echo "demuxers: $(allowed demuxers | tr '\n' ' ' | sed 's/ $//')"
        echo "decoders: $(allowed decoders | tr '\n' ' ' | sed 's/ $//')"
        echo "parsers: $(allowed parsers | tr '\n' ' ' | sed 's/ $//')"
        echo "bitstream filters: source sink (ffmpeg 9's configure adds these two, its filter graph's ends, to every build; the check allows no other)"
        echo "compiler: $(sed -n 's/^#define CC_IDENT "\(.*\)"$/\1/p' "$work/build/config.h")"
        sed -n 's/^license /license: /p; s/^version /version: /p' "$work/report.txt"
        if [ -n "${GITHUB_RUN_ID:-}" ]; then
            echo "built: $(date -u +%Y-%m-%dT%H:%M:%SZ) by $GITHUB_SERVER_URL/$GITHUB_REPOSITORY/actions/runs/$GITHUB_RUN_ID (${ImageOS:-} ${ImageVersion:-} $(uname -m))"
        else
            echo "built: $(date -u +%Y-%m-%dT%H:%M:%SZ) on $(uname -srm)"
        fi
        for lib in $LIBS; do file=$(library_file "$out" "$lib") || return 1; echo "sha256: ${file##*/} $(sha256 "$file")"; done
        echo "sha256: $SHIM $(sha256 "$out/$SHIM")"
        [ ! -f "$out/$SANDBOX" ] || echo "sha256: $SANDBOX $(sha256 "$out/$SANDBOX")"
    } > "$out/SOURCE.txt"
}

# shim_again: the shim from the build already in build/ffmpeg/ (its work folder), checked, and SOURCE.txt again. Its
# SOURCE.txt goes first: one that fails leaves none, so nothing makes a jar of it.
shim_again() {
    local platform=$OS-$ARCH out work test
    out=$ROOT/build/ffmpeg/$platform; work=$ROOT/build/ffmpeg/work/$platform; test=$ROOT/build/ffmpeg/$platform-test
    [ -d "$work/install/include" ] && [ -d "$out" ] || { echo "ffmpeg: no build in $out and $work: run native/ffmpeg/build.sh" >&2; exit 1; }
    PARTIAL=("$out/SOURCE.txt" "$test"); rm -f "$out/SOURCE.txt"
    shim "$out" "$work/install" "$test" || exit 1
    REPORT=$work/report.txt check "$out" "$work/install/include" || exit 1
    source_txt "$out" "$work" "$platform" || exit 1
    cat "$out/SOURCE.txt"
}

build() {
    local platform=$OS-$ARCH version url want got tarball src work out test install jobs args=() lib file f copying
    case $platform in linux-x86_64|linux-aarch64|macos-aarch64|windows-x86_64) ;; *) echo "no ffmpeg build for $platform" >&2; exit 1 ;; esac
    version=$(pin version); url=$(pin source.url); want=$(pin source.sha256)
    tarball=$ROOT/build/ffmpeg/download/${url##*/}
    work=$ROOT/build/ffmpeg/work/$platform
    out=$ROOT/build/ffmpeg/$platform
    test=$ROOT/build/ffmpeg/$platform-test
    install=$work/install
    jobs=${JOBS:-$(getconf _NPROCESSORS_ONLN 2> /dev/null || echo 4)}
    # a build that fails, however, leaves nothing for a jar: neither what it half made nor an earlier build's
    PARTIAL=("$out" "$test"); rm -rf "$out" "$test"

    # the pinned tarball, and only it
    mkdir -p "${tarball%/*}"
    if [ ! -f "$tarball" ] || [ "$(sha256 "$tarball")" != "$want" ]; then
        curl -fsSL --retry 3 -o "$tarball.part" "$url"
        got=$(sha256 "$tarball.part")
        [ "$got" = "$want" ] || { rm -f "$tarball.part"; echo "${url##*/} has SHA-256 $got, not the pinned $want" >&2; exit 1; }
        mv "$tarball.part" "$tarball"
    fi
    rm -rf "$work"; mkdir -p "$work/build"
    tar -xJf "$tarball" -C "$work"
    src=$work/ffmpeg-$version
    [ "$(cat "$src/RELEASE")" = "$version" ] || { echo "${url##*/} isn't ffmpeg $version: its RELEASE says $(cat "$src/RELEASE")" >&2; exit 1; }

    args=(--prefix="$install")
    while read -r f; do args+=("$f"); done < <(flags)   # not mapfile: macOS's bash is 3.2
    case $OS in
        # Each library finds the others in its own folder: the runpath $ORIGIN, escaped for each step it goes through.
        # configure's eval writes \$$$$ORIGIN into config.mak; ffmpeg's library.mak expands it twice, to \$ORIGIN; the
        # shell that links passes $ORIGIN. check fails the build when the libraries' runpath isn't $ORIGIN.
        linux) args+=(--enable-pthreads '--extra-ldsoflags=-Wl,-rpath,\\\$\$\$\$ORIGIN') ;;
        # The oldest macOS the libraries run on, as for Fornax's other natives (release.yml); install names in the folder
        macos) export MACOSX_DEPLOYMENT_TARGET=13.3
               args+=(--enable-pthreads --install-name-dir=@loader_path) ;;
        # Windows' own threads for ffmpeg's, but MinGW's runtime still calls winpthread (clock_gettime, nanosleep): it
        # and libgcc are linked in, as native/build.sh links the engines', so each DLL needs only Windows' own and the
        # others beside it by name. winpthreads' licences (MIT, and BSD-3-Clause for parts) then go with them:
        # WINPTHREADS-COPYING, below.
        windows) args+=(--enable-w32threads --extra-ldsoflags=-static-libgcc '--extra-libs=-Wl,-Bstatic -lwinpthread -Wl,-Bdynamic') ;;
    esac
    echo "configure ${args[*]}"
    (cd "$work/build" && "$src/configure" "${args[@]}") > "$work/configure.log" 2>&1 \
        || { tail -40 "$work/configure.log"; tail -40 "$work/build/ffbuild/config.log" 2> /dev/null; exit 1; }
    make -C "$work/build" -j"$jobs" > "$work/make.log" 2>&1 || { tail -60 "$work/make.log"; exit 1; }
    make -C "$work/build" install > "$work/install.log" 2>&1 || { tail -40 "$work/install.log"; exit 1; }

    mkdir -p "$out"
    for lib in $LIBS; do
        file=$(library_file "$install/$([ "$OS" = windows ] && echo bin || echo lib)" "$lib")
        cp -L "$file" "$out/"
        case $OS in macos) strip -x "$out/${file##*/}" ;; *) strip --strip-unneeded "$out/${file##*/}" ;; esac
    done
    shim "$out" "$install" "$test" || exit 1
    REPORT=$work/report.txt check "$out" "$install/include" || exit 1

    cp "$tarball" "$out/"           # the exact source, for the -sources jar
    cp "$src/LICENSE.md" "$out/"    # ffmpeg's own summary of its licensing
    if [ "$OS" = windows ]; then    # winpthread is linked into the DLLs: its notice ships with them, or nothing does
        # MSYS2's winpthreads and libwinpthread packages each install the same COPYING in share/licenses/<package>/.
        # || true: a find that fails (no such folder) gets the message below, not a silent exit through set -e
        copying=$(find "$(dirname "$(command -v gcc)")/../share/licenses" -ipath '*winpthread*' -iname 'COPYING*' 2> /dev/null | head -1 || true)
        [ -n "$copying" ] || { echo "ffmpeg: no winpthreads licence under the toolchain's share/licenses" >&2; exit 1; }
        cp "$copying" "$out/WINPTHREADS-COPYING"
    fi
    echo "${args[*]/#--prefix=*/--prefix=<work>/install}" > "$work/configure.args"
    source_txt "$out" "$work" "$platform" || exit 1
    ls -l "$out"
    cat "$out/SOURCE.txt"
}

case ${1:-build} in
    build) build ;;
    shim) shim_again ;;
    flags) flags ;;
    # as build runs it, in a test (||), which turns set -e off inside it: so build-test.sh tests check as build uses it
    check) check "${2:?usage: build.sh check <dir> <include dir>}" "${3:?usage: build.sh check <dir> <include dir>}" || exit 1 ;;
    verify) verify "${2:?usage: build.sh verify <probe report>}" ;;
    *) echo "usage: native/ffmpeg/build.sh [build | shim | flags | check <dir> <include dir> | verify <probe report>]" >&2; exit 2 ;;
esac
DONE=1   # the end: the one way out that on_exit lets pass
