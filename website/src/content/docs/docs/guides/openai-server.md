---
title: OpenAI-compatible server
description: Serve Fornax4j's models over an OpenAI-compatible HTTP API with fornax server or FornaxServer, so any OpenAI client, agent framework or tool can use them with no Java code.
---

:::caution[Alpha]
Fornax4j is alpha. Please don't use it in production without talking to us first: [Liberation Data](https://liberation-data.com).
:::

`fornax server` puts Fornax4j's engines behind an HTTP API in OpenAI's shape. Anything that talks to OpenAI (the
official Python and JavaScript clients, LangChain, an agent framework, a chat UI, `curl`) can then use local models
by pointing its base URL at the server:

```sh
fornax server -m qwen3-4b
curl -s localhost:54154/v1/chat/completions -d '{"messages":[{"role":"user","content":"Hi"}]}'
```

```python
from openai import OpenAI

client = OpenAI(base_url="http://127.0.0.1:54154/v1", api_key="unused")
reply = client.chat.completions.create(model="qwen3-4b", messages=[{"role": "user", "content": "Hi"}])
print(reply.choices[0].message.content)
```

:::tip[A client that may give up: close the connection]
A request the client gives up on keeps the model busy unless the server can tell the client has gone. Close the
connection when you give up: the server notices within about a tenth of a second, streamed or not, and stops the work
(a long prompt within about half a second), and a chat still waiting is dropped, its prompt never read. See
[Callers that may give up](#callers-that-may-give-up-close-the-connection).
:::

It is the module `fornax-server`, on the JDK's `com.sun.net.httpserver` with no framework (its one other dependency is
`org.tukaani:xz`, through fornax-core, to unpack the natives jar), which an app can also start itself:

<!-- snippet: OpenAiServer#start -->
```java
import org.fornax4j.server.FornaxServer;

try (var server = FornaxServer.builder().port(54154).model("qwen3-4b").build().start()) {
    System.out.println("OpenAI base URL: " + server.url());   // http://127.0.0.1:54154/v1
    server.await();
}
```

An app that runs a server inside itself and calls its models too takes `server.fornax()`: a `Fornax` over the server's
own engines and model pool, in-process, without HTTP or keys, so a model is loaded once for both. The server owns it:
its `close()` does nothing, and the server's `close` ends it.

## Endpoints

| Endpoint | What it does |
|---|---|
| `POST /v1/chat/completions` | chat with a language or vision model, streamed or not |
| `GET /v1/info` | the server's version, its compatibility line, its plugins' versions and how it was installed ([below](#its-version-get-v1info)) |
| `GET /v1/models` | the models it was started with, those loaded, and those downloaded: catalogue models, and every GGUF model in the Hugging Face cache by `org/name:file` reference ([below](#what-get-v1models-lists)) |
| `POST /v1/models/{id}/load` | loads a model on disk ahead of its first request ([below](#load-unload-and-pin)) |
| `POST /v1/models/{id}/unload` | unloads it once its requests are done, and unpins it |
| `POST /v1/models/{id}/pin`, `DELETE /v1/models/{id}/pin` | keeps it loaded, or lets it go |
| `GET /v1/models/{id}/estimate?context_length=N` | what loading a language model with each context size would take, and whether it fits ([below](#context-size)) |
| `POST /v1/models/{id}/download`, `DELETE /v1/models/{id}/download` | downloads a model to the server's cache, or stops it ([below](#downloading-a-model)) |
| `POST /v1/embeddings` | embeddings, as floats or base64 |
| `POST /v1/rerank` | documents scored against a query by a reranker, best first ([below](#rerank)) |
| `POST /v1/decide` | a chat model's choice among labels for each input, every label's probability as its answer ([below](#decide)) |
| `POST /v1/images/generations` | images, as base64 PNGs (`b64_json`) |
| `POST /v1/images/edits` | images edited as a prompt says, from PNGs or JPEGs (multipart), as base64 PNGs ([below](#image-edits)) |
| `POST /v1/audio/speech` | text to speech, as a WAV, or streamed a sentence at a time (`stream_format`) |
| `POST /v1/audio/transcriptions` | speech to text, from a WAV file, streamed with its progress if asked (`stream`) |
| `POST /v1/audio/stems` | a song split into stems (vocals, drums, bass, other), each a base64 WAV ([below](#stems)) |
| `POST /v1/audio/songs` | a song from a style and lyrics, by ACE-Step or YuE2, as a base64 WAV ([below](#songs)) |
| `POST /v1/videos`, `GET /v1/videos`, `GET /v1/videos/{id}`, `GET /v1/videos/{id}/content`, `DELETE /v1/videos/{id}` | a clip with sound by LTX-2.5, as a job: asked for, polled, its mp4 fetched, deleted ([below](#video)) |
| `POST /v1/detections` | boxes round the things in a PNG or JPEG: what labels name, by Grounding DINO, or with no labels what Florence-2 finds and names ([below](#detections)) |
| `POST /v1/clients`, `GET /v1/clients` | registers an app with its name and the Fornax4j versions it works with, or lists those registered ([below](#registered-apps-v1clients)) |
| `POST /v1/shutdown`, `DELETE /v1/shutdown` | stops the server, at once or [once idle](#stop-it-once-idle), or cancels a stop waiting for idle, for the token in its `server.json` alone ([below](#stop-it-post-v1shutdown)) |

Each model in `GET /v1/models` has a `title` to show people: a language, embedding or reranking model's own name, as
its GGUF's header gives it (`general.name`, "BGE M3"), read with the rest of the header below and kept until the file
changes, else its `id` (also for a name with a control or format character, such as a right-to-left override, or longer than 256 characters). A
request still names a model by its `id`. Each has `kind`, `state`, `loaded`, `resident_bytes`, `size_bytes`, `disk_bytes`, `pinned` and `capabilities`: what a request can ask of it here
(`chat`, `vision`, `tools`, `thinking`, `decide`, `embedding`, `rerank`, `image`, `image_edit`, `speech`, `transcription`, `word_times`, `language`, `stems`, `song`, `video`, `detection`). A reranker is
listed with `rerank` alone (its `kind` is `rerank`), never as a chat model, and a stem-separation model with `stems`
alone (its `kind` is `stems`). For a language, embedding or reranking
model whose GGUF is on disk, the file's header also gives, without loading the model, `max_context_length`, the
longest context it was trained for, and, for an embedding model, `dimensions`, the width of its vectors; beside it,
`context_length` is the context the model has here (below). A speech model whose voices its files list (`kokoro`,
`zonos3-mini`) has `voices`, read from its mmproj's header without loading it, in the order the model has them (its
default first): each with its `id`, the `voice` a speech request takes, and its `language` (BCP 47, `en-GB`) and
`gender` (`female`, `male`) where the model says them, as Kokoro's names do (`bm_george` is British English, male),
each left out where it doesn't. A model whose voices aren't known without loading it has no `voices`:

```json
{"id": "qwen3-embedding-0.6b", "object": "model", "created": 0, "owned_by": "fornax", "title": "Qwen3 Embedding 0.6b", "kind": "embedding",
 "loaded": false, "state": {"status": "not_loaded"}, "resident_bytes": 0, "size_bytes": 639153184,
 "disk_bytes": 639153184, "pinned": false, "dimensions": 1024, "context_length": 8192, "max_context_length": 32768,
 "capabilities": ["embedding"]}
```

```json
{"id": "kokoro", "object": "model", "kind": "speech", ...,
 "voices": [{"id": "af_heart", "language": "en-US", "gender": "female"},
            {"id": "bm_george", "language": "en-GB", "gender": "male"}, ...],
 "capabilities": ["speech"]}
```

A loaded model has `runs_on`, where it runs: `gpu`, or `cpu` for a model on a CPU build, an embedding model or
reranker loaded on the CPU because the machine has no GPU ([CPU-light models](/docs/troubleshooting/#cpu-light-models)),
or one loaded with `allowCpu`. It is left out for a model not loaded or still loading.

`resident_bytes` is what a model loading or loaded holds of `--budget-gb`, as the pool counts it (its files' size,
plus a llama.cpp chat model's KV cache, or a song model's working memory), and 0 otherwise, so a host can show what is
using the memory. `size_bytes` is what loading the model takes of `--budget-gb`, loaded or not, and `disk_bytes` its
files' size: they differ for a llama.cpp chat model, whose KV cache for its context (`context_length`) and its slots
(`--parallel`) counts too, and for a song model, whose working memory making a song of the longest `duration` (600 seconds),
`lyrics` (8192 characters) and `prompt` (2048 characters) counts too: its lyric LM's KV cache, the encoders' and the
engine's activations and the VAE's buffers, about 8–10 GiB besides its files, so that `ace-step`'s 8.1 GB of files is
sized at about 17 GiB. They are worked out
without loading anything (from the GGUFs' headers, read once a file), so a client can order models by size, or warn that one won't fit in the memory
free, before it loads one: `size_bytes` is the figure a load is held to, and the one the `insufficient_memory`
(`needed_bytes`) and `model_not_loaded` (`size_bytes`) 409s give. Both are left out for a model not wholly on disk
(being downloaded, or one started with `-m` that isn't downloaded yet), and for one whose header can't be read. `pinned` says whether it is [pinned](#load-unload-and-pin).

`state.status` is `loaded`, `loading`, `downloading` ([below](#downloading-a-model)) or `not_loaded`. A model is `loading` from when any request, or the server's
start, begins to load it, so an app can show a load that another client started. While a language or embedding model
loads, `state.progress` says how far it has got, from 0 to 1, as llama.cpp reports it; the other engines don't say, and
it is left out for them, as it is for a model loaded in a worker process (`-Dfornax.isolation=process`). `loaded` is `true` exactly when `state.status` is `loaded`, kept for the clients that read it.

`max_context_length` is what the model was trained for. `context_length` is what the server gives it, each slot's: for
a model loaded, the context it was loaded with; for one not loaded, what a load without a size would give it, its
saved pin's size if it has one, else `--ctx`, never past `max_context_length` (`--ctx 0` is the whole of it). A load
or pin may ask for another ([below](#context-size)). A field the file doesn't state, or whose header is damaged, is left out, as is one for a model not downloaded yet. So is
`dimensions` for a model with dense layers after its pooling, which may change its width. A song set has neither context
field, though `ace-step`, `ace-step-xl` and `yue2` have a language model: its context is the engine's own (8192 tokens
for ACE-Step's lyric LM, 24,576 for YuE2's), no load changes it, and besides the prompt and lyrics it holds what the LM
writes and the song's own tokens, so it isn't a length a client can hold lyrics to. A song too long for it is refused
with that limit in words ([below](#songs)). A chat model lists `tools`
when its chat template has a tool-call format (or has none: see `generic_tools` below), and `thinking` when the
template accepts thinking on or off (`enable_thinking`). A catalogue model lists what Fornax4j's catalogue declares
for it, downloaded or not: what its template gives, as a test checks against the real GGUFs, less what the model hasn't
got (`qwen3-4b`, Qwen3 4B Instruct 2507, has a template that takes `enable_thinking` but never thinks, so it doesn't
list `thinking`), and what no file says: `ocr` for a model made to read pages, `translation` for one made to translate,
and `audio_input` for one that hears audio in a chat (`gemma4-e4b`). The DeepSeek-R1 distills list `thinking` but
reason whatever `enable_thinking` says. Any other GGUF lists what llama.cpp reads from the template in its header,
without loading the model, once it is downloaded: until then it isn't known to call tools, so their absence doesn't
mean it can't. With
`--engine jitllm`, which runs no tools, they aren't listed. A model whose template has no tool-call format lists
`tools` and `generic_tools`: Fornax4j calls its tools through a generic format of its own (see
[Chat completions](#chat-completions)). A request with `tools` for a model whose template can't be read is a 400 on
`tools`, rather than an answer with the tools dropped. A `tool_choice` of `"none"` isn't refused. Reading the template of a GGUF that isn't the catalogue's, or sizing a chat model's KV cache from its header for
`size_bytes`, loads the llama engine library, so on a GPU
build the first listing that does runs the library's GPU device check, though it starts no GPU backend: only a model's load does.
With `-Dfornax.isolation=process` the templates and headers are read in a short-lived helper process instead, which skips that
check, so the server's own JVM doesn't load the library to list models ([isolation](/docs/guides/isolation/)).
`capabilities` are empty for a model this server lists but can't run a
request on: a vision model with `--engine jitllm`. An image set that edits has `image_edit` (`/v1/images/edits`):
`flux2-klein` and `flux3-klein` with `image`, as they draw from a prompt alone too, and `qwen-image-edit` alone, as it needs a picture.
A transcription model that times each word lists `word_times` beside `transcription`: Whisper's sets and any
whisper.cpp file, whose `verbose_json` has `words`, but not Qwen3-ASR's, which give text alone and refuse a request for
times ([below](#speech-and-transcription)). A server from before `word_times` lists it for no model, so a client should
read its absence as "no, or not known", not "no". A transcription model that takes a `language` lists `language` too:
Whisper's sets, any whisper.cpp file and `lfm3-audio-asr`, but not Qwen3-ASR's, which detect it themselves and refuse
one with a 400; a client that sends a language by habit can leave it out for those, and read the trait's absence the
same way.

Fornax4j Studio lists these same `capabilities` for each model it shows from a server (its `GET /api/models`), and the
same traits, worked out the same way, for the models on its own computer and the catalogue's sets, so its Tools segment
holds the chat models that list `tools`, and its Word times option is offered for the transcription models that list
`word_times`.

`GET /health` answers `{"status": "ok", "load": "on-request", "downloads": true, "context_sizes": true,
"cpu_light": true, "stop_when_idle": true, "clients": true, "idle_minutes": 15, "devices": [...], "memory_checked_at":
"2026-12-25T09:14:03.512Z", "video": true, "detection": true, "budget": {...}, "plugins": [...], "gpu": {...}}`: `load` is
how models load ([`--load`](#loading-only-when-told-to---load-explicit)), `on-request` or `explicit`, `downloads`
whether a client may [download a model](#downloading-a-model), `context_sizes` that a load or pin takes a
[context size](#context-size) and the estimate route answers, `cpu_light` that on a machine with no GPU an embedding
model or reranker of at most 1 GB loads on the CPU rather than being refused
([CPU-light models](/docs/troubleshooting/#cpu-light-models); `true` whatever this machine has, so read `devices` for
that; missing from a server before 0.4.15: one from 0.4.13 on loads them too, one from before 0.4.13 refuses them),
`stop_when_idle` that it can [stop once idle](#stop-it-once-idle) (a server from before that doesn't say it; while a
stop waits, `stopping` says what for), `clients` that it takes [registered apps](#registered-apps-v1clients) (a
server from before that doesn't say it, and answers the route 404), `idle_minutes` how long a model stays loaded unused before it is unloaded
(`--idle-minutes`; `null` for `--idle-minutes 0`, which never unloads one for being idle), and `video` whether it makes
[video](#video) (fornax-sd's engine is in it and ffmpeg is installed), and `detection` whether it runs
[detections](#detections) (ONNX Runtime's library was found and loaded).
`budget` is the [model budget](/docs/guides/model-pool/#the-default-budget) and where it came from: `bytes`, `source`
(`set` by `--budget-gb`, `machine` when worked out from this machine, or `default`, 24 GB, where its memory can't be
read) and `reason`, the figures it came from, as the server's first lines say it too:
`{"bytes": 69515984896, "source": "machine", "reason": "the GPU's share of it (VRAM and GTT), 64.7 GB, within this
machine's 121.5 GB less the 16 GB floor"}`.
`gpu` is each device's [GPU gate](/docs/guides/model-pool/#sharing-the-gpu), by its key (`"0"`): `state`, what runs on
it now (`idle`, `live`, `interactive`, `batch`, `batch parked`, `background` or `background parked`), `live_running`,
`interactive_running`, `interactive_reading` (those of them before their first output, a chat still reading its
prompt), `batch_running`, `batch_parked`, `batch_waiting`, `background_running`, `background_parked` (a
background call that handed the turn to a batch call is parked but not running) and `background_waiting`, the turns
of each class so far (`live_turns`, `interactive_turns`, `batch_turns`, `background_turns`), batch and background
work's parks: `parks`, `yields` (those of them between two steps of a call,
not at its start), `parked_ms` in all, `longest_park_ms`, `max_park_steps`, the steps a long park let a batch call
run, and `starved_steps`, the steps a starved batch call ran
([batch work's bound](/docs/guides/model-pool/#sharing-the-gpu)), and `last_job`, the last batch or background
call's yields, once it is done: `{"what": "IMAGE:flux2-klein", "yield_points": 16, "yields": 5, "waited_ms":
3200.0, "longest_park_ms": 1100.0, "max_park_steps": 0, "starved_steps": 0, "parks": 6, "parked_ms": 2900.0}` (`null`
before the first). `waited_ms` is all of its wait for the GPU; `parks` and `parked_ms` are its parks, at its start and
between its steps, and the time in them, without its wait for another batch call to finish.
`plugins` lists the [plugins](/docs/guides/server-plugins/) it runs, each `{"name", "version", "url"}` (`url` where
its own listener serves, `null` for none; `version` `null` where it doesn't say), `[]` for none.
`devices` names the devices models run on, as `fornax info` does, each as

```json
{"name": "Vulkan0", "description": "AMD Radeon 8060S Graphics (RADV STRIX_HALO)", "backend": "Vulkan",
 "type": "integrated_gpu", "driver": {"name": "radv", "info": "Mesa 26.2.8"}, "memory_total": 69516578816,
 "memory_free": 64285470720, "label": "AMD Radeon 8060S Graphics (RADV STRIX_HALO) (Vulkan, radv Mesa 26.2.8, 70 GB)"}
```

`backend` is `Vulkan`, `Metal`, `HIP`, `CUDA` or `CPU` (or another ggml names, such as `BLAS`); `type` is `gpu`,
`integrated_gpu`, `cpu`, `accelerator` or `other`; `driver` is `null` where the backend can't say (only Vulkan's is
read, and only when it can be told which physical device ggml took); memory is in bytes (ggml counts all of the CPU's
as free, but on Windows). The devices are those of the server's last listing, never listed on the request's time:
each `/health` starts the next listing in the background (one at a time), as each model's load and unload does, so the
next answer has it. `memory_checked_at` says when the free memory was read, as an ISO-8601 instant
(`"2026-12-25T09:14:03.512Z"`), `null` until the server has first listed its devices. The server lists them as it
starts, and is announced (its discovery file written, `fornax server` saying its URL) once they are listed, or after 10
seconds without them, saying so in its log: a GPU driver that hangs doesn't keep the server from being found, and
`devices` is `[]` until its listing returns. The list is in ggml's order, and empty only when they can't be listed
(the engine library can't be loaded, or the helper process failed) or haven't been yet: ggml always lists the CPU. Like
every route, `/health` needs the server's key when it has [keys](#api-keys). With an
[access policy](/docs/guides/server-plugins/#rules-and-records), a caller it doesn't let `observe` the server gets a
`200` without `gpu`, `budget`, each device's `memory_free` and `memory_total` (its `label` without the memory),
`memory_checked_at`, and each plugin's `url`, which tell of the server's other callers; the rest stays, so a liveness
check works for every caller. Listing them starts the GPU's runtime in the server, or with
`fornax.isolation=process` in the [helper process](/docs/guides/isolation/#how-it-works), but loads no model. A
server from before each field leaves it out. Errors are OpenAI's: the HTTP status and
`{"error": {"message": ..., "type": ..., "param": ..., "code": ...}}`, so a client's own exceptions work
(`openai.NotFoundError` for a model that isn't there, for one). A prompt longer than the context (`--ctx`) is a 400
with OpenAI's code, `context_length_exceeded`. A chat reply the model wrote in a form its chat format's parser can't
read (a tool call in a form the parser doesn't know, say) is a 500, `server_error` with the code
`model_reply_unreadable`, not a 400: the model failed, not the request, which may well succeed on its next sample, and
OpenAI's clients send a 500 again by themselves. Once a stream has begun it is an error event with that type and code.
fornax-api's client throws it as a `ServerFailedException` with that `code()`, and in-process the engine's
`IllegalStateException`, never an `IllegalArgumentException`.

### Callers that may give up: close the connection

A client with its own time limit (an agent step that gives up after a few minutes, a user who cancels) should close the
connection when it gives up. While a chat waits for its turn or reads its prompt, nothing is written to the client, so
the server watches the connection's input side instead: a client that closes the connection (or whose connection is
reset) is noticed within about a tenth of a second, streamed or not, before a byte of the reply has gone out or after.
The OpenAI clients close the connection when a call times out or is cancelled, and when the loop over a stream is left
early or the stream is closed. What happens then:

- A chat still waiting is dropped, its prompt never read: one waiting for its turn of the GPU leaves the queue at once,
  one waiting for a slot or a busy model gives its turn back as soon as it comes, and one waiting for its model's load
  starts no generation (the load finishes).
- A chat reading its prompt stops at the end of the 512-token piece (ubatch) it is reading: within about half a second
  of the close for a long prompt, less on a fast GPU, longer on one shared with an image job. What it read is kept, so
  the same prompt sent again (a retry) reads only the rest. A model with slots (`--parallel` above 1) reads its
  prompts in steps of up to 2,048 tokens, and stops between them.
- A chat generating stops at the next token.

Either way the request is logged as 499 and the model is free for the next request. A client that reads slowly, or just
waits for an answer that isn't streamed, is never taken for one that has gone: only the end of its sending (TCP's FIN)
or a reset counts, which a client that is still there doesn't send. A client that ends its sending with a half close
(shutting down its writing side) and still waits for the reply reads as gone, as it does to nginx and llama.cpp's
server; HTTP/1.1 clients don't do that. This watch runs on Linux and macOS; elsewhere a streamed request is noticed when
a write to it fails, within 3 to 6 seconds through its keep-alive comments (the first write after a close can still
succeed), and one that isn't streamed runs to the end. Streamed images, edits and transcriptions are watched the same
way, and stopped as they notice it; streamed speech as events (`"sse"`) is watched once its first piece has gone out,
and raw streamed audio (`"audio"`) is noticed when a write to it fails.

Background work that can wait (an index's embeddings, a batch of summaries) should also say so with
`X-Fornax-Priority: background`, below, so it never holds up anyone's chat, speech or images.

### Background work: `X-Fornax-Priority`

Each request's work on the GPU has a [class](/docs/guides/model-pool/#sharing-the-gpu), from what it does: speech is
live, images, video, songs and stems are batch, the rest interactive. A request can lower its own with the header
`X-Fornax-Priority: live`, `interactive`, `batch` or `background` (in any case), on any route that runs a model: an
index's `POST /v1/embeddings` with `X-Fornax-Priority: background` makes way for anyone's chat or dictation, and waits
for images being drawn. A video job keeps its request's class while it is made. The header only ever lowers: each engine
call runs at the lower of its own class and the header's, so a header asking for more is no error but changes nothing
(`live` on an image request leaves it batch), and a client can send one header on every request it makes. Sent more
than once, or as a list, it is the lowest of its values, so a proxy can add `background` after a client's own. Any other
value, on any route, is a `400` whose `param` is `X-Fornax-Priority`. A server from before the header ignores it. fornax-api's
`RemoteServer` sends it for calls made inside `Priority.where(...)`.

Each request's line in the server's log says the class its work ran at, and how long it waited at the GPU's gate:
`POST /v1/images/generations 200 412.30s batch parked 318.0s/12 starved 4`. After the status and the time comes the
class its engine calls ran at (their kind's, lowered by the header; the lowest of them, where one request's calls
differ), or, for a request that runs no model, the class it asked for, if any. Then `parked 318.0s/12`: the time its
calls spent parked at the [GPU gate](/docs/guides/model-pool/#sharing-the-gpu), in all, and over how many parks, at
their start or between two of their steps; then `starved 4`, the steps they ran starved
([batch work's bound](/docs/guides/model-pool/#sharing-the-gpu)). A request that never parked has no `parked`, and
one that ran no starved step no `starved`, so the line of a request that never waited is as short as before. Only
batch and background work parks, and a call's wait for another batch call to finish isn't a park. A streamed reply's
line comes when its stream ends, with all of it; a request whose engine calls fan out (tool rounds, say) adds them up.
With `fornax.isolation=process` the gate runs in the server's own process, so its line says the same. A video job,
made after its request has had its reply, isn't in that request's line.

A chat request has a second line of its own when it ends, for telling why a turn was slow, without its content, its
caller or its key: `chat qwen3-4b interactive finished arrived 2026-12-21T09:14:03.120Z queued 0.00s prompt 25830
kept 25000 read 4.21s first 4.35s generated 312 total 9.80s parked 3.0s/2 starved 1`. In order: the model, the class
its call ran at, and how it ended: `finished`; `gone while queued`, `reading`, `generating` or `sending` for a client
that went away (before its model and turn of the GPU were given it, before its first output, after it, or as its reply
went out); `refused 400` (with the status) for a request refused; or `failed 500` (with the status) for a failure, a
streamed reply's after its start too, though its status went out as 200. Then when it arrived (UTC), and, each where
it is known: `queued`, its wait for its model (another request using it, or room for it) and its turn of the GPU;
`load`, its model's load, if it had one; `prompt`, the prompt's tokens; `kept`, those kept from the model's last chat
(`cached_tokens`); `read`, the prompt's read, the engine's `prompt_ms`; `first`, from its arrival to its first token
(its end less the engine's `predicted_ms`); `generated`, the reply's tokens; `total`, from its arrival to its end; and
its parks and starved steps, as the request line has them. `read` and `first` are the engine's own figures, as
`timings` are (below), and left out where it gives none (jitllm). `first` less `queued`, `load` and `read` is the time
before the engine started on the prompt: its template's rendering and, with `--parallel` above 1, its wait for a slot.

### Chat completions

Chat runs [`LlamaModel.chatJson`](/docs/guides/language-models/) underneath: the model's own chat template and
tool-call format, with llama-server's templates and parsers (or Fornax4j's generic format for tools, where the template
has none). A request takes:

- `messages`, with `system`, `user`, `assistant` and `tool` roles, as OpenAI sends them
- `tools`, `tool_choice` (`auto`, `none`, `required`, a function by name, or `allowed_tools`, as OpenAI's Java SDK and
  so Spring AI send it: its `mode` with its tools alone) and `parallel_tool_calls` (`false`: one call a turn), both
  kept to by the grammar, not asked for in the prompt; beside a `response_format`, the schema is the answer's: a required call is the reply, and under `auto` the reply is a call or the schema's answer; a required call comes first, after any reasoning, and a tool
  named that isn't among `tools` is a 400 naming it, as is `required` with no `tools`. The reply's `tool_calls`
  (every call of the turn, each with an id of its own) and `finish_reason: "tool_calls"` come back as OpenAI's, and the tool results go back as `tool` messages. Tools are
  for a model that lists `tools` in `GET /v1/models`: one whose chat template can't be read is a 400. A model that
  lists `generic_tools` too has no tool-call format in its template, so the tools go through Fornax4j's generic
  format: the reply is held to a JSON schema of a call to one of the tools or (unless `tool_choice` is `required` or
  a function) an answer, and a system note lists the tools. Earlier calls and their results go back as text, so a
  template where user and assistant must take turns (Gemma's) still takes them; so they do in a request that calls no
  tools (`tool_choice: "none"`, or no `tools`). It does less than a template's own
  format: one tool call a turn; with `stream: true` the answer comes in one piece at the end, as it is JSON until the
  reply is complete; a request with both `tools` and `response_format` is a 400 on `tools`; and a reply cut off by
  `max_tokens` before its call or answer is complete is a 400 that says so (finish reason `length`), and one that ended
  otherwise before it was complete a 500 `model_reply_unreadable`, rather than the JSON written so far passed off as an
  answer
- `response_format`: `json_schema` (the reply is constrained to the schema) or `json_object`. An object in a schema,
  here or in a tool's parameters, can have at most 256 optional properties (a 400 says so), as llama.cpp's grammar can't take more
- `temperature`, `top_p`, `seed`, `max_tokens` (or `max_completion_tokens`), and `top_k` and `min_p` beyond OpenAI's
- `frequency_penalty` and `presence_penalty` (-2 to 2), counted over the last 64 tokens generated, as llama-server
  counts them; and `logit_bias`, an object from token ids (the model's tokenizer's) to a bias from -100 to 100 added to
  that token's logit. A key that isn't a whole number in plain digits (no sign, space or leading 0), or a bias out of range, is a 400 on `logit_bias` before the
  model loads; a token id the model hasn't got is a 400 too, once it is loaded (llama-server drops it), rather than a
  reply made without it. jitllm refuses all three (a 400), but for penalties of 0 and `{}`. A request with no
  `frequency_penalty` gets the model's own default where it has one, for free text only (MedGemma's 0.3; see
  [A model's own defaults](/docs/guides/fornax-api/#a-models-own-defaults))
- `stop`: a string or a list; the reply ends before the first one, and the model stops there
- `stream: true`: server-sent events in OpenAI's chunk format, ending with `data: [DONE]`;
  `stream_options: {"include_usage": true}` adds the token counts in a last chunk
- images, for a vision model (`qwen3-vl-4b`, `paddleocr-vl`, `medgemma-4b`, `ocria-1`, `qwen3.5-4b`, `gemma4-26b`, ...): `image_url` content parts with a base64
  `data:` URI of a PNG, JPEG, GIF or BMP, up to 67 megapixels (8192 x 8192) in all a request; the server doesn't fetch URLs
- `chat_template_kwargs: {"enable_thinking": false}` turns a reasoning model's thinking off; its other keys go to the
  chat template as variables, as llama-server passes them
- `reasoning_effort` (`low`, `medium` or `high`) sets how long a model whose template takes it (gpt-oss) reasons.
  `none` or `minimal` turns thinking off, as `enable_thinking: false` does, when the request has no `enable_thinking`
  of its own (which wins): for an OpenAI client that can't send `enable_thinking` or `chat_template_kwargs`

A reasoning model's thinking comes back in `reasoning_content`, apart from `content`. When streaming, the content and
the thinking (as `reasoning_content` deltas) arrive as they are generated, and so do the tool calls, as OpenAI streams
them: a call's `index`, `id`, `type` and `name` first, then its `arguments` in pieces, one call's pieces all before the
next call's (some clients, LangChain4j's among them, refuse calls whose pieces are interleaved). With jitllm as the
language engine, or tools in the generic format, the thinking and the calls come whole after the content, each call
in one delta. A tool call's `id` is unique to it, for the `tool` message that answers it.
The reply's `usage` (and the streamed one's last chunk, with `include_usage`) has `prompt_tokens`, `completion_tokens`
and `total_tokens`, as OpenAI's, and `prompt_tokens_details.cached_tokens` for a llama chat model: how many of the
prompt's tokens were kept from the model's (or its slot's) last chat rather than read again
([A prompt that starts as the last one did](/docs/guides/language-models/#a-prompt-that-starts-as-the-last-one-did)).
They are counted in `prompt_tokens` too. jitllm counts none, and its replies have no `prompt_tokens_details`.
A reply also has llama-server's `timings` (the streamed one's last chunk: the usage chunk, with `include_usage`, else
the one with the finish reason): `cache_n`, the prompt's tokens kept, `prompt_n`, those read, `prompt_ms`, from the
start of the model's work to its first output, `prompt_per_token_ms` and `prompt_per_second`; then `predicted_n`, the
reply's tokens, `predicted_ms`, from its first output to its end, `predicted_per_token_ms` and
`predicted_per_second`, counted over the tokens after the first, as llama-server counts them. The engine times them
as llama-server's slots do: the read from when it starts on the prompt (with `--parallel` above 1, once the request has
a slot and room in a step) to its first token, the generation from that token to the last, whether or not the reply
is streamed, its thinking and tool calls included. jitllm times nothing, and its replies have no `timings`.
A kept prompt belongs to the caller whose chat left it: each caller a
[plugin identifies](/docs/guides/server-plugins/#rules-and-records) is a caller of its own, and without one each
[API key](#api-keys) is. A chat for another caller that starts the same way reads its whole prompt, with `cached_tokens`
0. A server with neither, or with one key, has one caller, whose prompts are kept as before.
`logprobs: true` gives each token of the reply's content with its log-probability, in `choices[].logprobs.content`
as OpenAI's, and `top_logprobs` (0 to 20; above 0 only with `logprobs: true`, as OpenAI's) its likeliest alternatives too:
`{"token", "logprob", "bytes", "top_logprobs": [{"token", "logprob", "bytes"}, ...]}`, likeliest first. Streamed, each
chunk of content has its tokens in its own `logprobs.content`. The probabilities are the model's own, over its whole
vocabulary, before temperature, `top_p`, `top_k`, `min_p`, the penalties and `logit_bias`, as OpenAI's and
llama-server's are: the chosen token may be less likely than an alternative when the reply is sampled. Only the
content's tokens are listed, not the reasoning's or a tool call's (OpenAI has nowhere for them). `bytes` are the token's
own; a token holding part of a character (an emoji is often several tokens) has a `token` without the bytes it doesn't
finish, and U+FFFD for those an earlier token began, as llama-server's, so join the `bytes` for the exact text, unless a
token's bytes aren't UTF-8: the content has U+FFFD for those, and leaves out (with its tokens) a character it ends
inside of. A token a `stop` sequence cut goes with what it cut. jitllm refuses `logprobs: true` (a 400), and so does a
model whose template has no tool-call format, with tools: they go through Fornax4j's generic format, whose tokens are
JSON around the answer.

`n` must be 1. A request that asks for what the server doesn't do yet is a 400 naming the parameter, rather than a
reply made without it: audio out (`modalities` other than `["text"]`, or `audio`; speech is
[`/v1/audio/speech`](#speech-and-transcription)). Their values that ask for nothing (`["text"]`, a null `audio`, and
`top_logprobs: 0` without `logprobs: true`) pass, as OpenAI's SDKs may send them.

A request that loads its model says so first, in comments, before any data: `: fornax loading` as the load begins
and `: fornax loaded 3.214` (the seconds it took) once it is done. OpenAI's clients skip comments, as server-sent events
have them; fornax-api's client gives them to its caller ([While the model loads](/docs/guides/fornax-api/#while-the-model-loads)).
Just before `: fornax loading` comes the load's report, `: fornax load-report {...}`: what was unloaded to make room
for the model, and about how long the load will take, as a video job's [`loading`](#video) says it.

A stream's status goes out with its first event or comment: a load's, or a keep-alive (`: keep-alive`, every 3 seconds
while the model loads or thinks). So a failure after that (a model that fails as it loads, an engine error) can't be a
status: it comes as OpenAI's error event, `data: {"error": {...}}`, with no `[DONE]`, which the OpenAI clients raise as
an error. A model the server won't load at all (one it doesn't serve, or one that won't fit) is still refused with a
status.

When a client disconnects mid-stream, the generation stops, so the model is free for the next request. A streamed
chat whose client goes while it still waits is dropped, its prompt never read: one waiting for its turn of the GPU (a
`batch` or `background` request) leaves the queue at once, and one waiting for a slot or for its model in use gives
its turn back as soon as it comes. A non-streaming request runs to the end.

### Embeddings

`input` is a string or a list of up to 2048 (as OpenAI's), none empty (token arrays aren't taken). The model is `qwen3-embedding-0.6b` (Qwen3-Embedding
0.6B, 1024 dimensions) unless a request names another: `bge-m3` (multilingual, 1024 dimensions; the llama.cpp engine runs it, `--engine jitllm` doesn't, as jitllm has no
BERT models, though it downloads one it doesn't have before refusing it), `nomic-embed-text-v1.5` (English,
768 dimensions; a BERT model too: llama.cpp engine only; see
[nomic-embed-text](/docs/guides/embeddings/#nomic-embed-text)), the smaller English `all-minilm-l6-v2` and
`bge-small-en-v1.5` (384 dimensions, BERT models too; see [MiniLM and BGE small](/docs/guides/embeddings/#minilm-and-bge-small)),
or an embedding GGUF
by `org/name:TAG` or path (one the server was started with, or any with `--allow-downloads`). `dimensions` keeps
the first n and normalises them again, which Qwen3-Embedding and nomic-embed-text (512, 256, 128 or 64) are trained
for; bge-m3, MiniLM and BGE small aren't, so leave `dimensions` out for them. `encoding_format: "base64"`, which the
OpenAI clients ask for by default, is supported. Vectors are normalised, so a dot product is the cosine similarity.
`usage` counts the tokens the texts took, as OpenAI's does (`prompt_tokens` and `total_tokens`, the same).

### Rerank

`POST /v1/rerank` scores how well each document answers a query, with a reranker such as Qwen3-Reranker, in the shape
llama-server, Jina and Cohere use, so their clients work unchanged:

```bash
curl http://127.0.0.1:54154/v1/rerank -H "Content-Type: application/json" -d '{
  "model": "ggml-org/Qwen3-Reranker-0.6B-Q8_0-GGUF:qwen3-reranker-0.6b-q8_0.gguf",
  "query": "How hot does a kiln get?",
  "documents": ["Nashville is the capital of Tennessee.", "A pottery kiln fires stoneware at around 1250 C."],
  "top_n": 1}'
```

```json
{"model": "ggml-org/Qwen3-Reranker-0.6B-Q8_0-GGUF:qwen3-reranker-0.6b-q8_0.gguf",
 "results": [{"index": 1, "relevance_score": 0.7825}],
 "usage": {"prompt_tokens": 182, "total_tokens": 182}}
```

`results` are best first: each is its document's `index` in `documents` and its `relevance_score` (for Qwen3-Reranker,
the probability, 0 to 1, that the document answers the query). `top_n` keeps that many of the best; left out, or more
than there are documents, every document is in the results. It must be 1 or more.

- `model` is the catalogue's reranker by name (`qwen3-reranker-0.6b`, the file above, pinned to a commit), or a
  reranker GGUF by `org/name:TAG` or path: one the server was started with (`-m`), or any with
  `--allow-downloads`. A request that names none gets the first reranker the server was started with, else
  `qwen3-reranker-0.6b`, as embeddings get `qwen3-embedding-0.6b`: a default downloads nothing, so until it is
  downloaded (`fornax pull qwen3-reranker-0.6b`), or with `--allow-downloads`, such a request is the same `404` as one
  naming it. A chat, vision or embedding model is a `400` on
  `model`, as a reranker is on the chat and embeddings routes. The llama.cpp engine reranks; `--engine jitllm` doesn't.
- `query` is a non-empty string of up to 32768 characters (a `400` on `query` past it), a cap on the work of reading
  it that doesn't change with the context (`--ctx`): it is about 8k tokens of English. A query too long for the
  context with the reranker's prompt template around it, whatever the document, is a `400` on `query` too, refused
  without tokenizing each document. (For a reranker whose template can't be split between query and document, such
  as one with a vocabulary other than byte-level BPE, each pair is checked whole, and such a query is a `400` on
  `documents`.)
- `documents` is a list of up to 1000 (Cohere's limit), each a string or an object with a `text` string (Cohere's and
  Jina's form; its other fields are ignored). A document may be empty: its pair with the query is still scored. A
  query and document longer than the context (`--ctx`) together is a `400` on `documents`.
- `usage` counts the tokens the reranker read (`prompt_tokens` and `total_tokens`, the same): each pair whole, the query
  and the document in the reranker's prompt template, so the query is counted once for every document.

A request for a reranker that isn't loaded loads it, or is refused with `model_not_loaded` under
[`--load explicit`](#loading-only-when-told-to---load-explicit); one that doesn't fit is `insufficient_memory`, as for
any model. ONNX Runtime failing part-way through a detection (an allocation that failed, say) is a 503 `model_failed`,
its own words only in the server's log, and the next request loads the set again. `/v1/models/{id}/load`, `/pin` and `/unload` take a reranker too.

### Decide

`POST /v1/decide` asks a chat model to choose among labels: each label is scored as the model's whole answer, in one
pass rather than sampled, so the answer is always one of the labels, and says how sure the model was.

```bash
curl http://127.0.0.1:54154/v1/decide -H "Content-Type: application/json" -d '{
  "model": "qwen3-4b",
  "instruction": "Classify the issue by its kind.",
  "labels": ["bug", "feature", "question"],
  "inputs": ["The app crashes when I click save.", "Please add a dark mode."]}'
```

```json
{"object": "list",
 "data": [{"index": 0, "label": "bug",
           "labels": [{"label": "bug", "logprob": -0.05, "probability": 0.9691},
                      {"label": "feature", "logprob": -3.9, "probability": 0.0206},
                      {"label": "question", "logprob": -4.6, "probability": 0.0102}],
           "coverage": 0.9815, "prompt_tokens": 41},
          {"index": 1, "label": "feature",
           "labels": [{"label": "bug", "logprob": -2.6, "probability": 0.0795},
                      {"label": "feature", "logprob": -0.2, "probability": 0.8768},
                      {"label": "question", "logprob": -3.2, "probability": 0.0437}],
           "coverage": 0.9338, "prompt_tokens": 39}],
 "usage": {"prompt_tokens": 80, "total_tokens": 86}}
```

The model reads a system message, the `system` prompt if given, then the `instruction`, then "Answer with exactly one
of: " and the labels, and each input as the user's message, with thinking off. Each label is scored as the model's
answer followed by the end of its turn, so labels that share a beginning ("bug", "bug report") stand apart. All the
inputs of a request go to the engine as one call, which reads the system message once.

- `model` is any chat or vision model the llama.cpp engine runs (`--engine jitllm` doesn't decide, nor does a model
  loaded with slots, `--parallel` above 1: each is a `400` on `model`). A request that names none gets the first chat
  model the server was started with. Each such model lists `decide` in its `capabilities`.
- `instruction` is a non-empty string of up to 32768 characters, and `system`, if given, one too.
- `labels` is 2 to 64 distinct non-empty strings, each of up to 256 characters; the engine refuses a label of more
  than 64 tokens, a `400`.
- `input` is one non-empty string of up to 32768 characters, with its `images` beside it if any; or `inputs`, an array
  of up to 256, each such a string or an object with a `text` string and its `images`. An image is a base64 data: URI
  (PNG, JPEG, GIF or BMP), at most 64 megapixels for an input's images in all, for a vision model alone. Each field
  refused is a `400` naming it, before anything is loaded.
- Each of `data` is an input's decision, by its `index`: its best `label`, and every label in the order given, with its
  `logprob` (the natural log of the model's probability of answering with exactly that label) and its `probability`
  (its share of the labels': they add up to 1). `coverage` is how much of the model's probability the labels had
  between them, from 0 to 1: well below 1, the model wanted to say something else, such as for an input none of the
  labels fits. `prompt_tokens` is the input's prompt, its system message included.
- `usage` counts the tokens: `prompt_tokens` every input's prompt, each whole as its `prompt_tokens` says (the
  system message the engine read once is counted with each), and `total_tokens` those and the labels' tokens the
  engine read.

fornax-api's `Decider` (`fornax.decider(id)`) sends a `DecideRequest` here, or runs it in-process alike. A server from
before this route lists no `decide` for its models, so fornax-api refuses them as any missing trait
(`UnsupportedCapabilityException`) before anything is sent.

### Images

```python
import base64
r = client.images.generate(model="flux2-klein", prompt="a brick kiln at dusk", size="512x512",
                           extra_body={"seed": 7, "steps": 20})
open("kiln.png", "wb").write(base64.b64decode(r.data[0].b64_json))
```

`model` is an image alias (`flux2-klein`, `flux3-klein`, `qwen-image`, `z-image-turbo`, `ernie-image-turbo`); `size` is `WIDTHxHEIGHT` in multiples of 16, up to 4096 a side and 4
megapixels (2048x2048, or 4096x1024; default 1024x1024); `n` makes up to 8, with seeds counting up from `seed`.
Beyond OpenAI's: `seed`, `steps` (default 20, 8 for the two Turbos, 16 for flux3-klein; at most 100)
and `cfg_scale` (4.0 for flux2-klein, 2.5 for the Qwen-Image models, 1.0 for flux3-klein, z-image-turbo and ernie-image-turbo). Images come back as `b64_json` PNGs; the
server keeps no files, so `response_format: "url"` is refused. The reply comes when every image is drawn, so a client
that hangs up before then doesn't stop the drawing: the server can't tell it has gone until it writes. With
`stream: true` it can (see [below](#streamed-images)).
`qwen-image-edit` needs a picture to edit, which this route doesn't take: it is refused here, and runs at
[`/v1/images/edits`](#image-edits).

`text_encoder`, Fornax4j's own too, loads the set with another text encoder in place of its own, as
`fornax image --text-encoder` does: a fine-tune of the language model the image model was trained with, which changes
how it reads a prompt. It names a model in the server's cache by an `org/name[@commit][:TAG]` reference or a chat
model's alias (`qwen3-vl-4b`); a path is a `400`, as a client names models, not files on the server's disk. It must be
downloaded already: the server never downloads a text encoder for a
request, whether or not it was started with `--allow-downloads`, so one it can't find is a `404` on `text_encoder`
(`model_not_found`); `fornax pull` it first. Its header is checked against the set's own encoder before anything loads:
a file of another architecture, width or number of layers, or one that is no text encoder Fornax4j can read, is a
`400` on `text_encoder` that names both. The set loaded with it is another model in memory from the set with its own,
kept and unloaded as any model is, but not listed by `/v1/models`: unloading the set
(`POST /v1/models/{id}/unload`) unloads it too; under
[`--load explicit`](#loading-only-when-told-to---load-explicit) a request can't load it, so it is `model_not_loaded`.

`upsample`, Fornax4j's own too, `true` or `false` (anything else is a `400` on `upsample`), has the set's
[prompt upsampler](/docs/guides/images/#the-prompt-upsampler) rewrite the prompt first, as `fornax image --upsample`
does: FLUX 3 Image Klein's (`flux3-klein`), which turns a short request into the detailed caption the model was trained
on. Each image of the reply then has the caption it was drawn from as `revised_prompt`, OpenAI's name for it (an image
not upsampled has none):

```python
r = client.images.generate(model="flux3-klein", prompt="a man walking his dog, afternoon sun",
                           extra_body={"upsample": True})
print(r.data[0].revised_prompt)
```

A set without an upsampler is a `400` on `upsample` that names the sets with one. The upsampler must be downloaded
already (`fornax pull flux3-klein --with pup`): the server never downloads it for a request, whether or not it was
started with `--allow-downloads`, as it is larger than the image model, so one it hasn't is a `404` on `upsample`
(`model_not_found`). Both are refused before anything loads. The upsampler is loaded once the set is on disk, asked,
and freed before the set is leased or loaded for this request; the memory it takes is held from the server's budget
while it runs, beside a set that is already loaded, unloading idle models to make room as a load does (none with
`--load explicit`; `insufficient_memory` if it can't).
A caption longer than an image prompt may be (4000 characters) is a `500` on `upsample`
(`upsampled_prompt_too_long`): the request was valid and the model's answer wasn't, but the upsampler decodes
greedily, so the same request gets the same caption again; leave `upsample` out for it.

#### Streamed images

`stream: true` (on `/v1/images/edits`, the form's text `true`; anything but `true` or `false` is a `400` on `stream`)
answers with server-sent events, as OpenAI streams images. As the images are drawn, the server sends comments that say
how far it has got, in the shape of an MCP progress notification:

```
: fornax progress {"progress":5.0,"total":16.0,"message":"Image 2 of 4, step 1 of 4","remaining":33.6}
```

`total` is the steps of every image asked for (0 while it isn't known), `progress` never goes down, and before the first
step the message says what it waits on ("Waiting for the model", "Loading the model", "Rewriting the prompt").
`remaining` is about how many seconds the steps left will take, from the request's own pace once it has run a step and
from the model's pace in the server's earlier requests before that; it is left out where there is nothing to go by.
OpenAI's clients skip comments. Then each image is an event of its own, in order of its seed, of type
`image_generation.completed` (`image_edit.completed` for an edit) with its PNG as `b64_json`, `revised_prompt` where
upsampled, `created`, `size` and `output_format`, and the stream ends with `data: [DONE]`. A request refused before
anything is sent is refused with its status, as a reply that isn't streamed is; a failure after, with an error event.
A client that hangs up stops the drawing at its next step. fornax-api's `generateAsync` and `editAsync` stream, and give
the progress to their caller ([Progress and logs](/docs/guides/images/#progress-and-logs)).

### Image edits

`POST /v1/images/edits` edits images as its prompt says, in OpenAI's multipart shape, so its clients' `images.edit`
works unchanged:

```python
import base64
r = client.images.edit(model="qwen-image-edit", image=open("kiln.png", "rb"), prompt="make it night",
                       extra_body={"seed": 7, "steps": 20})
open("night.png", "wb").write(base64.b64decode(r.data[0].b64_json))
```

or with curl:

```sh
curl http://127.0.0.1:54154/v1/images/edits -F model=qwen-image-edit -F prompt="make it night" \
  -F image=@kiln.png -F seed=7 | jq -r '.data[0].b64_json' | base64 -d > night.png
```

- `image`: the picture to edit, a PNG or JPEG of at most 50 MB (OpenAI's own limit) and 16 megapixels (read from its
  header before it is decoded, as a small file can be a vast image). A model that takes several references takes
  several images, each sent as `image` again or as `image[]` (OpenAI's clients send either): `qwen-image-edit` takes
  up to 3, `flux2-klein` up to 4, `flux3-klein` up to 10, and more is a `400` on `image`. Each one larger than 4 megapixels is scaled down to
  that, keeping its shape, before the model reads it. A JPEG stored on its side with an EXIF orientation (a phone's
  photo) is turned upright first, so its size and the edit are the way it is seen. WebP isn't read yet (the JDK has no WebP decoder): convert it first
  (`ffmpeg -i in.webp in.png`); it is a `400` on `image` that says so, as is any other type.
- `prompt`: what to change, as `/v1/images/generations` takes it: at most 4000 characters, a longer one a `400` on
  `prompt` before any image is read or any model looked up.
- `model`: an image set that edits, `qwen-image-edit`, `flux2-klein` or `flux3-klein`; there is no default but the first of them the
  server was started with. Another image model is a `400` on `model` that names these.
- `mask`: none of these models takes one (they edit the whole picture as the prompt says, and stable-diffusion.cpp's
  mask marks what to repaint of a starting image, which they don't start from), so a mask is a `400` on `mask` rather
  than dropped: say in the prompt what to change.
- `n`, `size`, `seed`, `steps`, `cfg_scale`, `text_encoder`, `upsample` and `stream` (each the form's text `true` or
  `false`; [streamed](#streamed-images) as a draw is) and
  `response_format` (`b64_json` only), as `/v1/images/generations` takes them and with its limits, each a `400` (a
  `404` for a text encoder or an upsampler not on disk) on its own name. An upsampled edit's prompt is rewritten around
  the images, which the upsampler is shown. `size` left out (or `auto`) is the first image's,
  scaled down to 4 megapixels and to multiples of 16 where it isn't, and within 64 to 4096 a side.

The reply is `/v1/images/generations`' own: `b64_json` PNGs (with `revised_prompt` where upsampled), `output_format`
and `size`. One edit at a time decodes its
images and runs; others wait with just their bytes. Its model loads as an image model does, so one loaded `flux2-klein`
draws and edits alike: a request for one not loaded is refused with `model_not_loaded` under
[`--load explicit`](#loading-only-when-told-to---load-explicit), one that doesn't fit is `insufficient_memory`, and
`/v1/models/{id}/load`, `/pin` and `/unload` take an edit model too.

### Speech and transcription

`/v1/audio/speech` speaks `input` (up to 4096 characters, as OpenAI's) with `kokoro` unless `model` names another speech alias. `voice` is one of the
model's voices (`fornax speak --list-voices`); OpenAI's voice names (`alloy`, `nova`, ...) get the model's default.
Any other voice is refused, and so is a file (`@clip.wav`).
`voxcpm2` has no voices: describe one in parentheses at the start of `input` (`"(A warm Australian woman)G'day."`).
The reply is a WAV, so ask for `response_format: "wav"` (an OpenAI client asking for MP3 gets an error).
It comes at the model's own rate (24 kHz for Kokoro) unless `sample_rate`, beyond OpenAI's, asks for another, a whole
number from 8000 to 48000 (16 kHz for telephony, 48 kHz for a browser's audio context); the server resamples it, as
`Speaker.speak` does in-process.

`speed`, as OpenAI's, is from 0.25 to 4 times the model's pace (1, or leaving it out, is its own), and is never
ignored: Kokoro paces itself to it, and another model's speech is stretched to it, keeping its pitch. The reply's
`X-Fornax-Speed-Method` header says which: `own`, `native` or `stretch` (exposed to a page `--cors` allows). The speech
is checked word-perfect, and its length within 5% of the speed asked for, from 0.8 to 1.3 on every catalogue speech model;
outside that it is made the same way, without that check.

`stream_format`, as OpenAI's, streams the speech, so that a conversation's first words play while the rest is still
being made: the server speaks `input` a sentence at a time (a first sentence over 60 characters is cut at its first
clause at least 15 characters in, so the first audio comes quickly), as fornax-api's `Speaker.speakAsync` does in-process, and sends each
as soon as it is spoken. Each piece is spoken as a whole request's speech is, on the same model. Without
`stream_format` the reply is the one WAV, as above.

- `"sse"`: server-sent events of OpenAI's speech stream, each piece's speech in one
  `data: {"type": "speech.audio.delta", "audio": "<base64>", "text": "Hello there.", "piece": 1, "pieces": 3}`
  (16-bit little-endian mono PCM). `text`, the piece it speaks, `piece` and `pieces`, which piece it is (from 1)
  of how many, and `speed_method`, as the header's, are Fornax4j's own, for captions and progress; OpenAI's clients
  pass over them. Then
  `data: {"type": "speech.audio.done"}`, with no `[DONE]`. `response_format` is `pcm` or left out.
- `"audio"`: the raw audio, chunked: `response_format: "pcm"` is 16-bit little-endian mono PCM (`audio/pcm`), and
  `"wav"` (the default) a WAV whose two sizes say `0xFFFFFFFF` ("to the end", as a streamed WAV's do), then its
  samples, stereo as the whole WAV is. Raw audio is samples alone, with nowhere to say a piece's text or number: use
  `"sse"` for those.

Either way the reply's `X-Sample-Rate` header says the rate: the model's own, or `sample_rate` (exposed to a page
`--cors` allows, which could not read it otherwise). A `stream_format` other
than these, or a `response_format` it can't stream, is a 400 naming it, before anything is spoken. The status goes out
with the first piece's speech, so a model that isn't there or a voice it hasn't is still an error status; a failure
after that is an error event (`"sse"`), as a chat stream's is, or a reply cut off unended (`"audio"`), which a client
can't take for whole. A client that hangs up stops the speech: the server notices when it next writes, and speaks no
more pieces.

`/v1/audio/transcriptions` takes a WAV `file` (multipart, as the clients send it; convert other formats first,
`ffmpeg -i in.mp3 in.wav`) at 8 to 384 kHz, with `whisper-base.en` unless `model` names another (`whisper-large-v3-turbo` for 99
languages), and `language` and `prompt`. `response_format` is `json` (the default), `text`, `srt`, `vtt` or
`verbose_json`, which has the segments, each word's start and end, and the language spoken by its English name
(`english`), as OpenAI gives it. A `language` whisper doesn't know is a 400 naming `language`, and audio too long to
resample to whisper's 16 kHz a 400 naming `file`, as fornax-api's in-process transcriber refuses them.

#### Streamed transcriptions

`stream` (the form's text `true`; anything but `true` or `false` is a `400` on `stream`) answers with server-sent
events, as [streamed images](#streamed-images) do. As the audio is heard, the server sends comments that say how far it
has got, in seconds of the audio:

```
: fornax progress {"progress":34.0,"total":120.0,"message":"34 s of 120 s","remaining":41.2}
```

`total` is the audio's length, `progress` never goes down, and before the model hears anything the message says what it
waits on ("Waiting for the model", "Loading the model"). `remaining` is about how many seconds the rest will take at the
request's own pace, left out until it has heard some. Whisper tells it as its percent rises, Qwen3-ASR and LFM3-Audio
after each piece of the audio they hear. OpenAI's clients skip comments. Then one event,
`transcript.text.done` (the name of OpenAI's last event of a streamed transcription), carries `text` and the rest of what
the `response_format` asked for would: `json`'s `text` alone, or `verbose_json`'s `task`, `language`, `duration`,
`segments` and `words`; then `data: [DONE]`. `text`, `srt` and `vtt` can't be streamed, as the event is JSON: with
`stream` they are a `400` on `response_format`.

A request refused before anything is sent is refused with its status, as one that isn't streamed is; a failure after,
with an error event. The status goes out with the first comment, so a file that waited its turn behind another
transcription long enough for a keep-alive, and then turns out not to be a WAV, is refused in an error event. A client
that hangs up stops the transcription once the server notices, within about a tenth of a second on Linux and macOS
([Callers that may give up](#callers-that-may-give-up-close-the-connection)), elsewhere once it next writes to it (a
progress comment, or a keep-alive every few seconds): Whisper at its next computation step, Qwen3-ASR and LFM3-Audio in the piece under way.
fornax-api's `transcribeAsync` streams, and gives the progress to its caller
([Progress and streaming](/docs/guides/speech-to-text/#progress-and-streaming)).

`qwen3-asr-0.6b`, `qwen3-asr-1.7b` and `lfm3-audio-asr` transcribe too, through llama.cpp, as [text alone](/docs/guides/speech-to-text/#qwen3-asr-through-llamacpp):
faster, but with no times, and the language detected but not said. They are listed with `kind: transcription` and
`capabilities: ["transcription"]` (`["transcription", "language"]` for `lfm3-audio-asr`), where Whisper's sets list `["transcription", "word_times", "language"]`, and load, pin and count against the memory budget as any model does (their GGUF,
their audio mmproj and an 8192-token KV cache). For them `json` and `text` are as Whisper's, and `verbose_json` is
OpenAI's shape without its optional `segments` and `words`, which a model with no times can't fill, and with
`language: null`:

```json
{"task": "transcribe", "language": null, "duration": 4.2, "text": "Hello there."}
```

What needs times or what they don't take is a 400 naming why, before the audio is decoded: `response_format` `srt` or
`vtt`, `timestamp_granularities`, `language` for the Qwen3-ASR sets (they detect it themselves, as
`fornax transcribe --language` is refused for them) and `prompt`. `lfm3-audio-asr` takes a `language`: its prompt names
the language spoken, a code (`de`) or a name (`German`) it knows, or `auto` for none, as in-process and
`fornax transcribe --language`; one it doesn't know is a 400 naming `language`, before anything loads. Its
`verbose_json` still says `language: null`: the model doesn't say what it heard.

### Stems

`POST /v1/audio/stems` splits a song into its stems with a [stems.cpp](/docs/guides/stem-separation/) model such as
HTDemucs. It takes its file the way `/v1/audio/transcriptions` does, multipart:

```bash
fornax server -m thepatch/htdemucs-GGUF:htdemucs-42M-v1.0-F32.gguf
curl http://127.0.0.1:54154/v1/audio/stems -F file=@song.wav -F model=thepatch/htdemucs-GGUF:htdemucs-42M-v1.0-F32.gguf
```

```json
{"model": "thepatch/htdemucs-GGUF:htdemucs-42M-v1.0-F32.gguf", "sample_rate": 44100, "channels": 2,
 "stems": {"drums": "UklGR...", "bass": "UklGR...", "other": "UklGR...", "vocals": "UklGR..."}}
```

Each stem is a base64 16-bit WAV of the song's sample rate and length, named as the model names it and in the model's
order: `drums`, `bass`, `other`, `vocals` for HTDemucs, then `guitar` and `piano` for `htdemucs_6s`. `sample_rate` is
the file's (the model runs at 44.1 kHz, and its stems come back at the file's rate) and `channels` is 2: the stems are
stereo, a mono file's with each side the same. Decode one with `base64 -d`, or in Python:

```python
import base64, requests
r = requests.post("http://127.0.0.1:54154/v1/audio/stems", files={"file": open("song.wav", "rb")},
                  data={"model": "thepatch/htdemucs-GGUF:htdemucs-42M-v1.0-F32.gguf"}).json()
for name, wav in r["stems"].items():
    open(f"song-{name}.wav", "wb").write(base64.b64decode(wav))
```

- `file` is a WAV at 8 to 384 kHz, of at most 15 minutes, and above 48 kHz of at most as many samples as 15 minutes
  at 48 kHz (the stems are made at the file's rate); a longer one is a 400 on `file` that names the limit, and is
  refused before the model loads, so split it (or resample it to 48 kHz) first. A file larger than the body limit
  (64 MB, `maxBodyBytes`; about 6 minutes of 44.1 kHz 16-bit stereo) is a 413.
- What separating takes beside the model, the song's copy for the engine and each stem twice (about 2.7 GB for 15
  minutes into four stereo stems), counts in the memory budget while it runs, as a model's load does: idle models are
  unloaded to make room (none with `--load explicit`), and one that doesn't fit is a 409 `insufficient_memory`, its
  model left loaded. Whisper's transcriptions count theirs the same way (about 1.2 GB for an hour of 48 kHz audio).
- `model` is a stems.cpp GGUF by `org/name:TAG` or path: one the server was started with (`-m`), or any with
  `--allow-downloads`. A request that names none gets the first one the server was started with; with none, the request
  must name one, as no stems model is downloaded by default. Any other kind of model is a `400` on `model`, as a stems
  model is on every other route.
- `response_format` is `wav`, the default and, for now, the only one: the server has no FLAC or MP3 encoder yet, and
  another value is a 400 on `response_format`. The field is there so that compressed formats can be added: once they
  are, they are the way to keep a reply small.

A reply is large: base64 is 4/3 of the bytes, and each stem is as large as the song as a WAV, so four stems of a
4-minute 44.1 kHz stereo song (about 42 MB as a WAV) come to about 226 MB. The server writes the stems out as it
encodes them, one at a time, and splits one song at a time (others wait with their bytes, which the
[buffering limit](#limits) counts); a client should read the reply as a stream if it can, rather than whole. As
it is sent before it is all made, a reply that fails partway (the server out of memory for a stem) can't become an
error status: the server closes the connection before the reply's end instead, so a client sees a broken reply, never
JSON cut short that looks whole. The
separation itself runs as [Stem separation](/docs/guides/stem-separation/) describes: one deterministic pass, with
HTDemucs' own overlap (`DemucsModel.Options` isn't taken by the route).

A request for a stems model that isn't loaded loads it, or is refused with `model_not_loaded` under
[`--load explicit`](#loading-only-when-told-to---load-explicit); one that doesn't fit is `insufficient_memory`, as for
any model. ONNX Runtime failing part-way through a detection (an allocation that failed, say) is a 503 `model_failed`,
its own words only in the server's log, and the next request loads the set again. `/v1/models/{id}/load`, `/pin` and `/unload` take a stems model too.

### Songs

`POST /v1/audio/songs` makes a song with one of the catalogue's [song models](/docs/guides/songs/): ACE-Step 1.5
(`ace-step-turbo`, `ace-step`, `ace-step-xl-turbo`, `ace-step-xl`) or YuE2 (`yue2`). OpenAI has no such route, so this
one is Fornax4j's own:

```bash
fornax pull ace-step
fornax server -m ace-step
curl http://127.0.0.1:54154/v1/audio/songs -H 'Content-Type: application/json' \
  -d '{"model": "ace-step", "prompt": "upbeat acoustic folk, guitar and fiddle, warm male vocal", "duration": 60, "seed": 42}'
```

```json
{"model": "ace-step", "response_format": "wav", "sample_rate": 48000, "channels": 2, "duration": 60.0, "seed": 42,
 "audio": "UklGR..."}
```

`audio` is the song as a base64 16-bit stereo WAV at 48 kHz, `duration` its length in seconds, and `seed` the one it
was made with: send it again, with the same request, for the same song (on the same machine and backend).

- `model` is a catalogue song set, by its name or alias: one the server was started with (`-m`), a downloaded one, or
  any with `--allow-downloads`. A request that names none gets the first one the server was started with; with none,
  the request must name one, as no song model is downloaded by default. A song model is a set of files, so a reference
  or path is a 400 on `model`, as any other kind of model is; a song model is refused on every other route.
- `prompt` (required) is the song's style: genre, mood, instruments, voice, at most 2048 characters. It is ACE-Step's
  caption and YuE2's style.
- `lyrics` are the words to sing, with section tags such as `[Verse]` and `[Chorus]`, at most 8192 characters. Leave
  them out and a set with a lyric LM (`ace-step`, `ace-step-xl`, `yue2`) writes its own; the turbo sets without one
  (`ace-step-turbo`, `ace-step-xl-turbo`) make an instrumental. `[Instrumental]` asks any set for one.
- `duration` is the length in whole seconds, 1 to 600 (acestep.cpp's own limit); 30 by default, as `fornax song`'s.
- `seed` is 0 to 4294967295 (yue2.cpp seeds its noise with 32 bits); random by default, and given back either way.
- `steps` is the diffusion steps, 1 to 100; by default the set's own (8 for ACE-Step's turbo DiT, yue2.cpp's for YuE2).
- `response_format` is `wav`, the default and, for now, the only one: the server has no FLAC or MP3 encoder yet, and
  another value is a 400 on `response_format`.

Each value past its bound is a 400 naming it, before any model loads; a request the engine itself refuses is a 400
too, with its reason, and one whose prompt and lyrics don't fit the set's language model's context has the code
`context_length_exceeded`, as a chat prompt too long has, and a message that names the limit:

```json
{"error": {"message": "the song fills the language model's context: ACE-Step's lyric LM has a context of 8192 tokens, shared by the prompt and lyrics, the plan it writes and the song's audio codes, up to 5 a second and 100 more (3100 for 600 seconds): shorten the lyrics or the prompt, or ask for a shorter song",
  "type": "invalid_request_error", "param": null, "code": "context_length_exceeded"}}
```

A set with a language model runs the prompt, the lyrics, what it writes from them and the song's own tokens through
that one context. ACE-Step's lyric LM (`ace-step`, `ace-step-xl`) has 8192 tokens: the prompt and lyrics, the plan it
writes (the song's caption as it reads it, its tempo, key and the like) and up to 5 audio codes a second of song and 100
more, 3100 for 600 seconds. YuE2's has 24,576: the style and lyrics, the score it writes (up to 4096 tokens) and 25
frames a second, 15,000 for 600 seconds. The sets without one (`ace-step-turbo`,
`ace-step-xl-turbo`) have no such limit. English lyrics within the bounds
above fit at any `duration`: ACE-Step's LM reads about 3 to 4 characters of English as a token, so 8192 characters are
about 2,500 tokens. Chinese, Japanese and Korean take about 0.5 to 0.65 tokens a character, and rare characters up to 3,
so long lyrics in those with a long song can fill ACE-Step's, whose room for the prompt and lyrics is about
8192 − (5 × `duration` + 100) tokens, less the plan's few hundred (the prompt counts about twice: the plan restates it). A client
can't count them exactly (that takes the LM's own tokenizer and template, and what the LM writes isn't known before it
runs), which is why `GET /v1/models` gives a song set no `context_length`; when refused, send shorter lyrics or a
shorter prompt, or ask for a shorter song. A song takes from seconds to minutes, by the
model, its length and the machine, and the request waits for it: the server never times out a reply, so give the
client a long timeout. One song is made and sent at a time; other song requests wait. YuE2's weights are CC BY-NC 4.0:
no commercial use of them or of what they make.

A request for a song model that isn't loaded loads it, or is refused with `model_not_loaded` under
[`--load explicit`](#loading-only-when-told-to---load-explicit); one that doesn't fit is `insufficient_memory`, as for
any model. ONNX Runtime failing part-way through a detection (an allocation that failed, say) is a 503 `model_failed`,
its own words only in the server's log, and the next request loads the set again. `/v1/models/{id}/load`, `/pin` and `/unload` take a song model too.

### Video

`POST /v1/videos` makes a clip, with sound, with one of the catalogue's [video sets](/docs/guides/video/), LTX-2.5
(`ltx-2.5-distilled`, `ltx-2.5-dev`). A clip takes minutes, longer than a request should be held open, so it is a job,
as OpenAI's own videos API has it: the POST answers at once with the job, which the client polls by its id until it is
`completed`, and then fetches its mp4.

```bash
fornax pull ltx-2.5-distilled
fornax server -m ltx-2.5-distilled --budget-gb 64
curl http://127.0.0.1:54154/v1/videos -H 'Content-Type: application/json' \
  -d '{"model": "ltx-2.5-distilled", "prompt": "a potter at a wheel, clay rising, warm light", "seed": 42}'
curl http://127.0.0.1:54154/v1/videos/video_3f2a...      # until "status" is "completed"
curl -o clip.mp4 http://127.0.0.1:54154/v1/videos/video_3f2a.../content
```

The job, from the POST and from `GET /v1/videos/{id}`:

```json
{"id": "video_3f2a9c0d41e7b5a86c1d0e2f", "object": "video", "model": "ltx-2.5-distilled",
 "status": "in_progress", "progress": 37, "phase": "generating", "step": 3, "steps": 8, "stage": 1, "stages": 2,
 "queue_position": 0, "created_at": 1796774400, "completed_at": null, "expires_at": null,
 "size": "1344x896", "draft_size": "672x448", "frames": 49, "fps": 24, "seconds": 2.0416666666666665, "seed": 42,
 "audio": true, "remaining_seconds": 141.2, "error": null}
```

- `status` is `queued`, `in_progress`, `completed` or `failed`. While queued, `queue_position` is its place in the line,
  from 1 (next); else 0.
- While in progress, `phase` is `loading` (the set downloading where the server may, loading, or waiting for a load
  another request started), `generating` or `encoding` (the mp4 being written), else `null`; `step` of `steps` counts
  within the `stage`, of
  `stages` (the distilled set's two-stage recipe drafts in stage 1 and refines in stage 2; dev has one); `progress` is
  the share of all the steps done, 0 to 100. `remaining_seconds`, Fornax4j's own, is about how long the clip will take
  from there: each stage's steps left at the clip's own pace in that stage once it has timed one, else at the pace the
  model kept in that stage in the server's earlier clips, with the decode and the mp4's encoding at the pace they kept
  in the model's earlier clips. It is `null` where there is nothing to go by yet (a stage the model hasn't run since the
  server started, or the encoding of its first clip), and once the job is done.
- `loading`, Fornax4j's own, is set while the `phase` is `loading` and the set's load has begun, else `null`: what the
  load unloaded to make room, and about how long it will take. So an app can say why the clip waits ("Making room:
  unloading qwen3-8b; loading takes about 20 s") rather than show a wait it can't explain:

  ```json
  "loading": {"model": "ltx-2.5-distilled", "expected_seconds": 21.4,
              "unloaded": [{"id": "qwen3-8b", "bytes": 9126805504, "reload_seconds": 6.2, "expected": null}]}
  ```

  `unloaded` lists the models unloaded for the load, least recently used first, each with the bytes it held of the
  memory budget and `reload_seconds`, how long it took to load last time, which loading it again takes; it is empty
  where there was room. It names only models the caller may know of, as an `insufficient_memory` error's `holders` do.
  `expected_seconds` is the median of the set's own last loads since the server started, else an estimate from its
  size (files not in the page cache take longer); `null` where there is nothing to go by. `expected` is `null`: a model
  unloaded loads again on its next use. Counts and times only: nothing of any request is kept.
- `size` is the clip's: the distilled set refines its draft at twice its size, so its clip is twice `draft_size`, the
  size asked for (each side rounded to a multiple of 32 first, halves up). `seconds` is `frames` / `fps`, and `seed` the
  one it is made with, picked where none was asked for, so that the same request with it makes the same clip.
- `created_at`, `completed_at` and `expires_at` are Unix seconds. A job is kept an hour after it is completed or
  failed, then deleted with its mp4.
- `error`, once failed, has the `code` and `message` the request would have been refused with: `model_not_loaded`,
  `insufficient_memory`, `model_failed`, `invalid_request` (a first or end frame that doesn't decode) or `server_error`.

The request's fields:

- `model` is a catalogue video set, by its name: one the server was started with (`-m`), a downloaded one, or any with
  `--allow-downloads`. A request that names none gets the first video set the server was started with.
- `prompt` (required), at most 4000 characters, as an image's.
- `size` is the draft's, `WIDTHxHEIGHT`, each side a multiple of 16 from 128 to 1536; 672x448 by default.
- `frames` is 8n + 1 (LTX's own rule) from 9 to 313, the longest clip Fornax4j has rendered, 49 by default; and
  width × height × frames is at most 1536 × 1536 × 49, since every frame is held whole before the mp4 is made, so a
  large size is a short clip (672x448 reaches 313 frames). `fps` is 1 to 60, 24 by default.
- `steps` and `cfg_scale` are the set's own by default (the distilled recipe's sigmas and a cfg of 1, which is all it
  takes; dev's 20 steps at 3).
- `seed` is 0 or more; random by default, and said in the job.
- `input_reference` is the first frame, a PNG, as base64 or a `data:image/png;base64,` URL, checked as an image to edit
  is (at most 50 MB and 16 megapixels); it is cropped about its centre to the clip's shape. Each side is at least 64,
  and the longer at most 2.4 times the other.
- `end_image` is the end frame, the clip's last, taken and checked as `input_reference` is, with a first frame or
  without. OpenAI's API has no end frame, so the name is Fornax4j's own. The same picture for both makes a loop.
- `audio` is `true` by default; `false` leaves the sound out of the mp4.

Everything is checked before the job is queued, each value past its bound a 400 naming it; the model (a 404 for one
that names nothing, a 400 for one of another kind, a 409 `model_not_loaded` under
[`--load explicit`](#loading-only-when-told-to---load-explicit)); and ffmpeg, which writes the mp4: without it on the
`PATH` (or where Homebrew puts it), a clip is a 400 with the code `ffmpeg_not_found`, and `GET /health` says `"video": false`,
so that a client can hide video before anyone asks.

`GET /v1/videos` lists every job, newest first (`{"object": "list", "data": [...], "has_more": false}`).
`GET /v1/videos/{id}/content` is the completed clip, `video/mp4` (a 409 `video_not_ready` before then; OpenAI's
`variant` may be `video`, the only one made). `DELETE /v1/videos/{id}` deletes the job and its mp4, and stops one being
made between the engine's steps, or while its set downloads (what was downloaded is kept for the set's next pull);
the next clip starts once its set is free. A client that hangs up doesn't stop its
job: it is made, and kept for the hour. A deleted or expired job is a 404 (`video_not_found`). Every key sees every job.

One clip is made at a time, in the order asked; 4 more may wait their turn, and a fifth is a 429 (`video_queue_full`,
with `Retry-After: 60`). The clips kept take at most 2 GB: past that a new one is a 429 (`video_storage_full`) whose
`Retry-After` is when the first kept one expires; deleting one makes room. So, too, past 100 jobs kept (queued, in
progress, completed or failed: one that failed at once has no mp4, yet is kept its hour), a new one is a 429
(`video_jobs_full`) whose `Retry-After` is when the first done expires. Jobs live in memory and go when the server
stops. Their mp4s are kept in a folder of the server's own in `--data-dir`'s `videos` folder, locked while it runs and
deleted when it stops, so servers sharing a data directory (the default one is shared) keep their own clips; a server
that didn't stop cleanly leaves its folder, which the next server to start deletes. An embedded server without a data
directory keeps its clips in a temporary directory, which on some systems is in memory (tmpfs): set a data directory
for real use.

A set is about 40 GB of weights, and a clip at the default size takes about 45 GB in all, which the budget must hold
beside what else the server serves: where the budget worked out from the machine (`budget` in `GET /health`) is less,
start the server with `--budget-gb` raised to fit it. A request for a set that isn't loaded loads it, as for any model; `/v1/models/{id}/load`, `/pin` and `/unload`
take a video set too (a pin also needs `--pin-cap-gb`, half the budget by default, raised to fit it). fornax-api's `VideoMaker` for a model on a server makes its clip through these routes
([video guide](/docs/guides/video/)).

### Detections

`POST /v1/detections` finds things in an image, with a catalogue detection set ([Detection](/docs/guides/detection/)).
There are two kinds:

- Grounding DINO (`grounding-dino-tiny`) finds what labels name. It takes any words, not a fixed list of classes, and
  scores each find.
- Florence-2 (`florence-2-base`) takes no labels. It finds the things in the image and names them itself (its `<OD>`
  task), with no score.

It takes JSON:

```bash
fornax pull grounding-dino-tiny
fornax server -m grounding-dino-tiny
curl http://127.0.0.1:54154/v1/detections -H 'Content-Type: application/json' -d '{
  "model": "grounding-dino-tiny",
  "image": "'"$(base64 -w0 aerial.jpg)"'",
  "labels": ["roof", "swimming pool", "solar panel"],
  "threshold": 0.3
}'
```

```json
{"model": "grounding-dino-tiny", "width": 1024, "height": 768,
 "detections": [{"label": "roof", "score": 0.71, "box": [112.4, 80.0, 530.9, 402.6]},
                {"label": "swimming pool", "score": 0.52, "box": [600.2, 410.7, 702.0, 488.3]}],
 "timings": {"waited_ms": 0.0, "loaded_ms": 1840.2, "elapsed_ms": 2391.5}}
```

Each detection is a `label` (one of those asked for), a `score` from 0 to 1, and a `box`, `[x0, y0, x1, y1]`: left,
top, right and bottom in the image's own pixels, as `width` and `height` give its size. They come best first, at most
`max_detections` of them. `timings` says where the call's time went, in milliseconds: `waited_ms` for the model (its
slot in use, or another call loading it), `loaded_ms` loading it for this call (0 when it was loaded already), and
`elapsed_ms` the whole call. The model runs once for each label, with the image prepared once, so three labels take
about three times one.

With Florence-2, leave `labels` out (or send `[]`):

```bash
fornax pull florence-2-base
fornax server -m florence-2-base
curl http://127.0.0.1:54154/v1/detections -H 'Content-Type: application/json' -d '{
  "model": "florence-2-base",
  "image": "'"$(base64 -w0 photo.jpg)"'"
}'
```

```json
{"model": "florence-2-base", "width": 1536, "height": 512,
 "detections": [{"label": "human face", "score": null, "box": [297.0, 79.0, 390.0, 181.0]},
                {"label": "man", "score": null, "box": [867.0, 26.0, 1363.0, 511.0]}],
 "timings": {"waited_ms": 0.2, "loaded_ms": 0.0, "elapsed_ms": 3241.9}}
```

Each `label` is Florence-2's own name for what it found. Its `score` is `null`: Florence-2 writes its boxes as text and
says nothing about how sure it is, so there is no number to give. The detections come in the order the model wrote
them, not best first, and a detection takes one to three seconds on eight CPU threads, as the model writes its answer a
token at a time.

- `image` is a PNG or JPEG, as base64 or a `data:` URL (`data:image/jpeg;base64,...`), of at most 50 MB and 16
  megapixels, as for [image edits](#image-edits); its size is read from its header and checked before anything
  decodes it. A JPEG that a camera stored turned (its EXIF orientation) is looked at upright, and its boxes are in the
  upright picture's pixels. WebP isn't taken yet: the JDK doesn't read it, so convert it first
  (`ffmpeg -i in.webp in.png`). As base64 is 4/3 of the bytes, an image of more than about 48 MB is over the body limit
  (64 MB, `maxBodyBytes`), a 413.
- `labels` are what to look for: up to 64 of them, each a word or a short phrase of at most 256 characters, not blank.
  Grounding DINO needs at least one; Florence-2 takes none. Grounding DINO's tokenizer reads a '.' as the end of a
  label, so a label with one in it is a 400 on `labels`, once the model is loaded.
- `threshold` (default 0.3) is the lowest score kept, `nms_iou` (default 0.5) how much two boxes of a label may overlap
  before the better is kept alone, each above 0 and at most 1; `max_detections` (default 100) is the most returned.
  Florence-2 gives no scores and merges no boxes, so it takes no `threshold` or `nms_iou`; `max_detections` keeps the
  first it wrote (by default, all of them).
- `model` is a catalogue detection set on disk: one the server was started with (`-m`), or any downloaded one. A
  request that names none gets the first one the server was started with; with none, the request must name one.

A request that breaks one of these is a 400 on its field, in the same words fornax-api's `Detector` uses in-process,
before any model is looked up; any other kind of model is a 400 on `model`. What the model can't use is a 400 on its
field too, before the model is loaded: no `labels` for Grounding DINO, and `labels`, `threshold` or `nms_iou` for
Florence-2. They are refused rather than ignored, so a request never seems to do something it doesn't:

```json
{"error": {"message": "labels aren't taken by Florence-2 base: it finds the things in an image and names them itself, so send none; to look for what labels name, use a model that takes them (Grounding DINO)",
           "type": "invalid_request_error", "param": "labels", "code": null}}
```

A request for a set that isn't loaded loads it, or is refused with `model_not_loaded` under
[`--load explicit`](#loading-only-when-told-to---load-explicit); one that doesn't fit is `insufficient_memory`, as for
any model. ONNX Runtime failing part-way through a detection (an allocation that failed, say) is a 503 `model_failed`,
its own words only in the server's log, and the next request loads the set again. `/v1/models/{id}/load`, `/pin` and `/unload` take a
detection set too. One image is decoded and looked through at a time; others wait with their bytes. In the model
budget a detection set counts its files and what ONNX Runtime and decoding a large image take besides, as measured on
the CPU: 719 MB and 3 GB for `grounding-dino-tiny`, and 1,038 MB and 4 GB for `florence-2-base`.

Detection runs on [ONNX Runtime](/docs/guides/onnx/), on the CPU, not on the engines the other routes use. The
`fornax` command carries ONNX Runtime's library for Linux and macOS; a server without it (on Windows, or an embedded
server without a `fornax-onnxruntime` jar) still starts and serves everything else. There, `GET /health` says
`"detection": false`, a detection set is listed with no `capabilities`, and a detection, or a load of a detection set,
is a 400 with the code `onnxruntime_unavailable`:

```json
{"error": {"message": "this server can't detect objects: detection runs on ONNX Runtime, whose library wasn't found where the server runs, or didn't load (the server's log says which). Give the server the fornax-onnxruntime natives jar for its platform, or name the library with -Dfornax.onnxruntime.lib",
           "type": "invalid_request_error", "param": "model", "code": "onnxruntime_unavailable"}}
```

The server's log says why, once: the library not found, and where it was looked for, or found and refused.
fornax-api's `Detector` for a model on a server asks this route ([fornax-api](/docs/guides/fornax-api/)).

## Models

A request's `model` is one of the `-m` models, or a [catalogue model](/docs/guides/models/#the-catalogue) that is
already downloaded (`fornax pull`), the embedding models `all-minilm-l6-v2`, `bge-small-en-v1.5`,
`nomic-embed-text-v1.5`, `qwen3-embedding-0.6b` and `bge-m3` among them
(`fornax pull bge-m3`), or a GGUF model already in the Hugging Face cache, by `org/name:TAG` reference
(`fornax pull org/name:Q4_K_M`, or any Hugging Face tool). So what is in the server's cache is what it serves, not only
what it was started with or asked to download: to keep a model from being served, remove it from the cache, or give
the server a cache of its own (`HF_HUB_CACHE`); a reference on a branch or tag (`@main`), whose file only the Hub can
name, is served only by `-m` or `--allow-downloads`. Any other is refused with a 404 (`model_not_found`, whose message says how to
allow it), so that a request naming a model can't quietly make the server download many gigabytes (a client can
still [download a model](#downloading-a-model) on purpose, unless `--no-download-route`). `--allow-downloads`
(`.allowDownloads(true)`) lets a request name anything Fornax4j loads: a catalogue alias, an `org/name[:TAG]` reference
or a path to a GGUF, downloaded the first time it's asked for. A model file is trusted as a native library is
([trusting a model file](/docs/guides/models/#trusting-a-model-file)), and a caller may load any GGUF in the cache:
with GGUFs there from repos you don't trust, or with `--allow-downloads` and callers you don't trust, run the server
with `FORNAX_ISOLATION=process`.

An alias in any case (`QWEN3-4B`) is the same model as its catalogue id (`qwen3-4b`), loaded once; an
`org/name:TAG` reference or a path is taken as given, as the Hub and the filesystem may care about its case.

A model is loaded on first use (unless [`--load explicit`](#loading-only-when-told-to---load-explicit)) and kept loaded in a [`ModelPool`](/docs/guides/model-pool/): within `--budget-gb` (models' file sizes, plus a llama.cpp chat model's KV cache for its context and slots), the least recently used are
unloaded to make room, and a model unused for `--idle-minutes` is unloaded. Every load keeps a free-memory floor (an
eighth of the machine's memory, or of a container's limit in one, and at least 16 GiB, but at most a quarter), within
the budget too (on a Mac, where what reads as free may read low while a model's file is mapped, only over it: a load
within the budget that would break the floor is let in, with a warning in the log; but while macOS says its memory is
under pressure, at warning or critical, every load is refused): idle models are unloaded to keep it
as they are to fit the budget. If the models in use still leave too
little of the budget, a model goes over it while the floor holds; otherwise the request gets a `409` with code `insufficient_memory`, whose
message says what the model needs, what is free and which models hold the rest, and whose `x-should-retry: false`
header keeps OpenAI's clients from sending it again by themselves: it goes through only once memory is freed. A `--budget-gb` over the machine's
memory less that floor (120 on a 121 GB machine, whose floor is 16 GB) is allowed, but the server logs a warning at
start: the floor refuses loads before the budget is full (on a Mac: a load within the budget may leave the machine
less than the floor free). A model answers one
request at a time; others wait for it, unless it has slots (below).

### What `GET /v1/models` lists

`GET /v1/models` lists every model a request may name here, each once, whether or not it is loaded: the `-m` models;
those loaded or loading; the catalogue's models that are downloaded, by alias; the embedding models and rerankers
known by name that are downloaded; models downloaded or loaded through the routes, by the name they were asked for;
and every other GGUF model in the server's Hugging Face cache, by the `org/name:file` reference `fornax pull`'s "Try
it" line gives (`unsloth/Qwen3-4B-GGUF:Qwen3-4B-Q4_K_M.gguf`), with its `kind` read from its header. So a model pulled
with `fornax pull org/name:TAG`, or fetched by `hf download` or another Hugging Face tool, is listed and served at once,
with no `-m` or restart, and stays listed once unloaded, as a catalogue model does.

From the cache, only a model a request can run by reference is listed. Left out are:

- a download still under way, and a split GGUF (`-00001-of-00003.gguf`) until every part is there, listed then once,
  by its first part;
- a vision or audio projector (`mmproj`), which loads only beside its model;
- a file a catalogue set uses, listed as that set, by its alias, once the whole set is downloaded;
- a file whose GGUF header can't be read;
- a file that is no model to run on its own: an encoder for another model (a text encoder image and video models
  use), an embedding model's encoder that sets no pooling type, an image, video or speech model's weights, or one
  whose header doesn't say what it is for;
- a file listed already by another name: the same file, loaded or asked for as `org/name:Q4_K_M`, is listed once,
  by that name.

Headers are read once per file and kept until the file changes, so listing a cache of many models again costs a walk
of its folders, not a read of every file.

### Load, unload and pin

A host (a desktop app, Studio in server mode) can load a model before the first request needs it, keep it loaded, and
free it again:

| Route | What it does |
|---|---|
| `POST /v1/models/{id}/load` | loads the model unless it is loaded; again is fine |
| `POST /v1/models/{id}/unload` | unloads it once the requests running on it have finished, and unpins it |
| `POST /v1/models/{id}/pin` | loads it unless it is loaded, and keeps it loaded until it is unpinned or unloaded |
| `DELETE /v1/models/{id}/pin` | unpins it: it stays loaded, and is unloaded as any other model is |

`{id}` is a model as `GET /v1/models` names it, an `org/name:TAG` reference included
(`POST /v1/models/someone/some-model-GGUF:Q4_K_M/load`). They need the server's key, as every `/v1` route does when
one is set, and take no body, but for a load's or pin's optional context size ([below](#context-size)). They work only on models already on disk and never download: a name that names nothing
here, or a model that isn't downloaded, is a 404 (`model_not_found`), except for an unpin or unload of a saved pin
(below). A reference on a branch or tag (`@main`) is
one too, as only the Hub can say which file it names now: name it without the revision, or at a commit.
A model on disk that no route here runs (a model the language engine refuses, a reranker with `--engine jitllm`) is
a 400 on `model`, as a request for it is: loading it would only hold memory.

A load reports `loading` and then `loaded` in `GET /v1/models` as a request's load does, and logs the same lines; the
route answers once it has loaded. A load or a pin makes room as a request's load does: idle models that aren't pinned
are unloaded for it, least recently used first, never one in use, and the server's log says which ("unloaded qwen3-4b
to make room for flux2-klein"), as they are to keep the machine's free-memory floor, which every load keeps. If it
still doesn't fit, it goes over the budget only while the floor holds; otherwise it is a `409` (`insufficient_memory`) whose message says what the model needs, what is
free and which models hold the rest, those in use and the pinned ones. Pinned models may take at most `--pin-cap-gb`
together (`.pinCapBytes(...)`; by default half the budget, and never more than all of it, which the server refuses at
start): a pin past that is a `409` too, naming the pinned models, and no unload makes room in the pin cap.

An unload never stops a reply under way: it waits for the model's running requests (a stream runs to its end), then
unloads it. A request that comes meanwhile waits for the unload, then loads the model again. Unloading a pinned model
unpins it; the server doesn't ask, so a UI that wants to (Studio: "qwen3-4b is pinned. Unload it anyway?") asks first.

Each answer is the model as `GET /v1/models` lists it, so a `200` and every error say `id` and `pinned`; an error has
them beside OpenAI's `error`. An `insufficient_memory` 409, from these routes or any request, also has its figures
there, so a client needn't read them from the message: `needed_bytes`, `budget_bytes` (the whole budget),
`available_bytes` (of the budget, or of the pin
cap for a pin refused by that) and the `holders`, largest first, each with its `id`, `resident_bytes`, `pinned` and
`in_use`. A pin refused for the pin cap has `pin_cap_bytes` too, the cap. Last comes `limit`, always there: what
refused it, `budget` or `pin_cap`. The code is `insufficient_memory` either way, and clients recognise a pin-cap
refusal by `limit` (unpinning a model makes room for it, unloading one doesn't), not by whether `pin_cap_bytes` is
there; a server from before `limit` gives `pin_cap_bytes` for the pin cap's refusals alone, which fornax-api reads
it by. Read a `limit` you don't know as `budget`. On a server with an [allowed-models file](#allowed-models) or a
plugin's [rules](/docs/guides/server-plugins/#rules-and-records), the memory error names only models the caller may
see: a holder its `GET /v1/models` leaves out isn't in `holders` or named in the message. The message is otherwise the
pool's, its reason and figures as they are, and every field beside it stays; the server-wide totals are left out only
for a caller that may not `observe` the server (below). With nothing hidden, the 409 is as below:

```json
{"error": {"message": "flux2-klein can't be pinned: it needs 7.6 GB, and 3.5 GB of the 12 GB pin cap is free: qwen3-4b (pinned, 8.5 GB) holds it. Unpin a model first, or raise the pin cap",
  "type": "invalid_request_error", "param": "model", "code": "insufficient_memory"},
 "id": "flux2-klein", "pinned": false, "needed_bytes": 8160437862, "available_bytes": 3758096384,
 "budget_bytes": 25769803776, "pin_cap_bytes": 12884901888,
 "holders": [{"id": "qwen3-4b", "resident_bytes": 9126805504, "pinned": true, "in_use": false}], "limit": "pin_cap"}
```

With an [access policy](/docs/guides/server-plugins/#rules-and-records), a caller it doesn't let `observe` the
server gets the 409 without `budget_bytes`, `available_bytes` and `pin_cap_bytes`, and with a message that quotes
none of them. It keeps only `id`, `pinned`, `needed_bytes`, `max_context_length`, the `holders` and `limit`, so a
field a later release adds is left out of it, and adds `visible_holders_bytes`, the sum of the `resident_bytes` of
the holders the 409 lists (all of them for `budget`, those in use included, so it isn't strictly what unloading them
would free; the pinned ones alone for `pin_cap`), so a client can still offer "the pinned models listed hold 8.5 GB".
The 409 lists only the holders the caller may see, so a hidden holder's size isn't in that sum either. The message
quotes that sum and names no model. A refused `observe` hides the server's memory
totals, not whether a load would fit: the estimate's `fits` and `pin_fits`, and the 409 itself, always say that. One
estimate asks up to 16 `context_length`s and gives each one's `memory_bytes` with them, so a single call narrows the
free memory and the pin cap's room to one size step.

fornax-api's `Fornax.load`, `unload`, `pin` and `unpin` call these routes when `fornax.server` names the server, and do
the same in-process otherwise ([fornax-api](/docs/guides/fornax-api/#loading-unloading-and-pinning)). Fornax4j Studio
connected to a server, in server mode or as a workspace in a Desk host, loads, unloads and pins through them, from its
Models window, every kind of model the server lists alike: chat, vision, embedding, image, song, speech, transcription,
stems and rerank (one loaded there that Studio doesn't run on a server yet, such as an embedding or speech model, is for
the server's other clients, such as the host's apps): it offers them when `GET /health` says how the server loads (`load`), as a server with these routes
does, and shows each refusal as the server's, under its name (fornax-api's own words about it, such as a reply it couldn't read, as fornax-api's, naming the server).

```sh
curl -X POST -H "Authorization: Bearer $KEY" http://127.0.0.1:54154/v1/models/qwen3-4b/pin
```

Pins outlast a restart. The server saves the pinned models in its data directory, as `pins.json`
(`{"pinned": ["qwen3-4b"]}`, each by its id, and `"context_lengths": {"qwen3-4b": 16384}` for those pinned with a
size, which they are pinned with again (with `--engine jitllm`, which takes no size, at the default, the size kept); a file without sizes, as older servers wrote, pins each at the default), after
every pin and unpin, and every unload of a pinned model. At
start, before the `-m` models load and before it listens, it pins each saved model again, as `POST /pin` would, with
either `--load`. The pins come first, so they win the budget: an `-m` model that doesn't fit beside them fails the
start, as it would with no room, and its message names the pinned models holding the memory.

A pin is saved with the `context_length` it asked for; a pin without one, of a model loaded with a size other than
the default, with that size; a model pinned again without one keeps the size saved with it. Any other pin is saved
without a size, and follows `--ctx` at the next start, a model loaded with a size equal to the default and then
pinned without one included: once loaded, nothing tells that size from the default. A load with a size of a pinned
model (one that failed, loaded anew with it) saves that size too. A pin that is refused saves nothing.

Pins are absolute, so the file says what you pinned, not only what is pinned now. A saved pin that can't be honoured
at start (the model isn't on disk, say on a disk not mounted yet or while it is downloaded again; its name names
nothing here; it doesn't fit the pin cap or the budget; or its load fails) is logged with the reason and kept, and the
server starts without it. Those `--allowed-models` or a plugin's rules refuse are kept too, and logged together in one
line that counts them and names the first ten, without their reasons. The next start that can pins it again. Meanwhile `GET /v1/models` lists it, if its model is
on disk, with `"pinned": true` and state `not_loaded`, and so does every model route's answer, errors included, and
a request's `model_not_loaded` 409 with `--load explicit`. A load
of it is a pin, so the pin is honoured as soon as it can be: `POST /load`, a request's load with `--load on-request`
(one it downloads first, with `--allow-downloads`, too), or an `-m` model at start pins it, through the same checks as `POST /pin` (the pin cap and the budget, nothing
unloaded to make room). If that pin fails, the load fails with it (a 409 that says why, or a start that fails for an
`-m` model), and the pin stays saved: unpin it to load the model unpinned. Only an unpin or an unload lets a saved pin go. For a saved
pin whose model isn't on disk, or isn't known, either one answers `200` instead of the `404` it gives any other such
name: the model's listing if there is one, else just its id, `"pinned": false` and state `not_loaded`. A
`pins.json` that can't be read is logged, and the server starts with nothing pinned; the next pin or unpin replaces
the file.

Each save writes a temporary file beside it and renames it into place, so a crash never leaves half a file. A save
that fails (a read-only or full disk) is logged as a warning, and the route still answers `200`: the pin holds until
the server stops, and the next pin or unpin saves the whole set again.

Models named by Hub reference outlast a restart too, by the name they were asked for. Every GGUF model in the cache
is listed and served by its `org/name:file` reference whether or not it was asked for
([below](#what-get-v1models-lists)), but a model downloaded with [`POST /download`](#downloading-a-model), or loaded
or pinned with `POST /load` or `/pin`, by another reference to the same file (`org/name:Q8_0`) is listed by that one
instead, and kept so across a restart: the server saves each such model in the same data
directory, as `requested.json` (`{"requested": ["org/name:Q8_0"]}`, each by its id as `GET /v1/models` lists it),
once its download has finished or its load has succeeded; a download that fails or is stopped, or a load that is
refused, saves nothing, and neither does a model given with `-m`, which is served whenever it is given. At start,
before the pins are restored and before it listens, the server serves each saved model again whose files are in the
model cache, with either `--load` and without `--allow-downloads`: listed as `not_loaded`, and loadable by
`POST /load` or `/pin` (or by a request, with `--load on-request`). An unload or an unpin doesn't remove a model from
the file: it is still on disk. Deleting its files does: the server has no route that deletes a model, so a start that
doesn't find a saved model's files drops it from the file, logs that it did, and doesn't list it, as a catalogue model
that isn't on disk isn't listed. Download it again to bring it back. A `requested.json` that can't be read is logged,
and the server starts without those models; the next one saved replaces the file. Saves are written as `pins.json`'s
are, and one that fails is logged as a warning, with the model served until the server stops.

The data directory is `--data-dir DIR`, by default `FORNAX_DATA_DIR` if set, else the shared server's: `data-dir` in
the machine's or the user's `shared-server.properties`, else `fornax/server` in the platform's place for an
application's data under the account's home: `~/Library/Application Support` on macOS, `~\AppData\Local` on Windows,
and `~/.local/share` on Linux (never moved by `XDG_DATA_HOME` or `LOCALAPPDATA`). A server for the shared server's
data directory reads its models from the shared server's `model-cache` (by default `~/.cache/huggingface`), never
from `HF_HOME`, `HF_HUB_CACHE` or `XDG_CACHE_HOME`, and says at start which of those it ignored. `FORNAX_DATA_DIR`
names a server of its own for that environment, which keeps its caller's cache. See [shared server
config](/docs/guides/shared-server-config/). In Java, `.dataDir(path)` sets
it; without one (the builder's default) nothing is saved, and pins, and models named by reference, last until the
server stops.

### Context size

A language model's KV cache grows with its context, so the context it is loaded with is much of what it takes of the
budget. A load or a pin of a chat model may say the context it wants, each slot's, in its body; without one it is
loaded as `context_length` in `GET /v1/models` says:

```sh
curl -X POST -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" \
     -d '{"context_length": 16384}' http://127.0.0.1:54154/v1/models/qwen3-4b/load
```

The answer, as every model route's, is the model as listed, its `context_length` the size it now has. A size counts
its KV cache in what the load takes, as a load without one counts the default's, so it is held to the budget as any load is. `context_length` is
a whole number of 1 or more; any other is a `400` on `context_length`. One past the model's trained window is a `400`
too, `context_too_large`, with `max_context_length` beside the error; one for a model a size means nothing to (an
embedding model, a reranker, an image, speech, transcription, stems or song model), and any with `--engine jitllm`,
whose KV cache can't be sized ahead of a load to hold it to the budget, is a `400`, `context_length_unsupported`. A size that doesn't fit is the `insufficient_memory` 409, with `budget_bytes` (the
budget it was refused within) and the model's `max_context_length` beside its figures, so a client can offer a smaller
one. A model loaded (or loading) with another size is a `409`, `context_mismatch`, with the `context_length` it has,
and it is kept as it is: unload it first, then load it with the new size. A model that [failed](/docs/troubleshooting/#a-computation-in-this-model-failed) has no size
to keep: a load with one loads it anew with that size. Of two loads under way at once asking for
different sizes, or a load with a size while one without (a request's, say) is loading the model with another, the
second is that `409` too, as it would be once the first had loaded. The same size again, or a load without one,
answers the model as it is.

A server from before context sizes ignores the body: it loads the model at its `--ctx` and answers `200`, the size
dropped without a word. So a client checks first that `GET /health` says `"context_sizes": true`, and offers a size
only then; fornax-api does, and refuses a sized load, pin or estimate against a server that doesn't say it
([`UnsupportedByServerException`](/docs/guides/fornax-api/#loading-unloading-and-pinning)) rather than send it.

Before a load or pin, a client can ask what each size would take:

```sh
curl -H "Authorization: Bearer $KEY" \
     'http://127.0.0.1:54154/v1/models/qwen3-4b/estimate?context_length=8192&context_length=32768&context_length=65536'
```

```json
[{"context_length": 8192, "memory_bytes": 3833856000, "fits": true, "budget_bytes": 25769803776,
  "available_bytes": 5368709120, "pin_fits": false, "pin_reason": "pin_cap_exceeded",
  "pin_cap_bytes": 12884901888, "pinned_bytes": 9126805504},
 {"context_length": 32768, "memory_bytes": 7054548992, "fits": false, "budget_bytes": 25769803776,
  "available_bytes": 5368709120, "reason": "insufficient_memory", "pin_fits": false,
  "pin_reason": "pin_cap_exceeded", "pin_cap_bytes": 12884901888, "pinned_bytes": 9126805504},
 {"context_length": 65536, "memory_bytes": 10275241984, "fits": false, "budget_bytes": 25769803776,
  "available_bytes": 5368709120, "reason": "context_too_large", "pin_fits": false,
  "pin_reason": "context_too_large", "pin_cap_bytes": 12884901888, "pinned_bytes": 9126805504}]
```

One entry for each `context_length` asked, in order: at least one, at most 16, each a whole number of 1 or more, or the
route is a `400` on `context_length`. `memory_bytes` is what a load with that size takes of the budget, worked out as
the load itself works it out, without loading anything; `-1` for a size past the window so large that it can't be
sized at all. `budget_bytes` is the whole budget and `available_bytes` what
is free of it now, as an `insufficient_memory` 409 names them: the idle models that aren't pinned counted as free, as
a load unloads them to make room, and the model's own memory too if it is loaded (as it would be unloaded before a
load with another size). `fits` says whether a load would be let in now: past the window it isn't, else as a load is
held (`memory_bytes` within `available_bytes`, or over the budget with the free-memory floor kept, and never while macOS
says its memory is under pressure). `reason` says why one doesn't fit: `context_too_large` (past `max_context_length`)
or `insufficient_memory`.

`pin_fits` says the same for a pin, by the pin's own check: a load that fits, and `memory_bytes` beside
`pinned_bytes` (what the other pinned models hold) within `pin_cap_bytes` (the pin cap, `--pin-cap-gb`), the model's
own pin counted as free if it is pinned. So a size may fit for a load and not for a pin, as 8192 tokens don't above,
beside an 8.5 GB pinned model. `pin_reason` says why a pin wouldn't be let in, as the pin checks, in this order:
`context_too_large`, `pin_cap_exceeded` (its refusal is the `insufficient_memory` 409 with `pin_cap_bytes`), then
`insufficient_memory`. One that takes no size is a `400`, as for a load. Nothing is loaded, unloaded or
downloaded.

Each entry also says how it was sized, and what the model's download would take of the disk, so that an app can ask,
before it offers a model, whether this computer can run it and has room for it:

```json
{"context_length": 8192, "memory_bytes": 5465345884, "fits": true, "budget_bytes": 25769803776,
 "available_bytes": 17179869184, "pin_fits": true, "pin_cap_bytes": 12884901888, "pinned_bytes": 0,
 "sized": "measured", "download_bytes": 2497281120, "disk_free_bytes": 214748364800, "disk_fits": true}
```

`sized` is `files` for a model on disk, sized from its files as above. A [catalogue](/docs/models/) language model
that isn't downloaded yet is answered too, sized from the catalogue: by the largest peak memory
[measured](/docs/catalogue-benchmarks/) for it (`measured`), else by 1.2 times its download (`estimated`), and weighed
against the budget and the pin cap as a model on disk is. That figure is the whole process's peak running the model,
so it is more than a load of it is held to, never less, and it doesn't grow with the context: it covers up to 10,240
tokens over all the model's slots (`context_length` times `--parallel`), the longer of the measurements' contexts,
which the default 8192 is within. A size past that can't be sized before the download, and is answered as one too
large to size: `memory_bytes` `-1`, `fits` and `pin_fits` `false`, `context_too_large`. Once the model is downloaded,
each size is sized from its files. The Hub isn't asked: the figures, and the files an access policy decides the
estimate on (those a download would fetch, at the commit and hash the catalogue pins), come with the server. A model
not on disk that the catalogue doesn't have (a Hub reference not downloaded) is a `404`, as for a load.

`download_bytes` is what downloading the model still takes: the catalogue's size of each of its files not in the
model cache or a model folder, less what an interrupted download of it left, which a download resumes; `0` for a model
on disk. `disk_free_bytes` is what is free on the disk the model cache is on, and `disk_fits` says whether a
[download](#downloading-a-model) would find room there now, by the download's own check: `download_bytes` within the
free bytes, with the server's reserve (1 GB) kept. It is always `true` for a model on disk. Where the cache's disk
can't link a file into its snapshot, a download also copies it there; `disk_fits` doesn't count that copy, and the
download itself still refuses for it. These are the same for every size of one answer.

With an [access policy](/docs/guides/server-plugins/#rules-and-records), a caller it doesn't let `observe` the
server gets each size without the server-wide totals, `budget_bytes`, `available_bytes`, `pin_cap_bytes`,
`pinned_bytes` and `disk_free_bytes`, which tell how much the server's other callers hold: `context_length`,
`memory_bytes`, `fits` and `pin_fits`, with their reasons, `sized`, `download_bytes` and `disk_fits` stay.

### Downloading a model

`POST /v1/models/{id}/download` downloads a model to the server's model cache in the background, and doesn't load it,
so that a client (an app that embeds the server, or Fornax4j Studio connected to it) can offer to get a model without
anyone running `fornax pull` on the server's machine. It takes what `fornax pull` takes: a catalogue alias, an
`org/name:TAG` reference or `org/name@<commit>:TAG` (never a path or a URL), with the same file checks (the sha256 a
reference pins too). Like the other model routes, it takes no body and needs the server's key. It answers `202` with
the model as `GET /v1/models` lists it, downloading; a model on disk already is a `200`, and nothing is downloaded.
`--allow-downloads` isn't needed: the route is an explicit, keyed action, not a request quietly fetching the model it
names, and a model downloaded so is served after, as an `-m` model is, and after a restart too while its files are on
disk, if the server has a data directory ([below the pins](#load-unload-and-pin)). A catalogue model no
route here serves (a segmentation model), a reranker with `--engine jitllm`, a path or a URL is a `400`, and a name that names no model a
`404` (`model_not_found`), before anything is downloaded.

While it runs, the listing says how far it has got, so one poll of `GET /v1/models` shows every download:

```json
{"id": "qwen3-4b", "object": "model", "kind": "chat", "loaded": false,
 "state": {"status": "downloading", "progress": 0.42, "downloaded_bytes": 1063256064, "total_bytes": 2497281120},
 "resident_bytes": 0, "pinned": false, "capabilities": ["chat"]}
```

It has no `size_bytes` or `disk_bytes` until it is done: its files aren't all there to size.

The bytes count only the files still missing (a model partly downloaded resumes where it was), and are left out where
not known yet. Once it is done the model is `not_loaded`; one that failed says why in `state.error`, until its next
download or until the model is on disk some other way (the `202` itself says so for one that failed before the server answered):

```json
"state": {"status": "not_loaded", "error": {"code": "checksum_mismatch", "message": "..."}}
```

One model downloads once at a time: a second `POST` joins the download under way. Two download at once; more wait
their turn, listed as downloading from what is on disk already. Before it starts, the free disk is checked against what it will download
(less the reserve Fornax keeps free), and a model that doesn't fit is a `409`, with nothing downloaded:

```json
{"error": {"message": "qwen3-4b needs 2.3 GB more in hub, which has 1.1 GB free. Free some space, evict a model, or point HF_HUB_CACHE at a bigger disk.",
  "type": "invalid_request_error", "param": "model", "code": "insufficient_disk"}}
```

The Hub's refusals are its codes: a reference the Hub hasn't is a `404` (`model_not_found`); a gated repo the server's
token can't read, a rate limit, a hash that doesn't match, or a Hub that can't be reached is a `502`
(`hub_access_denied`, `hub_rate_limited`, `checksum_mismatch`, `hub_unreachable`, `hub_error`); a server that is
offline (`HF_HUB_OFFLINE`, or the shared server's `offline = true`) is a `503` (`hub_offline`); and a cache it can't write a `500` (`cache_not_writable`). A failure
after it started gives the same code in `state.error`. Messages never name the server's directories.

`DELETE /v1/models/{id}/download` stops the download and deletes its partial files (those a failed download left
too), and answers `200` with the model as listed after, whether or not one was under way (a path, which nothing
downloads to, is a `400`).

A host that manages models another way starts the server with `--no-download-route` (`.downloadRoute(false)`): both
routes are then a `404` (`download_route_off`), and `/health` says `"downloads": false` (else `true`), so a client
can hide its "get this model" before anyone asks. fornax-api's `Fornax.download` calls this route when `fornax.server`
names the server ([fornax-api guide](/docs/guides/fornax-api/#downloading-a-model)). A catalogue set of several files
(an image model's diffusion model, VAE and text encoder; ACE-Step with its LM) is one download by its id: every part
not on disk yet, the listing's bytes the whole set's. Fornax4j Studio connected to the server offers the catalogue's
sets of every kind the server serves from its Get models (chat, vision, embedding, rerank, image, song, speech and
transcription, Qwen3-ASR's, the embedding sets `all-minilm-l6-v2`, `bge-small-en-v1.5`, `nomic-embed-text-v1.5`,
`qwen3-embedding-0.6b` and `bge-m3` and the reranker `qwen3-reranker-0.6b` among them; not video yet, which
Studio makes on its own computer), and gets them through this route by their ids, with its progress, cancel and
refusals as for a chat model.

```sh
curl -X POST -H "Authorization: Bearer $KEY" http://127.0.0.1:54154/v1/models/qwen3-4b/download
```

### Importing a model file

`POST /v1/models/{id}/import` puts a model file that is already on the server's machine (one an app ships, say) into
the server's model cache, so that the server, `fornax` and other apps find it without downloading it. It doesn't load
it. `{id}` is a catalogue id (`all-minilm-l6-v2`) or a pinned reference to one of a catalogue model's files
(`org/name@<commit>:<file>`); the body names the file and whether to pin the model after:

```json
{"path": "/opt/some-app/models/all-MiniLM-L6-v2.Q8_0.gguf", "pin": false}
```

The server reads that file, and only places it as the bytes Fornax4j's own catalogue pins for the model's file: the
repo, the commit and the sha256 come from the catalogue, never from the caller. The file is written into
`blobs/<sha256>.incomplete` and hashed as it goes, and moved into place only when the hash matches; bytes with another
sha256 are a `400` (`checksum_mismatch`, on `path`), with nothing left of them in the cache. Where the cache's file
system can clone a file (a reflink on Btrfs or XFS, `clonefile` on APFS), the blob is a clone of it, which takes no room
until either is changed, and is hashed all the same; elsewhere it is copied. It is never a hard link: the blob would
share the app's file's owner and permissions, and the app's file may be read-only, signed, or on another volume. Importing
takes the same locks as a download of the same file, so an import and a download (or two imports) never write
it twice.

The path must be absolute and name a regular file (a link to one is followed): a relative path, a folder or nothing
there is a `400` (`invalid_path`, on `path`), and nothing is read. A name the catalogue doesn't pin (a reference by tag,
or to a file of a repo the catalogue doesn't have) is a `400` (`model_not_importable`). A folder in the cache below its
root (the repo's folder, `blobs`, `snapshots` or the snapshot's folder) that is a link is a `500`
(`cache_not_writable`), and nothing is placed through it; the cache's root may be a link. The disk's refusal is a `409`
(`insufficient_disk`) as for a download, counted only where the file has to be copied.

It answers `200`, once the file is placed, found or refused, with the model as `GET /v1/models` lists it and what
the import found:

```json
{"id": "all-minilm-l6-v2", "object": "model", "kind": "embedding", "loaded": false,
 "state": {"status": "not_loaded"}, "pinned": false, "capabilities": ["embedding"],
 "import": {"outcome": "written", "message": "all-MiniLM-L6-v2.Q8_0.gguf placed as leliuga/all-MiniLM-L6-v2-GGUF all-MiniLM-L6-v2.Q8_0.gguf"}}
```

| `outcome` | What it means |
|---|---|
| `written` | The file was placed, cloned or copied, and linked in the snapshot as a download links it. |
| `present` | The cache has the file's bytes already. Nothing is read or written: the check is a few stats, so an app can import at every start. |
| `wrong` | The snapshot's entry is there, but it is another blob, or a copy of another size. It is left as it is. |
| `other` | Something not of the cache's layout is in its place (a folder, a link outside `blobs`). It is left as it is. |

`wrong` and `other` change nothing: the message says what is there, and `fornax rm` then an import puts it right.
With `"pin": true` the model is pinned after, as [`POST /v1/models/{id}/pin`](#load-unload-and-pin) pins it, whatever
was found; a pin that doesn't fit is refused as that route refuses it, the import done all the same. While bytes are
placed, the listing has the model `downloading`, with how far, and a failure is its `state.error`, as a download's is.
`DELETE /v1/models/{id}/download` stops it then, as it stops a download: the import answers `409`
(`import_cancelled`), with nothing of it left in the cache.

The route is behind the server's key, and off with the download routes: with `--no-download-route` it is a `404`
(`download_route_off`). Where a plugin [decides access](/docs/guides/server-plugins/#rules-and-records), the import is decided as a download of the
model before the path is looked at, so a caller it refuses gets its `403` whether or not anything is at the path. fornax-api's `Fornax.importModel` calls it when `fornax.server` names the server
([fornax-api guide](/docs/guides/fornax-api/#importing-a-model-file)), and `fornax models import` when the shared
server runs ([CLI guide](/docs/guides/cli/#fornax-models-import)).

```sh
curl -X POST -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" \
  -d '{"path": "/opt/some-app/models/all-MiniLM-L6-v2.Q8_0.gguf"}' \
  http://127.0.0.1:54154/v1/models/all-minilm-l6-v2/import
```

### Loading only when told to: `--load explicit`

By default (`--load on-request`) a request that names a model on disk but not loaded loads it, unloading idle models
to make room. A host that shares the machine with other work (a desktop app) can start the server with
`--load explicit` (`.loading(LocalRuntime.Loading.EXPLICIT)`) so that no client quietly loads a 20 GB model: only
`POST /v1/models/{id}/load` and `/pin` load one then, and the `-m` models still load at start. A request for a model
that isn't loaded, of any kind (chat, embeddings, reranking, images, image edits, speech, transcription, stems, songs,
video), is a `409` and loads nothing:

```json
{"error": {"message": "qwen3-4b is not loaded; load it first (it needs 2.5 GB). This server loads a model only when told to: POST /v1/models/{id}/load or /pin",
  "type": "invalid_request_error", "param": "model", "code": "model_not_loaded"},
 "id": "qwen3-4b", "pinned": false, "size_bytes": 2684354560}
```

`size_bytes` is what loading it takes of `--budget-gb` (the `resident_bytes` it will have), for a host weighing
whether to load it: the same as its `size_bytes` in `GET /v1/models`. Like `insufficient_memory`, the 409 has `x-should-retry: false`, so OpenAI's SDKs don't send it
again by themselves. A model loaded or pinned answers as ever. A request for a model that a `/load` or `/pin` is
loading waits for that load and runs on it, or, if the load fails, is refused. Once a model is unloaded (with
`/unload`, after `--idle-minutes`, to make room for another model's `/load` or `/pin` while it was idle and not
pinned, or after it failed), requests for it are refused again until it is loaded: pin the models a client needs.

Nothing is downloaded for a request either, `--allow-downloads` or not: a model not on disk is a 404 that says to
download it (`fornax pull`) and then load it. With `--load explicit`, `--allow-downloads` only lets requests and the
model routes name any model on disk (an `org/name:TAG` reference, a path), not just the `-m` ones and catalogue models.
`GET /health` says which way the server loads (`"load": "explicit"`).

### Many clients at once: `--parallel`

`--parallel N` (`.parallel(N)`) loads each language model with N
[slots](/docs/guides/language-models/#many-requests-at-once-slots): it answers N chat requests at once, decoding them
together in one batch (continuous batching, as llama-server's `-np` does), and more wait for a free slot. Each slot has
its own context (`--ctx` tokens, or a load's `context_length`), so the context takes N times the memory, and `--budget-gb` counts it (the KV cache's size, from
the model's header, besides its files). A client that hangs up, or whose deadline passes, stops only its own request.
A streaming client that reads more slowly than the model generates is never waited for, which would hold up every
slot: once it falls a whole buffer behind (1024 pieces), its request stops with an error event
([overflow](/docs/guides/threading/#streaming)).
Each slot keeps the start of its last chat's prompt, so a conversation's next turn or a tool call's second round
reads only what is new ([how](/docs/guides/language-models/#a-prompt-that-starts-as-the-last-one-did)); a model
without slots does the same with its one. A sliding-window model (gpt-oss, Gemma 2 to 4) does so with its window cache
as large as its context, about 1.6 GB more for gpt-oss-20b at 64K tokens, which the budget counts;
`--no-full-window-cache` gives it the window's size instead, and it reads every prompt whole. With one slot, a side
call that starts otherwise (a classifier, a title, a summary) makes the chat's next turn read its whole prompt again:
about 11 s instead of 0.3 to 0.6 s to the first token for gpt-oss-20b at 16K tokens. Send such a call as the chat's
messages with its instruction added at the end, so it keeps the chat's start
([more](/docs/guides/language-models/#a-prompt-that-starts-as-the-last-one-did)).
Vision models still answer one request at a time, since a model with slots takes no images yet. Under
`FORNAX_ISOLATION=process` ([isolation](/docs/guides/isolation/)) each model runs in a worker process of its own,
and one with slots batches there. The
[benchmarks](/docs/benchmarks/) show what it buys: tokens a second across clients, and their wait for the first token.

The `-m` models are downloaded first if need be (after the port is taken, so a port in use or a bad `--host` is said
before any download) and loaded before the server starts answering. The first chat model
answers a request that names none. A reference or path is loaded for stem separation when its GGUF header is
stems.cpp's (it has `stems.model`, as HTDemucs' has), for reranking when its header says it is a
reranker (its pooling type is rank, as Qwen3-Reranker's is), for embeddings when it says it is an embedding model (its
pooling type is mean, CLS or last token, as Qwen3-Embedding's and bge-m3's are), and for chat only when it is a
language model llama.cpp's chat path loads: its header has a tokenizer (`tokenizer.ggml.model`), and its architecture
is none of those known to be something else. A language model's header without a pooling type leaves it to the name:
one with "embed" in it is loaded for embeddings, any other for chat. An embedding or reranking model's encoder (`bert`,
`nomic-bert`, `jina-bert-v2`, `modern-bert` and the like) without one, as older conversions of MiniLM and BGE are, is
neither: llama.cpp pools nothing with it, so it is refused, saying so, and isn't listed; a conversion that sets its
pooling type runs. Only a header says a GGUF is a reranker, as
llama.cpp reranks by it alone; the name (its file or repository name, with "rerank" in it) says so only until a
reference is downloaded, as a name with "demucs" in it says a GGUF is for stem separation, and a reference not yet
downloaded is taken for chat by its name until its header is here to read.

A GGUF that is no model to run on its own is loaded for nothing, and isn't listed: a request that names it, a `-m` or
a load is refused, a `400` on `model` saying what it is. That is an encoder for another model (its architecture is
`t5encoder`, a text encoder that image and video models use, such as UMT5-XXL, or `clip`, a projector or an image
model's text encoder: "a text encoder that image and video models use (t5encoder), not a model to run on its own"); an
image or video model's weights (`flux`, `sd1`, `sdxl`, `sd3`, `lumina2`, `qwen_image`, `ltxv`, `wan` and the like),
which run only as part of their catalogue set, beside its text encoder and VAE; a text-to-speech model's language model
(`qwen3tts`, `zonos3`, `kokoro`, `tiny-voca` and the like, or a chat model's architecture whose model card tags say
`text-to-speech` and not chat, as Chatterbox's and Soprano's do, or one beside a projector that makes speech), which
speaks only with its projector, as a catalogue set; a speech-recognition model's language model (a chat model's
architecture beside a projector that only hears speech), which transcribes only as a catalogue set;
and a GGUF whose header has no tokenizer and names none of these, which Fornax4j can't tell, rather than take for chat.
This is read from the file each time, so a file downloaded before is listed by what it is now.

## Options

```text
fornax server [-m MODEL]... [options]
  -m, --model M        a model to load at start (repeat for more): an alias, org/name:TAG or a path
  --warm-up            once the -m models (and the saved pins) are loaded, run one small request on
                       each (a one-token chat, a second of silence transcribed, a short sentence
                       spoken, one image in one step) before serving, so the first client's request
                       doesn't pay the engine's first-run costs; logs each one's time. Songs, video,
                       image edits, stems and detectors get none
  --port N             default 54154
  --host ADDR          default 127.0.0.1 (this machine only); 0.0.0.0 for every interface, with an API key
  --api-key K          require Authorization: Bearer K (default FORNAX_API_KEY, if set)
  --keys FILE          take the named keys in FILE, made with fornax server keys add (default
                       FORNAX_KEYS_FILE, if set); with --api-key, either works
  --cors ORIGIN        let web pages from ORIGIN call it (repeat for more; * for any)
  --plugins FILE       load the plugins FILE lists, each jar pinned by its SHA-256, into this process,
                       sharing its models (default: plugins/plugins.properties in --data-dir, if it
                       is there); the file and its folders must be root's or the server's user's,
                       written by no one else; see the server guide's Plugins
  --require-plugin NAME[:POINT,...]
                       refuse to start unless the plugin NAME is loaded, starts, and is the one the
                       plugins file names for each POINT (caller, decision or record); repeat for more
  --allowed-models F   run only the models the file F lists: one to a line, each a model's id as
                       GET /v1/models lists it, or the SHA-256 of its main file (# for a comment);
                       others are refused (403) before anything loads; read once, at start; the file
                       and its folders must be root's or the server's user's, written by no one else
  --voice-plugin NAME  serve voice on this computer through the plugin NAME (one that listens and
                       speaks): GET /api/voice, and voice-only keys per user at /api/voice/keys,
                       beside /v1 and under its keys; see the server guide's Plugins
  --budget-gb N        memory for loaded models: their files and the KV caches of llama.cpp chat
                       models, Qwen3-ASR and LFM3-Audio (default: this machine's memory less the
                       free-memory floor, within what its GPU may hold; 24 where it can't be read)
  --pin-cap-gb N       the most of --budget-gb pinned models may take together (default half of it;
                       at most all of it)
  --load WHEN          on-request (default): a request naming a model not loaded loads it; explicit:
                       it is refused (409) and only POST /v1/models/ID/load or /pin load a model, so no
                       client quietly loads a large one (the -m models still load at start)
  --data-dir DIR       where the pinned models, and those downloaded or loaded by reference, are saved,
                       to come back at the next start (default FORNAX_DATA_DIR, if set, else the
                       shared server's: data-dir in the machine's or the user's
                       shared-server.properties, else ~/.local/share/fornax/server);
                       its videos folder keeps the video jobs' mp4s, a folder per server, deleted
                       when it stops (or at a later start, if it didn't stop cleanly). The shared
                       server's models are in its config's model-cache (default
                       ~/.cache/huggingface), never this command's HF_HOME or HF_HUB_CACHE
  --idle-minutes N     unload a model unused this long (default 15; 0 = never)
  --ctx N              context size for language and embedding models (default 8192; 0 = the model's own;
                       jitllm's embedding models: at most 2048)
  --parallel N         chat requests each language model answers at once, decoded together in one batch
                       (default 1); each gets its own --ctx, which --budget-gb counts. Vision models: 1
  --no-full-window-cache
                       give a sliding-window model (gpt-oss, Gemma 2 to 4) a window cache of the window's
                       size, not its context's: less memory (about 1.6 GB less for gpt-oss-20b at 64K
                       tokens), but each request reads its whole prompt again, where with the full cache
                       (the default) one that starts as the last did reads only the rest
  --engine E           what runs language and embedding models: llama.cpp (default) or jitllm, a Java
                       engine on the GPU through TornadoVM (needs TORNADOVM_HOME; no tools, JSON
                       schemas, images, --parallel or BERT embedding models such as bge-m3)
  --allow-downloads    let a request name any model, downloading it on first use (default: only the -m
                       models and models already downloaded: catalogue models, and GGUFs in the cache
                       by org/name:TAG); with --load explicit, any model on disk, as nothing is
                       downloaded then but the -m models
  --no-download-route  refuse POST /v1/models/ID/download (404): for a host that manages its models
                       another way
  --exit-on-stdin-eof  stop when stdin ends: for a program that starts the server with a pipe to its
                       stdin, which closes when that program ends, however it ends. A terminal,
                       /dev/null or a file as stdin is refused (Linux and macOS)
  --detach             start the server apart from this command, which waits until it serves, prints
                       its URL, then pid N, and exits: 0 serving, 3 one running already (naming it),
                       4 still starting after --wait, 1 it failed (the end of its log shown). The
                       server goes on after whatever started it ends: through the user unit or launchd
                       agent installed for this version line when no other option is given, else
                       systemd-run --user (Linux), else in a session of its own, SIGHUP ignored. Its
                       output is appended to server.log beside server.json (an installed unit's goes
                       where the unit says), set aside as server.log.1 past 10 MiB. Linux and macOS;
                       not with --exit-on-stdin-eof or --no-discovery
  --wait N             how long --detach waits for the server to serve, in seconds (default 120)
  --shutdown-seconds N how long stopping (Ctrl-C, a signal, --exit-on-stdin-eof, fornax server stop)
                       waits for a model's load or call under way before it exits anyway, naming the
                       model in the log (default 10)
  --progress-file F    write how far startup has got to F, replaced whole at each step, for a program
                       that shows a bar: {"schema":1,"done":D,"next":N}, 0 <= D <= N <= 1; D = N = 1
                       just before the URL is printed
  --no-discovery       don't write server.json in --data-dir, the file apps on this machine find the
                       server by (its URL and a token it takes as a key), and don't take the data
                       directory's lock: for a server run privately, such as a second one on purpose.
                       Without it, a second server for the same --data-dir exits with code 3, naming
                       the one running
```

`fornax server keys add|revoke|list` manages the keys file (see [API keys](#api-keys)).

A port in use stops `fornax server` at start (`can't listen on 127.0.0.1:54154 …; try another --port`), before any
model is downloaded or loaded. The server inside Fornax4j Studio's backend (`FORNAX_STUDIO_ENGINE=server`) also
listens on 54154, and when that is taken (by a `fornax server`, or a second Studio) it listens on a free port instead,
on 127.0.0.1 still: its log and Studio's `GET /api/placement` give the address. An app that embeds the server can do
the same: a busy port fails `FornaxServer.Builder.build()` with a `java.net.BindException`, leaving nothing running,
and `port(0)` then picks a free port, which `port()` and `url()` give.

### Run it as a child process: `--exit-on-stdin-eof`

An app that starts `fornax server` itself (a desktop app bundling it, say) wants it gone when the app goes. If the app
is killed (SIGKILL, a crash), its own clean-up never runs, and the server would be left holding its port and its
models. With `--exit-on-stdin-eof`, the server reads its stdin, ignoring whatever is written there, and when stdin
ends it logs `stdin closed: shutting down`, stops as Ctrl-C would (requests in flight are stopped and the models
unloaded) and exits with status 0. The app starts it with a pipe to its stdin, keeps that pipe open and writes nothing;
the operating system closes the pipe when the app ends, however it ends:

```text
fornax server -m qwen3-4b --port 0 --exit-on-stdin-eof   # the first line on stdout is the URL to use
```

Java's `ProcessBuilder` gives the child a pipe by default; so do Node's `spawn` (a socket, which works as well) and
Python's `subprocess.Popen(..., stdin=subprocess.PIPE)`. On Linux and macOS the server refuses to start with the flag
when its stdin can't do this: a terminal (which doesn't end when the app does), `/dev/null` (which ends at once) or a
file (which ends once read); leave the flag out to run it by hand. On Windows stdin isn't checked: the end of whatever
stdin is stops the server.

However it is stopped (stdin's end, Ctrl-C or a signal), the server waits at most `--shutdown-seconds` (10 by default)
for the models' loads and calls under way before it unloads them. A load stuck in native code can't be cancelled, so
when the time runs out the server logs which model it stopped waiting for (`stopped waiting after 10 s for qwen3-4b
(chat) to finish loading`) and exits anyway: the process's end frees the model's memory.

### Keep it running on its own: `--detach`

The opposite of a child process: a server that goes on after whatever started it ends, the terminal it was typed in
or the app that started it, for apps on the machine to share ([find the running
server](#find-the-running-server-serverjson)). With `--detach`, `fornax server` starts the server again apart from
itself, waits until it serves and its `server.json` names it, and exits. On stdout it prints the server's URL, the
line `fornax server` prints in the foreground, then its pid as `pid N`; everything else goes to stderr:

```text
$ fornax server --detach
[fornax] serving at http://127.0.0.1:54154/v1 (pid 41234), detached; its log is /home/me/.local/share/fornax/server/hosts/box/server.log; kill 41234 stops it
http://127.0.0.1:54154/v1
pid 41234
```

A script takes the first line as the URL, as from a server in the foreground, and the second's number as the pid. The
exit code says what happened:

- **0:** it serves, at that URL, as that pid.
- **3:** a server is running for the data directory already: `a Fornax4j server is already running at
  http://127.0.0.1:54154 (pid 40001)`. Nothing is started. It is the code a server in the foreground exits with for
  the same reason. A server holding the data directory's lock that hasn't proved itself (one running too busy to
  answer at once, its `server.json` naming a live process, or one still starting, with no `server.json` yet) is
  waited for, up to `--wait`, and named once it answers; if it doesn't, the message says it is busy, or starting.
  If it lets go of the lock without serving, a server is started, with what is left of the same `--wait`.
- **4:** it is still starting when the wait ends (`--wait N` seconds, 120 by default; downloading an `-m` model, say).
  It is left to go on: the message names its pid, or its unit, its log and how to stop it, and `server.json` names it
  once it serves.
- **1:** it exited before serving. The message gives its exit code and the last lines of its log, with its reason.
- **2:** a usage mistake, as for any command: `--detach` with `--exit-on-stdin-eof` or `--no-discovery`, a `--wait`
  that isn't a whole number of seconds, 1 or more, or `--wait` without `--detach`.

How the server leaves the process that started it depends on what the machine has. `--detach` takes the first of
these routes, and waits, exits and fails the same way on each:

1. **The service installed for this version line.** On Linux, the systemd user unit `fornax4j-<line>.service`
   (`fornax4j-0.4.service` for any 0.4.x), started with `systemctl --user start`; on macOS, the launchd agent
   `org.fornax4j.server-<line>`, started with `launchctl kickstart`. Only for a plain `fornax server --detach`: no
   option but `--wait` (and a `--data-dir` naming the default), the default data directory, and no `FORNAX_API_KEY` or
   `FORNAX_KEYS_FILE` in the environment. The unit runs the server as it was installed to, so none of the command's
   options or environment can reach it; given any, `--detach` passes the unit over for the next route, so a command
   means the same on a machine with the unit as on one without, and the data directory's lock still allows one server,
   whichever route started it. `--detach` expects the unit to run `fornax server` for the default data directory, as
   the installers install it, and takes the server it finds in `server.json` as the unit's when it runs in the unit's
   cgroup (on macOS, when it is the agent's pid). Its log is the unit's, where a failure's last lines come from:
   `journalctl --user -u fornax4j-0.4.service` on Linux, and on macOS the file of the agent's `StandardErrorPath`,
   where the server writes, else of its `StandardOutPath`. An agent's run that a signal ended, which launchd gives no
   exit code, fails at once, its message giving 128 and the signal's number as the code, as a shell says it.
   `systemctl --user stop fornax4j-0.4.service` stops it on Linux.
2. **`systemd-run --user`**, on Linux with systemd 250 or later and the user's systemd running (a desktop session has
   it): a transient unit, `fornax4j-<line>-<8 hex digits>.service`, the digits from the data directory's path, so the
   server runs in a cgroup of its own under the user's systemd rather than in its starter's, and closing the desktop
   app that started it doesn't stop it. The serving line names the unit. Its output is appended to `server.log`, as
   below. `systemctl --user stop <unit>` stops it, as `kill PID` does, and the unit is gone once the server stops,
   failed or not. A second `--detach` for the same data directory while the first is still starting waits for the
   same unit, then exits 3 naming its server, as when one runs already. The server gets this command's whole
   environment, passed by name alone, so that no value, the API key's included, is on a command line: the values
   reach the user's systemd over the user's own bus, and stay in the unit's settings, under `$XDG_RUNTIME_DIR`, which
   only the user can read. The variables of the user's systemd that this command hasn't (a desktop session's,
   imported into it) are unset for the unit, so the server's environment is the same as on the next route.
3. **A session of its own** everywhere else: macOS without the agent, and Linux without the user's systemd (a
   container, say) or with an older one. The server runs with SIGHUP ignored and stdin from `/dev/null`, so a closed
   terminal doesn't stop it. On Linux it stays in its starter's cgroup scope, so stopping a desktop app's scope
   (closing the app, on some desktops) stops the server too. `kill PID` stops it.

On the last two routes its stdout and stderr are appended to `server.log`, readable by its user alone, in this
machine's folder of the data directory, beside `server.json`. A `server.log` over 10 MiB when a detached server starts
is renamed to `server.log.1`, in place of the one there, and a new one begun: one old log is kept. It is kept as it is
while a server still starting for the data directory holds its lock, as that server writes to it. A `server.log` that
is a link, or isn't a file, is refused, as is this machine's folder of the data directory when others may write it, as
the server refuses it for `server.json`: the refusal gives the `chmod` that fixes it. The server stops as any does, on
every route: SIGTERM (`kill PID`).

`fornax server stop` stops it, whichever route started it: the server of the data directory `--data-dir` names, else
`FORNAX_DATA_DIR`'s, else the shared server's. It finds the server by its `server.json`, as apps do, and once the
server has proved it holds that file's token, asks it to stop itself with that token
([`POST /v1/shutdown`](#stop-it-post-v1shutdown)). A `server.json` whose server doesn't prove itself (a crashed
server's, its pid given to another process since) is said as not running, and nothing is sent. The server stops as at
Ctrl-C and exits 0, so a login service sees a clean exit. The command waits, up to `--wait N` seconds (30 by default),
until the server's `server.json` no longer names it and it no longer answers, and prints what it did. It exits 0 when
the server stopped or none was running, 1 when it wasn't stopped (one too busy to prove itself, one from before this
command, which answers 404 and is named with its version and pid to stop with `kill`, a refusal, or one still there
when the wait ended), saying why, and 2 for a usage mistake. Apps from fornax-api do the same with
`SharedServer.stop()`. With `--when-idle`, it asks the server to [stop once idle](#stop-it-once-idle), by
`--deadline M` minutes from now (60 by default), and waits for that and then `--wait`; a server from before that isn't
asked, and the command exits 1 saying so.

On those two routes it is started through the same `fornax` launcher, from the same working directory, with the same
options, so it picks its java, jars and JVM options (`FORNAX_JAVA`, `FORNAX_CLI_LIB`, `JAVA_OPTS`, `FORNAX_OPTS`) from
the same environment. But `JAVA_TOOL_OPTIONS`, `_JAVA_OPTIONS` and `JDK_JAVA_OPTIONS` aren't passed on, as their
options (a debugger's port, say) are for one JVM, nor, through `systemd-run`, the variables systemd sets for each
service itself (`INVOCATION_ID`, `NOTIFY_SOCKET` and the like). `--api-key` reaches it through its environment rather
than its command line, which other users may read. For the shared server's data directory the environment passed on
is the allowlist an app's start gives it, with the account's settings in place of this command's
([shared server config](/docs/guides/shared-server-config/)): its java is the one written into the launcher, not `FORNAX_JAVA`'s, and
`FORNAX_CLI_LIB`, `JAVA_OPTS` and `FORNAX_OPTS` don't reach it. A unit or agent installed for the first route runs
with its own environment, so the `library-path` of `shared-server.properties` reaches its server only if the unit
sets it itself: as `LD_LIBRARY_PATH` on Linux, and on macOS as `FORNAX_DYLD_LIBRARY_PATH`, which the launcher
exports as `DYLD_LIBRARY_PATH`. Its `driver-environment` reaches the server's workers, which the server gives it, but
the server's own process only if the unit sets those variables too; the server warns at start when its own differ.

A detached server must be found by its `server.json`, as nobody else is told its URL: it fails rather than serves
when it can't write it, or when its `--host` is one it writes none for (one but `127.0.0.1`, `::1` or `0.0.0.0`).
That failure is code 1, with the server's reason from its log. `--detach` is refused with `--no-discovery`, for the
same reason, and with `--exit-on-stdin-eof`, which stops the server when its starter goes. It is for Linux and macOS:
Windows refuses it, not yet available there.

### Show its startup: `--progress-file`

An app that starts the server has nothing to show until the URL is printed, which, with `-m` models to download and
load, can take minutes. With `--progress-file F`, the server writes how far its start has got to `F` after each step,
for the app to draw a bar from:

```json
{"schema": 1, "done": 0.42, "next": 0.97}
```

`done` is the fraction of the start finished, and `next` is where the step under way ends: a bar can fill to `done`
and creep towards `next` while it waits. `0 <= done <= next <= 1`, and neither goes down. Each report replaces the file
whole (it is written beside it, then renamed over it), so a reader never sees half of one, and the file holds nothing
else: no keys, no paths, nothing of the models.

The steps are the JVM's start, the server made (its keys read, its port bound), each `-m` catalogue model downloaded if
it isn't here, and each `-m` model loaded. Each is weighted by the seconds it is expected to take, measured: a load by
its files' size, a download by its size at a nominal 50 MB/s once the Hub says how big it is. While a download runs,
`done` follows its bytes, and while a language or embedding model loads, llama.cpp's own report of its load. The last
report, written just before the URL is printed, is `done = next = 1`. A start that fails leaves its last report there,
and the process exits with its message, as without the flag. The format is Embabel Worlds' own for its startup bar.

After the start, `GET /v1/models` says which models are loading, and how far ([above](#endpoints)).

### Warm the models up: `--warm-up`

Loading a model doesn't run it, so the first request to each pays the engine's first-run costs: the GPU's pipelines
built and its first buffers allocated. On Vulkan, Whisper large-v3-turbo's first partial took about 0.78 s, against
0.62 s once warm. With `--warm-up`, the server runs one small request on each `-m` model, and on each saved pin it
pinned again, before it prints its URL: a one-token chat, one text embedded, one document ranked, a second of silence
transcribed, `Hi.` spoken, or one image drawn in one step. It logs each one's time:

```text
[fornax] warmed up whisper-large-v3-turbo in 0.4s
```

Songs, video, image edits, stem separation and detectors get no warm-up, as their smallest request is no small one;
nor does a model the start unloaded again to make room for a later one (more `-m` models than the budget holds), which
a warm-up would load again; the log says so. A warm-up that fails stops the start, as a model that won't load does: a model that can't answer it
couldn't answer a client either. With `--progress-file`, the bar waits at the loads' end while the warm-ups run.
`FornaxServer.builder().warmUp(true)` does the same in-process. It is off by default, so the start takes no longer
than the loads.

### Find the running server: `server.json`

Several apps on one machine can share one server, and its models, rather than each starting its own and loading the
same models again. `fornax server` writes a discovery file, `server.json`, in a folder named for the machine
(`<host>`) in the `hosts` folder of its data directory (`--data-dir`) once it is listening, and an app that finds it
there joins that server:

| OS | Data directory | Discovery file |
|---|---|---|
| Linux and others | `~/.local/share/fornax/server` | `<data directory>/hosts/<host>/server.json` |
| macOS | `~/Library/Application Support/fornax/server` | `<data directory>/hosts/<host>/server.json` |
| Windows | `~\AppData\Local\fornax\server` | `<data directory>\hosts\<host>\server.json` |

That is the default: `data-dir` in the machine's or the user's `shared-server.properties` moves it, for every app
([shared server config](/docs/guides/shared-server-config/)), and `~` is the account's home,
never a caller's `HOME`, so a client finds it by the same rule whatever its environment. `FORNAX_DATA_DIR`, or
`--data-dir`, moves the whole folder for a server of its own, so a client honours `FORNAX_DATA_DIR` the same way. One
data directory means one shared server on each machine: a data directory that machines share (a home folder on NFS)
gives each machine its own, as a server only answers on its own machine's loopback address. Pins and the server's
other data stay in the data directory itself. `hosts` is the only folder there that isn't the server's own, so a
machine named for one of the server's folders, such as `videos` or `plugins`, or one a later version adds, still gets
a folder of its own.

`<host>` is the machine's host name as `gethostname()` gives it (Node's `os.hostname()`, Python's
`socket.gethostname()`; never a DNS lookup). On Windows that is the Win32 function
`GetComputerNameExW(ComputerNamePhysicalDnsHostname)`, read in UTF-16 (not `hostname.exe`, which prints in the
console's code page). It's normalised so every language gets the same folder in `hosts`:

1. strip leading and trailing ASCII whitespace, exactly U+0009 to U+000D and U+0020 and nothing else (JavaScript's
   `trim()` and Python's `str.strip()` each strip more, and differently);
2. keep the first label, before the first `.` (macOS changes the rest with the network);
3. lowercase the ASCII letters;
4. replace each code point outside `[a-z0-9-]` with one `-`;
5. if nothing is left, use `localhost`.

`Studio-Mac-mini.local` is `studio-mac-mini`, `Café-Box.lan` is `caf--box`, and `\u3000ws` (an ideographic space,
not stripped) is `-ws`. In Java, `ServerDiscovery.hostName()` and `normalizeHost(name)` do this; the test vectors are in
fornax-api's `ServerDiscoveryTest`.

```json
{
  "format": 1,
  "url": "http://127.0.0.1:54154",
  "port": 54154,
  "pid": 41237,
  "version": "0.4.14",
  "token": "kM3v...43 characters, base64url, no padding",
  "started": "2026-12-18T05:12:09Z",
  "pidStarted": "2026-12-18T05:12:07.412Z"
}
```

- `url` is what a client calls (add `/v1` for an OpenAI client). Its host is always `127.0.0.1` or `[::1]`, and
  `port` is the port actually bound, so `--port 0` works.
- `token` is fresh for each start: 32 random bytes. The server takes it as `Authorization: Bearer <token>` beside any
  `--api-key` or `--keys` (a server with neither takes every request anyway). It is never logged, and never in a URL;
  a request that used it is logged as `key=(discovery)`.
- `version` is the server's Fornax4j version.
- `pidStarted` is when the server's process started, as the operating system says it, in UTC to the millisecond. It is
  left out where the system won't say. It is information, not a check: the start time a reader computes later moves
  with the wall clock on Linux, and differs inside a pid namespace (Flatpak, Snap), so a client proves the server
  with the challenge below instead.
- Later versions only add fields: a client ignores the fields it doesn't know, and a field's meaning never changes
  within `"format": 1`.

How the server keeps it right:

1. At start it makes the machine's folder, and any missing folder above it (`hosts` included), 0700 on POSIX, and
   checks the path as a client will (see below). It never changes a folder that is there already, which may be shared
   on purpose. If the folder or one on the way could be changed by someone else, it doesn't start: it says why, gives
   the `chmod` for each of the user's folders that others may write (none when a folder on the way is someone else's,
   which no `chmod` of the user's fixes), and says that `--no-discovery` starts it anyway, rather than write a file no
   client would take. An older version made its default data directory under the user's umask, so with a umask of 002
   others in the user's group could change it: [install.sh](/docs/guides/cli/#installing-it), run to install or
   upgrade, fixes `fornax/server` and the `fornax` folder that holds it, when they are the user's own real folders and
   not setgid and others can't change the folder that holds `fornax`, and says what it changed, so that `chmod` is
   rarely needed. It never touches a `FORNAX_DATA_DIR` or `--data-dir`, the folders above `fornax`, such as
   `~/.local/share`, or anything inside `server`: the server makes `hosts` and each machine's folder 0700 itself.
2. It takes an exclusive lock on `server.lock` beside `server.json` and holds it until it exits. The operating
   system lets the lock go when the process dies, so a crash never leaves it held.
3. If the lock is taken, another server for this data directory is running or starting. The new one waits up to
   10 seconds for that server's `server.json`, then exits with code 3 and `a Fornax4j server is already running at
   <url> (pid <pid>)`, or `a Fornax4j server is starting: ...` if no file appeared in time, which also says what to
   do if none is (`--no-discovery`, or another data directory). Two apps that start a server at once therefore end up
   on the same one. A file system that refuses locks altogether (an NFS mount without its lock service) fails the start
   with a message that says so.
4. Once it is listening, it writes `server.json.tmp`, readable by its owner alone (0600, or an owner-only ACL on
   Windows), and renames it over `server.json`, so a reader never sees half a file. On Windows a reader that holds the
   file open without `FILE_SHARE_DELETE` blocks the rename for a moment, so it is tried again, for about a third of a
   second; a reader should still open, read and close it quickly.
5. On a clean exit it deletes `server.json`, but only if the file still names its own pid. The lock file stays.

A server that listens on every interface (`--host 0.0.0.0`) answers on 127.0.0.1 too, which its file names. One that
listens on another address only (`--host 192.168.1.5`, or another loopback address such as `127.0.0.2`) doesn't answer
where clients look, so it writes no file, takes no lock and says so in its log. `--no-discovery` turns all of this off, for a server that runs privately: a test, or a
second server on purpose.

A client reads the file only if it is the user's own: not a symbolic link (read without following links), owned by
the user the client runs as, and on POSIX not readable or writable by its group or others. Anything else is no server,
since in a data directory others can write to (a shared `FORNAX_DATA_DIR`) it could be a file another user put there,
naming their own server on loopback, which would then be sent this user's requests. On POSIX the folder it is in must
also be the user's and not writable by its group or others, and every folder and link on the way to it must be root's
or the user's and writable by no one else, except that a sticky folder such as `/tmp` may be passed through (OpenSSH's
`StrictModes` rule). Otherwise another user could swap in a file of their own between the client's checks and its read,
then put the real one back. A client gives up on a read that takes over 2 seconds (a FIFO in the file's place would
block it for good). A file that isn't
`"format": 1`, or whose `url` isn't `http` on `127.0.0.1` or `[::1]`, spelled exactly so, with its `port` given explicitly
and nothing after it, is no server either. A name, `localhost` included, is no server: a name is resolved again on each connection, so the
address the token went to could differ from the one checked, and a server only ever writes the literal. A `pidStarted`
that isn't a time is no server either.

The client then treats the file as stale (ignores it, without deleting it: the next server replaces it) unless both:

1. the `pid` is alive. A dead pid is stale at once, and nothing is called;
2. the process at `url` proves it holds the token, within 2 seconds, without being sent it. The client sends
   `GET <url>/health` with no `Authorization` and `X-Desk-Challenge: <nonce>.<mac>`, where `nonce` is 16 fresh random
   bytes and `mac` is `HMAC-SHA256(K, "fornax-challenge.v1." + nonce)`, both base64url without padding, and `K` is
   `SHA-256` of the token's UTF-8 bytes. The server is the file's only if the reply, whatever its status (a server with
   API keys answers 401, as no key was sent), has exactly one `X-Desk-Attestation` header equal to
   `base64url(HMAC-SHA256(K, "fornax-attest.v1." + nonce))`, compared in constant time. Not through a proxy.

Only then does the client send the token, as `Authorization: Bearer <token>`. A pid given to another process later, or
a port another program took, can't answer, so neither is ever sent the token; a server answers whether or not it has
keys, and the answer lets no one in. This is the same challenge a server with [API keys](#api-keys) answers for its
keys. A server waiting on another's lock checks its file the same way. In Java, fornax-api's `ServerDiscovery` does all
of this:

<!-- snippet: OpenAiServer#discover -->
```java
import org.fornax4j.api.ServerDiscovery;

ServerDiscovery.find().ifPresentOrElse(
        server -> System.out.println("joining " + server.openAiBase() + " (Fornax4j " + server.version() + ")"),
        () -> System.out.println("no server running: start one"));
```

To join the shared server, or start it when none runs, in one call, a Java app uses `SharedServer.connect()` or
`Fornax.shared()` ([Join the shared server](/docs/guides/fornax-api/#join-the-shared-server)).

`find()` looks in `FORNAX_DATA_DIR`, or the platform's folder above, for this machine; `find(dataDir)` in another, and `read(file)`
parses a file without the stale check. A server's token is `server.token().reveal()`, as a `Secret` that prints as
`[hidden]`. In-process, `FornaxServer.builder().discovery(true)` with a `dataDir` does what `fornax server` does; it
is off by default there, and a second server's `build()` throws an `AlreadyRunningException` naming the first.

`FornaxServer.builder()` has the same settings (`keysFile(Path)` for `--keys`), plus the hub to download with, a download progress listener, a
listener told which `-m` model loads next and how far it has got (`preloading`), a log line consumer, whether to warm the models up (`warmUp`), whether to write the discovery file (`discovery`, off by default), the largest request body (`maxBodyBytes`) and the most request body held at once
(`maxBufferedBytes`).

### Its version: `GET /v1/info`

`server.json` says a version, but whoever can write the file can write that. Once the server has proved it holds the
token, a client asks the server itself, sending the token (or a key) as every route needs, and decides whether to use
it:

```json
{"version": "0.4.14", "line": "0.4", "plugins": [{"name": "echo", "version": "1.2.3"}], "installed": "unknown",
 "installed_version": null}
```

`version` is the server's own, as `server.json` says it (`dev` for a build run from source outside its jar). `line` is
the versions it can be mixed with: `0.y` before 1.0, as a minor release may break what the one before did (`0.4.14` is
on `0.4`, `0.10.0` on `0.10`), the major version from 1.0 (`1.2.3` is on `1`); a `-SNAPSHOT` or other suffix doesn't
change it, and it is `null` for `dev`. In Java, fornax-api's `CompatibilityLine.of(version)` gives it by the same rule.
`plugins` is each [plugin](/docs/guides/server-plugins/)'s `name` and `version` (`null` where its jar doesn't say), `[]`
for none. `installed` is how the server was installed: `install.sh` for a `fornax server` run by the launcher that
install.sh's install record names ([#1189](https://github.com/liberation-data/fornax4j/issues/1189), `install.json`
in the account's `~/.local/share/fornax`), the package manager (`dnf` or `apt`) for one run by the launcher the
machine's record names (`/usr/share/fornax4j/install.json`, on Linux, which a package installed for all users writes;
[#1462](https://github.com/liberation-data/fornax4j/issues/1462)), else `unknown`, rather than a guess from where its
jars are. Installers to
come will add other values, so read one you don't know as `unknown`.

`installed_version` is the version a fresh start would run now: the version the install record gives for the launcher
`fornax server --detach` would be started with, found as fornax-api's `SharedServer.connect()` finds it with its
default options (`SharedServer.installed(options)`; [#1451](https://github.com/liberation-data/fornax4j/issues/1451)).
It is read at each
request, so when Fornax4j is updated while this server runs on, it says the new version while `version` still says the
running one. When it is set, differs from `version` and is in the client's own range of versions, a client can say
"X is installed, Y is running" and offer a restart ([F4J-001 Rule 4.4](/docs/sharing/#rule-4-4)); one outside the
range would only bring back a server the client refuses, or, for a client that passes over an older install for a
launcher of its own, the version running now. The server knows neither the client's range nor whether it passes
installs over, so a client on fornax-api compares with its own `SharedServer.installed(options)` instead. It is
`null` when nothing records a version (an install from before the record, or `FORNAX_SERVER_COMMAND`), when nothing
is installed, on Windows (where `connect` starts none yet), for a server embedded in an app (`FornaxServer.Builder.installedVersion` sets it), when what the record
says isn't a version, or when it couldn't be read, which never fails the request. A server from before it leaves the field out: read that as `null`.

The answer has no key, token or path in it. Like `/health` it takes `GET` and `HEAD`; another method is a `405`.

### Registered apps: `/v1/clients`

An app on the shared server registers its name and the range of Fornax4j versions it works with, so that an update
prompt can name the apps an update affects ([F4J-001 Rule 5.1](/docs/sharing/#rule-5-1);
[#1450](https://github.com/liberation-data/fornax4j/issues/1450)). An app on fornax-api does it by naming itself in its
options, `SharedServer.Options.builder().client(id, name)` ([fornax-api](/docs/guides/fornax-api/)); any other sends:

```http
POST /v1/clients
Authorization: Bearer <token>
Content-Type: application/json

{"id": "org.example.app", "name": "Example App", "versions": "[0.4.14,0.5)", "appVersion": "2.3.0"}
```

| Field | What it takes |
|---|---|
| `id` | the app's id, reverse-DNS (`org.example.app`): dot-separated ASCII letters, digits, `-` and `_`, at most 200 characters |
| `name` | its name as the person sees it, 1 to 100 characters, with no control characters |
| `versions` | the Fornax4j versions it works with, as fornax-api's `versions(...)` takes them: `*`, a line such as `0.4`, or an interval such as `[0.4.14,0.5)` |
| `appVersion` | optional: its own version, at most 64 characters |

It answers `200` with the entry, as the listing below has it. Registering again updates the app's own entry, and keeps
`registered` from the first time. A field that fails its check is a `400` naming it (`param`), and a new app once 256
are registered is a `409` (`too_many_clients`). Other fields are dropped.

`GET /v1/clients` lists the apps registered, in the order they first registered:

```json
{"clients": [{"id": "org.example.app", "name": "Example App", "versions": "[0.4.14,0.5)", "appVersion": "2.3.0",
  "registered": "2027-01-02T09:00:00Z", "lastSeen": "2027-01-02T09:41:00Z", "connected": true}]}
```

`appVersion` is `null` for an app that gave none. `lastSeen` is when the server last saw the app, within a minute: at its
registration, and at each request that names it. `connected` is whether that was in the last 5 minutes, by the
server's clock. The list has no work and no usage in it. Where an [access policy](/docs/guides/server-plugins/) doesn't
let the caller observe the server, the list is empty.

A request names its app in a header, `Fornax4j-Client: org.example.app`, which fornax-api's connection sends on every
request. It counts only when it is one registered id: the app is marked seen, and a plugin that records usage gets the
id as its record's `Event.client`. Any other value (an id not registered, anything else, the header sent twice) is
ignored, and never logged. The header is a label the app gives, not proof of which app sent the request: every app on
the shared server holds the same token.

The server keeps the registry in `clients.json`, format 1 as [F4J-001 §5](/docs/sharing/#5-the-client-registry) gives
it, in the account's Fornax4j folder beside the install record (`~/.local/share/fornax/clients.json`, on Linux and
macOS), or in its data directory where there is no such folder (Windows, for now). It writes the file whole, readable
by the account alone, at each registration, and saves `lastSeen` lazily, at most once a minute. Every server on the
account may share the file (a second one beside Studio's, say), so each save reads it again under `clients.json.lock`
and merges in what this server changed: no server writes over another's registrations. It waits for that lock 5 s at
most, so a wedged server holds up neither a registration nor a stop; the changes then wait in memory for the next
save. A file it can't read,
or one of a format it doesn't know, is logged, and the server starts with no apps registered; one of another format
(a newer Fornax4j's) is never written over. A server embedded in an app keeps the registry in memory unless
`FornaxServer.Builder.clientsFile` names a file.

Both routes take the key as every route does; `GET` takes `HEAD` too, and another method is a `405`.

### Stop it: `POST /v1/shutdown`

A server that wrote `server.json` stops when asked with the token in it:

```sh
curl -X POST -H "Authorization: Bearer $(jq -r .token server.json)" http://127.0.0.1:54154/v1/shutdown
```

It answers `202` with `{"status": "stopping"}`, then stops as at Ctrl-C: `server.json` deleted first, requests in
flight given a moment, plugins stopped, models unloaded (a load or call under way waited for up to
`--shutdown-seconds`), and `fornax server` exits 0. A server embedded in an app (`FornaxServer`) closes, and the app
goes on; `FornaxServer.Builder.shutdownTimeout` bounds its close as `--shutdown-seconds` does.

Only that token stops it, compared in constant time. The route is answered before the API keys, an
[identifier or access policy plugin](/docs/guides/server-plugins/) and the app's own routes, so none of them can let
anyone else in:

- an API key (`--api-key`) or a keys file's key (`--keys`) is refused, `403`, as it may be a caller on another
  machine, or another app's;
- on a server without keys, which takes every other request, every request without the token is refused: `401` with
  none, `403` with another;
- a server started with `--no-discovery` has no token, and refuses every request, `403`;
- a request from a web page (one with an `Origin`, an allowed one's too) is refused, `403`, and the Host check is the
  same as every route's. Another method than `POST` or `DELETE` ([below](#stop-it-once-idle)) is a `405`.

Its challenge is answered as on every route ([checking it's your server](#checking-its-your-server)). `fornax server
stop` and fornax-api's `SharedServer.stop()` send it for you. A server from before this route answers `404`: stop that
one with `kill PID`.

#### Stop it once idle

To restart the server without cutting anyone off, ask it to stop once nothing is under way, with a body:

```sh
curl -X POST -H "Authorization: Bearer $(jq -r .token server.json)" \
  -d '{"when": "idle", "deadline": "2027-01-02T03:00:00Z"}' http://127.0.0.1:54154/v1/shutdown
```

`when` is `now` (as with no body) or `idle`; `deadline`, for `idle` alone and optional, is an ISO-8601 time with its
offset, after now. It answers `202` with what it waits for:

```json
{"status": "stopping", "when": "idle", "deadline": "2027-01-02T03:00:00Z",
 "waiting_for": [{"kind": "chat", "model": "qwen3-4b", "started": "2027-01-02T02:41:07.118Z"}]}
```

From then on it takes no new work: a request that would start a call, a load or a pin, a download, an import or a
clip is refused, `503` with the code `server_stopping` (and `x-should-retry: false`). Reads go on answering: `/health`,
`/v1/info`, `/v1/models`, a clip's status, and so do unloads, unpins and cancels, which end work. It stops as `now`
does as soon as nothing is under way, or at the deadline, whatever is still running. Each entry of `waiting_for` has
the work's `kind` (`chat`, `embed`, `rerank`, `decide`, `image`, `image_edit`, `speech`, `transcription`, `stems`,
`song`, `detection`, `video`, `load`, `download`, `import`; read one you don't know as other work), its `model` (null
until the request has said it) and when it `started`. Work with no request waiting on it counts too: a download
running on, a clip queued or being made, a model loading at start, a [plugin](/docs/guides/server-plugins/)'s call,
the last timed from when the stop first saw it.

While it waits:

- `GET /health` carries `"stopping": {"when": "idle", "deadline": ..., "waiting_for": [...]}` (`when` is `now` once
  the stop has begun; `waiting_for` only for a caller that may observe the server, as it names other callers'
  models). It has no `stopping` when no stop has been asked for.
- A second `POST` with `{"when": "now"}`, or no body, hurries it: it stops at once. Another `{"when": "idle"}` keeps
  the earlier deadline.
- `DELETE /v1/shutdown` cancels the wait: it answers `200 {"status": "ok"}` and takes work again (`200` too when
  nothing was waiting; `409` with `server_stopping` once the stop has begun).

`DELETE` takes the same token as `POST`, and is refused in the same cases. A body that isn't JSON, has another field,
another `when`, or a deadline that doesn't parse or has passed is a `400`, and stops nothing. A server from before
this ignores the body and stops at once, so a client asks `GET /health` first and sends `"when": "idle"` only to one
that says `"stop_when_idle": true`: fornax-api's
[`SharedServer.stop(options, Stop.whenIdle(deadline))`](/docs/guides/fornax-api/#join-the-shared-server) and
`fornax server stop --when-idle` do. The token-holder alone stops the server, so this is for the apps of the user it
runs for: another machine's client, with an API key, can't ask it.

## Limits

So that one request can't take all the memory, or a model for days, a request beyond these is refused (400, or 413
for the body):

- the body: 64 MB (`maxBodyBytes`), with JSON nested at most 128 levels deep, and a multipart form of at most 100
  parts
- chat: images of up to 67 megapixels in all; 4 `stop` sequences of up to 256 characters each; the reply is at most
  the context (`--ctx`), less the prompt
- embeddings: 2048 inputs, each within the context
- rerank: a query of 32768 characters; 1000 documents, each within the context together with the query
- images: 4 megapixels each, 8 a request, 100 steps; a prompt of up to 4000 characters, as OpenAI's
- image edits: as images, and each file sent a PNG or JPEG of at most 50 MB and 16 megapixels, as many as the model
  takes (3 or 4); one edit is decoded and run at a time, others wait with just their bytes. An edit refused for its
  fields, its prompt, its model, its number of images, its mask, or a file's type, bytes or pixels (read from its
  header) is refused before it waits; a file whose header reads but whose image doesn't decode is refused only in its
  turn, as it is decoded then
- speech: 4096 characters
- transcription: a WAV at 8 to 384 kHz (the body limit is about 35 minutes of 16 kHz 16-bit mono). Decoded, a WAV
  is several times its size, so one is decoded at a time, while it is transcribed; others wait with just their bytes
- stems: a WAV at 8 to 384 kHz, of at most 15 minutes, and above 48 kHz as many samples as 15 minutes at 48 kHz (the
  body limit is about 6 minutes of 44.1 kHz 16-bit stereo). One song is decoded, separated and sent at a time; others
  wait with just their bytes
- songs: 600 seconds, 100 steps, 8192 characters of lyrics, 2048 characters of prompt; one song is made and sent at a
  time
- video: sides of 128 to 1536, 313 frames (and width × height × frames at most 1536 × 1536 × 49), 60 fps, 100 steps, a prompt of 4000 characters, a first and an end frame as an image edit's; one
  clip is made at a time and 4 more may wait (a fifth is a 429); the clips kept take at most 2 GB, and at most 100 jobs
  are kept, for an hour each

A request's body is read whole before it waits for its model, and kept until it is answered. So that many at once
can't fill the heap, the bodies held at once are limited to 256 MB in all (`maxBufferedBytes`, at least
`maxBodyBytes`): past that, a request is answered 503 (`server_busy`, with `Retry-After: 1`) rather than queued, and
the OpenAI clients retry it.

A request whose model [failed](/docs/troubleshooting/#a-computation-in-this-model-failed) while it computed is answered 503
with the code `model_failed`, and a header (`x-should-retry: false`) by which OpenAI's clients don't send it again by
themselves: the same request may make the model fail again. The model is freed, and the next request loads it anew. If
the GPU device was lost, the message says to restart the application (here, the server), and every request that needs a model loaded is answered
so, with that message, until it is. The message is one of two fixed sentences (fornax-api's
`ModelFailedException.FAILED` and `DEVICE_LOST`, which its client throws as a `ModelFailedException`, as in-process),
deliberately short: what failed, and where (a model's path, a worker's pid, the backend's own words), goes to the
server's log, not to the client.

A refused request's body (a 413, a 503, a 403) is read to its end first, up to 64 KB more of it, so that the client
gets the error rather than a reset connection. Past that, the error says `Connection: close`, and a client still
sending a large body may see the connection reset instead of the reply.

A client that sends its request slowly, a byte at a time, would hold a connection and a thread for as long as it
liked. `fornax server` gives a client 120 seconds to send its request, headers and body, and takes 512 connections at
once. These are the JDK HTTP server's own settings, which it reads once per JVM, so `FornaxServer` doesn't set them
for an application it runs in. To set them in yours, pass them to `java` (or set them before the first HTTP server is
made); for `fornax server`, a `-D` in `FORNAX_OPTS` overrides its values:

```text
java -Dsun.net.httpserver.maxReqTime=120 -Djdk.httpserver.maxConnections=512 ...
FORNAX_OPTS=-Dsun.net.httpserver.maxReqTime=600 fornax server -m qwen3-4b
```

Leave `sun.net.httpserver.maxRspTime` unset: its clock runs from the request's end to the reply's, so it would cut
off a long stream, or a request waiting for a model to load.

## Plugins

A plugin runs inside the server's process and uses the server's loaded models and memory budget, rather than a second
process that loads the same models again: a protocol or an endpoint added without forking the server. Nothing loads
unless the plugins file lists it, with its jar's SHA-256: `plugins/plugins.properties` in the data directory
(`--data-dir`), or the file `--plugins FILE` names. See [Server plugins](/docs/guides/server-plugins/).

## Who may call it

The server listens on 127.0.0.1 unless `--host` says otherwise, so only programs on the same machine can reach it.
That alone doesn't keep out the web pages open in your browser, which can send requests to 127.0.0.1 too. So:

- **On loopback, the `Host` must be the server's own** (`127.0.0.1:54154`, any other `127.x.y.z:54154`,
  `localhost:54154` or `[::1]:54154`). A
  page that rebinds its own domain name to 127.0.0.1 sends its own name, and is refused (403).
- **A request from a web page is refused** (403): browsers send an `Origin` with every cross-origin request.
  `--cors https://app.example` allows that origin, which then gets CORS headers, its preflight answered and the
  response readable (a refusal too, so a page can tell a missing API key). `--cors '*'` allows any origin.
- **`--keys FILE`** or **`--api-key`** makes every request need `Authorization: Bearer <key>` (401 otherwise), which
  is what the OpenAI clients send as their `api_key`. Set one before listening on another address: the `Host` check
  is off then, as other machines reach it by other names. See [API keys](#api-keys).
- **A server error (500) names the file that failed, not its directory**, so a caller doesn't learn the machine's
  paths.

## API keys

A server that other machines can reach needs keys. `fornax server keys` makes named ones, kept in a file that the
server reads with `--keys FILE` (or `FORNAX_KEYS_FILE`; `FornaxServer.builder().keysFile(path)` in Java):

```sh
fornax server keys add laptop --file ~/.config/fornax/keys     # prints the key, once
fornax server keys add ci --file ~/.config/fornax/keys
fornax server keys list --file ~/.config/fornax/keys           # names and dates, never keys or hashes
fornax server --host 0.0.0.0 --keys ~/.config/fornax/keys
fornax server keys revoke laptop --file ~/.config/fornax/keys  # refused within a second, no restart
```

`add` makes `~/.config/fornax` (0700) if it is missing, but not inside a directory its group may write: under a
umask of 002 (Ubuntu's, for a user with a group of their own), `~/.config` is 0775, so run `chmod g-w ~/.config`
first, which `add` tells you to do if it is needed. The server, and `add` and `revoke` on a file already there, refuse
it too, as they refuse any directory on the path that group or others may write.

`--file` defaults to `FORNAX_KEYS_FILE`; with neither, `keys` refuses rather than guess a place. A client sends its
key as `Authorization: Bearer <key>`, which an OpenAI client does with `api_key="fxk_..."`. fornax-api's client throws
a key the server refuses (a 401 or 403) as a `ServerRefusedException`, naming the server and the status, never the key
([When it fails](/docs/guides/fornax-api/#when-it-fails)).

- **Making one.** `add NAME` makes a key, `fxk_` and 32 random bytes (base64url), adds its line to the file (making
  the file, and its directory, if missing), and prints the key to stdout, once, with "Shown once: store it now." on stderr. Nothing
  keeps the key: lost, revoke it and add another. A key that can't be printed (stdout closed) isn't added. A name is 1 to 64 of `a-z 0-9 . _ -`, starting with a letter or
  digit (but not `fxk_`, which would put the key prefix in the log), and is unique in the file; `default` is `--api-key`'s.
- **The file** holds one line per key, `NAME sha256:<hash> created=<date>`, with blank lines and `#` comments
  allowed. It holds the key's SHA-256, never the key, so reading it gives no key away and grants no access. It does
  let its reader impersonate the server to clients that check
  [attestation](#checking-its-your-server), since the hash is what the server answers with: keep the file private.
  A fast hash is right for a
  key of 256 random bits, where a slow one, as a password needs, would protect nothing and cost every request.
  `add` and `revoke` write it through a temporary file and a rename, so a server never reads half of one, under a
  lock file (`FILE.lock`) so that two at once keep both their changes, and flush the directory after the rename, so
  a crash can't bring a revoked key back. A file they make is readable by its owner alone (0600, and a directory
  `add` makes for it 0700, on POSIX); one they rewrite keeps its permissions and, where the user running them may set
  it, its group. A group they can't keep gets no access, rather than the old group's going to theirs. A file over
  1 MiB isn't a keys file, and is refused.
- **Where the file lives.** Keep it in a directory only its owner can write, such as `~/.config/fornax` (0700), which
  `add` makes so if it is missing, in a directory of the user's that neither its group nor others can write. Every
  directory above it, up to `/`, must be root's or yours, and not writable by group or others, except a sticky one
  such as `/tmp` (others can't rename what isn't theirs in it); links on the way must be root's or yours too. That is
  sshd's StrictModes rule: whoever could write a directory on the path could rename the keys file's directory away
  and put their own in its place. Since `add` and `revoke` are often run as root, on POSIX they refuse to work in a
  directory that its group or others may write (`/tmp` included), or that the user running them doesn't own, or
  under a path that breaks that rule, and they refuse a keys file that is a symbolic link or isn't a regular file:
  give the path of the file itself. Links in the directory's own path (`~/.config` linked into a dotfiles
  repository) are fine when they and their directories are yours. Once checked, they work in the directory by its
  file descriptor, so a rename on its path afterwards can't move the write elsewhere. Run them as the owner of the file and its directory
  (for a service user's file, `sudo -u fornax fornax server keys revoke …`): they refuse a file or directory someone
  else owns, as the rewrite would become theirs and the server could no longer read it, and `sudo fornax server keys
  add` would otherwise make a root-owned file the service can't read.
- **Names are labels, not permissions.** Every key may do everything. A name says in the log who called, and is what
  `revoke` takes. Callers share the server's models, GPU and jobs, so callers who mustn't affect or observe each other
  need a server each. What a chat keeps of its prompt is reused for its own key's chats alone
  ([the `usage`](#chat-completions)).
- **Revoking** takes effect without a restart: the server looks at the file again at most once a second (comparing
  a hash of its content, so two saves in one second at the same size are still seen), and refuses the key from
  then on. A request already under way when its key is revoked runs to its end: a long streaming chat can outlive
  its key.
- **`--api-key`** still works, alone or with `--keys`: its key is one more, named `default`, held only as its
  SHA-256. For anything reachable from a network, prefer `keys add`: a key you choose by hand is as strong as your
  choice, while `add`'s is 256 random bits; and each client's own key can be revoked without changing the others'.

What the log says: an authorised request's line ends with `key=NAME` (`POST /v1/chat/completions 200 1.20s
interactive key=laptop`, its class [as above](#background-work-x-fornax-priority)); a refused one logs `refused:
invalid API key from 192.0.2.7`, the address alone; the keys in use are logged at start and when the file changes
(`API keys: 2 (laptop, ci)`). The `Authorization` header, the key, any part of it and its hash are never logged. Without keys, the log is as it was. In code, the server's own key, its
client's (fornax-api's `FornaxConfig`) and the Hub download's token are held as an `org.fornax4j.api.Secret`, whose
`toString()` is only its kind and a marker (`fxk_…[hidden]`, `hf_…[hidden]`, or `[hidden]` alone), so a config or a
record printed into your own log shows no key either; `reveal()` gives the value where it is used.

It fails closed:

- **A server started with `--keys` never runs open.** An empty file, or one with only comments, refuses every
  request (401), rather than being taken for "no keys".
- **A bad file at start stops it**, with the reason: missing, unreadable, malformed (by line number), a duplicate
  name, the same key under two names (revoking one would leave it working), the name `default`, a hash tag other
  than `sha256:`, over 1 MiB, or not a regular file (a FIFO would hold the server's read for ever). So, on POSIX, does
  a file that its group or others may write, or that is in a directory they may write (for a link, each link's
  directory too), or that has a directory on its path, up to `/`, that they may write (sticky ones such as `/tmp`
  aside): they could add a key of their own. So does a file, or a directory or link on its path, that isn't owned by
  root or by the user the server runs as: a root-owned file, group `fornax`, 0640, read by a server running as
  `fornax`, is fine. The error says which, and the `chmod` that fixes it (`chmod go-w ~/.config/fornax/keys`), or,
  for a shared directory such as `/tmp`, to move the file.
- **A file that turns bad while it runs** (deleted, unreadable, edited into something malformed, replaced by a FIFO,
  or made writable by others, or a directory above it) makes every request a 503 (`server_error`, "the server's API keys couldn't be read"), and logs the
  reason once, not per request. Once the file is good again, the server takes its keys at the next look.
- **A file that stops answering** (a hung network or FUSE mount) doesn't keep old keys working: once a look at it
  has gone 5 seconds without an answer, every request is a 503 until it answers, and that is logged once.

On POSIX systems (Linux, macOS), the server also warns at start when the file is readable by its group or others, and
says which bits to take away (`chmod o-r`, say); leave the group's if the server reads the file through its group.
These checks are POSIX only, as are keeping a rewritten file's group and refusing a directory or file someone else
owns, and so is working in the directory by its file descriptor: on Windows they are skipped, and a file `add` makes there gets the directory's usual permissions. A keys file
that is a symbolic link is refused by `add` and `revoke` everywhere.

Not yet: keys that expire, keys limited to some endpoints or models (scopes), throttling a caller that keeps sending
wrong keys, and cutting off a request under way when its key is revoked.

## Allowed models

`--allowed-models FILE` (`FornaxServer.builder().allowedModels(path)` in Java) runs only the models the file lists,
one to a line: a model's id as `GET /v1/models` lists it, or the SHA-256 of its main file as `sha256sum` prints it.
Blank lines and lines starting `#` are skipped.

```text
# ~/.config/fornax/allowed-models
qwen3-0.6b
ltx-2.5-distilled
9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08
```

- **Any other model is refused** (403, `permission_error`), whatever name it is asked by, before any of it is
  downloaded, loaded or read: a chat, a load or pin, a download, an estimate, a video. `GET /v1/models` leaves it out,
  and `GET /v1/models/{id}` is a 404, as for a model not here; an `insufficient_memory` 409 doesn't name it as holding
  memory ([its fields](#load-unload-and-pin)). The server's own work is held to the list too: the
  models it starts with (`-m`), its saved pins, and what its plugins ask for, at start or later. A model it starts
  with that the list doesn't have stops it starting; a saved pin of one is logged and kept, as a pin that can't load is.
- **Files the catalogue runs beside a listed model run with it**, unlisted: a live transcription's VAD
  (`silero-vad`), an image set's prompt upsampler. A request's own `text_encoder` is a file it names, so the list must
  have it, by its real path or its SHA-256.
- **A video is decided on when it is asked for**: `POST /v1/videos` for a model the list doesn't have is a 403 and
  makes no job.
- **A video job is seen only by the caller that asked for it**: `GET /v1/videos`, `GET /v1/videos/{id}`, its
  `/content` and `DELETE` find only the jobs made with the same API key, by its name in the keys file (with
  `--api-key`, the one key; with a plugin that says who each request is for, by the name it gives); another's is a 404.
  A server with no keys can't tell its callers apart, so they all see every job.
- **The file is read once, at start**: a change to it takes a restart. It is held to the keys file's rule: root's or
  the server's user's, and neither it nor a directory above it writable by anyone else, or the server doesn't start.

The list is checked through the runtime's model gate, before a plugin's own rules
([Server plugins](/docs/guides/server-plugins/#rules-and-records)). The gate is set only when the server has an
allowed-models file or such rules: without them, nothing is decided and the server works as it always has. The list
covers what is asked of the server, over HTTP or through its plugins; code in the server's own JVM that uses
fornax-core directly, and anyone who can write the model cache or the model files as the server's own OS user, are
trusted as the server itself is.

## Checking it's your server

A client that starts a server, such as a desktop app, talks to it on a loopback port. If the server crashes, another
local process can take that port, and the client would send it the API key and the user's prompts. A client that
holds a key can ask the server to prove it holds the key too, before it trusts the reply. This is Desk's
hosted-backend attestation, with Fornax4j's labels.

On each request, the client sends one header:

```text
X-Desk-Challenge: <nonce>.<mac>
K     = SHA-256(the API key's UTF-8)                                      32 bytes
nonce = base64url(16 random bytes, new for every request)                 22 characters
mac   = base64url(HMAC-SHA256(K, "fornax-challenge.v1." + nonce))         43 characters
```

If the challenge was made with one of the server's keys (`--keys`' or `--api-key`'s, or the token in its
[discovery file](#find-the-running-server-serverjson), which it answers for with or without other keys), every response
to that request carries the answer, which the client checks against its own computation, comparing in constant time:

```text
X-Desk-Attestation: base64url(HMAC-SHA256(K, "fornax-attest.v1." + nonce))
```

base64url is unpadded everywhere, and both MACs are compared as text. K is the SHA-256 the keys file stores, so a
named key needs nothing new, and the server never holds a key itself.

The client takes a response as its server's only if it carries exactly one `X-Desk-Attestation`, equal to the answer
for the nonce it sent on that request. A response with no answer, two, or a wrong one is from something else (or a
server that no longer has the key): drop it, and stop using the server. Treating a missing answer as "this server
doesn't attest" would let any process that took the port pass, as it only has to leave the header out.

The answer protects responses, not the key a request carries, which has gone out before the answer comes back. So:

1. **Put a challenge on every request**, each with a new nonce, not only on the first.
2. **Probe right before the key's first request**: `GET /health` with the challenge and no `Authorization` is
   refused (401) and answered, and the key hasn't left the client.
3. **Send the key on the connection that answer came on**, where the client can pin one (keep-alive; the 401 leaves
   it open). A process that took the port after a crash can only be reached on a new connection.
4. **Drop any response without the right answer, and stop using the server**: no more requests, and no key, until
   the client has started it again or probed it anew.

What is left: a request that carries the key on a new connection (the old one closed, or a client that can't choose
its connection) can still reach an impostor that took the port after the probe; the client sees it only from the
missing answer, after the key has gone. That is why the probe comes right before, on the same connection.

- **Every response is answered**: 401s, 404s, 405s, 413s, 503s, other error bodies, streams, CORS preflights,
  `/health` and `/v1/models`. The answer is set as soon as the request passes the `Host` and `Origin` checks, before
  anything else is written; the server's only 403s are those checks' refusals, which get none (below).
- **No answer**, and the request is served as if it carried no challenge, when the challenge is missing, malformed
  (not 22 base64url characters, a dot, and 43), sent twice, or made with no key the server has. A request refused for
  its `Host` or `Origin` gets no answer: it was meant for some other server, or sent from a web page. A server with no
  keys gives no answer, nor does one whose keys file can't be read (while it answers 503), nor a key whose hash is
  the empty string's.
- **Requests the JDK's HTTP server refuses before Fornax4j sees them carry no answer**: a malformed request line or
  URI (400), a header name with illegal characters (400), a bad or conflicting `Content-Length` or
  `Transfer-Encoding` (400, 501), a target that isn't a path, such as `OPTIONS *` (404), and headers over the JDK's
  limits (`sun.net.httpserver.maxReqHeaderSize`, `maxReqHeaders`), whose connection is closed with no reply at all.
  The `100 Continue` the JDK sends to `Expect: 100-continue` carries none either; the final response does.
- **The labels keep the MACs apart.** An answer is never taken for a challenge, and Desk's own MACs, made with
  `desk-challenge.v1.` and `desk-attest.v1.`, get no answer here.
- **The server compares the mac with every key's**, in constant time and with no early exit, as it does a bearer
  token, so the time taken doesn't show which key made it.

What it proves, and what it doesn't:

- **It proves the server holds a key's hash, to a client that holds the key.** Only a key holder can check the
  answer, so it proves nothing to anyone else. A fresh nonce on every request means an answer copied from one
  response is useless for the next.
- **It isn't authentication.** A request still needs `Authorization: Bearer <key>`: a challenge can't make a refused
  request succeed. A client learns the server is genuine even from a 401, so it can check before it sends its key
  (the probe above). A revoked key's challenge gets no answer, as the server no longer holds its hash.
- **Answered responses carry `Cache-Control: no-store`**, so no cache keeps an answer to a nonce already used.
- **A leaked keys file grants no access, but lets its reader impersonate the server** to clients that check
  attestation, since the stored hash is K. That follows from storing hashes and not keys. Keep the file private: the
  server warns when others may read it, and refuses a file on a path others may write.
- **It doesn't encrypt anything.** On loopback nothing else sees the traffic; across a network, put TLS in front.

Test vectors, computed with Python's `hmac` and again with `openssl dgst -sha256 -mac HMAC`; Fornax4j's tests check
them (`AttestationTest`):

| | |
|---|---|
| key | `fxk_test` |
| K (hex) | `b8cc9f62f66bc25ef9a193f05f6415698a5677af06fb81f9efb0fa55f98c319c` |
| nonce | `AAECAwQFBgcICQoLDA0ODw` (bytes 0x00 to 0x0f) |
| challenge | `AAECAwQFBgcICQoLDA0ODw.YDLHsHeuoVeCMhzX3yG8YehDnNrZrN9SNkYtIvMdydY` |
| answer | `R5BgXi6zCQY19u-cX1EYgpvgBFRrddk4vyTF4GdG9Ls` |

| | |
|---|---|
| K (hex) | `0707070707070707070707070707070707070707070707070707070707070707` (Desk's test secret) |
| nonce | `AAECAwQFBgcICQoLDA0ODw` |
| challenge | `AAECAwQFBgcICQoLDA0ODw.kIt4LnPmMg6rs_xlXuyJg0J9FPR6bAeRJtWC2_yyU40` |
| answer | `yTq0zDMv9qcDfqYfS70Iw0TuX-Ubpqv78Mb9tiX7Wrk` |

With the second K, Desk's own challenge for the same nonce
(`AAECAwQFBgcICQoLDA0ODw.zQw3csr8rrxwtjPoKo_8-sc6u8YnQhMmfNBtE2saLyQ`) gets no answer, as its label differs.
