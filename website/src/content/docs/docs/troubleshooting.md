---
title: Engine notes and troubleshooting
description: How to debug a model whose output looks wrong, and what the engines under Fornax4j do that surprises people - with the fix for each.
---

Fornax4j runs the engines' own code, so most surprises are the engines'. This page collects what was learned getting
them to behave, so you don't have to learn it again. The notes these come from are in the repository's
[`docs/engine-notes.md`](https://github.com/liberation-data/fornax4j/blob/main/docs/engine-notes.md); add to them when an
engine surprises you.

## First steps

- **Turn the logs on.** The engines are quiet apart from errors. `FORNAX_VERBOSE=1` shows their own logs, and
  `FORNAX_VERBOSE=debug` shows everything stable-diffusion.cpp does, including the program it compiles for each
  generation.
- **Read the exception.** Each model class throws an `IllegalStateException` (or, in `fornax-sd`, an `Sd.SdException`)
  with the engine's own error message when a native call fails.
- **"Fornax could not find libfornax_….so".** The libraries aren't where Fornax4j looks. Add the natives jar for your
  platform ([Maven and Gradle](/docs/maven-and-gradle/)), or build them with `native/build.sh` and point
  `-Dfornax.library.path` at the folder, by its full path; [Getting started](/docs/getting-started/#in-your-own-application)
  has the search order.
- **"Not in the Hugging Face cache".** `HfCache.require` didn't find the file; the message ends with the command
  that fetches it. For a file of a model in Fornax4j's catalogue that's `fornax pull <name>`, which fetches all the
  model's files at the commit the catalogue pins (`fornax list` shows the names); otherwise it's
  `hf download` (with `--revision` at the pinned commit, for a catalogue file).

## "Fornax found no GPU"

Fornax4j stops rather than run a GPU build on the CPU. Install your GPU's driver: [Installing GPU drivers](/docs/gpu-drivers/)
has the steps for each distribution and for Windows, and how to check with `vulkaninfo --summary`. To run on the CPU
anyway, set `-Dfornax.allowCpu=true` (or `FORNAX_ALLOW_CPU=true`).

### CPU-light models

An embedding model or reranker of at most 1 GB is not refused: with no GPU, it loads on the CPU, and its load logs
"`<model>`: running on the CPU: no GPU found". Only those load. Any other model still gets the error above, unless
`allowCpu` is set. [Installing GPU drivers](/docs/gpu-drivers/#embedding-models-and-rerankers-run-on-the-cpu) has the
details. A Fornax4j Server that does this says `"cpu_light": true` in `GET /health`, from 0.4.15, so an app joining a
server it didn't start checks that before counting on it. One without the key is older: one from 0.4.13 on loads these
models too, without saying so, and one from before 0.4.13 refuses them.

## When a model's output looks wrong

1. **Compare against the engine's own tool first.** Before guessing at causes, run the same settings through the
   engine's command-line tool (`sd-cli` for stable-diffusion.cpp, `llama-cli` or `llama-tts` for llama.cpp). If the
   tool is right and Fornax4j is wrong, the problem is in Fornax4j. For stable-diffusion.cpp,
   `scripts/compare-with-sdcli.sh` diffs the program the engine compiles for each side, in seconds and without
   rendering anything.
2. **Render small first.** For LTX video, 336×224 and 49 frames took about 3 minutes and showed every artifact the
   1344×896 renders did (those took 10 to 30 minutes).
3. **Split a pipeline into its stages.** For LTX's two-stage recipe, rendering the draft alone
   (`"hires.enabled", false`, or `-Phires=false` in the example) showed that the draft was clean and the refine
   wasn't.

## Long GPU work loses the device

**What you see:** the GPU resets mid-run, and the engine reports a lost device. It happens more on battery or on a
power-limited GPU.

**Why:** the GPU driver gives one piece of work a time limit. ggml's Vulkan backend puts up to 100 graph nodes in each
submission, and one big decode (LTX's audio VAE at full size, for example) can run past the amdgpu driver's timeout.
ComfyUI never hits this, because PyTorch on ROCm launches many small kernels instead.

**Fixes:**

- Lower the time budget per submission: `-Dfornax.gpu.submitBudgetMs=150` (the default is 300; or
  `GGML_VK_SUBMIT_BUDGET_MS`). ggml then submits less at a time, and splits a single long op (an LTX video decode's
  large matrix product) into pieces with the same output. See
  [GPU backends](/docs/guides/gpu-backends/#vulkan).
- Put fewer nodes in each submission: `-Dfornax.vulkan.maxNodesPerSubmit=8` (or `GGML_VK_MAX_NODES_PER_SUBMIT=8`).
  That fixed the LTX audio decode.
- Decode in tiles: `vae_tiling.enabled` in a `fornax-sd` request.
- For ACE-Step, see [below](#ace-step-on-a-power-limited-gpu).

**When that isn't enough:** a long LTX video can still lose the device; see the next section.

## "A computation in this model failed"

When the GPU runs out of memory or fails while a model computes, the model can't be used any more, as the GPU may still
have been working on its memory. Language models, speech, speech to text, stem separation, songs, images, video and
upscaling handle that like this, on the backends that report it:

- The call in progress fails with a `ModelFailedException` (an `IllegalStateException`, as before), and so does every
  later call on that model. With slots, every request running on it fails, and those queued. `failed()` is then true.
- Other models in the process go on.
- `close()` frees it, and the model can be loaded again: a `ModelPool` does that by itself, on the next `acquire`.
- Only if the close itself fails part-way (the device was lost) is its memory kept until the process ends
  (`keepsMemory()` is then true). A `ModelPool` counts that memory against its budget, and after a second such close of
  the same model, four in all, or two holding more than a quarter of the budget, it says to restart.
- The OpenAI server answers 503 with the code `model_failed`, and a short fixed message: the detail is in its log.
  fornax-api's `Fornax` throws its own `ModelFailedException` with that same message, in-process (with the detail as
  its cause) or from a server.
- A model that fails in a compute as it loads keeps its memory. After three of those, no model is loaded by that
  engine until the process is restarted.
- An [isolated](/docs/guides/isolation/) model is different: only the call in progress fails (and any other of its
  calls running then), its worker is ended, or retired while other models' calls run in it, and the next call loads the
  model in a new one. Later calls don't fail, and `failed()` stays false, so a `ModelPool` keeps lending it.

### "The GPU device was lost; restart the application"

A lost device can't be used again by the process that lost it. Every model on it fails with this message, and so does a
load. A `ModelPool`, and so the OpenAI server, loads nothing more once it has seen it: each request that needs a model
loaded gets the message, without another try. Restart the process. An isolated model's worker is a process of its own,
so it restarts itself: the call that failed (or the load) is told that the device was lost in the model's worker, with
the backend's message as its cause, and the next one runs in a new worker. Your process, and a `ModelPool` in it, go on.

| Backend | When a computation fails |
|---|---|
| Vulkan | as above |
| Metal | as above |
| HIP, CUDA | the engine ends the process. Isolate the model to lose only its worker |
| CPU | as above |

## Device lost or ring timeout on long video

**What you see:** a long LTX clip on Vulkan (a 313-frame clip refined at 1344×896, for example) loses the device on
its first refine step, and `journalctl -k` shows `amdgpu ... ring comp_... timeout` followed by a GPU reset. A second
reset in a row can take the display down with it.

**Why:** at that size the refine works on 47,040 video tokens, and some single GPU dispatches run for seconds: the
video self-attention (one flash-attention node, about 3.6e13 FLOP, 4.5 to 7.6 s on the Radeon 8060S) and each of
LTX's int8 feed-forward matmuls (about 2.7 s). amdgpu kills any job that runs longer than its `lockup_timeout` (2 s for
compute on this kernel). Fewer nodes per submission can't help: one node is already the smallest unit.

**The fix:** Fornax4j's stable-diffusion.cpp carries a patch (`native/patches/stable-diffusion.cpp/0003`) that splits
long work into chunks of rows, each its own node: attention by query rows, linear layers and feed-forwards by token
rows. Rows are independent, so at the defaults the output is the same (test clips came out bit-identical with and
without it; budgets far below the defaults aren't guaranteed to be). A
last chunk under 64 rows is merged into the one before. The split is on by default only on Vulkan, the backend with
the timeout. Two environment variables set the size of one chunk in FLOPs; a positive value also turns the split on
for other backends, and `0` (or a negative or unparsable value) turns it off:

- `SD_FA_CHUNK_FLOPS` for attention: the default, 1e12, is 0.12 to 0.21 s on the 8060S.
- `SD_FF_CHUNK_FLOPS` for each matmul of a linear layer: the default, 4e11, is about 0.2 s for LTX's int8
  feed-forward on the 8060S (0.27 s at worst).

Both leave several times the margin to 2 s; lower them for a slower GPU. A submission of several chunks is still one
job: the submit budget (`-Dfornax.gpu.submitBudgetMs`, on by default) keeps attention chunks apart, but it can't estimate
the int8 feed-forward matmuls (stable-diffusion.cpp's own ops), so keep `-Dfornax.vulkan.maxNodesPerSubmit` low too (1
or 2 for long video). HIP has no such timeout and is
also faster (see [the video guide](/docs/guides/video/#long-clips)).

**Fallback: raise the timeout.** amdgpu takes the timeout as a kernel parameter, in milliseconds, for the graphics,
compute, SDMA and video queues in that order. On Fedora:

```sh
sudo grubby --update-kernel=ALL --args="amdgpu.lockup_timeout=10000,60000,10000,10000"
```

Reboot for it to take effect. This gives compute work 60 s. The cost: the watchdog is how the kernel recovers from a
GPU that really has hung, so a hung job now freezes the GPU (and, on an APU like the 8060S, the display) for up to a
minute before the reset, and a desktop on the same GPU can stall while a long dispatch runs. Remove it with
`sudo grubby --update-kernel=ALL --remove-args="amdgpu.lockup_timeout"`.

## ACE-Step on a power-limited GPU

acestep.cpp's default VAE decode tile of 1024 frames hung the GPU on battery: the same compute timeout. Fornax4j's layer
over it decodes in 512-frame tiles instead. If that still hangs, go lower:

```sh
FORNAX_ACESTEP_VAE_CHUNK=256 ./gradlew song --args='song.wav'
```

## bf16 checkpoints on AMD Vulkan (RADV)

**What you see:** a run aborts on the CPU backend, unable to add f32 and bf16.

**Why:** the Radeon 8060S's Vulkan driver reports no bf16 support (`bf16: 0`), so bf16 operations fall back to the
CPU, which has no f32 + bf16 add. In LTX-2.5 the tensor at fault was `keyframes_abs_pos_embedding`, which
stable-diffusion.cpp's `tensor_type_rules` skip (they never convert names containing `embedding`), so rules alone
couldn't fix it.

**Fix:** from 0.3.0 nothing: stable-diffusion.cpp loads that tensor as f32 itself
(leejet/stable-diffusion.cpp#2432, which Fornax4j's pin includes). On 0.2.0, `Config.builder().model("ltx-…")` sets
`DiffusionModel.Config.LTX_BF16_TO_F32`; loading file by file, set it with `.set("tensor_type_rules", …)`. 0.2.0
carries the patch that lets those rules reach any tensor.

## A hires refine that ghosts

**What you see:** a two-stage video (or image) whose refined output has ghosting and ghost structures.

**Why:** stable-diffusion.cpp only runs a learned hires upscaler when `hires.upscaler` is `"model"`. With any other
value, or none, it interpolates the latent (bilinearly, by default) and silently ignores `hires.model_path`.
Refining an interpolated video latent ghosts.

**Fix:** set `hires.upscaler` to `"model"`. Fornax4j now does this for you when you give `hires.model_path` without an
upscaler, and refuses a model path combined with any other upscaler.

## A crash in libamdhip64 on HIP

**What you see:** on the HIP backend, the JVM segfaults inside `libamdhip64` (seen with LTX, during text encoding).

**Why:** ggml's HIP backend captures its work as a HIP graph, and ROCm's `hip::Graph::ScheduleOneNode` recurses once
per node. A JVM thread's stack is smaller than a command-line tool's 8 MB main thread, and it overflows.

**Fix:** none needed: Fornax4j sets `GGML_CUDA_DISABLE_GRAPHS=1` by default. If you turned graphs on with
`-Dfornax.gpu.graphs=true`, turn them off again.

## ROCm installed, but `native/build.sh hip` can't find it

Fedora's own ROCm packages live in `/usr`, not `/opt/rocm`. The build script falls back to `/usr/lib64` when
`/opt/rocm/lib` isn't there; for anywhere else, set `ROCM_PATH`.

## LTX-2.5 without sound

LTX-2.5 generates sound and picture together. Leaving out `audio_vae_path` removes the audio stream. That didn't
cause any of the artifacts above, but it isn't how the model was trained to run, so keep it.

## Matching ComfyUI's LTX-2.5 workflow

Fornax4j's two-stage recipe (`./gradlew video -Precipe=two-stage`) reproduces ComfyUI's "Image to Video (LTX-2.5)"
workflow node by node. The mapping is on the [Video](/docs/guides/video/#the-two-stage-recipe) page.

## Text to speech: a 2^64-byte allocation

If you build on llama.cpp's TTS code yourself: `common_init_from_params()` expects `common_params_parse()` to have
run first, because the parser fills in the thread counts afterwards (`postprocess_cpu_params`). Without that, the
thread pool is sized from -1 and ggml tries to allocate 2^64 bytes. Fornax4j's layer calls `postprocess_cpu_params`
itself, so `fornax-tts` doesn't hit this. The research behind `fornax-tts` (which models run, their voices and licences)
is in [`docs/tts-notes.md`](https://github.com/liberation-data/fornax4j/blob/main/docs/tts-notes.md).
