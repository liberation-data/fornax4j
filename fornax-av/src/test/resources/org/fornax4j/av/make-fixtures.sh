#!/usr/bin/env bash
# Makes fornax-av's test fixtures with the system's ffmpeg (any build with libmp3lame, libopus, libvorbis, flac and aac
# encoders): a 440 Hz sine in each format the LGPL build reads, a stereo file with sound on the left only, and an AAC
# file in MP4, which it refuses. Run from the folder to write them to. They are checked in (a few KB each), so the tests
# need no ffmpeg of their own; made with Fedora 45's ffmpeg 9.0.3 (libmp3lame, libopus, libvorbis).
set -euo pipefail
gen() { local rate=$1 secs=$2; shift 2; ffmpeg -hide_banner -loglevel error -y -f lavfi -i "sine=frequency=440:sample_rate=$rate:duration=$secs" -ac 1 -fflags +bitexact -flags:a +bitexact -map_metadata -1 "$@"; }
gen 44100 1 -c:a libmp3lame -b:a 32k tone.mp3
gen 48000 1 -c:a libopus -b:a 16k tone.opus
gen 22050 1 -c:a libvorbis -q:a 0 tone.ogg
gen 8000 0.5 -c:a flac tone.flac
gen 48000 1 -c:a libopus -b:a 16k tone.webm
gen 8000 0.25 -c:a pcm_s16le tone-s16.wav
gen 8000 0.5 -c:a pcm_mulaw tone-mulaw.wav
gen 16000 0.5 -c:a aac -b:a 24k tone.m4a
ffmpeg -hide_banner -loglevel error -y -f lavfi -i "sine=frequency=440:sample_rate=8000:duration=0.25" \
    -filter_complex "[0]asplit[a][b];[b]volume=0[s];[a][s]join=inputs=2:channel_layout=stereo" \
    -fflags +bitexact -flags:a +bitexact -map_metadata -1 -c:a pcm_s16le left-only.wav
