#!/usr/bin/env bash
# winpthreads.sh's winpthreads_copying, against a made-up MSYS2 toolchain: it copies the COPYING that the toolchain's
# winpthreads package installs, and fails, saying so, when the compiler isn't there or its prefix has no such licence.
# And native/build.sh, run as on Windows (a made-up uname, no engines), writes WINPTHREADS-COPYING beside the DLLs, or
# fails before building anything. Needs no Windows and no compiler.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
fail() { echo "FAILED: $*"; exit 1; }
# shellcheck source=native/winpthreads.sh
. "$here/winpthreads.sh"

toolchain() {   # toolchain <dir> [licence package]: a compiler in <dir>/bin, and the package's COPYING when named
    mkdir -p "$1/bin"
    printf '#!/bin/sh\nexit 0\n' > "$1/bin/c++"; chmod +x "$1/bin/c++"
    cp "$1/bin/c++" "$1/bin/gcc"
    if [ -n "${2:-}" ]; then
        mkdir -p "$1/share/licenses/$2"
        printf 'Copyright (c) 2011 mingw-w64 project\n%s\n' "$2" > "$1/share/licenses/$2/COPYING"
    fi
}
expect_fail() {   # expect_fail <text in the output> <command...>
    local text=$1 out got=0; shift
    out=$("$@" 2>&1) || got=$?
    [ "$got" != 0 ] && [[ $out == *"$text"* ]] || fail "expected a failure with '$text', got $got: $out"
}

# MSYS2's package: share/licenses/mingw-w64-ucrt-x86_64-winpthreads/COPYING, copied as it is
toolchain "$d/ucrt64" mingw-w64-ucrt-x86_64-winpthreads
PATH="$d/ucrt64/bin:$PATH" winpthreads_copying c++ "$d/out" || fail "a toolchain with winpthreads' COPYING failed"
cmp -s "$d/out" "$d/ucrt64/share/licenses/mingw-w64-ucrt-x86_64-winpthreads/COPYING" || fail "the copy isn't the toolchain's COPYING"
# the compiler named by its path, as CXX may be
rm -f "$d/out"; winpthreads_copying "$d/ucrt64/bin/c++" "$d/out" && [ -s "$d/out" ] || fail "a compiler named by its path failed"
# a launcher before it, from another prefix, and a flag after it, as CXX may be: the compiler's prefix, not the launcher's
toolchain "$d/launcher"; mv "$d/launcher/bin/c++" "$d/launcher/bin/ccache"
rm -f "$d/out"; winpthreads_copying "$d/launcher/bin/ccache $d/ucrt64/bin/c++ -m64" "$d/out" && [ -s "$d/out" ] || fail "a compiler after a launcher failed"

# no licence: a prefix with no share/licenses, one with other packages' licences only, and no such compiler
toolchain "$d/bare"
rm -f "$d/out"
expect_fail "no winpthreads licence under $d/bare/bin/../share/licenses" winpthreads_copying "$d/bare/bin/c++" "$d/out"
toolchain "$d/other" mingw-w64-ucrt-x86_64-gcc-libs
expect_fail "no winpthreads licence under" winpthreads_copying "$d/other/bin/c++" "$d/out"
expect_fail "no compiler '$d/none/c++'" winpthreads_copying "$d/none/c++" "$d/out"
[ ! -e "$d/out" ] || fail "a failed lookup left $d/out"

# native/build.sh as on Windows, in a copy of the repository's native/ (its ROOT), with no engines to build
mkdir -p "$d/repo/native" "$d/win"
cp "$here/build.sh" "$here/winpthreads.sh" "$here/engines.properties" "$d/repo/native/"
printf '#!/bin/sh\ncase $1 in -s) echo MINGW64_NT-10.0-26100 ;; -m) echo x86_64 ;; *) echo MINGW64_NT-10.0-26100 ;; esac\n' > "$d/win/uname"
chmod +x "$d/win/uname"
out=$d/repo/build/native/windows-x86_64-cpu
PATH="$d/win:$d/ucrt64/bin:$PATH" CXX=c++ "$d/repo/native/build.sh" cpu ' ' > "$d/build.log" 2>&1 || fail "build.sh on Windows failed: $(cat "$d/build.log")"
cmp -s "$out/WINPTHREADS-COPYING" "$d/ucrt64/share/licenses/mingw-w64-ucrt-x86_64-winpthreads/COPYING" || fail "build.sh wrote no WINPTHREADS-COPYING into $out"
rm -rf "$d/repo/build"
expect_fail "no winpthreads licence under" env PATH="$d/win:$d/bare/bin:$PATH" CXX=c++ "$d/repo/native/build.sh" cpu ' '
[ ! -e "$out/WINPTHREADS-COPYING" ] || fail "build.sh left a WINPTHREADS-COPYING with no licence found"
# and not on Linux, where nothing links winpthread in
rm -rf "$d/repo/build"
PATH="$d/bare/bin:$PATH" CXX=c++ "$d/repo/native/build.sh" cpu ' ' > "$d/build.log" 2>&1 || fail "build.sh on Linux failed: $(cat "$d/build.log")"
[ -z "$(find "$d/repo/build/native" -name WINPTHREADS-COPYING)" ] || fail "build.sh wrote WINPTHREADS-COPYING off Windows"

echo "winpthreads-test: all passed"
