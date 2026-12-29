#!/usr/bin/env bash
# natives-check.sh <dir>: checks the engines' libraries native/build.sh left in <dir> (build/native/<os>-<arch>-<backend>)
# on Linux or macOS. Every engine's library is there; libfornax_llama has vision (mtmd) and libstable-diffusion the
# fornax_sd shim, which the Java side binds when each loads; and each library needs nothing of the system but what an
# app's machine has: on Linux the Vulkan loader, OpenMP and the C++ runtime (ldd finds every library, and the newest
# glibc it needs is printed), on macOS only system frameworks (and the minimum macOS is printed). Run by release.yml's
# natives job and linux-natives.yml. On Linux, the Vulkan build's ldd needs the Vulkan loader installed (libvulkan1).
# Windows' DLLs have their own check in windows.yml. Exit 0 all good, 1 a problem (named in an ::error:: line).
set -euo pipefail
DIR=${1:?usage: natives-check.sh <dir>}
ls -l "$DIR"
for lib in libfornax_llama libfornax_tts libstable-diffusion libfornax_acestep libfornax_yue2 libfornax_whisper libfornax_demucs; do
  [ -f "$DIR/$lib.so" ] || [ -f "$DIR/$lib.dylib" ] || { echo "::error::no $lib in $DIR"; exit 1; }
done
# fornax-llama binds its vision functions when it loads, so a libfornax_llama built without mtmd fails every model.
if [ "$(uname -s)" = Linux ]; then syms="nm -D --defined-only"; else syms="nm -gU"; fi
$syms "$DIR"/libfornax_llama.* | grep 'fornax_llama_create_mm$' > /dev/null || { echo "::error::libfornax_llama has no vision (mtmd)"; exit 1; }
# fornax-sd binds the fornax_sd shim when it loads, so a libstable-diffusion built without it (patch 0031) fails every model.
$syms "$DIR"/libstable-diffusion.* | grep 'fornax_sd_generate_image$' > /dev/null || { echo "::error::libstable-diffusion has no fornax_sd shim"; exit 1; }
if [ "$(uname -s)" = Linux ]; then
  for lib in "$DIR"/*.so; do
    echo "== $lib"; ldd "$lib"
    if ldd "$lib" | grep -q 'not found'; then echo "::error::$lib needs a library that isn't there"; exit 1; fi
  done
  echo "Newest glibc needed: $(objdump -T "$DIR"/*.so | grep -o 'GLIBC_[0-9.]*' | sort -uV | tail -1)"
else
  for lib in "$DIR"/*.dylib; do
    echo "== $lib"; otool -L "$lib"
    # Line 1 is the file, line 2 the library's own name; then what it links.
    if otool -L "$lib" | tail -n +3 | grep -v -e '/usr/lib/' -e '/System/Library/'; then
      echo "::error::$lib links a library outside the system"; exit 1
    fi
  done
  otool -l "$DIR"/*.dylib | grep -A3 LC_BUILD_VERSION | grep minos | sort -u
fi
