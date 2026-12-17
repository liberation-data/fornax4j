#!/usr/bin/env bash
# End to end, for patch 0019 and each shim's GPU check (native/fornax_failed.h), on a Mac: for each engine, builds its whole
# library with -DGGML_METAL_TEST_FAIL_NTH=n (its nth Metal command buffer counts as failed), and runs
# metal_fail_e2e.cpp on a small model, which expects one call to fail with the engine's GPU code, those before it to
# succeed, and every one after it to fail with the same code (the model's breaker).
#
#   native/test/metal_fail_e2e.sh <work dir> [engine[:n[,n...]] ...]
#
# Engines (default: llama whisper tts demucs): llama (17), whisper (-104), tts (17), demucs (1002), acestep (1002), yue2 (1002).
# acestep and yue2 run only when named: no model of theirs is under 1 GB (below).
#
# The work dir must not exist: it gets a copy of native/ and the shims, and its own engines-src, cloned from this tree's
# engines-src when that has the engine (so nothing is fetched), else by native/build.sh from the engine's URL. The hooked
# builds go there, never into this tree's build/ or engines-src build dirs (a hooked CMake cache would stay hooked).
# Remove it after. A hooked library is only ever built there.
#
# Models, from the Hugging Face cache ($HF_HUB_CACHE, else $HF_HOME/hub, else ~/.cache/huggingface/hub), or the env
# variable named:
#   llama    LLAMA_MODEL        Qwen/Qwen3-0.6B-GGUF            Qwen3-0.6B-Q8_0.gguf                        (0.6 GB)
#   whisper  WHISPER_MODEL      ggerganov/whisper.cpp           ggml-base.en.bin, else ggml-tiny.en.bin     (0.15 GB)
#   tts      TTS_MODEL          ggml-org/Kokoro-82M-GGUF        Kokoro-82M-F32.gguf                         (0.3 GB)
#            TTS_MMPROJ                                         mmproj-Kokoro-82M-F16.gguf
#   demucs   DEMUCS_MODEL       thepatch/htdemucs-GGUF          htdemucs-42M-v1.0-F32.gguf                  (0.17 GB)
#   acestep  ACESTEP_TEXT_ENCODER, ACESTEP_DIT, ACESTEP_VAE     Serveurperso/ACE-Step-1.5-GGUF: Qwen3-Embedding-0.6B-Q8_0.gguf
#            (0.8 GB), acestep-v15-turbo-Q8_0.gguf (2.5 GB: the smallest DiT there is), vae-BF16.gguf (0.3 GB); no LM
#   yue2     YUE2_MODEL, YUE2_VAE  Serveurperso/YuE2-GGUF: YuE2-3B-Q8_0.gguf (3.8 GB: the only LM), YuE2-Vae-F32.gguf
#            (0.5 GB); YUE2_REQUEST overrides the request (a short one by default)
#
# n is the command buffer that fails, counted over the whole process (loading included). If it falls in the loading, the
# open fails ("setup"); past the calls' buffers, nothing fails, and on the last call
# no call after it shows the breaker: try another n, or CALLS=<more calls>.
# Env: JOBS, CALLS. Run it under heavy-lock (it builds, then runs models on the GPU):
#   ~/.local/bin/heavy-lock --gpu --mem 12 metal-fail-e2e -- native/test/metal_fail_e2e.sh /tmp/metal-fail-e2e
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
[ "$(uname -s)" = Darwin ] || { echo "SKIPPED: Metal is macOS only"; exit 0; }
[ $# -ge 1 ] || { sed -n 2,30p "$0" >&2; exit 1; }
W=$1; shift
[ -n "$W" ] && [ ! -e "$W" ] || { echo "the work dir must be new: $W" >&2; exit 1; }
SPECS=${*:-llama whisper tts demucs}
HUB=${HF_HUB_CACHE:-${HF_HOME:-$HOME/.cache/huggingface}/hub}

hf() {  # hf <org/repo> <file>: the file's path in the HF cache, or nothing
    find "$HUB/models--${1//\//--}/snapshots" -name "$2" 2>/dev/null | head -1
}
src_dir() { case $1 in llama|tts) echo llama.cpp ;; whisper) echo whisper.cpp ;; demucs) echo stems.cpp ;; acestep) echo acestep.cpp ;; yue2) echo yue2.cpp ;; *) return 1 ;; esac; }
default_n() { case $1 in llama) echo 31 ;; whisper) echo 12 ;; tts) echo 20 ;; demucs) echo 6 ;; *) echo 20 ;; esac; }
models() {  # models <engine>: the driver's model arguments, one a line, or a reason on stderr and status 1
    local m
    case $1 in
        llama)   m=${LLAMA_MODEL:-$(hf Qwen/Qwen3-0.6B-GGUF Qwen3-0.6B-Q8_0.gguf)}; echo "$m" ;;
        whisper) m=${WHISPER_MODEL:-$(hf ggerganov/whisper.cpp ggml-base.en.bin)}
                 [ -n "$m" ] || m=$(hf ggerganov/whisper.cpp ggml-tiny.en.bin); echo "$m" ;;
        tts)     echo "${TTS_MODEL:-$(hf ggml-org/Kokoro-82M-GGUF Kokoro-82M-F32.gguf)}"
                 echo "${TTS_MMPROJ:-$(hf ggml-org/Kokoro-82M-GGUF mmproj-Kokoro-82M-F16.gguf)}" ;;
        demucs)  echo "${DEMUCS_MODEL:-$(hf thepatch/htdemucs-GGUF htdemucs-42M-v1.0-F32.gguf)}" ;;
        acestep) echo "${ACESTEP_TEXT_ENCODER:-$(hf Serveurperso/ACE-Step-1.5-GGUF Qwen3-Embedding-0.6B-Q8_0.gguf)}"
                 echo "${ACESTEP_DIT:-$(hf Serveurperso/ACE-Step-1.5-GGUF acestep-v15-turbo-Q8_0.gguf)}"
                 echo "${ACESTEP_VAE:-$(hf Serveurperso/ACE-Step-1.5-GGUF vae-BF16.gguf)}" ;;
        yue2)    echo "${YUE2_MODEL:-$(hf Serveurperso/YuE2-GGUF YuE2-3B-Q8_0.gguf)}"
                 echo "${YUE2_VAE:-$(hf Serveurperso/YuE2-GGUF YuE2-Vae-F32.gguf)}" ;;
    esac
}

# the sources build.sh needs, and engines-src cloned locally (with each submodule from this tree's copy of it)
mkdir -p "$W/root/engines-src" "$W/out"
cp -R "$ROOT/native" "$W/root/native"
for d in "$ROOT"/fornax-*/native; do mkdir -p "$W/root/$(basename "$(dirname "$d")")"; cp -R "$d" "$W/root/$(basename "$(dirname "$d")")/"; done
c++ -std=c++17 -O1 -g "$HERE/metal_fail_e2e.cpp" -o "$W/out/metal_fail_e2e"
cloned=" "
clone() {  # clone <engine dir>
    local s=$ROOT/engines-src/$1 d=$W/root/engines-src/$1 sub
    case $cloned in *" $1 "*) return ;; esac
    cloned="$cloned$1 "
    [ -d "$s/.git" ] || return 0   # build.sh clones it
    # at the pin, as build.sh would check it out, so that it fetches nothing
    local commit; commit=$(grep "^$1.commit=" "$ROOT/native/engines.properties" | cut -d= -f2-)
    git clone -q --no-checkout "$s" "$d"
    git -C "$d" checkout -q "$commit" || { echo "$s hasn't $commit: run native/build.sh metal there first" >&2; exit 1; }
    if [ -f "$d/.gitmodules" ]; then
        git -C "$d" submodule init -q
        for sub in $(git -C "$d" config --file .gitmodules --get-regexp 'submodule\..*\.path' | awk '{print $2}'); do
            [ -d "$s/$sub" ] && git -C "$d" config "submodule.$sub.url" "$s/$sub"
        done
        git -C "$d" -c protocol.file.allow=always submodule update -q --init --recursive
    fi
}

bad=0
summary=""
for spec in $SPECS; do
    e=${spec%%:*}; ns=${spec#*:}; [ "$ns" = "$spec" ] && ns=$(default_n "$e")
    dir=$(src_dir "$e") || { echo "unknown engine: $e" >&2; exit 1; }
    args=()
    while IFS= read -r m; do args+=("$m"); done < <(models "$e")
    missing=0; for m in "${args[@]}"; do [ -n "$m" ] && [ -f "$m" ] || missing=1; done
    if [ $missing = 1 ]; then echo "$e: SKIPPED: a model isn't there (${args[*]})"; summary+="$e skipped; "; continue; fi
    clone "$dir"
    for n in ${ns//,/ }; do
        case $n in ''|*[!0-9]*) echo "n must be a number: $n" >&2; exit 1 ;; esac
        log=$W/out/$e-$n
        flags="-DGGML_METAL_TEST_FAIL_NTH=$n"
        if ! CMAKE_EXTRA="-DCMAKE_C_FLAGS=$flags -DCMAKE_OBJC_FLAGS=$flags" bash "$W/root/native/build.sh" metal "$e" > "$log.build.log" 2>&1; then
            echo "$e n=$n: BUILD FAILED"; tail -20 "$log.build.log"; bad=1; summary+="$e:$n build failed; "; continue
        fi
        # the hook must be in: a build without it would have nothing fail, and look like n past the end
        grep -q -- "$flags" "$W/root/engines-src/$dir/build-metal/CMakeCache.txt" \
            || { echo "$e n=$n: the define isn't in the build" >&2; exit 1; }
        lib=$W/out/libfornax_$e-$n.dylib
        cp "$W/root/build/native/macos-$(uname -m)-metal/libfornax_$e.dylib" "$lib"
        if "$W/out/metal_fail_e2e" "$e" "$lib" "${args[@]}" > "$log.out" 2> "$log.err"; then
            echo "$e n=$n: $(tail -1 "$log.out")"; summary+="$e:$n ok; "
        else
            echo "$e n=$n: FAILED"; cat "$log.out"; grep -iE "error|fail|status" "$log.err" | head -10; bad=1; summary+="$e:$n FAILED; "
        fi
    done
done
echo "$summary"
exit $bad
