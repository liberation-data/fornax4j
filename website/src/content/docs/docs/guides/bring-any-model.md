---
title: Bring any model
description: Pull a model that isn't in Fornax4j's catalogue from any Hugging Face repo, by quant tag or file name, gated repos included, and run it from Java, on Fornax4j Server and in Fornax4j Studio.
---

[The catalogue](/docs/models/) is a short list of models Fornax4j has tested, each pinned to its files. It isn't a
limit. `fornax pull` takes any Hugging Face repo, and whatever it downloads loads by the same reference in Java, on
Fornax4j Server and in Fornax4j Studio. This page walks through it with
[Qwen2.5 1.5B Instruct](https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF), a 1.1 GB chat model under Apache-2.0
that isn't in the catalogue. Every output below is from a real run of `fornax` 0.3.8, trimmed. <!-- version-history -->

First check that an engine runs what you want to pull: see [What loads](#what-loads). For a chat model that means a
GGUF file, which most model families publish, often in a repo whose name ends in `-GGUF`.

## Pull it

```sh
fornax pull <org/name>[@REV][:TAG] [file|glob...] [--revision REV]
```

Name the repo alone, and `fornax pull` lists its GGUF models:

```sh
fornax pull Qwen/Qwen2.5-1.5B-Instruct-GGUF
```

```text
Qwen/Qwen2.5-1.5B-Instruct-GGUF has 9 GGUF models:
    1  qwen2.5-1.5b-instruct-fp16.gguf                                  3.6 GB
    2  qwen2.5-1.5b-instruct-q2_k.gguf                                  753 MB
    3  qwen2.5-1.5b-instruct-q3_k_m.gguf                                924 MB
    4  qwen2.5-1.5b-instruct-q4_0.gguf                                  1.1 GB
    5  qwen2.5-1.5b-instruct-q4_k_m.gguf                                1.1 GB
    6  qwen2.5-1.5b-instruct-q5_0.gguf                                  1.3 GB
    7  qwen2.5-1.5b-instruct-q5_k_m.gguf                                1.3 GB
    8  qwen2.5-1.5b-instruct-q6_k.gguf                                  1.5 GB
    9  qwen2.5-1.5b-instruct-q8_0.gguf                                  1.9 GB
```

On a terminal it then asks which to download (numbers, or Enter to cancel). Or name one with a **tag**: a quant,
matched against the file names ignoring case, or a file's name:

```sh
fornax pull Qwen/Qwen2.5-1.5B-Instruct-GGUF:Q4_K_M
```

```text
  qwen2.5-1.5b-instruct-q4_k_m.gguf  100%  1.1 GB / 1.1 GB  41.5 MB/s
Qwen/Qwen2.5-1.5B-Instruct-GGUF @ 91cad51170dc in ~/.cache/huggingface/hub
Try it: fornax chat Qwen/Qwen2.5-1.5B-Instruct-GGUF:qwen2.5-1.5b-instruct-q4_k_m.gguf
A Fornax4j Server lists it in GET /v1/models, without -m or a restart: POST /v1/chat/completions with "model": "Qwen/Qwen2.5-1.5B-Instruct-GGUF:qwen2.5-1.5b-instruct-q4_k_m.gguf"
```

The repo's model card (`README.md`) comes with a GGUF it pulls, into the same snapshot, for what it says that the
GGUF's header can't: a repo whose card says its language model is a text encoder for image models
(`pipeline_tag: text-to-image` and the tag `text-encoder`) gets `Try it: fornax image <model> "…" --text-encoder <ref>`
for the image models it fits, not `fornax chat` ([Another text encoder](/docs/guides/images/#another-text-encoder)). A
repo without a card, or with one over 1 MiB, is pulled all the same.

Or **pick files** by name or glob, which also fetches files that aren't models, such as the licence or the model card.
A file already in the cache isn't downloaded again:

```sh
fornax pull Qwen/Qwen2.5-1.5B-Instruct-GGUF qwen2.5-1.5b-instruct-q4_k_m.gguf LICENSE
fornax pull Qwen/Qwen2.5-1.5B-Instruct-GGUF '*.md'
```

```text
  [1/2] qwen2.5-1.5b-instruct-q4_k_m.gguf  1.1 GB  (already downloaded)
  [2/2] LICENSE  100%  11 kB / 11 kB  23 kB/s
Qwen/Qwen2.5-1.5B-Instruct-GGUF @ 91cad51170dc in ~/.cache/huggingface/hub
```

A tag that matches several files fails and lists them, and a split GGUF brings all its parts. `@REV` or `--revision`
takes a branch, tag or commit; without one, the pull follows `main`, which the repo's owner can change. To get the same
file every time, pin the commit the pull printed, as the catalogue does:
`Qwen/Qwen2.5-1.5B-Instruct-GGUF@<commit>:Q4_K_M`, with the whole 40-character commit
([Trusting a model file](/docs/guides/models/#trusting-a-model-file)).

The files go into the shared server's Hugging Face cache (`~/.cache/huggingface/hub`, or the `model-cache` a
[`shared-server.properties`](/docs/guides/shared-server-config/) names),
the one `hf download` uses, so `fornax`, `hf`, Fornax4j Studio and your own code share one copy. `fornax list` shows the
model among "Other GGUF models in the cache". `fornax rm Qwen/Qwen2.5-1.5B-Instruct-GGUF:Q4_K_M` removes that
model's files again, and `fornax rm Qwen/Qwen2.5-1.5B-Instruct-GGUF` every file of the repo in the cache (add `--dry-run`
to see what it would delete). A file a downloaded catalogue model also uses is kept, as when removing by alias.
[Downloading models](/docs/guides/models/) has the details: resuming, checksums, and model folders such as ComfyUI's.

## Gated repos

Some repos, such as Google's Gemma and Meta's Llama, give their files only to people who have accepted their terms.
Accept them on the repo's huggingface.co page, signed in, and wait for access if the page says it is reviewed. Then
create a read token (Settings, Access Tokens) and give it to `fornax` with `HF_TOKEN` or `hf auth login`, which saves
it where Fornax4j looks.

Listing a gated repo needs no token, and nor does its model card (`README.md`), so you can read the terms first.
Its model files do. With no token, the pull stops before anything downloads:

```sh
fornax pull google/gemma-3-1b-it-qat-q4_0-gguf:Q4_0
```

```text
fornax pull: google/gemma-3-1b-it-qat-q4_0-gguf gemma-3-1b-it-q4_0.gguf: access denied (HTTP 401).
google/gemma-3-1b-it-qat-q4_0-gguf is gated or private. Accept its terms on
https://huggingface.co/google/gemma-3-1b-it-qat-q4_0-gguf, then set HF_TOKEN to a token from
https://huggingface.co/settings/tokens (or run `hf auth login`).
```

With a token whose account hasn't been given access, it says which token it sent:

```text
fornax pull: google/gemma-3-1b-it-qat-q4_0-gguf gemma-3-1b-it-q4_0.gguf: access denied (HTTP 403). The token from
'~/.cache/huggingface/token' was sent. Check that you accepted google/gemma-3-1b-it-qat-q4_0-gguf's terms on
https://huggingface.co/google/gemma-3-1b-it-qat-q4_0-gguf and that the token can read it.
```

Once the account has access, the same command downloads. Here is a file from `Lightricks/LTX-2.5`, a gated repo whose
terms this account accepted, with `HF_TOKEN` unset (the first run) and then with the token `hf auth login` saved:

```sh
fornax pull Lightricks/LTX-2.5 .gitattributes
```

```text
fornax pull: Lightricks/LTX-2.5 .gitattributes: access denied (HTTP 401). Lightricks/LTX-2.5 is gated or private.
Accept its terms on https://huggingface.co/Lightricks/LTX-2.5, then set HF_TOKEN to a token from
https://huggingface.co/settings/tokens (or run `hf auth login`).
```

```text
  .gitattributes  100%  2 kB / 2 kB  6 kB/s
Lightricks/LTX-2.5 @ 69ecadd49325 in ~/.cache/huggingface/hub
```

The token is sent to huggingface.co only, not to the CDN that downloads come from. The Hub refuses a mistyped,
expired or revoked token even for a public repo, so access denied for a repo that isn't gated means the token, not
the repo.

## Licences

Fornax4j doesn't change a model's licence: each model, in the catalogue or not, is under its own, and following it is
up to you. For a catalogue model, `fornax pull` prints the licence where it limits use, and whether the repo is gated,
before it downloads; the [Models page](/docs/models/) lists every one. YuE2 is CC BY-NC 4.0, non-commercial
(`ModelCatalog.YUE2_LICENSE`):

```text
$ fornax pull yue2
yue2: YuE2 3B (yue2.cpp)
  License: CC BY-NC 4.0: no commercial use of the weights or of what they make
  [1/2] YuE2-3B-Q8_0.gguf  3.8 GB  (already downloaded)
  [2/2] YuE2-Vae-F32.gguf  530 MB  (already downloaded)
Try it: fornax song yue2 "acoustic folk, warm male vocal"
```

The pull doesn't stop to ask, so read the line, or the Models page, before a download you mean to keep. For a repo
outside the catalogue, `fornax pull` says nothing about the licence: the repo's model card states it
(`license: apache-2.0` at the top of Qwen2.5's `README.md`, which `fornax pull <repo> README.md` fetches), and Fornax4j
Studio shows it before it downloads (below).

## What loads

A repo can hold weights that no Fornax4j engine runs, such as a PyTorch or MLX checkpoint of a language model. Pull the
form that an engine takes:

| Engine (module) | Loads | For |
|---|---|---|
| llama.cpp (`fornax-llama`, `LlamaModel`) | a GGUF of an architecture llama.cpp runs (Qwen, Llama, Gemma, Mistral, Phi and many more) | chat; [vision](/docs/guides/vision/), with the model's mmproj GGUF; [embeddings and reranking](/docs/guides/embeddings/); Qwen3-ASR [transcription](/docs/guides/speech-to-text/) |
| llama.cpp audio (`fornax-tts`, `TtsModel`) | a GGUF and its mmproj (the audio decoder) | [speech](/docs/guides/speech/) |
| whisper.cpp (`fornax-whisper`, `WhisperModel`) | a whisper.cpp `ggml-*.bin` | [transcription](/docs/guides/speech-to-text/) |
| stable-diffusion.cpp (`fornax-sd`, `DiffusionModel`) | GGUF or safetensors: diffusion model, VAE and text encoder | [images](/docs/guides/images/) and [video](/docs/guides/video/) |
| acestep.cpp, yue2.cpp (`fornax-acestep`, `fornax-yue2`) | their GGUF sets | [songs](/docs/guides/songs/) |
| stems.cpp (`fornax-demucs`, `DemucsModel`) | an HTDemucs GGUF | [stem separation](/docs/guides/stem-separation/) |
| ONNX Runtime (`fornax-onnx`) | `.onnx` files, on the CPU | [any ONNX model](/docs/guides/onnx/), tensors in and out |
| jitllm (`fornax-jitllm`, `JitLlmModel`) | a GGUF of an architecture jitllm has | [chat and embeddings](/docs/guides/jitllm/), on TornadoVM |

Each engine's class takes a reference as `fornax pull` does, or a path, but `fornax-onnx`, which takes files with
their sha256. Fornax4j Studio's **Add a model…** takes GGUF chat models of
an architecture llama.cpp runs, and refuses others before downloading. A GGUF newer than Fornax4j's llama.cpp, whose
architecture, tokenizer or pre-tokenizer it doesn't know yet, is refused as it loads in those words ("this model needs
a newer Fornax4j engine: its tokenizer 'qwen4' is unknown to this version"), in the CLI, the server and Studio alike.

## Use it

### From the command line

```sh
fornax chat Qwen/Qwen2.5-1.5B-Instruct-GGUF:Q4_K_M "Write a haiku about a kiln"
```

```text
A kiln, a furnace of fire,
Heats clay to its fiery glory,
Art emerges, life is forged.
[fornax] 37 prompt + 24 generated tokens in 0.4s (57.4 tok/s)
```

### From Java

`LlamaModel` takes the same reference. It finds the file in the cache, or downloads it if you skipped `fornax pull`
([Language models](/docs/guides/language-models/#load-a-model)):

<!-- snippet: BringAnyModel#llama -->
```java
import org.fornax4j.llama.LlamaModel;
import org.fornax4j.llama.LlamaModel.Options;
import org.fornax4j.llama.LlamaModel.Result;

import java.util.List;

try (var llm = new LlamaModel("Qwen/Qwen2.5-1.5B-Instruct-GGUF:Q4_K_M")) {   // the reference fornax pull took
    Result r = llm.chat(List.of(LlamaModel.Message.user("Name three uses for a brick kiln. One line.")), Options.DEFAULT);
    System.out.println(r.text());
    System.out.println(r.promptTokens() + " prompt tokens, " + r.generatedTokens() + " generated");
}
```

```text
A brick kiln is used to bake clay into bricks, which are then used for construction or as a building material.
41 prompt tokens, 24 generated
```

So does [fornax-api](/docs/guides/fornax-api/), in-process or on a server:

<!-- snippet: BringAnyModel#api -->
```java
import org.fornax4j.api.Chat;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.Message;
import org.fornax4j.api.Reply;

import java.util.List;

try (Fornax fornax = Fornax.open()) {   // in-process, or on the Fornax4j Server that fornax.server names
    Chat chat = fornax.chat("Qwen/Qwen2.5-1.5B-Instruct-GGUF:Q4_K_M");
    Reply r = chat.chat(List.of(Message.user("What is a fornax? One sentence.")));
    System.out.println(r.text());
}
```

```text
A fornax is a type of oven used for baking or roasting food.
```

Both ran on 0.3.8, with `org.fornax4j:fornax-llama`, `fornax-api` and the natives jar on the classpath
([Maven and Gradle](/docs/maven-and-gradle/)).

### On Fornax4j Server

Start the server with the model, and a request names it by the same reference:

```sh
fornax server -m Qwen/Qwen2.5-1.5B-Instruct-GGUF:Q4_K_M
curl -s localhost:54154/v1/chat/completions -H 'Content-Type: application/json' \
  -d '{"model":"Qwen/Qwen2.5-1.5B-Instruct-GGUF:Q4_K_M","messages":[{"role":"user","content":"Name a use for a brick kiln, in one short sentence."}]}'
```

```text
{"id":"chatcmpl-b2b449f948552e675b2962ab","object":"chat.completion","created":1796721954,
 "model":"Qwen/Qwen2.5-1.5B-Instruct-GGUF:Q4_K_M","choices":[{"index":0,"message":{"role":"assistant",
 "content":"A brick kiln is used to heat bricks to a high temperature, causing them to harden and become strong."},
 "logprobs":null,"finish_reason":"stop"}],"usage":{"prompt_tokens":43,"completion_tokens":23,"total_tokens":66}}
```

A server started without it serves it too once it is in the Hugging Face cache, pulled with `fornax pull` or any
Hugging Face tool: `GET /v1/models` lists every GGUF model there by the reference `fornax pull`'s "Try it" line gives
(`org/name:file`), with no `-m` or restart, and a request may name it by that reference or by the one you pulled it
with. One not downloaded yet is a 404 that says how to allow it:

```sh
curl -s -X POST localhost:54154/v1/models/Qwen/Qwen2.5-1.5B-Instruct-GGUF:Q4_K_M/load
```

```text
{"error":{"message":"no model Qwen/Qwen2.5-1.5B-Instruct-GGUF:Q4_K_M here: it isn't downloaded, and this server only
serves the models it was started with and models already downloaded (catalogue models, and GGUFs in the Hugging Face
cache by org/name:TAG reference). Start it with -m Qwen/Qwen2.5-1.5B-Instruct-GGUF:Q4_K_M, or with --allow-downloads
to let requests name any model (downloaded on first use). GET /v1/models lists what is here", ...,
"code":"model_not_found"}, ...}
```

Once it is downloaded (`fornax pull Qwen/Qwen2.5-1.5B-Instruct-GGUF:Q4_K_M`, or `POST /v1/models/{id}/download`),
the same load answers 200 with the model loaded. `--allow-downloads` lets a request download it instead, and any
caller name any model, so run it with workers (`FORNAX_ISOLATION=process`) unless you trust every caller
([Models](/docs/guides/openai-server/#models)). From Java, `FornaxServer.builder().model(...)` takes the reference as
`-m` does.

### In Fornax4j Studio

In Studio's Models window, **Get models** has **Add a model…**. Paste the reference
(`Qwen/Qwen2.5-1.5B-Instruct-GGUF:Q4_K_M`) or the model's huggingface.co page and choose **Look up**. An embedding
model a Fornax4j Server knows by a short name (`bge-m3`, `qwen3-embedding-0.6b`, `nomic-embed-text-v1.5`, `bge-small-en-v1.5`, `all-minilm-l6-v2`) may be given by that name: the sheet
looks up the reference it is pinned to, and gets that. Before anything
downloads, the sheet shows the files and their size, the architecture, the licence as the model's card states it (here
apache-2.0, with a link to read it, or "Not stated") and a link to the card. **Download** stays off until you tick
**I accept this model's licence**, which Studio never ticks for you, and the download is pinned to the commit shown. A
gated repo the saved token can't open, a repo with no GGUF, an architecture llama.cpp doesn't run, or too little disk is refused in words,
and so is any look-up while `HF_HUB_OFFLINE` is set: Studio then asks Hugging Face nothing. The
model then shows in the list as any chat model does, and under **Added by you**, with its licence.

With a Fornax4j Server set in Studio's settings, the model downloads to the server's disk, with the server's own
Hugging Face token, rather than to this computer. Studio and `fornax` share the cache, so a model you pulled with
`fornax pull` is already in Studio's list. Connected to a server, Studio's list is the server's `GET /v1/models`,
which lists every GGUF model in the server's cache by reference
([what it lists](/docs/guides/openai-server/#what-get-v1models-lists)): one pulled there with `fornax pull` or any
Hugging Face tool shows without a load or a restart, and stays in the list once unloaded.
