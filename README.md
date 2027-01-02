<a href="https://fornax4j.org/"><img src="https://raw.githubusercontent.com/liberation-data/fornax4j/main/website/public/images/splash.jpg" alt="fornax4j: open generative models for the JVM"></a>

# Fornax4j

[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://www.apache.org/licenses/LICENSE-2.0)
[![GitHub stars](https://img.shields.io/github/stars/liberation-data/fornax4j?style=social)](https://github.com/liberation-data/fornax4j/stargazers)

<p align="center">
  <a href="https://fornax4j.org/#video" target="_blank">
    <img src="https://raw.githubusercontent.com/liberation-data/fornax4j/main/website/public/video/explainer-poster.jpg" alt="Watch: Fornax in two minutes (2:31)" width="700">
  </a>
  <br>
  <a href="https://fornax4j.org/#video" target="_blank">▶ Watch Fornax in two minutes</a> (2:31, with captions)
</p>

**Call open-weight models (language, vision, speech, images, songs, video) as plain Java methods, running on your GPU, inside your JVM.**

> **Fornax is alpha.** Please don't use it in production without talking to us first: [Liberation Data](https://liberation-data.com).

Try it with one line, with nothing installed but [JBang](https://www.jbang.dev) (JBang fetches a Java
22 or newer if you have none):

```sh
jbang fornax@fornax4j chat qwen3-4b "Write a haiku about a kiln"   # downloads the model on first use
```

`jbang image@fornax4j flux2-klein "a brick kiln at dusk"`, `song@`, `speak@`, `transcribe@`, `see@` and `server@` work the same
way: they are the [`fornax` command](https://fornax4j.org/docs/guides/cli/), run from Maven Central.

> Fornax was called **Kiln** until 0.1.0. Here's what changed:
> - **Maven:** `org.kiln4j:kiln-*` is now `org.fornax4j:fornax-*`.
> - **Packages:** `org.liberationdata.kiln` is now `org.fornax4j`.
> - **Settings:** `kiln.*` properties are now `fornax.*`, and `KILN_*` environment variables are now `FORNAX_*`.
> - **Studio:** Fornax4j Studio keeps using an existing `~/.kiln-studio`.

<!-- snippet: Readme#chat -->
```java
try (var llm = new LlamaModel("unsloth/Qwen3-4B-Instruct-2507-GGUF:Q4_K_M")) {   // downloaded on first use, then loaded onto the GPU
    llm.chat(List.of(Message.user("Name a country song about a robot.")), Options.DEFAULT, System.out::print);
}
```

**Why:** no overhead between your code and the model.

- **The native runners themselves.** Fornax calls llama.cpp, stable-diffusion.cpp, acestep.cpp, yue2.cpp,
  whisper.cpp and stems.cpp directly. These are the same C/C++ engines the CLIs and servers use, so you get their speed and their model
  support.
- **On the GPU.** Vulkan today (AMD, Intel, NVIDIA). ROCm, CUDA and Metal builds come from the same script.
- **Nothing in between.** A Fornax call is a native function call through Java's Foreign Function & Memory API.
  There is no Python, no model server, no HTTP, no JSON round trip and no second process. Weights stay resident
  between calls, and tokens stream back to a Java callback as they are produced.

Fornax binds native inference engines with Java's Foreign Function & Memory API (Java 22 or newer):

| Module | Engine | Models |
|---|---|---|
| `fornax-llama` | [llama.cpp](https://github.com/ggml-org/llama.cpp) (with `mtmd` for images) | any GGUF language model (Qwen, Llama, Gemma, Mistral, ...); vision language models (Qwen3-VL, PaddleOCR-VL, MedGemma, ...); embedding and reranker models (Qwen3-Embedding, EmbeddingGemma 2, bge-m3, MiniLM, BGE small, nomic-embed-text, Qwen3-Reranker) |
| `fornax-jitllm` | [jitllm](https://github.com/beehive-lab/jitllm) (Java, on the GPU through [TornadoVM](https://github.com/beehive-lab/TornadoVM)) | GGUF language and embedding models (Llama, Qwen, Gemma, Mistral, Granite, ...): an alternative to `fornax-llama` for text |
| `fornax-tts` | [llama.cpp](https://github.com/ggml-org/llama.cpp) (`mtmd`) | text to speech: Kokoro, ZONOS3, LFM3-Audio, Chatterbox, VoxCPM2, ... |
| `fornax-sd` | [stable-diffusion.cpp](https://github.com/leejet/stable-diffusion.cpp) | FLUX.1/FLUX.2, Qwen-Image and Qwen-Image-Edit, SD 1.x/2.x/XL/3, Wan, LTX |
| `fornax-acestep` | [acestep.cpp](https://github.com/ServeurpersoCom/acestep.cpp) | ACE-Step 1.5 songs (vocals, lyrics, up to several minutes) |
| `fornax-yue2` | [yue2.cpp](https://github.com/ServeurpersoCom/yue2.cpp) | YuE2 songs |
| `fornax-whisper` | [whisper.cpp](https://github.com/ggml-org/whisper.cpp) | speech to text with word timings: Whisper large-v3-turbo, base.en, any ggml Whisper |
| `fornax-demucs` | [stems.cpp](https://github.com/betweentwomidnights/stems.cpp) | stem separation (vocals and backing, or drums, bass, other, vocals): HTDemucs v4, 6-stem and fine-tuned |
| `fornax-onnx` | [ONNX Runtime](https://onnxruntime.ai/) | detection and segmentation: Grounding DINO finds what you name in an image, SAM 2.1 outlines it and measures it, Florence-2 finds and names what's in it, captions it and reads its text; on the CPU for now |
| `fornax-av` | [FFmpeg](https://ffmpeg.org/) (LGPL-only build) | audio decoding to `Audio`: MP3, Ogg Opus and Vorbis, FLAC, WebM, WAV, from files, bytes and live streams, always in a confined worker process ([guide](https://fornax4j.org/docs/guides/audio-decoding/)) |

Images and songs work the same way, and a vision language model takes images in:

<!-- snippet: Readme#models -->
```java
try (var songs = new AceStepModel("ace-step")) {   // a catalogue set: its four files, downloaded on first use
    songs.generate(requestJson).audio().writeWav(new File("song.wav"));
}

try (var images = new DiffusionModel(DiffusionModel.Config.builder().model("flux2-klein").build())) {
    BufferedImage img = images.generate(new DiffusionModel.Request("a neon sign", 1024, 1024, 20, 4.0, 7)).get(0);
}

try (var vlm = new LlamaModel(LlamaModel.Weights.QWEN3_VL_4B)) {   // the GGUF plus its mmproj (vision encoder)
    String invoiceJson = vlm.extract(List.of(Message.user("Read this invoice.", Image.read(Path.of("invoice.png")))),
            invoiceSchema, Options.DEFAULT.withTemperature(0));      // constrained to a JSON schema
}
```

`DiffusionModel` also edits: a `Request` can carry reference images (Qwen-Image-Edit, FLUX.2, FLUX 3 Image Klein), an init image and
strength (img2img), a mask (inpainting), a ControlNet hint and LoRAs. `Upscaler` runs ESRGAN models. See the
[images guide](https://fornax4j.org/docs/guides/images/).

## jitllm: language models in Java

`fornax-jitllm` runs GGUF language and embedding models on [jitllm](https://github.com/beehive-lab/jitllm), an
inference engine written in Java whose GPU kernels [TornadoVM](https://github.com/beehive-lab/TornadoVM) compiles at
run time for CUDA, OpenCL or Metal. `JitLlmModel` takes the same `Message`s and `Options` as `LlamaModel` and gives the
same `Result`:

<!-- snippet: Readme#jitllm -->
```java
try (var llm = new JitLlmModel("unsloth/Qwen3-4B-Instruct-2507-GGUF:Q4_K_M")) {   // same messages, options and result as LlamaModel
    llm.chat(List.of(Message.user("Name a country song about a robot.")), Options.DEFAULT, System.out::print);
}
```

It needs a TornadoVM SDK for your JDK and GPU (`TORNADOVM_HOME`, 8.3.1 or newer). A JVM started with the SDK's
`tornado-argfile`, `--add-modules jdk.incubator.vector`, `-Duse.tornadovm=true` and
`-Dtornado.tvm.maxbytecodesize=65536` runs the model in-process; any other JVM runs it in a
[worker process](https://fornax4j.org/docs/guides/isolation/) that Fornax starts with those options, so a plain `java`
or `./gradlew run` works too. TornadoVM's device memory budget is 14 GB, as for the
`jitllm` command; set `-Dtornado.device.memory=...` to change it. From the command line:

```sh
fornax chat qwen3-4b "Write a haiku about a kiln" --engine jitllm
fornax server -m qwen3-4b --engine jitllm      # chat (streaming) and embeddings over the OpenAI API
```

`FornaxServer.builder().languageEngine(LanguageEngine.JITLLM)` does the same from Java. jitllm runs text only: tool
calls, JSON-schema output, images, reranking and `--parallel` stay with llama.cpp, and the server answers a request
that needs them with a 400. It samples with temperature and top-p: `min_p` and `top_k` are ignored.

## Getting started

Fornax is on Maven Central as `org.fornax4j`. Add an engine module (`fornax-llama`, `fornax-tts`, `fornax-sd`, `fornax-acestep`,
`fornax-yue2`, `fornax-whisper` or `fornax-demucs`), or `fornax` for all of them at once, and the **natives jar** for your
platform, which holds the engines' native libraries.

The quickest start is [`samples/hello-fornax`](samples/hello-fornax): a standalone app for Gradle and Maven that streams
a chat reply from Qwen3 4B. Copy it out and run `./gradlew run` or `mvn -q compile exec:java`.

The natives jars:

| Natives artifact | Platform | GPU backend |
|---|---|---|
| `fornax-natives-linux-x86_64-vulkan` | Linux x86-64 (glibc 2.39+: Ubuntu 24.04, Fedora 40 or newer) | Vulkan (AMD, Intel, NVIDIA) |
| `fornax-natives-macos-aarch64-metal` | macOS 13.3+ on Apple silicon | Metal |

No Windows natives jar yet: `native/build.sh` builds the engines in MSYS2's UCRT64 shell, experimentally
([#121](https://github.com/liberation-data/fornax4j/issues/121)).

On Linux, the GPU's Vulkan driver must be installed (it usually is; if not, see
[Installing GPU drivers](https://fornax4j.org/docs/gpu-drivers/)). With no GPU, Fornax stops rather than run on the CPU
(on Linux, and for a Vulkan build on Windows), unless `-Dfornax.allowCpu=true` (or `FORNAX_ALLOW_CPU=true`). The
exception is an embedding model or reranker of at most 1 GB, which loads on the CPU and says so.

Maven: import the BOM, then add modules without versions. `fornax-natives` brings in the natives jar for the machine
that builds (Maven activates its profiles by OS and arch):

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>org.fornax4j</groupId>
            <artifactId>fornax-bom</artifactId>
            <version>0.4.14</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <dependency>
        <groupId>org.fornax4j</groupId>
        <artifactId>fornax-llama</artifactId>
    </dependency>
    <dependency>
        <groupId>org.fornax4j</groupId>
        <artifactId>fornax-natives</artifactId>
        <type>pom</type>
        <scope>runtime</scope>
    </dependency>
</dependencies>
```

Gradle (`build.gradle.kts`), which doesn't run Maven's profiles, so it names the natives jar for the machine that builds:

```kotlin
val fornaxNatives =
    if (System.getProperty("os.name").startsWith("Mac")) "macos-aarch64-metal" else "linux-x86_64-vulkan"

dependencies {
    implementation(platform("org.fornax4j:fornax-bom:0.4.14"))
    implementation("org.fornax4j:fornax-llama")
    runtimeOnly("org.fornax4j:fornax-natives-$fornaxNatives")
}
```

Run with `--enable-native-access=ALL-UNNAMED`. The first time an engine loads, Fornax unpacks the natives jar's
libraries into a per-version cache (`~/.cache/fornax/<version>/` on Linux, `~/Library/Caches/fornax/<version>/` on
macOS; move it with `-Dfornax.cache.dir`) and loads them from there. A natives jar holds them as one `natives.tar.xz`,
under half the jar's old size, which takes a few seconds to unpack, once per version; `fornax-core` reads it with
[XZ for Java](https://tukaani.org/xz/java.html) (`org.tukaani:xz`, 0BSD), its one dependency outside the JDK.

**Choosing a backend.** Each natives jar is one platform and one GPU backend, so the jar you add is the choice.
Natives jars for different platforms can sit side by side (to ship one build for every platform, add both);
Fornax loads the one for the machine it runs on. If jars for several backends of the same platform are on the
classpath, `-Dfornax.backend=vulkan` (or `FORNAX_BACKEND`) picks one; otherwise Fornax prefers Metal, then CUDA, HIP and
Vulkan. For ROCm (HIP), CUDA or anything else, build the libraries yourself (see [Building](#building)) and point
`-Dfornax.library.path` at them, which always wins over a natives jar
([Set up on your platform](https://fornax4j.org/docs/platforms/) has the steps).

**ONNX models (`fornax-onnx`).** ONNX Runtime comes in natives jars of its own, `fornax-onnxruntime-<os>-<arch>`, for
`linux-x86_64`, `linux-aarch64` and `macos-aarch64`: ONNX Runtime 1.29.0 built from its release commit without
telemetry. With Maven, add `org.fornax4j:fornax-onnxruntime` (type `pom`, scope `runtime`) beside `fornax-onnx`, and its
profiles pick the jar for the machine, as `fornax-natives` does; with Gradle, add the jar for your platform. On Windows
there's no such jar yet: point `-Dfornax.onnxruntime.lib` at Microsoft's `onnxruntime.dll` (in its Maven Central jar,
`com.microsoft.onnxruntime:onnxruntime:1.29.0`, under `ai/onnxruntime/native/win-x64/`). Microsoft's builds send
telemetry by default; Fornax turns it off before loading the library (`ORT_DISABLE_TELEMETRY`, and
`DisableTelemetryEvents` for Windows' trace events). Windows isn't tested yet ([#291](https://github.com/liberation-data/fornax4j/issues/291)).

## Quick start (from source)

The fastest way to see Fornax work: build the engines and run the demo. One Java program has Qwen3 4B write a
country song, ACE-Step 1.5 sing it and FLUX.2 [klein] paint its cover, all in one JVM.

```sh
native/build.sh vulkan            # or hip | cuda | metal | cpu (see Building)
./gradlew single                  # writes single/single.wav, single/cover.png and single/lyrics.txt
```

The first run downloads the three models into the Hugging Face cache, logging each file; later runs need no network.
To fetch them ahead of time, run `fornax pull qwen3-4b`, `fornax pull ace-step-turbo` and `fornax pull flux2-klein`
([Models](#models) says how to get the `fornax` command).
To try models without writing code, use [Fornax4j Studio](https://github.com/liberation-data/fornax-studio).

## Status

Early. Everything below runs from Java on Linux with an AMD Radeon 8060S (Ryzen AI Max+ 395 "Strix Halo",
128 GB unified memory) using the **Vulkan** backend:

| Model | Result |
|---|---|
| Qwen3 4B Instruct (Q4_K_M) | ~70 tokens/s, streamed through a Java callback: within 3% of llama.cpp's own `llama-bench` |
| Qwen3-Embedding 0.6B (Q8_0) | ~420 embeddings/s (20-token passages, 256 to a batch), matching `llama-embedding`'s vectors (cosine 1.000000) |
| Qwen3-VL 4B Instruct (Q4_K_M) | a 1000×1300 invoice to schema-checked JSON (vendor, date, 4 line items, totals) in ~6 s; images read in 0.4 to 1.6 s, then ~60 tokens/s |
| PaddleOCR-VL 1.6 (0.9B) | the same invoice's text (prompt "OCR:") in ~1.5 s, ~200 tokens/s |
| MedGemma 1.5 4B (Q4_K_M) | the same invoice to JSON in ~6 s (Gemma 3 vision: 256 tokens an image, read in ~0.8 s) |
| ACE-Step 1.5 XL turbo | a 3 min 20 s song in 57 s |
| ACE-Step 1.5 turbo | a 60 s song in ~15 s |
| YuE2 3B (Q8_0) | a 60 s song in ~60 s |
| Whisper large-v3-turbo (q5_0) | 55 s of speech in 1.8 s (31× real time, 60 words/s) with DTW word timings, beam 5 |
| HTDemucs v4 (F32) | a 3 min 9 s song split into four stems in 26 s (7.3 s of audio per second; about 2.9 on the CPU) |
| FLUX.2 [klein] base 4B (fp8) | 768×768, 12 steps in ~130 s |
| Qwen-Image 2512 (fp8) | 1024×1024, 20 steps in ~13 min |

[Benchmarks](https://fornax4j.org/docs/benchmarks/) sets these against each engine's own tool and against ComfyUI, with
the command behind every figure. [Catalogue measurements](https://fornax4j.org/docs/catalogue-benchmarks/) gives
each catalogue model's peak memory and speed on an AMD Strix Halo (Vulkan and HIP) and an Apple M2 Max (Metal).

The build script also knows the **ROCm (HIP)**, **CUDA** and **Metal** backends of the underlying engines. HIP passes
the test suite on the same machine every night and has run LTX-2.5 video there (about 2.7× faster per
step than Vulkan, and the way to render long clips; see
[engine notes](docs/engine-notes.md)), and Metal passes it every night on an Apple M2 Max with 32 GB (macOS 27.2: chat, vision, embeddings and reranking, speech,
transcription, stem separation, FLUX.2 [klein] images and upscaling, isolated workers and Dispatch; songs and video
haven't been run on a Mac yet). Intel Macs aren't supported. CUDA hasn't been tested yet. The Java code is the same for every backend: you pick one when you
build the native libraries. Reports and fixes welcome.

## How it works

Each engine is built into **one self-contained shared library** with its ggml linked in statically and kept
private. The engines pin different ggml versions, so this is what lets several of them share one process.

- `stable-diffusion.cpp` has a key/value C API, so `fornax-sd` binds it directly.
- `llama.cpp` has a C API too, but it passes structs by value and is mid-migration to a new batch API, so
  `fornax-llama` binds a small stable C layer (`fornax-llama/native`) instead.
- `acestep.cpp` and `yue2.cpp` are C++ only, so each gets a ~100-line C layer: JSON request in, PCM audio out.
- `whisper.cpp` has a C API, but it passes two large parameter structs by value, so `fornax-whisper` binds a small C
  layer (`fornax-whisper/native`) that takes plain arguments and a small struct of its own, and reads results back token
  by token.
- `stems.cpp` has a C ABI of size-tagged structs in a function table, so `fornax-demucs` binds a small C layer
  (`fornax-demucs/native`) over it: planar audio in, planar stems out.
- Those three are single-model engines, and their C layers follow one contract (`native/fornax_engine.h`: open, run,
  cancel, close; JSON in, JSON and planar audio out), which one Java class, `SingleModelEngine`, binds for all of them.
  A new one is its C layer over the engine, a `build.sh` function and a typed Java class
  ([engine notes](docs/engine-notes.md#single-model-engines-one-contract)).

Engine quirks and how to debug them: [docs/engine-notes.md](docs/engine-notes.md).

Every model class is `AutoCloseable`; weights are freed on `close()`, which is idempotent and safe while a call runs.
A model takes calls from any thread and runs them one at a time (a language model loaded with
[slots](https://fornax4j.org/docs/guides/language-models/#many-requests-at-once-slots) runs several together, in one
batch). The blocking methods run on your thread; the
`...Async` ones (`chatAsync`, `speakAsync`, `generateAsync`, ...) run on the model's own platform thread and return a
`CompletableFuture`, so virtual threads never pin a carrier through a generation, and streaming goes to a
`Flow.Subscriber` through a bounded buffer. `cancel()` works for every engine, and a callback that throws stops the
call and rethrows instead of crashing the JVM. See [Threading](https://fornax4j.org/docs/guides/threading/).

A native crash (a failed `GGML_ASSERT`, a segfault, a malformed GGUF) still takes the JVM down in-process, so Fornax
can also run a model in a **worker process**, opt-in: `LlamaModel.isolated(gguf)`, or `-Dfornax.isolation=process` for
every `LlamaModel`. It is the same `LlamaModel`, with the same blocking, async, streaming and cancel API. A crash fails
the call in flight with a `WorkerCrashedException`, and the next call restarts the worker and reloads the model. It
costs about 15 µs a call and a microsecond a streamed token. See [Isolation](https://fornax4j.org/docs/guides/isolation/).

`ModelPool` keeps models resident between uses, the way ComfyUI does: it unloads idle models least recently used
first to stay within a memory budget, optionally unloads after an idle timeout, and gives each model one user at a
time (or as many as its slots). Pinned models stay loaded, every load keeps a free-memory floor (on a Mac, only one over
the budget), idle models unloaded for it too, and a load that doesn't fit goes over the budget only while the floor holds; otherwise it is refused,
saying which models hold the memory. While macOS says its memory is under pressure, every load is refused.

For servers, `Dispatch` serves many models from a few worker processes: it routes each request to the worker that
already has its model loaded, loads models on demand within one memory budget (least recently used out first), queues
requests as `INTERACTIVE` or `BATCH` with aging so batch work can't starve, and reloads a crashed worker's models
elsewhere. `qwen.submit(QoS.INTERACTIVE, llm -> llm.chatAsync(messages, options))`. See
[Dispatch](https://fornax4j.org/docs/guides/dispatch/).

`LlamaModel.chatJson` does OpenAI-style chat with **tool calling**, using the model's own chat template and
tool-call format (the same templates and parsers as llama-server), or Fornax4j's generic format on a template with
none (Gemma 2, Llama 2), where llama.cpp would drop the tools: messages and tools in OpenAI's format in, a message
with `content`, `reasoning_content` and `tool_calls` out. A `json_schema` in the request constrains the reply to that
schema.

Loaded with an mmproj GGUF, a `LlamaModel` is a vision language model, through llama.cpp's `mtmd` (as `llama-mtmd-cli`
and `llama-server --mmproj` run them): `Message.user(text, images...)` with `Image.of(BufferedImage)`,
`Image.read(Path)` or `Image.decode(bytes)`; `chat`, `chatJson` and `extract` (a reply constrained to a JSON schema)
all take images. An mmproj with an audio encoder takes `Audio` the same way (`Message.user(text, audio...)`), which
runs speech recognition models such as Qwen3-ASR and LFM3-Audio, and lets Gemma 4 E4B, which takes images and audio both, answer
questions about a recording. `LlamaModel.Weights` names the models Fornax has been tried with.

Loaded in `Mode.EMBED` or `Mode.RERANK`, a `LlamaModel` is an embedding model or a reranker, through llama.cpp's
pooled embeddings output (as `llama-embedding` and `llama-server --embedding` / `--reranking` run them), for search
over your own documents (RAG) with no vector database: `fornax-core`'s `Vectors.topK` scans the vectors in memory.

<!-- snippet: Readme#search -->
```java
try (var emb = new LlamaModel(LlamaModel.Weights.QWEN3_EMBEDDING_0_6B, LlamaModel.Mode.EMBED)) {
    float[][] docs = emb.embed(passages);                                       // L2-normalised, batched
    float[] q = emb.embed(List.of(question), EmbedOptions.query("Given a question, retrieve passages that answer it"))[0];
    List<Scored> nearest = Vectors.topK(q, docs, 20);
}
try (var rr = new LlamaModel(LlamaModel.Weights.QWEN3_RERANKER_0_6B, LlamaModel.Mode.RERANK)) {
    List<Scored> best = rr.rerank(question, candidates);                        // best first
}
```

## Building

Needs JDK 25, CMake, Ninja, a C++17 compiler, and the SDK for your GPU backend
(Vulkan: the Vulkan headers, `glslc` and SPIRV-Headers; on Fedora `dnf install vulkan-headers vulkan-loader-devel glslc spirv-headers-devel`).

```sh
native/build.sh vulkan            # or hip | cuda | metal | cpu; optionally list engines: llama tts sd acestep yue2 whisper demucs
./gradlew build
```

`native/build.sh` clones the engines at the commits pinned in `native/engines.properties` into `engines-src/`,
applies Fornax's patches from `native/patches/` (when a pin or a patch changes, it first resets that engine's tracked
files and its submodules', so keep no edits of your own there), and writes the libraries to
`build/native/<os>-<arch>-<backend>/`.
The Gradle build points the examples and tests at that folder; pick another backend with `-Pfornax.backend=hip`.
Without it, `./gradlew build` still compiles every module and runs the tests that need no engine library and no
model (the rest skip themselves): what CI runs on every pull request (`.github/workflows/ci.yml`), along with a
canary that publishes to a local repository and builds `samples/hello-fornax` against it.
The integration tests skip any model that isn't downloaded; `scripts/test-models.sh` fetches the ones they use
(about 35 GB, small enough for a 32 GB machine).

From Linux, `./gradlew testOnMac -Pfornax.macHost=<host>` (or `scripts/test-on-mac.sh <host>`) runs the tests on a Mac
over SSH against Metal: it copies the working tree there, builds the Metal libraries, runs `./gradlew test` and brings
the reports back to `build/mac-test/` (Gradle arguments go after the host, or in
`-Pfornax.macTestArgs='--tests *LlamaModelIT'`). The Mac needs Xcode's command-line tools, JDK 25, CMake and Ninja.

To use your own build in an application, put the libraries on `-Dfornax.library.path=<dir>` (or `FORNAX_LIBRARY_PATH`;
a full path, as a relative one is refused) and run with `--enable-native-access=ALL-UNNAMED`; an explicit path wins over a
natives jar. Set `FORNAX_VERBOSE=1` to see the
engines' own logs.

On a power-limited GPU (for example a laptop on battery), a single long GPU dispatch can exceed the driver's
compute timeout and lose the device. Fornax decodes ACE-Step audio in 512-frame tiles to avoid that; tune it with
`FORNAX_ACESTEP_VAE_CHUNK`.

## Models

Fetch a model with `fornax pull <alias>`. To get the `fornax` command, install Fornax4j Studio and choose
**Install fornax command** from its menu, run
`jbang fornax@fornax4j` or [install.sh](https://fornax4j.org/install.sh), or build it from source (see
[The fornax command](#the-fornax-command)).

```sh
fornax pull qwen3-4b        # chat
fornax pull flux2-klein     # an image model: diffusion model, VAE and text encoder, from three repos
fornax list                 # every alias, what is downloaded, and other GGUF models in the cache
```

<!-- catalogue:aliases -->

The aliases are Fornax's model catalogue (`ModelCatalog`), with their sizes and licenses on the [Models
page](https://fornax4j.org/docs/models/): `qwen3-0.6b`, `qwen3-4b`, `gpt-oss-20b`, `qwen3-coder-30b`, `hy-mt3-1.8b`,
`hy-mt3-7b`, `deepseek-r1-8b`, `deepseek-r1-14b`, `deepseek-r1-32b`, `granite-4.2-8b`, `gpt-oss-120b`, `gemma4-e4b-q4`,
`qwen3-vl-4b`, `paddleocr-vl`, `glm-ocr`, `lightonocr-2-1b`, `medgemma-4b`, `ocria-1`, `qwen3.5-4b`, `qwen3.5-9b`,
`gemma4-e4b`, `gemma4-26b`, `qwen3.8-27b`, `inkling-2-mini`, `qwen4-35b`, `all-minilm-l6-v2`, `bge-small-en-v1.5`,
`nomic-embed-text-v1.5`, `qwen3-embedding-0.6b`, `bge-m3`, `qwen3-reranker-0.6b`, `kokoro`, `zonos3-mini`, `voxcpm2`,
`lfm3-audio`, `whisper-large-v3-turbo`, `whisper-base.en`, `qwen3-asr-0.6b`, `qwen3-asr-1.7b`, `lfm3-audio-asr`,
`flux2-klein`, `flux3-klein`, `qwen-image`, `qwen-image-edit`, `z-image-turbo`, `ernie-image-turbo`, `ace-step-turbo`,
`ace-step`, `ace-step-xl-turbo`, `ace-step-xl`, `yue2`, `ltx-2.5-distilled`, `ltx-2.5-dev`, `grounding-dino-tiny`,
`sam2.1-tiny`, `sam2.1-small`, `florence-2-base` and `silero-vad`.

<!-- /catalogue:aliases -->
`fornax pull` also takes a repo (`fornax pull unsloth/Qwen3-4B-Instruct-2507-GGUF:Q4_K_M`, or file names and globs).

Files go to the shared server's Hugging Face cache (the `model-cache` a `shared-server.properties` names, else
`~/.cache/huggingface/hub`; `HF_HOME` and `HF_HUB_CACHE` don't move it, and `fornax` warns when they name another), in
the layout `hf download` uses. There is one cache: `fornax`, `hf`, Fornax4j Studio and your own app all see the same files, and nothing
is downloaded twice. Fornax also finds weights in a ComfyUI models folder (`FORNAX_MODEL_DIRS`).

From Java, the same thing is `FornaxHub`, in `fornax-core`: `FornaxHub.standard().pull(ModelCatalog.require("flux2-klein"),
listener)` fetches a model's missing files with resume, SHA-256 checks, progress, and a token for gated repos; it also
reports what is on disk and evicts a model's files. Or pass file paths directly. See
[Downloading models](https://fornax4j.org/docs/guides/models/).

A model that isn't in the catalogue has no alias: fetch it by repo and file name with `fornax pull` (above), or, as
a fallback, with the Hugging Face CLI. The reranker and stem splitter the examples use are such models (their embedder
is in the catalogue: `fornax pull qwen3-embedding-0.6b`):

```sh
hf download ggml-org/Qwen3-Reranker-0.6B-Q8_0-GGUF qwen3-reranker-0.6b-q8_0.gguf
hf download thepatch/htdemucs-GGUF htdemucs-42M-v1.0-F32.gguf
```

For a catalogue model, use `fornax pull <alias>`: Fornax4j loads a catalogue model's files at the commit the catalogue
pins, and `hf download` fetches `main`. If the repo has changed a file since, `hf download` needs the `--revision` that
`HfCache.require`'s error names.

## The fornax command

`fornax` fetches models and tries them without writing any code:

```sh
fornax pull qwen3-4b                              # an alias: every file the model needs
fornax pull unsloth/Qwen3-4B-Instruct-2507-GGUF   # lists the repo's GGUF models and asks which
fornax pull bartowski/google_gemma-3-4b-it-GGUF:Q4_K_M
fornax list                                       # the catalogue, what is downloaded, sizes
fornax rm flux2-klein                             # delete a model's files from the cache; --dry-run lists them
fornax rm bartowski/google_gemma-3-4b-it-GGUF:Q4_K_M   # or one pulled by reference
fornax chat qwen3-4b "Write a haiku about a fornax"
fornax chat qwen3-4b                              # interactive; /reset, /exit
fornax image flux2-klein "a brick kiln at dusk"   # -> image.png; --width --height --steps --cfg --seed --out
fornax song ace-step-turbo "acoustic folk, warm vocal" --lyrics words.txt --seconds 60   # -> song.wav
fornax speak "Hello from Fornax"                  # kokoro -> speech.wav; --voice, --list-voices
fornax transcribe speech.wav                      # whisper-base.en; --words for each word's times
fornax transcribe speech.wav --model qwen3-asr-0.6b   # text only, about twice Whisper large-v3-turbo's speed
fornax see qwen3-vl-4b image.png "What is by the door?"
fornax server -m qwen3-4b                         # an OpenAI-compatible API at http://127.0.0.1:54154/v1
fornax test flux2-klein                           # load, generate a little, report speed
fornax info                                       # Java, native libraries, devices, cache, token
```

Every command that runs a model downloads it first if it isn't in the cache yet, as `fornax pull` would. `image`, `song`
and `speak` write to `--out` (else `image.png`, `song.wav` or `speech.wav` here, numbered rather than overwrite one).
A reasoning model's reasoning (Qwen3's `<think>` blocks, gpt-oss's analysis) is kept out of the answer in `fornax
chat`; `--think` shows it, `--no-think` skips the reasoning where the model's template allows (Qwen3.5 by its alias
skips it unless `--think` is given), and `--effort low|medium|high` sets how long gpt-oss reasons. A gated repo
(LTX-2.5) needs its terms accepted on huggingface.co and `HF_TOKEN` (or `hf auth login`); the error says so.
Before a command loads a model it checks the model's size against free memory: a language model whose GPU layers can't
fit is refused (`--force` loads it anyway), and one that may not fit loads with a notice; see
[When a model may not fit](https://fornax4j.org/docs/guides/cli/#when-a-model-may-not-fit).

**Installing it.** Fornax4j Studio installs `fornax` onto your `PATH` from its menu, **Install fornax command**, using
Studio's own Java and engines. On a machine without a desktop, such as a
server, `curl -fsSL https://fornax4j.org/install.sh | sh` (or read it first with `curl -fsSLO` and `less`, where `q` quits)
installs the release's `fornax-cli` zip for Linux x86_64 or an Apple-silicon Mac into `~/.local`, checked against its
`SHA256SUMS`, on a Java 22 or newer you already have; see [The fornax command](https://fornax4j.org/docs/guides/cli/).
Or build it from source: it needs JDK 25 to build and Java 22 or newer to run (`JAVA_HOME`, or `java` on
`PATH`).

```sh
native/build.sh vulkan                          # the engines (or -Pfornax.cli.nativesVersion=0.4.12, below)
./gradlew :fornax-cli:installDist                 # -> fornax-cli/build/install/fornax-cli/{bin,lib}
export PATH="$PWD/fornax-cli/build/install/fornax-cli/bin:$PATH"
```

The distribution's `lib/` holds the natives jar of each platform built in `build/native/`; with
`-Pfornax.cli.nativesVersion=0.4.12` it takes this platform's from Maven Central instead. `FORNAX_LIBRARY_PATH` points
it at other native libraries. The launcher, `bin/fornax`, takes its Java, its jars and its natives from `FORNAX_JAVA`,
`FORNAX_CLI_LIB` and `FORNAX_LIBRARY_PATH`, or from placeholders an installer fills in; see
[The fornax command](https://fornax4j.org/docs/guides/cli/).

Check each model's license before you use what it makes. Some are non-commercial: YuE2's weights are
CC BY-NC 4.0, for example. OCRia-1's license isn't open source: past US$2M in revenue or funding, only personal or
research use.

## Skills for Claude Code

A plugin that lets [Claude Code](https://claude.com/claude-code) run open models on your own machine: try models on your
own prompts and tools, make images, speech and songs, transcribe audio and read images.

```sh
claude plugin marketplace add liberation-data/fornax4j --sparse .claude-plugin plugins
claude plugin install fornax4j@fornax4j
```

It needs either `fornax` (0.3.7 or newer) on your `PATH` or JBang, and has been tested on Linux. See
[Skills for Claude Code](https://fornax4j.org/docs/guides/claude-code/).

## The OpenAI-compatible server

`fornax server` (or `FornaxServer`, in the `fornax-server` module: the JDK, and `org.tukaani:xz` through fornax-core) serves Fornax's models over an
OpenAI-compatible HTTP API, so any OpenAI client, agent framework or tool can use them with no Java code:

```sh
fornax server -m qwen3-4b
curl -s localhost:54154/v1/chat/completions -d '{"messages":[{"role":"user","content":"Hi"}]}'
```

<!-- snippet: OpenAiServer#readme -->
```java
try (var server = FornaxServer.builder().model("qwen3-4b").build().start()) {
    server.await();   // OpenAI base URL: server.url(), http://127.0.0.1:54154/v1
}
```

It serves `POST /v1/chat/completions` (streaming, tools and `tool_calls`, `response_format` JSON schemas, `stop`,
images for a vision model), `GET /v1/models`, `POST /v1/embeddings`, `POST /v1/rerank` (a reranker GGUF's scores, best
first), `POST /v1/images/generations` (base64 PNGs), `POST /v1/images/edits` (PNG or JPEG images edited as a prompt
says, by Qwen-Image-Edit, FLUX.2 [klein] or FLUX 3 Image Klein),
`POST /v1/audio/speech` (WAV, at a `sample_rate` if asked), `POST /v1/audio/transcriptions` (a WAV file; Whisper, or Qwen3-ASR or LFM3-Audio as text alone), `POST /v1/audio/stems` (a WAV file
split into stems by a stems.cpp GGUF such as HTDemucs, each a base64 WAV) and `POST /v1/audio/songs` (a song from a
style and lyrics by a catalogue song set, ACE-Step or YuE2, as a base64 WAV), `POST /v1/videos` (an LTX-2.5 clip
with sound as a job, polled at `GET /v1/videos/{id}`, its mp4 at `/content`; needs ffmpeg), `POST /v1/detections`
(boxes round the things in a PNG or JPEG: what labels name, by Grounding DINO, or with no labels what Florence-2 finds
and names; needs ONNX Runtime), and loads, unloads and pins models on
disk for a host that manages memory (`POST /v1/models/{id}/load`, `/unload`, `/pin`, `DELETE /v1/models/{id}/pin`;
a load or pin may ask for a chat model's `context_length`, and `GET /v1/models/{id}/estimate?context_length=N` says
what each size would take first, as a load and as a pin; pins are saved in `--data-dir`, with their sizes, and outlast a restart), and downloads one to its cache when a client asks
(`POST /v1/models/{id}/download`, with its progress in `GET /v1/models`; off with `--no-download-route`; a model so downloaded, or loaded, by `org/name:TAG` reference is saved in `--data-dir` too and served again after a restart while its files are on disk). A request may name the `-m`
models and models already downloaded, which `GET /v1/models` lists: catalogue models, and any GGUF model in the
Hugging Face cache by `org/name:TAG` (with `--allow-downloads`, any model Fornax loads: alias,
`org/name:TAG` or path, downloaded on first use), kept loaded in a `ModelPool` within `--budget-gb`; with
`--load explicit`, a request loads nothing (a model not loaded is a 409) and only `/load` and `/pin` load one. It listens on 127.0.0.1, refuses a foreign `Host` (DNS rebinding) and web pages unless `--cors`
allows their origin, and with `--keys` (named keys, made with `fornax server keys add`) or `--api-key` needs
`Authorization: Bearer`, and answers a key holder's challenge so a client can tell it's the real server. With
`--voice-plugin NAME`, beside `/v1` and under the same keys, it serves voice on this computer for an app beside it,
through the plugin NAME, one that listens and speaks (such as [Mauna](https://github.com/liberation-data/mauna)):
`GET /api/voice` says whether that plugin can listen and speak here now (`{available, reason, baseUrl}`: started, on
loopback, a GPU here, and a speech recognition model and a voice it has; `baseUrl` its own listener, never another
computer's), `POST /api/voice/keys {"user"}` makes a key for that user's listen and speak sockets only (`201 {keyId,
key, baseUrl}`, a 409 with the reason while voice isn't available), and `DELETE /api/voice/keys/{keyId}` revokes one
(204, or 404; 503 while the plugin isn't running). The plugin keeps the keys, asked with the caller's own key: they open
nothing on `/v1`. A plugin that doesn't answer within the request's 4 seconds is a 502 to a POST or
DELETE (`GET /api/voice` says so in `reason`). A server without keys refuses
`--voice-plugin` when it listens past loopback ([#837](https://github.com/liberation-data/fornax4j/issues/837)). See
[OpenAI-compatible server](https://fornax4j.org/docs/guides/openai-server/).

## Examples

```sh
./gradlew single    # three engines, one JVM: an LLM writes a song, ACE-Step sings it, FLUX.2 klein paints the cover
./gradlew chat --args='"Write a haiku about a fornax"'
./gradlew song --args='song.wav'                         # -Pdit=xl-turbo for the larger model
./gradlew yue2 --args='yue2-song.wav'
./gradlew speak --args='out.wav "Hello from the JVM" bm_george'   # -Pmodel=zonos3|lfm3-audio|chatterbox-turbo|...
./gradlew transcribe --args='audio.wav'                  # prints the text; writes audio.words.tsv and audio.srt
./gradlew separate --args='song.wav'                     # writes song-vocals.wav and song-backing.wav; --all for every stem
./gradlew image --args='klein out.png "a neon sign that says FORNAX"' -Psteps=12 -Pwidth=768 -Pheight=768
./gradlew see --args='photo.jpg "What is in this picture?"'      # -Pmodel=qwen3-vl-4b|paddleocr-vl|medgemma-4b
./gradlew see --args='form.png "Fill in the fields."' -Pschema=schema.json   # a reply that follows a JSON schema
./gradlew invoice   # draws a made-up invoice and reads it into JSON; -Pmodel=paddleocr-vl reads it with OCR first
./gradlew defects   # a tray of parts with a dented one: Qwen3-VL boxes the defects (out/defects-found.png)
./gradlew edit --args='in.png out.png "the same street in snow"' -Pstrength=0.6   # img2img; -Pmask=m.png inpaints
./gradlew edit --args='in.png out.png "make the sign say FORNAX"' -Pmodel=qwen-edit -Plora=lightning.safetensors:1 -Psteps=4 -Pcfg=1
./gradlew upscale --args='in.png out.png'                # RealESRGAN_x4plus: 4x
./gradlew search --args='docs "Why does a long video lose the GPU on Vulkan?"'   # embed, find and rerank passages in a folder
```

The song examples use the requests in `fornax-examples/src/main/resources/requests/`; pass your own JSON as a
second argument. The request formats are the engines' own (see
[acestep.cpp](https://github.com/ServeurpersoCom/acestep.cpp) and [yue2.cpp](https://github.com/ServeurpersoCom/yue2.cpp)).

<a id="fornax-studio"></a>

## Fornax4j Studio

`fornax-studio-server` is the backend of [Fornax4j Studio](https://github.com/liberation-data/fornax-studio), a desktop app for
trying models: an HTTP server on localhost with no framework (`com.sun.net.httpserver`, and `org.tukaani:xz` through
fornax-core; replies streamed as server-sent events) that lists what in the Hugging Face cache Fornax can run, downloads Fornax's model sets into it (`FornaxHub`), keeps
models in a `ModelPool`, and serves chat (with a tool-calling demo through `chatJson`), images, songs (ACE-Step and
YuE2), video clips with sound (LTX-2.5, whose .mp4 needs ffmpeg) and questions about an image for a vision model
(Qwen3-VL, PaddleOCR-VL, MedGemma, OCRia-1), as text or held to a JSON schema. It transcribes a WAV too, with Whisper
large-v3-turbo by default (each word's times on request) or base.en, or with Qwen3-ASR 0.6B or 1.7B, faster but text
alone, as `fornax transcribe` does. With a Fornax4j Server, it splits a WAV into its stems there too (`POST /api/stems`);
with none it refuses that, as Studio's own pool has no stems engine yet. The app starts it; to run it on its own:

```sh
./gradlew studioServer                    # http://127.0.0.1:5191; -Pport=, -Pbudget=<GB>, -Pstub=image,song,video
./gradlew :fornax-studio-server:studioJar   # one runnable jar, which the app ships
```

It answers only its own callers: a request whose `Host` isn't `127.0.0.1`, `localhost` or `[::1]` at its port (DNS
rebinding), or that carries an `Origin` (a web page in the browser), is refused with a 403. When `FORNAX_STUDIO_SECRET`
is set in its environment (the app makes one each launch), every route but `/api/health` also needs it in the
`X-Fornax-Studio-Secret` header.

**Where models run.** Each model runs on this computer, or on a Fornax4j Server, which the backend reads from the
environment as `Fornax.open()` does: `FORNAX_SERVER` (its URL) and `FORNAX_API_KEY` (its key, from the environment
only), with `FORNAX_STUDIO_PLACEMENT` saying who chose them. `provided`, the default when only `FORNAX_SERVER` is set,
is an app that embeds Studio and runs a server of its own, or a headless run: Studio shows the server as provided, and
not for its settings to change, and a server that can't be used stops the backend at start, saying why. `settings` is a
server chosen in Studio's Settings: one that can't be used (a URL that isn't one, one with user info, a query or a
fragment, or a key for plain http to another computer) doesn't stop the backend, which starts saying why (`valid: false`
and a `problem`), and chat, the tool-calling demo and Inspect are then an error naming the problem
(`409 {"error", "code": "server_unusable"}`), never a run here. Without `FORNAX_SERVER` every model runs here, the marker still saying whose choice that
was; any other marker stops the backend. `GET /api/placement` says where models run, and never the key. Chat, the
tool-calling demo and Inspect run a model on the server when it serves it (by the catalogue's name, such as `qwen3-4b`
or `qwen3-vl-4b`, or the Hugging Face reference the server was started with); each reply says where it ran (`ranOn`),
and a load on the server streams the same status as a load here. Here, `GET /api/models` lists a GGUF outside the
presets as a chat model only when its header says it is one; a `.gguf` whose header can't be read (not a GGUF, or cut
short or damaged) is no model, and is listed under `unreadable` with its `repo`, `file`, `path` and `reason` (empty
with a server; [#715](https://github.com/liberation-data/fornax4j/issues/715)). With a server, `GET /api/models` lists the server's
models (its `GET /v1/models`), not this computer's cache (fornax-studio#90): each it serves for chat as `chat:<name>`,
and each that also sees, as `vision:<name>` too, and each it serves for embeddings as `embedding:<name>`
(fornax-studio#102), and each it serves for images (drawing or editing), songs, video, speech, transcription, stems or
reranking as `image:`, `song:`, `video:`, `speech:`, `transcription:`, `stems:` or `rerank:<name>`
([#558](https://github.com/liberation-data/fornax4j/issues/558)), where `<name>` is the id of
Studio's preset or the catalogue's set it serves (`qwen3-4b`, `qwen3-vl-4b`, `qwen-image-2512`, `whisper-base.en`,
whatever its spelling) and else the server's own name; `"server"` is set and `cacheRoot` null. Studio runs chat,
vision, image, song, video and transcription models there (`/api/video` as a job on the server's `/v1/videos`,
[#1206](https://github.com/liberation-data/fornax4j/issues/1206); fornax-studio#143: `/api/image`, `/api/song` and `/api/transcribe`
go to the server's `/v1/images/generations`, `/v1/images/edits`, `/v1/audio/songs` and `/v1/audio/transcriptions`
through fornax-api, and write their results to Studio's outputs as a run here does, `ranOn` saying where); the rest
(speech, stems, rerank) it loads, unloads and pins there for the server's other clients. A run on a server streams no
`progress` and no load status (its replies aren't streamed), its `seconds` count the server's load and any wait there,
and its `done` leaves out what the server doesn't say: an image's `steps` and `cfg` where the server chose them, a
song's `request` and `score`, a transcription's `cutShort` (null), and its `words` where the server timed none (null;
a word's `probability` is null). A song there is made from its caption, lyrics, duration, seed and steps alone (no BPM,
key, guidance, shift or language, and no engine request). A
refusal there (`insufficient_memory`, `model_not_loaded`, a failure) ends the stream with an `error` event in the
server's words, under its name, as a chat's does. Each model,
here or on a server, and each set in
`/api/catalogue` is listed with `capabilities` (fornax4j#540), its traits as a server's `GET /v1/models` names them:
`"tools"` for a chat model that calls tools (with `"generic_tools"` where it calls them through Fornax4j's generic
format), so Studio can offer a Tools segment, `"image"`, `"image_edit"` or both for an image model, and `"word_times"` for a transcription model that times each
word (Whisper's, not Qwen3-ASR's; fornax4j#582), so its Word times option is known before a run, and `"language"` for
one that takes a language (Whisper's and LFM3-Audio's; Qwen3-ASR detects it itself; fornax4j#691). They come from one place: what Fornax4j's catalogue declares for its sets
(`ModelCatalog.declared`, the data the website's Tools segment shows), and for any other GGUF what llama.cpp reads from
its chat template once it is downloaded (`LlamaModel.templateTraits`), through the mapping the server and `Fornax.models()`
use (`LocalModels.traits`); a server's models list what the server says. Reading such a template, once a file until
it changes, loads the llama engine library into Studio's backend, though it starts no GPU backend; with
`-Dfornax.isolation=process` a short-lived helper process reads it instead, as for a server. Each listing asks the server, waiting at most five
seconds; Load, Unload, Pin and Unpin act on the server's models there (`/api/models/load`, `unload`, `pin`,
`unpin`). A language model can be loaded with the context it needs (fornax-studio#103), here or on a server: each
model is listed with `takesContext`, `contextLength` (what it has, or a load without a size would give it) and
`maxContextLength` (its trained window), `/api/models/load` and `/pin` take an optional `contextLength`, and `POST
/api/models/estimate` (`{"id", "contextLengths": [...]}`, up to 16) says what each size would take and whether it
fits now; with a server, also whether a pin would (`pinFits`, `pinReason` such as `pin_cap_exceeded`, `pinCapBytes`
and `pinnedBytes`), each of the server's totals left out where it didn't say it. A size past the window is a `400 context_too_large` with `maxContextLength`, one for a model that takes
none (or for a server older than context sizes, before anything is sent) a `400 context_length_unsupported`, one
other than the model has a `409 context_mismatch` with its `contextLength`; with a server, its `insufficient_memory`
409 carries its figures, `pinCapBytes` among them for a pin refused for the server's pin cap, and `limit` (`budget` or
`pin_cap`), which tells the two apart when the server leaves its totals out; a figure it didn't say is left out. A prompt longer than the model's context ends a chat's stream with an `error` event whose
`code` is `context_length_exceeded`, here or on a server, for the page to offer a larger context. A model downloading there is listed with `"download": {"state": "downloading", "progress"}` (the progress while Studio follows the download, else
null), one whose last download failed with `{"state": "failed", "code", "message"}`, the server's, and neither is
`available`; chat and Inspect refuse them (`409`, `model_not_served`, saying which). A model the server has and this
computer doesn't is listed, picked and run there. A server that can't be asked lists nothing, with the `problem` in
words. With a server, nothing runs on this computer,
whatever `FORNAX_LOCAL` says: a model the server doesn't serve is refused, naming it and the server
(`409 {"error", "code": "model_not_served"}`), and Inspect's reading model must be served there; the model that fills
its JSON schema is the first vision model the server serves, downloaded here or not (with no server, the first one
downloaded here), and a server that serves none is the same 409. A server that can't be reached, or that refuses the key, is the request's error, naming the
server, and nothing runs here instead. Without a server, `FORNAX_LOCAL=off` refuses every model (a 400). With a server
(provided, or set in Settings, usable or not), what has no remote path (setting the Hugging Face token, except with the server in Studio's backend (`FORNAX_STUDIO_ENGINE=server`),
whose downloads use the token the app sets ([#797](https://github.com/liberation-data/fornax4j/issues/797))) isn't supported: its route
answers `409 {"error": "Not supported in server mode yet", "code": "not_supported_in_server_mode", "feature": "<key>"}`
before reading the request, and it never runs on this computer instead. Getting models goes to the server's disk
through its download route (`POST /v1/models/{id}/download`), and nothing downloads to this computer: `/api/catalogue`
lists the sets of every kind the server serves (chat, vision, image, song, video, speech and transcription, each with its
`kind`, Qwen3-ASR's among them) as the server has them
([#560](https://github.com/liberation-data/fornax4j/issues/560)), `/api/models/pull` takes one of those sets' ids or
aliases or a Hugging Face reference (`org/name[@revision][:TAG]`, never a URL or a path; an embedding, stems or rerank
model, which the catalogue has no sets of, goes by its reference) and streams the server's progress, a set of several
files (an image model's VAE and text encoder, ACE-Step's LM) downloading as one by its id, its progress the whole
set's; another set is a 400. `/api/models/pull/cancel` stops
the download there (which deletes its partial files), and a refusal's `reason` (`DISK_SPACE`, `NOT_FOUND`, `REFUSED`,
`SERVER_ACCESS` for a repo the server's own Hugging Face access can't read, `INVALID` or `SERVER`) comes with a
message that names the server. A server whose `/health` says `"downloads": false`
(`--no-download-route`), or doesn't say (one older than the route), turns this off: `pull` is `off`, and its routes
answer `409` with `"code": "off_on_server"`. A server whose `/health` says `"video": false` (it has no ffmpeg) turns
`video` `off` the same way: a clip, and a video model's load or pin, is that 409. `GET /api/placement`'s `features` says, for
each of `chat`, `tools`, `inspect`, `image`, `song`, `video`, `transcription`, `load`, `pull` and `hubToken`, whether
it runs on the `server`, runs `local`ly, is `unsupported`, or is `off` on the server; the page goes by it rather than
deciding for itself. Where the server's `/health` says its idle timeout (`idle_minutes`,
[#542](https://github.com/liberation-data/fornax4j/issues/542)), `GET /api/placement` also gives `idleMinutes`: how long
an unpinned model stays loaded unused there, or null for a server that never unloads one; absent where it isn't known.
Its `devices` says what models run on there, as the server's `/health` lists them (each one's `name`, `backend`, `type`
and `label`, strings only, at most 16), and is empty where the server doesn't say; `GET /api/health`'s `devices` is
this computer's, in the same shape, empty until they are read in the background, and with a server, where none run
here (fornax-studio#163).
**The server in Studio's backend.** With `FORNAX_STUDIO_ENGINE=server`, a Fornax4j Server started inside the backend
runs the models, on 127.0.0.1 only and always with a key, so other apps on this computer can use the same loaded
models. It listens on the Fornax4j Server's default port, 54154, so they find it at the same address from one launch to
the next, as they would a `fornax server`. When that port is in use (a second Studio, or a `fornax server` already
there, on 127.0.0.1 or on every address), it listens on a free port instead rather than fail to start: the log says so
(`[fornax-studio] server: listening on http://127.0.0.1:<port>, not on 54154, which is in use …`), `GET /api/placement`'s
`server` is the address it listens on, and `portTaken` is 54154, the port it wanted (absent when it got it). Only the
port changes, never the address ([#734](https://github.com/liberation-data/fornax4j/issues/734)).
That server loads the plugins file the app names (`FORNAX_STUDIO_PLUGINS`, as `fornax server --plugins` takes one), so
a plugin runs in Studio's process on Studio's models, and lets web pages from the origins the app names call it and its
plugins (`FORNAX_STUDIO_CORS_ORIGINS`, comma-separated, as `--cors` takes them), and serves voice through the plugin
the app names (`FORNAX_STUDIO_VOICE_PLUGIN`), as `fornax server --voice-plugin` does
([#837](https://github.com/liberation-data/fornax4j/issues/837)).
The model files view (`GET /api/models/files`, `POST /api/models/files/delete`) is this computer's cache alone: with a
server it lists nothing (`"onServer": true`) and a delete is a 400
([#749](https://github.com/liberation-data/fornax4j/issues/749)).
Reading (`GET /api/models`, `/api/catalogue`, `/api/hub`, `/api/outputs/…`) stays open. `POST /api/placement/check` (`{"url", "key"}`) asks the server
being saved in Settings for its models (`<url>/v1/models`, and nothing else) before the app restarts the backend with
it, and says whether it answered, refused the key, or how many models it serves, warning of plain http to another
computer; it never repeats the key or the server's words. It doesn't follow redirects, so the key goes only to that
server, refuses a URL with user info, a query or a fragment (a 400), as saving one does, and isn't available when the
server is provided (a 409 with `"code": "server_provided"`), as Settings can't change it then. The key isn't given to ffmpeg, nor to Fornax's worker
processes.
A model the memory budget has no room for on this computer is `409 {"error", "code": "insufficient_memory"}`, its
words naming the models that hold the memory. That budget is `fornax.studio.budget` / `FORNAX_STUDIO_BUDGET_GB` (GB),
else the one Studio's Settings saved, else this machine's (#247) ([#638](https://github.com/liberation-data/fornax4j/issues/638)).
`GET /api/settings/memory` says the budget in force (`budgetBytes`), who chose it (`source`: `property`,
`environment`, `settings`, `machine` or `default`), the one saved (`savedGb`, or null) and the machine's
(`automatic`: `bytes`, `source`, `reason`, as health says a budget); `POST
/api/settings/memory/budget` (`{"budgetGb"}`, a number of GB above 0, or null to clear it) saves one in the home's
`settings.json` for the next start, as the pool's budget is fixed while it runs, and the property or environment
still wins over it. A saved file that can't be read is warned about and passed over, never refused; one that is there
but can't be read (its permissions, a disk's error) isn't saved over, so a save is a 500 saying why, and the file stays.

The Models window's detail says what a model is beyond its files ([#678](https://github.com/liberation-data/fornax4j/issues/678)),
Studio's own with a server too. `GET /api/models/about?id=<id>` gives its `key` (what follows the kind in the id,
lower-cased, so `chat:` and `vision:` of one model share it), its `description` (`{text, repo, url}`: the first
paragraph of prose of its Hugging Face card, read from the Hub with Studio's token at the first ask or when its
download completes, never under `HF_HUB_OFFLINE`, and kept in the home's `descriptions.json`, so it shows offline;
null for a card with no prose or none read), `descriptionProblem` (why there is none, or null), the person's `notes`
(`""` for none) and its `usage` (`{uses, lastUsed, tokensPerSecond, firstTokenSeconds}`, the speeds a moving average
for chat and vision, null for a model never timed; null for a model not used), kept in the home's `usage.json`. `POST
/api/models/notes` (`{"id", "notes"}`, up to 10,000 characters, `""` or null removing them) saves the notes in the
home's `settings.json`, beside the budget, and answers as `about` does. A missing `id` (on `about` too), or notes that aren't a string
or are too long, is a 400; a `settings.json` or `usage.json` that isn't JSON is warned about and started afresh, and one that is there
but can't be read is never saved over: a notes save is then a 500, and a use goes uncounted (warned about once) until it can be.

A model the catalogue doesn't name is added by its Hugging Face reference (fornax-studio#87). `/api/models/lookup`
`{name}` says what the Hub has for it before anything downloads: the files the reference picks and their sizes, the
licence as the model's card states it (`null` when it doesn't), the card's link, whether the repo is gated, and its
architecture. From the first 256 KiB of the model's GGUF (a range request, up to its tokenizer's keys) it says
`poolingType`, the GGUF's `<arch>.pooling_type` (`none`, `mean`, `cls`, `last` or `rank`; `null` when the header has
none, as a chat model's hasn't), and `kind`, what Fornax4j Server's `/v1/models` will say the model is once it is
downloaded, worked out by the same code (`chat`, `embedding`, `rerank`, ...); both are `null` when the header can't be
read. A card that can't be read states no licence, and `cardUnreadable` says why: Studio reads at most
512 KiB of a card, and one longer is too large to read. A file list over 4 MiB is refused (`502`). It refuses a gated
repo the token can't read (`403`, with where its terms are), a token the Hub refuses for a repo whose public card
says it isn't gated (`403`, `reason` `TOKEN_REFUSED`: the token is mistyped, expired or revoked, so it is to be
replaced, or forgotten in Studio, or for `HF_TOKEN` or the hf login, removed;
`/api/models/plan` says it the same way), a repo, revision or tag the
Hub doesn't have (`404`), a repo with no GGUF or one
whose architecture llama.cpp doesn't run (`422`, `reason` `NOT_GGUF` or `ARCHITECTURE`, from the architectures of the
llama.cpp that `native/engines.properties` pins), a GGUF whose header says it is an encoder for another model (`422`,
`reason` `ENCODER`: a text encoder that image and video models use, `t5encoder`, or a `clip` encoder, not a model to
run on its own; so is a repo, or a tag, of several GGUFs that are all encoders, by the header of the first of them,
unread for a repo whose card gives a model's architecture), and a tag that matches several models (`400`, naming them).
Under `HF_HUB_OFFLINE` it asks the Hub nothing and answers `503` (`reason` `OFFLINE`), as `/api/models/plan` does for a
model not on disk ([#682](https://github.com/liberation-data/fornax4j/issues/682)). The card
is read without the token. `/api/models/plan` and `/api/models/pull` take the same reference, here or on a server, and
`/api/catalogue`'s `following` lists the references being downloaded, so a page that opens again watches them. On this
computer they also take `with`, a catalogue set's optional groups to get with it, as `fornax pull <set> --with` does
(`{"id": "flux3-klein", "with": ["pup"]}`, its prompt upsampler, which `/api/image` uses with `"upsample": true`): a
group the set hasn't, an id that is no set, or a server is a 400.

On Linux, as with every Fornax engine, a GPU build refuses to load a model on a machine with no usable GPU (the request's
error says what to install) unless `FORNAX_ALLOW_CPU=true` is set in the server's environment.

## Roadmap

- Test and document the CUDA build, and songs and video on Metal; natives jars for HIP and CUDA.
- Video through stable-diffusion.cpp (`sd_generate_video`: Wan, LTX).
- `fornax-embabel`: an Embabel Agent `LlmService` and `LocalModelSource` (needs tool-call parsing in `fornax-llama`).
- An MLX module for Apple silicon, through `mlx-c`.
- A Kotlin layer with coroutine `Flow` streaming.

## License

Apache 2.0. The engines Fornax builds against are MIT-licensed; see [NOTICE](NOTICE). The ffmpeg natives jars that
fornax-av decodes audio with (`fornax-ffmpeg-<os>-<arch>`) are FFmpeg's libraries under the LGPL 2.1 or later, built
without its GPL or nonfree parts, with the LGPL's text and the exact source they were built from beside them
([native/ffmpeg/NOTICE](native/ffmpeg/NOTICE)).
