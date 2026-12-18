---
title: Video
description: Generate video with sound from Java with LTX-2.5 through stable-diffusion.cpp - a one-stage draft, the two-stage recipe, first and last frames, loops, and long clips.
---

`DiffusionModel` makes video as well as [images](/docs/guides/images/), through stable-diffusion.cpp's video
pipeline. This page covers **LTX-2.5**, which generates picture and sound together. The same API runs Wan and the
other video models stable-diffusion.cpp supports.

Video is the heaviest thing Fornax4j does. LTX-2.5 is a 22B model with a 12B text encoder, and a render takes minutes
even at small sizes. Start small (see [Render small first](#render-small-first)).

## The files

Fornax4j's example uses ComfyUI's int8 build of LTX-2.5 from `Lightricks/LTX-2.5`:

```sh
fornax pull ltx-2.5-distilled
```

That fetches all five files: the distilled transformer, the text encoder (Gemma 4 12B), the video and audio VAEs and
the latent upscaler.

To try it without writing code, `fornax video` renders a clip in its own process, by the recipe this page describes,
and writes an mp4 (it needs ffmpeg):

```sh
fornax video ltx-2.5-distilled "a fox in the snow at dusk"                 # clip.mp4, 1344x896 with sound
fornax video ltx-2.5-distilled "a fox in the snow" --size 512x320 --frames 25   # small and short first
fornax video ltx-2.5-distilled "a koi pond, ripples" --first pond.png --last pond.png   # a loop
```

[The fornax command](/docs/guides/cli/#making-things) has its options.

The upscaler is only for the [two-stage recipe](#the-two-stage-recipe). Start with the distilled model: it is made
to finish in few steps. The undistilled `dev` is the same size, takes about 20 steps at CFG 3 in one pass, and is for
experiments: in our few comparisons it wasn't the better one, and its sound was less reliable. For it, `fornax pull ltx-2.5-dev`.

## With fornax-api

`VideoMaker` makes a clip in a few lines, as Fornax4j Studio does: you give a prompt (and, if you like, a first or end frame),
and get an mp4 back. It runs each set's recommended recipe: the distilled set's [two-stage recipe](#the-two-stage-recipe)
and dev's one pass, with Studio's defaults. Add `org.fornax4j:fornax-sd` (or `org.fornax4j:fornax`), and install
**ffmpeg**, which makes the mp4 (on the `PATH`, or where Homebrew puts it). Without ffmpeg a call fails at once, naming
it, before anything loads.

<!-- snippet: Video#videoMaker -->
```java
import org.fornax4j.api.Fornax;
import org.fornax4j.api.Image;
import org.fornax4j.api.VideoMaker;
import org.fornax4j.api.VideoRequest;

import java.nio.file.Files;
import java.nio.file.Path;

try (Fornax fornax = Fornax.open()) {
    VideoMaker maker = fornax.videoMaker("ltx-2.5-distilled");
    var request = VideoRequest.of("a potter at a wheel, warm light, the hum of the wheel")
            .withSize(384, 256)                  // the draft's: the distilled set's clip is twice it, 768x512
            .withSeed(7)
            .withImage(Image.of(Files.readAllBytes(Path.of("first.png"))));   // optional
    var video = maker.videoAsync(request, p -> System.out.printf("%s stage %d/%d step %d/%d (%.0f%%)%n",
            p.phase(), p.stage(), p.stages(), p.step(), p.steps(), 100 * p.fraction())).get();
    Files.write(Path.of("clip.mp4"), video.mp4());   // video.seed() makes it again
}
```

- **The request.** `VideoRequest.of(prompt)` is Studio's default clip: a 672x448 draft, 49 frames at 24 fps (about
  two seconds), the set's own steps and guidance, a random seed, with sound. Sides are multiples of 16 from 128 to
  1536, frames are 8n + 1 from 9 to 313 (the longest clip Fornax4j has rendered), width × height × frames is at most
  1536 × 1536 × 49 (672x448 reaches 313 frames), and fps is from 1 to 60. These are checked before anything loads.
- **The size is the draft's.** `ltx-2.5-distilled` refines its draft at twice the size, so its clip is twice the
  request's; `ltx-2.5-dev` renders at the request's size. LTX's sides are multiples of 32, so a side that isn't is
  rounded to one, halves up (a 144 draft is 160). The `Video` says the clip's `width()` and `height()`.
- **Guidance.** The distilled set takes a cfg scale of 1 alone; dev's is 3 unless you ask for another. Its steps are
  fixed by the two-stage recipe's sigmas (8 for the draft, 3 for the refine); dev takes 20 unless you ask.
- **A first frame** (`withImage`, a PNG) is cropped about its centre to the clip's shape and scaled to its size, and for
  two-stage passed through one H.264 frame first, as described [below](#sing-to-a-song-audio-to-video).
- **An end frame** (`withEndImage`, a PNG) pins the clip's last frame, with a first frame or without. It is made the
  clip's as the first is, and checked the same way: each side at least 64, and the longer at most 2.4 times the other.
  See [Loops](#loops).
- **Without sound** (`withAudio(false)`), the same model runs as it was trained, and the track is left out of the mp4.
- **Progress.** `videoAsync` tells you where the clip is as it goes: `QUEUED` while it waits its turn for the model
  (one clip at a time; its `queuePosition()` is its place in the line where that is known, -1 where it isn't, as
  in-process, and 0 once it runs), then `LOADING`, `GENERATING` and `ENCODING`, the step of each stage (the two-stage
  recipe's draft is stage 1 and its refine stage 2, each counting from 1), the `fraction()` of all the steps done, and
  `remaining()`, about how long the clip will take from there (null where there is nothing to go by: each stage's
  steps at the clip's own pace in it once it has timed one, else at the pace the model kept in its earlier clips in this
  process, with the decode and encoding at the pace they kept in its earlier clips).
  Take each as where the clip is now: a step may be skipped or told twice, so don't count calls. Cancelling the future
  stops the clip between steps.

The sets are about 40 GB of weights, more than [`Fornax`'s default memory budget](/docs/guides/model-pool/#the-default-budget)
on many machines, and a set's size in the pool
counts what a clip takes besides. A call still loads it when the machine has that much memory free, as any call may go
past the budget, unloading idle models first; `Fornax.load` and `pin`, which stay within the budget, refuse it.

### Loops

Give the same picture as the first frame and the end frame, and the clip ends where it began: played on repeat, it
loops without a cut.

<!-- snippet: Video#loop -->
```java
var still = Image.of(Files.readAllBytes(Path.of("pond.png")));
var request = VideoRequest.of("a koi pond, ripples spreading and settling, a leaf drifting across")
        .withImage(still)       // the first frame
        .withEndImage(still);   // and the last: the clip ends where it began, so it loops
Files.write(Path.of("loop.mp4"), maker.video(request).mp4());
```

Describe motion that can come back to where it started (ripples, a flame, a slow pan that returns). A prompt that
moves somewhere new, such as a walk down a road, has to undo itself in the last frames, which shows.

### On a server

A video model runs on a [Fornax4j Server](/docs/guides/openai-server/#video) too: where your config puts the model on
one (`fornax.server`), `fornax.videoMaker(id)` makes the clip there, with the same `VideoRequest` and the same `Video`
back. The server makes it as a job, which fornax-api polls about once a second and whose mp4 it fetches once made, so
nothing is held open while the clip renders.

- **ffmpeg is the server's** to have, not yours: without it there, the call is an `IllegalArgumentException` (the
  server's 400 `ffmpeg_not_found`), before anything loads. `GET /health` says `"video": true` where the server makes video.
- **Progress** is the job's: `QUEUED` with its real `queuePosition()` while other clips go first (the server makes one
  at a time, in the order asked), then `LOADING`, `GENERATING` with its steps and stages, and `ENCODING`, as each poll
  finds it.
- **Cancelling** the future deletes the job, which stops the server's clip between steps, as in-process.
- **Once its mp4 is fetched** the job is deleted on the server, freeing its place and storage there at once rather than
  when it would expire, an hour later. Closing the `Fornax` deletes the jobs it is still following (waiting at most two
  seconds for the server), so a clip no one will fetch isn't left being made.
- **A full server** is a `ServerBusyException`: 4 clips waiting already, or 2 GB of finished clips or 100 jobs kept
  (each for an hour after it is done). Its `retryAfter()` says when to try again.
- **Memory**: the server needs a budget of about 45 GB for a clip at the default size; where its default (`budget` in
  `GET /health`) is less, raise `--budget-gb`. Under `--load explicit`, load the set first (`fornax.load(id)`); a clip
  of one not loaded is a `NotLoadedException`.

```bash
fornax server -m ltx-2.5-distilled --budget-gb 64
```

The rest of this page uses `DiffusionModel` directly, for full control of the request.

## A clip with sound

`Config.builder().model("ltx-2.5-distilled")` (or `"ltx-2.5-dev"`) names the four model files, downloading what's
missing (the upscaler too, for a request's `hires.model_path`). The repo is
gated, so accept its terms and set `HF_TOKEN` first. File by file, as Fornax4j's example does:

<!-- snippet: Video#ltx -->
```java
import org.fornax4j.HfCache;
import org.fornax4j.sd.DiffusionModel;

import java.util.Map;

String ltx = "Lightricks/LTX-2.5";
var config = DiffusionModel.Config.builder()
        .diffusionModel(HfCache.require(ltx, "diffusion_models/ltx-2.5-22b-distilled-transformer-comfy-int8-convrot.safetensors").toString())
        .llm(HfCache.require(ltx, "text_encoders/gemma4-12b-with-proj-ltx-2.5-comfy-int8-convrot.safetensors").toString())
        .vae(HfCache.require(ltx, "vae/ltx-2.5-video-vae-conv-bf16.safetensors").toString())
        .set("audio_vae_path", HfCache.require(ltx, "vae/ltx-2.5-audio-vae-bf16.safetensors").toString())
        .build();

try (var model = new DiffusionModel(config)) {
    //                                                    prompt, width, height, frames, fps, steps, cfg, seed
    var request = new DiffusionModel.VideoRequest("a potter at a wheel, warm light, the hum of the wheel",
            768, 448, 49, 24, 8, 1.0, 7)
            .withExtra(Map.of("sample.method", "euler", "sample.scheduler", "ltx2"));
    DiffusionModel.Video video = model.generateVideo(request);
    System.out.printf("%d frames at %d fps (%.1f s)%s%n", video.frames().size(), video.fps(), video.seconds(),
            video.audio() != null ? ", with sound" : "");
}
```

`generateVideo` returns a `Video`: its `frames` as `BufferedImage`s, its `fps`, and its `audio` (an `Audio`, the same
type the song and speech models return, or `null` for a model without sound). `DiffusionModel` doesn't encode video
files; write the frames and the audio out and join them with ffmpeg, as the example does (`VideoMaker` does that for
you).

The distilled model takes 8 steps at CFG 1; `dev` takes about 20 at CFG 3.

**Keep the audio VAE.** LTX-2.5 was trained to make sound and picture together. Leaving `audio_vae_path` out removes
the soundtrack, but that isn't how the model was trained to run.

**bf16 on drivers without it.** ComfyUI's int8 checkpoint keeps a few tensors in bf16. Up to 0.2.0 they had to be
widened to f32 with `tensor_type_rules` on GPUs whose Vulkan driver has no bf16 (the Radeon 8060S's RADV). From 0.3.0,
stable-diffusion.cpp loads the one that broke the run, the keyframe position embedding, as f32 itself
(leejet/stable-diffusion.cpp#2432), so no rules are needed.

## First and last frames

Pin the first frame, the last frame, or both, with an image (`VideoMaker`'s `withImage` and `withEndImage` do the same):

<!-- snippet: Video#keyframes -->
```java
import javax.imageio.ImageIO;
import java.io.File;

var request = new DiffusionModel.VideoRequest("the vase turns slowly on the wheel", 768, 448, 49, 24, 8, 1.0, 7)
        .withExtra(Map.of("sample.method", "euler", "sample.scheduler", "ltx2"))
        .withInitImage(ImageIO.read(new File("first.png")))
        .withEndImage(ImageIO.read(new File("last.png")));
```

The `VideoRequest` methods return a new request each time (it is a record), so chain them. `withRefAudio` passes a
reference clip to models that are driven by speech (such as Wan2.2 S2V).

LTX-2.5 takes a first frame, an end frame or both, and so do Wan's image-to-video models. Not every model
stable-diffusion.cpp runs does: Wan2.2 S2V refuses an end frame (`generateVideo` throws, with the engine's message
naming the model), while Wan's text-to-video and VACE models leave it out, as they leave out a first frame.
`VideoMaker`, a server, `fornax video` and Studio run the catalogue's LTX-2.5 sets alone, which take both.

## Sing to a song (audio to video)

Give LTX a soundtrack and it generates the picture to it: a singer's mouth follows the words, a hand strums on the
beat. `withAudio` cuts the clip-length section from a start time (in seconds) and holds it as the soundtrack:

<!-- snippet: Video#audio -->
```java
import java.nio.file.Path;

var request = new DiffusionModel.VideoRequest(
        "close-up of a singer at a vintage microphone, his jaw opening and closing in time with the words. "
                + "Audio: a man singing a country song.", 768, 448, 97, 24, 8, 1.0, 7)
        .withExtra(Map.of("sample.method", "euler", "sample.scheduler", "ltx2"))
        .withInitImage(ImageIO.read(new File("singer.png")))
        .withAudio(Path.of("song.wav"), 25.9);   // 97 frames at 24 fps: 25.9 s to 29.9 s
var video = model.generateVideo(request);     // video.audio() is the song section
```

The song is encoded with LTX's audio VAE and held fixed in the joint audio and video latent while the picture is
denoised, as ComfyUI's LTX audio-to-video workflow does. So the clip's soundtrack is the section you gave, through the
audio VAE (close to the original, not bit for bit: lay the original over the final cut if that matters). It needs the
audio VAE (`audio_vae_path`) and works with first and last frames and with the two-stage recipe. Endless Country drove
its lip-sync shots with a vocals-only stem (split from the mix) and laid the full mix over the cut.

Give a keyframe at the clip's size (for two-stage, the refine's, which is twice the draft's). stable-diffusion.cpp takes any
other size: it crops the keyframe about its centre to the clip's shape, then scales it with Lanczos and antialiasing
(Fornax4j's patch; upstream scales by nearest neighbour, which aliases fine patterns). Two-stage's draft halves the
keyframe the same way, but its refine still scales by nearest neighbour, so a keyframe at the refine's size matters.

LTX was trained on compressed frames. ComfyUI's LTX workflow passes each keyframe through H.264 at CRF 18 first, and
Fornax4j's example can do the same (`-Ppreprocess=18`), though in tests it made no visible difference.

## The two-stage recipe

For a sharper result, render a draft at half size, upscale its latent with LTX's learned ×2 upscaler, then refine it
at full size. This is ComfyUI's "Image to Video (LTX-2.5)" workflow, step for step:

| ComfyUI | Fornax4j |
|---|---|
| Stage 1: half size, `ManualSigmas` 1.0 … 0.421875, 0, euler_ancestral, CFG 1 | `sample.sigmas`, `sample.method=euler_a` |
| `LTXVImgToVideoInplace` strength 0.7 | `strength=0.7` |
| `LTXVPreprocess` 18 | an ffmpeg H.264 round trip at CRF 18 |
| `LTXVLatentUpsampler` with the ×2 model | `hires.upscaler=model` plus `hires.model_path` |
| Stage 2: sigmas 0.85, 0.725, 0.4219, 0, first frame at 1.0 | `hires.sigmas`; stable-diffusion.cpp holds the first frame fully in the refine |
| Tiled VAE decode | `vae_tiling.enabled` |

The recipe is for the distilled model: its sigmas are fixed. In our comparisons `dev` on them was
soft, and once its faces dissolved, in ComfyUI too. Render `dev` in one pass. The example refuses `dev` in two-stage, and so does Fornax4j Studio's backend.

In Java, that is a request with more options, at the draft size:

<!-- snippet: Video#hires -->
```java
import java.util.HashMap;

var extra = new HashMap<String, Object>();
extra.put("sample.method", "euler_a");
extra.put("sample.scheduler", "ltx2");
extra.put("sample.sigmas", new float[] {1.0f, 0.99375f, 0.9875f, 0.98125f, 0.975f, 0.909375f, 0.725f, 0.421875f, 0.0f});
extra.put("strength", 0.7);
extra.put("hires.enabled", true);
extra.put("hires.upscaler", "model");
extra.put("hires.model_path", HfCache.require(ltx, "latent_upscale_models/ltx-2.5-latent-spatial-upscaler-x2-bf16-1.0.safetensors").toString());
extra.put("hires.sigmas", new float[] {0.85f, 0.725f, 0.4219f, 0.0f});
extra.put("vae_tiling.enabled", true);    // short GPU dispatches stay under the driver's compute timeout

var request = new DiffusionModel.VideoRequest("a potter at a wheel, warm light", 672, 448, 121, 24, 8, 1.0, 7)
        .withInitImage(ImageIO.read(new File("first.png")))
        .withExtra(extra);
```

The output is twice the draft's size: 1344×896 here.

:::caution[`hires.model_path` needs `hires.upscaler = "model"`]
stable-diffusion.cpp only runs a learned upscaler when `hires.upscaler` is `"model"`. Otherwise it interpolates the
latent and silently ignores `hires.model_path`, and refining an interpolated video latent ghosts badly. Fornax4j selects
the model for you when you give a model path without an upscaler, and refuses a model path with any other upscaler.
:::

To tell the stages' artifacts apart, render the draft alone with `"hires.enabled", false` (`-Phires=false` in the
example).

## Long clips

On Vulkan, a long clip can lose the GPU. A 13 s LTX clip (313 frames) refined at 1344×896 lost the device on its first
refine step: its attention and feed-forward layers over 47,040 tokens each ran as one GPU dispatch, longer than the
amdgpu driver's 2 s compute timeout. Fornax4j's stable-diffusion.cpp now splits that work into short chunks with the
same output, by default only on Vulkan (`SD_FA_CHUNK_FLOPS`, `SD_FF_CHUNK_FLOPS`). The submit budget
(`-Dfornax.gpu.submitBudgetMs`) can't estimate the int8 feed-forward chunks, so for a long clip on Vulkan also pass
`-Dfornax.vulkan.maxNodesPerSubmit=1`. See [Troubleshooting](/docs/troubleshooting/#device-lost-or-ring-timeout-on-long-video).

Long clips used to come out wrong on Vulkan: from 257 frames at 1344×896 the two-stage recipe gave a hazy, mottled
clip and the sound was off ([#112](https://github.com/liberation-data/fornax4j/issues/112)). A flash-attention sum
overflowed 16-bit floats in the cross-attention between sound and picture. Fornax4j's engines now keep that sum in 32-bit
floats, and a 257-frame Vulkan render comes out sharp, with the same scene as HIP's. The fix can slow attention; how
much isn't settled yet.

HIP (ROCm) is still the better backend for long clips. It doesn't have that timeout: its work goes through user
queues that the timeout doesn't cover. It was also about 2.7× faster per LTX step on the Radeon 8060S (44 s against
119 s at 672×448×313, after a slower first step). Build it with `native/build.sh hip`; see
[Choosing a GPU backend](/docs/guides/gpu-backends/#hip-rocm). Fornax4j turns off ggml's HIP graphs by default, which
would otherwise overflow a JVM thread's stack on LTX.

For shorter clips on Vulkan, the submit budget (`-Dfornax.gpu.submitBudgetMs`, 300 ms by default; lower it, say to 150,
if the device is still lost) keeps each GPU submission short, splitting a VAE decode's long matrix products and
convolutions. Tiled VAE decoding and `-Dfornax.vulkan.maxNodesPerSubmit=8` (`-Pfornax.vulkan.maxNodesPerSubmit=8` on
`./gradlew video`) help too. See [Troubleshooting](/docs/troubleshooting/#long-gpu-work-loses-the-device).

## Render small first

336×224 and 49 frames took about 3 minutes, and showed every artifact that the 1344×896 renders did (those took 10 to
30 minutes). Get the prompt, the keyframes and the settings right small, then render big.

## Try it

```sh
./gradlew video --args='clip.mp4 "a potter at a wheel, warm light"'
./gradlew video --args='clip.mp4 "the vase turns slowly" first.png last.png' -Pwidth=672 -Pheight=448 -Pframes=121
./gradlew video --args='clip.mp4 "a potter at a wheel" first.png' -Precipe=two-stage
./gradlew video --args='clip.mp4 "a potter at a wheel"' -Pmodel=dev -Paudio=false
./gradlew video --args='clip.mp4 "a singer at a microphone, singing" singer.png' -Psong=song.wav -Psong.start=25.9 -Pframes=97
```

The example writes the frames and the soundtrack beside the `.mp4` and joins them with ffmpeg (which must be on the
`PATH` for the `.mp4`). `-Pltx.dir=<folder>` reads the files from a folder laid out like the repository
(`diffusion_models/`, `text_encoders/`, `vae/`) instead of the Hugging Face cache.
