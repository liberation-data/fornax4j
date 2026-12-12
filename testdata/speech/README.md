# Speech clips for the tests

Seven clips of synthesized American English speech (2.2 minutes, 337 words as written, 342 as the tests count them with
"X-ray" and "U.I." two words each), and the script of each (`N.txt`: what the clip says, with `[pause S]` marks for S
seconds of silence, 0.5 for a bare `[pause]`). Fornax4j made them with its own text-to-speech: Kokoro 82M (`kokoro`,
`ggml-org/Kokoro-82M-GGUF`), voice `af_heart`, through `fornax speak` of fornax-cli 0.3.15 on Vulkan. Kokoro doesn't
sample, so there is no seed: the same model, voice and text give the same speech. Clips 1 to 6 read the narration of
Fornax4j's first explainer video; clip 7 is a short sentence with a wide spread of sounds.

To make them again, from this folder, on a machine with a GPU and ffmpeg (`make.sh` says how it joins the pauses):

```
FORNAX="jbang org.fornax4j:fornax-cli:0.3.15" ./make.sh      # or ./make.sh 3 for clip 3 alone
```

The speech recognition ITs (`SpeechRecognitionIT`, `SpeechRecognitionProviderIT`, `Gemma4E4bIT`, `fornax-cli`'s
`TranscribeIT` and `TranscribeVadIT`, Studio's `TranscribeIT`) and `scripts/AsrEval.java` transcribe them and score the
result against these exact scripts, and the numbers in the speech-to-text guide come from them. Change a clip and its
script together, then measure again, and keep each `.txt` without a final newline (`.editorconfig`).
