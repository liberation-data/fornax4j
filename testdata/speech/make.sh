#!/usr/bin/env bash
# Makes the speech clips N.mp3 from their scripts N.txt with Fornax4j's own Kokoro (ggml-org/Kokoro-82M-GGUF), voice
# af_heart: each stretch between [pause S] marks spoken by `fornax speak`, then S seconds of silence (0.5 for a bare
# [pause]), joined and encoded as 24 kHz mono MP3. Kokoro has no sampling, so the same model, voice and text give the
# same speech. Run from this folder, on a machine with a GPU:
#   FORNAX="jbang org.fornax4j:fornax-cli:0.3.15" ./make.sh       (or FORNAX=fornax, the default, for one on the PATH)
# Clips are made again only for scripts given as arguments, or all seven without any.
set -euo pipefail
FORNAX=${FORNAX:-fornax}
work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
for n in "${@:-1 2 3 4 5 6 7}"; do
  for i in $n; do
    list=$work/$i.list; : > "$list"; k=0
    # the script as alternating text and pause lengths
    python3 -c 'import re,sys; t=open(sys.argv[1]).read()
for part in re.split(r"(\[pause(?: [0-9.]+)?\])", t):
    m=re.fullmatch(r"\[pause(?: ([0-9.]+))?\]", part)
    if m: print("PAUSE", m.group(1) or "0.5")
    elif part.strip(): print("TEXT", " ".join(part.split()))' "$i.txt" > "$work/$i.parts"
    while read -r kind rest <&3; do   # fd 3: ffmpeg and fornax read stdin, and would eat the parts
      k=$((k + 1)); seg=$work/$i-$k.wav
      if [[ $kind == TEXT ]]; then
        $FORNAX speak "$rest" --voice af_heart --out "$work/raw.wav" > /dev/null
        ffmpeg -v error -i "$work/raw.wav" -ar 24000 -ac 1 -c:a pcm_s16le -y "$seg"   # one format, for the concat
      else
        ffmpeg -v error -f lavfi -i anullsrc=r=24000:cl=mono -t "$rest" -c:a pcm_s16le -y "$seg"
      fi
      echo "file '$seg'" >> "$list"
    done 3< "$work/$i.parts"
    ffmpeg -v error -f concat -safe 0 -i "$list" -ar 24000 -ac 1 -c:a libmp3lame -b:a 64k -map_metadata -1 -y "$i.mp3"
    echo "$i.mp3: $(ffprobe -v error -show_entries format=duration -of csv=p=0 "$i.mp3") s"
  done
done
