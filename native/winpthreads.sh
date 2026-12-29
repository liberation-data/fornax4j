# shellcheck shell=bash
# Sourced by native/build.sh, which links MinGW-w64's winpthreads into each Windows DLL it builds. winpthreads' licences
# (MIT, and BSD-3-Clause for the parts from Lockless Inc.) ask for its notice to go with binary copies, so the build
# puts the toolchain's COPYING beside its DLLs as WINPTHREADS-COPYING, which the natives jars carry (build.gradle), and
# fails without it. native/winpthreads-test.sh tests it.
# ffmpeg's build has the same lookup and moves to this at its next version bump (#1413).

# winpthreads_copying <compiler> <destination>: copies the COPYING that MSYS2's winpthreads packages install under the
# compiler's prefix (share/licenses/<package>/, the same file in each) to <destination>; fails, saying so, when the
# toolchain has none.
winpthreads_copying() {
    local word compiler="" licenses copying
    # CXX may name a launcher before the compiler ("ccache c++"), and flags after it: the compiler is its last command
    for word in $1; do
        [[ $word == -* ]] || ! command -v "$word" > /dev/null 2>&1 || compiler=$(command -v "$word")
    done
    [ -n "$compiler" ] || { echo "no compiler '$1': its toolchain's winpthreads licence goes with the DLLs" >&2; return 1; }
    licenses=$(dirname "$compiler")/../share/licenses
    # || true: a find that fails (no such folder) gets the message below, not a silent exit through set -e
    copying=$(find "$licenses" -ipath '*winpthread*' -iname 'COPYING*' -type f 2> /dev/null | LC_ALL=C sort | head -1 || true)
    [ -n "$copying" ] || { echo "no winpthreads licence under $licenses: winpthread is linked into the DLLs, and its notice goes with them" >&2; return 1; }
    cp "$copying" "$2"
}
