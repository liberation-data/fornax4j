---
title: Choosing a GPU backend
description: Build Fornax4j's engines for Vulkan, HIP (ROCm), CUDA, Metal or the CPU, and the settings that matter on each.
---

Fornax4j's Java code is the same for every GPU. The backend is chosen when you build the native libraries: each build
goes to its own folder, `build/native/<os>-<arch>-<backend>/`, and your app loads whichever folder you point it at.

```sh
native/build.sh vulkan     # or hip | cuda | metal | cpu
native/build.sh hip sd     # one backend, some engines: llama tts sd acestep yue2 whisper demucs
```

Every backend needs JDK 25, CMake, Ninja and a C++17 compiler. The build script reads a few environment variables:

| Variable | Default | |
|---|---|---|
| `JOBS` | the number of CPUs | parallel build jobs |
| `HIP_ARCH` | `gfx1151` | the AMD GPU target for HIP |
| `ROCM_PATH` | `/opt/rocm` | where ROCm is; falls back to `/usr/lib64` (Fedora's own ROCm lives in `/usr`) |
| `CUDA_PATH` | `/usr/local/cuda` | where the CUDA toolkit is |
| `CMAKE_EXTRA` | | extra CMake arguments for every engine |

The Gradle build runs the examples and tests against `build/native/<os>-<arch>-vulkan/` unless you say otherwise:
add `-Pfornax.backend=hip` (or `cuda`, `metal`, `cpu`) to a Gradle command, or change `fornax.backend` in
`gradle.properties`.

## Which one?

| Backend | GPUs | State |
|---|---|---|
| [Vulkan](#vulkan) | AMD, Intel, NVIDIA | the backend Fornax4j is developed on; passes the test suite nightly on the Radeon 8060S; Intel and NVIDIA not tested yet |
| [HIP (ROCm)](#hip-rocm) | AMD | passes the test suite nightly on the Radeon 8060S; makes images and LTX video faster than Vulkan ([Benchmarks](/docs/benchmarks/#across-backends)) |
| [CUDA](#cuda) | NVIDIA | passes the quick test set each week on a 16 GB Tesla T4; no natives jar yet, built from the same script |
| [Metal](#metal) | Macs | passes the test suite nightly on an M2 Max; chat, images and songs [benchmarked](/docs/benchmarks/#across-backends); LTX video doesn't fit 32 GB |
| [CPU](#cpu) | none | for checking a setup; slow |

Start with Vulkan unless you have a reason not to; on NVIDIA, CUDA is the tested one.
Reports and fixes for the untested backends are welcome.

## Vulkan

Vulkan runs on AMD, Intel and NVIDIA GPUs through their ordinary graphics drivers. Building needs the Vulkan headers,
`glslc` and SPIRV-Headers; on Fedora:

```sh
sudo dnf install vulkan-headers vulkan-loader-devel glslc spirv-headers-devel
native/build.sh vulkan
```

Everything on the [Introduction](/docs/#status)'s results table ran on Vulkan, on an AMD Radeon 8060S.

**Running it** needs your GPU's Vulkan driver and the Vulkan loader. Desktop Linux usually has both; see
[Installing GPU drivers](/docs/gpu-drivers/) if not. Fornax4j won't quietly fall back to the CPU: with no GPU it stops and
says what to install. Only small embedding models and rerankers
[load on the CPU there](/docs/gpu-drivers/#embedding-models-and-rerankers-run-on-the-cpu), and their load says so.

**The driver's compute timeout.** A GPU driver resets a GPU that runs one piece of work for too long (amdgpu: 2 s),
and the work in flight is lost. Fornax4j gives ggml's Vulkan backend a time budget per submission to the GPU,
`-Dfornax.gpu.submitBudgetMs`, 300 ms by default. ggml times each submission on the GPU and learns how fast this GPU runs
each kind of heavy op, then sizes its submissions to fit in the budget. A single op predicted to run longer (a large
matrix product, a convolution, or im2col, as in a video decode) is recorded as several pieces over parts of its output,
each submitted on its own. The output is the same, bit for bit, as without the budget. The extra submissions cost a few
percent of throughput at most; `0` turns the budget off:

```sh
java -Dfornax.gpu.submitBudgetMs=150 ...            # sets GGML_VK_SUBMIT_BUDGET_MS for the engines
```

Not every op can be split: a matrix product that already splits its inner dimension (a small output over a long
one), a convolution over fewer output channels than its tile, and attention (which stable-diffusion.cpp splits itself)
run whole. The older setting still applies too, and caps the graph nodes in each submission:

```sh
java -Dfornax.vulkan.maxNodesPerSubmit=8 ...        # sets GGML_VK_MAX_NODES_PER_SUBMIT for the engines
```

**bf16 on RADV.** The Mesa driver for the Radeon 8060S reports no bf16 support, so bf16 work falls back to the CPU. A
checkpoint that mixes bf16 and f32 can then abort. See [Troubleshooting](/docs/troubleshooting/#bf16-checkpoints-on-amd-vulkan-radv).

## HIP (ROCm)

For AMD GPUs, through ROCm. Building needs ROCm's HIP compiler, hipBLAS and rocBLAS. Set `HIP_ARCH` to your GPU's
target (`gfx1151` is the Radeon 8060S in Strix Halo; `rocminfo` names yours).
[Set up on your platform](/docs/platforms/#linux-amd-with-rocm) has the whole setup, from installing ROCm to pointing
your app at the libraries.

```sh
HIP_ARCH=gfx1100 native/build.sh hip
./gradlew video -Pfornax.backend=hip --args='clip.mp4 "a potter at a wheel"'
```

The test suite passes on HIP on the 8060S (ROCm 7, `gfx1151`) every night, with the models downloaded for
embeddings, reranking and Demucs. A borderline rerank score (near 0.5) moves by up to about 0.06 between scoring a
document alone and in a batch, on HIP as in llama.cpp's own `llama-embedding`; decided scores and the ranking hold
([#80](https://github.com/liberation-data/fornax4j/issues/80)).

A GPU sums in other orders and precisions than the CPU (on RDNA3, the 8060S among them, attention and some matrix
products in fp16), so its scores can differ from the CPU's: a label's probability in a decision by up to about 0.15 on
a borderline input, for a small model such as Qwen3 0.6B, on Vulkan, HIP and Metal alike. On any one backend, a request
scores exactly alike alone or in a batch ([#875](https://github.com/liberation-data/fornax4j/issues/875)).

What Fornax4j has learned on HIP so far, with LTX-2.5 video on the 8060S:

- **No compute timeout.** ROCm work goes through user queues that the driver's compute timeout doesn't cover, so the
  long clips that lose the device on Vulkan finish on HIP.
- **Faster, here.** About 2.7× faster per LTX step than Vulkan (44 s against 119 s at 672×448×313, after a slower
  first step).
- **GPU graphs are off.** ggml can capture its work as a HIP graph, and ROCm schedules one recursively, a stack frame
  per node. On a JVM thread, whose stack is smaller than a command-line tool's 8 MB main thread, that overflowed and
  crashed during LTX's text encoding. So Fornax4j sets `GGML_CUDA_DISABLE_GRAPHS=1` before the first engine loads. Turn
  graphs back on with `-Dfornax.gpu.graphs=true`.

## CUDA

For NVIDIA GPUs. Building needs the CUDA toolkit (with cuBLAS) at `CUDA_PATH`, with `nvcc` on the `PATH`:

```sh
native/build.sh cuda
```

`scripts/gpu-tests.sh basic cuda` runs each week on a 16 GB Tesla T4: chat, batched chat, embeddings, rerank, image
generation, upscaling, music (ACE-Step), stem separation (Demucs), speech and transcription (Whisper). Its detection
test skips itself there for now ([#1370](https://github.com/liberation-data/fornax4j/issues/1370)).

`-Dfornax.gpu.graphs` applies to CUDA too: Fornax4j turns ggml's CUDA graphs off by default, as on HIP. Whether CUDA
needs that hasn't been tested; `-Dfornax.gpu.graphs=true` turns them back on.

### Testing on a 16 GB GPU

The full test suite assumes a machine with room for every model it tests (it runs nightly on 128 GB). On a smaller
GPU, such as a rented T4 or L4 or a 16 GB desktop card, `-Pfornax.gpuMemory` runs only the integration tests (`*IT`)
whose models fit:

```sh
./gradlew test --tests '*IT' -Pfornax.backend=cuda -Pfornax.gpuMemory=16
```

Each integration test declares the models it loads with `@Models`, never which GPUs it runs on, so the same switch
serves any size: `=24`, `=32`, `=96`. A test fits when the largest of its models needs at most 80% of the GPU's memory
(12.8 GB of 16), the rest being the driver's and the display's. What a model needs is the catalogue's figure, the peak
measured where it was [measured](/docs/catalogue-benchmarks/), else 1.2 times its files. The others are skipped, each
with what it needs, and listed at the end. A file a test reads without loading it onto the GPU, such as a tokenizer
or a header, is declared apart (`@Models(reads = ...)`): it is downloaded for the test, and counts for nothing here.
`-Pfornax.gpuMemory.plan=true` lists the decisions and runs nothing, with no GPU, natives or models needed. On 16 GB,
every engine is covered, among them chat and vision models up to Gemma 4 E4B and DeepSeek-R1 14B, embeddings,
reranking, Whisper, Kokoro, FLUX 3 Image Klein images with its prompt upsampler, ACE-Step turbo, YuE2, Demucs and the
Real-ESRGAN upscaler; FLUX.2 [klein], ACE-Step with its language model, gpt-oss-20b and LTX video are over it.

`-Pfornax.gpuTests=basic` runs a quick set instead: the tests tagged `basic`, one or two for each engine on a small
model (chat, embeddings, reranking, speech to text, speech, a FLUX 3 Image Klein image, upscaling, songs, stems and
detection), about 16 GB of downloads. It goes with the memory switch:

```sh
./gradlew test --tests '*IT' -Pfornax.backend=cuda -Pfornax.gpuTests=basic -Pfornax.gpuMemory=16
```

On a fresh Linux machine, `scripts/gpu-tests.sh` does it all: it builds the CUDA natives for the GPU it finds
(`vulkan` as an argument for Vulkan's), downloads the models the selected tests declare, runs them, and writes
`build/gpu-tests/summary.md`. A model the catalogue hasn't got is sized by asking the Hub before anything is
downloaded, so a test it makes too big is skipped rather than fetched for (`-Pfornax.gpuMemory.sizes` takes those
sizes). It runs the basic set; `scripts/gpu-tests.sh full` runs every test that fits (about 90 GB of downloads on
16 GB). The top of the script lists what the machine needs.

## Metal

For Macs. The build embeds the Metal shader library in each engine, so there are no separate shader files to ship.
Building needs Apple's command-line developer tools, for the compiler and the Metal frameworks.

```sh
native/build.sh metal
```

The libraries are `.dylib`s, in `build/native/macos-arm64-metal/` on Apple silicon.

Fornax4j's test suite passes on Metal on an Apple M2 Max with 32 GB (macOS 27.2) every night, with every layer on the
GPU: chat, vision, embeddings and reranking, speech, transcription, stem separation, FLUX.2 [klein] images and
upscaling, isolated workers and Dispatch. A borderline reranker score differs from Vulkan's by about 0.05, as kernels
do; the ranking is the same. Songs (ACE-Step, YuE2) and video haven't been run on a Mac yet.
Intel Macs aren't supported. To run the tests on a Mac from a Linux checkout, see `scripts/test-on-mac.sh` (or
`./gradlew testOnMac -Pfornax.macHost=<host>`).

## CPU

No GPU at all. Useful to check that a setup works, or on a machine without a supported GPU, but much slower.

```sh
native/build.sh cpu
```

## Settings, at a glance

Fornax4j passes these to the engines as environment variables before the first engine loads. A variable you set
yourself always wins.

| Setting | Default | Effect |
|---|---|---|
| `-Dfornax.gpu.graphs` | `false` | ggml's CUDA and HIP graph capture; `false` sets `GGML_CUDA_DISABLE_GRAPHS=1` |
| `-Dfornax.vulkan.maxNodesPerSubmit` | ggml's (100) | graph nodes per Vulkan submission; sets `GGML_VK_MAX_NODES_PER_SUBMIT` |
| `-Dfornax.gpu.submitBudgetMs` | `300` | GPU time per Vulkan submission, in ms; longer ops are split, with the same output. `0`: off. Sets `GGML_VK_SUBMIT_BUDGET_MS` |

And these the engines read themselves:

| Variable | Default | Effect |
|---|---|---|
| `FORNAX_VERBOSE` | unset | `1` shows the engines' own logs; `debug` (for stable-diffusion.cpp) shows everything |
| `FORNAX_ACESTEP_VAE_CHUNK` | `512` | frames per ACE-Step VAE decode tile; smaller means shorter GPU dispatches |
| `GGML_VK_MAX_NODES_PER_SUBMIT` | 100 | as `-Dfornax.vulkan.maxNodesPerSubmit` |
| `GGML_VK_SUBMIT_BUDGET_MS` | `300` (set by Fornax4j) | as `-Dfornax.gpu.submitBudgetMs` |
| `GGML_VK_SUBMIT_BUDGET_LOG` | unset | set: ggml logs each timed submission and each op it splits, through ggml's log |
| `GGML_CUDA_DISABLE_GRAPHS` | `1` (set by Fornax4j) | as `-Dfornax.gpu.graphs` |

Where your app finds the libraries (`-Dfornax.library.path` and the rest) is on
[Getting started](/docs/getting-started/#in-your-own-application).
