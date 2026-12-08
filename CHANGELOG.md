# Changelog

## 0.3.8 (2026-12-08)

Fornax4j Server edits images (`POST /v1/images/edits`), in OpenAI's shape. fornax-api tells a server that refuses its
key apart by type. Fornax4j Studio, with a Fornax4j Server, lists, loads, unloads and pins the server's embedding
models.

### Behaviour changes

- **fornax-api's refused key is a `ServerRefusedException`** (still an `IllegalStateException`), and its message no
  longer repeats the server's own words for the refusal, only the status. See fornax-api below.
  ([#387](https://github.com/liberation-data/fornax4j/issues/387))
- **A multipart form has at most 100 parts**, at `/v1/audio/transcriptions` and the other audio routes as at the new
  edits route; a form with more is refused. See Fornax4j Server.
- **A `chat:` id in Fornax4j Studio's backend no longer reaches a model the server serves only to embed**, and an
  unload or unpin by the wrong kind is a 409 `model_not_served`. See Fornax4j Studio's backend.
  ([fornax-studio#102](https://github.com/liberation-data/fornax-studio/issues/102))

### fornax-api (preview)

- fornax-api has `ServerRefusedException` for a Fornax4j Server that refuses the key (a 401 or 403)
  ([#387](https://github.com/liberation-data/fornax4j/issues/387)), from every call on it, a streamed chat's included,
  so that a client tells a refused key apart by its type rather than by its message. It carries the server, as
  messages show it, and the status (`server()`, `status()`), never the key, and is the `IllegalStateException` a
  refused key was before. Its message no longer repeats the server's own words for the refusal (an error message, or a
  proxy's page), only the status. Fornax Studio's backend tells a refused key apart by the type, and says so in its
  fixed words for a key revoked while a download on the server is followed, too.

### Fornax4j Server

- Fornax4j Server edits images: `POST /v1/images/edits`
  ([#444](https://github.com/liberation-data/fornax4j/issues/444)), in OpenAI's multipart shape, so its clients'
  `images.edit` works unchanged. It takes `image` (one, or as many as the model takes, each sent as `image` again or as
  `image[]`: `qwen-image-edit` up to 3, `flux2-klein` up to 4), each a PNG or JPEG of at most 50 MB (OpenAI's own limit)
  and 16 megapixels (read from its header before it is decoded), a JPEG with an EXIF orientation (a phone's photo)
  turned upright first, and `prompt`, `model`, `n`, `size` (by default the first image's, within the size limits),
  `seed`, `steps` and `cfg_scale` as `/v1/images/generations` takes them (a prompt of at most 4000 characters, checked
  before any image is read or model looked up); the reply is that route's, `b64_json` PNGs. A file of another type (WebP
  among them, which the JDK can't read yet), too large, or more images than the model takes is a 400 on `image`; a model
  that edits nothing a 400 on `model`; and a `mask` a 400 on `mask`, as none of the catalogue's edit sets takes one:
  each before the request waits for another edit to finish. A multipart form, here and at the audio routes, has at most
  100 parts. It loads, pins and is refused as every route is (`model_not_loaded` under `--load explicit`,
  `insufficient_memory`), on the image model's own load, so one `flux2-klein` loaded draws and edits alike.
  `/v1/models/{id}/load`, `/pin` and `/download` take `qwen-image-edit` again, and `GET /v1/models` lists the edit sets
  with `image_edit` (`Capability.IMAGE_EDIT`, which fornax-api's in-process listing now gives too): `qwen-image-edit`
  with it alone, `flux2-klein` beside `image`. fornax-core has `ModelCatalog.maxRefImages`.

### Fornax4j Studio's backend

- Fornax4j Studio, with a Fornax4j Server, lists the server's embedding models (`embedding:<name>`) and loads, unloads
  and pins them there from its Models window, for the server's other clients, such as a Desk host's apps
  ([fornax-studio#102](https://github.com/liberation-data/fornax-studio/issues/102)). A load of an embedding model was
  refused before. A `chat:` id no longer reaches a model the server serves only to embed, and an unload or
  unpin by the wrong kind is a 409 `model_not_served`.

## 0.3.7 (2026-12-08)

Fornax4j Server reranks (`POST /v1/rerank`), splits songs into stems (`/v1/audio/stems`), makes songs
(`/v1/audio/songs`), downloads models on request, and lists what loading each model takes. fornax-api, in preview,
loads, unloads, pins and downloads models, in-process and on a server alike, with typed errors and each download's
error. Fornax4j Studio with a Fornax4j Server lists, downloads, loads and pins the server's models and runs them there.
Every catalogue model declares what it can do, a new Models page lists them with measured memory and speed, and
DeepSeek-R1's distills join the catalogue. Song sets are sized for what making a song holds, and song, rerank and image
requests are bounded before any work.

### Behaviour changes

- **fornax-api's `ModelInfo` has more components** (`state`, `residentBytes`, `pinned`, `sizeBytes`, `diskBytes`,
  `downloadError`), so a record pattern on it no longer compiles, and a loaded model's `ModelInfo` no longer equals
  `new ModelInfo(id, capabilities)`: compare `id()` and `capabilities()`. fornax-api is a preview. See fornax-api below.
- **Rerankers, stem-separation models and song sets are no longer listed as chat models.** Each is its own use, with
  its own `kind` (`rerank`, `stems`, `song`), and every other route refuses it with a 400 on `model`. See Fixes.
- **`/v1/images/generations` replies chunked**, with no `Content-Length`; the JSON is the same. See Fornax4j Server.
- **Song sets claim more of the memory budget**: `ace-step` about 17 GiB, `ace-step-turbo` 11.9 GiB, `yue2` 13.2 GiB,
  their files and what making the longest song holds. A `--budget-gb` that held a set beside other models may now
  unload them, or refuse the set. See Fixes.
- **Songs refuse what they can't take, before any work.** A `prompt` over 2048 characters is a 400 on `prompt`; a song
  whose text doesn't fit the set's language model is a 400 `context_length_exceeded`, not a 500. In Java,
  `AceStepModel` and `Yue2Model` throw `ContextFullException`, an `IllegalArgumentException`, where they threw an
  `IllegalStateException`, and `Yue2Provider` refuses a request past its bounds with an `IllegalArgumentException`.
- **`/v1/rerank` takes a `query` of at most 32768 characters**; a query too long for the context is a 400 on `query`,
  not `documents`.
- **`catalog.json`'s `schemaVersion` is 2**: each model's `engine` is `{id, name, module}`.

### fornax-api (preview)

- fornax-api loads, unloads and pins models ([#397](https://github.com/liberation-data/fornax4j/issues/397)):
  `Fornax.load(id)`, `unload(id)`, `pin(id)` and `unpin(id)`, in-process and on a Fornax4j Server alike (there through
  its model routes, with the configured key), each answering with the model as `models()` lists it. `ModelInfo` now has
  each model's `state` (`LOADED`, `LOADING`, `NOT_LOADED`), `residentBytes` and `pinned`; `new ModelInfo(id,
  capabilities)` is one not loaded. A break, as fornax-api is a preview: a record pattern on `ModelInfo`
  (`case ModelInfo(var id, var capabilities)`) no longer compiles, and `equals` compares the three too, so a
  `ModelInfo` of a loaded model no longer equals `new ModelInfo(id, capabilities)`: compare `id()` and
  `capabilities()` for the model alone. A server's errors are typed by status and code: `UnknownModelException` (404
  `model_not_found`), `ModelRefusedException` (a 400 on `model`), `NoRoomException` (409 `insufficient_memory`, with
  `holders()` and the figures) and `NotLoadedException` (409 `model_not_loaded`, with `sizeBytes()`), new in
  fornax-api and still the `IllegalArgumentException` or `IllegalStateException` they were; fornax-core's
  `UnknownModelException` and `ModelRefusedException` are fornax-api's. The server's `insufficient_memory` body gains
  `needed_bytes`, `available_bytes` and `holders` (each `id`, `resident_bytes`, `pinned`, `in_use`). A load or pin of a
  model on disk that nothing can be asked of (an image set that edits a picture) is refused in-process as on a server.
  For this, `LocalProvider` has `manage(id, action)` and `LocalProvider.Action` (which replaces the server's own),
  `LocalRuntime` has `manage(name, action, check)` (what the server's routes and the in-process providers both run)
  and `info`. fornax-core's `NoRoomException` is fornax-api's, so a call that doesn't fit fails in-process with
  fornax-api's type, as on a server, and still with fornax-core's. As `ModelPool` throws it, its `model()` (beside
  `key()`) and `holders()` are pool keys; `told()` gives it with models named by id (`qwen3-4b`, not `CHAT:qwen3-4b`),
  as fornax-api's in-process calls throw it. Its `Holder` is fornax-api's (`id`, not `key`).
- fornax-api's `Fornax.download` fails with `HubAccessDeniedException` (an `IllegalStateException`) when Hugging Face
  won't give the downloader the repo, gated or private past its access: a Fornax4j Server's `hub_access_denied`,
  refused or in its listing's `state.error`, and the same in-process. Fornax Studio says so with a reason of its own,
  `SERVER_ACCESS`, and asks for the model to be installed on the server.
- fornax-api's `ModelInfo` says why a model's last download failed: `downloadError()`, a `ModelInfo.DownloadError`
  with its `code` (`insufficient_disk`, `hub_access_denied`, `model_not_found`, ...), its `message`, and `failure(id)`,
  the exception a download fails with for it ([#489](https://github.com/liberation-data/fornax4j/issues/489)). It is
  the same in-process and from a server (its `state.error`), for every client that lists, not only the one that started
  the download, so a failed download is no longer listed as if its model were there. Such a model is `NOT_LOADED`. The
  error is gone once the model's next download starts or the model is on disk, and a cancelled download leaves none.
  In-process, `Fornax.models()` now lists a failed download's model, as a server does.

### Fornax4j Server

- Fornax4j Server reranks: `POST /v1/rerank` ([#441](https://github.com/liberation-data/fornax4j/issues/441)), in the
  shape llama-server, Jina and Cohere use, so their clients work unchanged: `model`, `query`, `documents` (strings, or
  objects with a `text` string) and `top_n` in; `results` (each document's `index` and `relevance_score`, best first) and
  `usage` (`prompt_tokens`, `total_tokens`) out. `top_n` keeps the best n (all by default, and all for an n past the
  documents; 0 or less is a 400). At most 1000 documents (Cohere's limit); an empty `documents` or `query` is a 400 on
  that field. The model is a reranker GGUF by reference or path (the first one the server was started with answers a
  request that names none; there is no default otherwise, as no reranker is downloaded by default), run by llama.cpp
  (not `--engine jitllm`); a chat or embedding model is a 400 on `model`. It loads, pins and is refused like any model:
  `model_not_loaded` under `--load explicit`, `insufficient_memory` when it doesn't fit. `usage` counts the tokens the
  reranker read: each query and document pair whole, in its prompt template.
- Fornax4j Server splits songs into stems: `POST /v1/audio/stems` ([#442](https://github.com/liberation-data/fornax4j/issues/442)).
  It takes its file as `/v1/audio/transcriptions` does, multipart: `file`, a WAV at 8 to 384 kHz of at most 15 minutes,
  and above 48 kHz at most as many samples as 15 minutes at 48 kHz (longer is a 400 on `file` naming the limit, before
  the model loads; larger than the body limit, a 413); `model`, a
  stems.cpp GGUF by reference or path, such as `thepatch/htdemucs-GGUF:htdemucs-42M-v1.0-F32.gguf` (the first one the
  server was started with answers a request that names none; there is no default otherwise); and `response_format`,
  `wav` only for now, as nothing in Fornax4j encodes FLAC or MP3 yet (another value is a 400 on `response_format`). The
  reply is `{"model", "sample_rate", "channels", "stems"}`: each stem by the model's name for it (`drums`, `bass`,
  `other`, `vocals`; `guitar` and `piano` too for htdemucs_6s), in the model's order, as a base64 16-bit WAV at the
  file's rate and length, and `channels` 2. The stems are written out as they are encoded, one at a time, and one song
  is separated at a time. It loads, pins and is refused like any model: `model_not_loaded` under `--load explicit`,
  `insufficient_memory` when it doesn't fit; any other kind of model is a 400 on `model`, as a stems model is on every
  other route. fornax-demucs has an in-process provider, `DemucsProvider`, so `Fornax.open()` lists and pools stems
  models too; fornax-cli depends on fornax-demucs, and `fornax info` lists its library. A reply that fails once it has
  begun ends with the connection closed before the reply's end, so a client sees an error, not JSON cut short.
- Fornax4j Server makes songs: `POST /v1/audio/songs` ([#443](https://github.com/liberation-data/fornax4j/issues/443)),
  Fornax4j's own route (OpenAI has none). It takes JSON: `model`, a catalogue song set (`ace-step-turbo`, `ace-step`,
  `ace-step-xl-turbo`, `ace-step-xl` or `yue2`; the first one the server was started with answers a request that names
  none, and there is no default otherwise); `prompt`, the song's style; and, each optional, `lyrics` (at most 8192
  characters; left out, a set with a lyric LM writes its own and a turbo set without one makes an instrumental),
  `duration` (whole seconds, 1 to 600, 30 by default), `seed` (0 to 4294967295, random by default), `steps` (1 to 100,
  the set's own by default) and `response_format` (`wav` only for now, as nothing in Fornax4j encodes FLAC or MP3
  yet). Each value past its bound is a 400 on its own parameter, before any model loads. The reply is
  `{"model", "response_format", "sample_rate", "channels", "duration", "seed", "audio"}`: the song as a base64 16-bit
  stereo WAV at 48 kHz, written out as it is encoded, and the seed it was made with. One song is made at a time, and
  the request waits for it (the server never times out a reply). It loads, pins and is refused like any model:
  `model_not_loaded` under `--load explicit`, `insufficient_memory` when it doesn't fit; any other kind of model is a
  400 on `model`, as a song model is on every other route. fornax-acestep and fornax-yue2 have in-process providers,
  `AceStepProvider` and `Yue2Provider`, so `Fornax.open()` lists and pools song models too (with the `SONG` trait, which
  has no interface yet), and `fornax server -m ace-step` is no longer refused.
- Fornax4j Server downloads a model on request ([#462](https://github.com/liberation-data/fornax4j/issues/462)):
  `POST /v1/models/{id}/download` fetches a catalogue alias, an `org/name:TAG` reference or `org/name@<commit>:TAG` to
  the server's cache in the background, by `fornax pull`'s names and file checks, and doesn't load it: a `202` with the
  model as listed, downloading, or a `200` for one on disk already. `GET /v1/models` lists it with `state.status`
  `downloading`, `progress`, `downloaded_bytes` and `total_bytes`, and, after a failure, `state.error` (`code`,
  `message`) until the next download. One download per model (a second request joins it), two at once (more wait),
  the free disk checked first (`409 insufficient_disk`); the Hub's refusals are their own codes (`model_not_found`,
  `hub_access_denied`, `checksum_mismatch`, ...). `DELETE /v1/models/{id}/download` stops it and deletes its partial
  files. A model downloaded so is served after, without `--allow-downloads`. `--no-download-route`
  (`.downloadRoute(false)`) turns the route off (`404 download_route_off`), and `/health` says `"downloads"`.
  fornax-api has `Fornax.download(id, progress)`, in-process and against a server alike: a `Download` with the
  model's `result()` and `cancel()`, `DownloadProgress`, `NoDiskSpaceException`, `ModelInfo.State.DOWNLOADING`, and
  `LocalProvider.download` (default null) for providers. fornax-core has `Downloads`, `FornaxHub.checkDisk` (now
  public) and `FornaxHub.discardPartial`, and `LocalRuntime.download`.
- Fornax4j Server lists what loading each model takes ([#463](https://github.com/liberation-data/fornax4j/issues/463)):
  every `GET /v1/models` entry, and `GET /v1/models/{id}`, has `size_bytes`, what a load would claim of `--budget-gb`
  (its files, and a language model's KV cache for `--ctx` and `--parallel` slots), and `disk_bytes`, its files, for
  each model on disk, loaded or not, so a client can order models by size or warn that one won't fit before loading it.
  `size_bytes` is the figure the `insufficient_memory` and `model_not_loaded` 409s use: one computation sizes a load
  and the listing (`LocalModels.sizeBytes`). Worked out without loading or downloading anything, the KV cache from the
  GGUF's header once a file (read again once the file changes); left out for a model not wholly on disk (downloading,
  or an `-m` model not pulled yet) or one whose header can't be read. fornax-api's `ModelInfo` gains `sizeBytes` and
  `diskBytes` (-1 where not known), in-process and from a server alike. fornax-core has `LocalRuntime.sizes` and
  `Sizes`, `Leases.sizeBytes`, and `LocalModels.sizeBytes`, `diskBytes` and `onDiskWithFiles`.
- `/v1/images/generations` now streams its reply as the stems route does: chunked, with no `Content-Length`
  header ([#442](https://github.com/liberation-data/fornax4j/issues/442)). The JSON is the same. A client that reads
  `Content-Length` to size its buffer must read to the end of the reply instead (HTTP clients that handle chunked
  replies, as Java's, OpenAI's and curl do, need no change). A reply that fails once it has begun ends with the
  connection closed before its end, so a client sees an error, not JSON cut short.

### Fornax4j Studio's backend

- Fornax4j Studio, with a Fornax4j Server, lists the server's models and runs them there, not this computer's cache
  ([fornax-studio#90](https://github.com/liberation-data/fornax-studio/issues/90)). `GET /api/models` gives each model
  the server serves for chat, and for vision where it sees, with its state there: loaded, downloading (with its
  progress while Studio follows the download), or a failed download with its code and the server's words. Chat, tools
  and inspect run a listed model on the server; one still downloading, or whose download failed, is refused, saying so.
  Get models reads a set's state and failure from the server's listing, whoever started its download. A server's
  error text is always shown under its name.
- Fornax4j Studio, with a Fornax4j Server, loads, unloads and pins models on the server
  ([#502](https://github.com/liberation-data/fornax4j/issues/502),
  [fornax-studio#96](https://github.com/liberation-data/fornax-studio/issues/96)), through fornax-api's `Fornax.load`,
  `unload`, `pin` and `unpin`, in place of the 409 it answered: `POST /api/models/load` and `/unload` (`{"id": "*"}`
  too, pinned ones with `includePinned`) and the new `/api/models/pin` and `/unpin`, by the server's own name for the
  model. The server's semantics hold: a load is strict, an unload waits for the model's requests and unpins it. A load
  still under way after three and a half minutes is answered as `underway`, and goes on there. `GET /api/placement`
  says `"load": "server"` where the server's health says how it loads, and `"off"` for a server older than its model
  routes, whose loads are then a 409 `off_on_server`. The server's refusals are a 409 with a code
  (`insufficient_memory`, `model_not_found`, `model_refused`, `server_refused`) and its words under its name; a model
  it lists downloading or failed is refused as `model_not_ready`.
- Fornax Studio's Get models downloads to a Fornax4j Server's disk
  ([fornax-studio#83](https://github.com/liberation-data/fornax-studio/issues/83)): with a server, the studio
  backend's catalogue, plan, pull and cancel routes go through the server's download route instead of refusing, behind
  one seam (`ModelDownloads`: `Pulls` here, `ServerDownloads` there). The catalogue lists the chat and vision sets as
  the server has them, a pull takes a set's id or a Hugging Face reference and streams the server's progress, cancel
  stops it there, and a refusal comes with a `reason` and words that name the server. A server whose `/health` doesn't
  say `"downloads": true` turns it off (`features.pull` is `off`, its routes a `409` with `"code": "off_on_server"`).
- Fornax Studio adds a model by its Hugging Face reference or huggingface.co page
  ([fornax-studio#87](https://github.com/liberation-data/fornax-studio/issues/87)): the studio backend's
  `/api/models/lookup` says, before anything downloads, which files the reference picks and their size, the licence as
  the model's card states it (or none), whether the repo is gated and its architecture, and refuses a repo with no GGUF
  or an architecture the pinned llama.cpp doesn't run (`422`, `NOT_GGUF` or `ARCHITECTURE`). Studio shows that, and
  downloads only once the person ticks that they accept the licence, which is never ticked for them. Plan and pull take
  the reference here as on a server, and `/api/catalogue`'s `following` lists the references being downloaded.
- Fornax Studio no longer says a public repo is gated when Hugging Face refuses the token sent for it
  ([#490](https://github.com/liberation-data/fornax4j/issues/490)). The Hub answers a mistyped, expired or revoked token
  with a 401 even for a public repo; when the repo's public card says it isn't gated, the studio backend's
  `/api/models/lookup` and `/api/models/plan` now refuse with `reason` `TOKEN_REFUSED`, saying which token was refused
  (the one Studio keeps, or `HF_TOKEN` or the hf login) and to replace, forget or remove it, instead of `ACCESS_DENIED`
  with terms to accept. `FornaxHub.sendsToken()` says whether a hub sends a token at all.
- Fornax Studio's backend reads at most 512 KiB of a model's card from the Hugging Face Hub, and the Hub's file list
  is read to 4 MiB at most ([#501](https://github.com/liberation-data/fornax4j/issues/501)). A card over the limit is
  not read: `/api/models/lookup` states no licence and says why in its new `cardUnreadable` field (which also gives the
  reason for any other card that can't be read), and a token refusal stays `ACCESS_DENIED`. A file list over the limit
  fails with `HubException` (reason `PROTOCOL`).

### Catalogue and website

- Every catalogue model declares what it can do ([#399](https://github.com/liberation-data/fornax4j/issues/399)), and
  a catalogue chat model is listed with that, downloaded or not (`GET /v1/models`, `Fornax.models()`): its template's
  `tools`, `generic_tools` and `thinking`, which `CatalogueTraitsIT` checks against the real GGUFs, and what no file
  says: `ocr` (PaddleOCR-VL, GLM-OCR, LightOnOCR-2, OCRia-1), `translation` (Hy-MT3) and `audio_input` (Gemma 4 E4B).
  Before, a catalogue model listed `tools` and `thinking` only once downloaded, and none of the other three. A request
  with tools and a response schema to one that calls tools through the generic format is refused before it downloads,
  not after. Its template is no longer read to list it, so listing only catalogue models doesn't load the engine
  library. `ModelCatalog.declared(set)` gives a set's; `withoutTraits(set)` is now what a template could give that the
  set doesn't declare. With `--engine jitllm`, which runs no tools, they still aren't listed.
- `ModelSet` has a `capabilities()` component: what the catalogue says a model can do, known before it is downloaded
  (`withCapabilities(...)`; empty where it says nothing, as for a model pulled by its repo). The catalogue's entries
  declare them ([#399](https://github.com/liberation-data/fornax4j/issues/399); see the next entry). `Capability` has
  `OCR` and `TRANSLATION` for models made to read pages or to translate. The constructor without capabilities is
  kept.
- The catalogue has DeepSeek-R1's distills ([#470](https://github.com/liberation-data/fornax4j/issues/470)):
  `deepseek-r1-8b` (DeepSeek-R1-0528-Qwen3-8B), `deepseek-r1-14b` and `deepseek-r1-32b` (R1-Distill-Qwen), each
  Q4_K_M from unsloth, pinned with its hash, and MIT. Each is `LlamaModel.Weights` too. They reason before every answer,
  whatever `thinking` says, though they list `THINKING` (whose Javadoc now says that not every such model can be told
  not to), and call tools. `DeepSeekIT` checks each against llama.cpp's llama-server, which
  `scripts/chat-reference.sh` asks, and tests the `deepseek2` architecture on DeepSeek-V2-Lite-Chat, which
  `scripts/test-models.sh` now downloads.
- A model split across files is fetched and found whole ([#483](https://github.com/liberation-data/fornax4j/pull/483)):
  `LlamaModel.Weights.downloaded()` and `downloadCommand()` cover every part of a split GGUF, then its mmproj, and
  Studio's Inspect window takes each preset's files and license from the catalogue, so a split model is available only
  once every part is here. The Models page and the language models guide say that a model not in the catalogue runs by
  reference (`fornax pull <org>/<repo>:<quant>`), its licence the user's to accept.
- A [Models page](https://fornax4j.org/docs/models/) lists every catalogue model, with its traits, download size,
  memory to run (measured where it has been, else estimated from the download), license, Hugging Face repo and
  pinned commit, and a copyable `fornax pull`, with search and filters
  ([#421](https://github.com/liberation-data/fornax4j/issues/421)). The landing page's "What runs on Fornax4j" shows
  featured models by trait. Both are built from `website/src/data/catalog.json`, which `./gradlew syncCatalog` writes
  from `ModelCatalog`, with each model's `capabilities()` in the server's spelling. The same task writes the
  catalogue lists in the README, the Downloading models guide and the reference, so a catalogue change no longer
  means editing them by hand; `CatalogPageTest` fails while any of them is stale.
- Measured memory and speed for the catalogue's models ([#421](https://github.com/liberation-data/fornax4j/issues/421)):
  peak RSS and GPU memory, load time, and chat, image or audio throughput for 36 models on an AMD Strix Halo (Vulkan
  and HIP) and an Apple M2 Max (Metal), with each figure's caveats, on the site's new Catalogue measurements page and
  in `website/src/data/catalogue-benchmarks.json`. A test checks that every model in it is in the catalogue.
- The landing page's models section has a search box beside the trait control, which filters the cards as you type
  and takes the search to the Models page (`/docs/models/?q=…`), and every model card, there and on the Models page,
  has a badge naming its engine, linking to that engine's tile in a now compact Engines strip
  ([#477](https://github.com/liberation-data/fornax4j/issues/477)). `catalog.json` gives each model's `engine` as
  `{id, name, module}`, so its `schemaVersion` is 2.

### Fixes

- A reranker (a GGUF whose header's pooling type is rank, such as Qwen3-Reranker) was listed and run as a chat
  model ([#441](https://github.com/liberation-data/fornax4j/issues/441)). It is now its own use, `Capability.RERANK`:
  `GET /v1/models` and `Fornax.models()` list it with `rerank` (its `kind` `rerank`) and no longer with `chat`, so a
  client looking for chat models never picks it (the catalogue has no rerankers, and Studio's own list of chat models
  already left them out); fornax-llama's provider loads it in
  `Mode.RERANK`; the chat and embeddings routes, and `Fornax.open(...).as(Chat.class)`, refuse it (a 400 on `model`), as
  `/v1/rerank` refuses a chat or embedding model. A reference not downloaded yet, with no header to read, is a reranker
  when its repository or file name says "rerank"; a GGUF whose header has no rank pooling isn't one, whatever its name,
  as llama.cpp couldn't rerank with it. `LocalModels.USES` has `RERANK`; `GgufHeader` has `reranker(Path)`; `internal.JsonChat` has
  `rerank`; `LlamaModel` has `reranking(query, documents)`, the scores with the tokens they took (`Reranking`).
- A stem-separation model (a stems.cpp GGUF, such as HTDemucs) was listed as a chat model, though
  `Capability.STEMS` was there to say what it is ([#442](https://github.com/liberation-data/fornax4j/issues/442)). It
  is now its own use: `GET /v1/models` and `Fornax.models()` list it with `stems` (its `kind` `stems`), the other
  routes refuse it (a 400 on `model`), and Studio leaves it out of its chat models. A GGUF's header says so by its
  `stems.model` key (`GgufHeader.stems`), whatever its name; before a reference is downloaded, with no header to read,
  its repository or file name saying "demucs" does.
- A song set was listed with no capabilities and refused by `fornax server`, though `Capability.SONG` was there to
  say what it is ([#443](https://github.com/liberation-data/fornax4j/issues/443)). It is now its own use: `GET
  /v1/models` and `Fornax.models()` list it with `song` (its `kind` `song`). Two engine modules run songs, each its own
  sets, so an in-process provider may now be made for some engines' sets alone (`InProcessProvider`'s constructor with
  `engines`), and the runtime's loads go to the provider for a set's engine.
- A song set (ACE-Step's, YuE2's) was admitted to the memory pool, and listed in `size_bytes` (`GET /v1/models`,
  `ModelInfo.sizeBytes()`), at its files alone, while making a song takes 1.4–2 times that, so a song started beside
  other loaded models could take the machine past its free-memory floor
  ([#485](https://github.com/liberation-data/fornax4j/issues/485)). fornax-acestep's and fornax-yue2's providers now
  count what generating holds besides the weights, for the longest song (600 seconds) and lyrics (8192 characters) the
  server takes, worked out from the files' headers: the lyric LM's KV cache and a prefill of its whole context, the
  lyric encoder's activations (for lyrics as long as the lyric LM's context, in a set with one), the DiT's or the NAR's
  activations, the DiT's attention masks (over the song, and over the song by the lyrics) and the tensors its graph
  keeps, the VAE's decode of a tile and the song's samples.
  `ace-step` is sized at about 16.5 GiB (its files are 7.6 GiB), `ace-step-turbo` at 11.4 GiB, `yue2` at 13.2 GiB (#494, below, raises the ACE-Step figures): at
  least each set's measured peak, and at most 1.5 times it, for the catalogue benchmarks' 30-second songs and lyrics.
- Fornax4j Server took a song's `prompt` (`POST /v1/audio/songs`) of any length, while a song set's working memory
  is sized for bounded text. A `prompt` longer than 2048 characters is now a 400 on `prompt`, and ACE-Step's sets count
  their text encoder's working memory for the longest caption, and the caption's share of the DiT's cross-attention
  mask: `ace-step` is now sized at about 17 GiB (it was 16.5), `ace-step-turbo` at 11.9 GiB (11.4)
  ([#494](https://github.com/liberation-data/fornax4j/pull/494)).
- A song whose prompt and lyrics don't fit the set's language model's context (ACE-Step's lyric LM, YuE2's) was a
  500 from Fornax4j Server; it is a 400 now, with OpenAI's `context_length_exceeded` code, as a chat prompt too long
  is. `AceStepModel` and `Yue2Model` throw a `ContextFullException`, an `IllegalArgumentException`, for it
  ([#494](https://github.com/liberation-data/fornax4j/pull/494)).
- `/v1/rerank` (and `LlamaModel.rerank`) tokenized the query again for every document, and held every query and
  document pair's tokens before checking any against the context, so a long query with many documents took time and
  memory in proportion to the two multiplied before its 400
  ([#495](https://github.com/liberation-data/fornax4j/pull/495)). fornax-llama now tokenizes the query once and
  makes each pair from it, with the same tokens and scores as before; checks the query on its own first, so one too
  long for the context is refused without tokenizing each document (a 400 on `query`, not `documents`); and checks each
  pair as it is made, holding one at a time. The server takes a `query` of at most 32768 characters (a 400 on `query`
  past it).
- YuE2's song provider, the one Fornax4j Server makes `yue2` songs through, now refuses a request past the bounds
  its working memory is sized for, before it looks the model up, so that its songs don't rely on the server alone for
  them: a blank prompt or one longer than 2048 characters, lyrics longer than 8192 or with a NUL in them, or a length
  outside 1 to 600 seconds is an `IllegalArgumentException` worded as the server's 400 is. The server checks the prompt
  and lyrics with the same code ([#497](https://github.com/liberation-data/fornax4j/pull/497)).
- A model load stuck in native code no longer keeps `fornax server` from exiting. Stopping it (Ctrl-C, a signal or
  `--exit-on-stdin-eof`) waits at most `--shutdown-seconds` (10 by default) for the loads and calls under way, then
  logs which model it stopped waiting for and exits; Fornax Studio's server does the same, by
  `FORNAX_STUDIO_SHUTDOWN_SECONDS`. `ModelPool.close(Duration)` and `FornaxServer.close(Duration)` are the bounded
  closes; `close()` still waits for a load under way, however long
  ([#424](https://github.com/liberation-data/fornax4j/issues/424)).

### Security

These bound what a request can ask of an engine, before the engine runs. They close the findings in the advisories
published with this release; each line names its advisory.

- Image and video models (`DiffusionModel`) hold a prompt and a negative prompt to 4000 characters
  (`Requests.MAX_IMAGE_PROMPT`, the limit `fornax server` already had), in a request and in its options, and refuse a
  longer one with an `IllegalArgumentException` before the engine runs. `fornax image` refuses one before it loads the
  model, and Fornax Studio's server answers one 400 on `/api/image` and `/api/video`. (fornax-sd, fornax-api,
  fornax-cli, fornax-studio-server) (GHSA-25fw-m7q4-hfrm)
- YuE2 (`Yue2Model.checked`) holds a request to what its engine takes (prompt, lyrics and length: #497, above), before
  the engine runs: a replayed stream to 24576 frames (`Yue2Model.MAX_FRAMES`), `max_tokens` to 1 through 24576, and a
  duration, `cfg_scale`, `source_start` and `source_end` to finite numbers, the duration at most 1000000 seconds. Every
  caller checks first: `fornax server` before the song waits its turn or its model downloads, Fornax Studio's server,
  `fornax song`, the examples and the bench. The engine checks a replayed stream's length against its context itself
  too. (fornax-yue2, fornax-core, fornax-server, fornax-studio-server, fornax-cli) (GHSA-cvjm-qxv6-mcrr)
- ACE-Step (`AceStepModel.checked`) holds a request to what its engine takes, before the engine runs: a caption to 2048
  characters (the server's since #494), lyrics to 8192, `audio_codes` to 3000 codes (600 seconds at 5 a second), a
  duration to 0.04 through 600 seconds (0 leaves it to the engine), and its other numbers to finite ones, in the
  engine's own order and words. Every caller checks first, as for YuE2. The engine sizes its text masks and its audio
  lengths for any request it takes, and refuses a code list or a length it can't hold. (fornax-acestep, fornax-core,
  fornax-server, fornax-studio-server, fornax-cli) (GHSA-r4xv-2h72-fm73)

## 0.3.6 (2026-12-07)

A new module, fornax-api, in preview: ask for a capability (chat, embeddings, transcription, images, speech) by model
name, and get one interface whether the model runs in-process or on a Fornax4j Server. Fornax4j Server loads, unloads
and pins models on request (pins outlast a restart), takes named API keys, and runs every route on the same in-process
providers. Fornax Studio's backend can run its chat and Inspect on a Fornax4j Server. Ten models join the catalogue,
among them gpt-oss-20b, Gemma 4 E4B (images and audio), Qwen3.8 27B, two OCR models and bge-m3.

### Behaviour changes

- **A load that doesn't fit can be refused.** When a model doesn't fit in the memory budget once idle models are
  unloaded, it now goes over the budget only if the machine's free memory, less the model, stays at or above the
  free-memory floor (an eighth of its memory, at least 16 GiB, at most a quarter). Otherwise it is refused:
  `NoRoomException` in-process, and a `409` with code `insufficient_memory` from Fornax4j Server and Studio's backend,
  naming the models that hold the memory. Before, it went over the budget whatever the machine had left. Pinned models
  are never unloaded to make room, and `ModelPool.unloadAll()` keeps them (`unloadAll(true)` doesn't). See `ModelPool`
  below.
- **Tools are no longer silently dropped.** For a llama.cpp model whose chat template has no tool-call format they go
  through Fornax4j's generic format; for one whose template can't be read they are refused. See Tools and model
  traits.
- **Studio with a Fornax4j Server runs nothing on this computer.** A model the server doesn't serve, and images, songs,
  video and transcription, are a `409` rather than run here. See Fornax Studio's backend.
- **`ModelPool.Entry` has three more components** (`pinned`, `loading`, `loadFraction`), so code that constructs one
  needs them.

### fornax-api (preview)

- A new module, `fornax-api`, in preview (#324): ask for a capability, not an engine. `Fornax.open()` gives `Chat`,
  `Embedder` and `Transcriber` handles by model name, checked against the model's traits (`Capability`) before any call,
  with `UnsupportedCapabilityException` for a model that lacks one. Where each model runs comes from `fornax.server` and
  `fornax.model.<id>.server` (or `FORNAX_SERVER`, ...). A key (`fornax.api.key`, `fornax.model.<id>.api.key`) goes only to
  its own server, as a bearer token, and never in the clear: https, or http on this machine. It needs only the
  JDK. It talks to a Fornax4j Server, and runs models in-process through the engine modules (below).
- `Fornax.open()` runs models in-process (#324): with `fornax-llama` on the classpath, a chat or vision model as a `Chat`
  (`chatAsync` cancelled through its future) and an embedding model as an `Embedder`; with `fornax-whisper`, a Whisper
  model as a `Transcriber`. Models are named as on a Fornax4j Server (alias, reference or path), downloaded on their first
  call as an engine's constructor downloads them, and share one memory budget per `Fornax`, the server's default (24 GB,
  idle ones unloaded after 15 minutes). A call answers and fails as it does on a server: the same context (8192
  tokens), a request's fault an `IllegalArgumentException`, the language as a code, and `close()` cutting off calls
  under way. One contract suite runs against both. The provider SPI changed with it (unreleased, #326):
  `LocalProvider.Factory.create(config, shared)` gets the `Fornax`'s `LocalProvider.Shared`, state one of each type for
  all its providers (the pool), which `Fornax.close()` closes after them. New in fornax-core: `InProcessProvider`, which the engine modules'
  providers extend, and `EngineFailure`, which reads an engine's `(rc=N)` codes for them and the server alike;
  `ModelPool.DEFAULT_BUDGET_BYTES` and `DEFAULT_IDLE_TIMEOUT`; `WhisperModel.Alignment.ofFile(path)`.
- fornax-api draws images and speaks text (#324): `Capability.IMAGE` is an `ImageMaker` (`generate(prompt)`,
  `generate(ImageRequest)` and `generateAsync`; an `ImageRequest` has the size, `n`, `steps`, `cfgScale` and `seed` that
  `/v1/images/generations` takes, and an `Image` is a PNG's bytes with its width and height), and `Capability.SPEECH` a
  `Speaker` (`speak(text[, voice[, speed]])`, a `Speech`: mono samples and their rate, as a `Transcriber` takes them, with
  `wav()`). `Fornax.imageMaker(id)` and `speaker(id)` give them. In-process they run through fornax-sd's
  `DiffusionProvider` and fornax-tts's `TtsProvider`; remotely through a Fornax4j Server's routes. Both sides give the same
  PNG bytes for the same request and seed (the contract suite checks it), hand speech back the same way (16-bit, as the
  server's WAV carries it; the in-process speaker's speech goes through that WAV too; Kokoro's own waveform varies from
  run to run, its length doesn't), and refuse a request alike, before anything loads: the checks are fornax-api's `Requests`, which the
  server now uses too, so its messages are the same (the server now also refuses a `cfg_scale` too big to be
  finite, such as `1e400`, rather than drawing with it). Cancelling `generateAsync` stops the drawing in-process at its next
  step; on a server it hangs up, but the server draws on, as an images reply isn't streamed and it can't tell the client
  has gone. An image set that edits a picture (`qwen-image-edit`) has no `IMAGE` trait, in-process as on a server.
  New for the server and the providers to share: fornax-sd's `ImageGeneration` (loading a set, the requests with the set's
  own steps and guidance, the PNG) and fornax-tts's `SpeechGeneration`, and fornax-api's `internal.Wav`, which writes
  every 16-bit WAV (`Audio.wav()` included, unchanged) and reads a server's speech.
- fornax-api's `Chat` streams, calls tools, follows a JSON schema and reads images (#335), so that a chat application
  (Fornax4j Studio's chat and Inspect windows first) runs against a local model or a Fornax4j Server through one
  interface. `chat(ChatRequest, onDelta)` and `chatAsync(ChatRequest, onDelta)` give each piece of the reply to a
  callback as it is generated (a `ChatDelta`: the answer's, or the reasoning's apart from it), then the whole `Reply`.
  A `ChatRequest` has the messages, `tools` (`Tool`: a name, a description, parameters as a JSON schema), a response
  schema, thinking on or off, and `temperature`, `topP`, `minP`, `maxTokens` and `seed`. `Message` grows tool calls
  (`assistant(text, toolCalls)`), tool results (`tool(callId, result)`) and images for a vision model
  (`user(text, images)`, PNGs; `Image.of(png)` reads one's size); `Reply` grows `reasoning()`, `toolCalls()`,
  `load()`, `firstToken()`, `elapsed()`, `tokensPerSecond()` and `message()`. Cancelling the future, or throwing from
  the callback, stops the reply: in-process the engine stops, and on a server the request is hung up. In-process and
  remote check a request alike, before anything is sent or loaded, and fail with the same exceptions and messages.
  `chat(messages)` and `chatAsync(messages)` are unchanged; `Message` and `Reply` keep their old constructors. Two
  breaks, as fornax-api is a preview: code that takes a `Message` or `Reply` apart with a record pattern
  (`case Reply(var text, var finish, var prompt, var completion)`) no longer compiles, as they have more components
  now; and a class of your own that implements `Chat` must implement `chatAsync(ChatRequest, onDelta)` too.
- A streamed chat says when its model is loading, as Fornax4j Studio does, in-process and from a Fornax4j Server alike.
  A call that loads its model gives the callback a `ChatDelta` of kind `LOADING` as the load begins and `LOADED`, with
  how long it took (`load()`), once it is done, both before any piece; a call on a model loaded already gets neither.
  `ChatDelta` has a `kind()` (`TEXT`, `REASONING`, `LOADING`, `LOADED`) for one `switch`; `text()` and `reasoning()`
  keep their meaning, and a load's text is empty. `Reply` grows `load()`, the wait for the model, and its
  `firstToken()` and `tokensPerSecond()` are now measured from when the model is ready, so a cold model's first call
  no longer shows the load as a slow first token; `elapsed()` is still the whole call.
- A model that failed part-way, usually on the GPU, is fornax-api's `ModelFailedException` (an `IllegalStateException`,
  with `deviceLost()`) in-process and from a server alike, with the same message: one of two fixed sentences
  (`ModelFailedException.FAILED`: the next call loads the model again; `DEVICE_LOST`: restart the application). The
  message is deliberately short: a failure's detail can name a model's path, a worker's pid or the backend's words, which
  in-process are in its cause and on a server in its log. fornax-core's `ModelFailedException` now extends it, still an
  `IllegalStateException`, with the same constructor and `deviceLost()`; `ModelFailedException.of(cause)` gives the
  short one. Fornax4j Server's 503 (`model_failed`, `x-should-retry: false`) now carries that message rather than the
  engine's, whose paths it cut to file names; the contract suite pins both sides.
- fornax-api's client refuses, before sending them, an empty string to embed or one with a NUL in it, and audio at a rate
  below 8 kHz or above 384 kHz, with the messages the in-process providers give; a server refused them already. It
  refuses audio with a sample no sound has (NaN, infinite) too, which in-process whisper refuses and the client's WAV
  would have clipped. The language names a server gives and their codes are one table in fornax-api, which the server
  uses too.
- fornax-api's messages show a server without its user info, query or fragment, which may hold a password or a
  token: `FornaxConfig`'s refusals and `toString()`, and the remote client's errors (a server it can't reach, or that
  answers wrongly). The URL itself is kept as given for the requests.
- A new artifact, `org.fornax4j:fornax`: every engine at once (`fornax-api`, `fornax-core`, `fornax-llama`,
  `fornax-whisper`, `fornax-tts`, `fornax-sd`, `fornax-acestep`, `fornax-yue2`, `fornax-demucs`), dependencies only. The
  error for a capability no engine here runs names it beside the engine's own module.
- Fornax's modules share one JSON reader and writer (fornax-api's, internal), so they all parse alike: Studio's own
  parser, which also took a few invalid forms (`01`, `1.`, unknown escapes), is gone.

### Tools and model traits

- `GET /v1/models` and `Fornax.models()` say which chat models call tools and think: `"capabilities": ["chat", "tools",
  "thinking"]`, the same traits in-process and through `Fornax.open()` against a server
  ([#388](https://github.com/liberation-data/fornax4j/issues/388)). They are read from the GGUF's chat template by
  llama.cpp, from its header alone (no weights, no backend started), once the model is downloaded: `tools` for a template
  with a tool-call format, `thinking` for one that can be told to think. Listing models now loads the llama engine
  library to read them, which on a GPU build runs its GPU device check (it starts no GPU backend). **Behaviour
  change:** tools are no longer silently dropped. A chat request with tools for a llama.cpp model whose template has
  no tool-call format (a ChatML or Llama-2 template, for example) goes through the generic format (next entry), and one
  whose template can't be read is refused (a 400 on `tools` from the server, an `IllegalArgumentException`
  in-process). A request whose `tool_choice` is `"none"` isn't refused.
  `thinking` is what llama.cpp says the template accepts (thinking on or off), except where Fornax4j's catalogue knows
  better: `qwen3-4b` (Qwen3 4B Instruct 2507) has a template that takes it but doesn't think, so it doesn't list
  `thinking`; a GGUF that isn't the catalogue's keeps llama.cpp's answer.
- A llama.cpp chat model whose template has no tool-call format calls tools through Fornax4j's generic format, in
  `Fornax.open()`, Fornax4j Server and `LlamaModel.chatJson`, rather than being refused or dropped
  ([#389](https://github.com/liberation-data/fornax4j/issues/389)): Gemma 2, Llama 2, TinyLlama and a GGUF with no
  template (ChatML), for example. llama.cpp's own reading of the template says which (its autoparser finds no tool
  format), as for `tools`. The tools become a JSON schema the reply is held to, a call to one of them or an answer,
  with a system note listing them; a call comes back as `tool_calls`, finish reason `tool_calls`, and earlier calls and
  results go back as text (in a request that calls no tools too), so a template that wants user and assistant to take
  turns still renders. Such a model lists `tools` and a new trait, `generic_tools` (`Capability.GENERIC_TOOLS`), in
  `GET /v1/models` and `capabilities()`. It does less than a template's own format: one call a turn, the answer
  delivered in one piece at the end rather than streamed, and tools with a response schema are refused (a 400 on
  `tools`, an `IllegalArgumentException` in-process). A reply cut off by `max_tokens` before its call or answer is
  complete is a failure that says so (finish reason `length`; a 400, an `IllegalArgumentException` in-process), not
  the JSON written so far. A model whose template can't be read is still refused tools. `LlamaModel.chatJson` takes
  the same path, so it no longer drops tools on such a template either (a reply cut off there is an
  `IllegalStateException`, as its other engine failures are, and one stopped by `cancel()` a `CancellationException`).
- With `fornax.isolation=process`, GGUF headers are read in a short-lived helper process, not in the application's JVM
  ([#398](https://github.com/liberation-data/fornax4j/issues/398)): a listing's chat-template reads (`tools`,
  `thinking`) and the server's KV cache sizing. A template is untrusted input, and a parser crash or hang now takes
  down the helper; that file is then unreadable until it changes. The helper opens the engine library without the GPU
  check, so listing models no longer reaches the GPU driver from the application's JVM.

### Fornax4j Server

- Fornax4j Server loads, unloads and pins models on request ([#397](https://github.com/liberation-data/fornax4j/issues/397)):
  `POST /v1/models/{id}/load`, `POST /v1/models/{id}/unload`, `POST /v1/models/{id}/pin` and
  `DELETE /v1/models/{id}/pin`, for models already on disk (never downloaded: one that isn't is a 404, as is a reference on a branch or tag, `@main`,
  whose file only the Hub can name; one no route here runs, such as an image set that edits a picture, is a 400). A load or pin
  unloads nothing to make room, and one that doesn't fit, or a pin past the pin cap, is a `409` (`insufficient_memory`)
  naming the models that hold the memory. An unload waits for the model's running requests, and unpins it; an unpin
  leaves it loaded; a web page `--cors` allows may send the `DELETE` (its preflight allows it). Each answer is the model's listing, and every error has `id` and `pinned` beside `error`.
  `GET /v1/models` gives each model's `resident_bytes` and `pinned`. Pinned models
  take at most `--pin-cap-gb` together (`FornaxServer.Builder.pinCapBytes`; by default half of `--budget-gb`, as
  before); a cap over the budget is refused at start. `LocalRuntime.Settings` has `pinCapBytes` after `budgetBytes`,
  and its constructor without it still gives half the budget. For this,
  `LocalRuntime` has `load(Found)` and `pin(Found)`, a constructor that takes the `MemoryReader` its pool's floor is
  held against (a test's made-up machine), and a provider registers `LocalRuntime.Leases` (a lease by
  `Admission`, and a pin) where it registered a function; `LocalModels` has `findDownloaded`, `downloaded`, `pin`, and
  a `lease` that takes an `Admission`; `ModelRef` has `onBranch`.
- `fornax server --load on-request|explicit` (`FornaxServer.Builder.loading`): with `explicit`, a request loads nothing
  ([#397](https://github.com/liberation-data/fornax4j/issues/397)). A request of any kind for a model on disk but not
  loaded is a `409` (`model_not_loaded`, `x-should-retry: false`) whose body has `id`, `pinned` and `size_bytes` (what
  loading it takes) beside `error`, and only `POST /v1/models/{id}/load` and `/pin` load a model (the `-m` models still
  load at start). A request for a model being loaded waits for that load. Nothing is downloaded for a request then,
  `--allow-downloads` or not: a model not on disk is a 404 that says to download it. `on-request`, the default, is as
  before. `GET /health` says which: `{"status": "ok", "load": "on-request"}`. For this, `LocalRuntime.Settings` has
  `loading` (`LocalRuntime.Loading`) after `allowDownloads` (its constructor without the pin cap loads on request),
  and `LocalRuntime` has `forCall` and `callAdmission`, through which every provider call finds and leases its model.
- Fornax4j Server's pins outlast a restart ([#397](https://github.com/liberation-data/fornax4j/issues/397)): they are
  saved in its data directory as `pins.json` after every pin and unpin, and every unload of a pinned model (written to
  a temporary file and renamed into place), and pinned again at start, before the `-m` models load (pins win the
  budget: an `-m` model that doesn't fit beside them fails the start, naming the pinned models that hold the memory)
  and before it listens, with either `--load`. Pins are absolute, so the file keeps what was pinned: a saved pin that
  can't be honoured at start (a model not on disk, as on a disk not mounted, a name that names nothing, one over the
  pin cap or the budget, a load that fails) is logged and kept, and the server starts without it; it is pinned at the
  next start that can, and `GET /v1/models` lists it as `pinned` and `not_loaded` while its model is on disk, as every
  model route's answer says `pinned`. A load of it (`POST /load`, a request's load with `--load on-request`, an `-m`
  model) is a pin, with the pin cap and the budget, so the pin is honoured as soon as it can be; if the pin fails, the
  load fails (a `409`, or the start for an `-m` model) and the pin stays saved. Only an
  unpin or an unload lets a saved pin go, and for a saved pin whose model isn't on disk or isn't known, either answers
  `200` (the model as listed, else `{"id", "pinned": false, "state": {"status": "not_loaded"}}`) instead of a `404`.
  An unreadable file is logged, and the server starts with nothing pinned. A save that fails is logged as a warning;
  the route still answers 200. `fornax server --data-dir DIR` sets the directory (default `FORNAX_DATA_DIR`, else
  `fornax/server` in `~/Library/Application Support` on macOS, `%LOCALAPPDATA%` on Windows, `$XDG_DATA_HOME` or
  `~/.local/share` elsewhere); `FornaxServer.Builder.dataDir` in Java, which saves nothing without one. For this,
  `LocalRuntime` has `savedPins` and `pinsOnCall`, through which every provider call pins such a model before it
  leases it, downloaded first if need be.
- Fornax4j Server runs chat and embeddings on the in-process providers too: fornax-llama's `LlamaProvider`, or, when
  its language engine is jitllm, fornax-jitllm's new `JitLlmProvider` (which only the server makes: jitllm has no
  `Fornax.open()` plan yet, so it isn't found through `ServiceLoader`). The server now loads no model itself, and every
  route has one implementation with the in-process side. Chat requests and replies are unchanged: the same JSON, tool
  calls and reasoning, the same errors (`context_length_exceeded` included), and with `--parallel` each request still
  has a slot of its own, so a client that hangs up stops only its own request. One change a client can see: an
  embedding the engine refuses (a text longer than the context) is still a 400 on `input`, but its message no longer
  starts with the engine's code (`llama embed failed (rc=2): `), as the in-process side has always given it; the
  server's log keeps the whole message. Stopping the server now stops an embedding under way too, rather than waiting
  for it.
- Fornax4j Server runs `/v1/images/generations`, `/v1/audio/speech` and `/v1/audio/transcriptions` on the same
  in-process providers that `Fornax.open()` gives a Java caller (fornax-sd's, fornax-tts's and fornax-whisper's), over
  one `LocalRuntime` made from the server's options, so each of those capabilities has one implementation. Requests and replies
  are unchanged, byte for byte: the same PNGs, the same WAV, the same errors. Stopping the server now stops an image or
  a transcription under way, as it stops a chat, rather than waiting for it to finish (speech, which the engine
  decodes in one go, is still waited for).
- Fornax4j Server's streamed chat says when a request loads its model, in SSE comments before any data:
  `: fornax loading` as the load begins, and `: fornax loaded 3.214` (its seconds) once it is done. OpenAI's clients
  skip comments, so they see no change; fornax-api's client reads them as the load's deltas. The stream's status now
  goes out as the load begins, so a model that fails as it loads is an error event in the stream, as one whose load
  took longer than the first keep-alive already was; a model the server won't load at all is still refused with a
  status. Replies that aren't streamed are unchanged.
- Fornax4j Server streams a reasoning model's thinking as it is generated, as `reasoning_content` deltas before the
  content, rather than whole after it (jitllm, which doesn't stream it, still sends it whole). The streamed reply's
  content, tool calls and the rest are unchanged.
- Fornax4j Server proves to a client that holds an API key that it is the server the client started, not another
  process that took its port (#382). A client sends `X-Desk-Challenge: <nonce>.<mac>`, a fresh 16-byte nonce and its
  HMAC-SHA256 under K, the SHA-256 of the key, labelled `fornax-challenge.v1.`; a server holding that key's hash (from
  `--keys` or `--api-key`) answers on every response to the request, refusals, errors and streams included, with
  `X-Desk-Attestation`, the nonce's HMAC under K labelled `fornax-attest.v1.`, and `Cache-Control: no-store`. It is
  Desk's hosted-backend scheme with Fornax4j's labels. The mac is compared with every key's in constant time, with no
  early exit. A missing, malformed, doubled or wrong challenge gets no answer and the request is served as usual, as
  does one refused for its `Host` or `Origin`, or sent to a server with no keys or a keys file it can't read, or made
  with a revoked key. It isn't authentication: a request still needs its bearer token, and a client can check the
  server before sending its key, as a request with the challenge alone is refused and answered, then send the key on
  that kept-open connection, which a process that took the port can't be on. Since K is the hash
  the keys file stores, a leaked keys file still grants no access, but lets its reader impersonate the server to
  clients that check attestation: keep it private. The guide's "Checking it's your server" has the scheme and test
  vectors. Every server-sent-events stream, Fornax4j Server's and Fornax Studio's, answered or not, now says
  `Cache-Control: no-store, no-transform` rather than `no-cache, no-transform`, as no stream is ever reused.
- Fornax4j Server takes named API keys: `fornax server --keys FILE` (or `FORNAX_KEYS_FILE`, or
  `FornaxServer.Builder.keysFile(Path)`), a file that `fornax server keys add NAME`, `revoke NAME` and `list` manage.
  `add` makes a key (`fxk_` and 32 random bytes) and prints it once; the file holds each key's name, SHA-256 and date,
  never the key, so a leaked file grants no access, but it lets its reader impersonate the server to clients that
  check attestation (above): keep it private. The server re-reads the file at most once a second, by a hash of its
  content, so a revoked key is refused without a restart (a request under way runs to its end). An authorised
  request's log line ends with `key=NAME`, and a refused one logs `refused: invalid API key` with the caller's
  address; the header, the key and its hash are never logged. It fails closed: an empty file refuses every request, a
  bad one stops the server at start with the reason, and one that turns bad while it runs makes every request a 503
  until it is fixed, as does a look at it that hangs for 5 seconds; a file over 1 MiB is malformed. On POSIX, the
  server refuses to start with a file, or its directory, that its group or others may write, and warns when they may
  read it. `add` and `revoke` flush the directory after their rename, refuse a keys file that is a symbolic link, open
  their lock file without following a link, and, on POSIX, work only in a directory the user running them owns and no
  one else may write (keep the file in one such as `~/.config/fornax`, 0700). A keys file whose directory, or any
  directory above it up to `/`, can be written by group or others (sticky ones such as `/tmp` aside) stops the server
  from starting, and `add` and `revoke` refuse it; so does a keys file, or a directory or link on its path, owned by
  someone other than root or the server's user (for `add` and `revoke`, the user running them), as sshd's StrictModes
  does. A keys file must be a regular file, owned by root or the server's user. `add` won't make a missing directory
  inside one its group may write (under a umask of 002, `chmod g-w ~/.config` first), and works in the checked
  directory by its file descriptor, so a rename on its path can't redirect the write. `--api-key` still works, alone
  or with `--keys`, as a key named `default`, now held only as its SHA-256. New public type: `ApiKeys`. Not yet:
  expiry, scopes, throttling of wrong keys, and cutting off a request under way when its key is revoked.
- `fornax server --progress-file F` writes how far its start has got to `F`, for an app that starts it and shows a bar
  until the URL is printed ([#395](https://github.com/liberation-data/fornax4j/issues/395)):
  `{"schema":1,"done":D,"next":N}`, replaced whole (written beside it, then renamed) after each step, with
  `0 <= D <= N <= 1` and neither going down. The steps (the JVM's start, the server made, each `-m` model downloaded
  if need be and loaded) are weighted by measured seconds; a download follows its bytes, and a llama.cpp load its own
  report. The last report, `D = N = 1`, is written just before the URL; a start that fails leaves its last one. The
  format is Embabel Worlds' startup bar's. `FornaxServer.Builder.preloading` tells a listener which `-m` model loads,
  and how far it has got. Each model in `GET /v1/models` now has `state`: `{"status": "loaded" | "loading" |
  "not_loaded"}`, with `progress` from 0 to 1 while llama.cpp loads a language or embedding model, so an app can show
  a load any client started; `loaded` is kept, `true` exactly when the status is `loaded`. `ModelPool.Entry` has two
  more components, `loading` and `loadFraction`, so code that constructs one needs them.
- `fornax server --exit-on-stdin-eof` stops the server when its stdin ends, so that an app that starts it as a child
  process, with a pipe to its stdin, doesn't leave it running (holding its port and its models) when the app is killed
  ([#383](https://github.com/liberation-data/fornax4j/issues/383)). What is written to stdin is ignored. At the end of
  stdin it logs `stdin closed: shutting down`, stops as Ctrl-C does and exits with status 0. On Linux and macOS a stdin
  that is a terminal, `/dev/null` or a file is refused at start, with the reason; on Windows stdin isn't checked.
  Without the flag nothing changes.

### Memory and models in-process (fornax-core)

- `ModelPool` pins models, and refuses a load it can't make room for instead of going over its budget blindly
  ([#397](https://github.com/liberation-data/fornax4j/issues/397)). `pin(key, sizeBytes, loader)` loads a model if need
  be and keeps it loaded, idle or not, until `unpin(key)` or `unload(key)` (which unpins it); pinned models may take at
  most the pin cap, half the budget by default. `acquire` takes an `Admission`: `ON_DEMAND`, as before, `STRICT` (an
  explicit load: nothing is unloaded for it, and it must fit in the budget and keep the floor) or `EXISTING` (a loaded
  model only, else `NotLoadedException`). `ModelPool.Entry` has one more component, `pinned`, so code that constructs
  one needs it. `new ModelPool(budget, idleTimeout, floorBytes, pinCapBytes)` chooses the floor and the cap. Fornax4j
  Server answers a load that doesn't fit with a `409`, code `insufficient_memory`, and Studio with a `409` too.
  **Behaviour change:** pinned models are never unloaded to make room or for being idle, and a load that doesn't fit
  once idle unpinned models are unloaded now goes over the budget only if the machine's free memory, less the model,
  stays at or above the free-memory floor: an eighth of its memory and at least 16 GiB, but at most a quarter of it
  (`ModelPool.defaultFloorBytes()`: 4 GiB on a 16 GiB machine, 8 on 32, 16 on 64 and 128, 32 on 256).
  Otherwise, or where free memory can't be read, it throws `NoRoomException`, which says what is needed, what is free
  and which models hold the rest, pinned ones included. Before, it went over the budget whatever the machine had left.
  **Behaviour change:** `unloadAll()` leaves pinned models loaded and pinned; `unloadAll(true)` unloads and unpins them
  too, as `unloadAll()` did. Closing a pool still unloads everything. Studio's `POST /api/models/unload` with
  `{"id": "*"}` keeps pinned models, and takes `"includePinned": true` to unload them too. A pool whose budget is over
  the machine's memory less the floor logs a warning when it is created, once per process for a budget and floor
  (Fornax4j Server's at start, for its `--budget-gb`): loads within the budget aren't held to the floor, so they can
  leave less than it free.
- The in-process providers share a `LocalRuntime` (fornax-core), on which Fornax4j Server runs its routes (above):
  one `ModelPool`, one `LocalModels` and the async threads, made from one `Settings` record (hub, budget, idle
  timeout, context size, `parallel`, the models it starts with, downloads, wording, pulls, log). `Fornax.open()` gives
  none, and its providers get `Settings.defaults()`, which are the settings they had before (a 24 GB budget, 15 minutes
  idle, an 8192-token context, one slot, downloads on first use). A server makes its own and puts it in the providers'
  shared state first (`SharedState.put`). Only the logger has changed: "downloading" and "loading" lines go to
  `System.Logger` `org.liberationdata.fornax.LocalRuntime` rather than each provider's own. A call whose model the lookup
  refuses (a name of another kind, a file that isn't a GGUF) throws `ModelRefusedException`, still an
  `IllegalArgumentException`, so it can be told apart from a fault in the rest of the request. `InProcessProvider` has
  `slots(found)` and `extraBytes(found)` for the lease, and fornax-llama's provider counts a chat model's slots and their
  KV cache as the server does: the rule is now one class, fornax-llama's `ChatSlots`.
- New in fornax-core: `LocalModels`, which finds a model by name (catalogue alias, reference or path), says what it is
  for, downloads it when allowed and leases it from a `ModelPool`, and `UnknownModelException`, for a name that names
  nothing here. They were the server's own; the engine modules' local providers for `fornax-api` (#324) use them too.
  The server's behaviour is unchanged.

### Fornax Studio's backend

- Fornax Studio's backend (`fornax-studio-server`) runs a model on a Fornax4j Server when one is set
  (liberation-data/fornax-studio#67): `FORNAX_SERVER` and `FORNAX_API_KEY` in its environment, the names
  `Fornax.open()` reads, with `FORNAX_STUDIO_PLACEMENT=provided|settings` saying who chose them. Provided (the default
  with `FORNAX_SERVER` alone: an app such as Worlds, or a headless run) is shown as not Studio's to change, and a
  server that can't be used stops the backend at start. One chosen in Studio's Settings that can't be used (not a URL,
  or a key for plain http to another computer) leaves the backend running, `GET /api/placement` saying `valid: false`
  and the problem in fixed words, and chat, tools and Inspect a 409 naming it (`"code": "server_unusable"`), never a
  run here.
  Any other marker stops the backend. Chat, the tool-calling demo and Inspect go through fornax-api's
  `Chat`: a model the server serves (by the catalogue's name, or the Hugging Face reference the server was started
  with) runs there, each reply saying where (`ranOn`), and any other is refused, never run on this computer (#417,
  below). The server's load streams the same loading and loaded status as a load here, and the reply is timed from
  it, as one here is. A server that can't be reached, refuses the key (not tried again), fails, doesn't list its models within 30 seconds or
  answers with something that isn't a list of them is the request's error, naming it (a 502 before the stream), and
  nothing runs here instead (fornax-api's `Fornax.models()` now fails on such a list too, rather than taking it for
  none). Without a server, `FORNAX_LOCAL=off` refuses every model. New routes: `GET /api/placement` (where models
  run, whether the app that started the backend provided the server, whether it can be used, never the key) and
  `POST /api/placement/check` (asks a server for `/v1/models` and says whether it answered, refused the key, or how
  many models it serves, warning of plain http to another computer, in fixed words: never the key or the server's
  own). The key and the studio's secret aren't given to ffmpeg. Images, songs, video and transcription aren't supported
  with a server yet ([#417](https://github.com/liberation-data/fornax4j/issues/417)).
- With a Fornax4j Server, Studio's backend runs nothing on this computer, whatever `FORNAX_LOCAL` says
  ([#417](https://github.com/liberation-data/fornax4j/issues/417)). Chat, the tool-calling demo and Inspect with a
  model the server doesn't serve (or doesn't serve with the traits asked for) answer
  `409 {"error": "<model> is not served by <server>; nothing ran on this computer instead", "code": "model_not_served"}`
  rather than running it here; Inspect's reading model must be served there, and the model that fills its JSON schema
  is the first vision model the server serves, whether or not it is downloaded here (a server that serves none is the
  same 409, naming it). Every such 409 from the placement now carries a `code`: `server_unusable` for a server set in Settings that
  can't be used, `model_not_served`, and `server_provided` for `POST /api/placement/check` with a provided server.
  Without a server, `FORNAX_LOCAL=off` is still a 400. What has no remote path yet is refused too: images, songs,
  video, transcription, loading, unloading and pinning models, downloading them, and setting the Hugging Face token
  each answer
  `409 {"error": "Not supported in server mode yet", "code": "not_supported_in_server_mode", "feature": "<key>"}`
  before the request is read. That holds for a server provided by the app (a hosted Studio's too) and for one set in
  Settings, usable or not. `GET /api/placement` gains `features`, the one table both the routes and the page go by:
  `chat`, `tools`, `inspect`, `image`, `song`, `video`, `transcription`, `load`, `pull` and `hubToken`, each `server`,
  `local` or `unsupported`. **Behaviour change:** a model the server didn't serve, and these, ran on this computer
  with a server set before.
- Studio's `POST /api/placement/check` does less: it only checks the server being saved in Settings, asking it for
  `<url>/v1/models` and nothing else; the answer must begin within 5 seconds, and the whole check take 10. It isn't
  available when the server is provided (`FORNAX_STUDIO_PLACEMENT=provided`, or `FORNAX_SERVER` alone), as Settings
  can't change it then: the route answers 409 (`"code": "server_provided"`) and asks no server. A URL with user info, a query or a fragment is a
  400, and the check asks the URL as written, as the backend will. Redirects aren't followed: a 3xx is reported as the
  server's answer, so the key goes only to the server named. The reply still holds only the fixed messages, never the
  server's body. A server URL with user info, a query or a fragment is now refused wherever it is set, as the check
  refuses it, rather than used and shown without them: saved in Settings, the backend starts invalid with that problem
  (chat, tools and Inspect a 409); provided, it stops the backend at start. A provided server that can't be used
  stops the backend in fixed words that never repeat the URL, and so never a password in it.
- Studio's backend answers a model the memory budget has no room for with
  `409 {"error", "code": "insufficient_memory"}`, its words still naming the models that hold the memory, so every 409
  from its routes carries a `code` ([#430](https://github.com/liberation-data/fornax4j/issues/430)).

### Catalogue

- `gpt-oss-20b` is in the catalogue (`LlamaModel.Weights.GPT_OSS_20B`, ggml-org's MXFP4 GGUF, 12 GB, Apache-2.0): a
  chat model that calls tools and fits a 16 to 24 GB machine, between Qwen3 4B and gpt-oss-120b. It reasons first, for
  as long as its reasoning effort says, as gpt-oss-120b does
  ([#344](https://github.com/liberation-data/fornax4j/issues/344)).
- Qwen3.8 27B is in the catalogue as `qwen3.8-27b` (alias `vision:qwen3.8-27b`, `LlamaModel.Weights.QWEN3_8_27B`, #345):
  a dense 27B model with images, Q4_K_M with a Q8_0 mmproj, about 20 GB, for 32 GB machines. `fornax chat`,
  `fornax see` and Studio's Inspect window take it. Unlike Qwen3.5, it reasons briefly before it answers, so thinking
  stays on by default.
- Gemma 4 E4B is in the catalogue as `gemma4-e4b` (alias `vision:gemma4-e4b`, `LlamaModel.Weights.GEMMA4_E4B`, #346):
  Q8_0 with a Q8_0 mmproj, about 10 GB of GPU memory (about 12 GB hearing audio). It is the first model in the catalogue that takes images and audio both:
  `Message.user(text, audio)` asks it about a recording (`supportsAudio()` and `supportsVision()` are both true).
  `fornax chat`, `fornax see` and Studio's Inspect window take it. See Speech to text.
- Qwen3-Coder 30B-A3B Instruct is in the catalogue as `qwen3-coder-30b` (`LlamaModel.Weights.QWEN3_CODER_30B`, #349):
  a coding model that calls tools, Q4_K_M, about 17 GB on the GPU, for 32 GB machines. It answers without reasoning
  first. `fornax chat` and `fornax server` take it.
- Tencent's Hy-MT3 translation models are in the catalogue as `hy-mt3-1.8b` and `hy-mt3-7b`
  (`LlamaModel.Weights.HY_MT3_1_8B`, `HY_MT3_7B`, #352): 102 languages, Q4_K_M, about 1.3 and 5 GB, Apache-2.0.
  They are chat models asked to translate in their card's form; the Language models guide shows it.
- Two small document OCR models are in the catalogue (#360), about 1.4 GB and 1.1 GB with their mmproj, both from ggml-org:
  `glm-ocr` (GLM-OCR 0.9B, MIT, `LlamaModel.Weights.GLM_OCR`), which takes a task prompt such as "Text Recognition:",
  and `lightonocr-2-1b` (LightOnOCR-2 1B, Apache-2.0, `LlamaModel.Weights.LIGHTONOCR_2_1B`), which writes a page as
  markdown with its tables as HTML. `fornax see` gives GLM-OCR "Text Recognition:" and LightOnOCR the page alone when
  no question is given.
- bge-m3 (BAAI, ggml-org's Q8_0 GGUF, 0.6 GB, MIT) is an embedding model Fornax4j knows by name, for retrieval across
  languages: `LlamaModel.Weights.BGE_M3`, `fornax.embedder("bge-m3")`, and `"model": "bge-m3"` on Fornax4j Server's
  `/v1/embeddings`. It is pinned to the commit it was checked at, with its file's sha256, as a catalogue model is
  ([#347](https://github.com/liberation-data/fornax4j/issues/347)): `Weights` has a `revision` and `sha256` for that,
  `Weights.BGE_M3.downloadCommand()` gives the `--revision`, a first-use download is checked against the sha256, and
  the same file under another commit, linked to its blob, counts as downloaded. `LocalRuntime.Settings` and
  `LocalModels` take the hashes as `embeddingSha256`, beside `embeddings` (`LocalRuntime.EMBEDDING_SHA256` by
  default). `HfCache` finds and fetches a file by its `ModelSet.Source` (`find(Source)`, `find(Path, Source)`,
  `require(Source)`, `downloadCommand(Source, Source...)`), and `LocalModels.embeddingFile(name)` is public. An
  embedding model known by name is now taken for embeddings even when its name doesn't contain "embed", and
  `LocalRuntime.EMBEDDINGS` keeps its order. An application's refusal of one that isn't downloaded now says
  `fornax pull` with its reference, which `fornax pull` takes, rather than its name, which it doesn't
  (`qwen3-embedding-0.6b`'s too). For that, `LocalModels.Wording.howToServe` is now a `BiFunction` of the model's
  name and the name it is downloaded by, which `fornax pull` takes (its reference, for an embedding model known by
  name; else the name): a caller with its own `Wording` takes `(name, download) -> ...` where it took `name -> ...`.
  jitllm has no BERT models, so Fornax4j Server on `--engine jitllm` refuses an embedding model whose GGUF says it is
  one (bge-m3) as a model it doesn't run, a 400 on `model` naming the llama.cpp engine, at start or on the request,
  rather than failing to load it with a message about vision models.
- Silero VAD v6.2.0 is in the catalogue as `silero-vad` (ggml-org/whisper-vad, under 1 MB, MIT), a new kind,
  `ModelSet.Kind.VAD` ("voice activity detector"), so `fornax pull silero-vad` fetches it, pinned like the other
  models. `fornax transcribe --vad` has Whisper hear only the speech it finds, pulling it first if need be, so long
  silences are skipped and not heard as words; it is refused with Qwen3-ASR. From Java it is
  `WhisperModel.Options.withVad(VadWeights.SILERO_V6_2_0)`, as before
  ([#353](https://github.com/liberation-data/fornax4j/issues/353)).
- `sam2.1-tiny` and `sam2.1-small` are pinned at onnx-community's commits that add a model card stating Apache-2.0
  (`b903491` and `e0218ac`); every model file is the same as at the old commits, so nothing downloads again.
  `grounding-dino-tiny`'s pinned commit already stated it. `ModelCatalog.ONNX_COMMUNITY_LICENSE` now says the
  conversions state Apache-2.0 themselves.

### Engines

- stable-diffusion.cpp is pinned at 6f3aac6 (#315). `DiffusionModel.onProgress` now hears the sampling steps only, one
  call per step: loading the weights no longer comes through it as hundreds of "steps" with their own count.
- stable-diffusion.cpp's engine log printed warnings by default, and `FORNAX_VERBOSE` printed its verbose lines too:
  Fornax read its levels as 0 debug, 1 info, 2 warn, 3 error, where they are 0 debug, 1 verbose, 2 info, 3 warn,
  4 error. By default only errors print now, and `FORNAX_VERBOSE` shows info and up. `Sd.SD_LOG_DEBUG` to
  `Sd.SD_LOG_ERROR` name the levels a log sink gets (#376).
- `Upscaler` stops an upscale part way: `cancel()`, or cancelling `upscaleAsync`'s future, stops it at its next tile,
  and the call throws `CancellationException` ([#377](https://github.com/liberation-data/fornax4j/issues/377)). Before,
  a pass that had started always ran to the end, and `close()` waited for it; now `close()` stops it the same way, then
  waits. Smaller tiles (`new Upscaler(path, tileSize)`) stop sooner. A Fornax
  patch to stable-diffusion.cpp adds `sd_upscaler_cancel`, its `sd_cancel_generation` for an upscaler.

### Fixes

- A cancel always ends a `DiffusionModel` or `Upscaler` call with `CancellationException`
  ([#422](https://github.com/liberation-data/fornax4j/issues/422)). A cancel arriving just as a run began could make
  stable-diffusion.cpp give up as busy, and the call threw `SdException` ("context is busy") for a call that was being
  cancelled.
- A `json_schema` request to TinyLlama-1.1B-Chat failed with "Unexpected empty grammar stack after accepting
  piece: |". llama.cpp's grammar prefill dropped the first token of the generation prompt, which there held the
  prompt's first `<` with a space its SentencePiece tokenizer adds. A llama.cpp patch keeps that character, so the
  request answers. Other models whose tokenizer adds a space prefix and whose generation prompt starts with plain text
  may have failed the same way ([#403](https://github.com/liberation-data/fornax4j/issues/403)).
- Fornax4j Server answers a transcription in a language whisper doesn't know (`param: language`), or of audio too long
  to resample to 16 kHz (`param: file`), with a 400, where it was a 500: the request's fault, as it is in-process.
- The CLI's distribution zip (`fornax-cli-<version>-<platform>.zip`) has the repository's `LICENSE` and `NOTICE` at its
  top, beside `bin/` and `lib/`, so whoever bundles it has them to pass on, as Apache-2.0 asks
  ([#325](https://github.com/liberation-data/fornax4j/issues/325)).

## 0.3.5 (2026-12-05)

- `DemucsModel.cancel()` and `close()` stop a separation within the segment being computed on the CPU and on Metal,
  through ggml's abort callback, instead of after it: a segment takes seconds (#314). On Vulkan and HIP it still stops
  between segments. On Metal this needs a ggml fix (patch 0015): with an abort callback set, ggml-metal committed only
  the first two command buffers of a graph, so a graph split into more than two command buffers never finished.
- The OpenAI server's `GET /v1/models` says what each model does (`capabilities`: none for one every request would be
  refused for), and, from the GGUF's header without loading it, a language or embedding model's trained context
  (`context_length`) and an embedding model's width (`dimensions`), so a client can pick a model and size a vector
  store before the first request. A field the file doesn't state, or whose header is damaged, is left out. New in
  fornax-core: `ModelFacts` (#192).
- `fornax server` (and jitllm's `chatJson`): `reasoning_effort` `"none"` or `"minimal"` turns thinking off, as
  `enable_thinking: false` does, when the request has no `enable_thinking` of its own (which still wins). For OpenAI
  clients that can't send `enable_thinking` (#311). The server now takes `"none"` as an effort. `ChatThinking.of` in
  fornax-llama reads a request this way for both.
- `LlamaModel.cancel()` and `close()` stop an embed or rerank within the batch being computed on CPU, through
  llama.cpp's abort callback, instead of after it: one batch can be a whole call and take seconds (#308). On a GPU a
  batch still runs to its end, which is quick. `fornax_llama_cancel` in the native shim.
- `fornax server` tells an embedding model by its GGUF header, not its name: `-m bge-m3.gguf` is now loaded and listed
  for embeddings, and a reranker or chat model with "embed" in its name isn't. The name still decides for a header without
  a pooling type (#217). Studio's Chat leaves out embedding models and rerankers by the same header. `GgufHeader` (in
  `org.liberationdata.fornax.hub`) reads a GGUF's metadata, and `FornaxHub.cached(ref)` finds a reference's file in
  the cache without the network.
- `Options.withReasoningEffort`, and `--effort` in `fornax chat` and `fornax see` (#158).
- Larger chat and vision models in the catalogue, pinned like the rest: Qwen3.5 4B and 9B (thinking off by default in
  `fornax chat`, `fornax see` and Studio's Inspect window, as they can reason until the token limit), Gemma 4 26B-A4B
  (32 GB machines), Inkling-2-Mini (about 32 GB) and gpt-oss-120b (about 65 GB) (#149, #150, #151, #158).
- Every kind of model has one name in words, `ModelSet.Kind.noun()` (and `aNoun()`), used by the CLI, the server and
  the hub's messages alike: a vision model (Qwen3-VL, MedGemma) is now "a vision-language model", and a Whisper model
  "a speech-to-text model" everywhere. `VisionWeights.kind()` names a vision model's kind: "object detector",
  "segmentation model".
- The catalogue has detection and segmentation models, for ONNX Runtime: `grounding-dino-tiny` (`Kind.DETECTION`), and
  `sam2.1-tiny` and `sam2.1-small` (`Kind.SEGMENTATION`). `fornax pull` fetches them; `fornax server` neither serves
  nor lists them (`ModelCatalog.hasServerEndpoint(kind)` says which kinds it does). A `switch` over `ModelSet.Kind`
  with no `default` needs cases for the two new kinds.
- `fornax-onnx` detects and segments: `GroundingDino` finds what a list of labels names in an image (a `Detection`: label,
  score and `Box` each), and `Sam2` masks what a box holds (a `Mask`, which gives areas in square metres and how much of
  one mask another covers). Both open from `VisionWeights`, their files checked against the catalogue's pins
  (`downloaded()` and `downloadCommand()` as other engines' weights have them); `Rgb` decodes an image within `Limits`
  and prepares it as Hugging Face's processors do. `OnnxModel.read` reads a small pinned file, and
  `WordPiece.fromTokenizerJson` takes a tokenizer's text. fornax-core's `GreyLevels` reads a grey image's stored levels
  (16-bit ones by their high byte), and an image's RGB bytes with them, for `Rgb` and fornax-sd alike.
- On a Mac, a language model that needs more than reads as free now is loaded with a notice instead of being refused:
  macOS counts the pages of a model file Metal has mapped as in use, so its free figure may read low. Only a model over
  all the Mac's memory is refused there; Linux refuses both as before. Memory is now read by one `MemoryReader` in
  fornax-core, with a reader per OS (Linux, macOS) and per kind of GPU (amdgpu's counters, or a GPU that has the
  system's memory), each saying how far its free figure can be trusted. Fornax Studio's GPU meter and fornax-bench's
  peak GPU memory and machine description read through it, in place of their own copies; what they report is the same.
- An `HF_ENDPOINT` that can't be used is refused with what is wrong with it: no host, or an `@` after the host (percent-encode
  a `/`, `?` or `#` in the password). The message still doesn't repeat the value.
- A worker answers pings while it copies a big call in, so a copy that takes longer than the heartbeat's timeout no longer
  gets the worker killed. What it copies in, it acts on in the order it was sent.
- A call to a worker is copied on its caller's thread, so a worker's pings, and cancels of other calls, go out however
  long a big call's copy takes, and a worker that has stopped is killed meanwhile. A cancel that comes while its call is
  still being copied goes after it.
- `Worker.Options` refuses a heartbeat that isn't shorter than its timeout, or isn't longer than 0: with one, a worker
  could be killed between two pings. A timeout too long to count in nanoseconds is taken as never; it used to stop the
  heartbeat. A cancel that can't be sent to a worker (for want of memory) is logged as a warning: its call runs to its end.
- A big call or answer between Fornax and a worker that fails before it is sent (the memory runs out, say) gives back the
  shared memory it took. A shared-memory slot used to stay taken for good, and a temporary file be left behind.
- The error a failed model gives is a `ModelFailedException`, an `IllegalStateException` as before. `LlamaModel`, `TtsModel`,
  `WhisperModel`, `DemucsModel`, `AceStepModel` and `Yue2Model` are `FailableModel`s: `failed()` says whether one has
  failed, `failure()` with what, and `keepsMemory()` whether its close kept its memory (only when the close itself failed
  part-way, as on a lost device; otherwise close frees a failed model as any other). `ModelPool`, and so `fornax server`,
  closes a failed model and loads it anew on the next `acquire`. Memory a close kept counts against the budget until the
  process ends, and a key that kept it twice, or too much kept in all, is refused. Once a failure says the device was
  lost, the pool loads nothing more: each `acquire` that would load says so, with the backend's message. The server
  answers these 503 `model_failed`, with `x-should-retry: false`. An isolated model's worker is ended, and the next call
  loads the model in a new one; a device lost in a worker, on a call or a load, is the worker's, and doesn't stop loads in
  yours. A worker whose other models are still busy is retired: every new call, the failed model's too, goes to a new
  worker at once, and the old one ends when its calls have returned, so models whose calls never pause can't keep a
  failed one refused.
- `NativeLibrary.optionalFunction(symbol, descriptor)` binds a function as `function` does, but gives an empty
  `Optional` when the library hasn't the symbol, instead of throwing `UnsatisfiedLinkError`: for a symbol only some builds
  or versions of a library export. fornax-sd uses it to read `fornax_compute_lost` from a libstable-diffusion that has it.

### Security

These close the findings in the advisories published with this release. Each line names its advisory. Published with
them, late: GHSA-x7hg-9j8m-hgxq, for a fix already in 0.3.3 (after running out of GPU memory for a computation, the next
call could end the process).

- A model whose computation failed part-way refuses every later call with an error until it is loaded again, so none of
  the failed call's work goes into a later call of its own. A Vulkan device that fails is waited for and its unfinished
  work dropped; one that is lost refuses every model on it until the application restarts. Image and video models
  (`DiffusionModel`) return no image or video from a lost device, and refuse every later run and load until a restart.
  On a Mac, a language, speech, transcription, stem-separation or music model's GPU failure fails the call it happened
  in. Image and video models on a Mac don't do this yet: a GPU failure there isn't yet reported as a failed call.
  (GHSA-pr8x-4mqq-4v2p)
- A model file whose tensor sizes can't be represented is refused with an error when it's opened. A language model file
  refused at load no longer leaves memory behind. (GHSA-hjw7-xw7v-975x)
- Chatterbox speech refuses a backbone with no start-of-speech token, at load, with an error; and multilingual speech
  whose backbone and mmproj don't match fails each request with an error. (GHSA-hjw7-xw7v-975x)
- ACE-Step and YuE2: a graph, a cache or a model's weights that don't fit in memory fail that call with an error; the
  process goes on. A load that fails frees what it made, so a retry doesn't add to it. (GHSA-8364-2vxf-8hjp)
- The engines' log lines, and what ACE-Step and YuE2's loggers print, show a character that isn't printable text as `?`,
  with `FORNAX_VERBOSE` set too; a line's later lines are indented. (GHSA-rc8m-8hrp-wghr)
- What ACE-Step, YuE2 and the stems engine print on stderr themselves, file paths among it, is shown as their log lines
  are: a character that isn't printable text is shown as `?`. (GHSA-rc8m-8hrp-wghr)
- The `fornax` commands print names and messages that come from a Hub, a model file or a server with what a terminal or a
  shell would act on replaced, in the commands they suggest too. A Hub listing leaves out a file whose name has a
  control character, and a Hub answer whose commit isn't one is refused. (GHSA-rc8m-8hrp-wghr)
- `fornax server` and Fornax Studio's server turn their core dumps off as they start, on Linux and macOS, as isolation
  workers do. `FORNAX_CORE_DUMPS=on` leaves the limit as it is, for debugging an engine. (GHSA-86w6-cj23-f228)
- `Json.parse` refuses JSON nested more than 128 deep (`Json.MAX_DEPTH`, the limit `fornax server` already had for a
  request body) with an `IllegalArgumentException`, instead of running the thread out of stack; so does Fornax
  Studio's server, which answers such a request 400 and shows such an answer to a JSON schema as text. A `LlamaModel`
  chat request it parses to check the schema (one that names `properties` or a `pattern`, or has a `\u` escape) is held
  to the same 128, with an `IllegalArgumentException` before the engine; llama.cpp refuses a schema nested deeper with
  an error itself. (GHSA-mc85-gjvh-crm5)

## 0.3.4 (2026-12-04)

- New module, `fornax-onnx`: ONNX models through ONNX Runtime 1.29, in process through FFM, with no JNI and no
  library of Microsoft's on the class path. `OnnxModel` opens pinned files (each checked against its sha256 before
  anything else reads it) in this JVM or in an isolation worker, where only tensors' types, shapes and bytes cross.
  `Tensor`, `TensorSpec` and `ElementType` are runtime-neutral. `WordPiece` is BERT's uncased tokenizer in plain Java,
  matching Hugging Face's `tokenizers` on accents, CJK, emoji and over-length input; MiniLM's embeddings through it
  match Embabel's ONNX service to 1e-6.
- Before ONNX Runtime parses a model, `OnnxScan` refuses: tensor data outside the file, unless in a sibling file the
  caller pins, within its size; operator domains other than ONNX's and ONNX Runtime's own; training information; an
  IR version newer than 14; malformed bytes; files past depth and size caps. Its refusals (`ModelRefused`) are fixed
  words.
- A run that fails with an ONNX Runtime code saying its state may be unknown (an engine or execution provider error, a
  runtime exception, a device reset) breaks the session: later runs throw `SessionBroken`, and in a worker the session
  is replaced on the next run. A wrong input (`ORT_INVALID_ARGUMENT`) doesn't.
- ONNX Runtime's telemetry is off. Microsoft's own builds send trace events to Microsoft by default, on Linux and macOS
  too; Fornax sets `ORT_DISABLE_TELEMETRY` before the library loads (`-Dfornax.onnxruntime.telemetry=true` to leave it
  on), and the libraries it ships are built from source without telemetry.
- ONNX Runtime's natives jars, `org.fornax4j:fornax-onnxruntime-<os>-<arch>` for `linux-x86_64`, `linux-aarch64` and
  `macos-aarch64`. With Maven, add `org.fornax4j:fornax-onnxruntime` (type pom) beside `fornax-onnx`, and its profiles
  pick the jar for the machine, as `fornax-natives` does; with Gradle, add the jar for your platform. Windows has no
  such jar yet: point `-Dfornax.onnxruntime.lib` at Microsoft's `onnxruntime.dll` (from its Maven Central jar), and
  Fornax turns that build's telemetry off before loading it (`ORT_DISABLE_TELEMETRY`, and `DisableTelemetryEvents` for
  Windows' trace events). Not tested on Windows yet (#291). Each is ONNX Runtime 1.29.0 built from its
  release commit with `--no_telemetry`, with its MIT license, third-party notices and where it was built in
  `META-INF/onnxruntime/`. One build serves every backend, so it is found whatever `fornax.backend` says;
  `NativeLibrary.find` gives the file `load` would use, natives jars included.
- The model an engine loads is the pinned file: `HfCache.find`, which `LlamaModel`, `TtsModel`, `WhisperModel`,
  `DemucsModel` and Fornax Studio load through, finds a file as `FornaxHub`'s status does. Another version at the same
  path, in another snapshot, is no longer taken for a catalogue file, and `downloaded()` agrees with `status`.
  `ModelSet.Source.in(cacheRoot)` and `ModelCatalog.source(repo, file)` are new. `HfCache.find` and `require` now
  refuse a malformed repo or a path that leaves it (`IllegalArgumentException`), and no longer return a directory.
- `HfCache.require`'s message, and the new `HfCache.downloadCommand(repo, files...)` and `downloadCommand()` of
  `TtsModel`, `WhisperModel` and `DemucsModel`'s weights, name the `hf download` command at the catalogue's pinned
  commit (`--revision`). `HfCache.snapshotFiles(snapshot)` lists one snapshot's complete files as `HfCache.files` does;
  Fornax Studio's chat models are found through `HfCache.files`, so a file in several snapshots is `refs/main`'s.
- On a disk where the cache can't link a file to its blob (Windows without Developer Mode), a pull counts the copy it
  makes of each file when it checks free space, reports it (`PullProgress.Phase.COPYING`), and moves a copy into place
  only once it is whole. Evicting a pinned file frees its blob too, and a copy a killed pull left, but not one a live
  pull is making. A pull that must write to a cache it can't fails with `HubException.Reason.CACHE_NOT_WRITABLE`.
- Catalogue models are pinned to a commit, so a download is the same file every time: each file is checked against the
  sha256 it has at that commit. The file already in the cache from an earlier commit of the repo, with that hash, isn't
  downloaded again. `ModelSet.Source` takes the hash as a fourth argument (`pinned()` says whether it has both).
- On Windows, natives built on a machine with AMX: freeing a model no longer corrupts the heap (#202). Seen in llama.cpp;
  the other engines have the same code and the same fix.
- A model folder's `mmproj-F16.gguf`, or another projector whose name doesn't say its model, is used only from a folder
  named for its repo, so one model never loads another's. If you have MedGemma's loose in a model folder, move it into
  `unsloth/medgemma-1.5-4b-it-GGUF/` there (#186).

## 0.3.3 (2026-12-04)

- Studio's backend: an image request takes reference images, as OpenAI's images-edit request does: `image`, one data: URL
  or a list of up to four, beside the prompt. Qwen-Image-Edit 2511 is offered, and needs one; FLUX.2 [klein] may have
  some; the other image models refuse them. `ModelCatalog.needsRefImage` and `takesRefImages` say which, for the CLI,
  the OpenAI server and Studio alike; `fornax image` now refuses a `--ref` for a model that takes none, rather than
  drop it. Without a width and height, an edit is the first reference's size (down to a multiple of 16, from 256 to
  2048); an empty string, alone or in the list, is none.
- Studio's backend: an image sent in a request (a reference, a first frame, or one to inspect) that is cut short or
  damaged is a 400 in fixed words, not a 500; and only an 8-bit PNG or JPEG is taken, so a TIFF, GIF or 16-bit PNG
  can't need a raster many times its pixels in the JVM that holds the models.
- `fornax rm` no longer deletes, unasked, the files of another downloaded model that needs them: removing `ace-step`
  took all of `ace-step-turbo`'s, and `ace-step-xl` `ace-step-xl-turbo`'s, as a model is kept files only while it has
  some of its own. It now names such a model and asks; without a terminal it refuses, and `--yes` goes ahead.
  `--dry-run` lists each file it would delete and each model it would break. The new `FornaxHub.planEviction` (an
  `EvictionPlan`) says the same to an app, deleting nothing; `evict` deletes as before.
- Studio's backend: a clip's first frame of any size is cropped about its centre to the clip's shape and scaled with Lanczos
  before the engine has it, which scaled it by nearest neighbour (two-stage's draft still does, from twice its size), and a phone's picture is turned the right way up (EXIF),
  for the vision models too. One with a side under 64 pixels, or longer than 2.4 times its width, is refused.
- Studio's backend: LTX-2.5 dev renders in one pass (20 steps, guidance 3), and two-stage with it is refused. Two-stage's
  steps are the distilled model's: with dev, in our comparisons, they gave soft clips, and one whose faces dissolved. For
  the distilled model a guidance other than 1 is refused. The `VideoClip` example refuses dev in two-stage too. The models
  are listed as "LTX-2.5 22B (recommended)" and "LTX-2.5 22B dev (experimental)"; their ids are as they were.
  **Check before you upgrade** if you send `/api/video` either of these.
- The `fornax` commands that load a model check its size against free memory first. A language model in llama.cpp, all on
  the GPU, whose layers can't fit is refused, with what it needs and what there is; `--force`, or `FORNAX_MEMORY_CHECK=off`,
  loads it anyway. Any other model that may not fit loads with a notice, and a download larger than the machine's memory is
  noted. Where free memory can't be read (NVIDIA, Intel, Windows), it says so and loads. In code: `MemoryCheck`. The server,
  `--engine jitllm` and models loaded from code don't check yet.
- Fornax Studio's model list reads `FORNAX_MODEL_DIRS` and `fornax.modelDirs`, the documented model-folder settings; it
  read only Studio's earlier names. Folders set by several names are now all searched, in the documented order.
- `NativeLibrary.gpuRuntime(Path)` says which GPU runtime a library file is built for (Vulkan, HIP, CUDA or Metal), without
  loading it. Fornax Studio's `/api/health` gives those of its llama.cpp and stable-diffusion.cpp (`gpuBackend`, null until
  they are read, or if none is found), and Fornax's version (`fornaxVersion`).
- When the Hub refuses a token, the message says where the token came from: `HF_TOKEN`, the file `hf auth login` writes,
  or what an app names with the new `FornaxHub.Builder.token(token, from)`. Fornax Studio names itself.
- Docs: [trusting a model file](https://fornax4j.org/docs/guides/models/#trusting-a-model-file). A model file from a
  source you don't know can end the process; pinning it to a commit, or loading it in an isolation worker, protects
  against that.
- A Hub token or an `HF_ENDPOINT` that can't be used is refused when the Hub is first used, with a message that doesn't
  repeat it; models already downloaded still work. A user name and password in `HF_ENDPOINT` are dropped: Java's HTTP
  client never sent them. **Check before you upgrade** if your mirror's address has an `@` in its path: write it `%40`,
  as a `/`, `?` or `#` in a password must be.
- A model file whose vocabulary is missing or malformed is refused with an error at load.
- A JSON schema or grammar the model can't satisfy at some point fails that request with an error; the model, and other
  requests to it, go on.
- When there isn't memory for a compute buffer, that call fails and the next one allocates its own.
- Interrupting a caller's thread ends only that caller's call; the worker and its other calls go on.
- A worker process is given the environment it needs and not the rest, so none of an app's tokens and keys
  ([Isolation](https://fornax4j.org/docs/guides/isolation/#how-it-works) lists what passes), and turns its core dumps off
  on Linux and macOS. **Check before you upgrade:** `JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS` and `_JAVA_OPTIONS` no longer
  reach a worker, so heap and trust-store flags set there don't either (a warning says so): pass them with
  `Worker.Options.withJvmArgs`. A `WorkerService` of your own that reads other variables is given them with the new
  `withEnvironment`.
- A JSON schema whose patterns are too costly to follow is refused (400 from the server), at most 1000 places at once
  (`Schemas.MAX_PATTERN_COST`). **Check before you upgrade** if your schemas nest one repetition inside another.

## 0.3.2 (2026-11-30)

- An image in a chat must be PNG, JPEG, GIF or BMP, and audio WAV, MP3 or FLAC: the engine reads those itself. WebP, HEIC
  and AVIF, which a machine with ffmpeg read before, are refused, and the error says to convert them first.
- Fornax Studio's server refuses a request body over 64 MB (413), as the OpenAI server does, and a song `request` that
  sets anything but the music: not the engine's models, adapters or batch sizes.
- The directory natives are unpacked to is made the user's alone (0700), and a copy there that others could have written
  is unpacked again. One that belongs to someone else (other than root), or that others may write to and this user can't
  change, is refused: set `FORNAX_CACHE_DIR` to one of your own if you share one.
- A worker's crash report has a name of its own in the temporary directory. Its path is in the exception, as before.
- A native library comes from a full path (`fornax.library.path`, `FORNAX_LIBRARY_PATH` or `fornax.<name>.lib`) or a
  natives jar. A relative path is refused, and `LD_LIBRARY_PATH` and the platform's other directories aren't searched: set
  `FORNAX_LIBRARY_PATH` to the folder instead.
- Audio with a sample that is no sound (NaN, infinite, or past 2^32) is refused, by `Audio.readWav` and by
  every engine that takes `Audio`.
- The OpenAI server counts a GIF by its screen, which is what is decoded, and takes room for a request body as it comes
  rather than as it is declared.
- A text with a NUL character is refused: engines took it for the end, so answered for less than was asked. The OpenAI
  server refuses a `max_tokens` or `top_k` past 2147483647, which the engine took for another number.
- Fornax loads no GPU backend but the one built into its libraries: none is looked for in the current directory or
  anywhere else, and `GGML_BACKEND_PATH` is ignored.
- Raw completions (`LlamaModel.complete`, with images, with slots, isolated) are handed on in whole characters. A piece
  that ended part-way through one, as most emoji do, arrived as replacement characters (#219). With slots, a reply cut off
  inside a character failed.
- A number of 2^31 or more in a `chatJson` request (`max_tokens`, `top_k`) is held at the largest an engine takes.
- An ACE-Step duration under 0.04 seconds or over 600, and a YuE2 one over 1,000,000, is refused as an argument.
- Whisper: each transcription uses the VAD model it names. A `temperatureIncrement` between 0 and 0.001 is refused, as it
  might never reach 1.
- `DiffusionModel`: `lora_apply_mode` `immediately` is refused for fp8 weights on a backend that can't write to them (as
  Vulkan can't). `auto` applies the LoRA at run time there, as before.
- `LlamaModel.complete` with an image or audio needs text after the last one, for a model that puts none there itself.
- Engines fail a call in more places where they ended the process: a song or Whisper model file that isn't what it should
  be, a prompt that fills a song model's context, an embedding context that isn't a multiple of 256, and an audio clip
  under 20 ms. A failure inside a GPU compute is as it was.
- An engine's abort prints its backtrace itself. It started the gdb or lldb on the PATH, attached to the process.

## 0.3.1 (2026-11-29)

- Audio that is a single sample at the model's rate (3 samples at 44.1 kHz, say) is refused by `LlamaModel.chat` and
  `chatJson`. It aborted the process (#205).
- A prompt longer than llama.cpp's batch (2048 tokens) aborted the process, in a model without slots. It is read in
  batches now, and can be cancelled between them.
- A prompt that comes to no tokens is refused: in a model without slots, a chat whose template rendered nothing went
  on from the previous call's.
- The OpenAI server takes only a model's own voices as a speech `voice`, and OpenAI's names for the default. A model
  with no voices takes none but those. A reference clip for `TtsModel` must be audio of at least two samples.
- Image and video prompts containing `<image:` or `<embedding:` are refused, for every caller. Give images as
  `refImages`. Textual inversion with `<embedding:>` stops working, with no replacement yet. To have the text itself in
  a prompt, put a backslash before it: `\<image:`. stable-diffusion.cpp may open only the model's own files, and the
  LoRAs and upscaler of a request.

## 0.3.0 (2026-11-29)

### Changed

- **`LlamaModel.chat()` uses the model's own chat template, and returns the reasoning apart from the answer** (#163).
  - **Template:** every chat is formatted with the model's Jinja template and read back by llama.cpp's parser for its
    chat format, as `chatJson` already was. llama.cpp's built-in templates know only the model families they list.
    On those templates Gemma 4 and Inkling-2-Mini failed ("failed to apply the chat template"), gpt-oss's analysis
    came back in the text, and so did Qwen3.5's `<think>` block.
  - **What changes for callers:** `Result.text()` is the answer alone. The reasoning is in the new
    `Result.reasoning()`, empty when there is none. If you parsed `<think>` blocks out of `chat()`'s text, read
    `reasoning()` instead.
  - **Streaming:** `chat(messages, options, onPiece)` streams the answer only. The new
    `chat(messages, options, onPiece, onReasoning)` streams the reasoning too, apart from it.
  - **No template:** a GGUF with no chat template is formatted as ChatML, as before.
  - **Batched and isolated:** batched and isolated-worker models do the same.
  - **CLI:** `fornax chat --think` prints the reasoning, as it comes, between `<think>` tags.
  - **Studio:** Studio's chat shows it as before.

### Added

- `fornax server`: an OpenAI-compatible HTTP API over the engines, JDK only (#65, #101, #113).
- The `fornax` command line: published with its natives and a JBang catalog (#70), with `image`, `song`, `speak`,
  `transcribe` and `see` beside `chat` and `test`, each downloading its model on first use (#64).
- Slots: a language model with slots decodes several requests together, in process, in a worker or through `Dispatch`
  and `ModelPool`, and `fornax server --parallel` serves them (#92, #94, #100, #102).
- Windows natives build in MSYS2's MinGW-w64, and CI builds them (#95). They are not published yet (#121).
- Studio's server gets models from the catalogue, with progress, cancel and gated repos' terms (#61).
- Embeddings report the tokens they took (#114).
- A JSON schema past what llama.cpp's grammar takes is refused before the engine (#125).
- `Options.withThinking(false)`, and `--no-think` for `fornax chat` and `fornax see`, to ask a model to answer without
  reasoning (#148).
- `chat_template_kwargs` and `reasoning_effort` in `chatJson` requests and on the OpenAI-compatible server (#164).
- Audio input in `LlamaModel`, for speech recognition through llama.cpp's mtmd (#168).
- Catalogue additions:
  - OCRia-1, with its licence flagged (#147);
  - ZONOS3-Mini and VoxCPM2 voices (#159);
  - Z-Image Turbo (#160) and ERNIE-Image-Turbo (#166), with their steps and guidance as defaults;
  - EmbeddingGemma 2 (#161) and Qwen3-Reranker 4B (#165).
- Pooled (embedding and rerank) models start small and grow their context to fit the input (#109).
- `install.sh` for the `fornax` command, on Linux x86_64 and Apple-silicon Macs (#131).
- `fornax-jitllm`: a second engine for language and embedding models, in Java on the GPU through TornadoVM, with
  `--engine jitllm` on the command line and server (#108, by Christos Kotselidis).
- `fornax transcribe --model qwen3-asr-0.6b` or `qwen3-asr-1.7b`, faster and text only; Whisper stays the default (#183).

### Fixed

- Embeddings and reranking default to a 2048-token context, as llama-embedding does (#105).
- On Metal, a process no longer aborts at exit on leftover residency sets (#107).
- Long LTX clips survive amdgpu's job timeout: stable-diffusion.cpp splits long GPU dispatches (#97).
- Vulkan flash attention keeps its output accumulator in f32, which fixes hazy long LTX clips (#112, #169).
- A Vulkan build with no Vulkan GPU is refused on Windows too, unless `fornax.allowCpu` is set (#144).
- ACE-Step's LM cache is cleared between songs, so a request repeats in one process (#176).

### Removed

- Intel Mac support (#123).
- From the `fornax_llama` C ABI, for anyone binding it directly: `fornax_llama_chat`, `fornax_llama_chat_images` and
  `fornax_llama_batch_add_chat`, which formatted with llama.cpp's built-in templates. Use `fornax_llama_chat_json`,
  `fornax_llama_chat_json_media` and `fornax_llama_batch_add_json`, which take `"stream_reasoning": true` to stream
  the reasoning, each piece marked by a leading 0x01 byte (#163).
