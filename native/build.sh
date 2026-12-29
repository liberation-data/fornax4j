#!/usr/bin/env bash
# Builds Fornax's native libraries: one self-contained shared library per engine, with ggml linked in
# statically and its symbols kept private, so several engines can share one JVM even though each
# pins a different ggml.
#
#   native/build.sh [vulkan|hip|cuda|metal|cpu] [engine...]
#
# Engines: llama tts sd acestep yue2 whisper demucs (default: all). Output: build/native/<os>-<arch>-<backend>/.
# Runs on Linux, macOS, and (experimental) Windows in MSYS2's MinGW-w64 UCRT64 shell, where each engine is NAME.dll.
# Env: JOBS, HIP_ARCH (default gfx1151), CMAKE_EXTRA (extra cmake args for every engine).
set -euo pipefail

BACKEND=${1:-vulkan}; shift || true
ENGINES=${*:-llama tts sd acestep yue2 whisper demucs}
ROOT=$(cd "$(dirname "$0")/.." && pwd)
SRC=$ROOT/engines-src
OS=$(uname -s | tr A-Z a-z); ARCH=$(uname -m)
[ "$OS" = darwin ] && OS=macos
case $OS in mingw*|msys*|cygwin*) OS=windows ;; esac  # MSYS2's MinGW-w64 shell (UCRT64), on Windows
OUT=$ROOT/build/native/$OS-$ARCH-$BACKEND
JOBS=${JOBS:-$(getconf _NPROCESSORS_ONLN)}
mkdir -p "$SRC" "$OUT"

prop() { grep "^$1=" "$ROOT/native/engines.properties" | cut -d= -f2-; }

fetch() {  # fetch <dir-name>
    local dir=$SRC/$1 url commit want
    url=$(prop "$1.url"); commit=$(prop "$1.commit")
    [ -d "$dir/.git" ] || git clone -q "$url" "$dir"
    # When the pin or any patch changed since the last fetch, drop the old patches (tracked files only: the build
    # dirs stay) so the new ones apply to a clean checkout. The submodules too: patches to a vendored ggml land there.
    want="$commit $({ cat "$ROOT/native/patches/$1"/*.patch 2>/dev/null || true; } | git hash-object --stdin)"
    # This pin with these patches is already applied: nothing to do. Checking each patch again by reversing it would fail
    # where a later patch rewrites what an earlier one added (0025 rewrites 0023's wait), and apply that one twice.
    if [ "$(cat "$dir/.git/fornax-patches" 2>/dev/null)" = "$want" ] && [ "$(git -C "$dir" rev-parse HEAD)" = "$commit" ]; then return 0; fi
    [ "$(cat "$dir/.git/fornax-patches" 2>/dev/null)" = "$want" ] || { git -C "$dir" reset -q --hard; git -C "$dir" submodule foreach -q --recursive git reset -q --hard; }
    if [ "$(git -C "$dir" rev-parse HEAD)" != "$commit" ]; then
        git -C "$dir" fetch -q origin "$commit" 2>/dev/null || git -C "$dir" fetch -q origin
        git -C "$dir" checkout -q "$commit"
    fi
    git -C "$dir" submodule update -q --init --recursive
    # Fornax's patches to the engine (native/patches/<engine>/*.patch), each applied once.
    for p in "$ROOT/native/patches/$1"/*.patch; do
        [ -e "$p" ] || continue
        if git -C "$dir" apply --reverse --check "$p" 2>/dev/null; then continue; fi
        git -C "$dir" apply "$p" || { echo "patch failed: $p" >&2; exit 1; }
    done
    echo "$want" > "$dir/.git/fornax-patches"
}

# ggml backend switches, plus the system libraries a static ggml backend needs at link time, and the fornax_llama shim's
# own switch for the backend, where it has one (LLAMA_DEFS).
LLAMA_DEFS=""
case $BACKEND in
    vulkan) GGML="-DGGML_VULKAN=ON"; SD="-DSD_VULKAN=ON"; LIBS="-lvulkan"; [ "$OS" = windows ] && LIBS="-lvulkan-1"
            # fornax_llama_devices asks the Vulkan loader, which LIBS links already, for each device's driver. Its
            # headers are the system's, or a Vulkan SDK's (VULKAN_SDK, as its setup-env.sh sets it), which ggml finds
            # through CMake but this compile, outside CMake, doesn't.
            LLAMA_DEFS="-DFORNAX_VULKAN${VULKAN_SDK:+ -I$VULKAN_SDK/include}" ;;
    hip)    GGML="-DGGML_HIP=ON -DGPU_TARGETS=${HIP_ARCH:-gfx1151}"; SD="-DSD_HIPBLAS=ON -DGPU_TARGETS=${HIP_ARCH:-gfx1151}"
            # /opt/rocm from AMD's packages; Fedora's own ROCm lives in /usr (libraries in /usr/lib64).
            ROCM_LIB=${ROCM_PATH:-/opt/rocm}/lib; [ -d "$ROCM_LIB" ] || ROCM_LIB=/usr/lib64
            LIBS="-L$ROCM_LIB -lhipblas -lrocblas -lamdhip64" ;;
    cuda)   GGML="-DGGML_CUDA=ON"; SD="-DSD_CUDA=ON"; LIBS="-L${CUDA_PATH:-/usr/local/cuda}/lib64 -lcudart -lcublas -lcublasLt -lcuda" ;;
    metal)  GGML="-DGGML_METAL=ON -DGGML_METAL_EMBED_LIBRARY=ON"; SD="-DSD_METAL=ON"
            LIBS="-framework Metal -framework Foundation -framework MetalKit -framework Accelerate" ;;
    cpu)    GGML=""; SD=""; LIBS="" ;;
    *) echo "unknown backend: $BACKEND" >&2; exit 1 ;;
esac

CXX=${CXX:-c++}

PRE=lib   # Java's System.mapLibraryName: libNAME.so and libNAME.dylib, but NAME.dll
COMMON_OS=""; DEFS=""; SD_LINK=""   # set on Windows only
if [ "$OS" = windows ]; then
    # A DLL exports nothing from a static archive (--exclude-libs), so each engine's ggml stays its own, as on Linux;
    # the GCC runtime is linked in, so a DLL needs nothing from MinGW beside it. No OpenMP: ggml's own thread pool.
    SHARED="-shared"; EXT=dll; PRE=""; OMP=""
    # --export-all-symbols: a source that marks its own API dllexport (stems.cpp) would otherwise turn off MinGW's
    # export of everything else, Fornax's fornax_* functions included. The archives stay out (--exclude-libs).
    PRIVATE="-Wl,--export-all-symbols -Wl,--exclude-libs,ALL -Wl,--no-undefined -static-libgcc -static-libstdc++"
    COMMON_OS="-DGGML_OPENMP=OFF"
    DEFS="-D_USE_MATH_DEFINES"   # M_PI and friends (libstems.cpp); stems.cpp's own CMake build needs none
    SD_LINK="-DCMAKE_SHARED_LINKER_FLAGS=-static-libgcc -static-libstdc++ -static"  # sd.cpp links its own DLL
    whole() { printf -- '-Wl,--whole-archive %s -Wl,--no-whole-archive ' "$*"; }
    group() { printf -- '-Wl,--start-group %s -Wl,--end-group ' "$*"; }
elif [ "$OS" = macos ]; then
    SHARED="-dynamiclib"; EXT=dylib; PRIVATE="-Wl,-undefined,error"; OMP=""
    whole() { for a in "$@"; do printf -- '-Wl,-force_load,%s ' "$a"; done; }
    group() { printf -- '%s ' "$@"; }  # ld64 resolves archives in any order
else
    SHARED="-shared"; EXT=so; PRIVATE="-Wl,--exclude-libs,ALL -Wl,-Bsymbolic -Wl,--no-undefined -Wl,--version-script=$ROOT/native/exports.map"; OMP="-fopenmp"
    whole() { printf -- '-Wl,--whole-archive %s -Wl,--no-whole-archive ' "$*"; }
    group() { printf -- '-Wl,--start-group %s -Wl,--end-group ' "$*"; }
fi

COMMON="-G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_POSITION_INDEPENDENT_CODE=ON -DBUILD_SHARED_LIBS=OFF $COMMON_OS ${CMAKE_EXTRA:-}"

# winpthread linked in on Windows, like the GCC runtime; dlopen is POSIX only. Its licence goes beside the DLLs, as
# WINPTHREADS-COPYING, for the natives jar (build.gradle): taken first, so a toolchain without it builds nothing.
THREADS=-lpthread; DL=-ldl
if [ "$OS" = windows ]; then
    THREADS="-Wl,-Bstatic -lwinpthread -Wl,-Bdynamic"; DL=""
    # shellcheck source=native/winpthreads.sh
    . "$ROOT/native/winpthreads.sh"
    winpthreads_copying "$CXX" "$OUT/WINPTHREADS-COPYING" || exit 1
fi

ggml_archives() {  # every static ggml lib under a build dir, as one link group (they reference each other)
    group $(find "$1" \( -name 'libggml*.a' -o -name 'ggml*.a' \) | sort)   # ggml names them without lib on Windows
}

archive() {  # archive <build dir> <name>: the static library libNAME.a, or NAME.a as some CMake builds name it on Windows
    find "$1" \( -name "lib$2.a" -o -name "$2.a" \) | head -1
}

cmake_build() {  # cmake_build <src> <build> <targets> <args...>
    local src=$1 bld=$2 targets=$3; shift 3
    cmake -S "$src" -B "$bld" $COMMON "$@" > "$bld.configure.log" 2>&1 || { tail -30 "$bld.configure.log"; exit 1; }
    cmake --build "$bld" -j "$JOBS" --target $targets > "$bld.build.log" 2>&1 || { tail -30 "$bld.build.log"; exit 1; }
}

# acestep.cpp, yue2.cpp and stems.cpp print to stderr themselves, paths and text from a model file among it: their sources
# are compiled with native/fornax_stderr.h forced in first (-include), which makes each such line printable. The sources
# Fornax compiles itself take it in engine()'s arguments; their CMake libraries, as -DFORNAX_STDERR_H
# (native/patches/<engine>/0020).

engine() {  # engine <name> <shim.cpp> <sources, includes, archives...>: a single-model engine's library
    # (native/fornax_engine.h's contract), linked as one self-contained shared library with private symbols
    local name=$1 shim=$2; shift 2
    $CXX -std=c++17 -O2 -fPIC $SHARED -o "$OUT/${PRE}$name.$EXT" "$shim" -I"$ROOT/native" "$@" $PRIVATE $OMP $LIBS $THREADS
}

# MTMD_VIDEO=OFF: with it, mtmd runs ffprobe and ffmpeg on any media it can't decode, and a manifest or playlist has them
# open the files and URLs it names. A request runs no program (NoProgramsIT).
no_programs() {  # no_programs <library>: refuses one that could run ffprobe, as a build tree configured before the flag would
    if grep -aq ffprobe "$1"; then echo "$1 can run ffprobe: mtmd was built with MTMD_VIDEO" >&2; rm -f "$1"; exit 1; fi
}

build_llama() {  # text and vision: links libmtmd (images in, through an mmproj) the way build_tts does
    fetch llama.cpp
    local s=$SRC/llama.cpp b=$SRC/llama.cpp/build-$BACKEND
    mkdir -p "$b"
    cmake_build "$s" "$b" "llama llama-common mtmd" $GGML -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_TOOLS=OFF \
        -DLLAMA_BUILD_SERVER=OFF -DLLAMA_CURL=OFF -DLLAMA_BUILD_MTMD=ON -DMTMD_VIDEO=OFF
    $CXX -std=c++17 -O2 -fPIC $SHARED -o "$OUT/${PRE}fornax_llama.$EXT" "$ROOT/fornax-llama/native/fornax_llama.cpp" $LLAMA_DEFS \
        -I"$ROOT/native" -I"$s/include" -I"$s/ggml/include" -I"$s/common" -I"$s/vendor" -I"$s/tools/mtmd" \
        $(group "$(archive "$b" mtmd)" "$(archive "$b" llama-common)" "$(archive "$b" llama-common-base)" \
                $(find "$b/vendor" -name '*.a' 2>/dev/null) "$(archive "$b" llama)") $(ggml_archives "$b") \
        $PRIVATE $OMP $LIBS $THREADS
    no_programs "$OUT/${PRE}fornax_llama.$EXT"
}

build_tts() {  # llama.cpp's text to speech (libmtmd's audio generation), in the same build tree as llama
    fetch llama.cpp
    local s=$SRC/llama.cpp b=$SRC/llama.cpp/build-$BACKEND
    mkdir -p "$b"
    cmake_build "$s" "$b" "llama llama-common mtmd" $GGML -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_TOOLS=OFF \
        -DLLAMA_BUILD_SERVER=OFF -DLLAMA_CURL=OFF -DLLAMA_BUILD_MTMD=ON -DMTMD_VIDEO=OFF
    $CXX -std=c++17 -O2 -fPIC $SHARED -o "$OUT/${PRE}fornax_tts.$EXT" "$ROOT/fornax-tts/native/fornax_tts.cpp" \
        -I"$ROOT/native" -I"$s/include" -I"$s/ggml/include" -I"$s/common" -I"$s/vendor" -I"$s/tools/mtmd" \
        $(group "$(archive "$b" mtmd)" "$(archive "$b" llama-common)" "$(archive "$b" llama-common-base)" \
                $(find "$b/vendor" -name '*.a' 2>/dev/null) "$(archive "$b" llama)") $(ggml_archives "$b") \
        $PRIVATE $OMP $LIBS $THREADS
    no_programs "$OUT/${PRE}fornax_tts.$EXT"
}

build_sd() {
    fetch stable-diffusion.cpp
    local s=$SRC/stable-diffusion.cpp b=$SRC/stable-diffusion.cpp/build-$BACKEND
    mkdir -p "$b"
    # sd.cpp's own shared library already links ggml statically. Fornax's shim (fornax_sd) is built into it, beside that
    # ggml, whose flags it reads (patch 0031).
    cmake_build "$s" "$b" stable-diffusion $SD -DSD_BUILD_SHARED_LIBS=ON -DSD_BUILD_EXAMPLES=OFF ${SD_LINK:+"$SD_LINK"} \
        -DFORNAX_SD_SHIM="$ROOT/fornax-sd/native/fornax_sd.cpp" -DFORNAX_NATIVE_DIR="$ROOT/native"
    cp "$(find "$b" \( -name "libstable-diffusion.$EXT" -o -name "stable-diffusion.$EXT" \) | head -1)" "$OUT/${PRE}stable-diffusion.$EXT"
}

build_acestep() {
    fetch acestep.cpp
    local s=$SRC/acestep.cpp b=$SRC/acestep.cpp/build-$BACKEND
    mkdir -p "$b"
    cmake_build "$s" "$b" "acestep-core yyjson" $GGML -DFORNAX_STDERR_H="$ROOT/native/fornax_stderr.h"
    engine fornax_acestep "$ROOT/fornax-acestep/native/fornax_acestep.cpp" -include "$ROOT/native/fornax_stderr.h" \
        -I"$s/src" -I"$s" -I"$s/ggml/include" -I"$s/vendor/yyjson" \
        $(whole "$(archive "$b" acestep-core)") "$(archive "$b" yyjson)" $(ggml_archives "$b")
}

build_yue2() {
    fetch yue2.cpp
    local s=$SRC/yue2.cpp b=$SRC/yue2.cpp/build-$BACKEND
    mkdir -p "$b"
    cmake_build "$s" "$b" ggml $GGML
    engine fornax_yue2 "$ROOT/fornax-yue2/native/fornax_yue2.cpp" -include "$ROOT/native/fornax_stderr.h" \
        "$s/src/request.cpp" "$s/src/model-store.cpp" "$s/vendor/yyjson/yyjson.c" \
        -I"$s/src" -I"$s" -I"$b" -I"$s/ggml/include" -I"$s/vendor/yyjson" -I"$s/vendor" \
        $(ggml_archives "$b")
}

build_whisper() {
    fetch whisper.cpp
    local s=$SRC/whisper.cpp b=$SRC/whisper.cpp/build-$BACKEND
    mkdir -p "$b"
    cmake_build "$s" "$b" whisper $GGML -DWHISPER_BUILD_TESTS=OFF -DWHISPER_BUILD_EXAMPLES=OFF -DWHISPER_BUILD_SERVER=OFF
    $CXX -std=c++17 -O2 -fPIC $SHARED -o "$OUT/${PRE}fornax_whisper.$EXT" "$ROOT/fornax-whisper/native/fornax_whisper.cpp" -I"$ROOT/native" \
        -I"$s/include" -I"$s/ggml/include" \
        "$(archive "$b" whisper)" $(ggml_archives "$b") $PRIVATE $OMP $LIBS $THREADS
}

build_demucs() {  # stems.cpp's HTDemucs, through its libstems C ABI (src/libstems.cpp), compiled into the shim
    fetch stems.cpp
    local s=$SRC/stems.cpp b=$SRC/stems.cpp/build-$BACKEND
    mkdir -p "$b"
    cmake_build "$s" "$b" stems $GGML -DSTEMS_BUILD_TOOLS=OFF -DBUILD_TESTING=OFF -DFORNAX_STDERR_H="$ROOT/native/fornax_stderr.h"
    engine fornax_demucs "$ROOT/fornax-demucs/native/fornax_demucs.cpp" -include "$ROOT/native/fornax_stderr.h" \
        "$s/src/libstems.cpp" "$s/vendor/yyjson/yyjson.c" $DEFS \
        -DSTEMS_VERSION_STRING="\"$(sed -n 's/^project(stems_cpp VERSION \([^ ]*\).*/\1/p' "$s/CMakeLists.txt")\"" \
        -I"$s/src" -I"$s/ggml/include" -I"$s/vendor/yyjson" \
        "$(archive "$b" stems_core)" $(ggml_archives "$b") $DL
}

for e in $ENGINES; do
    echo "== $e ($BACKEND)"
    "build_$e"
done
echo "built into $OUT:"; ls -1 "$OUT"
