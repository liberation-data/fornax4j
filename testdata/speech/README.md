# Speech clips for the tests

Seven clips of synthesized American English speech (2.2 minutes, 336 words) and the script of each (`N.txt`: the
voice's name on its first line, then what it says, with `[pause]` marks). They are the narration of Fornax4j's first
explainer video, as it was before the video was re-voiced (#834, #846).

The speech recognition ITs (`SpeechRecognitionIT`, `Gemma4E4bIT`, `fornax-cli`'s `TranscribeIT` and
`TranscribeVadIT`, Studio's `TranscribeIT`) and `scripts/AsrEval.java` transcribe them and score the result against
these exact scripts. The numbers in the speech-to-text guide come from them. Don't change a clip or its script without
the other, and keep each `.txt` without a final newline (`.editorconfig`).
