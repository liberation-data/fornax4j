---
title: Speech to text
description: Transcribe audio from Java or the fornax command with Whisper through whisper.cpp, with a start, end and probability for every word, and write word timings, SRT or WebVTT subtitles; or with Qwen3-ASR or LFM3-Audio through llama.cpp, faster, as text alone.
---

`fornax-whisper` turns speech into text through [whisper.cpp](https://github.com/ggml-org/whisper.cpp). Every word comes
with its own start and end time and a probability, which is what captions, lyric titles and editing to the word need.
The class is `WhisperModel`.

## Transcribe a file

```sh
fornax pull whisper-large-v3-turbo    # by the name in Fornax4j's catalogue
```

<!-- snippet: SpeechToText#transcribe -->
```java
import org.fornax4j.Audio;
import org.fornax4j.whisper.Transcript;
import org.fornax4j.whisper.WhisperModel;

import java.io.File;

try (var stt = new WhisperModel(WhisperModel.Weights.LARGE_V3_TURBO)) {
    Transcript t = stt.transcribe(Audio.readWav(new File("talk.wav")));
    System.out.println(t.text());
    for (Transcript.Word w : t.words())
        System.out.printf("%6.2f %6.2f %4.2f %s%n", w.start(), w.end(), w.probability(), w.text());
}
```

Any `Audio` works: Fornax4j mixes it to mono and resamples it to Whisper's 16 kHz. `Audio.readWav` reads 8, 16, 24 and
32-bit PCM and float WAV files. For MP3 and other formats, convert first (`ffmpeg -i in.mp3 in.wav`). If you already
have 16 kHz mono samples, pass the `float[]` straight to `transcribe(pcm, options, listener)`.

A `Transcript` has:

- `text`: everything Whisper heard, with its punctuation;
- `language`: the language it transcribed, detected unless you gave one;
- `segments`: phrases or sentences, each with `start`, `end`, `text` and its `words`;
- `words()`: every `Word` in order, with `start`, `end`, `text` and `probability`. Punctuation stays attached to the
  word before it ("Hello,"). A low probability flags a word the model was unsure of.

Times are in seconds from the start of the audio. Word times never go backwards: each word starts at or after the end
of the one before.

## Subtitles and word timings

<!-- snippet: SpeechToText#subtitles -->
```java
Files.writeString(Path.of("talk.srt"), t.srt());          // one cue per segment
Files.writeString(Path.of("talk.vtt"), t.vtt());          // WebVTT
Files.writeString(Path.of("talk.words.tsv"), t.wordsTsv()); // start <TAB> end <TAB> word, one word per line
```

## How words are timed

Whisper itself predicts timestamps only every few seconds. Fornax4j times each word in two steps:

1. **DTW alignment.** A few of the decoder's attention heads line text up with audio. whisper.cpp runs dynamic time
   warping over them, which puts each token on a 20 ms audio frame. A word starts at its first token and ends where the
   next word starts. Every `Weights` entry knows its model's alignment heads.
2. **Onto the voice.** Alignment drifts at pauses: a word after a pause starts a little late, and the word before a
   pause would run on into it. Where the audio has silence (35 dB below its loud level), Fornax4j moves a word's start to
   where the voice starts and its end to where the voice stops. Speech over music, with no silence, is left as DTW
   placed it.

On 55 s of synthesized narration (eleven sentences, a known gap between each), sentence starts landed within 0.03 s of
the true onset on average (at most 0.12 s), and sentence ends within 0.08 s (at most 0.2 s).

For a model file that isn't one of the `Weights`, give its alignment heads, or `Alignment.NONE` to time words from
Whisper's timestamp tokens instead. Those are rougher: in the same test, starts were up to 0.5 s off and ends ran into
the next sentence.

<!-- snippet: SpeechToText#files -->
```java
new WhisperModel("/models/ggml-small.en.bin", WhisperModel.Alignment.SMALL_EN);
new WhisperModel("/models/ggml-custom.bin");                 // no DTW
new WhisperModel("/models/ggml-small.bin", WhisperModel.Alignment.SMALL, false);   // on the CPU
```

On a machine with no GPU, running on the CPU also needs `-Dfornax.allowCpu=true` (or `FORNAX_ALLOW_CPU=true`): otherwise
Fornax4j refuses to load its GPU build there ([Fornax says it found no GPU](/docs/gpu-drivers/#fornax-says-it-found-no-gpu)).

DTW needs whisper.cpp's flash attention off, so Fornax4j turns it off for a model with alignment heads. That costs some
speed: about 50% longer than without DTW in the test above.

<a id="the-models-fornax-knows-by-name"></a>

## The models Fornax4j knows by name

`WhisperModel.Weights` names the files from whisper.cpp's own repository on Hugging Face (`ggerganov/whisper.cpp`).
`new WhisperModel(Weights)` finds the file in the Hugging Face cache; if it isn't there, it fails with the
command that fetches it. `Weights.named("base.en")` finds one by name.

The path can also be a [model reference](/docs/guides/models/#by-reference) or a catalogue alias, downloaded on first
use. One that names a `Weights` file gets that entry's alignment:

<!-- snippet: SpeechToText#references -->
```java
new WhisperModel("whisper-base.en");                                   // an alias, with DTW
new WhisperModel("ggerganov/whisper.cpp:ggml-large-v3-turbo-q8_0.bin");  // a file in a repo, with DTW
new WhisperModel("ggerganov/whisper.cpp:ggml-small.en.bin", WhisperModel.Alignment.SMALL_EN);
```

| `Weights` | File | Size | Notes |
|---|---|---|---|
| `LARGE_V3_TURBO` | `ggml-large-v3-turbo-q5_0.bin` | 574 MB | the default: 99 languages, close to large-v3's accuracy, much faster |
| `LARGE_V3_TURBO_Q8_0` | `ggml-large-v3-turbo-q8_0.bin` | 874 MB | the same model at 8 bits |
| `BASE_EN` | `ggml-base.en.bin` | 148 MB | English only, small and fast |

Any other ggml Whisper model works too: pass its path (and its `Alignment` for DTW). The Whisper weights are MIT
licensed.

## Options

`WhisperModel.Options` is a record. `Options.DEFAULT` detects the language and decodes with a beam of 5, the way
whisper.cpp's CLI does.

<!-- snippet: SpeechToText#options -->
```java
var options = WhisperModel.Options.DEFAULT
        .withLanguage("de")             // null or "auto" detects it; an English-only model always transcribes English
        .withTranslate(true)            // German speech, English text
        .withInitialPrompt("Fornax, ggml, ComfyUI")   // names and spellings to expect
        .withBeamSize(1)                // greedy: faster; 5 (the default) is a little more accurate
        .withThreads(8)                 // 0 or less is whisper.cpp's default
        .withTemperature(-1)            // below 0 is the default: 0, raised when a window fails its checks
        .withVad(WhisperModel.VadWeights.SILERO_V6_2_0);   // transcribe only the speech (see below)
```

large-v3-turbo was trained to transcribe, not to translate, so it translates poorly; for translation, use a full
large or medium model.

The rest of the options decide what Whisper does when a 30 s window goes wrong. The defaults are whisper.cpp's.

| Option | Default | What it does |
|---|---|---|
| `vad` | none | a `Vad`: transcribe only the speech that voice activity detection finds |
| `conditionOnPreviousText` | `true` | prompt each 30 s window with the text before it, which keeps spelling, punctuation and casing consistent |
| `temperatureIncrement` | `0.2` | when a window fails one of the two checks below, decode it again this much hotter, up to 1.0 (0 never retries; more than 0 and under 0.001 is refused) |
| `entropyThreshold` | `2.4` | fail a window whose last 32 tokens have less entropy than this: repetitive text (the most is ln 32, about 3.47) |
| `logProbThreshold` | `-1` | fail a window whose average token log-probability is below this |
| `noSpeechThreshold` | `0.6` | drop a window more likely than this to be silence that also fails the log-probability check |
| `suppressNonSpeech` | `false` | never output non-speech tokens (♪, brackets, quotes, ...) |

Each window of a transcription can draw on the text before it, but one transcription never draws on another, so
transcribing the same audio twice gives the same text.

## Silence, music and repeated lines

In long silence, or under music with no voice, Whisper can hallucinate. Most often it repeats the last line it heard
until the audio ends, or writes "Thank you." The line usually comes from the window before: its text is the prompt
for the next window.

Voice activity detection (VAD) fixes this at the source. [Silero VAD](https://github.com/snakers4/silero-vad) finds the
speech first, and Whisper hears only that: the speech segments joined, with 0.1 s of silence between them. Times in
the `Transcript` are still on the original audio. Fornax4j maps the DTW word times back itself, because whisper.cpp maps
only its own timestamps. The VAD model is under 1 MB and runs on the CPU. It is the catalogue's `silero-vad`, and
`fornax transcribe --vad` uses it, pulling it first if need be:

```sh
fornax pull silero-vad
fornax transcribe interview.wav --vad
```

<!-- snippet: SpeechToText#vad -->
```java
var options = WhisperModel.Options.DEFAULT.withVad(WhisperModel.VadWeights.SILERO_V6_2_0);
// or a file, with whisper.cpp's VAD settings to tune
var tuned = WhisperModel.Options.DEFAULT.withVad(WhisperModel.Vad.of("/models/ggml-silero-v6.2.0.bin")
        .withThreshold(0.5f)            // speech probability for a 32 ms frame to count as speech
        .withMinSpeechMs(250)           // shorter speech is dropped
        .withMinSilenceMs(100)          // this much silence ends a segment
        .withSpeechPadMs(30));          // padding either side of each segment
```

`VadWeights` names `SILERO_V6_2_0` (the version whisper.cpp's README uses) and `SILERO_V5_1_2`. whisper.cpp keeps the
first VAD model it loads until the `WhisperModel` is closed.

The test case was a song's vocal stem (189 s). After the last lyric, at 158 s, the rest is near-silence and a few
held notes. With the defaults, large-v3-turbo wrote "Oh, what do you want me to kill me?" 24 times from 160 s to the
end. Each option on its own, scored against the 29 vocal onsets before 158 s:

| Options | Outro (after 158 s) | Word start vs onset: median | Within 100 ms |
|---|---|---|---|
| defaults | the line 24 times (217 words) | 28 ms | 84% |
| `withVad(SILERO_V6_2_0)` | nothing | 28 ms | 88% |
| `withConditionOnPreviousText(false)` | "Thank you." | 28 ms | 84% |
| `withEntropyThreshold(2.8f)` | ". . . Thank you." | 28 ms | 84% |
| `withSuppressNonSpeech(true)` | "Thank you." twice | 26 ms | 92% |

All of them stop the repeats. They differ in what else they change:

- **VAD** keeps the text and its punctuation, and is faster, since Whisper decodes less audio. It's the one to use
  for songs, stems, and recordings with long pauses. It isn't the default because it needs the extra model file.
- **`conditionOnPreviousText(false)`** costs nothing to set up, but without the text before it each window punctuates
  on its own, so sentences sometimes run together ("a multi-state sin How the hell"). Speech without long silences
  doesn't need it.
- **A higher `entropyThreshold`** kept the lyrics word for word here. A song's real refrains are repetitive too,
  though, and a window that fails is decoded again, hotter and less accurately, so raise it with care.
- **`suppressNonSpeech(true)`** also stopped the repeats, but it changed more than the symbols it suppresses: most
  commas and full stops went, and "ten" became "10".

## Progress and streaming

A `Listener` hears about the transcription as it runs, on the calling thread: `progress(percent)`, and each
`segment(segment)` once Whisper has finished it, with its words. The call still returns the whole `Transcript`.

<!-- snippet: SpeechToText#listener -->
```java
Transcript t = stt.transcribe(audio, WhisperModel.Options.DEFAULT, new WhisperModel.Listener() {
    @Override public void progress(int percent) { System.out.printf("%d%%%n", percent); }
    @Override public void segment(Transcript.Segment s) { System.out.println(s.text()); }
});
```

The last word of a streamed segment may end a little later in the returned transcript, which can time it against the
next segment. `cancel()`, from another thread (or from the listener), stops a call, which then throws
`CancellationException`. An exception thrown by the listener stops the call too, and comes back as the cause.

With fornax-api, `transcribeAsync(samples, sampleRate, language, progress)` tells a `Progress` in seconds of the audio
heard, of its whole length ("34 s of 120 s"), with the time left at the call's own pace, from Whisper's percent or
the pieces Qwen3-ASR and LFM3-Audio hear; before that, while it waits for the model or loads it. Cancelling the future
stops the transcription. From a Fornax4j Server it is the same: the server streams the transcription
([Streamed transcriptions](/docs/guides/openai-server/#streamed-transcriptions)), so its progress reaches you and a
cancel stops the server's work. A server from before that answers whole: then nothing is told, and a cancel only
hangs up.

## Live transcription

`Transcriber.listen` writes down speech as it arrives, from a microphone or a call, for captions, dictation and voice
agents, where waiting for the whole recording is too late. You feed it audio in pieces, at any rate (20 ms at a time
is usual), and a callback is told what is heard:

- **`SpeechStarted`** and **`SpeechEnded`**, as soon as the voice detector hears them. Silero VAD runs on every 32 ms
  frame, on the CPU, so silence is never given to Whisper.
- **`Partial`**: Whisper's best guess while speech goes on, read again about every 400 ms (turn them off with
  `withInterim(false)`). A slow callback gets the latest one; the ones it missed are dropped.
- **`Final`**: a settled piece, with its words timed and each with its probability. Every Final is given.
- **`Failed`**: the model failed, or the stream fell too far behind the audio. It is the last event.

Every time is in seconds from the start of the stream, counted in the audio fed, not the clock.

<!-- snippet: SpeechToText#listen -->
```java
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.ListenEvent;
import org.fornax4j.api.ListenOptions;
import org.fornax4j.api.TranscriptionStream;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.TargetDataLine;
import java.util.List;

var format = new AudioFormat(48_000, 16, 1, true, false);   // the microphone: 48 kHz, 16-bit, mono
try (Fornax fornax = Fornax.open(FornaxConfig.local());     // in-process: a server can't listen yet
     TargetDataLine mic = AudioSystem.getTargetDataLine(format)) {
    mic.open(format);
    mic.start();
    var options = ListenOptions.of(48_000).withLanguage("en").withVocabulary(List.of("Fornax4j", "Vulkan"));
    try (TranscriptionStream stream = fornax.transcriber("whisper-base.en").listen(options, event -> {
        switch (event) {
            case ListenEvent.Partial p -> System.out.print("\r... " + p.text());
            case ListenEvent.Final f -> System.out.println("\r" + f.transcription().text()
                    + (f.endOfSpeech() ? "   [your turn]" : ""));
            case ListenEvent.Failed x -> x.error().printStackTrace();
            default -> { }   // SpeechStarted, SpeechEnded
        }
    })) {
        byte[] pcm = new byte[48_000 / 50 * 2];   // 20 ms
        int read;
        while (!stopped() && (read = mic.read(pcm, 0, pcm.length)) > 0) {
            float[] samples = new float[read / 2];   // a short read at the end: only what came
            for (int i = 0; i < samples.length; i++)
                samples[i] = (short) ((pcm[2 * i + 1] << 8) | (pcm[2 * i] & 0xff)) / 32768f;
            stream.feed(samples);
        }
        stream.finish().join();   // what was said since the last Final
    }
}
```

**Endpointing.** After `endpointingMs` of silence (500 by default), the speech so far is settled as a Final with
`endOfSpeech` true: for a voice agent, the speaker's turn is over. Whisper read it once, ahead of time, as the
silence began, so the Final comes as soon as the silence is long enough. `withEndpointingMs(null)` turns endpointing
off: speech is then settled only when 30 s of it fill Whisper's window (cut at the end of a word, with `endOfSpeech`
false) and when you call `finish()`.

**Finishing a turn.** `finish()` settles what has been fed so far, as a Final with `endOfSpeech` false, and its future
completes once your callback has had it. The stream goes on, so call it at the end of each turn your application
decides on itself (a push-to-talk button let go), and once more before `close()` to keep the last words. `close()`
drops whatever is under way.

**Language and vocabulary.** `withLanguage("en")` fixes the language; without it (or with `"auto"`) Whisper detects
it, and keeps the one it heard in the first Final with two seconds of speech. `withVocabulary` lists names and terms
to spell as given: they go into Whisper's prompt after the text said so far, so they are a hint, not a rule.

**Memory.** An open stream holds its window and up to 30 s of audio it hasn't read yet against the `Fornax`'s memory
budget, as a call holds its own memory (about 19 MB at 16 kHz, 27 MB at 48 kHz, beside the model), and gives it back
when it closes. Between readings the model is free for other calls. A stream that falls 30 s behind fails rather
than grow without bound.

**Keeping up.** A model starved of its GPU or CPU, by another job on the machine, gives no events, which looks like
silence. `stream.backlog()` says how far behind the audio it is: the audio fed that it hasn't heard yet, near zero on a
stream that keeps up, through speech and silence alike. To be told it as it goes, open the stream with
`withProgress(Duration.ofSeconds(1), p -> ...)`: each `ListenProgress` has the `backlog()` and how far into the audio
the stream has heard (`processed()`), on the events' thread, and it comes even while the model is stuck in a long
read. Like the event callback, the listener should return quickly, and one that throws fails the stream; a listener
that falls behind is given the latest report, once. Once the stream is closed or has failed, the backlog is zero. A
listener with a threshold can show "listening is slow" well before the stream falls the 30 s behind that fails it.

**What it needs.** The Whisper models only, and in-process only for now: a Fornax4j Server's client refuses `listen`
with `UnsupportedByServerException`, and Qwen3-ASR and LFM3-Audio with `UnsupportedCapabilityException`. The voice
detector is the catalogue's `silero-vad` (under 1 MB), downloaded with the model where downloads are allowed; where
they aren't, `fornax pull silero-vad` first. Every reading is greedy (a beam of one), so Partials and Finals come from
the same decoder and settle quickly.

## Speed

On the Radeon 8060S with Vulkan, large-v3-turbo transcribes 55 s of narration (107 words) in about 1.8 s with a beam
of 5 (31× real time, 60 words a second), and in about 1.1 s greedy (52×, 100 words a second). The model loads in
under half a second once it is in the page cache.

## Qwen3-ASR through llama.cpp

Whisper isn't the only way. Qwen3-ASR is a speech recognition model in the form llama.cpp's `mtmd` runs: a small Qwen3
language model with an audio encoder in its mmproj. `LlamaModel` loads it like a vision model, and a user message
carries `Audio` instead of an image. It gives text only: no word timings, segments or subtitles.

```sh
fornax pull qwen3-asr-0.6b    # the model and its mmproj, the audio encoder
```

<!-- snippet: SpeechToText#qwen3asr -->
```java
import org.fornax4j.llama.LlamaModel;
import org.fornax4j.llama.LlamaModel.Message;

import java.util.List;

try (var asr = new LlamaModel(LlamaModel.Weights.QWEN3_ASR_0_6B)) {
    var greedy = LlamaModel.Options.DEFAULT.withTemperature(0).withMaxTokens(1024);
    Audio talk = Audio.readWav(new File("talk.wav"));     // any rate and channels: resampled to 16 kHz mono
    String text = asr.chat(List.of(Message.user("Transcribe audio to text", talk)), greedy).text();
    System.out.println(text);
}
```

Any `Audio` works: `LlamaModel` mixes it to mono and resamples it to the rate the encoder takes (`audioSampleRate()`,
16 kHz). `supportsAudio()` says whether a loaded model takes audio; Qwen3-ASR's mmproj has no vision encoder, so it
takes no images. The model writes the language it heard before the transcript (`language English<asr_text>...`). Its
chat template marks that part as reasoning, so `chat` returns the transcript alone. Run it at temperature 0, and ask
with "Transcribe audio to text", as llama-server's transcription endpoint does (the prompt made little difference
here). Unlike Whisper, which works through 30 s windows, it takes the whole clip into its context, at 13 tokens a
second of audio, and the transcript it writes shares that context, so a long recording needs a context to match
(8192 tokens, the default, holds about eight minutes of speech with its transcript) and a `maxTokens` to match (1024
is about five minutes of speech), or cutting into pieces first. `Audio.splitAtPauses(maxSeconds)` cuts it: each piece
at most that long, cut where the sound is quietest in the last quarter of its span, so that a cut falls between words.

<!-- snippet: SpeechToText#qwen3asrlong -->
```java
var text = new StringBuilder();
for (Audio piece : talk.splitAtPauses(240))     // at most 4 minutes each, cut where it's quietest
    text.append(asr.chat(List.of(Message.user("Transcribe audio to text", piece)), greedy).text().strip()).append(' ');
```

That is what `fornax transcribe` and Fornax4j Studio do with Qwen3-ASR, through `SpeechRecognition` in `fornax-llama`,
which your code can call too: `SpeechRecognition.transcribe(asr, talk, null).text()`, with the model loaded at
`SpeechRecognition.CONTEXT`. On the seven speech clips of the tests (`testdata/speech`, Kokoro's speech) joined twice
over (4.3 minutes, two pieces), Qwen3-ASR 0.6B's word error rate was 5.1%, against 2.9% for the clips one at a time
(below), in 7.3 s on the Radeon 8060S. Most of the difference is one word: over the long audio it heard "Fornax" as
"Fornac" each time. `TranscribeIT` in `fornax-cli`
runs it (`./gradlew :fornax-cli:test --tests '*TranscribeIT' -Pfornax.backend=vulkan`, with the model downloaded).

`new LlamaModel("qwen3-asr-0.6b")` loads it by its catalogue alias, with its mmproj, as `fornax pull qwen3-asr-0.6b`
fetches it.

`chatJson` takes audio as an `{"type": "audio", "index": i}` part with `chatJson(request, images, audio, onContent)`,
or as an OpenAI `input_audio` part holding a WAV, MP3 or FLAC file, which llama.cpp decodes and resamples itself (as
`llama-mtmd-cli --audio` reads a file). There `reasoning_content` holds the language:

<!-- snippet: SpeechToText#qwen3asrjson -->
```java
String mp3 = Base64.getEncoder().encodeToString(Files.readAllBytes(Path.of("talk.mp3")));
String reply = asr.chatJson("""
    {"messages": [{"role": "user", "content": [
        {"type": "input_audio", "input_audio": {"data": "%s", "format": "mp3"}},
        {"type": "text", "text": "Transcribe audio to text"}]}],
     "temperature": 0, "max_tokens": 1024}""".formatted(mp3), null);
```

`LlamaModel.Weights` has `QWEN3_ASR_0_6B` and `QWEN3_ASR_1_7B` (both Q8_0, Apache-2.0). A model with slots, and a
model whose mmproj has no audio encoder, refuse audio. So does any model when the clip comes to fewer than two samples
at `audioSampleRate()` (for instance 5 samples at 44.1 kHz), which llama.cpp can't take.

### Against Whisper

The tests' seven speech clips (`testdata/speech`, 2.2 minutes, 342 words of American English spoken by Fornax4j's own
Kokoro, voice `af_heart`) were transcribed with each model and scored against their scripts: word error rate in lower
case, without punctuation. The numbers are measured on Kokoro's speech, which is clearer than most recordings, so
expect higher rates on your own audio. The scripts spell names as the voice says them ("Comfy U.I.", "Embaybel", "four
J dot org"), and most of every model's errors are names: "Fornax" in the last clip, "Embaybel", and "Comfy U.I." written as
"Comfy UI". Times are per clip,
warm, without loading; Radeon 8060S (Strix Halo), Vulkan.

| Model | WER | Time per clip | Speed |
|---|---|---|---|
| Whisper large-v3-turbo (q5_0), beam 5, word timings | 3.5% (12 words) | 1.09 s | 17× real time |
| Whisper large-v3-turbo (q5_0), greedy, word timings | 3.5% (12 words) | 0.92 s | 20× real time |
| Qwen3-ASR 0.6B (Q8_0) | 2.9% (10 words) | 0.51 s | 36× real time |
| Qwen3-ASR 1.7B (Q8_0) | 4.1% (14 words) | 1.01 s | 18× real time |

Whisper stays the default: it is about as accurate here, and it times every word. Qwen3-ASR 0.6B is about twice as
fast and made two fewer errors; on both, nearly all errors are names, and the few ordinary words missed are of the
kind of "weights" heard as "waits". Whisper's times include its DTW word timing, which costs
it about a third (see [How words are timed](#how-words-are-timed)). On the same files, Fornax4j's Qwen3-ASR transcripts
are the same as `llama-mtmd-cli`'s at temperature 0. To rerun the comparison, from the repository root, with ffmpeg
on the `PATH` and the models downloaded:

```sh
native/build.sh vulkan llama whisper
./gradlew :fornax-api:jar :fornax-gpu-arbiter:jar :fornax-core:jar :fornax-llama:jar :fornax-whisper:jar
V=$(sed -n 's/^version=//p' gradle.properties)
CP=fornax-api/build/libs/fornax-api-$V.jar:fornax-gpu-arbiter/build/libs/fornax-gpu-arbiter-$V.jar:fornax-core/build/libs/fornax-core-$V.jar:fornax-llama/build/libs/fornax-llama-$V.jar:fornax-whisper/build/libs/fornax-whisper-$V.jar
J="java --enable-native-access=ALL-UNNAMED -Dfornax.library.path=$PWD/build/native/linux-x86_64-vulkan -cp $CP scripts/AsrEval.java"
$J whisper large-v3-turbo        # beam 5; add 1 for greedy
$J llama qwen3-asr-0.6b          # or qwen3-asr-1.7b
```

## LFM3-Audio through llama.cpp

LiquidAI's LFM3-Audio 2B (`LlamaModel.Weights.LFM3_AUDIO`, Q8_0 with its F16 mmproj) is an audio chat model that both
hears and speaks; the catalogue offers its hearing as `lfm3-audio-asr` (Fornax4j Studio's `transcription:lfm3-audio`),
and its voice as the speech set `lfm3-audio` ([Text to speech](/docs/guides/speech/)), from the same two files. Like
Qwen3-ASR it gives text alone, with no word times. Its weights are under the LFM Open License v1.0, which isn't open
source: no commercial use by an organisation with US$10M or more in annual revenue.

```sh
fornax pull lfm3-audio-asr                                  # the model and its mmproj
fornax transcribe talk.wav --model lfm3-audio-asr
fornax transcribe talk.wav --model lfm3-audio-asr --language de
```

It isn't asked as Qwen3-ASR is. Asked "Transcribe audio to text", it answers "Sure! Please provide the audio you'd like
me to transcribe." Its own prompt, the one llama.cpp's `common_chat_get_asr_prompt` builds for it, is a system turn,
"Perform ASR." (or "Perform ASR in German." when it is told the language), with the audio alone in the user turn. Its
audio encoder streams, and drops the first word of a clip that starts with speech, so each piece is heard after half a
second of silence. Both belong to the model rather than to the caller: each `LlamaModel.Weights` has a
`SpeechRecognition.Recogniser` (`recogniser()`), `LFM3` for LFM3-Audio and `DEFAULT` (Qwen3-ASR's, as above) for the
rest, and `Recogniser.of(set)` finds a catalogue set's. `SpeechRecognition.transcribe(asr, recogniser, talk, language,
null)` asks each piece as its recogniser does, and `recogniser.ask(piece, language)` gives the messages for one piece,
its lead-in included. A language is a code (`de`, or `de-AT`: the region is ignored) or a name (`German`), in any
case, and blank or `auto` is none; LFM3-Audio knows Arabic, Chinese, Danish, Dutch, English, Finnish, French, German,
Greek, Hebrew, Italian, Japanese, Korean, Polish, Portuguese, Spanish, Swedish and Turkish, and refuses any other before
the model loads. `takesLanguage()` says whether a recogniser takes one, and Qwen3-ASR's refuses it; `languages()` lists
the ones it knows, code to name in order of name (none for Qwen3-ASR's), for a choice a person makes. `leadInSeconds()` is how much later a time read from a padded piece is than in the audio given;
nothing here reads times from it yet, as it gives text alone.

## Gemma 4 E4B: chat about a recording

Gemma 4 E4B (`LlamaModel.Weights.GEMMA4_E4B`, the catalogue's `gemma4-e4b`) is a chat model whose mmproj has an audio
encoder as well as a vision one, so a message can carry a recording and a question about it, as with an image. It
listens, then answers: what a caller wants, what a meeting decided.

<!-- snippet: SpeechToText#gemma4 -->
```java
try (var gemma = new LlamaModel(LlamaModel.Weights.GEMMA4_E4B)) {
    var o = LlamaModel.Options.DEFAULT.withTemperature(0).withMaxTokens(512).withThinking(false);
    Audio call = Audio.readWav(new File("call.wav"));
    String answer = gemma.chat(List.of(Message.user("What does the caller want, and by when?", call)), o).text();
    System.out.println(answer);
}
```

It also transcribes when asked to, but less accurately than Qwen3-ASR: on the tests' first clip (Kokoro's speech) its
word error rate was 0.036 (1 edit to 28 words: "Forenx"), where Qwen3-ASR's is 0. Use it when you want an answer about the audio rather than its words.
It takes about 12 GB with Vulkan on an AMD Strix Halo (Radeon 8060S) with unified memory and writes about 30 tokens a
second there. Like Qwen3-ASR, it takes the whole clip into its context, so give a long recording a context to match.

## Which to use

| | Whisper | Qwen3-ASR | LFM3-Audio |
|---|---|---|---|
| Gives | text, each word's start, end and probability, segments, SRT and WebVTT | text alone | text alone |
| Speed (above) | large-v3-turbo: 1.09 s a clip, 17× real time | 0.6B: 0.51 s a clip, 36× real time | not measured here |
| Languages | 99 (large-v3-turbo), or English (base.en); give one or it's detected | 30, always detected | 18; give one or it's detected |
| Long audio | any length, in 30 s windows | cut at pauses into pieces of up to 4 minutes | as Qwen3-ASR |
| License | MIT | Apache-2.0 | LFM Open License v1.0, not open source |

Whisper is the default everywhere: it is as accurate, and it times every word, which captions, subtitles and editing
need. Take Qwen3-ASR 0.6B when only the words matter and speed does, such as a quick transcript to read or search.

From the command line, `fornax transcribe` takes either, Whisper by default
([The fornax command](/docs/guides/cli/#making-things)):

```sh
fornax transcribe talk.wav                                     # whisper-base.en
fornax transcribe talk.wav --model whisper-large-v3-turbo --words
fornax transcribe talk.wav --model qwen3-asr-0.6b              # text only: --words, --language and --vad are refused
fornax transcribe talk.wav --model lfm3-audio-asr --language en # text only: --words and --vad are refused
```

Fornax4j Studio's backend transcribes with the same five models and the same limits (`POST /api/transcribe`, a WAV in):
Whisper large-v3-turbo by default, with each word's times when asked, Whisper base.en, and Qwen3-ASR 0.6B, marked as
the fast one, 1.7B or LFM3-Audio, for text alone (LFM3-Audio in one of its 18 languages if asked, which its preset's
`languages` default lists, `[{"code", "name"}]`; one it doesn't know is refused before it loads), long audio cut at pauses as above
([Fornax4j Studio](/docs/getting-started/#fornax4j-studio)). A request is at most 128 MB, about 50 minutes of 16 kHz mono
WAV in base64 (8 minutes of 48 kHz stereo); 16 kHz mono is what the models hear. A longer one is refused (413). Its
`done` event's `cutShort` is true when a piece of Qwen3-ASR's transcript may be cut short, where `fornax transcribe`
warns; it is always false from Whisper. Connected to a Fornax4j Server, Studio transcribes there instead, with no
`progress` events and a null `cutShort`, as the server doesn't say; word times, when asked for, are the server's, with a
null `probability`.

Fornax4j Server's `/v1/audio/transcriptions` takes both as well ([The OpenAI-compatible server](/docs/guides/openai-server/#speech-and-transcription)):
Qwen3-ASR answers `json`, `text` and `verbose_json` with the text alone (no `segments` or `words`, and `language` null),
and refuses `srt`, `vtt`, `timestamp_granularities`, `language` and `prompt` with a 400 that says why. Through fornax-api,
`Fornax.open().transcriber("qwen3-asr-0.6b")` transcribes with it in-process (fornax-llama on the classpath) or on a
server alike: a `Transcription` whose `language` is null and whose `words` are empty, and a language asked for is
refused. `lfm3-audio-asr` answers alike, but takes a language in-process (`transcriber("lfm3-audio-asr")`) and with
`fornax transcribe --language`, and on a server, whose route passes `language` through to its prompt (one it
doesn't know is a 400 naming `language`). A Whisper model's `Transcription` has each word in `words()`, a `Transcription.Word` with its `text`, `start`
and `end` in seconds: in-process the words `WhisperModel` gives, on a server those of its `verbose_json`, so the two
are the same.

To know before a run whether a model times its words, look for its `WORD_TIMES` trait rather than at its name:
`fornax.models(Capability.WORD_TIMES)` lists the transcription models that do, in-process or on a server, and a
server's `GET /v1/models` lists `word_times` in their `capabilities`. Whisper's sets and any whisper.cpp file have it;
Qwen3-ASR's and LFM3-Audio's haven't. An empty `words()` after a run doesn't tell you, as a clip with no speech gives none too. A server
from before the trait lists it for no model, so its absence means "no, or not known": there, only a run's words say.

Whether a model takes a language is its `LANGUAGE` trait, listed the same way (`language` on a server):
Whisper's sets, any whisper.cpp file and LFM3-Audio's have it; Qwen3-ASR's, which detect the language themselves and
refuse one, haven't. An application that passes a language on can leave it out for a model without the trait rather
than catch the refusal. Which languages a model knows isn't listed: one it doesn't know is still refused.

## Try it

```sh
./gradlew transcribe --args='talk.wav'                                 # writes talk.words.tsv and talk.srt
./gradlew transcribe --args='talk.wav --language de --translate'
./gradlew transcribe --args='talk.wav --beam 1 --prompt "Fornax, ggml"' -Pmodel=base.en
./gradlew transcribe --args='vocals.wav --vad'                         # Silero VAD v6.2.0; or --vad silero-v5.1.2, --vad file.bin
./gradlew transcribe --args='talk.wav --no-context --entropy 2.8'      # also --suppress-nst, --temperature-inc, --logprob, --no-speech
./gradlew transcribe --args='talk.wav' -Pmodel=/path/ggml-model.bin       # any ggml Whisper file, timed without DTW
```
