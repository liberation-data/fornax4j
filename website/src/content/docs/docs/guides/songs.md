---
title: Songs
description: Generate songs with vocals and lyrics from Java with ACE-Step 1.5 (acestep.cpp) and YuE2 (yue2.cpp).
---

Fornax4j has two song models, each through its own engine: **ACE-Step 1.5** (`fornax-acestep`, through acestep.cpp) and
**YuE2** (`fornax-yue2`, through yue2.cpp). Both take the engine's own JSON request and return 48 kHz stereo `Audio`.

The request formats are the engines' own, so their READMEs are the full reference:
[acestep.cpp](https://github.com/ServeurpersoCom/acestep.cpp) and [yue2.cpp](https://github.com/ServeurpersoCom/yue2.cpp).

## ACE-Step 1.5

ACE-Step is four models working together: a 5 Hz language model that plans the song (metadata, lyrics and audio
codes), a text encoder, a DiT that generates the audio, and a VAE that decodes it.

<!-- snippet: Songs#acestep -->
```java
import org.liberationdata.fornax.acestep.AceStepModel;

import java.io.File;

String request = """
        {"caption": "modern country rock, male baritone vocal with a southern twang, telecaster, driving drums",
         "lyrics": "[Verse 1]\\nRusty rolled in on a Tuesday night\\n\\n[Chorus]\\nHe's a machine with a honky-tonk heart\\n",
         "bpm": 96, "duration": 60, "keyscale": "G major", "timesignature": "4", "vocal_language": "en",
         "seed": 11, "lm_seed": 11, "inference_steps": 8, "guidance_scale": 1.0, "shift": 3.0}""";

try (var songs = new AceStepModel("ace-step")) {     // the four files, downloaded on first use
    AceStepModel.Result r = songs.generate(request);
    r.audio().writeWav(new File("song.wav"));
    System.out.println(r.resolvedRequestJson());      // the request after the LM filled in what it decided
}
```

`"ace-step"` is a catalogue set: turbo with the 4B LM. `"ace-step-turbo"` is the DiT without the LM, and
`"ace-step-xl"` and `"ace-step-xl-turbo"` the same with the XL DiT. `new AceStepModel(name, false)` sets
`keepLoaded` (below). To fetch a set ahead of time, use the [`fornax` command](/docs/guides/cli/) with its catalogue
name:

```sh
fornax pull ace-step          # the 4B LM, the text encoder, the turbo DiT and the VAE: four files
```

To pick each file yourself, pass the four, as paths or [model references](/docs/guides/models/#by-reference):

<!-- snippet: Songs#acestep-files -->
```java
String repo = "Serveurperso/ACE-Step-1.5-GGUF";
try (var songs = new AceStepModel(repo + ":acestep-5Hz-lm-1.7B-Q8_0.gguf", repo + ":Qwen3-Embedding-0.6B-Q8_0.gguf",
        repo + ":acestep-v15-turbo-Q8_0.gguf", repo + ":vae-BF16.gguf", true)) {   // lm, text encoder, DiT, VAE
    // ...
}
```

`resolvedRequestJson` is the request as the engine ran it, after the language model filled in metadata, lyrics and
seeds. Save it beside the song to make it again.

The caption is at most 2048 characters (`AceStepModel.MAX_CAPTION`) and the lyrics at most 8192
(`AceStepModel.MAX_LYRICS`): a song's description is a few hundred, and a longer one is refused with an
`IllegalArgumentException` before anything runs. So is a request whose `audio_codes` hold more than 3000 codes
(`AceStepModel.MAX_AUDIO_CODES`, the longest song's 600 seconds at 5 a second), a `duration` over 600 seconds or under
0.04 (0 leaves it to the engine), a float setting such as `guidance_scale` too large for a float, or half a surrogate
pair in a string. `AceStepModel.checked(requestJson)` is that check on its own, for a request to refuse before a download or a
load; send the request it returns.

The lyric LM has a context of 8192 tokens (`AceStepModel.LM_CONTEXT`), whichever LM the set has, and one song's LM work
shares it: the caption and lyrics, the plan it writes from them (the caption as it reads it, the tempo, the key and the
like) and the song's audio codes, up to 5 a second and 100 more (3100 for 600 seconds). A request that doesn't fit throws a
`ContextFullException`, and through `Fornax.open()`'s `SongMaker` its message says that limit and what the song's
length takes of it. English lyrics within the bounds above always fit: about 3 to 4 characters make a token. Chinese,
Japanese and Korean take about 0.5 to 0.65 tokens a character, and rare characters up to 3, so long lyrics in those
with a long song can fill it: shorten the lyrics, or ask for a shorter song. A set without the LM has no such limit.

### Choices

- **Without the language model.** Use `"ace-step-turbo"`, or pass `null` as the first file. The caption and lyrics
  then drive the DiT directly, which is faster and uses less memory; `./gradlew single` works this way.
- **A smaller or larger planner.** The LM comes in 4B, 1.7B and 0.6B (`acestep-5Hz-lm-1.7B-Q8_0.gguf`, ...).
- **Another DiT.** `acestep-v15-turbo` takes 8 steps. The XL turbo DiT (`acestep-v15-xl-turbo-Q8_0.gguf`) is
  larger; `sft` takes about 50 steps.
- **`keepLoaded`.** `true` keeps every part resident between calls. `false` keeps at most one part on the GPU at a
  time, loading each as it is needed: slower, but it leaves memory for other models in the same JVM.

On the Radeon 8060S with Vulkan, the turbo DiT made a 60 s song in about 15 s, and XL turbo a 3 min 20 s song in
57 s.

If decoding hangs or loses the GPU on a power-limited machine (a laptop on battery, say), see
[`FORNAX_ACESTEP_VAE_CHUNK`](/docs/troubleshooting/#ace-step-on-a-power-limited-gpu).

## YuE2

YuE2 writes an ABC-notation score first, a plan of the song in plain text, then the audio from it. The score comes
back with the song, and yue2.cpp can take an edited one back in its request (as `abc`).

:::caution[Non-commercial weights]
YuE2's weights are CC BY-NC 4.0: no commercial use of what it makes.
:::

<!-- snippet: Songs#yue2 -->
```java
import org.liberationdata.fornax.yue2.Yue2Model;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

String request = """
        {"style": "modern country rock, male baritone lead vocal, overdriven electric guitars, mid-tempo stomp",
         "lyrics": "[Verse 1]\\nRusty rolled in on a Tuesday night\\n\\n[Chorus]\\nHe's a machine with a honky-tonk heart\\n",
         "duration": 60, "seed": 1, "lm_seed": 1}""";

try (var yue = new Yue2Model("yue2", true, 0)) {     // the model and its VAE, downloaded on first use
    Yue2Model.Result r = yue.generate(request);
    r.audio().writeWav(new File("yue2-song.wav"));
    if (r.abcScore() != null) Files.writeString(Path.of("yue2-song.abc"), r.abcScore());
}
```

`new Yue2Model(modelPath, vaePath, keepLoaded, maxSeq)` takes the two files instead, as paths or
[model references](/docs/guides/models/#by-reference). To fetch them ahead of time:

```sh
fornax pull yue2      # YuE2 3B and its VAE
```

The last two constructor arguments are `keepLoaded`, as for ACE-Step, and `maxSeq`, the model's context in tokens
(0 is its full 24,576). The result has the audio, the resolved request and the ABC score. On the 8060S, YuE2 3B
(Q8_0) made a 60 s song in about 60 s.

The resolved request names the song's semantic tokens (`semantic_tokens`), so sending it again renders the same song
without writing it anew. A request's `semantic_tokens` or `source_tokens` lists at most 24,576 frames
(`Yue2Model.MAX_FRAMES`, the model's context: over 16 minutes), and the `max_tokens` of its `abc_sampling` or
`semantic_sampling` is from 1 to the same; a request past them is refused with an `IllegalArgumentException` before
anything runs. So is a `duration` over 1,000,000 seconds, or a `cfg_scale`, `source_start` or `source_end` too large
for a float (1e39), with the engine's own messages. A model loaded with a smaller `maxSeq` refuses one past that the
same way. Every stream YuE2 writes is within them.

Its LM's context (`Yue2Model.LM_CONTEXT`) holds a song's style and lyrics, the score it writes (up to 4096 tokens) and
the song's frames, 25 a second: 15,000 for 600 seconds, the longest. That leaves the style and lyrics, in its template,
about 5,500 tokens for a 600-second song, about 11,500 for a 360-second one, and more for a shorter one. yue2.cpp's own
frame budget stops at 9000 (360 seconds), and a `duration` lowers it but never raises it, so `fornax song` and the
server raise it for a longer song (`"semantic_sampling": {"max_tokens": ...}`, 25 a second), up to 600 seconds, the
longest either takes. The length is the most a song lasts: YuE2 may end one sooner, writing its end of song (a
400-second request on Vulkan ended at 299 seconds). A request you write yourself for `Yue2Model` does the same to go
past 360 seconds. How many characters YuE2's tokenizer makes a token hasn't been measured, so how much of the 8192
characters the server takes
fits isn't known. A style and lyrics too long for it throw a `ContextFullException` naming the limit, whether yue2.cpp's
own check finds them too long before it runs or the LM does as it runs.

Replays of a resolved request match each other sample for sample on the same machine and backend. They are close to
the first render but not bit for bit (about 34 dB of signal to difference on Vulkan): the first render fills the
model's attention cache a token at a time as it goes, a replay fills it in one pass, and the GPU sums those in another
order.

## Over HTTP

[Fornax4j Server](/docs/guides/openai-server/#songs) makes songs too: `POST /v1/audio/songs` with a catalogue song set
(`-m ace-step`, or `yue2`), a `prompt` for the style and, optionally, `lyrics`, `duration`, `seed` and `steps` answers
with the song as a base64 WAV and the seed it used.

## Try it

```sh
./gradlew song --args='song.wav'                      # ACE-Step, with the 4B LM and the turbo DiT
./gradlew song --args='song.wav my-request.json' -Pdit=xl-turbo -Plm=1.7B
./gradlew song --args='song.wav' -Plm=none            # without the LM
./gradlew yue2 --args='yue2-song.wav'
./gradlew single                                      # an LLM writes the lyrics, ACE-Step sings them
```

The examples' requests are in `fornax-examples/src/main/resources/requests/`. Each writes the resolved request next to
the `.wav`, and the YuE2 example writes the score too.
