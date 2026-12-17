#!/usr/bin/env bash
# Tests that an engine's log line reaches the terminal made printable (native/fornax_log.h): the function alone on made-up
# lines, under AddressSanitizer, on the CPU, and that llama.cpp's common logger has the same rule (native/patches/llama.cpp/
# 0015), and an engine's own fprintf and fputs to stderr (native/fornax_stderr.h) on made-up lines too; then, for each
# shim built by native/build.sh cpu, that the engine's CMake library has that header in each object (acestep's, stems'),
# and made-up model files opened through the shim as Java would (each is refused, so no model runs) and what it logs
# about them looked at, with FORNAX_VERBOSE and without.
# Needs g++, libasan, and python3 with numpy:  native/test/log.sh [engine ...]
set -u
ulimit -c 1
HERE=$(cd "$(dirname "$0")" && pwd); SRC=${SRC:-$HERE/../../engines-src}; LIBS=${LIBS:-$HERE/../../build/native/linux-$(uname -m)-cpu}; bad=0
OUT=$(mktemp -d) || exit 1
trap 'rm -rf "${OUT:?}"' EXIT   # on an early exit, or a signal, too
F="-std=c++17 -O1 -g -Wall -Werror -fsanitize=address -I$HERE/.."
# The copy in the patch to common/log.cpp, between its markers, to be checked against the one in fornax_log.h.
sed -n '/fornax-printable-begin/,/fornax-printable-end/s/^+//p' "$HERE/../patches/llama.cpp/0015-common-log-printable.patch" \
    > "$OUT/common_printable.h"
grep -q 'printable(const char' "$OUT/common_printable.h" || { echo "common's copy: not found in the patch"; bad=1; }
g++ $F -DCOMMON_PRINTABLE="\"$OUT/common_printable.h\"" "$HERE/log_test.cpp" -o "$OUT/log_test" \
    && "$OUT/log_test" > "$OUT/log_test.out" 2>&1 && echo "printable, and common's copy agrees: $(tail -1 "$OUT/log_test.out")" \
    || { echo "printable: FAILED"; cat "$OUT/log_test.out" 2>/dev/null; bad=1; }
# An engine's own fprintf and fputs to stderr, through native/fornax_stderr.h as build.sh compiles the engines.
g++ $F -include fornax_stderr.h "$HERE/stderr_test.cpp" -o "$OUT/stderr_test" \
    && "$OUT/stderr_test" "$OUT/stderr_test.err" "$OUT/stderr_test.file" > "$OUT/stderr_test.out" 2>&1 \
    && echo "an engine's own stderr lines, printable: $(tail -1 "$OUT/stderr_test.out")" \
    || { echo "an engine's own stderr lines: FAILED"; cat "$OUT/stderr_test.out" 2>/dev/null; bad=1; }

# Made-up files whose contents carry escape sequences around "fornaxprobe", so the engine's log names them when it refuses
# the file: a GGUF naming an architecture no engine knows; a GGUF whose one key has a type that doesn't exist (gguf's own
# error, which every engine that reads GGUF logs through ggml); a tiny model of llama's, made up, whose chat template doesn't
# parse (common's chat code logs the error, quoting the template, through common's own logger); and a missing path (for
# whisper, whose files aren't GGUF; for tts, which common's logger names it in with FORNAX_VERBOSE; and for tts's mmproj,
# after a model that opens: mtmd's error, through common's logger with FORNAX_VERBOSE, as on a terminal too). And what a
# model's reading after its open logs: llama's GGUF header read before any model is (kv, as the server sizes a model); a request's
# JSON schema whose pattern can't be followed, to a tiny model that chats (schema: the conversion warns, quoting it); one
# whose pattern holds a NUL, which ends the grammar made of it early (grammar: llama.cpp's grammar parser quotes it); and
# acestep's LM, which loads in a run, after acestep.cpp set up its backend (lm; with a made-up DiT that opens); and yue2's,
# read again in a run after yue2.cpp set up its backend at the open (lm; a made-up LM that opens, the file then replaced).
# And what the engines print to stderr themselves, not through any logger (native/fornax_stderr.h): acestep's and yue2's
# lines naming a file they can't read, an empty one in a folder whose name carries escape sequences (path; the config,
# being JSON, names it with \u escapes); and stems.cpp's naming a STEMS_THREADS it ignores, which it reads as it sets up
# its backend, before the weights (env; a made-up file naming only its architecture).
ESC=$'\e'; BEL=$'\a'
BAD="${ESC}[2J${ESC}]8;;https://x.example/${BEL}fornaxprobe${ESC}]8;;${ESC}\\"
le() { local n=$1 w=$2 i; for ((i = 0; i < w; i++)); do printf "\\x$(printf %02x $(((n >> (8 * i)) & 255)))"; done; }
{ printf GGUF; le 3 4; le 0 8; le 1 8; le 20 8; printf general.architecture; le 8 4; le ${#BAD} 8; printf %s "$BAD"; } > "$OUT/arch.gguf"
{ printf GGUF; le 3 4; le 0 8; le 1 8; le ${#BAD} 8; printf %s "$BAD"; le 99 4; } > "$OUT/key.gguf"
MISSING="$OUT/fornaxprobe${ESC}[31m.bin"
PDIR="$OUT/fornaxprobe${ESC}[2J${ESC}]8;;x${BEL}"; mkdir -p "$PDIR" && : > "$PDIR/empty.gguf"
json() { local s=${1//$ESC/\\u001b}; printf %s "${s//$BEL/\\u0007}"; }   # a path with these two, as a JSON string's text
{ printf GGUF; le 3 4; le 0 8; le 1 8; le 20 8; printf general.architecture; le 8 4; le 8 8; printf htdemucs; } > "$OUT/htdemucs.gguf"
python3 -I "$HERE/log_gguf.py" "$SRC/llama.cpp/gguf-py" "$OUT/template.gguf" "{{ fornaxprobe $BAD }}" \
    || { echo "template.gguf: not made (python3 with numpy, and $SRC/llama.cpp/gguf-py, are needed)"; bad=1; }
python3 -I "$HERE/log_gguf.py" "$SRC/llama.cpp/gguf-py" "$OUT/schema.gguf" \
    $'{% for m in messages %}<|im_start|>{{ m.role }}\n{{ m.content }}<|im_end|>\n{% endfor %}<|im_start|>assistant\n' \
    || { echo "schema.gguf: not made"; bad=1; }
python3 -I "$HERE/log_gguf.py" "$SRC/llama.cpp/gguf-py" "$OUT/dit.gguf" --acestep-dit || { echo "dit.gguf: not made"; bad=1; }
python3 -I "$HERE/log_gguf.py" "$SRC/llama.cpp/gguf-py" "$OUT/yue2lm.gguf" --yue2-lm || { echo "yue2lm.gguf: not made"; bad=1; }
SCHEMA='{"messages": [{"role": "user", "content": "hi"}], "max_tokens": 1,
         "json_schema": {"type": "string", "pattern": "^[\\q\u001b[2J\u001b]8;;https://x.example/\u0007fornaxprobe]$"}}'
GRAMMAR='{"messages": [{"role": "user", "content": "hi"}], "max_tokens": 1,
          "json_schema": {"type": "string", "pattern": "^\u001b\\[2J\u001b\\]8;;https://x\\.example/\u0007fornaxprobe\u0000$"}}'

g++ -std=c++17 -O1 -g -I"$HERE/.." "$HERE/log_shim.cpp" -ldl -o "$OUT/log_shim" || exit 1
for e in ${@:-llama tts whisper demucs acestep yue2}; do
    lib=$LIBS/libfornax_$e.so
    [ -f "$lib" ] || { echo "$e: $lib not built, not run"; bad=1; continue; }
    # The engine's CMake library, compiled with native/fornax_stderr.h forced in (native/patches/<engine>/0020): none of its
    # objects calls fprintf itself, as one compiled without it does (a formatted line to stderr). The shim's own copy of an
    # inline function may be the one linked, so a probe alone can pass without the patch.
    a=; case $e in demucs) a=$SRC/stems.cpp/build-cpu/libstems_core.a ;; acestep) a=$SRC/acestep.cpp/build-cpu/libacestep-core.a ;; esac
    if [ -n "$a" ]; then
        direct=$(nm -A -u "$a" 2>/dev/null | grep -E ' U (fprintf|__fprintf_chk)$')
        if [ ! -f "$a" ]; then echo "$e, CMake library: FAILED, $a not built"; bad=1
        elif [ -n "$direct" ]; then echo "$e, CMake library: FAILED, compiled without native/fornax_stderr.h:"; echo "$direct" | head -3; bad=1
        else echo "$e, CMake library: no object calls fprintf but through native/fornax_stderr.h"; fi
    fi
    case $e in
        llama) probes="arch key template kv schema grammar" ;;
        acestep|yue2) probes="key lm path" ;;
        demucs) probes="key env" ;;
        tts) probes="arch key missing mmproj" ;;
        whisper) probes=missing ;;
        *) probes=key ;;
    esac
    for p in $probes; do
        f=$OUT/$p.gguf; [ $p = missing ] || [ $p = mmproj ] && f=$MISSING; [ $p = kv ] || [ $p = lm ] && f=$OUT/key.gguf; [ $p = grammar ] && f=$OUT/schema.gguf
        [ $p = path ] && f=$PDIR/empty.gguf; [ $p = env ] && f=$OUT/htdemucs.gguf
        jf=$(json "$f")
        k=$e; [ $p = kv ] && k=llama_kv
        req=; [ $p = schema ] && req=$SCHEMA; [ $p = grammar ] && req=$GRAMMAR; [ $p = lm ] && req='{"caption": "fornax"}'
        case $e in
            llama|tts|whisper) arg=$f; [ $p = mmproj ] && arg="$OUT/schema.gguf|$f" ;;
            demucs) arg="{\"model\":\"$jf\"}" ;;
            acestep) arg="{\"text_encoder\":\"$jf\",\"dit\":\"$jf\",\"vae\":\"$jf\"}"
                     [ $p = lm ] && arg="{\"text_encoder\":\"$jf\",\"dit\":\"$OUT/dit.gguf\",\"vae\":\"$jf\",\"lm\":\"$jf\"}" ;;
            yue2) arg="{\"model\":\"$jf\",\"vae\":\"$jf\"}"
                  [ $p = lm ] && arg="{\"model\":\"$OUT/yue2.lm.gguf\",\"vae\":\"$jf\"}" ;;
        esac
        [ -f "$f" ] || [ $p = missing ] || [ $p = mmproj ] || continue
        for v in "" 1; do   # quiet, then FORNAX_VERBOSE
            err=$OUT/$e.$p.$v.err; what="$e, $p${v:+, verbose}"; swap=()
            if [ $e = yue2 ] && [ $p = lm ]; then   # the LM it opens, then key.gguf over it before the run reads it again
                cp "$OUT/yue2lm.gguf" "$OUT/yue2.lm.gguf" && cp "$f" "$OUT/yue2.next" && swap=("$OUT/yue2.next" "$OUT/yue2.lm.gguf")
            fi
            envs=(); [ $p = env ] && envs=("STEMS_THREADS=$BAD")
            env -u FORNAX_VERBOSE -u STEMS_THREADS ${v:+FORNAX_VERBOSE=1} "${envs[@]}" "$OUT/log_shim" "$lib" "$k" "$arg" ${req:+"$req"} "${swap[@]}" > "$OUT/$e.out" 2> "$err"
            # refused as expected, or ran (not "refused (unexpected)": the open that should have worked)
            if ! grep -q ": refused$\|: ran$" "$OUT/$e.out"; then echo "$what: FAILED"; cat "$OUT/$e.out"; bad=1
            elif ! grep -aq fornaxprobe "$err"; then echo "$what: FAILED, nothing logged names the file"; bad=1
            elif grep -a fornaxprobe "$err" | LC_ALL=C grep -aq $'[\x01-\x08\x0b-\x1f\x7f]\|\xc2[\x80-\x9f]'; then
                echo "$what: FAILED, a line naming the file reaches the terminal with control characters:"
                grep -a fornaxprobe "$err" | cat -v | head -5; bad=1
            else echo "$what: $(grep -ac fornaxprobe "$err") line(s) naming the file, printable"; fi
        done
        if [ $p = mmproj ]; then   # mtmd's error, with FORNAX_VERBOSE, through common's logger: its colour reset on a terminal
            FORNAX_VERBOSE=1 python3 -I "$HERE/log_pty.py" "$OUT/log_shim" "$lib" $k "$arg" > "$OUT/$e.pty" 2>&1
            if grep -aq $'failed to load mmproj[^\e]*\e\[0m' "$OUT/$e.pty"; then echo "$e, mmproj, verbose, on a terminal: through common's logger"
            else echo "$e, mmproj, verbose, on a terminal: FAILED, mtmd's error isn't common's logger's:"
                 grep -a 'failed to load mmproj' "$OUT/$e.pty" | cat -v | head -2; bad=1; fi
        fi
    done
    # acestep's and yue2's: a second open leaves the engine's logger in place (which collapses a line repeated, and yue2's
    # drops debug lines), the shim's sitting behind it. A model that opens (acestep's run on it, which sets up its backend),
    # then a file whose magic is an escape sequence, twice: gguf logs the same one line each time, which the engine's logger
    # shows once.
    if [ $e = acestep ] || [ $e = yue2 ]; then
        printf '\e[2Jfornaxprobe' > "$OUT/magic.gguf"; m=$OUT/magic.gguf
        case $e in
            acestep) first="{\"text_encoder\":\"$m\",\"dit\":\"$OUT/dit.gguf\",\"vae\":\"$m\",\"lm\":\"$m\"}"   # its backend: in a run
                     again="{\"text_encoder\":\"$m\",\"dit\":\"$m\",\"vae\":\"$m\"}"; req='{"caption": "fornax"}' ;;
            yue2)    first="{\"model\":\"$OUT/yue2lm.gguf\",\"vae\":\"$m\"}"; again="{\"model\":\"$m\",\"vae\":\"$m\"}"; req= ;;
        esac
        env -u FORNAX_VERBOSE "$OUT/log_shim" "$lib" $e "$first" --reopen "$again" ${req:+"$req"} > "$OUT/$e.out" 2> "$OUT/$e.reopen.err"
        n=$(grep -ac 'invalid magic' "$OUT/$e.reopen.err")
        if ! grep -q "reopened, refused twice" "$OUT/$e.out"; then echo "$e, reopen: FAILED"; cat "$OUT/$e.out"; bad=1
        elif [ "$n" != 1 ]; then echo "$e, reopen: FAILED, the line repeated is shown $n times, not once (the engine's logger replaced)"; bad=1
        elif grep -a 'invalid magic' "$OUT/$e.reopen.err" | LC_ALL=C grep -aq $'[\x01-\x08\x0b-\x1f\x7f]'; then
            echo "$e, reopen: FAILED, with control characters"; bad=1
        else echo "$e, reopen: the line repeated shown once, printable"; fi
    fi
done
exit $bad
