---
title: How Fornax4j compares
description: Fornax4j next to ComfyUI for running models inside your own program, and next to Ollama and LM Studio as a local server, with a source for each claim about them.
---

Fornax4j runs open models in two ways. Inside your JVM, a model is a Java object and a generation is a method call.
As a server, `fornax server` (or Fornax4j Studio) serves the same models over an OpenAI-compatible HTTP API to every
app on the machine. This page sets each way next to the tool people often use for the same job: ComfyUI for the first,
Ollama and LM Studio for the second.

Every claim about another project below comes from its own documentation or repository, linked in
[Sources](#sources), and was checked on 2026-12-25. They change often: check their current docs before you decide.
Where we couldn't find a claim in their docs, it is left out. Corrections are welcome as
[issues](https://github.com/liberation-data/fornax4j/issues).

## In your own program: Fornax4j and ComfyUI

ComfyUI is a node-graph app for image, video, audio and 3D models. You build a workflow from nodes, and it runs the
workflow in its own Python process. Another program uses it through ComfyUI's HTTP and WebSocket API: it queues a
workflow (`/prompt`), then reads its results (`/history`, `/ws`).

Fornax4j has no separate process to talk to. Your Java code loads a model and calls it:

<!-- snippet: Images#flux-by-name -->
```java
try (var images = new DiffusionModel(DiffusionModel.Config.builder().model("flux2-klein").build())) {
    BufferedImage img = images.generate(new DiffusionModel.Request("a neon sign that says FORNAX", 768, 768, 12, 4.0, 7)).get(0);
}
```

The image comes back as a `BufferedImage`, audio as PCM, and chat tokens stream to a Java callback. A
[`ModelPool`](/docs/guides/model-pool/) keeps several models loaded between calls within a memory budget, as ComfyUI
keeps models loaded between runs. [Benchmarks](/docs/benchmarks/#songs) times the same ACE-Step and YuE2 song jobs in
both, with the command behind each figure.

## As a server: Fornax4j, Ollama and LM Studio

All three serve local models to other programs over an OpenAI-compatible API, so an app written against OpenAI's API works
with any of them once its base URL points there. They differ in which kinds of model they serve and in how they manage memory.

[Fornax4j's server](/docs/guides/openai-server/) serves chat and vision models, and also embeddings, reranking, images
and image edits, speech, transcription, songs, stems, video and detection. It loads a model on its first request,
keeps it loaded within a memory budget worked out from the GPU, and unloads idle models, least recently used first,
when it needs the room. A pinned model stays loaded. Requests for different models run at once, and a
[GPU gate](/docs/guides/model-pool/#sharing-the-gpu) gives speech and chat the GPU first, while an image, video or song
job pauses between its steps. Apps on one machine can [share one server](/docs/guides/fornax-api/#join-the-shared-server),
so each model is loaded once for all of them.

## Side by side

| Feature | Fornax4j | Ollama | LM Studio | ComfyUI |
|---|---|---|---|---|
| Runs inside your JVM process | Yes, through Java's Foreign Function & Memory API; or as a server | No: a separate server, called over HTTP | No: a desktop app, or `llmster` without one, called over HTTP | No: its own server in Python, called over HTTP and WebSocket |
| OpenAI-compatible API | Chat, embeddings, image generations and edits, speech, transcriptions; its own routes for rerank, songs, stems, video and detection | Chat, completions, responses, models, embeddings, speech, transcriptions, translations | Chat, completions, responses, models, embeddings | None documented; its own API (`/prompt`, `/queue`, `/history`, `/ws`) |
| Model kinds | Chat, vision, embeddings, reranking, text to speech, speech to text, images, image edits, video, songs, stems, detection | Chat, vision, embeddings, speech to text, text to speech | Language models (llama.cpp's GGUF, and MLX on Apple silicon), embeddings | Images, image edits, video, audio, 3D, computer vision, text |
| Several models loaded at once | Yes, within the memory budget | Yes, as many as fit in memory, up to a set number (3 a GPU by default) | Yes; with Auto-Evict on (the default), one model loaded on demand at a time, and models loaded by hand stay | Yes, with its own VRAM and RAM management and offloading |
| Memory and unloading | A budget from the GPU's memory; idle models unloaded least recently used first; pins; an idle timeout; a free-memory floor | Idle models unloaded to make room; kept 5 minutes by default (`keep_alive`) | An idle TTL, 60 minutes by default for models loaded on demand; Auto-Evict | Offloading to RAM; `/free` unloads models |
| Busy | One request per model at a time, or `--parallel` slots with continuous batching; speech and chat before image, video and song jobs on the GPU | Requests queued in order, up to 512 by default, then a 503; a setting for parallel requests per model | Up to 4 predictions at once by default (Max Concurrent Predictions), with continuous batching on llama.cpp | Workflows run from a queue |
| GPU backends | Vulkan, HIP (ROCm) and Metal, each tested nightly; CUDA tested weekly, built from source | CUDA, ROCm, Metal, Vulkan | llama.cpp runtimes; MLX on Apple silicon | NVIDIA, AMD ROCm, Intel Arc, Apple silicon, and others |
| Operating systems | Linux, macOS on Apple silicon; Windows experimental, built from source | macOS, Windows, Linux, Docker | macOS on Apple silicon, Windows, Linux | Windows, Linux, macOS |
| Licence | Apache 2.0 | MIT | Proprietary app; its `lms` CLI is MIT | GPL-3.0 |
| UI | [Fornax4j Studio](/docs/guides/local-model-server/), a desktop app for macOS and Linux | A desktop app | A desktop app with chat, documents and model search | A node-graph editor |

Model licences are separate from these: check each model's own before you use what it makes.

## Where the others are stronger

- **Ollama** runs on Windows, where Fornax4j has only experimental builds from source, and comes as a Docker image,
  which Fornax4j doesn't offer. It ships ready-built for CUDA, where Fornax4j builds its CUDA libraries from source for now.
- **LM Studio** lets you chat with your own documents offline, and search the whole Hugging Face Hub from the app.
  It runs MLX models on Apple silicon, and has SDKs for Python and TypeScript.
- **ComfyUI** lets you build a workflow by wiring nodes together, without code, and grows with custom nodes,
  installed through ComfyUI-Manager. It runs 3D models, which Fornax4j doesn't, on Intel GPUs as well as NVIDIA, AMD
  and Apple ones, and on Windows.

## Where Fornax4j fits

- You write Java, and want models in the same process: no Python, no second process, no HTTP.
- You want one local server for chat, embeddings, speech, transcription, images, songs and video, in OpenAI's shape.
- You run several models together and want memory handled: loaded on first use, pinned when you say, and unloaded
  least recently used first within a budget.
- You want live work, such as speech and chat, to go first on a GPU that is also making images or songs.

## Sources

Checked 2026-12-25.

- Ollama: [OpenAI compatibility](https://docs.ollama.com/api/openai-compatibility) (its routes);
  [FAQ](https://docs.ollama.com/faq) (models kept 5 minutes, several models loaded, `OLLAMA_MAX_LOADED_MODELS`,
  `OLLAMA_NUM_PARALLEL`, `OLLAMA_MAX_QUEUE`, the 503); [documentation index](https://docs.ollama.com/llms.txt) (its
  capabilities: vision, audio, embeddings, speech); [hardware support](https://docs.ollama.com/gpu) (CUDA, ROCm,
  Metal, Vulkan); [macOS](https://docs.ollama.com/macos) (the app); [repository](https://github.com/ollama/ollama)
  (MIT, install commands, Docker image, model library).
- LM Studio: [OpenAI compatibility](https://lmstudio.ai/docs/developer/openai-compat) (its routes);
  [documentation](https://lmstudio.ai/docs/app) (llama.cpp and MLX, chat, documents, Hugging Face search, `llmster`,
  SDKs); [TTL and Auto-Evict](https://lmstudio.ai/docs/developer/core/ttl-and-auto-evict);
  [parallel requests](https://lmstudio.ai/docs/app/advanced/parallel-requests) (Max Concurrent Predictions,
  continuous batching); [system requirements](https://lmstudio.ai/docs/app/system-requirements) (operating systems);
  [app terms](https://lmstudio.ai/app-terms) (licence); [`lms`](https://lmstudio.ai/docs/cli) (MIT).
- ComfyUI: [repository](https://github.com/Comfy-Org/ComfyUI) (GPL-3.0, node graph, model kinds, GPUs, memory
  management, custom nodes, operating systems); [server routes](https://docs.comfy.org/development/comfyui-server/comms_routes)
  (its API, the queue, `/free`).
- Fornax4j: [OpenAI-compatible server](/docs/guides/openai-server/), [ModelPool and memory](/docs/guides/model-pool/),
  [Choosing a GPU backend](/docs/guides/gpu-backends/), [Set up on your platform](/docs/platforms/).
