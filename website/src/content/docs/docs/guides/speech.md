---
title: Speech (text to speech)
description: Speak text from Java with Kokoro, ZONOS3, LFM3-Audio, VoxCPM2, Qwen3-TTS and the other models llama.cpp's audio generation runs, with built-in voices or a reference clip.
---

`fornax-tts` turns text into speech through llama.cpp's audio generation (its `mtmd` library). One engine runs every
text-to-speech model llama.cpp supports. Each model is two GGUF files: the backbone, and an **mmproj** that holds the
audio decoder and the model's built-in voices. The class is `TtsModel`.

## Speak a line

```sh
fornax pull kokoro    # the model and its audio decoder, by the name in Fornax4j's catalogue
```

<!-- snippet: Speech#speak -->
```java
import org.fornax4j.Audio;
import org.fornax4j.tts.TtsModel;

import java.io.File;

try (var tts = new TtsModel(TtsModel.Weights.KOKORO)) {
    System.out.println(tts.voices());                      // the built-in voices, the default first
    Audio audio = tts.speak("Hello from the JVM.", "bm_george");
    audio.writeWav(new File("hello.wav"));
    System.out.printf("%.1f s of audio at %d Hz%n", audio.seconds(), audio.sampleRate());
}
```

A `null` voice uses the model's default. For a model with built-in voices, an unknown voice fails with a message that
lists them.

`Audio` is stereo float PCM in [-1, 1] (`left`, `right`, `sampleRate`); a mono model plays on both sides.
`writeWav` writes a 16-bit stereo WAV.

<a id="the-models-fornax-knows-by-name"></a>

## The models Fornax4j knows by name

`TtsModel.Weights` names the models Fornax4j has been tried with, with their Hugging Face repository and files.
`new TtsModel(Weights)` finds both files in the Hugging Face cache; if they aren't there, it fails with the
command that fetches them: `fornax pull <name>` for a catalogue model, else `hf download`. `Weights.named("zonos3")`
finds one by name, and `downloaded()` says whether its files are there.

| `Weights` | Voices | Licence | Notes |
|---|---|---|---|
| `KOKORO` | 54: American and British English, plus Spanish, French, Hindi, Italian, Japanese, Brazilian Portuguese and Chinese | Apache-2.0 | small (82M) and fast: about 17× real time on the 8060S. The author grades the voices: `af_heart` A, `af_bella` A- |
| `ZONOS3` | 27: American, British and Irish English, plus other languages | Apache-2.0 | 44.1 kHz, about 8× real time; British, Irish and announcer male voices |
| `LFM3_AUDIO` | `female` (default), `male`; US English | LFM Open License v1.0 | free below US$10M annual revenue; commercial use above that isn't licensed. The catalogue's `lfm3-audio`; the same files transcribe as `lfm3-audio-asr` ([Speech to text](/docs/guides/speech-to-text/#lfm3-audio-through-llamacpp)) |
| `CHATTERBOX_TURBO` | `default` | MIT | |
| `SOPRANO` | one fixed voice | Apache-2.0 | 80M, very fast, 32 kHz |
| `TINY_VOCA` | `M2` (default), `F2` | Apache-2.0 | 4.5M parameters; a toy, and sounds robotic |
| `VOXCPM2` | none: describe one (see below) | Apache-2.0 | 2B, 48 kHz; slow, about 0.8× real time on the 8060S |
| `QWEN3_TTS` | none: give it a reference clip (see below) | Apache-2.0 | Qwen3-TTS 1.7B Base |

Any other TTS GGUF that llama.cpp runs works too: pass both paths. Either can be a
[model reference](/docs/guides/models/#by-reference) instead, downloaded on first use, and the catalogue aliases
`kokoro`, `zonos3-mini`, `voxcpm2` and `lfm3-audio` bring both files:

<!-- snippet: Speech#files -->
```java
try (var tts = new TtsModel("/models/model.gguf", "/models/mmproj.gguf")) {   // or (model, mmproj, gpuLayers, contextSize)
    // ...
}
new TtsModel("kokoro");
new TtsModel("ggml-org/Kokoro-82M-GGUF:F32", "ggml-org/Kokoro-82M-GGUF:mmproj-Kokoro-82M-F16.gguf");
```

Call `voices()` for a model's exact voice names, or `voiceDetails()` for each with its language and gender where the
model's names say them (Kokoro's `bm_george` is British English, male; `null` where they don't). Check each model's licence before you use what it makes.

## Designing a voice: VoxCPM2

VoxCPM2 has no built-in voices. Instead, a description in parentheses at the start of the text designs one:

<!-- snippet: Speech#voxcpm -->
```java
try (var tts = new TtsModel(TtsModel.Weights.VOXCPM2)) {
    var options = TtsModel.Options.DEFAULT.withSeed(1);
    tts.speak("(A calm male narrator)Fornax runs open models inside your JVM.", null, options, null)
       .writeWav(new File("narrator.wav"));
}
```

A designed voice changes from run to run. Keep the seed fixed, and the description the same, for lines that should
sound alike.

## Speaking like a reference clip

For a model that clones a voice (VoxCPM2 and Qwen3-TTS), pass `@` and the path of a WAV or MP3 clip as the voice:

<!-- snippet: Speech#clone -->
```java
try (var tts = new TtsModel(TtsModel.Weights.QWEN3_TTS)) {
    tts.speak("This is my voice, reading something new.", "@/clips/me.wav").writeWav(new File("me-new.wav"));
}
```

Put the clip's transcript beside it, in a file named after the clip with `.txt` added (`/clips/me.wav.txt`). With
the transcript, the model continues that speaker rather than only imitating the sound, which holds an accent much
more steadily. Without the file, the clip is used on its own. Qwen3-TTS needs a reference encoder in its mmproj for
the transcript, and the published one (`Weights.QWEN3_TTS`) has none, so it ignores the transcript:
`scripts/convert-qwen3-tts.sh` converts one that has it, to load with `new TtsModel(model, mmproj)`.

Only clone a voice you have the right to use.

## Options

`TtsModel.Options` is a record: `lang`, `temperature`, `seed`, `speed` and `maxFrames`. `Options.DEFAULT` leaves all
of them to the model. `withLang` picks a language for a multilingual model, in the codes that model uses; `null` is
its default.

<!-- snippet: Speech#options -->
```java
var options = TtsModel.Options.DEFAULT
        .withSeed(7)            // -1 (the default) is random
        .withTemperature(0.6f)  // below 0 is the model's default
        .withSpeed(1.1f)        // 0 or less is the model's own pace; not every model paces itself
        .withMaxFrames(0);      // 0 or less is the model's limit
```

## Streaming

Pass a `Consumer<Audio>` and the audio arrives in chunks as it is decoded, so playback can start before the whole
line is ready. The call still returns all of it.

<!-- snippet: Speech#stream -->
```java
Audio all = tts.speak("A longer passage to read aloud.", null,
        chunk -> System.out.printf("%.2f s more%n", chunk.seconds()));   // or hand each chunk to a player
```

`cancel()`, from another thread, stops a streaming call and returns the audio so far (Kokoro, which decodes the
whole text in one step, streams a single chunk, so it has nothing to stop). If the callback throws, speech stops and
`speak` throws that exception. `speakAsync` runs on the model's own thread and returns a `CompletableFuture`, with or
without a `Flow.Subscriber` for the chunks: see [Threading](/docs/guides/threading/). Without a callback, `speak`
runs exactly as llama.cpp's `llama-tts` does. At the same seed, Fornax4j's output matches `llama-tts` to within 16-bit
rounding for Kokoro, ZONOS3 and LFM3-Audio.

## Streamed speech

For a conversation, the first words should play while the rest is still being made. fornax-api's
`Speaker.speakAsync` speaks the text a sentence at a time (a first sentence over 60 characters is cut at its
first clause at least 15 characters in, so the first chunk comes quickly) and gives each `SpeechChunk` (its
`samples`, `sampleRate`, the `text` it speaks, and which `piece` it is of how many `pieces`) to a callback as soon as
it is ready, off the calling thread. `progress()` gives the piece as a `Progress` ("Part 2 of 5"), so speech can show
how far it has got as [images](/docs/guides/images/#progress-and-logs) show their steps:

<!-- snippet: Speech#streamed -->
```java
import org.fornax4j.api.Fornax;

import java.util.concurrent.CompletableFuture;

try (Fornax fornax = Fornax.open()) {
    CompletableFuture<Void> speaking = fornax.speaker("kokoro").speakAsync(
            "Sure, I can help with that. Which day suits you best?", "af_heart", 0, 0,
            chunk -> {
                player.queue(chunk.samples(), chunk.sampleRate());   // the first sentence plays while the next is made
                System.out.println(chunk.progress().message() + ": " + chunk.text());   // Part 1 of 2: Sure, ...
            });
    if (userStartedTalking) speaking.cancel(true);   // barge-in: once cancel returns, no more chunks come
    else speaking.join();
}
```

Hand each chunk on and return: cancelling the future (when the user talks over it, say) waits for a chunk being
given, and once `cancel` has returned no more chunks come; the sentence being made is dropped, and no other is
started. The checks `speak` makes (blank text, more than 4096 characters, a speed or rate out of range) throw at once,
before anything is spoken; the future fails with what `speak` would throw, or with what the callback throws, which
stops the speech. Each sentence is spoken on its own, so the joins between them may sound a little less smooth than
one long `speak`.

Every `Speaker` streams, an in-process one or a [Fornax4j Server](/docs/guides/openai-server/#speech-and-transcription)'s,
which streams it with `stream_format: "sse"` and stops when the client hangs up. A server from before streamed speech
sends the whole WAV instead: it arrives as one chunk, with the whole text, piece 1 of 1. One from before the pieces
were numbered streams chunks whose `piece` and `pieces` are 0, unknown.

## Speed

`speak(text, voice, speed)` takes a speed from 0.25 to 4 times the model's pace (0, or 1, is its own), and every
model honours it. Kokoro paces itself: its phonemes' durations are scaled, so the speech is the asked rate with its
pitch untouched. ZONOS3, VoxCPM2 and LFM3-Audio speak at their own pace, and the speech is then stretched to the speed
(WSOLA), keeping its pitch. `Speech.speedMethod()` (and each `SpeechChunk`'s) says which: `OWN`, `NATIVE` or `STRETCH`;
a [server](/docs/guides/openai-server/#speech-and-transcription) says it in its `X-Fornax-Speed-Method` header. A
streamed text's sentences are each stretched alone, starting and ending on their own samples, so they join as unstretched
ones do. From 0.8 to 1.3 the speech is tested word-perfect, its length within 5% of the speed asked for, on every catalogue
speech model; outside that it is made the same way, without that check.

```sh
fornax speak --speed 1.15 "Your table by the window is ready."
```

`TtsModel.Options.withSpeed` is the engine's own pacing alone: Kokoro, ZONOS3 and Tiny Voca take it (only Kokoro's
comes out as the rate asked for, so only its `pacesNatively()` is true), and a model without refuses one other than its
own.

## Try it

```sh
./gradlew speak --args='out.wav "Hello from the JVM" bm_george'
./gradlew speak --args='out.wav "Hello from the JVM"' -Pmodel=zonos3      # no voice: lists them, uses the default
./gradlew speak --args='out.wav "Hello"' -Pmodel=/path/model.gguf -Pmmproj=/path/mmproj.gguf
./gradlew speakBatch --args='lines.tsv' -Pmodel=voxcpm2                   # one out.wav<TAB>text per line, one seed
```
