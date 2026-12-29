#!/usr/bin/env bash
# natives-check.sh on stand-in libraries, built here with the C compiler (Linux only: the macOS branch runs in the
# release): a full set passes and prints the newest glibc; a missing engine, a libfornax_llama without vision, a
# libstable-diffusion without the fornax_sd shim and a library that needs one that isn't there each fail, by name.
set -euo pipefail
check=$(cd "$(dirname "$0")" && pwd)/natives-check.sh
fail() { echo "FAIL: $*"; exit 1; }
[ "$(uname -s)" = Linux ] || { echo "natives-check-test.sh: Linux only, skipped"; exit 0; }
CC=${CC:-cc}
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT

lib() {  # lib <dir> <name> [function...]: lib<name>.so exporting each function (and one of its own)
  local dir=$1 name=$2; shift 2
  # Its own function calls into libc, so the library needs glibc even where the linker drops unused libraries
  # (Ubuntu links --as-needed), as every real engine does.
  { echo "#include <string.h>"; echo "int ${name//-/_}_own(const char *s) { return (int) strlen(s); }"; for f in "$@"; do echo "int $f(void) { return 1; }"; done; } > "$tmp/$name.c"
  "$CC" -shared -fPIC -o "$dir/lib$name.so" "$tmp/$name.c"
}
set_of_libs() {  # set_of_libs <dir>: every engine's library, as native/build.sh leaves them
  mkdir -p "$1"
  lib "$1" fornax_llama fornax_llama_create_mm fornax_llama_last_error
  lib "$1" stable-diffusion fornax_sd_generate_image sd_ctx_free
  for n in fornax_tts fornax_acestep fornax_yue2 fornax_whisper fornax_demucs; do lib "$1" "$n" "${n}_last_error"; done
}
expect_fail() {  # expect_fail <dir> <error text>
  local status=0 out
  out=$("$check" "$1" 2>&1) || status=$?
  [ "$status" = 1 ] || fail "$1: status $status, not 1: $out"
  grep -qF "::error::$2" <<< "$out" || fail "$1: no '::error::$2' in: $out"
}

d=$tmp/good; set_of_libs "$d"
out=$("$check" "$d" 2>&1) || fail "a full set failed: $out"
grep -q '^Newest glibc needed: GLIBC_[0-9.]*$' <<< "$out" || fail "no glibc line: $out"
grep -q "^== $d/libfornax_demucs.so$" <<< "$out" || fail "not every library's ldd shown: $out"

d=$tmp/missing; set_of_libs "$d"; rm "$d/libfornax_yue2.so"
expect_fail "$d" "no libfornax_yue2 in $d"

d=$tmp/novision; set_of_libs "$d"; lib "$d" fornax_llama fornax_llama_last_error
expect_fail "$d" "libfornax_llama has no vision (mtmd)"
# a longer name that starts like the function isn't it
d=$tmp/suffix; set_of_libs "$d"; lib "$d" fornax_llama fornax_llama_create_mm_old
expect_fail "$d" "libfornax_llama has no vision (mtmd)"

d=$tmp/noshim; set_of_libs "$d"; lib "$d" stable-diffusion sd_ctx_free
expect_fail "$d" "libstable-diffusion has no fornax_sd shim"

# libfornax_whisper links a library that is gone by the time it is checked
d=$tmp/needs; set_of_libs "$d"; mkdir -p "$tmp/gone"
lib "$tmp/gone" gone_dep gone_fn
echo 'int gone_fn(void); int fornax_whisper_last_error(void) { return gone_fn(); }' > "$tmp/w.c"
"$CC" -shared -fPIC -o "$d/libfornax_whisper.so" "$tmp/w.c" -L"$tmp/gone" -lgone_dep
rm -r "$tmp/gone"
expect_fail "$d" "$d/libfornax_whisper.so needs a library that isn't there"

"$check" > /dev/null 2>&1 && fail "no directory, status 0"

echo "natives-check-test.sh: all passed"
