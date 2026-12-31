# Changelog

## 0.4.14 (2027-01-01)

Apps find a Fornax4j that a Linux package installed for all users, and tell an install whose app has moved from no
install at all ([#1457](https://github.com/liberation-data/fornax4j/issues/1457)): Fornax4j Studio's next release
writes the records these read.

- The skills plugin (0.2.27) runs Fornax4j 0.4.13 through JBang when there's no `fornax` 0.3.14 or newer on your `PATH`
  ([#1460](https://github.com/liberation-data/fornax4j/issues/1460)).
- `SharedServer.connect` now finds a Fornax4j that a package installed for all users, or that an app which can be
  moved put in place. On Linux it reads the machine's install record, `/usr/share/fornax4j/install.json`, after the
  account's own places and before the app's `serverCommand`: Fornax4j Studio's rpm and deb write it, naming
  `/usr/bin/fornax`. An install record may now name an `app`, the folder its launcher depends on: Fornax4j Studio writes
  the account's record on each launch on macOS, and a record whose app has since moved or been removed is passed over,
  never followed. When nothing else is found, that is `InstallMoved`, a new `NotInstalled` that names the record and
  where the app was, so an app can say to open Fornax4j Studio once. `NotInstalled` is no longer final
  ([#1457](https://github.com/liberation-data/fornax4j/issues/1457)).
- A server started from the machine's install record says how it was installed (`dnf` or `apt`) as `installed` in
  `GET /v1/info`, rather than `unknown` ([#1462](https://github.com/liberation-data/fornax4j/issues/1462)).

## 0.4.13 (2026-12-31)

On a machine with no GPU, small embedding models and rerankers now load on the CPU instead of being refused, and a
server lists where each loaded model runs ([#1436](https://github.com/liberation-data/fornax4j/issues/1436)).

### Behaviour changes

- `ModelInfo` and `ModelPool.Entry` have a new last component each (`runsOn`, `onCpu`): a record pattern on either
  names one more component, and a call to its canonical constructor gives one more; the former canonical constructors
  are kept ([#1436](https://github.com/liberation-data/fornax4j/issues/1436)).

### Running without a GPU

- On a machine with no GPU, an embedding model or reranker of at most 1 GB (CPU-light, by its catalogue kind and its
  files' size) loads on the CPU instead of being refused, and its load logs "<model>: running on the CPU: no GPU
  found". Every other model is still refused there with the same error, and `fornax.allowCpu` works as before. The GPU
  runtime's own library (for example `libvulkan.so.1`) must still be installed. `GET /v1/models` lists where a loaded
  model runs as `runs_on` (`cpu` or `gpu`), `ModelInfo` as `runsOn` and `ModelPool.Entry` as `onCpu`, so an app can
  show it ([#1436](https://github.com/liberation-data/fornax4j/issues/1436)).

## 0.4.12 (2026-12-31)

Making room for a model now works the same way for every load: an explicit load and a pin unload idle models as a
request's load does, and every load keeps the machine's free-memory floor, within the budget too (on macOS, only a
load over it), with a request's own memory counted until it has it
([#733](https://github.com/liberation-data/fornax4j/issues/733),
[#1428](https://github.com/liberation-data/fornax4j/issues/1428),
[#1440](https://github.com/liberation-data/fornax4j/issues/1440)). A request that loads its model is told what was
unloaded for it and about how long the load will take. Gemma 4 E4B no longer thinks with thinking off
([#1392](https://github.com/liberation-data/fornax4j/issues/1392)), IBM's Granite 4.2 8B is in the catalogue, an app
can put a model file it ships into the cache, and Fornax4j Studio's backend can save to folders the person chooses.

### Behaviour changes

- **Breaking:** `ModelPool.Admission.STRICT` is removed, with no deprecation release first: an explicit load and a pin
  now make room the way a request's load does. `POST /v1/models/{id}/load` and `/pin`, fornax-api's `Fornax.load` and
  `Fornax.pin` (in-process and on a Fornax4j Server), and Studio's Load and Pin, on this computer and with a server
  alike, unload idle models that aren't pinned, least recently used first, never one in use; a pin stays within the pin
  cap, in which no unload makes room. Where it still doesn't fit, it goes over the budget only while the machine keeps
  its free-memory floor, as a request's load does, and is refused otherwise. Before, an explicit load or a pin unloaded nothing and was refused unless it fit as things stood. With
  `--load explicit`, a model unloaded so is refused to requests (`model_not_loaded`) until it is loaded again: pin the
  models clients need. The server logs each model a load or pin unloads ("unloaded qwen3-4b to make room for
  flux2-klein"), as its load report names them: only those its caller may know of. Code that passed `STRICT` to
  `ModelPool.acquire` or `hold` passes `ON_DEMAND`, or `EXISTING` for a model loaded already (a hold with `EXISTING`
  unloads nothing, as a strict hold did). `ModelPool.room` and the estimate (`Fornax.estimate`,
  `GET /v1/models/{id}/estimate`) weigh a load the same way: `available_bytes` counts the idle unpinned models as free,
  and `fits` says whether the load would be let in, over the budget with the floor kept included
  ([#733](https://github.com/liberation-data/fornax4j/issues/733)).
- **Every load keeps the free-memory floor, within the budget too:** a request's load, an explicit load, a pin and a
  request's own memory (`ModelPool.hold`). Idle unpinned models are unloaded to keep it, least recently used first,
  as they are to fit the budget, never one in use or pinned; a load that still can't keep it is refused
  (`insufficient_memory`, "It fits in the budget, but would leave 3.9 GB of the machine's memory free, under the
  4 GB kept for the rest of it"). Before, a request's load within the budget wasn't held to the floor, and could leave
  the machine less than that free; a load may still go over the budget while the floor holds. Where free memory can't
  be read, the budget alone decides, as before. On macOS, where what reads as free may read low while a model's file is
  mapped, the floor refuses only a load over the budget, and the refusal says the reading may be low; a load within
  the budget that the reading says would break the floor is let in, unloading nothing for the floor, and the pool logs
  a warning naming the model, the free memory read and the floor
  ([#1440](https://github.com/liberation-data/fornax4j/issues/1440)). The estimate's `fits` says the same. A budget
  over the machine's memory less the floor still logs a warning, which now says the floor refuses loads before the
  budget is full (on macOS, that a load within the budget may leave the machine less than the floor free)
  ([#733](https://github.com/liberation-data/fornax4j/issues/733)).
- **A request's own memory counts against the free-memory floor until the request has taken it:** a hold
  (`ModelPool.hold`), which counted in the budget, didn't count against the floor, which reads the machine's free
  memory, before its request had allocated: a load let in meanwhile could leave the machine under its floor once both
  had their memory (with 600 free and a floor of 500, a hold of 80 and then a load of 80 left 440). A hold now counts
  against the floor too, as a load under way does, until it is closed or `ModelPool.Hold.allocated()` says its request
  has its memory, once the machine's free memory shows it. Fornax4j's prompt upsampler says so once its model has loaded,
  in-process and in Studio; stem separation and transcription, whose memory grows until they end, count until they
  end ([#1428](https://github.com/liberation-data/fornax4j/issues/1428)).
- `ListenOptions` has two new last components, `progressEvery` and `onProgress`: a record pattern on it names seven
  components now, and a call to its canonical constructor gives seven; the accessors and the five-argument constructor
  are kept and unchanged. Its equality now takes in the progress listener
  ([#1181](https://github.com/liberation-data/fornax4j/issues/1181)).

### Memory and loading

- A request that loads its model is told what was unloaded to make room for it and about how long the load will take:
  fornax-api's `LoadReport`, on a streamed chat's `LOADING` delta (`ChatDelta.loadReport()`) and on a clip's `LOADING`
  progress (`VideoProgress.loadReport()`), in-process and from a Fornax4j Server alike. Its `unloaded` lists each model
  unloaded, least recently used first, with the bytes it held and how long it took to load last; `expectedLoad` is the
  median of the model's own last loads, else an estimate from its size. A server puts it in a video job's `loading`
  while the job loads, and in a streamed call's `: fornax load-report {...}` comment just before `: fornax loading`,
  which other clients skip; it names only the models its caller may know of. `Unloaded.expected` is always null for
  now: a model unloaded loads again on its next use
  ([#733](https://github.com/liberation-data/fornax4j/issues/733)).
- `ModelPool` times and counts each model's loads, and counts its unloads by why: `Entry.churn()` gives its loads,
  reloads, unloads to make room, for being idle and asked for, and its last load times, kept while the pool lasts.
  Counts and times only: nothing of any request is kept. `acquire` and `pin` take a listener told, as a load begins,
  which models were unloaded for it and about how long it will take (`ModelPool.Loading`)
  ([#733](https://github.com/liberation-data/fornax4j/issues/733)).

### Models

- Gemma 4 E4B no longer thinks when a request sends `enable_thinking: false`, as it did with a `json_schema` response
  format in about one call in three or more, with or without a system message. With thinking off, a Gemma 4 model's
  reasoning budget is 0, as llama-server's `--reasoning-budget 0` sets it, so a thought the model opens is closed at
  once; and Gemma 4's grammar allows no thought before a schema's answer (patch 0035, ggml-org/llama.cpp PR #36258).
  Other models do with thinking off what they did before. The natives jars are published again, at 0.4.12
  ([#1392](https://github.com/liberation-data/fornax4j/issues/1392)).
- IBM's Granite 4.2 8B is in the catalogue as `granite-4.2-8b` (`LlamaModel.Weights.GRANITE_4_2_8B`): a dense 8B
  model, text only, with a 128K-token context, Q4_K_M at about 5.3 GB, for 16 GB machines. Apache-2.0. It reasons in a
  `<think>` block before it answers, which `withThinking(false)` (`"enable_thinking": false`) skips and a low
  `reasoningEffort` shortens, and it calls tools in its template's own format
  ([#1402](https://github.com/liberation-data/fornax4j/issues/1402)).

### Transcription

- A live transcription says how far behind the audio it is, so an app can tell slow listening from silence when the
  model is starved of its GPU or CPU: `TranscriptionStream.backlog()` gives the audio fed but not yet heard, counted in
  the audio's own time, and `ListenOptions.withProgress(every, listener)` tells a `ListenProgress` with it, on the
  events' thread, even while the model is stuck in a long read and no event comes. Near zero on a stream that keeps
  up; a stream that can't tell gives none ([#1181](https://github.com/liberation-data/fornax4j/issues/1181)).

### The server

- A model file an app ships can be put into the Hugging Face cache, so it isn't downloaded again: `POST
  /v1/models/{id}/import` with `{"path": "<absolute path>", "pin": false}` on any Fornax4j Server, `Fornax.importModel`
  in fornax-api, and `fornax models import <model> <file> [--pin]`. The model is a catalogue id or a pinned reference to
  one of its files, and the file is placed only as the bytes Fornax4j's catalogue pins for it: written beside the blob
  and hashed as it goes, and moved into place only when its sha256 matches; else nothing is left of it. It is cloned
  where the file system can (a reflink on Btrfs or XFS, `clonefile` on APFS), else copied, never hard-linked. The reply
  says what was found (`written`, `present`, `wrong` or `other`); an entry that isn't the catalogue's bytes is left as it
  is. A cancel of the model's download stops an import under way (a `409`, `import_cancelled`). The route is behind the server's key and off with `--no-download-route`, and an access policy decides it as a
  download before the path is looked at. F4J-001 has the rule an app follows
  ([Rule 6.4](https://fornax4j.org/docs/sharing/#rule-6-4))
  ([#1415](https://github.com/liberation-data/fornax4j/issues/1415)).

### Fornax4j Studio

- Fornax4j Studio's backend can save what it makes to folders the person chooses. `GET /api/settings/files` lists the
  places (folders added by full path, each with an id) and, for each kind of output, where it goes now and the
  person's own folder it will default to (Pictures, Videos or Movies, Music and Documents, each with a `Fornax4j`
  folder; on Linux as `user-dirs.dirs` names them). `POST /api/settings/files` adds a place, checked to be a full path
  to a folder this account can write in, chooses one for a kind, or removes one. Image, song, video and stems requests
  take `saveTo`, a place's id; a place that is gone or can't be written refuses the request before any work starts,
  saying how to fix it, and so does a place chosen for a video when there is no ffmpeg. A file already in a folder is
  never written over. New outputs still go to `<home>/outputs` unless a place is chosen; with `FORNAX_STUDIO_HOME` set,
  they always do. The outputs folder Studio makes is private to the account (0700), and the outputs it writes there
  0600 (a failed video's frames and sound, kept there to look at, take the usual permissions inside it).
  `FORNAX_STUDIO_STATE` names a folder for the backend's settings and notes apart from its outputs
  ([fornax-studio#321](https://github.com/liberation-data/fornax-studio/issues/321)).

### The skills plugin

- The skills plugin (0.2.26) runs Fornax4j 0.4.11 through JBang when there's no `fornax` 0.3.14 or newer on your `PATH`
  ([#1431](https://github.com/liberation-data/fornax4j/issues/1431)).

## 0.4.11 (2026-12-30)

An app can now ask a server before offering a model whether this computer can run it, even a catalogue model not yet
downloaded, and what its download would take of the disk ([#1408](https://github.com/liberation-data/fornax4j/issues/1408)).
Gemma 4 E4B comes as a smaller text-only Q4_0 too, `gemma4-e4b-q4`
([#1403](https://github.com/liberation-data/fornax4j/issues/1403)). The shared server can be stopped from any app,
the same way on every platform (`fornax server stop`, `SharedServer.stop()`), and Fornax4j Studio makes videos on the
shared server. A server plugin's decisions name the call each is for. Windows natives jars you build carry winpthreads'
licence, and `NOTICE` names the code the engines compile in.

### Behaviour changes

- A server plugin's `Action` and `Event` have a new last component, `call`: a plugin that deconstructs either with a
  record pattern, or calls its canonical constructor, needs it; accessors and the constructors kept without `call` are
  unchanged. `Action`'s equality now takes in `call`, so a policy that caches decisions by `Action` caches them per
  call, not per request ([#1134](https://github.com/liberation-data/fornax4j/issues/1134)).
- `GET /v1/models/{id}/estimate` answers for a catalogue language model that isn't downloaded yet, where it was a 404,
  and every estimate carries the new `sized`, `download_bytes`, `disk_free_bytes` and `disk_fits`
  ([#1408](https://github.com/liberation-data/fornax4j/issues/1408)).
- The natives jars are published again, at 0.4.11, as the engines' inputs changed for the licence files below;
  `native/natives.properties` names `artifact.version=0.4.11`. A build that imports the BOM needs no change.
- `fornax-jitllm` runs on jitllm 3.3.0, which needs a TornadoVM 8.3.1 (or newer) SDK
  ([#1388](https://github.com/liberation-data/fornax4j/issues/1388)).

### Known issues

- Gemma 4 E4B sometimes still thinks when a request sends `enable_thinking: false` with a `json_schema` response
  format, in some setups one call in three or more, which makes those calls several times longer
  ([#1392](https://github.com/liberation-data/fornax4j/issues/1392)).

### Models

- Gemma 4 E4B as Q4_0, text only, is in the catalogue as `gemma4-e4b-q4` (4.6 GB): `gemma4-e4b`'s repo and commit,
  its smaller model without the mmproj, for apps that want it for text work. It declares chat, tools and thinking, as
  `gemma4-e4b` does, so a request's `enable_thinking: false` reaches its template and any thought comes in
  `reasoning_content` ([#1403](https://github.com/liberation-data/fornax4j/issues/1403)).
- `GET /v1/models/{id}/estimate` and fornax-api's `Fornax.estimate` answer for a catalogue language model that isn't
  downloaded yet, so that an app can tell before it offers a model whether this computer can run it. The model is
  sized from the catalogue: the largest peak memory measured for it, else 1.2 times its download. That figure is
  weighed against the budget and the pin cap as a model on disk is (the Hub asked nothing, an access policy deciding
  on the files the catalogue pins), and covers up to 10,240 tokens over all the model's slots. A larger size is
  answered as one too large to size (`memory_bytes` -1, `context_too_large`) until the model is downloaded. Each
  estimate now says how it was sized, `sized` (`files`, `measured` or `estimated`; `ContextEstimate.sized()`), and
  what the model's download would take of the disk: `download_bytes` (its files not on disk, less what an
  interrupted download left), `disk_free_bytes` (free where the model cache is, left out for a caller its access
  policy doesn't let `observe` the server) and `disk_fits` (whether the download would find room, by the download's
  own check). `ContextEstimate` gains the four as components. Its constructor without them stays, as an estimate of a
  model on disk. fornax-api reads an older server's estimates, which leave them out, as sized from the files with
  nothing to download. F4J-001, Rule 6.2 now says an app asks this before it offers a model
  ([#1408](https://github.com/liberation-data/fornax4j/issues/1408)).

### The shared server

- `fornax server stop` and fornax-api's `SharedServer.stop()` stop the running shared server (or the server of a data
  directory named). The server stops itself: it is found as `connect()` finds it, proving it holds its `server.json`'s
  token, then asked with that token, `POST /v1/shutdown`, a new route that takes the discovery token alone (never an
  API key or a keys file's key, nor anyone on a server without keys, nor anyone when discovery is off), answers 202,
  then closes as at Ctrl-C and exits 0. Nothing is signalled, so it works the same on every platform. It waits for the
  server to go and says what it did: stopped, not running, or not stopped, with the reason; a server from before this
  release answers 404, and is named with its version and pid, to stop with `kill`. `FornaxServer.Builder` gains
  `shutdownTimeout`, which `fornax server` sets from `--shutdown-seconds`
  ([#1383](https://github.com/liberation-data/fornax4j/issues/1383)).
- A shared server started without a launcher to go through again (`fornax server --detach` run by a launcher from
  before `-Dfornax.launcher`, such as the `~/.local/bin/fornax` an older Fornax4j Studio wrote, or by `java -cp`) runs
  on the natives the command runs on: their folders go on its command line as `-Dfornax.library.path`, never in its
  environment. An install that keeps its natives as a folder rather than a natives jar, such as Studio's bundled
  Fornax4j, no longer starts a shared server that can't find `libfornax_llama`
  ([#1404](https://github.com/liberation-data/fornax4j/issues/1404)).
- The sharing spec (`/docs/sharing/`) is now F4J-001, the Fornax4j Shared Runtime Specification, a draft until
  Fornax4j 1.0, when it becomes F4J-001 1.0; its URL and rule anchors are unchanged
  ([#1396](https://github.com/liberation-data/fornax4j/issues/1396)).

### Server plugins

- A server plugin's `Action` and `Event` carry `call()`, the id of the call each is decided for and records: a
  random UUID, the request's id for a request's own call, and one of its own for a call run later or beside it under
  the same request (a video's clip, a saved pin decided as `(server)`). A policy that keeps its own account of what it
  allowed matches each decision to its record by it, even when several calls under one request decide the same action
  at once. `Action` and `Event` keep their constructors without `call`, which set it to `request`
  ([#1134](https://github.com/liberation-data/fornax4j/issues/1134)).

### Fornax4j Studio

- Fornax4j Studio makes videos on the shared server, and on any other server it uses: `/api/video` sends the clip there as
  a job (`POST /v1/videos`, through fornax-api's `VideoMaker`), tells the page its progress as a clip made on Studio's
  own server does, with a `queued` status while it waits behind other clips, and fetches the mp4 into Studio's
  outputs. Leaving the page deletes the job, which stops the server's work. The first and end frames are sent too. The
  placement's `features.video` is `server`. Video models are listed, loaded, pinned and got on the server like the
  other kinds, by Studio's ids (`video:ltx-2.5-distilled` is the server's `ltx-2.5-distilled`). With the shared server,
  this computer's video models are no longer listed beside the server's. A server whose `/health` says
  `"video": false` (it has no ffmpeg) has `features.video` `off`: a clip, and a video model's load or pin, is refused
  before anything is sent there (409, `off_on_server`), saying "This server can't make videos: it has no ffmpeg"
  ([#1206](https://github.com/liberation-data/fornax4j/issues/1206)).
- fornax-studio-server's `POST /api/server/stop` stops the shared server for Studio's Stop server, holding Studio off
  it so that nothing of Studio's starts it again, until the new `POST /api/server/start`; `GET /api/placement` says
  `stopped` meanwhile ([#1383](https://github.com/liberation-data/fornax4j/issues/1383)).

### Natives

- Windows natives jars you build carry winpthreads' licence, as `META-INF/WINPTHREADS-COPYING`: its DLLs link MinGW-w64's
  winpthreads in, as the ffmpeg jars' do. `native/build.sh` takes it from the toolchain, the same way
  `native/ffmpeg/build.sh` does, and fails without it, and so does the jar. The `NOTICE` now also names the third-party
  code the engines' libraries compile in beside the engines themselves: JSON for Modern C++, Wuffs, libwebp, libwebm,
  Oniguruma, utf8proc, darts-clone, miniz, yyjson, Vulkan-Hpp, and parts of llamafile and YaRN in ggml
  ([#896](https://github.com/liberation-data/fornax4j/issues/896)).

### The skills plugin

- The skills plugin (0.2.25) runs Fornax4j 0.4.10 through JBang when there's no `fornax` 0.3.14 or newer on your `PATH`
  ([#1389](https://github.com/liberation-data/fornax4j/issues/1389)).

## 0.4.10 (2026-12-27)

The first release with signed downloads: each `fornax-cli` zip, `SHA256SUMS` and a new release manifest, `manifest.json`, have a
minisign signature (`.minisig`) beside them on the release, by Fornax4j's release key, whose public key is
`fornax4j-release.pub` (key id `B65C5F3976113F2A`) ([#1378](https://github.com/liberation-data/fornax4j/issues/1378)).
CUDA on NVIDIA is supported and tested each week: the quick GPU test set runs on a 16 GB Tesla T4, with the libraries
built from source by the new `scripts/gpu-tests.sh`, and `-Pfornax.gpuMemory` runs the integration tests that fit a
smaller GPU ([#1335](https://github.com/liberation-data/fornax4j/issues/1335),
[#1371](https://github.com/liberation-data/fornax4j/issues/1371)). The shared server's machine-wide config is read on
Windows too and takes a Hub mirror and an offline switch, and its GPU driver variables and `HOME` no longer come from
the app that starts it. A chat reply the model wrote in a form its parser can't read is the model's failure, not the
request's; joining a busy shared server waits for it rather than start a second; a Hub that can't be reached is named;
on Windows fine-tune sets move to the app-data folder; and a new page sets out how every app shares Fornax4j.

### Behaviour changes

- A chat reply its chat format's parser can't read is a 500, `server_error` with the code `model_reply_unreadable`,
  where it was a 400; fornax-api throws a `ServerFailedException` with that code, and in-process the engine throws an
  `IllegalStateException`, not an `IllegalArgumentException`. One cut off by `max_tokens` is still a 400
  ([#1059](https://github.com/liberation-data/fornax4j/issues/1059)).
- `SharedServer.connect` and `fornax server --detach` wait for a shared server that holds its data directory's lock
  but is busy or still starting, rather than run the launcher. One that doesn't answer in time is the new
  `SharedServerException.ServerBusy`, where it was a `StartTimedOut`; `start(false)` waits for a starting server,
  where it said `NotRunning`; and `--detach` exits 3 for either
  ([#1215](https://github.com/liberation-data/fornax4j/issues/1215)).
- The shared server's GPU driver-loading variables (`VK_ICD_FILENAMES`, `VK_LAYER_PATH`, `HSA_TOOLS_LIB`,
  `CUDA_INJECTION64_PATH` and the rest of that family) come only from `shared-server.properties`, as
  `driver-environment.NAME` keys, never from the app that starts it, and on Linux and macOS its `HOME` is the
  account's home ([#1276](https://github.com/liberation-data/fornax4j/issues/1276)).
- A `FornaxServer` an app builds with `discovery(true)` on the shared server's data directory applies
  `shared-server.properties` itself, as `fornax server` does: its model cache and token, fine-tune sets,
  `model-dirs`, `backend` and `allow-cpu` come from the file, where the app's builder doesn't set them
  ([#1273](https://github.com/liberation-data/fornax4j/issues/1273)).
- A JVM's natives keep the backend of the first engine library it loads, and a shared server configured for another
  backend refuses to start rather than mix them ([#1273](https://github.com/liberation-data/fornax4j/issues/1273)).
- On Windows the fine-tune sets are in `~\AppData\Local\fornax\sets`, not `~\.local\share\fornax\sets`; sets in the
  earlier folder are still used, with a warning, while the new one has none
  ([#1275](https://github.com/liberation-data/fornax4j/issues/1275)).
- A Hub that can't be reached is a `HubException` of the new reason `UNREACHABLE`, and Studio's `reason` for it is
  `UNREACHABLE` where it was `IO`; its code is still `hub_unreachable`
  ([#1274](https://github.com/liberation-data/fornax4j/issues/1274)).
- The machine's `shared-server.properties` is refused, on every OS, for a byte order mark or UTF-16
  ([#1269](https://github.com/liberation-data/fornax4j/issues/1269)).
- The natives jars are published again, at 0.4.10, as fornax-llama's native code changed for the unreadable reply
  above; `native/natives.properties` names `artifact.version=0.4.10`. A build that imports the BOM needs no change.

### Upgrading

- **If you exported a GPU driver variable for the shared server** (`VK_ICD_FILENAMES`, say), move it into
  `shared-server.properties` as a `driver-environment.NAME` key and start the server again; install.sh doesn't do it
  for you ([#1276](https://github.com/liberation-data/fornax4j/issues/1276)).
- **On Windows, move your fine-tune sets** from `~\.local\share\fornax\sets` to `~\AppData\Local\fornax\sets`; the
  warning says how ([#1275](https://github.com/liberation-data/fornax4j/issues/1275)).

### Signed releases

- Each release's downloads are signed with [minisign](https://jedisct1.github.io/minisign/) by Fornax4j's release key
  (`fornax4j-release.pub`, key id `B65C5F3976113F2A`): each `fornax-cli` zip, `SHA256SUMS` and a new release manifest,
  `manifest.json`, which lists each platform's download with its size, unzipped size, SHA-256 and signature, as the
  sharing spec describes. The latest is at
  `https://github.com/liberation-data/fornax4j/releases/latest/download/manifest.json`, attached a little after its
  release appears, once it is on Maven Central. Signatures are in minisign's
  legacy Ed25519 mode, which Java's own Ed25519 checks; fornax-api has the checker inside, for the installer to come.
  The CLI guide says how to check a download by hand with `minisign -V`
  ([#1378](https://github.com/liberation-data/fornax4j/issues/1378)).

### NVIDIA and smaller GPUs

- CUDA on NVIDIA is supported. Fornax4j's quick GPU test set (`scripts/gpu-tests.sh basic cuda`) runs on it each week
  on a 16 GB Tesla T4: chat, batched chat, embeddings, rerank, image generation, upscaling, music (ACE-Step), stem
  separation (Demucs), speech and transcription (Whisper). There's no CUDA natives jar yet: the platforms page says
  how to build the libraries from source ([#1371](https://github.com/liberation-data/fornax4j/issues/1371)).
- A test set for a smaller GPU: `-Pfornax.gpuMemory=16` runs the integration tests whose models fit a GPU of that
  size, by what the catalogue says each model needs (the peak measured, else 1.2 times its files), and skips the rest,
  each with what it needs; `-Pfornax.gpuMemory.plan=true` lists the decisions without running anything. Each test of
  an integration test declares the models it loads with `@Models` (and the files it only reads, so that they are
  downloaded for it), so one declaration serves 16, 24, 32 or 96 GB, and `./gradlew checkModels`, part of `check`,
  fails while one doesn't. `-Pfornax.gpuTests=basic` runs a quick set, one or two tests of each engine on small
  models, a FLUX 3 Image Klein image among them (about 16 GB of downloads).
  `scripts/gpu-tests.sh` builds the CUDA (or Vulkan) natives on a fresh Linux GPU machine, downloads the models the
  selected tests declare, runs them and writes a summary: the basic set by default, every test that fits with `full`.
  The way to test NVIDIA on a rented T4 or L4 or a desktop card
  ([#1335](https://github.com/liberation-data/fornax4j/issues/1335)).

### The shared server

- The shared server's machine-wide config, `shared-server.properties`, is read on Windows too, from
  `%ProgramData%\fornax4j`, the machine's `ProgramData` folder as Windows gives it (`SHGetKnownFolderPath`), never the
  `ProgramData` variable. The rule: it is refused whenever there's evidence an administrator was involved (an
  administrator-owned folder or file) and the result can't be trusted or read, and skipped, with a warning, only when no
  administrator was involved. Two cases are skipped on purpose: a folder whose owner can't be read, and, in a folder
  another account made, an administrator's file with more than one link. In a folder no administrator owns, or whose
  owner can't be read, any failure in examining what is in it is a skip too. Owners are compared by SID (Administrators,
  SYSTEM, TrustedInstaller), and an ACL is right when no one else may write, append, write extended attributes or
  attributes, delete, change permissions or the owner. An administrator's folder whose ACL lets others write, such as
  one made with `mkdir` alone, is refused even empty, and the refusal gives the `icacls` that fixes it. The folder and
  the file are judged through handles opened for their metadata alone, which nothing can block, and the file is read
  through its own handle, opened again by no name, within about two seconds. When another program keeps a right file
  from being read that long, the account's copy of its last good read is used, with a warning in the shared server's log
  and `fornax info`, if it is of the file as it is now; else it is refused, and the refusal says how to find the program
  that holds it. The copy is kept in the account's own `AppData\Local\fornax4j`. On every OS the machine's file is
  refused for a byte order mark or UTF-16, and its refusals for a key or value it doesn't take name the line. The shared
  server config page says how an administrator makes the folder
  ([#1269](https://github.com/liberation-data/fornax4j/issues/1269)).
- `shared-server.properties` takes `hub-endpoint`, the Hub the shared server downloads models from (a mirror), and
  `offline`, which keeps it off the Hub for an air-gapped machine. They are read as the other keys are: the machine's
  file, then the account's where it allows it, then the defaults, `https://huggingface.co` and online. What a
  `FornaxServer`'s own hub is given still wins; the shared server's workers get them as `HF_ENDPOINT` and
  `HF_HUB_OFFLINE`, and `fornax pull`, `list` and `info` use them unless the command's own environment sets those.
  A refusal for being offline names what made it so: `HF_HUB_OFFLINE`, the file's `offline`, or the app's hub
  ([#1274](https://github.com/liberation-data/fornax4j/issues/1274)).
- The shared server's GPU driver-loading variables now come only from `shared-server.properties`: a caller's
  `VK_ICD_FILENAMES`, `VK_DRIVER_FILES`, `VK_LAYER_PATH`, `VK_INSTANCE_LAYERS`, `HSA_TOOLS_LIB`,
  `CUDA_INJECTION64_PATH`, `ROCBLAS_TENSILE_LIBPATH`, `OCL_ICD_VENDORS`, `LIBGL_DRIVERS_PATH` and the rest of
  that family no longer reach the shared server or its workers, as whichever app started the server decided which
  driver libraries it loaded for every app that joined. Set them as `driver-environment.NAME = value` keys in the
  file instead, one key a variable; any other name is refused. An app or command that has one the file doesn't give
  the same says once that the server ignores it. A shared server an app runs in its own JVM (a `FornaxServer` on the
  shared data directory, `fornax server` in a shell or a unit) gives its workers the file's, but loads its own process's
  drivers as that process's environment says, and warns at start when the two differ
  ([#1276](https://github.com/liberation-data/fornax4j/issues/1276)).
- The shared server no longer takes `HOME` from the app that starts it: on Linux and macOS it is the account's home,
  so an app with a `HOME` of its own (a sandbox, a snap) starts the same server, with the same Vulkan drivers and
  implicit layers from `~/.local/share/vulkan` and `~/.config/vulkan`, as any other app; one with another `HOME` says
  once that the server ignores it
  ([#1276](https://github.com/liberation-data/fornax4j/issues/1276)).
- A `FornaxServer` that an app builds with `discovery(true)` on the shared server's data directory is the shared server,
  and its `build()` now applies `shared-server.properties` itself, as `fornax server` did alone before: its models are
  in `model-cache` (with that cache's token file), the account's fine-tune sets and `model-dirs`, and its `start()`
  applies `backend` and `allow-cpu` to its JVM, for good. What the
  app gives its builder wins: a hub built with its own cache, token, sets, folders, endpoint or offline setting keeps
  each, and the file fills in the rest. The workers its models run in (`fornax.isolation=process`) are given the shared
  server's cache and folders by the server, so an app's own server in the same JVM gives its workers its own.
  `Builder.effectiveHub()` returns the hub the server will use
  ([#1273](https://github.com/liberation-data/fornax4j/issues/1273)).
- A JVM's natives now keep the backend of the first engine library it loads: its later libraries come from the same
  backend even if `fornax.backend` changes after, and a shared server configured for another backend refuses to start
  rather than mix backends. So does one whose `allow-cpu=false` comes after a GPU build has run on the CPU in that JVM
  ([#1273](https://github.com/liberation-data/fornax4j/issues/1273)).
- `SharedServer.connect` (and so `Fornax.shared()`, joining again after a restart) no longer takes a shared server that
  is running but too busy to answer discovery's check in time, loading a model, say, for no server: when its
  `server.json` names a live process and it holds the data directory's lock, connect waits for it to answer, up to
  its timeout, rather than run the launcher, which started a second server JVM that waited 10 seconds on the lock and
  exited. One that doesn't answer in time is the new `SharedServerException.ServerBusy`, naming its URL and pid,
  where it was a `StartTimedOut` saying a server was still starting. A server holding the lock that is still
  starting, with no `server.json` yet, is waited for too, and is a `StartTimedOut` if it doesn't serve in time;
  `start(false)` waits for both, where it said `NotRunning` for the starting one. `fornax server --detach` does the
  same: it waits up to `--wait` for a busy or starting server and exits 3, naming it, or saying it is busy or
  starting, without starting a child. The token is still never sent to a server that hasn't proved itself
  ([#1215](https://github.com/liberation-data/fornax4j/issues/1215)).

### Fine-tune sets

- On Windows the account's fine-tune sets, every app's and the shared server's, are now in the account's app-data
  folder, `~\AppData\Local\fornax\sets`, beside the shared server's default data directory, instead of
  `~\.local\share\fornax\sets`. Sets kept in that earlier folder aren't lost: while the new folder has none they are
  still used, by reads and pulls alike, with a warning that says how to move them, and an app that starts the shared
  server doesn't warn that it ignores them. On Linux and macOS they stay in `~/.local/share/fornax/sets`. A
  `shared-server.properties` that sets `data-dir` doesn't move the sets yet: they stay in the account's folder
  ([#1330](https://github.com/liberation-data/fornax4j/issues/1330)). New `SharedLocations.accountSets(osName, home)`,
  `SharedLocations.setsInUse`, the one answer the launcher, `fornax`'s commands and the shared server use,
  `SharedLocations.earlierOr`, `SharedLocations.holdsSets`, `SharedLocations.SETS_LOCK` and `FornaxHome.sharedSets`;
  `FornaxHome.accountSets()` gives the app-data folder on Windows
  ([#1275](https://github.com/liberation-data/fornax4j/issues/1275)).

### Chat

- A chat whose reply the model wrote in a form its chat format's parser can't read (a tool call in a form the parser
  doesn't know, say) is now the model's failure, not the request's: Fornax4j Server answers it with a 500,
  `server_error` with the code `model_reply_unreadable` (an error event with them once a stream has begun), where it
  answered a 400 that told the client its request was wrong, so that clients dropped it rather than send it again.
  fornax-api's client throws it as a `ServerFailedException` with that `code()`, and in-process the engine's
  `IllegalStateException` (its code `EngineFailure.REPLY_UNREADABLE`, 18), not an `IllegalArgumentException`. The
  same goes for a reply in Fornax4j's generic tool format that ended before its call or answer was complete for another
  reason than `max_tokens`; one cut off by `max_tokens` is still the request's 400
  ([#1059](https://github.com/liberation-data/fornax4j/issues/1059)).
- `EngineFailure.code` (and so `byRequest`, `typed` and `withoutCode`) reads only the code an engine writes at its
  message's start (`llama chat failed (rc=7): ...`): an `(rc=N)` further on, in a file's name or a model's reply that a
  message quotes, is no code ([#1059](https://github.com/liberation-data/fornax4j/issues/1059)).

### Downloads and Fornax4j Studio

- A Hub that can't be reached (a connection refused, a host that doesn't resolve, a timeout, or a TLS handshake that
  fails, such as a mirror whose certificate isn't trusted) is now named in the message, with how that hub is made to
  work offline: `HF_HUB_OFFLINE=1`, or for the shared server `offline = true` in its config file. It used to come out
  of a server's or Studio's download as a bare `java.net.ConnectException`. It is a `HubException` of the new
  `HubException.Reason.UNREACHABLE`, the I/O failure its cause, whose code is `hub_unreachable` as before, and whose
  Studio `reason` is `UNREACHABLE` where it was `IO`; a download still retries a dropped connection before it fails
  so ([#1274](https://github.com/liberation-data/fornax4j/issues/1274)).
- Studio with a Fornax4j Server: cancelling a download while the server's answer to its start is still on its way no
  longer sends the server's download route a second start to stop it. The cancel returns at once, and the download is
  stopped on the server that answered as soon as its answer comes; should no answer come, it is stopped if the server
  lists it downloading. A stop the server refuses now shows as an error in every window following the download, not as
  cancelled, and a slow answer from the server for one model no longer holds up downloads of other models
  ([#1217](https://github.com/liberation-data/fornax4j/issues/1217)).

### Docs

- A new page, How every app shares Fornax4j (`/docs/sharing/`): the contract, a draft until 1.0, for apps that use
  Fornax4j on a desktop machine, in any language: finding and joining the shared server, offering to install it,
  updating it, sharing its models and the GPU, and opting out
  ([#1024](https://github.com/liberation-data/fornax4j/issues/1024)).
- The platforms page and the GPU backends guide say what the weekly CUDA run covers
  ([#1371](https://github.com/liberation-data/fornax4j/issues/1371)), and the Linux install of Fornax4j Studio starts
  with its package repository, so `dnf upgrade` or `apt upgrade` brings new versions
  ([#1326](https://github.com/liberation-data/fornax4j/issues/1326)).

### Fixes

- On JDK 22 and 23, the message for denied native access no longer names `--illegal-native-access=deny`, a flag those
  JDKs don't have ([#1273](https://github.com/liberation-data/fornax4j/issues/1273)).

### The skills plugin

- The skills plugin (0.2.24) runs Fornax4j 0.4.9 through JBang when there's no `fornax` 0.3.14 or newer on your `PATH`
  ([#1278](https://github.com/liberation-data/fornax4j/issues/1278)).

## 0.4.9 (2026-12-25)

No app can move the shared server any more: its data, model cache, Hugging Face token, model folders, Java, libraries
and backend come from the account and `shared-server.properties`, never from the environment of the app that starts
it, so every app starts and finds the same server ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
Fornax4j Studio can run its models on the shared server, and `Fornax.server()` says which server a shared `Fornax` is on
now. Access policies can decide many actions in one call, and decide who sees the server's activity. MedGemma 1.5 4B
is asked with a frequency penalty by default, a native library that fails to load once is tried again, and there are
fixes for fornax-av streams, plugins' model loads and proxies.

### Behaviour changes

- Your environment no longer moves the shared server: `XDG_DATA_HOME`, `LOCALAPPDATA`, `HF_HOME`, `HF_HUB_CACHE`,
  `XDG_CACHE_HOME`, `HF_TOKEN`, `FORNAX_HOME` and `FORNAX_MODEL_DIRS` no longer reach or move its data, model cache,
  token, model folders or fine-tune sets, nor where `fornax pull`, `list` and `info` look, and `HF_ENDPOINT` and
  `HF_HUB_OFFLINE` no longer reach it. Its places are set in `shared-server.properties` (`data-dir`, `model-cache`,
  `model-dirs`) and its token in the model cache's `token` file. A server of an app's own is as before. See The shared
  server's places and settings below ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- The shared server gets only an allowlist of the environment of the app or `fornax server --detach` that starts it:
  no `JAVA_OPTS`, `JAVA_HOME` (but for a launcher with no Java written in), `LD_LIBRARY_PATH`, `FORNAX_BACKEND` or
  secrets ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- The account's home comes from the OS, never `HOME`, `USERPROFILE` or `user.home`, for the shared server, the install
  record and launcher, and install.sh, and `XDG_DATA_HOME` no longer moves where install.sh installs. Run an app that
  joins the shared server with `--enable-native-access=ALL-UNNAMED`, or Java prints a warning
  ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- Fine-tune sets always live in `~/.local/share/fornax/sets`, for every app; `FORNAX_HOME`, `-Dfornax.home` and
  `XDG_DATA_HOME` no longer move them ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- With an access policy, every `GET /health`, so every liveness probe, asks it and makes a usage event, where before
  it asked nothing: a recorder that counts events sees one for each probe. A policy that refuses the kinds it doesn't
  know gives `/health`, the estimate and an `insufficient_memory` 409 with less in them to every caller, operators
  included, until it allows the new `observe` action
  ([#1222](https://github.com/liberation-data/fornax4j/issues/1222)).
- fornax-api reads a total a server leaves out as -1, not 0, and an `insufficient_memory` 409 always says its `limit`
  ([#1222](https://github.com/liberation-data/fornax4j/issues/1222)).
- On a server with an allowed-models file or a plugin's rules, an `insufficient_memory` 409 no longer names models its
  caller may not see ([#1226](https://github.com/liberation-data/fornax4j/pull/1226)).
- MedGemma 1.5 4B (`medgemma-4b`) is asked with a frequency penalty of 0.3 by default for free text, through
  fornax-api, a Fornax4j Server, `fornax chat` and `fornax see`, not only in Studio; an explicit 0 turns it
  off ([#835](https://github.com/liberation-data/fornax4j/issues/835)).
- A client of a server on this machine no longer goes through a proxy the JVM is set to use
  ([#1235](https://github.com/liberation-data/fornax4j/issues/1235)).
- The engines' native sources are unchanged since 0.4.8, so their natives jars are 0.4.7's, as
  `native/natives.properties` pins them (`artifact.version=0.4.7`), not published again. A build that imports the BOM
  needs no change.
- `/health`'s `memory_free` comes from the server's last listing of its devices, not from one made for the request:
  each `/health`, and each model's load and unload, starts the next listing in the background, one at a time, so the
  next answer has it. The new `memory_checked_at`, beside `devices`, says when the memory was read (an ISO-8601
  instant, `null` until the first listing); a caller the access policy doesn't let `observe` the server doesn't get it.
  The pool tells the server of each load and unload through the new `ModelPool.onChange(listener)`, told on the thread
  that loaded or unloaded the model; it adds a listener, and the `Listening` it returns removes it
  ([#1280](https://github.com/liberation-data/fornax4j/issues/1280)).

### Upgrading

- **Upgrading keeps your shared server where it was.** If you set `HF_HOME` (or `HF_HUB_CACHE`), running install.sh
  now records it as `model-cache` in your `shared-server.properties`, so the shared server keeps using your cache
  ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- **If you set `XDG_DATA_HOME` on Linux** and the shared server kept its pins there, install.sh records that folder as
  `data-dir`, so they stay loaded; nothing is moved
  ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- **If you ran install.sh with `HOME` set to another folder** (to keep a trial install apart, say), it now installs
  under your account's real home instead, where every app finds it. To put it elsewhere, set `FORNAX_HOME` and
  `FORNAX_BIN_DIR`; the install record still goes in the account's `~/.local/share/fornax`. The install under that
  `HOME` is left as it is, and install.sh doesn't name it: remove its `.local/share/fornax` and `.local/bin/fornax`
  when you no longer want it ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- **If you installed with `FORNAX_HOME`**, run install.sh again with the same `FORNAX_HOME`: it writes the account's
  install record naming your install ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- **If you relied on `JAVA_HOME`, `LD_LIBRARY_PATH` or `FORNAX_BACKEND` (or `FORNAX_ALLOW_CPU`) for the shared
  server**, run install.sh again to write your Java into the launcher, and set `library-path`, `backend` or
  `allow-cpu = true` in `shared-server.properties` ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- **If you used `FORNAX_MODEL_DIRS`** for the shared server, set `model-dirs` in `shared-server.properties`
  ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- **Fine-tune sets** now always live in `~/.local/share/fornax/sets`, and install.sh moves yours there
  ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- **`fornax pull` puts models where the shared server looks.** If you used `HF_HOME` to fill a cache for an app of
  your own, use `hf download` with that `HF_HOME` instead
  ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- **With a model cache of your own**, give the shared server its Hugging Face token with
  `HF_HOME=<model-cache> hf auth login`, or write it into `<model-cache>/token`
  ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- **`JAVA_OPTS` on `fornax server --detach` no longer reaches the shared server**: settings for its JVM belong in the
  installed launcher ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).

### The shared server's places and settings

- A custom `XDG_DATA_HOME`, `LOCALAPPDATA` or `HF_HOME` (or `HF_HUB_CACHE`, `XDG_CACHE_HOME`) no longer moves the
  shared server's data or model cache: they are the machine's and the account's, never the app's that starts it, so an
  app with a home of its own (a sandbox, a per-app `HOME`) starts and finds the same server as every other. Set them in
  `shared-server.properties` instead: `data-dir` and `model-cache` (a Hugging Face home, what `HF_HOME` would name), in
  the machine's file (`/etc/fornax4j`), which wins unless it says `allow-user-config = true`, or the account's
  (`~/.config/fornax4j`, `~/Library/Application Support/fornax4j` on macOS, `~\AppData\Local\fornax4j` on Windows).
  The machine-wide file is supported on Linux and macOS; on Windows from a later release. Otherwise they are
  `~/.local/share/fornax/server` (or the platform's place under the home) and `~/.cache/huggingface`. A file that is
  malformed, or that someone else could change, fails what could be the shared server and names the file; a server of
  its own warns and starts. `FORNAX_DATA_DIR`, `--data-dir` and `dataDir(path)` still name a server of its own, which
  keeps its caller's cache. When the machine's file doesn't allow yours, the shared server says so once at start, and
  `fornax info` shows it. See the new Shared server config page
  ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- The shared server's old data directory isn't moved: one under a custom `XDG_DATA_HOME` (or `LOCALAPPDATA`) is left
  where it is, and a shared server that finds it, and no new one, says so at start, naming it, to set as `data-dir` or
  to move. install.sh records it as `data-dir` (see Upgrading), as it records an `HF_HOME` or `HF_HUB_CACHE` as
  `model-cache`: it only adds a key no config names yet, and says what it wrote (or, where the machine's config doesn't
  allow yours, says so) ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- A server for the shared server's data directory reads its models from the shared `model-cache` itself, however it was
  started (by an app, by `fornax server` in a shell, by an installed unit), and says once at start which of `HF_HOME`,
  `HF_HUB_CACHE` and `XDG_CACHE_HOME` it ignored ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- The shared server reads its Hugging Face token from its model cache's `token` file, `<model-cache>/token`, alone: no
  app's `HF_TOKEN`, `HUGGING_FACE_HUB_TOKEN`, `HF_TOKEN_PATH` or `HF_HOME` token reaches it, and the launcher takes them
  out of its environment. With the default cache, `hf auth login` writes there already. With no token for a gated or
  private repo, the shared server and `fornax pull` say to put one in that file, rather than to set `HF_TOKEN`. A server
  of an app's own keeps finding its token as before ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- `model-dirs` for the shared server move to `shared-server.properties`: a list of model folders, full paths or `~/...`,
  separated by `:` (`;` on Windows) as `FORNAX_MODEL_DIRS` separates them, set in the machine's or the account's file
  like the other keys (the account's list replaces the machine's where that is allowed). The shared server no longer
  reads `FORNAX_MODEL_DIRS`, `FORNAX_STUDIO_MODEL_DIRS` or `-Dfornax.modelDirs`, and the launcher takes the caller's
  out of its environment, giving it the configured list as `FORNAX_MODEL_DIRS` instead, so an installed launcher from
  before this release still starts it with those folders. A shared server's worker processes are given the same
  environment as it, whether it was started in the foreground or detached. A server of an app's own keeps reading them
  ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- No app's `HF_ENDPOINT` or `HF_HUB_OFFLINE` reaches the shared server: the launcher takes them out of its
  environment, and the shared server asks `https://huggingface.co`, online, whatever its own environment says, so one
  app's mirror or offline setting isn't every app's. A server of an app's own keeps both
  ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- An app that starts the shared server passes it only an allowlist of its environment (the system's basics, the GPU
  drivers' settings and `FORNAX_VERBOSE`), so no app's `FORNAX_JAVA`, `JAVA_HOME` (but for a launcher with no Java
  written in, below), `FORNAX_CLI_LIB`, `FORNAX_LIBRARY_PATH`, `LD_LIBRARY_PATH`, `DYLD_*`, `FORNAX_BACKEND`,
  `FORNAX_ALLOW_CPU`, `JAVA_OPTS`, `FORNAX_OPTS`, `FORNAX_SERVER_COMMAND`, `XDG_DATA_HOME` or secrets reach it; it warns
  once when the app's `HF_HOME` or `HF_HUB_CACHE` names another place, its `FORNAX_HOME` holds fine-tune sets, or its
  `FORNAX_MODEL_DIRS` lists a folder `model-dirs` doesn't. `fornax server --detach` does the same for the shared
  server, keeping the `FORNAX_API_KEY` or `FORNAX_KEYS_FILE` it was given. The app always gives the launcher its data
  directory as `--data-dir`, the shared server's too, so an installed launcher from before this release starts the
  server where apps now look for it. A `fornax server --detach` given the shared server's own data directory is still
  served by the installed user unit or launchd agent ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- The shared server's Java, libraries and backend come from the install and its config. install.sh now writes the Java
  it found into the installed launcher, so the shared server runs on that Java whatever an app's `JAVA_HOME` says. A
  launcher with none written in (one installed before 0.4.9, or when install.sh found no Java 22 or newer) is still
  given the app's `JAVA_HOME`, where it finds Java, so it keeps working. `library-path`, `backend` and
  `allow-cpu = true` in `shared-server.properties` are given to the shared server as `LD_LIBRARY_PATH`,
  `FORNAX_BACKEND` and `FORNAX_ALLOW_CPU`. On macOS, which takes `DYLD_*` out of the environment of the launcher's
  `/bin/sh`, `library-path` is given as `FORNAX_DYLD_LIBRARY_PATH`, which the launcher exports as `DYLD_LIBRARY_PATH`
  for java; a launcher installed before 0.4.9 doesn't, so run install.sh again on a Mac that sets `library-path`. On a
  Mac whose `java` is `/usr/bin/java`, a stub that runs a Java with `DYLD_*` taken out, install.sh writes in the Java
  `/usr/libexec/java_home` names. A unit or agent installed for `--detach` runs with its own environment, so it sets
  `library-path`'s folders itself. `library-path` applies on Linux and macOS; on Windows it has no effect yet, as DLLs
  are found through `PATH`. When a GPU backend fails to load in the shared server, or it finds no GPU, the error names
  the key and the file ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- The account's home, for those places and for the install record and launcher (`~/.local/share/fornax`,
  `~/.local/bin`), comes from the OS's record of the account, never from `HOME`, `USERPROFILE` or `user.home`: its
  passwd entry (`getpwuid_r`) on Linux and macOS, and `SHGetKnownFolderPath` on Windows. So an app whose `HOME` or
  `-Duser.home` is a sandbox's still finds the account's server and the user's install, `PATH` or not. `FORNAX_HOME`
  and `FORNAX_BIN_DIR` are still taken to find the launcher. A home the OS doesn't give is an error, with no fallback,
  for what could be the shared server; a server of its own warns and starts. The lookup is a native call, made once,
  when a shared place is first needed: run an app that joins the shared server with
  `--enable-native-access=ALL-UNNAMED` (`=fornax.api` on the module path), or Java prints a warning the first time
  ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- `fornax pull` now puts models where the shared server looks for them, and `list` and `info` (and the commands that
  load or remove a model) read them there: the shared server's cache, token file, model folders and fine-tune sets,
  found exactly as the shared server finds them. `HF_HOME`, `HF_HUB_CACHE`, `XDG_CACHE_HOME`, `HF_TOKEN`, `FORNAX_HOME`
  and `FORNAX_MODEL_DIRS` no longer move them: when your environment names another place, the command warns once, in
  the same words the shared server uses. Each command says which cache and folders it used, and why
  ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).

### Install and fine-tune sets

- install.sh installs under the account's home from the user database (`getent passwd` on Linux, `dscl` on macOS),
  never `HOME`, and `XDG_DATA_HOME` no longer moves where it installs: `~/.local/share/fornax` and `~/.local/bin`, or
  where `FORNAX_HOME` and `FORNAX_BIN_DIR` name. It fails, saying so, when the user database gives no home, or one
  that isn't a full path, isn't there, can't be written or is `/`, and never falls back to `HOME`
  ([#1305](https://github.com/liberation-data/fornax4j/issues/1305)). An install
  an earlier install.sh made under `$XDG_DATA_HOME/fornax` is left as it is and named at each run, with where the new
  one is and the command that removes the old; its `fornax` link is replaced by the new one's. Apps look for the
  install record and launcher under the account's home first, then under `$XDG_DATA_HOME/fornax`, so an install from
  before is still found. install.sh fixes the permissions of the data directory under the home, as the server now
  takes it, not under `XDG_DATA_HOME` ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- install.sh always writes its install record in the account's `~/.local/share/fornax/install.json`, even with
  `FORNAX_HOME` set: `FORNAX_HOME` only says where the versions and `current` go, and the record names the launcher
  there (`$FORNAX_HOME/fornax-cli-<version>/bin/fornax`), so apps that start the shared server find it. An
  `install.json` an earlier install.sh wrote in `FORNAX_HOME` is removed once the new record is in place, never left as
  the only one. Run again after upgrading, it moves the fine-tune sets you pulled from `$FORNAX_HOME/sets` into
  `~/.local/share/fornax/sets` (renamed when that folder has none and both are on one file system; else it names the
  folders, with where to move them). Nothing is deleted. Apps that start the shared server still read the record in
  `$FORNAX_HOME`, and still find the launcher in `$FORNAX_HOME/current`, when the account's home has none
  ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).
- Fine-tune sets in `~/.local/share/fornax/sets` (your account's data folder) are the shared server's, `fornax`'s
  commands', `Fornax.open`'s and a server of an app's own: `FORNAX_HOME` still says where install.sh puts the versions,
  and the launcher takes `FORNAX_HOME` out of the shared server's environment. An app that keeps its sets elsewhere
  names them to its hub, `FornaxHub.builder().sets(path)` (or `.home(path)`). Sets an app kept in `FORNAX_HOME` or
  `-Dfornax.home` (0.4.8), or in a `~`, relative or `XDG_DATA_HOME` one (0.4.7), are still read while the account's
  folder has none, with a warning that says where to move them; a later release stops looking there
  ([#1261](https://github.com/liberation-data/fornax4j/issues/1261)).

### Joining the shared server

- `Fornax.shared()` joins the shared server again when a request finds it stopped or restarted (a new token, maybe a
  new port), and goes on there, models opened before included. A request is sent again, once, only when its failure
  proves no server acted on it: a 401 or a connection never made. One lost after it was sent is never sent again, so
  a load, download or song is never done twice. Requests that find the server gone at once make one join, a call
  joins at most once, and a closed `Fornax` never joins. The server joined is asked afresh what it takes: context
  sizes, its idle timeout, and the traits of models opened before. A download's or a video's follow-ups (polls, the
  clip, a cancel or DELETE) go only to the server that holds the work, and never start a server. Each asks that
  server to prove it holds the token it was joined with, which is new at each start. A reply that proves it is that
  server, whatever its status; one that doesn't is another server, and the work is lost, unless it is an uncoded
  502, 503 or 504, which is asked again. With no reply at all, the work is lost only if the server's process has
  exited, or the discovery file names another run; otherwise the server may be busy, and it is asked again. A lost
  download is adopted when the server joined is downloading the model or has it whole, and a lost video job fails as
  a `ServerUnreachableException`, never as cancelled. A load is not made again on the server joined.
  `SharedServer.Options.Builder.onRejoin` is told of each server joined again (`SharedServer.Options.onRejoin()`
  gives it back), and `ServerUnreachableException.neverConnected()` says whether a connection was ever made. On any
  remote server, not only a shared one, a video job's poll that fails for a moment (the server lost, a proxy's 502,
  503 or 504) is now asked again, as a download's is, rather than failing the video at once. A keyed Fornax4j Server
  that wrote a discovery file now proves its token on its 503 while its keys file can't be read, so a shared client
  keeps its work there ([#1214](https://github.com/liberation-data/fornax4j/issues/1214)).
- `Fornax.server()`: the shared server a `Fornax` from `Fornax.shared()` is on now, as a
  `ServerDiscovery.RunningServer` (its URL, process and token), for an app's own requests to it; empty for any other
  `Fornax`. It changes when the shared server restarts and is joined again: read it again in `onRejoin`, which is told
  once it gives the new server. `onRejoin` is still never told of the first join. Its `toString()` hides the token
  ([#1264](https://github.com/liberation-data/fornax4j/issues/1264)).
- `SharedServer.Options.Builder.olderInstall(told)`: an app that bundles a launcher (`serverCommand`) can have an
  installed one too old for it passed over for its own, telling it which and why (`SharedServer.OlderInstall`): one
  whose install record says a version below the range, before it runs, or one that exits 2 at `--detach`. Off by
  default. `clientVersion(version)` is public, for an app whose jar's manifest doesn't say its Fornax4j version
  ([#1205](https://github.com/liberation-data/fornax4j/issues/1205)).
- `SharedServer.connect` interrupted while a launcher starts the shared server no longer kills that launcher: the
  start goes on, and the next call joins the server it starts. A launcher is still killed once its wait and grace have
  passed ([#1264](https://github.com/liberation-data/fornax4j/issues/1264)).

### Fornax4j Studio

- Fornax4j Studio's backend can run its models on the shared server: `FORNAX_STUDIO_ENGINE=shared` joins the server
  this user's apps share through `Fornax.shared(options)`, or starts it, with `FORNAX_STUDIO_SERVER_COMMAND` naming
  Studio's own launcher for a machine without Fornax4j installed. A restarted server is joined again by fornax-api's
  rule: a request the old token was refused for (a 401), or one that never connected, is sent again, once; one lost
  after it was sent fails as the server can't be reached and is never sent again, so a load or a chat never runs
  twice. Studio logs one line for each server joined again, and its status and health follow the server the client
  is on now (`Fornax.server()`). A request that starts the server again waits for the start too, its wait longer by
  the start's timeout (30 s). One that can't be joined at start doesn't stop the backend: each request tries to join
  it first ([#1264](https://github.com/liberation-data/fornax4j/issues/1264)). `GET /api/placement` says `shared`,
  why it couldn't be joined (`notJoined`), and the installed launcher passed over for Studio's own (`olderInstall`).
  With it, video says it needs Studio's own server, plugins aren't loaded, and the Hugging Face token is the server's
  own (`HF_TOKEN`, or the file `hf auth login` writes)
  ([#1205](https://github.com/liberation-data/fornax4j/issues/1205)).
- Fornax4j Studio's backend upsamples an image's prompt: `"upsample": true` on `POST /api/image`, here or on a server,
  with the caption drawn from in `done`'s `revisedPrompt`, one request upsampling at a time. `POST /api/models/pull`
  and `/plan` take `with`, a catalogue set's optional groups (`{"id": "flux3-klein", "with": ["pup"]}`), and
  `GET /api/models` gives a preset with an upsampler the default `upsampler`. From Java, `PromptUpsampler.set(name)`
  and `pullCommand(set)` (fornax-sd) find the set an upsampler belongs to and the command that pulls it;
  `ModelCatalog.pullCommand(set, groups)` and `ModelPool.workingBytes()` are public
  ([fornax-studio#226](https://github.com/liberation-data/fornax-studio/issues/226)).
- Fornax4j Studio's backend sees a page that closes its stream within about a tenth of a second on Linux and macOS, as
  fornax-server sees a client go, rather than at the first keep-alive that fails, up to half a minute later: a request
  waiting for the server's work, or to upsample, stops sooner
  ([fornax-studio#226](https://github.com/liberation-data/fornax-studio/issues/226)).

### Access policies and the server

- `BatchAccessPolicy`, an `AccessPolicy` that also decides many actions in one call: `decideAll(caller, actions)`.
  The server's model listing asks a policy that implements it about all its models in one call, rather than once per
  model. So does what answers through the listing: `GET /v1/models/{id}`, a download's answer and its cancel's. The
  call takes one of the policy's 64 places and has one 5-second time limit, so a policy that records each decision
  durably before it answers can write them all at once. `decideAll` answers a `Map<Action, Decision>` with exactly one
  entry for each action given, keyed by that action, so it may be built in any order; no key or value is null, and
  each decision means what `decide` would answer alone. A plain `AccessPolicy` (a lambda, a proxy) is asked `decide`
  on each model, each with its own time limit, as before. On success a listing's record holds the actions its lone
  decides would, each asked or not as then, those in the call first, save for a model that changed or went between
  the call and the listing, whose action as the call found it stays in the record too. A call that throws or is late
  fails every action in it with a 503, each recorded as asked where the call was made, since all were then handed to
  the policy; a call given up on before its thread began it records them not asked. So does a map whose keys aren't
  exactly the actions given, null, or holding a null key or value or anything but a `Decision`: none of it is taken
  ([#1219](https://github.com/liberation-data/fornax4j/issues/1219)).
- An access policy decides who sees the server's activity: a new `Action` kind, `observe`, with model `(server)`,
  asked once per `GET /health`, per `GET /v1/models/{id}/estimate` and for an `insufficient_memory` 409. A caller it
  refuses gets the same answer with less in it: `/health` without `gpu`, `budget`, each device's `memory_free` and
  `memory_total` (its `label` without the memory) and each plugin's `url`; an estimate without `budget_bytes`,
  `available_bytes`, `pin_cap_bytes` and `pinned_bytes`; a 409 with only the model's `id` and `pinned`,
  `needed_bytes`, `max_context_length`, `limit` and the `holders`, plus `visible_holders_bytes`, the sum of the
  `resident_bytes` of the holders it lists (the pinned ones alone for `pin_cap`; for `budget`, those in use too, so
  not strictly what unloading them would free), and a message that quotes that sum and none of the other totals.
  Still visible: whether a load would fit (`fits`, `pin_fits` and the 409; one estimate of up to 16 sizes, each with
  its `memory_bytes`, narrows the free memory and the pin cap's room to one size step in a single call), a video
  job's own `queue_position`, each device's `description`, and timings such as detection's `waited_ms` and
  `loaded_ms` and a stream's loading comment. Not yet covered: the voice plugin's address on `GET /api/voice` and the
  video 429s' totals and timing. A policy that fails on it gives the same reduced answer, recorded as `FAILED`.
  Without a policy, `/health` and the estimate are as before, and the 409 is too but for its `limit`
  ([#1222](https://github.com/liberation-data/fornax4j/issues/1222)).
- An `insufficient_memory` 409 says what refused it in `limit`, `budget` or `pin_cap`, always; fornax-api's
  `NoRoomException.limit()` reads it, and works it out from `pin_cap_bytes` for a server from before it. fornax-api
  reads a total a server leaves out as -1, not said, rather than 0: `ContextEstimate`'s `budgetBytes`,
  `availableBytes`, `pinCapBytes` and `pinnedBytes`, and `NoRoomException.available()`. Fornax4j Studio leaves such a
  figure out of what it gives its page, and gives it an `insufficient_memory` refusal's `limit`
  ([#1222](https://github.com/liberation-data/fornax4j/issues/1222)).
- The server asks its access policy once per request for each action on a model, whatever name the model was asked
  by, and checks the allowed-models file every time, so a decision on one model never stands for another id or
  spelling served by the same files ([#1225](https://github.com/liberation-data/fornax4j/issues/1225)).
- On a server with an allowed-models file or a plugin's rules, the `insufficient_memory` 409 no longer names models
  its caller may not see: a loaded model that the caller's `GET /v1/models` leaves out is no longer in `holders` or
  named in the message. The 409's figures are as before; server-wide totals are handled separately. With no rules, or
  nothing hidden, the 409 is unchanged ([#1226](https://github.com/liberation-data/fornax4j/pull/1226)).

### Models

- MedGemma 1.5 4B (`medgemma-4b`) is asked with a frequency penalty of 0.3 by default: in-process through
  fornax-api, on a Fornax4j Server's `/v1/chat/completions` (so through Studio's `RemoteChat` too) and in `fornax chat`
  and `fornax see`, not only in Studio's Inspect window; a `LlamaModel` you load yourself is asked as you give it.
  Greedy, it can list "Cannot assess for ..." lines until the token cap
  ([#832](https://github.com/liberation-data/fornax4j/issues/832)). A model's default applies only when the request
  sets none, and only to free text: a request with a JSON schema, a JSON `response_format`, a grammar or tools to call
  is asked without it. An explicit value always wins, and an explicit 0 means off. The catalogue carries it as the
  model's `ModelSet.chatDefaults()` (`ModelCatalog.chatDefaults(name)`; `chatDefaults` in the website's catalogue);
  `LlamaModel.Options` takes a `frequencyPenalty`, and `fornax chat` and `fornax see` a `--frequency-penalty`;
  Studio's `/api/chat`, `/api/chat/tools` and `/api/inspect` take a `frequencyPenalty` of their own, 0 included, and
  work out the value once for each chat they start (the page's, else the model's default for free text, else 0),
  sending it as an explicit number to a model on this computer and to a Fornax4j Server alike. Defaults go by
  catalogue name alone: a GGUF given by path or reference gets none, Studio's chat models found by their files
  included. A default applies only where the engine takes the option: jitllm is given none, and still refuses a value
  set by hand ([#835](https://github.com/liberation-data/fornax4j/issues/835)).

### Fixes

- A native library that can't be found or loaded the first time it's used no longer fails its engine for the life of
  the JVM. Each later use tries again, so a library unpacked or a setting fixed since is found, and one that still
  fails says why with the lookup's own `UnsatisfiedLinkError`, not `NoClassDefFoundError: Could not initialize class`.
  This covers llama.cpp's models, chat-template and header reads and device list, stable-diffusion.cpp, text to speech,
  whisper.cpp and its voice detector ([#1262](https://github.com/liberation-data/fornax4j/issues/1262)).
- A server with a plugin loaded (the voice plugin, say) loads llama-engine models again. The natives jar is looked for
  through fornax-core's own class loader first, then the thread's context loader, then the system loader, and taken
  from the first whose natives can be used (of the backend asked for, built from the sources this fornax-core binds
  to), so a library first needed on a thread whose context loader is a plugin's, which sees only the plugin API, is
  still found; before, listing models as the plugin started failed to find `libfornax_llama`, and every later load or
  size estimate failed with `Could not initialize class org.fornax4j.llama.GgufHeaders$Here`
  ([#1259](https://github.com/liberation-data/fornax4j/issues/1259)).
- A client of a server on this machine (the shared server, any loopback URL, and Studio's checks of the server set in
  Settings) talks to it directly, never through a proxy the JVM is set to use
  ([#1235](https://github.com/liberation-data/fornax4j/issues/1235)).
- A fornax-av stream whose decoding an error in the worker ended (out of memory as it started, say) ends at once,
  failed (TOO_LARGE for out of memory), rather than leaving a `finish` to wait until its time limit
  ([#1241](https://github.com/liberation-data/fornax4j/issues/1241)).
- A fornax-av stream whose decoding thread fails to start is dropped as its open fails, rather than counting among
  the worker's streams until the worker ends ([#1243](https://github.com/liberation-data/fornax4j/issues/1243)).
- An app that joins a server just started, or one that had never listed its devices, no longer takes it as not
  running. The server lists its devices as it starts and is announced once they are listed, so `/health` answers at
  once, never listing them on a request's time; before, the first `/health` loaded the engine library, which could
  take longer than the 2 s a client gives it. A listing that hangs (a stuck GPU driver) holds the announcement for 10 s
  at most: the server is then announced without its devices, saying so in its log, and `/health` lists them once the
  listing returns ([#1280](https://github.com/liberation-data/fornax4j/issues/1280)).

### Deprecated

- `ServerDiscovery.dataDir(UnaryOperator<String>, String, String)`, the home given as a `String`, in favour of
  `dataDir(UnaryOperator<String>, String, Supplier<String>)`, which asks for the account's home only when it needs it.
  It works as the new one does (the shared server's data directory without `FORNAX_DATA_DIR`); to be removed in
  0.5.0 ([#1272](https://github.com/liberation-data/fornax4j/issues/1272)).
- Reading an install record from a legacy place, `$XDG_DATA_HOME/fornax` (where install.sh up to 0.4.8 installed when
  `XDG_DATA_HOME` was set) or `$FORNAX_HOME`, when the account's `~/.local/share/fornax` has none. It works as before;
  to be removed in 0.5.0 ([#1272](https://github.com/liberation-data/fornax4j/issues/1272)). Run install.sh again to
  move to the account's home.

## 0.4.8 (2026-12-23)

The apps of one user on one machine can share one Fornax4j Server, so each model is loaded once for all of them:
`Fornax.shared()` (or `SharedServer.connect()`) in fornax-api joins the server that is running, or starts one with
`fornax server --detach`, which goes on after the app that started it quits. A server says its version and
compatibility line at `GET /v1/info`, so a client can check it is one it can use, and install.sh records each install
for apps to find its launcher. Fine-tune sets now follow install.sh's rule for `FORNAX_HOME`; sets kept by the old rule
are found where they are. install.sh no longer fails in a folder with a backslash in its path, and a gate's refusal is
a public `RefusedException`. Linux and macOS: starting a shared server on Windows is not yet available.

### Behaviour changes

- Fine-tune sets follow install.sh's rule: `-Dfornax.home`, `FORNAX_HOME` and `XDG_DATA_HOME` are each taken only as
  a full path. If one of them is set to a value that isn't (`FORNAX_HOME=~/fx`, `fx`), your sets are found where they
  are, and a warning names both folders. See Fine-tune sets below
  ([#1204](https://github.com/liberation-data/fornax4j/issues/1204)).
- install.sh takes a `FORNAX_HOME` or `XDG_DATA_HOME` that isn't a full path as unset, and warns of `FORNAX_HOME`; it
  installs in `~/.local/share/fornax` (or `$XDG_DATA_HOME/fornax`) instead. See Install below
  ([#1189](https://github.com/liberation-data/fornax4j/issues/1189)).
- fornax-core's `GateRefusedException` is an `IllegalStateException` now (it was a plain `RuntimeException`), and an
  in-process listing (`Fornax.models()`) throws a gate's undecided refusal rather than leaving models out. See Gates
  below ([#1178](https://github.com/liberation-data/fornax4j/issues/1178)).
- The engines' native sources are unchanged since 0.4.7, so their natives jars are 0.4.7's, not published again. A
  build that imports the BOM needs no change.

### The shared server

- fornax-api: `SharedServer.connect()` and `Fornax.shared()` join the Fornax4j Server this user's apps share on this
  machine, or start it when none runs, so each model is loaded once for every app. A running server is found by its
  `server.json` and its version checked with `GET /v1/info` (by default the client's own line at its version or
  later; `versions("[0.4.8,0.5)")`, `"0.4"` or `"*"` for others). With none, it runs `fornax server --detach` through
  `FORNAX_SERVER_COMMAND` (an override), else the launcher install.sh's record names, else install.sh's plain paths
  (each refused if someone else could change it), else the app's bundled one (`serverCommand`), never one on `PATH`, and
  finds the server it started; that server keeps running after the app quits. Failures are a `SharedServerException`:
  `NotInstalled`, `IncompatibleServer`, `ServerStartFailed`, `StartTimedOut` or `NotRunning`. Linux and macOS;
  starting one on Windows is not yet available (part of [#939](https://github.com/liberation-data/fornax4j/issues/939)).
- `fornax server --detach` starts a server that goes on after whatever started it ends, on Linux and macOS. It goes
  through the systemd user unit (`fornax4j-<line>.service`) or launchd agent (`org.fornax4j.server-<line>`) installed
  for its version line, for a plain `--detach` with no other options; else, on Linux with systemd 250 or later and the
  user's systemd running, as a transient unit through `systemd-run --user` (`fornax4j-<line>-<hash>.service`), so a
  desktop app's cgroup scope no longer takes the server along when it stops, its environment passed by name, no value
  on a command line; else in a session of its own, with SIGHUP ignored and stdin from `/dev/null`. Its output is
  appended to an owner-only `server.log` beside `server.json`, set aside as `server.log.1` past 10 MiB. The command
  waits until the server serves (`--wait N` seconds, 120 by default) and prints its URL, then `pid N`, on stdout, and
  the serving line names the unit and how to stop it. It exits 0 serving; 3 when a server is running for the data
  directory already, naming it; 4 when the server is still starting after the wait, and goes on; and 1 when it fails
  to start, with its exit code and the end of its log. It is refused with `--exit-on-stdin-eof` and `--no-discovery`,
  and on Windows, where it isn't available yet ([#1188](https://github.com/liberation-data/fornax4j/issues/1188),
  [#1193](https://github.com/liberation-data/fornax4j/issues/1193)).
- Fornax4j Server's `GET /v1/info`, behind its keys as every route is: its version, its compatibility line (`0.4`
  while before 1.0), its plugins' names and versions, and how it was installed (`"installed": "install.sh"` for a
  `fornax server` run by the launcher install.sh recorded, else `unknown`), so a client that found a running server can
  check it is one it can use. fornax-api's `CompatibilityLine.of(version)` gives the line by the same rule
  ([#1187](https://github.com/liberation-data/fornax4j/issues/1187),
  [#1189](https://github.com/liberation-data/fornax4j/issues/1189)).
- `FornaxServer.Builder.requireDiscovery(true)`: a server that clients must find by its `server.json` fails rather
  than serves when it can't be, refusing at `build()` a host it writes no file for and stopping at `start()` when it
  can't write the file; off by default ([#1188](https://github.com/liberation-data/fornax4j/issues/1188)).

### Install

- install.sh records each install in `install.json` in its install home (`$FORNAX_HOME`, by default
  `~/.local/share/fornax`): format 1, the installed version's launcher by its real path, the version (no compatibility
  line: `CompatibilityLine.of(version)` gives it), `installedBy: "install.sh"` and when, `0644`, written by a rename.
  `SharedServer.connect()` starts the server with the launcher the record names, after `FORNAX_SERVER_COMMAND`; the
  record and the launcher are refused if someone else could change them, and a record of another format, malformed, or
  naming no executable launcher is passed over. A record of a version on another line is still the one run, and its
  server refused by its version. Windows has no record yet
  ([#1189](https://github.com/liberation-data/fornax4j/issues/1189)).
- install.sh takes a `FORNAX_HOME` or `XDG_DATA_HOME` that isn't a full path as unset, as apps reading the record do,
  and says so of `FORNAX_HOME` in a warning ([#1189](https://github.com/liberation-data/fornax4j/issues/1189)).
- install.sh installs into a `FORNAX_HOME` whose path has a backslash in it: its checksum check reads the download
  from stdin, so GNU `sha256sum` no longer escapes the name and puts a `\` before the hash, which made it refuse the
  download as a bad one ([#1202](https://github.com/liberation-data/fornax4j/issues/1202)).

### Fine-tune sets

- Fine-tune sets are kept in the folder install.sh installs in and apps look in, by install.sh's rule:
  `-Dfornax.home`, `FORNAX_HOME` and `XDG_DATA_HOME` are each taken only as a full path, and otherwise as unset. Up to
  0.4.7 `fornax pull` kept sets where a value that isn't a full path (`~/fx`, `fx`) pointed, not where install.sh
  installed. Those sets are found where they are, used there while the new folder has none, and nothing is moved; a
  warning, once a run, names both folders. To move them, see [Moving fine-tune sets from an earlier
  folder](https://fornax4j.org/docs/guides/models/#moving-fine-tune-sets-from-an-earlier-folder). Finding sets at the
  old place will be removed in a later release ([#1209](https://github.com/liberation-data/fornax4j/issues/1209));
  move them before then ([#1204](https://github.com/liberation-data/fornax4j/issues/1204)).

### Gates

- `RefusedException` in fornax-api: a gate's refusal of a model call, or a gate that couldn't decide, which a server's
  plugin and any in-process caller can catch, with `status()` (403 refused, 503 undecided), `code()` and
  `isUndecided()`. fornax-core's `GateRefusedException` is one, and is an `IllegalStateException` now (it was a plain
  `RuntimeException`): a `catch (IllegalStateException e)` around an in-process call catches a gate's refusal too
  ([#1178](https://github.com/liberation-data/fornax4j/issues/1178)).
- An in-process listing (`Fornax.models()`) no longer hides a gate that couldn't decide as models left out: it throws
  the undecided refusal, as a server's listing fails with a 503; a model refused is still left out
  ([#1178](https://github.com/liberation-data/fornax4j/issues/1178)).

### Release and build

- Builds check the SHA-256 of every dependency they resolve, and the Gradle wrapper pins its distribution's SHA-256
  ([#1166](https://github.com/liberation-data/fornax4j/issues/1166),
  [#1168](https://github.com/liberation-data/fornax4j/issues/1168)).
- The release workflow publishes to Maven Central through one script, which reads a 429 as "can't tell"; the signing
  key and the Central Portal token are the release environment's alone, and a dry run signs with a throwaway key
  ([#1126](https://github.com/liberation-data/fornax4j/issues/1126),
  [#1170](https://github.com/liberation-data/fornax4j/issues/1170),
  [#1171](https://github.com/liberation-data/fornax4j/issues/1171)).

### The skills plugin

- The skills plugin (0.2.23) runs Fornax4j 0.4.7 through JBang when there's no `fornax` 0.3.14 or newer on your `PATH`
  ([#1149](https://github.com/liberation-data/fornax4j/issues/1149)).

## 0.4.7 (2026-12-21)

In 0.4.6, a reply from gpt-oss (or another sliding-window model) on Vulkan could differ from the same prompt read whole
when its prompt's start was kept, and could repeat itself without ending until `max_tokens`. 0.4.7 fixes it: a kept
prompt gives the same reply as a whole read, to the last bit, on these models too. A kept prompt now belongs to the
caller whose chat left it, so on Fornax4j Server one caller's chat never reuses another's. The request log says each
request's class and its time parked at the GPU gate, each chat has a line of its own with the engine's timings, and chat
replies carry `cached_tokens` and llama-server's `timings`. A server can run only the models a file lists, and take an
organisation's own rules and records from plugins: who each request is for, what it may do, and a record of it.

### Behaviour changes

- A llama chat's kept prompt start belongs to the caller whose chat left it: on Fornax4j Server each caller a plugin
  identifies, or without one each API key, so another caller's chat that starts the same way reads its whole prompt. A
  server with neither, or with one key, and a model used from your own code, keep prompts as before. The native API's
  `fornax_llama_chat_json`, `_images`, `_media` and `fornax_llama_batch_add_json` take a new last argument, `uint64_t
  caller`. See Chat below ([#1130](https://github.com/liberation-data/fornax4j/issues/1130)).
- `LocalRuntime.gate(gate)` sets a gate once, before the runtime's first use, for its life; a second gate, `gate(null)`
  or a gate set after a use is refused. `LocalRuntime.manage` and `estimate` no longer take a check: set one with
  `loadable(check)`, once, as a gate is. See Embedding the runtime below
  ([#1069](https://github.com/liberation-data/fornax4j/issues/1069)).
- With a plugin's policy or recorder, a server request's decisions end with its record: a later decision on it (work
  still running for a client that went) is refused with a 503. No request answered in full is refused by this. See
  Rules and records below ([#1137](https://github.com/liberation-data/fornax4j/issues/1137)).
- The engines' natives jars are published anew, at 0.4.7, as their native sources changed (llama.cpp's patches and the
  engine's timings). A build that imports the BOM needs no change.

### Chat

- In 0.4.6, a reply from gpt-oss (or another sliding-window model) on Vulkan could differ from the same prompt read
  whole when its prompt's start was kept from the chat before, and could repeat itself without ending until
  `max_tokens`. Its logits were off by up to 0.19 when the last reply had left freed cells that the new prompt didn't
  fill, as when the same prompt is sent again. The freed cells are now zeroed from an input rather than from an
  operation that Vulkan's graph reordering could move, and a kept prompt gives the same reply as a whole read to the
  last bit again ([#1138](https://github.com/liberation-data/fornax4j/issues/1138)).
- A llama chat's kept prompt start belongs to the caller whose chat left it: only that caller's next chat keeps it. On
  Fornax4j Server each caller a plugin identifies is a caller of its own, and without one each API key is, so a chat
  for another caller that starts the same way reads its whole prompt, with `cached_tokens` 0, and with slots it isn't
  given the slot that holds the other caller's start. A server with neither, or with one key, has one caller, and a
  model used from your own code keeps its prompts as before. It holds in an isolated model's worker process too
  ([#1130](https://github.com/liberation-data/fornax4j/issues/1130)).
- Fornax4j Server's chat replies carry `usage.prompt_tokens_details.cached_tokens`, the prompt's tokens a llama model
  kept from its last chat, as OpenAI's do: in a reply and in a streamed one's `include_usage` chunk, so a server user
  can see whether a prompt was reused. Engines that count none (jitllm) leave `prompt_tokens_details` out, as before
  ([#1117](https://github.com/liberation-data/fornax4j/issues/1117)).
- Chat replies, and a streamed one's last chunk, carry llama-server's `timings` (`cache_n`, `prompt_n`, `prompt_ms`,
  `predicted_n`, `predicted_ms` and their rates), which fornax-llama's engine now measures per request, serial and in
  each slot, as llama-server's slots do, and returns with its usage
  ([#1086](https://github.com/liberation-data/fornax4j/issues/1086)).

### The request log

- Each request's line in the log says the class its work ran at (`live`, `interactive`, `batch` or `background`: its
  kind's, lowered by `X-Fornax-Priority`), how long its engine calls were parked at the GPU gate and over how many
  parks, and the starved steps they ran: `POST /v1/images/generations 200 412.30s batch parked 318.0s/12 starved 4`. A
  part that would be zero is left out. A streamed reply's line has its totals once the stream ends; a request's engine
  calls add up. `GpuGate.Job` gains `parks` and `parked`, a call's own parks and the time in them apart from its wait
  for the batch turn, and `/health`'s `last_job` has them as `parks` and `parked_ms`
  ([#1086](https://github.com/liberation-data/fornax4j/issues/1086)).
- Each chat request has a line of its own as it ends, for telling why a turn was slow, with no content, caller or key:
  its model, class and how it ended (finished; the client gone while queued, reading its prompt, generating or sending;
  refused; failed, a streamed reply's mid-stream failure too), when it arrived, its wait for its model and GPU turn, its
  load, the prompt's tokens and those kept, the prompt's read, the time to first output, the tokens generated, the
  total, and its GPU parks: `chat qwen3-4b interactive finished arrived 2026-12-21T09:14:03.120Z queued 0.00s prompt
  25830 kept 25000 read 4.21s first 4.35s generated 312 total 9.80s`. Its `read` and `first` are made from the engine's
  `timings` ([#1086](https://github.com/liberation-data/fornax4j/issues/1086)).

### Rules and records

- `fornax server --allowed-models FILE` (`FornaxServer.builder().allowedModels(path)`) runs only the models the file
  lists, by id or by the SHA-256 of a model's main file, read once at start and held to the keys file's ownership rule.
  Any other model is refused (403) through the runtime's `Gate` before anything is downloaded, loaded or read, and left
  out of `GET /v1/models`; `POST /v1/videos` refuses one when it is asked for, making no job. With the file, a video job
  is seen only by the caller whose API key made it. Without one, no gate is set and nothing changes
  ([#1069](https://github.com/liberation-data/fornax4j/issues/1069)).
- Fornax4j Server takes an organisation's own rules and records from a plugin it names (`caller`, `decision` and
  `record` in the plugins file, or the builder's `callerFrom`, `decisionFrom` and `recordFrom`): an `Identifier` says
  who each request is for (its 401 may carry a `WWW-Authenticate` challenge), an `AccessPolicy` decides each `Action`
  on a model once its name is resolved and before anything is downloaded, loaded or read (a refusal is a 403 with its
  reason), and a `UsageRecorder` is given an `Event` for each request, off the request's thread, with the request's id
  and a count of records dropped past a full queue. Each supplier is asked within a time limit
  (`AccessPolicy.TIME_LIMIT`), on a thread of its own, and fails closed (a 503); with a policy or a recorder, work with
  no request behind it is refused. The plugins that supply them start before the server's own start work, so the models
  it starts with are decided on and recorded by plugins that have started. They are decided through the runtime's
  `Gate`, after the allowed-models file, and the server sets the gate only when one of them is given. A request's load
  of a model the server keeps pinned, and that isn't pinned, loaded and well now, asks `pin` as `(server)`, with the
  request's id, and is recorded so; a `pin` refused there is logged and the model loads without it, where a pin over
  the pin cap or the memory budget still fails the request. Saved pins refused at start are logged in one line, by
  count and the first ten names, and stay saved. `LocalRuntime.savedPins(saved, contextSize, decided)` lets a host
  decide that pin as it likes ([#1069](https://github.com/liberation-data/fornax4j/issues/1069)).
- A server request's decisions end with its record: once the `Event` given to a plugin's `UsageRecorder` is made, any
  later decision on that request (work still running for a client that went) is refused with a 503, "the request has
  ended", and the `AccessPolicy` isn't asked. An action still being handed to the policy as the request ends is waited
  for, at most the policy's time limit, so the `Event` holds every action the request will ever decide on, each marked
  by whether the policy was asked (`Event.asked(i)`). Streamed replies (a chat's, speech's, a transcription's progress)
  are recorded as their stream ends, and a video's clip is still decided on and recorded as its own call. The server's
  own work and a plugin's start end the same way as they return
  ([#1137](https://github.com/liberation-data/fornax4j/issues/1137)).
- `fornax server --require-plugin NAME[:POINT,...]` (`FornaxServer.builder().requirePlugin(name, points)`, with
  `FornaxServer.Point`) names a plugin the server must have, apart from the plugins file: the server doesn't start
  unless that plugin is loaded, starts, and is the one named for each `caller`, `decision` or `record` point given, and
  the error names the plugin and what is missing. A missing plugin or point is found before any plugin starts or any
  model loads ([#1118](https://github.com/liberation-data/fornax4j/issues/1118)).
- fornax-server publishes test fixtures (Gradle's `testFixtures` of `org.fornax4j:fornax-server`, or the classifier
  `test-fixtures` in Maven) with `TestEngines.builder(dir, models...)`: a `FornaxServer.Builder` whose `/v1` routes run
  through the server's own runtime, a plugin's identifier, policy and recorder, and the allowed-models file, over an
  engine that loads nothing, needs no native library and gives canned replies. Each catalogue model named is written to
  `dir` as headers alone, laid out as the Hugging Face cache holds a download, so a policy decides on it by its
  catalogue id and its main file's SHA-256, as on a server with the model. A plugin's integration test can then check
  its rules and records end to end ([#1121](https://github.com/liberation-data/fornax4j/issues/1121)).

### Embedding the runtime

- `LocalRuntime.gate(gate)` sets a gate once, for the runtime's life, before anything is asked of it: a second gate,
  `gate(null)`, or a gate set once the runtime has been used with none (a lease or pin through its `models()` among the
  uses), is refused, so nothing found or loaded without the gate is used under it. `LocalRuntime.manage` and `estimate`
  no longer take a check: the host sets one with `loadable(check)`, once, before the runtime's first use, as a gate is.
  A listing leaves out a model whose `INFO` a gate refuses, rather than failing, and so does an in-process provider's
  (`InProcessProvider`) ([#1069](https://github.com/liberation-data/fornax4j/issues/1069)).

### The skills plugin

- The skills plugin (0.2.22) runs Fornax4j 0.4.6 through JBang when there's no `fornax` 0.3.14 or newer on your `PATH`
  ([#1082](https://github.com/liberation-data/fornax4j/issues/1082)).

### Fixes

- A server with a data directory no longer reads every cached model at start to pin again the saved pins of the models
  it starts with: it looks only at the models saved as pinned. Until now each cached model's header, sizes, contexts and
  voices were read at start, even with no pins saved, and with a gate set each was also decided on, so a machine with
  many cached models could take a minute or more before its first request was answered
  ([#1122](https://github.com/liberation-data/fornax4j/issues/1122)).

## 0.4.6 (2026-12-20)

A chat whose prompt starts as the last one did now reads only the rest, so a conversation's next turn or a tool call's
second round answers sooner, with the same reply to the last bit. A chat stopped while it reads its prompt stops within
one ubatch, and the server notices a client that has gone before it writes anything. The GPU gate bounds how long
interactive work can starve a batch job, without slowing a chat that is still reading its prompt, and on Vulkan a live
speech decode no longer waits out an image step. Whoever embeds a `LocalRuntime` can set a `Gate` that decides on every
use of a model, and resolve a model's name once to its files, each known by its content hash.

### Known issue

On Vulkan, with a sliding-window model (measured on gpt-oss-20b), a chat that reuses a kept prompt isn't always the same to
the last bit as one that reads the whole prompt, as these notes say it is. It happens when the new part of the prompt is
shorter than what was freed since, for example when the same prompt is sent again. The 64 tokens compared were the same each
time, but sampling could pick another one. Qwen3 4B, which has no sliding window, was exact. `--no-full-window-cache` avoids
it on these models, as every prompt is then read whole ([#1138](https://github.com/liberation-data/fornax4j/issues/1138)).

Fixed in 0.4.7: a kept prompt gives the same reply as a whole read on these models too.

### Behaviour changes

- A chat whose prompt starts as the model's (or its slot's) last chat prompt did keeps that start in the KV cache and
  reads only the rest; the reply is the same to the last bit, and `chatJson`'s reply gains
  `usage.prompt_tokens_details.cached_tokens`. A model with slots now gives a chat the slot whose last prompt shares the
  most. A sliding-window model (gpt-oss, Gemma 2 to 4) does so with the full window cache it was already loaded with;
  `--no-full-window-cache` (`fullWindowCache(false)`) gives it the window's size, for less memory, and reads every
  prompt whole. See Chat below ([#1043](https://github.com/liberation-data/fornax4j/issues/1043)).
- The GPU gate bounds how long a batch call can be starved: one parked more than half of the last 60 s runs its next
  step as soon as no live call is running (`-Dfornax.gpu.starveWindowMs`, 0 for never), though not while an interactive
  call is still before its first output, for at most 60 s. Under steady interactive work a batch job now gets about half
  the GPU's time, so a live call more often shares the GPU with a batch step. A record pattern on `GpuGate.Stats` and on
  `GpuGate.Job` names new components; their old constructors are kept. See GPU scheduling below
  ([#1045](https://github.com/liberation-data/fornax4j/issues/1045),
  [#1097](https://github.com/liberation-data/fornax4j/issues/1097)).
- On Vulkan, stable-diffusion.cpp's engine keeps at most four GPU submissions in flight (`GGML_VK_MAX_INFLIGHT` sets
  another bound, 0 for none), where it queued a whole step's
  ([#1091](https://github.com/liberation-data/fornax4j/issues/1091)).
- Fornax4j Server stops a request whose client closes its connection while it waits or reads its prompt, streamed or
  not, and logs it as 499; a streamed chat whose client has gone while it waits for its turn is never run
  ([#1098](https://github.com/liberation-data/fornax4j/issues/1098),
  [#1054](https://github.com/liberation-data/fornax4j/issues/1054)).
- The engines' natives jars are published anew, at 0.4.6, as their native sources changed (patches to llama.cpp and
  stable-diffusion.cpp). A build that imports the BOM needs no change.

### Chat

- A chat whose prompt starts as the model's (or its slot's) last chat prompt did keeps that start in the KV cache and
  reads only the rest, so a conversation's next turn or a tool call's second round answers sooner. The reply is the same
  to the last bit as a whole read's: only whole 512-token ubatches are kept, which the rest meets as a whole read does.
  `usage.prompt_tokens_details.cached_tokens` in `chatJson`'s reply counts them. Prompts with media, and recurrent or
  hybrid models, are read whole as before; a model with slots gives a chat the slot whose last prompt shares the most. A
  sliding-window model (gpt-oss, Gemma 2 to 4) keeps a start too, with the window cache as large as its context that it
  was already loaded with, and the model pool's budget already counted
  ([#1043](https://github.com/liberation-data/fornax4j/issues/1043)).
- A sliding-window model's full window cache can be turned off, for less memory and every prompt read whole: `new
  LlamaModel(gguf, mmproj, gpuLayers, context, slots, false)`, `fornax server --no-full-window-cache`
  (`FornaxServer.Builder.fullWindowCache(false)`) or `fornax chat --no-full-window-cache`. The KV cache's estimate
  (`LlamaModel.kvCacheBytes`, and the budget) counts the window cache at the size it is loaded with, and the memory line
  says what the full one adds ([#1043](https://github.com/liberation-data/fornax4j/issues/1043)).
- A chat stopped while it reads its prompt stops within one 512-token ubatch rather than at the end of a 2,048-token
  batch, and the ubatches it read are kept for the next request, which reads only the rest when it sends the same prompt
  again. The server notices a client that closes its connection while it waits, streamed or not, within about a tenth of
  a second, before anything is written to it (the closed socket's end is seen on its input side): the work stops, the
  request is logged as 499, and the model is free for the next. Until now a client that closed during a long prompt read
  was noticed only after the whole read (streamed) or not at all (not streamed). The engine waits for each ubatch before
  the next, so that a stop takes effect at once: on Vulkan a whole cold read of a ~31,000-token prompt takes up to 4%
  longer (gpt-oss-20b 25.4 s to 26.4 s, Qwen3 4B 41.1 s to 42.2 s; no difference measured on Metal), for a stop in about
  half a second instead of several (gpt-oss-20b beside a picture: 2.8–7.4 s before, 0.5–0.6 s now)
  ([#1098](https://github.com/liberation-data/fornax4j/issues/1098)).

### GPU scheduling

- The GPU gate bounds how long a batch call can be starved: one parked more than half of the last 60 s
  (`-Dfornax.gpu.starveWindowMs`, 0 for never) runs its next step as soon as no live call is running, rather than after
  the linger, an interactive call, or a full maxPark. Live work still goes first at each step, and a live call that
  comes during the step starts at once beside it, so the gate makes no live call wait; the GPU may still make it wait
  for the step's work already queued on the device (on Vulkan an image or video step now queues at most four
  submissions, below: a base.en decode waits 0.5 s at most, a large-v3-turbo decode 2 to 3.5 s; song and stem steps
  still queue all their work at once), and starved steps make that more likely. Under steady interactive work, or live
  work whose calls are shorter than its steps, a batch job now gets about half the GPU's time and finishes in at most
  about twice its time alone plus a minute. Before, long chat completions sent with no priority, so run as interactive
  work, held a 20-step FLUX.2 klein image to a step a minute: 26 minutes. Starved steps are logged, counted as
  `starvedSteps` in the gate's stats and job (`starved_steps` in `/health`), and named in the job's summary line
  ([#1045](https://github.com/liberation-data/fornax4j/issues/1045)).
- The GPU gate no longer grants a starved batch step while an interactive call is still before its first output, a chat
  reading its prompt: a starved FLUX.2 klein step granted during a 25,830-token prompt's read took 18–19 s rather than
  about 8, and added 7–8 s to the chat's time to first token. The step waits at most 60 s past when it would have run
  (`GpuGate.FIRST_OUTPUT_CEILING`, a constant), then one goes on regardless, so chats coming back to back can't starve a
  picture; after a chat's first token the bound is as before. Chats on llama.cpp and jitllm say their first output to
  the gate (`GpuGate.Turn.firstOutput()`), streamed or not: their first token; for a model that thinks, its answer's
  first token, after the reasoning, unless the reasoning is streamed (a streamed request to the server, or fornax-api's
  `chatAsync` with deltas, on llama.cpp). An interactive call that never says it (an embedding, a whole file's
  transcription) holds a starved step for up to the 60 s. The gate's stats count the interactive calls before their
  first output, `interactiveReading` (`interactive_reading` in `/health`), and a starved step's log line says how long
  it was held. A record pattern on `GpuGate.Stats` names the new component, and one on `GpuGate.Job` `starvedSteps`;
  their 0.4.5 constructors are kept ([#1097](https://github.com/liberation-data/fornax4j/issues/1097)).
- A live speech decode that lands while an image or video step runs on Vulkan no longer waits for the rest of the step:
  stable-diffusion.cpp's engine keeps at most four GPU submissions in flight (patch 0034), where it queued the whole
  step's ahead of the decode. On a Strix Halo GPU base.en's worst wait beside a step fell from 1–4.6 s to 0.5 s or less,
  with no step slower at 512² or 1024² (`GGML_VK_MAX_INFLIGHT` sets another bound, 0 for none)
  ([#1091](https://github.com/liberation-data/fornax4j/issues/1091)).

### Embedding the runtime

- `Gate`, set on a `LocalRuntime` by whoever embeds it (`runtime.gate(gate)`), decides whether a model may be used for
  what is asked of it (`Gate.Kind`: run, load, pin, unpin, unload, download, cancel, estimate, info) on the model
  resolved, after its name is resolved and before anything is downloaded or leased: from every call, load, pin, unload,
  unpin, warm, saved pin, companion, download, cancel, estimate and listing through the runtime. A refusal is a
  `GateRefusedException`, which no listing or call turns into another answer. Every file that loads (a split GGUF's
  later files, a text encoder put in place of a model's own, decided on as a file run beside it before it is read and
  keyed in the pool by its contents) is pinned to its SHA-256 and checked at each lease, and files run beside a model as
  they are given to its engine (an image set's prompt upsampler decided on before it is read, and checked just before it
  loads; a text encoder decided on before its header is read); a git-kept file downloaded for a call is decided on again
  by its SHA-256 before it is opened; a download fetches the commit and files decided on; a chat template, and a
  listing's sizes, voices, contexts and facts, are read only once INFO is decided, from the files decided on; a gate
  removed or replaced takes its decisions with it, and a call being decided on meanwhile is decided on again by the gate
  set (a gate removed, it goes on as without one); work run on the runtime's own threads is decided on with its caller's
  `CallScope` key bound. With a gate, models are keyed in the pool by their contents, so two names for the same files
  share one loaded model (listed, unloaded and unpinned alike by either) and new content loads anew. The gate covers
  callers through the runtime's API: code in the same JVM using fornax-core's internals, and anyone who can write the
  model cache as the same OS user, are trusted. Without a gate nothing changes
  ([#1070](https://github.com/liberation-data/fornax4j/issues/1070)).
- `LocalModels.resolve(name, use, fetch)` resolves a model's name once to a `Resolved`: its files, each known by what it
  holds. A file of the Hub is known by its content hash (`sha256:<hex>` for a file the Hub keeps in LFS,
  `git-sha1:<hex>` for a small file it keeps in git), before or after it is downloaded, linked or copied into its
  snapshot; a file on disk outside the Hub cache by its real path (`file:<path>`). The repo, commit and path a file came
  from are kept beside it. So every spelling of a model resolves to an equal value: with or without `@main`, in either
  case, by quant tag or by the file the tag picks, cached or not, by a path to its file in the Hub cache, or at another
  commit with the same bytes. A Hub file found in a model folder outside the Hub cache is known by its path, so it is
  not equal to the same model not on disk; `File.sha256()` is the same in both. A file outside the Hub cache is hashed
  only when its SHA-256 is asked for, one hash per file at a time, kept while the file is unchanged, and given only for
  a regular file whose bytes held still while read, within a deadline. A blob's name is taken as its hash only inside
  the Hub cache, and unread there: a blob another tool wrote into the cache is taken by its name too, so whoever can
  write the cache as the server's OS user is trusted for it. A split GGUF named by a path, or through a link, is the
  files that load: the later files beside the file it is loaded from. Git's hash locates a git-kept file and checks its
  download; SHA-256 is what pins contents: `File.contentId()` is `sha256:<hex>` for every file on disk (a git-kept one's
  worked out from its bytes when asked, once, in the read that checks its git hash) and is what a rule, list or record
  that pins exact contents matches, as a SHA-1 match doesn't pin a file's exact contents. A git-kept file not downloaded
  yet has no SHA-256: decide on its repo, commit and path, then again on its `contentId()` once it is on disk, before it
  is opened. `LocalModels.find(resolved)` (and `LocalRuntime.forCall(resolved)`) gives the files resolved, downloading
  those not on disk at the commit resolved and refusing any whose hash isn't the one resolved. Finding a model by name
  is unchanged, and hashes nothing ([#1071](https://github.com/liberation-data/fornax4j/issues/1071)).

### Install and the skills plugin

- On an Intel Mac, `install.sh` and the missing-natives error say that Fornax4j needs a Mac with Apple silicon, no
  longer pointing to a build of the natives; the error also says that on an Apple-silicon Mac it needs an arm64 JDK, not
  an x86_64 one under Rosetta ([#123](https://github.com/liberation-data/fornax4j/issues/123)).
- The skills plugin (0.2.21) runs Fornax4j 0.4.5 through JBang when there's no `fornax` 0.3.14 or newer on your `PATH`
  ([#1077](https://github.com/liberation-data/fornax4j/pull/1077)).

### Fixes

- A gpt-oss tool call that names its tool without the `functions.` namespace (`<|channel|>commentary to=web_search
  <|constrain|>json<|message|>{...}`, as gpt-oss-20b sometimes writes it) is the tool call, for a tool the request
  offers, where the chat failed with "unparsed peg-native output" and answered 400. A bare name the request didn't
  offer, and `to=assistant`, are no call, as before. A `comment` channel, which gpt-oss-120b sometimes writes for
  `commentary`, is read as `commentary`. llama.cpp's fix, carried as native patch 0034 until upstream merges it
  ([#1046](https://github.com/liberation-data/fornax4j/issues/1046)).
- A streamed chat whose client has gone while it waits is dropped, its prompt never read: one waiting for its turn of
  the GPU leaves the queue at once, and one waiting for a slot (`--parallel`) or for its model in use gives its turn
  back as soon as it comes, rather than read its whole prompt and stop only at its first piece
  ([#1054](https://github.com/liberation-data/fornax4j/issues/1054)).
- The GPU gate's park lines name every class that held a park, in the order they came ("for interactive and live work"),
  where one live call during a minute's park for a chat made the whole park read "for live work"; and a park that starts
  in the linger after a live call is for live work, not interactive
  ([#1045](https://github.com/liberation-data/fornax4j/issues/1045)).

## 0.4.5 (2026-12-19)

Fornax4j Server now writes a discovery file, so Java clients on the same machine find a running server and its
token with `ServerDiscovery.find()`, and it can warm its models up before it answers. llama.cpp moves to b13264, which
brings Qwen4-35B-A3B to the catalogue and a plain error for a model too new for the engine. On Vulkan, long GPU
submissions are split to fit a time budget. A video can be given its end frame as well as its first, every speech model
honours a speed, and the GPU gate is a module of its own that any Java program can use. Fornax4j Studio 0.4.5 ships on
this release.

### Behaviour changes

- `fornax server` writes a discovery file and takes a lock on its data directory by default: a second server on the
  same data directory and machine now exits with code 3, naming the one that runs. The server refuses to start when
  others could change its data directory or a folder on the path to it, and gives the `chmod` for each folder that
  fixes it. Older versions made the default folders under the user's umask, so under a umask of 002 others in the
  user's group could change them; the install script fixes those on install or upgrade. `--no-discovery` turns
  discovery off. See Fornax4j Server below ([#939](https://github.com/liberation-data/fornax4j/issues/939),
  [#1040](https://github.com/liberation-data/fornax4j/issues/1040)).
- On Vulkan, a GPU submission now keeps to a time budget of 300 ms by default, and a long matrix product or
  convolution is split into pieces to fit it, with output bit-identical to before. `-Dfornax.gpu.submitBudgetMs=0`
  turns it off. See Models and engines below ([#1014](https://github.com/liberation-data/fornax4j/issues/1014)).
- llama.cpp is pinned at 6f57741 (b13264, 2026-12-13), past ggml-org/llama.cpp#33626, which reads Qwen4's
  architecture and tokenizer ([#351](https://github.com/liberation-data/fornax4j/issues/351)). On Vulkan devices with
  cooperative matrices, llama.cpp now runs most 2D and 3D convolutions with stride 1 on a faster halo kernel of its
  own; the submit time budget splits a long one into pieces on that kernel, its output bit-identical as before.
- The GPU gate moves to a module of its own, `fornax-gpu-arbiter` (`org.fornax4j.gpu.GpuGate`, with its class enum
  `WorkClass`): plain Java with nothing of Fornax4j's in its API, so any Java program can use it to share a GPU.
  `fornax-core` brings it in. It was `org.fornax4j.GpuGate` in `fornax-core`, taking fornax-api's `Priority`, so an
  import changes and `enter` now takes a `WorkClass`. A use's default class is now `GpuClasses.priority(Capability)` in `fornax-core`, and
  `GpuClasses.of(Priority)` gives the gate's class for fornax-api's `Priority`
  ([#975](https://github.com/liberation-data/fornax4j/issues/975)).
- `fornax-jitllm` runs on jitllm 3.2.0, which needs a TornadoVM 8.3.0 (or newer) SDK; jitllm now stops at a stop
  sequence while generating, so Fornax4j no longer holds the stream back for it. On jitllm, Llama 3.1 and 3.2 prompts
  now carry the template's date lines in every conversation, about 20 tokens more, so `prompt_tokens` rise and
  replies may differ slightly ([#943](https://github.com/liberation-data/fornax4j/issues/943)).
- Speech at a speed other than 1 now comes at the rate asked for: Kokoro's was slightly off (1.15 gave about 1.10),
  and ZONOS3's speed is now a stretch that keeps its pitch, so speech at a set speed sounds a little different. A
  record pattern on `Speech` or `SpeechChunk` names the new `speedMethod` component too; the old constructors are kept.
  See Speech, video and audio below ([#993](https://github.com/liberation-data/fornax4j/issues/993)).

### Fornax4j Server

- `fornax server` writes a discovery file, `server.json` in a folder named for the machine in its data directory
  (`hosts/<host>/server.json` there, so machines sharing a data directory each get their own server, and `hosts/` is the
  only folder there that isn't the server's own, so no machine's name collides with one of the server's folders), once
  it is listening: its loopback URL and port, its pid and when that process started, its Fornax4j version, when it
  started, and a token made for this start, which it takes as `Authorization: Bearer <token>` beside any `--api-key` or
  `--keys`. The file is owner-only (0600, or an owner-only ACL on Windows), written whole and renamed into place (tried
  again for a moment when a reader on Windows holds it open), and deleted on a clean exit. A lock on `server.lock`
  beside it keeps one server per data directory and machine: a second exits with code 3 and `a Fornax4j server is
  already running at <url> (pid <pid>)`, or a message saying one is starting and what to do if none is; a file system
  without locks fails the start with a message that says so. `--no-discovery` turns it off;
  `FornaxServer.builder().discovery(true)` turns it on in-process. Java clients find a live server with fornax-api's
  `ServerDiscovery.find()`, which takes only a file that is the user's own (no link, their owner, not readable by group
  or others), on POSIX in a folder that is theirs and that no one else may write, reached by a path no one else could
  change (sshd's StrictModes; the server makes any missing folder 0700, never changes one that is there, and refuses to
  start on a path others could change, with the `chmod` for each folder that fixes it; the install script makes its
  folders its user's alone), read within 2 seconds, and whose `url` is on `127.0.0.1` or `[::1]` literally (never a name
  such as `localhost`), checks that the pid is alive, and then has the server prove it holds the token (the
  `X-Desk-Challenge` attestation, which a server with discovery now answers with the token's key whether or not it has
  API keys, still letting every request in when it has none) before the token is ever sent: a wall-clock step or a pid
  namespace no longer makes a live server look stale. `ServerDiscovery.hostName()` gives the machine's folder name: on
  Windows from `GetComputerNameExW` in UTF-16, as Node and Python get it, and normalised after stripping ASCII
  whitespace only, so every language lands on the same folder
  ([#939](https://github.com/liberation-data/fornax4j/issues/939))
- `fornax server --warm-up` (`FornaxServer.builder().warmUp(true)`) runs one small request on each `-m` model, and on
  each saved pin, before the server answers: a one-token chat, a second of silence transcribed, a short sentence
  spoken, one image in one step. The first client's request then doesn't pay the engine's first-run costs. Each
  warm-up's time is logged; off by default ([#1001](https://github.com/liberation-data/fornax4j/issues/1001)).
- The install script, run to install or upgrade, fixes the folders `fornax server` keeps its discovery file in by
  default, which older versions made under the user's umask and so, under a umask of 002, others in the user's group
  could change, which the server now refuses: `fornax` and `fornax/server` lose group and others' write. It touches
  nothing inside `server`, as the server makes `hosts` and each machine's folder in it 0700 itself. It changes only the
  platform's default folders (never `FORNAX_DATA_DIR`'s or a `--data-dir`), only real folders that are the user's own
  and not setgid, none when others could change the folder that holds `fornax`, and `server` not when `fornax` is left
  so; it follows no link, makes none, and says what it changed. A folder it can't fix is named, with the `chmod` for
  it, and the install goes on ([#1040](https://github.com/liberation-data/fornax4j/issues/1040)).

### Models and engines

- Qwen4 35B-A3B is in the catalogue as `qwen4-35b` (alias `vision:qwen4-35b`, `LlamaModel.Weights.QWEN4_35B`): a
  mixture of experts with about 3B parameters active per token, chat and images with a 1M-token context, Q4_K_M in
  three files with a Q8_0 mmproj, about 33 GB, for 64 GB machines. `fornax chat`, `fornax see` and Studio's Inspect
  window take it. It reasons briefly before it answers, so thinking stays on by default
  ([#351](https://github.com/liberation-data/fornax4j/issues/351)).
- A model that llama.cpp can't load because it is newer than Fornax4j's llama.cpp is refused in plain words, where the
  error gave only `unable to load model: <path>`: "this model needs a newer Fornax4j engine: its tokenizer 'qwen4' is
  unknown to this version", or its architecture or its tokenizer model, with llama.cpp's own words and the path. The
  CLI, the server and Studio show it ([#351](https://github.com/liberation-data/fornax4j/issues/351)).
- On Vulkan, a time budget per GPU submission, `-Dfornax.gpu.submitBudgetMs` (300 ms by default, `0` off;
  `GGML_VK_SUBMIT_BUDGET_MS`). ggml's Vulkan backend times its submissions on the GPU, learns how fast the GPU runs
  each kind of heavy op, and sizes submissions to fit. A single matrix product, convolution or 3D im2col predicted to
  run longer is recorded in pieces over parts of its output, each its own submission, with output bit-identical to the
  unsplit op ([#1014](https://github.com/liberation-data/fornax4j/issues/1014)).

### Speech, video and audio

- A speech speed every model honours: `Speaker.speak(text, voice, speed)`, a server's `/v1/audio/speech` `speed` (as
  OpenAI's) and `fornax speak --speed` take 0.25 to 4 times the model's pace, and none ignores or refuses it. Kokoro
  paces itself, and its speed is now the rate asked for: its phonemes' durations were rounded one by one, so 1.15 gave
  about 1.10 times the pace and 1.4 jumped to 1.52; an engine patch carries the rounding along, and speed 1 is as
  before. ZONOS3, VoxCPM2 and LFM3-Audio speak at their own pace and are stretched to the speed in-process, keeping
  their pitch (WSOLA), each streamed sentence alone, starting and ending on its own samples so the sentences join as
  before; ZONOS3's engine used to take the speed itself, coarsely, and VoxCPM2 and LFM3-Audio refused one other than 1.
  `Speech.speedMethod()` and `SpeechChunk.speedMethod()` say which (`SpeedMethod`: `OWN`, `NATIVE`, `STRETCH`), and a
  server says it in its `X-Fornax-Speed-Method` header and as `speed_method` on each streamed `speech.audio.delta`,
  which `RemoteServer` reads. From 0.8 to 1.3 every catalogue speech model is tested word-perfect through Whisper, its
  length within 5% of the speed asked for, Kokoro's pitch within 3% and the stretch without clicks. A record pattern on
  `Speech` names four components now and one on `SpeechChunk` six; the old constructors are kept
  ([#993](https://github.com/liberation-data/fornax4j/issues/993)).
- The install script, run with zsh (`zsh install.sh`, or piped to `zsh`), finishes on a Linux machine with no GPU card
  (it stopped with `no matches found` after installing, before its PATH and first-run advice), and names each GPU's
  missing Vulkan driver, or finds it, on one with a GPU, as it does under `sh`
  ([#1061](https://github.com/liberation-data/fornax4j/issues/1061)).
- A video's end frame, beside its first: `VideoRequest.withEndImage(image)` in fornax-api, `end_image` on a server's
  `POST /v1/videos` (beside `input_reference`), `fornax video --last FILE` (beside `--first`), and `endImage` on
  Studio's `/api/video`. It is made the clip's as the first frame is (cropped about its centre, scaled, and for
  two-stage passed through one H.264 frame), and checked the same way, its refusals naming the end frame. The same
  picture as first and end frame makes a loop; the video guide has the recipe. `VideoRequest`'s constructor without an
  end frame is kept ([#1025](https://github.com/liberation-data/fornax4j/issues/1025)).

### Studio

- Studio's fine-tune plan (`POST /api/models/finetune/plan`) gives what `fornax pull` offers: for each variant of the
  diffusion model, whether it fits this machine (`room`: `fits`, `tight` or `no`, with `roomWhy`), what its set takes,
  whether it is downloaded and which is recommended; and the licence and risk notes to show before the download
  ([#976](https://github.com/liberation-data/fornax4j/issues/976), [#931](https://github.com/liberation-data/fornax4j/issues/931))
- Studio's backend splits a track into its stems on a Fornax4j server: `POST /api/stems` takes a WAV and a stems model
  the server serves (HTDemucs), and answers as its song route does, with a WAV per stem in Studio's outputs. With no
  server it's refused (`needs_server`) in words that say what runs it, as Studio's own pool has no stems engine yet;
  the placement's features name it `stems`, `needsServer` there. For the Sound app's Stems mode
  ([#1031](https://github.com/liberation-data/fornax4j/issues/1031)).

### Fixes

- A grey image given to a llama.cpp vision model (`LlamaModel.Image.of`, `Image.decode` and `Image.read`) reaches it at
  the levels it stores, as fornax-sd's and fornax-onnx's images do, where it was converted to sRGB and brightened (a
  level of 100 became 168) ([#302](https://github.com/liberation-data/fornax4j/issues/302)).
- A WAV of more than 2 GB of samples (a stereo one of 2^29 frames, about 3 hours at 48 kHz: stems, or a long file
  decoded), written by `Audio.writeWav`, `Audio.track()` or a server's reply, is refused with an
  `IllegalArgumentException` saying so, where its header's size overflowed an int and it failed with an unclear one (a
  negative buffer capacity) or a `BufferOverflowException`
  ([#993](https://github.com/liberation-data/fornax4j/issues/993)).
## 0.4.4 (2026-12-17)

Image, edit, video, transcription and speech calls now say how far they have got (all but speech also about how long
is left), and Fornax4j Server streams that progress. Live work comes before batch work on the GPU, songs and stems yield at their
steps too, and a background class runs below batch. A fine-tune can be pulled by its name alone and run by a short
name, `fornax video` makes a clip without a server, and server plugins can decode audio. Releases reach
maven.liberation-data.com before Maven Central, and a release whose native sources didn't change reuses the last
natives jars. Fornax4j Studio 0.4.4 ships on this release.

### Behaviour changes

- Batch work on a GPU (images, edits, video, songs and stems) now waits while live or interactive work (a live
  transcription, speech, chat, embeddings) runs on the same device, parking between its steps; one batch call runs on a
  device at a time. See GPU scheduling below ([#914](https://github.com/liberation-data/fornax4j/issues/914)).
- A record pattern on `SpeechChunk` names five components now (`piece` and `pieces` added), and one on `VideoProgress`
  eight (`remaining` added). Code that constructs them still compiles: the old constructors are kept
  ([#912](https://github.com/liberation-data/fornax4j/issues/912)).
- The engines' natives jars (`fornax-natives-<platform>`) now have a version of their own, the
  release that first published them, and a release whose native sources didn't change reuses the last one's rather
  than publishing them again. That makes such a release's Maven Central upload about 7 MB rather than 100. The BOM and
  the `fornax-natives` selector POM name the jars at that version, so a build that imports the BOM and gives the natives
  jar no version (as the docs and `samples/hello-fornax` do) needs no change, and Maven users see none. A build that pins
  `fornax-natives-<platform>` at Fornax4j's version should drop the version and import the BOM. Each natives jar is now
  stamped with what it was built from, and fornax-core refuses to load one built from other native sources (including
  0.4.3's and earlier), naming the versions it needs; libraries given as a folder (`fornax.library.path`) are not
  checked ([#795](https://github.com/liberation-data/fornax4j/issues/795)).

### Progress

- Progress for images and edits: `ImageMaker.generateAsync(request, progress)` and
  `ImageEditor.editAsync(request, progress)` tell a `Progress`, shaped like MCP's progress notification (`progress`,
  `total`, `message`). A call is told while it waits for the model, loads it, and rewrites the prompt, then after each
  sampling step, counted across every image asked for. `DiffusionModel.generate(request, onStep)` and
  `generateAsync(request, onStep)` give a run a step sink of its own. Fornax4j Server streams images with
  `stream: true` on `/v1/images/generations` and `/v1/images/edits`: progress comments as it draws, then each image as
  an `image_generation.completed` (or `image_edit.completed`) event, then `[DONE]`. A client that hangs up stops the
  drawing. fornax-api's async image calls stream, so cancelling one stops a server's drawing too
  ([#912](https://github.com/liberation-data/fornax4j/issues/912)).
- `Progress.remaining()`: about how long a drawing's steps left will take. It comes from the call's own pace once it has
  run a step, and before that from the pace the model kept in its earlier calls in this process. The total, the steps
  of every image, comes from the first progress on. Fornax4j Server's progress comments carry it as `remaining`, in
  seconds ([#912](https://github.com/liberation-data/fornax4j/issues/912)).
- `VideoProgress.remaining()`: about how long a clip will take from where it is. Each stage's steps are counted at the
  clip's own pace in that stage once it has timed one, and before that at the pace the model kept in that stage in this
  process. The decode and the mp4's encoding are counted at the pace they kept in the model's earlier clips. Fornax4j
  Server's video job says it as `remaining_seconds`, and fornax-api's client reads it. The old seven-argument
  constructor stays ([#912](https://github.com/liberation-data/fornax4j/issues/912)).
- `Transcriber.transcribeAsync(samples, sampleRate, language, progress)`: a transcription off the calling thread, its
  `Progress` in seconds of the audio heard, of its whole length, with the time left at the call's own pace. In-process
  it comes from Whisper's percent and from the pieces Qwen3-ASR and LFM3-Audio hear. Cancelling the future stops it
  ([#912](https://github.com/liberation-data/fornax4j/issues/912)).
- Streamed transcriptions: Fornax4j Server's `/v1/audio/transcriptions` takes `stream` (`true`, with `json` or
  `verbose_json`) and answers with server-sent events: progress comments in seconds of the audio heard, then one
  `transcript.text.done` event with the fields the `response_format` asked for, then `[DONE]`. A client that hangs up
  stops the transcription. fornax-api's `Transcriber.transcribeAsync` streams from a server, so its `progress` is told
  there too, and cancelling the future stops the server's work
  ([#912](https://github.com/liberation-data/fornax4j/issues/912)).
- Streamed speech says how far it has got: each `SpeechChunk` says which `piece` of the text it is, from 1, and of how
  many `pieces`, and `progress()` gives that as a `Progress` ("Part 2 of 5"), as images tell theirs.
  Fornax4j Server's `speech.audio.delta` events carry `piece` and `pieces` beside `text`; raw audio
  (`stream_format: "audio"`) has nowhere to put them. Chunks from an older server say 0 for both, unknown, and its
  whole WAV is piece 1 of 1. Code that makes its own chunks still compiles, as the three-argument constructor is kept
  (0 of 0), but a record pattern on `SpeechChunk` names all five components now
  ([#912](https://github.com/liberation-data/fornax4j/issues/912)).

### GPU scheduling

- Live work before batch work on the GPU: each in-process engine call takes a turn of a `GpuGate`, one per device, once
  its model is leased (a model on the CPU takes none: a CPU build, transcription or stems loaded to run on the CPU, a
  detection). A live transcription's decodes and speech are live, chat, embeddings and a whole file's transcription
  interactive, images, edits, video, songs and stems batch. Only batch work waits: it parks between
  stable-diffusion.cpp's steps while live or interactive work runs, and goes on 300 ms after it is done
  (`-Dfornax.gpu.lingerMs`); one batch call runs on a device at a time; one parked for 60 s (`-Dfornax.gpu.maxParkMs`)
  runs a step, but never while live work runs. `CallTiming.gpuWaited()` says a call's wait, and the server's `/health`
  each gate's state and parks (`gpu`)
  ([#914](https://github.com/liberation-data/fornax4j/issues/914)).
- Batch work's yields on the GPU are counted and logged: each batch call (an image, a clip) counts its yield points,
  the ones it parked at for live or interactive work, its longest park and the steps maxPark let it run, and logs a
  summary when it is done (`GPU 0: IMAGE:flux2-klein: 16 yield points, yielded 5×, waited 3.2 s (longest park 1.1 s),
  0 maxPark steps`; INFO if it yielded, DEBUG otherwise), with each yield under a second at DEBUG. The server's
  `/health` gives `yields` beside `parks`, and the last batch call's figures as `last_job`. maxPark
  (`-Dfornax.gpu.maxParkMs`) is documented as batch work's bound: in any window of maxPark plus one step, a batch call
  advances at least one step ([#949](https://github.com/liberation-data/fornax4j/issues/949)).
- Songs and stems yield the GPU at their steps too, as images and video do: an ACE-Step or YuE2 song parks between its
  language model's tokens, its diffusion (ACE-Step) or NAR (YuE2) steps and its decoder's tiles while live or
  interactive work runs, and a stem separation between its segments, instead of holding the GPU from start to end. The
  engines' progress callback is the yield point (`native/fornax_engine.h`: a tick, `progress(-1, stage, user)`, at a
  step that isn't a counted unit), and `SingleModelEngine` passes it on the GPU whether a listener is given or not
  ([#949](https://github.com/liberation-data/fornax4j/issues/949)).
- A fourth class of GPU work, background, after batch: `Priority` in fornax-api (`LIVE`, `INTERACTIVE`, `BATCH`,
  `BACKGROUND`; `GpuGate` uses it, in place of its own enum). `Priority.where(Priority.BACKGROUND, () -> ...)` lowers
  the calls made inside it, an async call keeping the class it was made with; a class is only ever lowered, never
  raised. Background calls take the device's batch turn after every batch call waiting, park at their steps for live or
  interactive work with no maxPark bound, and give way to batch work too: a background call parks at its next step for a
  batch call waiting and hands it the turn, taking it back once no batch call holds it or waits and no higher work is
  pending, so a batch call waits for one background step at most (a background call whose engine has no steps, an
  embedding or a chat, holds the turn for its whole call). Fornax4j Server reads a request's class from
  `X-Fornax-Priority: live`, `interactive`, `batch` or `background` (the lowest, sent more than once; a 400 for any
  other value), `RemoteServer` sends it, and `/health`'s `gpu` says background turns running, parked and waiting. No
  default class changes yet ([#975](https://github.com/liberation-data/fornax4j/issues/975)).

### Fine-tunes and downloads

- `fornax pull some-org/fine-tune` pulls a fine-tune by its name alone, as a fine-tune of the set whose model its card's
  `base_model` names. Without a variant it lists them, each with its size and whether the whole set fits this
  machine's memory (✓, ⚠, ✗), and takes the largest that fits: asked at a terminal, then a plan and `Download? [Y/n]`;
  piped or with `--yes`, without asking. Before the download, two notes: the licence the fine-tune's card declares
  beside its base's, and what a community fine-tune of its kind may do (`FineTuneOffer.notes()`).
  `FornaxHub.offerFineTune`, `FineTuneOffer`, `FornaxHub.fineTuneOf`, `FornaxHub.fineTuneBases` and `MemoryCheck.fit` give the same to an app
  ([#931](https://github.com/liberation-data/fornax4j/issues/931)).
- A fine-tune variant whose own text encoder or VAE doesn't load is marked ✗ and never given the base's part unasked;
  the pull that takes the base's for every such part is offered in one step (`--keep`), noting that results may
  differ from the fine-tune as published (`FineTuneOffer.Option.keepInstead()`, `FineTunePlan.Refusal.keep()`)
  ([#931](https://github.com/liberation-data/fornax4j/issues/931)).
- A fine-tune pulled with `fornax pull` gets a short name to run it by in place of its long reference: its repo's
  name, made unique, or `--as NAME`. It works wherever a model's name does (commands, `fornax server -m`, the API's
  `model`), `fornax list` shows it beside the reference, and `fornax rm NAME` removes the set. The pull ends with
  `ready as "NAME"` and the command to run it. `FornaxHub.nameFineTune`, `fineTuneName` and `fineTuneNameRefusal` give
  the same to an app ([#931](https://github.com/liberation-data/fornax4j/issues/931)).
- `FornaxHub.fineTunesOf(set, words, limit)` lists the Hub's repos whose card names a set's diffusion model as their
  `base_model`, those whose name holds the words, most downloaded first, with their downloads, likes, licence and
  whether they are gated; LoRAs and the catalogue's own repos are passed over, and no repo is read
  (`RepoIndex.derived`). Studio's server gives it as `GET /api/models/finetune/browse?base=&q=`, for a set's
  "Browse fine-tunes" ([#931](https://github.com/liberation-data/fornax4j/issues/931)).
- Studio's pull of a fine-tune gives it a short name as `fornax pull` does (the pull's `done` event says it), and
  Studio's Models lists the fine-tunes a pull has kept, by that name, ready to run in the Image or Video window with
  their base's defaults ([#980](https://github.com/liberation-data/fornax4j/issues/980)).
- `fornax pull` of a file that is one part of a ComfyUI model set, from a repo whose model card names the repo a
  catalogue set's diffusion model comes from as its `base_model`, now says what runs it: the fine-tune pull for each such set
  (`fornax pull ltx-2.5-distilled+some-org/ltx-2.5-finetune:<variant>`, at the revision named), with the variants of
  its diffusion model and their sizes. A tag that matches several of a set's parts is refused the same way, rather
  than asked to be narrowed to one that can't run alone. `FornaxHub.resolve`, the server's download route and Studio
  say the same; `RepoIndex.RepoInfo` gains `baseModels`, and `FornaxHub.refuseSetParts` refuses a repo's files as
  these do ([#898](https://github.com/liberation-data/fornax4j/issues/898)).
- A fine-tune's refusals put what's wrong, why, and the pull to run (`→ fornax pull ... --keep ...`, with the roles
  already kept) on lines of their own, and each command a refusal suggests settles the part it was refused for; where taking the base's
  part would leave nothing of the repo, the refusal says so rather than suggest that pull. A
  variant picks the files of its precision exactly (`fp8` isn't `fp8_scaled`, now a variant of its own), and a refusal
  lists only the variants that settle every part that asks; where those parts share none (a diffusion model in GGUF
  quants, a text encoder in fp8 and bf16), it lists the first part's and takes the base's for the rest with `--keep`.
  Of several files of a part that the variant doesn't tell apart, such as a spatial and a temporal upscaler, both
  bf16, the one whose header fits the base's part is taken; where none or more than one does, the refusal names the
  part and its files rather than asking for a variant. A projector GGUF beside a text encoder is no longer taken for
  the text encoder ([#898](https://github.com/liberation-data/fornax4j/issues/898)).
- Fine-tunes: a GGUF text encoder that names its tensors as Hugging Face's safetensors files do, rather than as
  llama.cpp does, and whose metadata doesn't give its shape (as some ComfyUI fine-tunes ship theirs) is now held to the
  base's text encoder by the width and layers its tensors give. When those match, it loads as the fine-tune's own,
  where before it was refused and the base's was offered instead. A safetensors part whose int8 weights have no
  `.comfy_quant` config is now refused: stable-diffusion.cpp reads such weights without their scales, so the part would
  have loaded and given wrong results
  ([#968](https://github.com/liberation-data/fornax4j/issues/968)).
- A fine-tune's GGUF with tensor names of 64 bytes or more, such as an LTX-2.5 diffusion model's, is no longer refused
  as a header that can't be read. A name is held to the limit of the engine that loads the file: 159 bytes for
  stable-diffusion.cpp, 127 for acestep.cpp and yue2.cpp, 63 for llama.cpp. A name over it is refused as too long,
  saying which engine's limit it passes. Studio names an image or video GGUF found by reference by its header's own
  name, rather than its file's, when its tensor names are past 63 bytes
  ([#930](https://github.com/liberation-data/fornax4j/issues/930)).

### The fornax command

- `fornax video <model> "prompt"` makes a video clip with sound in its own process, without a server: a catalogue video
  set (`ltx-2.5-distilled`, `ltx-2.5-dev`) or a fine-tune of one, rendered by the recipe a server and Studio use, and
  written as an mp4 with ffmpeg. `--size`, `--frames`, `--fps`, `--steps`, `--cfg`, `--seed`, `--first` and `-o` are
  checked as a server checks a request, before anything is downloaded; a terminal shows the stage, the step and about
  how long is left, and Ctrl+C stops it between steps. Its memory check counts a clip's working memory
  (`VideoGeneration.ACTIVATION_BYTES`, and `MemoryCheck.files` with a working size). `fornax pull` of a video set now
  suggests it ([#947](https://github.com/liberation-data/fornax4j/issues/947)).
- `fornax` marks its lines at a terminal: `✓` for a thing done, `⚠` for a warning, `✗` for a refusal, and the command
  to run next in bold. Piped output, `NO_COLOR`, `TERM=dumb` and `--no-color` keep it plain, as before
  ([#929](https://github.com/liberation-data/fornax4j/issues/929)).

### Audio and plugins

- Server plugins decode audio with the server's own decoder: `PluginContext.audioDecoder()` gives fornax-av's decoder
  (MP3, Ogg Opus and Vorbis, FLAC, WebM, WAV) to 32-bit float samples, in one confined worker process the server's
  plugins share, started on the first decode. Each call keeps to its `DecodeOptions` bounds (input size and length,
  samples out, time, the wait for earlier calls included) and says why it didn't decode in `AudioDecodeException`'s
  `reason()`. Empty where the server can't decode: not on Linux, no FFmpeg libraries, or no Landlock to confine the
  worker. The `fornax` command's distribution has FFmpeg's libraries; fornax-av's `AudioDecoder.unavailable()` says
  why it can't decode without starting its worker
  ([#935](https://github.com/liberation-data/fornax4j/issues/935)).
- A whole-input audio decode holds about twice `maxDecodedBytes` in the calling JVM at most, not four times: the buffer
  it gathers into no longer grows past the limit, and is let go once the audio is taken
  ([#937](https://github.com/liberation-data/fornax4j/issues/937)).

### Studio

- Studio: a model with both Chat and Vision roles (Qwen3.5 4B, Gemma 4 E4B and others) is now loaded once for both,
  not once per role. A Vision load answers Chat requests too; a Chat request while it is loaded uses it; and a Vision
  load after a Chat one unloads the Chat copy once it is idle. Chat alone still loads without the vision projector.
  The Models panel lists the Chat model as loaded, with the Vision model's context, and its Unload unloads that Vision
  model; a Chat load with another context than the Vision model's is a copy of its own, which Chat requests then use.
  Using both roles of Qwen3.5 4B at an 8K context now takes about 4.8 GB rather than 9
  ([#991](https://github.com/liberation-data/fornax4j/issues/991),
  [fornax-studio#297](https://github.com/liberation-data/fornax-studio/issues/297)).

### Releases and the API

- Each release is published to Liberation Data's own Maven repository, https://maven.liberation-data.com, before Maven
  Central, the same signed files, so a release can be used while Central syncs it. The repository holds the latest
  release only; the docs show the repository line to add after Central
  ([#923](https://github.com/liberation-data/fornax4j/issues/923)).
- An in-process call to a model that isn't loaded (models loaded only when told to) is fornax-api's
  `NotLoadedException`, as a server's 409 is, with `model()` the model's id and its `sizeBytes()`. fornax-core's type
  now extends it, as fornax-core's `NoRoomException` extends fornax-api's, so a catch of fornax-api's type takes it
  in-process too ([#952](https://github.com/liberation-data/fornax4j/issues/952)).
- The skills plugin (0.2.20) runs Fornax4j 0.4.3 through JBang when there's no `fornax` 0.3.14 or newer on your
  `PATH` ([#927](https://github.com/liberation-data/fornax4j/issues/927)).

## 0.4.3 (2026-12-15)

Community fine-tunes of a catalogue set (LTX-2.5, FLUX, Qwen-Image, Z-Image, ...) now run as sets of their own,
and fornax-av decodes audio files and live streams on Linux, in a confined worker process. Fornax4j Studio's server
can show a model's anatomy and plan a fine-tune before downloading it, keys and tokens no longer print their value,
and the docs can be downloaded as one file. Fornax4j Studio 0.4.3 ships on this release.

### Behaviour changes

- A worker's exception of a type that isn't listed now arrives as a `WorkerException`, where it used to arrive as itself
  when its class had a public (String) constructor: an engine module, or a third-party `WorkerService`'s caller,
  registers its own types with `Worker.rebuilds`. An error a worker throws arrives as a `WorkerException` whose cause
  is the error. ([#915](https://github.com/liberation-data/fornax4j/pull/915))

### Fine-tunes, downloads and Studio

- Fine-tunes of a set: a community fine-tune of a multi-part image or video set (LTX-2.5, FLUX, Qwen-Image, Z-Image,
  ...) runs as a set of its own, named `<set>+<org/name>[@REV][:VARIANT]` wherever a catalogue alias is
  (`FornaxHub.fetch`, `fornax pull`, a command's model, `fornax server -m`, a server's download route), or pulled with
  `fornax pull <set> --from <org/name> --variant VARIANT [--keep ROLE,...]`. The repo's files are matched to the set's
  parts by ComfyUI's folders (`split/`, `split_files/`, at any depth) or by their headers; the variant picks a precision
  (`q8_0`, `q4_k_m`, `fp8`, `int8`, ...), and without one a repo with several lists them, with sizes, and downloads
  nothing. Each part's header is read with a `Range` request (`RepoIndex.safetensorsHeader`, `RepoIndex.ggufHeader`)
  and checked against the base's before anything is downloaded: one of another shape is refused, naming the part and
  the first tensor that differs. Parts the repo lacks, and those `--keep` names, are the base's. A pull pins the
  repo's commit and each file's sha256 and keeps the set as a manifest in `FORNAX_HOME/sets/`, so its reference names
  it offline too (a pull that can't save it fails, saying where; running one on disk never needs `FORNAX_HOME`
  writable); `fornax list`, a server's `GET /v1/models` and `ModelCatalog.withSaved()` list it beside the catalogue's
  sets, and `fornax rm` removes it. A fine-tune behaves as its base wherever Fornax4j keys behaviour on a set
  (`ModelCatalog.base`): steps, guidance, the video recipe, capabilities
  ([#890](https://github.com/liberation-data/fornax4j/issues/890)).
- `fornax pull` and `FornaxHub.fetch` refuse a file that is one part of a ComfyUI model set (in a `diffusion_models/`,
  `text_encoders/`, `vae/` or other ComfyUI folder, as community fine-tunes in a `split/` layout ship them) before
  downloading anything: alone it can't run, and a diffusion model's file is tens of GB. `fornax pull` on such a repo no
  longer offers its parts to choose from. An engine's per-file reference (`DiffusionModel`'s `vae_path`, `fornax image --text-encoder`)
  still takes one, and a file in `checkpoints/` or `LLM/`, a whole model, is fetched as before ([#889](https://github.com/liberation-data/fornax4j/issues/889)).
- A fine-tune's part already in the cache has its header read through the same 64 MiB cap as a read from the Hub
  ([#904](https://github.com/liberation-data/fornax4j/issues/904)).
- A model's anatomy: `Pipelines`, one table in fornax-core of how data flows through each catalogue set's parts (each
  role's category, label and one plain line about it, the inputs, outputs and edges, keyed by the base set's roles, so
  a fine-tune is drawn as its base), and `PartFacts`, what a part's GGUF or safetensors header says of it (precision,
  parameters, layers, width, context length, vocabulary size, quantization, tokenizer). Fornax4j Studio's server answers
  `GET /api/models/anatomy?id=` from the disk alone, and `POST /api/models/finetune/plan` gives a fine-tune's parts in
  the same shape, each with the repo's files that could be it, whether each fits and why not, and a refusal (several
  variants, a misfit) as data, nothing downloaded (`FornaxHub.planFineTune`, `FineTunePlan`). A plan gives the reference
  to pull, pinned to the commit it read, and the parts to keep with it; each file's variant, which chooses it when planned
  again; and the repo's licence as its card states it and whether it is gated, from the file list's answer. Supporting
  files (a tokenizer, a config, weights kept beside another part's) are parts of their own categories, `data` and
  `config`, each naming the part it belongs to. Studio's
  `/api/models/pull` takes a fine-tune's reference and `keep`, and its models listing gives each model's
  `residentBytes` on this computer too. A stage event on the generation streams, `{node, elapsedMs}`, is reserved
  ([#899](https://github.com/liberation-data/fornax4j/issues/899)).

### Audio

- fornax-av: decode audio files and live streams to fornax-core's `Audio` with FFmpeg's LGPL libraries: MP3, Ogg Opus
  and Vorbis, FLAC, WebM/Matroska Opus and WAV (PCM, μ-law, A-law), at the sample rate and channels asked for.
  `AudioDecoder.decode` takes bytes, a file or a stream; `probe` reads the container, codec, channels, rate and
  duration without decoding; `stream` gives a `PushDecoder` for live chunks (WebM/Opus from a browser), fed in any
  sizes. Every decode runs in a worker process, never in yours: one warm worker per decoder, with a small heap,
  memory limits, a time limit (a decoder that doesn't stop is killed), no way to start a process, and Landlock and a
  system-call filter confining it from its JVM's first instruction (started through `fornax-av-sandbox`, shipped in
  the Linux jars): it reads only what it runs from, writes only its own private shared-memory folder (deleted after
  use, nothing run from it), can't open network or local sockets (it is handed its one connection), and can't signal
  other processes; it refuses to decode on a kernel without Landlock ABI 4 (Linux 6.7), unless told to decode
  anyway. Linux only for now: on macOS and Windows the worker isn't confined yet, so it refuses to decode there. Limits on duration, input and output size, and an allowlist of formats; an
  `AvException` says why an input was refused (`UNSUPPORTED_FORMAT` naming what the build reads, `CORRUPT`,
  `TOO_LONG`, `TOO_LARGE`, `TIMED_OUT`, `DECODER_CRASHED`). A decoder's streams share one budget for what they hold
  in its worker, unread input and unpulled PCM (an eighth of the worker's heap, or `Confinement.withStreamBudget`):
  while it is full decoding pauses until you pull, and a feed that doesn't fit is refused as `BACKLOGGED`, the
  stream going on. FFmpeg 9.1's libraries come in
  `org.fornax4j:fornax-ffmpeg-<os>-<arch>` jars, now on Maven Central, LGPL-only with the exact source beside them, and
  `-Dfornax.ffmpeg.library.path` swaps in your own build ([#894](https://github.com/liberation-data/fornax4j/issues/894)).
- A Whisper transcription that is cancelled no longer logs whisper.cpp's `failed to encode`, `failed to decode`,
  `failed to auto-detect language` or `encoder_begin_callback returned false` as errors (they go to the verbose log
  only). A live transcription closed partway through a window, as one is when its client disconnects, logged them, and
  they looked like a broken model. The caller still gets its `CancellationException`, and a transcription that really
  fails still logs whisper.cpp's error and throws ([#913](https://github.com/liberation-data/fornax4j/issues/913)).

### Workers

- `Worker` bounds what the parent accepts from a worker: a payload up to `Worker.Options.maxPayload` (1 GiB by default),
  checked against its frame and its shared-memory file before anything is mapped or copied; a call's events waiting
  for its caller up to `Worker.Options.eventBacklog` (256 MiB by default), past which the call fails with a
  `StreamOverflowException` and is cancelled, while the worker's other calls go on; an error's causes, stack and
  message cut to a fixed size; and a worker's exception rebuilt as its own class only when it is one of the JDK's
  common unchecked exceptions (an `UncheckedIOException` with its `IOException` cause), Fornax4j's own, or one an
  engine module lists with `Worker.rebuilds`; any other
  arrives as a `WorkerException` naming its class. ([#915](https://github.com/liberation-data/fornax4j/pull/915))
- `Worker` keeps each line of a worker's output to its first 8 KiB, and the output a `WorkerCrashedException` carries to
  64 K characters; a call's events and answer must name the instance the call went to, or they are dropped.
  ([#915](https://github.com/liberation-data/fornax4j/pull/915))

### Keys and tokens

- fornax-api: `Secret`, a key or token that never prints its value: its `toString()` is a known prefix and a marker
  (`hf_…[hidden]`, `sk-…[hidden]`, `fxk_…[hidden]`), or `[hidden]` alone for any other value or a short one, and
  `reveal()` gives the value where it's used. It compares in constant time. The server's API key, the key a request
  to `/api/voice` carries, fornax-api's key for a remote server and the Hugging Face token are now held as one, so a
  config, record or exception that includes one, printed into a log, shows no key. `ApiKeys.create` makes a key as a
  `Secret` (`ApiKeys.add` still gives it as text). A remote server's key that no HTTP header can carry is now refused
  with a message that doesn't repeat it, as the Hub's token already was. Nothing sent or accepted changes
  ([#886](https://github.com/liberation-data/fornax4j/issues/886)).

### Docs and the skills plugin

- fornax4j.org has a [Download the docs](https://fornax4j.org/docs/download/) page, linked from the docs' landing page
  and every page's footer, that offers the latest release's docs as Markdown with each file's size: every page in one
  file, `/fornax4j-docs.md`, to attach to an assistant, and the zip of the pages, now also at the fixed path
  `/docs.zip` beside `/llms-full.txt` and `/llms.txt`; both are the release's own files, as attached to it on GitHub.
  `/llms.txt` (an index for tools) and `/llms-full.txt` are the site's current pages, with the pages about the next
  release marked as such. The page says what to attach when an assistant won't take a file that size. Each GitHub
  release now attaches `fornax4j-docs-<version>.md`, every page in one file, beside `fornax4j-docs-<version>.zip`,
  with its line in `SHA256SUMS` and its own `.sha256` ([#864](https://github.com/liberation-data/fornax4j/issues/864)).
- The skills plugin (0.2.19) runs Fornax4j 0.4.2 through JBang when there's no `fornax` 0.3.14 or newer on your
  `PATH` ([#891](https://github.com/liberation-data/fornax4j/issues/891)).

## 0.4.2 (2026-12-14)

- The skills plugin (0.2.18) runs Fornax4j 0.4.1 through JBang when there's no `fornax` 0.3.14 or newer on your
  `PATH` ([#882](https://github.com/liberation-data/fornax4j/issues/882)).
- Decide: a request now scores exactly the same in a batch as alone, on every backend. On HIP it could differ by up
  to about 2 nats for a small model on a borderline input: the cache cells an earlier request left were masked, but
  their old contents still moved the GPU's rounding. llama.cpp now zeroes the cells it frees (Fornax4j's patch 0031).
  ([#875](https://github.com/liberation-data/fornax4j/issues/875))

## 0.4.1 (2026-12-13)

Downloads that fail, are cancelled or are started again at the same moment now settle the way you would expect, and
fornax-api says a server's invalid-request refusal with an exception of its own. Fornax4j Studio 0.4.1 ships on this
release, with a switch in Settings that lets other apps on the computer use its models.

### Server and fornax-api

- fornax-api: a Fornax4j Server's refusal of a request as invalid (a 400 or 404 no more specific exception stands
  for, an `invalid_request_error` event in a stream, a video job's `invalid_request`) is now
  `ServerInvalidRequestException`, carrying the server, the status, the error's code and the server's own words. It
  is an `IllegalArgumentException`, as before, so existing catches still work
  ([#702](https://github.com/liberation-data/fornax4j/issues/702)).

### Downloads and the Hugging Face cache

- A download that failed while its models were listed could, for one listing, show the model as still downloading:
  on a server with its download's error, in-process without it. It now shows as failed, with its model not loaded
  ([#860](https://github.com/liberation-data/fornax4j/issues/860)).
- Cancelling or starting a download in the moment it failed now acts on the failure: a cancel forgets it, and a new
  download starts afresh, instead of the cancel leaving the failure listed and the start getting the old failure
  ([#862](https://github.com/liberation-data/fornax4j/issues/862)).
- `Downloads.close()` now stops a download that a `start()` was listing as it closed. Before, that download ran on
  after the close ([#870](https://github.com/liberation-data/fornax4j/issues/870)).
- A cancel that discards, after an earlier one that kept the partial, now deletes it even when the download is already
  stopping ([#871](https://github.com/liberation-data/fornax4j/issues/871)).
- Starting a download of a set already on disk now also forgets the failure of an earlier download that failed as it
  started. Before, that failure could stay listed ([#872](https://github.com/liberation-data/fornax4j/issues/872)).
- Deleting a cached file where the cache copies instead of linking (Windows without Developer Mode) now deletes the
  blob it was copied from too, instead of leaving it on disk with nothing pointing at it. A blob goes when its size
  is the deleted copy's, nothing links it, and no copy left in the repo has that size
  ([#744](https://github.com/liberation-data/fornax4j/issues/744)).

### Skills plugin

- The skills plugin (0.2.17) runs Fornax4j 0.4.0 through JBang when there's no `fornax` 0.3.14 or newer on your
  `PATH` ([#866](https://github.com/liberation-data/fornax4j/issues/866)).

## 0.4.0 (2026-12-13)

Fornax4j's Java packages are now `org.fornax4j`, to match its Maven group, which hasn't changed. Nothing else changes:
the classes, methods, artifacts, settings and models are 0.3.16's. Code built for 0.3 has to be updated and rebuilt,
as below.

### Behaviour changes

- **Breaking:** the Java packages are renamed from `org.liberationdata.fornax` to `org.fornax4j`. Each package keeps
  its name under the new prefix, so code built for 0.3 neither compiles nor loads against 0.4.0 until it is updated
  ([#844](https://github.com/liberation-data/fornax4j/issues/844)).

### Moving to 0.4.0

- **The packages,** by artifact:

  | Artifact | 0.3 | 0.4.0 |
  |---|---|---|
  | `fornax-api` | `org.liberationdata.fornax.api`, `.api.plugin`, `.api.spi` | `org.fornax4j.api`, `.api.plugin`, `.api.spi` |
  | `fornax-core` | `org.liberationdata.fornax`, `.http`, `.hub` | `org.fornax4j`, `.http`, `.hub` |
  | `fornax-llama` | `org.liberationdata.fornax.llama` | `org.fornax4j.llama` |
  | `fornax-sd` | `org.liberationdata.fornax.sd` | `org.fornax4j.sd` |
  | `fornax-whisper` | `org.liberationdata.fornax.whisper` | `org.fornax4j.whisper` |
  | `fornax-tts` | `org.liberationdata.fornax.tts` | `org.fornax4j.tts` |
  | `fornax-onnx` | `org.liberationdata.fornax.onnx`, `.onnx.vision` | `org.fornax4j.onnx`, `.onnx.vision` |
  | `fornax-acestep` | `org.liberationdata.fornax.acestep` | `org.fornax4j.acestep` |
  | `fornax-yue2` | `org.liberationdata.fornax.yue2` | `org.fornax4j.yue2` |
  | `fornax-demucs` | `org.liberationdata.fornax.demucs` | `org.fornax4j.demucs` |
  | `fornax-jitllm` | `org.liberationdata.fornax.jitllm` | `org.fornax4j.jitllm` |
  | `fornax-server` | `org.liberationdata.fornax.server` | `org.fornax4j.server` |
  | `fornax-cli` | `org.liberationdata.fornax.cli` (`Main`) | `org.fornax4j.cli` (`Main`) |

  The `.internal` packages move the same way; they were never for use outside Fornax4j.
- **Your sources:** one command updates the imports, the fully qualified names and the contents of service and logging
  files under `src`:
  `grep -rl org.liberationdata.fornax src | xargs sed -i 's/org\.liberationdata\.fornax/org.fornax4j/g'`
  (`sed -i ''` on macOS). Then raise the version to 0.4.0 and rebuild.
- **Service files** are named after the interface, so rename them too: a server plugin's is now
  `META-INF/services/org.fornax4j.api.plugin.ServerPlugin`, and an engine's is
  `META-INF/services/org.fornax4j.api.spi.LocalProvider$Factory`. A plugin or engine jar built for 0.3 isn't found
  by 0.4.0: rebuild it.
- **Logging:** Fornax4j logs through `System.Logger`, under its class and package names, so a level set for
  `org.liberationdata.fornax` in your logging configuration now goes under `org.fornax4j`.
- **Unchanged:** the Maven coordinates (`org.fornax4j:fornax-*`), `fornax.*` system properties, `FORNAX_*`
  environment variables, the `fornax` command and its options, Fornax4j Server's HTTP API, and the model cache.

### Skills plugin

- The skills plugin's 0.2.16, published with 0.3.16's docs, runs Fornax4j 0.3.16 through JBang when there's no
  `fornax` 0.3.14 or newer on your `PATH` ([#854](https://github.com/liberation-data/fornax4j/issues/854)).

## 0.3.16 (2026-12-12)

Voice on this computer: a Fornax4j Server can serve, beside `/v1`, whether a speech plugin can listen and speak here
and a voice-only key per user, for an app beside it. An app that embeds the server can add routes of its own on its
port. Image requests can be upsampled on a server and through fornax-api. Studio's Inspect asks MedGemma with a light
frequency penalty, so its review stops.

### Behaviour changes

- Fornax4j Studio's Inspect asks MedGemma for free text with a frequency penalty of 0.3, so its replies differ from
  0.3.15's greedy ones (see Studio, below).

### Server

- `fornax server --voice-plugin NAME` (`FornaxServer.Builder.voicePlugin`): voice on this computer for an app beside
  the server, through a plugin that listens and speaks, on the server's own port beside `/v1` and under its keys:
  `GET /api/voice` says whether it can listen and speak here now, and `POST /api/voice/keys` /
  `DELETE /api/voice/keys/{keyId}` make and revoke a voice-only key per user, kept by the plugin
  ([#837](https://github.com/liberation-data/fornax4j/issues/837)).
- `FornaxServer.Builder.route(path, AppRoute)`: an app that embeds the server adds routes of its own on the server's
  listener, beside `/v1` and held to its checks and keys; `FornaxServer.pluginUrl(name)` says where a plugin serves
  ([#837](https://github.com/liberation-data/fornax4j/issues/837)).

### Images

- Image requests can be upsampled on a Fornax4j Server and through fornax-api: `upsample` on `/v1/images/generations`
  (a JSON boolean) and `/v1/images/edits` (the form's `true` or `false`), and `ImageRequest.withUpsample(true)` and
  `ImageEditRequest.withUpsample(true)`, in-process or on a server, have the model's prompt upsampler rewrite the
  prompt first (FLUX 3 Image Klein's, `fornax pull flux3-klein --with pup`), around the images for an edit, as
  `fornax image --upsample` does. It is loaded once the image model is found, asked, and freed before the image model
  draws, the memory it takes held from the models' budget meanwhile. Each image comes back with the caption it was
  drawn from: `revised_prompt` on each of the reply's `data`, as OpenAI's image API names it, and
  `Image.revisedPrompt()`. A model without an upsampler is a `400` on `upsample`, and one whose upsampler isn't on
  disk a `404` there: it is never downloaded for a request. A caption longer than 4000 characters is a `500` on
  `upsample` (`upsampled_prompt_too_long`). From Java, `PromptUpsampler.files`, `upsample(files, request, references,
  loader)`, `LLAMA` and `drawable` are what the CLI, the server and the in-process provider share
  ([#825](https://github.com/liberation-data/fornax4j/issues/825)).

### Studio

- Fornax4j Studio with the server in its backend (`FORNAX_STUDIO_ENGINE=server`) loads the plugins file the app names
  (`FORNAX_STUDIO_PLUGINS`), takes the web origins it names (`FORNAX_STUDIO_CORS_ORIGINS`), and serves voice through
  the plugin it names (`FORNAX_STUDIO_VOICE_PLUGIN`), as `--voice-plugin` does
  ([#837](https://github.com/liberation-data/fornax4j/issues/837)).
- Fornax4j Studio's Inspect asks MedGemma for free text with a light frequency penalty (0.3), in-process and on a
  server; with a JSON schema it asks without one, so the keys and digits the schema forces aren't penalized. Greedy, its
  "Describe for review" preset on the chest X-ray sample listed "Cannot assess for ..." lines until the 1,024-token cap
  on Vulkan; it had stopped after 167 tokens only by a near-tie that Vulkan flash attention's f32 output
  ([#112](https://github.com/liberation-data/fornax4j/issues/112)) now rounds the other way. With the penalty it stops
  after about 170 on Vulkan and on the CPU. `InspectPresetsIT` runs each Inspect preset on its sample with the real
  model and checks that the reply finishes well under its cap
  ([#832](https://github.com/liberation-data/fornax4j/issues/832)).

### Known issues

- On HIP (ROCm), Decide's scores for requests decoded together in one batch can differ slightly from the same requests
  scored one at a time, so the batch tests `DecideIT`, `DecideSlidingWindowIT` and `DecideServerIT` fail there. Vulkan
  and Metal agree. A fix that promises scores equal within a stated tolerance is planned for
  0.3.17 ([#850](https://github.com/liberation-data/fornax4j/issues/850)).

## 0.3.15 (2026-12-12)

Streamed speech: a conversation's first words play while the rest is still being made. Object detection, in-process
and on a Fornax4j Server, with Grounding DINO and Florence-2, which also captions images and reads their text.
Decisions: a chat model chooses among labels in one pass and says how sure it is. An image model can draw with
another text encoder. An app that embeds a Fornax4j Server can use its models in-process and give it plugins from its
own code, and a server serves what is in its Hugging Face cache. fornax-api's client has timeouts, including one that
ends a streamed chat whose server went silent. The natives jars are about a quarter of their old size, and ONNX
Runtime's are published only when they change.

### Behaviour changes

- Fornax4j Server serves every GGUF model in its Hugging Face cache by reference, without `-m` or
  `--allow-downloads`; remove a model from the cache, or give the server a cache of its own, to keep it from being
  served (see Server, below).
- A streamed chat from a Fornax4j Server that sends nothing for 5 minutes fails with `ServerUnreachableException`
  rather than waiting for ever (`FornaxConfig.Builder.readTimeout`).
- A streamed event or line from a Fornax4j Server of more than 64 MiB fails the call with `UnexpectedReplyException`
  (`FornaxConfig.Builder.maxStreamEvent`, `fornax.stream.max.event.mb`).
- `fornax-core` and `fornax-server` depend on `org.tukaani:xz` 1.12 to unpack the natives jars, so they are no longer
  JDK only (`fornax-api` still is).
- A build that names Fornax4j's version on a `fornax-onnxruntime-<os>-<arch>` jar takes `1.29.0-1` from this release
  on; through the BOM nothing changes.

### Streamed speech

- Streamed speech, so that a conversation's first words play while the rest is still being made: fornax-api's
  `Speaker.speakAsync(text, voice, speed, sampleRate, onChunk)` speaks the text a sentence at a time (a first
  sentence over 60 characters is cut at its first clause at least 15 characters in, so the first chunk comes quickly)
  and gives each `SpeechChunk`
  (`samples`, `sampleRate`, the `text` it speaks) to the callback as soon as it is spoken, off the calling thread. It is
  checked as `speak` is before it returns, and every `Speaker` has it; cancelling the future stops the speech, and once
  `cancel` has returned no chunk comes (barge-in). A Fornax4j Server's `/v1/audio/speech` takes OpenAI's
  `stream_format`: `sse` sends OpenAI's `speech.audio.delta` events of 16-bit PCM, with the piece's `text`, then
  `speech.audio.done`; `audio` sends the raw `pcm`, or a `wav` of no length; the rate goes in `X-Sample-Rate`, and a
  client that hangs up stops the speech. Without `stream_format` the reply is the one WAV, as before. The server's
  client streams through `sse`; from a server from before it, the whole WAV comes as one chunk
  ([#680](https://github.com/liberation-data/fornax4j/issues/680))

### Object detection and Florence-2

- Object detection through fornax-api: `Detector.detect(DetectRequest)` finds what labels name in a PNG or JPEG, each
  as a label, a score and a box in the image's pixels, best first (`Detections`). With fornax-onnx on the classpath,
  `Fornax.open()` runs the catalogue's `grounding-dino-tiny` in-process, listed, loaded, pinned and unloaded in the one
  model pool as every engine's model is; `Fornax.detector(id)` opens one. `Capability.DETECTION` is now its trait.
  WebP isn't taken: the JDK reads none ([#751](https://github.com/liberation-data/fornax4j/issues/751)).
- Fornax4j Server detects too, at `POST /v1/detections`: JSON with the image as base64 or a `data:` URL, the labels,
  and optionally `threshold`, `max_detections` and `nms_iou`, answered with the image's size, each detection's label,
  score and box, and `timings` (`waited_ms`, `loaded_ms`, `elapsed_ms`). A detection set is listed with kind
  `detection`, and loads, pins and unloads in the server's pool; `fornax server -m grounding-dino-tiny` serves one, and
  `fornax pull` says so. fornax-server depends on fornax-onnx, and the `fornax` command carries ONNX Runtime's natives
  jar for each platform it has one for. Without the library the server still starts: `GET /health` says
  `"detection": false`, and a detection is a 400 `onnxruntime_unavailable` that says what to do
  ([#751](https://github.com/liberation-data/fornax4j/issues/751)).
- Florence-2 base in fornax-onnx: one model that captions an image, finds the things in it with their names, and reads
  its text, line by line with each line's corners. `Florence2.open(VisionWeights.FLORENCE_2_BASE, options)` runs a
  `Florence2.Task` (`OD`, `CAPTION`, `DETAILED_CAPTION`, `MORE_DETAILED_CAPTION`, `DENSE_REGION_CAPTION`, `OCR`,
  `OCR_WITH_REGION`) and gives its answer as `Florence2.Text`, `Florence2.Boxes` or `Florence2.Lines`, in the image's
  own pixels. It decodes with 3 beams as the model's generation config asks, or greedily with `Florence2.Options`, and
  gives the same tokens and boxes as transformers' Florence-2 on the images it is tested with. The catalogue's
  `florence-2-base` is onnx-community's export, MIT, about 1.1 GB (`fornax pull florence-2-base`). With it:
  `ByteLevelBpe`, the byte-level BPE tokenizer of BART and RoBERTa, in plain Java; `Rgb.resize(width, height,
  Rgb.Filter.BICUBIC)`, Pillow's bicubic resize; and `OrtSession.Options.withInitializers`, which replaces a model's
  initializers by name, for an export with a wrong constant baked in, as Florence-2's vision encoder has
  ([#752](https://github.com/liberation-data/fornax4j/issues/752)).
- Florence-2 detects through fornax-api and Fornax4j Server too: `POST /v1/detections` with `florence-2-base` and no
  `labels` (left out, or `[]`) answers with what it finds in the image, each named by the model, its `score` null, as
  Florence-2 gives none, in the order it wrote them; `Detector.detect(image)` and `DetectRequest.of(image)` do the same
  in Java, in-process or through a server. `labels` may now be empty: Grounding DINO still needs at least one, and a
  request with labels to it is answered as before. What a model can't use is a 400 on its field before the model is
  loaded, never ignored: no labels for Grounding DINO; labels, `threshold` or `nms_iou` for Florence-2, which scores
  nothing (`max_detections` keeps the first it wrote). `Detections.Detection`'s `score` is a `Float`, null from a model
  that gives none. ONNX Runtime failing part-way through a detection, with either model, fails the model as any engine's
  does: a `ModelFailedException`, a 503 `model_failed` from a server, and the next call loads it again. In the model
  budget `florence-2-base` counts its 1,038 MB of files and 4 GB besides, as measured on the CPU
  ([#752](https://github.com/liberation-data/fornax4j/issues/752)).

### Decisions

- Decisions: a chat model chooses among labels, each scored as its whole answer in one pass rather than sampled, so
  the answer is always one of the labels and says how sure the model was. fornax-api's new `Decider`
  (`fornax.decider(id)`, the `DECIDE` trait of every chat model llama.cpp runs) takes a `DecideRequest` (an
  instruction, an input and 2 to 64 labels, with a system prompt and images if given) and gives a `Decision`: each
  label's `logprob` and `probability`, its `best()` and its `coverage()`. A list of requests against one instruction
  goes to the engine as one call, which reads the instruction once. A Fornax4j Server runs it at `POST /v1/decide`;
  a server from before it lists no `decide` for its models, so fornax-api's client refuses them as any missing trait. A model loaded with
  slots (`--parallel` above 1) can't decide yet, nor can jitllm
  ([#769](https://github.com/liberation-data/fornax4j/issues/769)).

### Text encoders

- `fornax image <model> --text-encoder <file|org/name:TAG|alias>` loads another text encoder in place of the image
  model's own, after checking from both headers that it is the same architecture, width and number of layers; one that
  isn't is refused, naming both. Java code makes the same check with `TextEncoders.mismatch(own, replacement)`
  ([#758](https://github.com/liberation-data/fornax4j/issues/758)).
- Fornax4j Server's `/v1/images/generations` and `/v1/images/edits` take `text_encoder`, Fornax4j's own field like
  `steps` and `cfg_scale`, and fornax-api's `ImageRequest` and `ImageEditRequest` take `withTextEncoder(...)`, sent as
  that field to a server and run alike in-process: another text encoder in place of the image model's own, by path
  (in-process only), `org/name[@commit][:TAG]` reference or chat model's alias, checked against the model's own as
  `fornax image --text-encoder` checks it. It must be on disk already: one that isn't is a `404` on `text_encoder`
  (`UnknownModelException` in-process), and nothing is downloaded for it, whatever the server or `Fornax` may download
  otherwise; one of another shape is a `400` there naming both. The model loaded with it is kept apart from the model
  with its own, and unloaded with it. The records' constructors without it still compile
  ([#758](https://github.com/liberation-data/fornax4j/issues/758)).
- `fornax pull` of a repo's GGUF brings the repo's model card (`README.md`, up to 1 MiB) into the same snapshot, and a
  language model whose card says it is a text encoder for image models (`pipeline_tag: text-to-image` and the tag
  `text-encoder`) is named for the image models whose own encoder has its architecture, width and layers:
  `Try it: fornax image <model> "…" --text-encoder <org/name:TAG>` in place of `fornax chat`, or a line saying it fits
  none. `fornax list` lists it as a text encoder for those models, Fornax4j Studio's model list and lookups give them as
  `textEncoderFor`, and Java code asks `TextEncoders.imageSets(gguf)`. It stays a language model for loading, and
  deleting or removing (`fornax rm`) a snapshot's last model file takes its card with it
  ([#758](https://github.com/liberation-data/fornax4j/issues/758)).
- Fornax4j Studio's `POST /api/image` takes an optional `textEncoder`: another text encoder in place of the image
  model's own, an `org/name[@commit][:TAG]` reference or a chat model's alias, as `/api/models`' `textEncoderFor`
  names them. With a Fornax4j Server, the one in Studio's backend included, it is sent as the request's
  `text_encoder`, and the server finds and checks it. On this computer it is found in the cache and model folders
  alone, never downloaded (a 404 `model_not_found` when it isn't there), a path is refused as a server refuses one,
  and one of another shape than the model's own is refused before anything loads, naming both shapes. It draws with
  a model of its own in the pool, never shared with the model loaded with its own encoder, and unloading the model
  unloads it too. The `done` event says which text encoder drew, null for the model's own
  ([#813](https://github.com/liberation-data/fornax4j/issues/813)).
- `LocalModels.variantKey` and `LocalModels.variantOf`: the pool key of a model with another file in one of its roles,
  and the model's key read back from it; `TextEncoders.namesCachedModel`: whether a name is one `TextEncoders.cached`
  takes, read from the name alone ([#813](https://github.com/liberation-data/fornax4j/issues/813)).

### Server

- `FornaxServer.fornax()`: a Fornax4j Server's models to the process it runs in, in-process: a `Fornax` over the same
  engines and model pool as its routes and its plugins, without HTTP or keys, so that an app running a server inside
  itself calls the same loaded models rather than loading a second copy. Ended by the server's `close`
  ([#728](https://github.com/liberation-data/fornax4j/issues/728)).
- Fornax4j Server serves what is in its Hugging Face cache: every GGUF model there that runs by reference is listed in
  `GET /v1/models` and served by its `org/name:file` reference (or any reference to the same file, `org/name:Q4_K_M`)
  without `-m` or `--allow-downloads`, from disk, never fetched. Until now, without `--allow-downloads`, a server
  served only its `-m` models and catalogue models already downloaded. To keep a model from being served, remove it
  from the cache or give the server a cache of its own (`HF_HUB_CACHE`); with GGUFs in the cache from repos you don't
  trust, run the server with `FORNAX_ISOLATION=process`. A reference on a branch or tag (`@main`) is still served only
  with `-m` or `--allow-downloads`
  ([#747](https://github.com/liberation-data/fornax4j/issues/747)).
- `fornax server` loads `plugins/plugins.properties` from its data directory (`--data-dir`) when it is there and
  `--plugins` isn't given, so a plugin is installed by putting its jar and its pin in that folder; `--plugins FILE`
  still names another file, and `FornaxServer.Builder.plugins(path)` loads only the file it is given. The plugins file
  is held to the keys file's ownership rules: on Linux and macOS, a plugins file, or a `dir` it sets, that someone other
  than root or the server's user could write, or that is on a path they could change, stops the server starting, with
  the `chmod` that fixes it ([#789](https://github.com/liberation-data/fornax4j/issues/789)).
- `FornaxServer.Builder.plugin(ServerPlugin, InetSocketAddress, Map)`: a server plugin from the code of an app that
  embeds the server, with no jar, SHA-256 pin or plugins file, as that code is already in the JVM and trusted. It runs
  as a plugins file's plugin does, by the same code: started after the models load and stopped before they unload,
  with the same `ctx` (its settings, and `ctx.fornax()` over the server's models), the same start-failure handling,
  and the same rule for its listener (past loopback only with the server's API key). Its name is its `name()`, which no
  other plugin, given or in the plugins file, may share, and an instance runs in one server at a time. Third-party jars
  still go through the plugins file
  ([#812](https://github.com/liberation-data/fornax4j/issues/812)).

### fornax-api (preview)

- fornax-api: how long a Fornax4j Server is waited for is set on `FornaxConfig.builder()`, the same for every server
  the config names: `connectTimeout` (10 s), `requestTimeout`, for a reply to begin (an hour), and `readTimeout`, for
  each next byte of a reply that has begun (5 minutes), each from 1 ms to 1 day. The read timeout is new: a streamed
  chat whose server stalled after its first bytes waited for ever, and now fails and hangs up, which stops the
  generation there. Every route is bounded alike, `models()` and opening a model included; `/health` a minute at most
  and a video job's delete 2 seconds, or the request timeout where shorter. A bound that runs out is a
  `ServerUnreachableException` that names it and its setting. The connect and request defaults are the waits from
  before ([#809](https://github.com/liberation-data/fornax4j/issues/809)).
- `FornaxHub.Builder.token(Supplier<String>, from)`: a Hugging Face token that may change while the hub is in use, as
  an app's settings change it, asked for as each request to the Hub is made, so a new one is used from the next request
  on, with the same hub ([#728](https://github.com/liberation-data/fornax4j/issues/728)).
- fornax-api reads a server's streamed reply, a chat's or speech's, up to a cap: an event, or a line, of more than
  64 MiB fails the call with an `UnexpectedReplyException`, and the stream is closed. An older server's whole WAV in
  place of streamed speech is held to the same cap. The cap holds the largest a Fornax4j Server sends, a piece of
  streamed speech, with room to spare; set it with `fornax.stream.max.event.mb` (`FORNAX_STREAM_MAX_EVENT_MB`) or
  `FornaxConfig.builder().maxStreamEvent(bytes)` ([#776](https://github.com/liberation-data/fornax4j/issues/776)).

### Models

- A model set can have optional parts, which its pull leaves out: `ModelSet.optional()`, its `OptionalGroup`s, are
  not among `parts()`, so the server, Fornax4j Studio and a plain pull never load, require or size them.
  `fornax pull <alias> --with <part>` pulls one with the model, `fornax list` shows each under its model, downloaded
  or not, and `fornax rm` removes them with it. From Java, `ModelSet.including(names)`, `includingAll()` and
  `group(name)` ([#773](https://github.com/liberation-data/fornax4j/issues/773)).
- FLUX 3 Image Klein's prompt upsampler, Black Forest Labs' `flux-3-image-klein-pup` (Apache-2.0, a Qwen3.5-9B
  fine-tune), quantised to GGUF in unsloth's repo, as the optional part `pup` of `flux3-klein`:
  `fornax pull flux3-klein --with pup` pulls it (the Q8_0 GGUF, its F16 projector and Black Forest Labs' system
  prompts, pinned), and `fornax image flux3-klein "…" --upsample` has it rewrite the prompt into the detailed caption
  the model was trained on, prints that caption, frees the upsampler and draws with it; with `--ref`, it writes the
  edit around the reference image. `fornax image` never downloads it: without it, `--upsample` says to pull it first.
  From Java, `PromptUpsampler` (fornax-sd) asks it through any vision chat, as Black Forest Labs' inference code
  does ([#773](https://github.com/liberation-data/fornax4j/issues/773)).

### Studio

- Fornax4j Studio's backend can run its models on a Fornax4j Server started inside it (`FORNAX_STUDIO_ENGINE=server`,
  off by default): one model pool, which the server's routes and other apps on this computer share with Studio. It
  listens on 127.0.0.1 only, always with a key (the app's secret for the launch, else one made at start, and the keys
  in `<home>/server/keys`), keeps its pins in `<home>/server`, and uses the Hub token the app gives, as it changes.
  `/api/placement` says `inProcess` ([#728](https://github.com/liberation-data/fornax4j/issues/728)).
- The Fornax4j Server in Fornax4j Studio's backend (`FORNAX_STUDIO_ENGINE=server`) listens on the server's default
  port, 54154, rather than any free port, so other apps on this computer find it at the same address from one launch to
  the next. When that port is in use (a second Studio, or a `fornax server`, on 127.0.0.1 or on every address), it
  listens on a free port on 127.0.0.1 instead, its log line saying which and why, and `GET /api/placement` gives
  `server` as the address it listens on and `portTaken` as the port it wanted
  ([#734](https://github.com/liberation-data/fornax4j/issues/734)).

### Smaller downloads

- The natives jars hold the engines' libraries as one `natives.tar.xz`, stored, with a `natives.sha256` giving each
  library's name, size and SHA-256: the Linux Vulkan jar is about 29 MB rather than 131 MB. The first load of a
  version unpacks it into the cache as before, in a temporary folder whose every library is checked against the list
  before it is renamed into place, which takes a few seconds once; several JVMs starting at once take turns. An archive
  holding anything but those libraries (a path, a link, a device), cut short, or not matching its list is refused, and
  nothing of it kept. `fornax-core` depends on `org.tukaani:xz` 1.12 (XZ for Java, 0BSD) to read it, so `fornax-core`
  and `fornax-server` are no longer JDK only. Natives jars up to 0.3.14 still load
  ([#794](https://github.com/liberation-data/fornax4j/issues/794)).
- ONNX Runtime's natives jars, `org.fornax4j:fornax-onnxruntime-<os>-<arch>`, have a version of their own: ONNX
  Runtime's and a build number, starting at `1.29.0-1`. They are published once per change to what goes into them,
  not with every release, which saves about 25 MB on Maven Central each time. The selector POM `fornax-onnxruntime` and
  `fornax-bom` stay at Fornax4j's version and name the jars at theirs, so dependencies that take their versions from
  the BOM resolve as before; a build that named Fornax4j's version on a `fornax-onnxruntime-<os>-<arch>` jar takes
  `1.29.0-1` from this release on. 0.3.14 and earlier are unchanged
  ([#793](https://github.com/liberation-data/fornax4j/issues/793)).
- The javadoc jars are built without web fonts, about 4 MB smaller each; the pages use the system's fonts
  ([#792](https://github.com/liberation-data/fornax4j/issues/792)).

### Release

- The release asks Maven Central less, and waits as Central asks: a throttled answer is retried on the same host after
  its Retry-After, or else after a doubling backoff, within a limit, and never read as "not there". A version already
  on Central is never uploaded again because a check was throttled, and the wait for a release to appear polls one
  file at a time ([#823](https://github.com/liberation-data/fornax4j/issues/823)).

### Fixes

- Fornax4j Server's `GET /v1/models` (and so Fornax4j Studio's Models list on a server) and `Fornax.models()` list
  every GGUF model in the Hugging Face cache by its `org/name:file` reference, with its kind read from its header: a
  model pulled with `fornax pull org/name:TAG`, or fetched by another Hugging Face tool, shows without a load or a
  restart and stays listed once unloaded. Downloads under way, split models not wholly there, projectors, catalogue
  sets' files, unreadable files and encoders that run nothing on their own stay out, and a file listed by another name
  isn't listed twice; headers are read once per file. The pull's "Try it" line for a reference names the server's
  route ([#747](https://github.com/liberation-data/fornax4j/issues/747)).
- `FornaxServer.Builder.build()` that fails once it has made the server's model pool (its port in use, a
  `java.net.BindException`) closes that pool, rather than leave its reaper thread running: an app that tries another
  port after a busy one leaves nothing behind for each try
  ([#734](https://github.com/liberation-data/fornax4j/issues/734)).
- Fornax4j Studio with the server in its backend (`FORNAX_STUDIO_ENGINE=server`) takes the Hugging Face token the app sets,
  as without a server, and the server inside uses it; it was refused as on a server elsewhere
  ([#797](https://github.com/liberation-data/fornax4j/issues/797)).

## 0.3.14 (2026-12-11)

Live transcription: a local Whisper model listens to audio as it arrives and says what was said as it goes, with a
voice detector deciding when the speaker is done. A Fornax4j Server runs plugins in its own process, sharing its
models, and they can be tested without native libraries. The catalogue gains three small embedding models, a reranker
and FLUX 3 Image Klein. A security fix: a long text to a model with a learnt position table (BERT, GPT-2, StarCoder,
MPT) no longer ends the process.

### Behaviour changes

- A BERT, GPT-2, StarCoder or MPT model's context is capped at its own position table (often 512 for BERT), so a text
  longer than that is now refused, as any text longer than the context is (see Security, below).
- `Transcription.Word` and chat's `Reply` each have a new last component (`probability`, `timing`): their constructors
  from before remain, but a deconstruction pattern over one needs the extra element.
- An embedding or reranking encoder whose GGUF sets no pooling type is no longer listed or loaded as a chat model.

### Live transcription

- Live transcription in fornax-api: `Transcriber.listen(ListenOptions, Consumer<ListenEvent>)` opens a
  `TranscriptionStream` that takes audio as it arrives (`feed`), and tells its callback, in order on a thread of its
  own, when speech starts and ends, its best guess while it goes on (`Partial`), and what was said once settled
  (`Final`, with `endOfSpeech` after a pause of `endpointingMs`, for a voice agent's turn), every time counted from the
  stream's start in the audio fed; `finish()` settles what has been fed at once and the stream goes on, and `Failed`
  ends it; a callback stuck while a thousand events wait for it fails the stream (`StreamOverflowException`, "the
  listener fell behind"), so its memory is bounded too. `ListenOptions` takes the rate, a language, a vocabulary to spell
  as given, the endpointing time and whether to send partial results. fornax-core has the engine-agnostic streaming
  engine behind it (voice detection on every frame, local agreement, window cuts at word ends, a bounded backlog held
  against the memory budget). A Fornax4j Server's client refuses it with `UnsupportedByServerException` before
  sending anything ([#679](https://github.com/liberation-data/fornax4j/issues/679)).
- Whisper listens: in-process, a whisper.cpp model's `listen` runs Silero VAD on every 32 ms frame on the CPU
  (whisper.cpp's own, through fornax-whisper's new `SileroVad`) and reads the speech greedily as it grows. It needs
  the catalogue's `silero-vad` (under 1 MB), downloaded on first use where downloads are allowed, as the model is, and
  refused with `fornax pull silero-vad` where they aren't. Other engines' `listen` still throws
  `UnsupportedCapabilityException` ([#679](https://github.com/liberation-data/fornax4j/issues/679)).
- A transcription's words say how sure the model was of each: fornax-api's `Transcription.Word` gains `probability`,
  from 0 to 1 (Whisper's mean over the word's tokens), or null where the model doesn't say. A Fornax4j Server sends it
  in `verbose_json`'s `words`, and its client reads it back; from an older server it is null. `Word` keeps its
  three-argument constructor, but has a new last component, so a deconstruction pattern over one needs the extra
  element ([#679](https://github.com/liberation-data/fornax4j/issues/679)).

### Server plugins

- Server plugins: a Fornax4j Server runs code of its operator's choosing in its own process, sharing its loaded models
  and memory budget, rather than a second process that loads the same models again. A plugin implements
  `ServerPlugin` from fornax-api's new `plugin` package; `fornax server --plugins FILE` (`FornaxServer.builder()
  .plugins(path)`) lists each one with its jar's pinned SHA-256, and nothing loads without it. A jar that isn't the
  one pinned stops the server from starting, naming it, and each jar loads in a class loader that sees the JDK and
  fornax-api alone. A plugin is given a `Fornax` over the server's own model pool, its own settings, a log, the
  server's keys, and the server's own request checks for a listener of its own, which binds to loopback unless the
  server has an API key. It starts after the server's models load and stops, within 10 seconds, before they unload;
  `/health` lists the plugins running
  ([#681](https://github.com/liberation-data/fornax4j/issues/681)).
- Server plugins can be tested without native libraries or model files: `FornaxServer.builder().standIn(model)` gives
  the server a model of the test's own (any fornax-api model: a `Chat`, `Speaker`, `Transcriber` and so on), which a
  plugin's `ctx.fornax()` serves under its `id()` and `models()` lists. With any stand-in given, the server makes no
  engines and loads no native library, and its own `/v1` routes serve no model. The server never closes the
  stand-ins: they are the caller's. For plugin authors' integration tests
  ([#755](https://github.com/liberation-data/fornax4j/issues/755)).
- `FornaxServer.close` runs once: a second call waits for the first and returns its result, rather than closing the
  engines again while the first is still stopping ([#681](https://github.com/liberation-data/fornax4j/issues/681)).

### fornax-api (preview)

- Chat's call timing: an in-process chat's `Reply` gains a `timing()`, the `CallTiming` that speech and transcription
  have (#689), so a chat that waited for a busy model tells the wait apart from its load and the model's own time,
  which `load()` and `firstToken()` don't. Streamed and unstreamed, llama.cpp's and jitllm's chats alike; null from a
  Fornax4j Server. `Reply` keeps its constructors from before, but has a new last component, so a deconstruction
  pattern over one needs the extra element ([#719](https://github.com/liberation-data/fornax4j/issues/719)).

### Models

- Catalogue: the English embedding model `nomic-embed-text-v1.5` (with `EmbedOptions.nomicQuery()` /
  `nomicDocument()`), pinned to a commit and sha256 and checked against sentence-transformers. Qwen3 Embedding 0.6B
  stays the default
  ([#745](https://github.com/liberation-data/fornax4j/issues/745)).
- Catalogue: two small English embedding models, `all-minilm-l6-v2` (all-MiniLM-L6-v2) and `bge-small-en-v1.5`, listed
  before nomic-embed-text, each pinned to a commit and sha256 and checked against sentence-transformers. Each has 512
  positions, so a longer text is refused. Qwen3 Embedding 0.6B stays the default
  ([#745](https://github.com/liberation-data/fornax4j/issues/745)).
- Catalogue: the reranker `qwen3-reranker-0.6b` (Qwen3-Reranker 0.6B, Q8_0), pinned to a commit and sha256, a new
  `RERANK` kind. It is known by name as the embedding models are: `fornax pull qwen3-reranker-0.6b`,
  `Fornax.open().reranker("qwen3-reranker-0.6b")`, `"model": "qwen3-reranker-0.6b"` on the server's `/v1/rerank`, and
  Studio's downloads and lookups on a server; Studio doesn't offer it on your own computer, as it doesn't the embedding
  models. Its scores match Qwen's own recipe in transformers on the original weights
  ([#745](https://github.com/liberation-data/fornax4j/issues/745)).
- FLUX 3 Image Klein is in the catalogue as `flux3-klein`: Black Forest Labs' distilled image model, which draws and
  edits from up to 10 reference images in 16 steps without guidance, run by stable-diffusion.cpp (stable-diffusion.cpp's
  own Q8_0 GGUF, the FLUX.2 VAE, and Qwen3-VL 4B as its text encoder, the file `qwen3-vl-4b` uses). Its weights are
  under the FLUX Kommunity License: non-commercial use, except that an organisation under US$5M in annual revenue may
  use the images it makes commercially ([#758](https://github.com/liberation-data/fornax4j/issues/758)).
- `/v1/rerank` uses `qwen3-reranker-0.6b` when a request names no model and the server was started with no reranker,
  as `/v1/embeddings` uses `qwen3-embedding-0.6b`; it downloads nothing for a default
  ([#745](https://github.com/liberation-data/fornax4j/issues/745)).
- `fornax rm org/name[:file]` removes a model pulled by reference: the files that reference names, or with no file every
  file of the repo in the cache, keeping a file a downloaded catalogue model also uses, as removing by alias does. Java
  code finds them with `FornaxHub.cachedSet(ModelRef)` ([#758](https://github.com/liberation-data/fornax4j/issues/758)).
- `FornaxHub` lists the interrupted downloads in the cache (`partials()`, each with what has arrived and whether a pull
  has it now), discards one (`discardPartial(repo, etag)`), and deletes one cached file that isn't a set's
  (`deleteFile(repo, path)`), keeping a blob another snapshot entry links and refusing a path out of the repo. Neither
  deletes a file a pull is downloading. For Studio's model files view
  ([#742](https://github.com/liberation-data/fornax4j/issues/742)).

### Fornax4j Studio

- Fornax4j Studio's server lists the model files in this computer's cache (`GET /api/models/files`): each file's size,
  whether it is ready or unreadable (and why), and the interrupted downloads, each with the id a pull resumes it with.
  `POST /api/models/files/delete` deletes a cached file or discards an interrupted download. Neither deletes a file a
  download or a loaded model is using. For Studio's model files view
  ([#749](https://github.com/liberation-data/fornax4j/issues/749)).

### Fixes

- Models by reference: a text-to-speech GGUF on a chat model's architecture (Chatterbox, Soprano) lists as speech, not
  chat. Its model card's `text-to-speech` tag gives it away; to `fornax pull`, so does a projector pulled beside it that
  makes speech ([#711](https://github.com/liberation-data/fornax4j/issues/711)).
- Models by reference: a GGUF on a chat model's architecture beside a projector that makes speech, or only hears it,
  is a speech or speech-recognition model to `fornax list`, the server and Fornax4j Studio too, not chat; a quant in a
  repo's subfolder sees the projector at its root ([#736](https://github.com/liberation-data/fornax4j/issues/736)).
- `FornaxHub.evict` and `planEviction` no longer count a snapshot entry hard-linked to its blob, or a blob hard-linked
  to a file elsewhere (as a deduplicating tool leaves them), as bytes freed: deleting it frees nothing while the other
  name stays ([#742](https://github.com/liberation-data/fornax4j/issues/742)).
- Models by reference: an embedding or reranking model's encoder (BERT, Nomic, Jina, ModernBERT and the like) whose GGUF
  sets no pooling type, as older conversions of MiniLM or BGE don't, is no longer listed or loaded as a chat model. Its
  name no longer makes it an embedding model either: llama.cpp pools nothing with it. `fornax list`, the server and
  Fornax4j Studio say what it is and refuse it ([#748](https://github.com/liberation-data/fornax4j/issues/748)).

### Deprecated

- `LocalModels.embeddingFile(name)` is deprecated in favour of `fileByName(name)`, which finds the downloaded file of
  any model known by name, an embedding model or the reranker `qwen3-reranker-0.6b`; `embeddingFile` now calls it, and
  will be removed in a later minor release ([#745](https://github.com/liberation-data/fornax4j/issues/745)).

### Security

- A model with a learnt position table (a GGUF whose architecture is `bert`, `gpt2`, `starcoder` or `mpt`) is loaded
  with a context no larger than its own position table (`<arch>.context_length`, often 512 for BERT), in every mode:
  embedding, reranking and chat, plain, with a projector and batched (per slot). Before, Fornax4j's default context
  (2048 to embed or rerank, 8192 to chat) could be larger, so a text longer than the model's positions but within that
  context passed the length check, and llama.cpp then read a position past the table's end: ggml's bounds check
  stopped the process. One such `/v1/embeddings`, rerank or chat request ended a Fornax4j Server; in-process, it ended
  the JVM. Now such a text is refused, as any text longer than the context is, and the model keeps working. Other
  architectures place tokens by rotation or bias and weren't affected. (fornax-llama) (GHSA-p9c7-c42x-rfrj)
  ([#759](https://github.com/liberation-data/fornax4j/issues/759), [#762](https://github.com/liberation-data/fornax4j/issues/762))

## 0.3.13 (2026-12-10)

A speech model's voices are listed, with language and gender where its files say, so an app can offer a voice picker;
speech comes at a requested sample rate, and in-process speech and transcription say where a call's time went.
Fornax4j Studio no longer offers a model file it can't read as a chat model.

### fornax-api (preview)

- fornax-api's `ModelInfo` lists a speech model's voices (`voices()`, each a new `Voice`: its `id`, and its `language`
  and `gender` where the model says them, else null), in-process and from a Fornax4j Server, whose `GET /v1/models`
  gives them as `voices`, leaving out what the model doesn't say. They are read from the model's files without loading
  it, where the files list them (Kokoro's, ZONOS3's, Tiny-VOCA's and Pocket TTS's voice packs; Kokoro's names say
  language and gender too), so a client can offer a voice picker; empty otherwise, and from an older server.
  fornax-tts's `TtsModel.voiceDetails()` gives a loaded model's the same way
  ([#714](https://github.com/liberation-data/fornax4j/issues/714)).
- Speech at a sample rate: `Speaker.speak(text, voice, speed, sampleRate)` takes a rate from 8 to 48 kHz (0 for the
  model's own), and a Fornax4j Server's `/v1/audio/speech` takes `sample_rate`, beyond OpenAI's. The speech is
  resampled band-limited, and is the same samples in-process and from a server. `Audio.resample` now rounds its length
  up, so the input's last sample is never dropped ([#708](https://github.com/liberation-data/fornax4j/issues/708)).
- Where an in-process call's time went: `Speech` and `Transcription` gain a `timing()`, a `CallTiming` of the time the
  call `waited` for its model (slots in use by other calls, or another call loading it), the time it `loaded` the
  model itself, the whole call's `elapsed` (not counting a download first), and `ran()`, the model's own time, so a
  slow call tells a queue from a slow model. Null from a Fornax4j Server, which doesn't report it yet. Both records
  keep their constructors from before, but each has a new last component, so a deconstruction pattern over one needs
  the extra element ([#689](https://github.com/liberation-data/fornax4j/issues/689)).

### Fixes

- Chat streaming: content that begins with a byte the stream marks use (0x01 to 0x03, a byte-level token) is marked
  as content, rather than read as reasoning, a tool call or logprobs, and a NUL byte in content no longer ends its
  streamed piece early ([#687](https://github.com/liberation-data/fornax4j/issues/687)).
- Video (LTX): the engine fits a first or last frame to the clip's size with Lanczos and antialiasing, not nearest
  neighbour, so a two-stage draft no longer aliases fine detail in the frame it halves
  ([#725](https://github.com/liberation-data/fornax4j/issues/725)).
- Fornax4j Studio no longer lists a `.gguf` whose GGUF header can't be read (a file that isn't a GGUF, or whose header
  is cut short or damaged) as a chat model, which llama.cpp then refused only when it was run: `GET /api/models` lists
  it under `unreadable` instead, with its `repo`, `file`, `path` and the `reason`, as `fornax list` calls it unknown
  ([#715](https://github.com/liberation-data/fornax4j/issues/715)).

## 0.3.12 (2026-12-10)

Fornax4j tells what a model is from its files: an image, video or text-to-speech model pulled by repo is no longer
taken for a chat model, and `fornax pull` says how to run what it fetched. fornax-api gives logprobs, and
stable-diffusion.cpp is at its master.

### Behaviour changes

- A GGUF pulled by repo is no longer taken for a chat model when it isn't one. An LTX, Wan or Flux model's weights
  (or any image or video model's: `ltxv`, `wan`, `flux`, `sd*`, `lumina2`, `qwen_image`, ...) and a text-to-speech
  model's language model (`qwen3tts`, `zonos3`, `kokoro`, `tiny-voca`, ... with a gpt2 tokenizer, some of them) were
  listed and loaded as chat, as was any header without a pooling type
  ([#707](https://github.com/liberation-data/fornax4j/issues/707),
  [#706](https://github.com/liberation-data/fornax4j/issues/706)). One rule in fornax-core (`ModelKinds`) now decides
  what a file by reference is, everywhere: the catalogue set that uses it; else its GGUF header, chat only for a
  language model llama.cpp's chat path loads (one with a tokenizer, of none of those architectures); else, for a file
  that isn't a GGUF, the repo's `model_index.json` or `config.json` pulled beside it; else it is unknown, never chat.
  `fornax pull`'s `Try it:` line, `fornax list`, the server's `GET /v1/models`, `LocalModels` and Fornax4j Studio's
  model list and lookup all go by it. A file that is no model to run on its own isn't listed, and is refused for chat
  (and every other use) before it loads, with a message saying what it is. Nothing is stored, so a file pulled before
  lists and loads by what it is now. A set of files by reference has the kind the rule gives, or none where it can't
  tell (`ModelSet.kind` may now be null for one), and `fornax pull --kind KIND` overrides it for a repo it tells
  wrongly; it is never needed.

### fornax-api (preview)

- Logprobs in fornax-api, in-process and from a Fornax4j Server: `ChatRequest.withLogprobs(top)` (OpenAI's `logprobs`
  and `top_logprobs`, 0 to 20) gives `Reply.logprobs()`, each token of the answer as a `TokenLogprob` with its
  log-probability, raw bytes and likeliest alternatives, and each streamed `TEXT` delta the tokens it finishes
  (`ChatDelta.logprobs()`), so the deltas' tokens, joined, are the reply's and their bytes the answer's. The reasoning's
  and tool calls' tokens aren't listed; a count out of range is an `IllegalArgumentException` before anything is sent or
  loaded, as a server's 400. jitllm refuses `withLogprobs`. `Reply`, `ChatDelta` and `ChatRequest` keep their
  constructors from before, but each record has a new last component, so a deconstruction pattern over one needs the
  extra element (a preview-API change) ([#683](https://github.com/liberation-data/fornax4j/issues/683)).

### Models and engines

- stable-diffusion.cpp is pinned at dcda9dc, which includes its fix for Metal's `flash_attn_mode=auto` (it now always
  turns flash attention on). Fornax already sets it on, so images don't change. Two of Fornax's patches are now
  upstream's own: the log callback on the thread that logs, and an upscaler's progress callback
  ([#676](https://github.com/liberation-data/fornax4j/issues/676)).
- stable-diffusion.cpp is pinned at 1f84309, its master
  ([#709](https://github.com/liberation-data/fornax4j/issues/709)).
  `lora_apply_mode`'s values are now `merge` and `forward`: the older `immediately` and `at_runtime` still work, though
  stable-diffusion.cpp deprecates them, and an explicit `merge` the backend can't write back fails with "LoRA mode
  'merge' is unsupported by this model's weight layout". On Metal, stable-diffusion.cpp's own copy, im2col and RoPE
  kernels now run.

### Fornax4j Studio's backend

- Studio's model lookup no longer asks Hugging Face under `HF_HUB_OFFLINE`: it answers 503 (reason `OFFLINE`) saying
  the Hub isn't asked while the flag is set, as a download of what isn't on disk already does. A plan of a model not on
  disk under the flag is now a 503 (reason `OFFLINE`) too, not a 502. The flag is read in one place for the lookup and
  the model card summary ([#682](https://github.com/liberation-data/fornax4j/issues/682)).
- Studio's server says fornax-api's own words about a server (a reply it couldn't read, a request it didn't send to a
  server too old for it) as fornax-api's, naming the server, rather than as the server's; and a server's download error
  under the server's name ([#701](https://github.com/liberation-data/fornax4j/issues/701)).

### Fixes

- Chat `logprobs`: a token whose bytes aren't UTF-8 (U+FFFD in the content), and the tokens after it, are listed
  rather than ending the list early, and a Fornax4j Server's stop sequences and fornax-api's streamed deltas line
  them up with the content by the same rule; a reply whose last content ends before the tokens listed so far no
  longer fails ([#688](https://github.com/liberation-data/fornax4j/issues/688)).
- After `fornax pull`, the `Try it:` line names a command that runs what was pulled. One GGUF from a repo suggested
  `fornax chat` whatever it was, a video, image or embedding model's included: now it gets the hint of the catalogue
  set that uses the file, of any kind, and otherwise what the file's header says it is (chat for a language model, one
  with a tokenizer, or `fornax server -m` for an embedding model, a reranker or a stems.cpp model), and a line saying
  what it is, not a command, for an image or video model's file no set uses or an encoder that other models use. A test
  runs each catalogue set's hint as `fornax` runs it, so each names a command the CLI takes for that model
  ([#703](https://github.com/liberation-data/fornax4j/issues/703)).

## 0.3.11 (2026-12-10)

A request's own working memory now counts in the model budget, and the budget respects a container's memory limit.
Fornax4j Server takes OpenAI's sampling penalties, `logit_bias` and `logprobs`; fornax-api says which transcription
models take a language. The catalogue has embedding sets, and Fornax4j Studio's backend tells more about each
model.

### Behaviour changes

- The default model budget now counts a container's memory limit, or any other on the process, such as a systemd scope's
  `MemoryMax` (cgroup v2's `memory.max`). A Fornax4j Server or Fornax4j Studio in a 16 GB container on a 64 GB host
  works its budget out from 16 GB, less a 4 GB floor, where it used to take the host's 64 GB less 16 GB. The pool's
  free-memory floor scales with the limit too. What a graphics card or an APU maps isn't charged to a container, so
  their share is still read from the host. `MemoryReader.allowed()` gives the memory the budget is worked out from, and
  the budget's reason says "this process's 16 GB memory limit"
  ([#644](https://github.com/liberation-data/fornax4j/issues/644)).
- A request's own memory now counts in the model budget while it runs, beside its model's: stem separation's (the song's
  copy for the engine and each stem twice, about 2.7 GB for 15 minutes into four stereo stems) and Whisper
  transcription's (about 1.2 GB for an hour of 48 kHz audio), through the server's routes and fornax-api's
  `StemSeparator` and `Transcriber` alike. Idle models are unloaded to make room, as for a load (none where models load
  only when told to), and one that doesn't fit is a `NoRoomException`, on a Fornax4j Server a 409 `insufficient_memory`,
  with its model left loaded; a load refused while requests hold memory says how much they hold. `ModelPool.hold(what,
  bytes)` does the same for a pool's own users ([#460](https://github.com/liberation-data/fornax4j/issues/460)).
- Fornax4j Server's `/v1/chat/completions` refuses audio out (`modalities` other than `["text"]`, or `audio`) with a
  400 naming the parameter, rather than replying without it. Values that ask for nothing (`false`, 0, `{}`, `["text"]`)
  pass, as OpenAI's SDKs may send them, here and for this release's sampling and logprobs parameters
  ([#393](https://github.com/liberation-data/fornax4j/issues/393)).

### Fornax4j Server

- OpenAI's `frequency_penalty`, `presence_penalty` (-2 to 2) and `logit_bias` (token id to -100..100) reach llama.cpp's
  sampler, on a Fornax4j Server's `/v1/chat/completions`, where they were a 400, and in-process, through fornax-api's
  `ChatRequest.withFrequencyPenalty`, `withPresencePenalty` and `withLogitBias`. The penalties count the last 64 tokens
  generated, as llama-server's do. A value out of range, or a key that isn't a whole number, is a 400 naming the
  parameter (an `IllegalArgumentException` in-process), and so is a token id the model hasn't got, once it is loaded,
  where llama-server drops it. jitllm, which samples with temperature and top-p alone, refuses them
  ([#666](https://github.com/liberation-data/fornax4j/issues/666)).
- OpenAI's `logprobs: true` and `top_logprobs` (0 to 20) on a Fornax4j Server's `/v1/chat/completions`, where they were
  a 400: each token of the content with its log-probability and its likeliest alternatives', in
  `choices[].logprobs.content`, streamed with each chunk of content too. The probabilities are the model's own, before
  the sampler's temperature, truncation, penalties and biases, as OpenAI's and llama-server's; the reasoning's and tool
  calls' tokens aren't listed. `top_logprobs` above 0 without `logprobs: true`, or out of range, is a 400; 0 without it
  asks for nothing, and passes. jitllm refuses `logprobs: true`
  ([#667](https://github.com/liberation-data/fornax4j/issues/667)).

### fornax-api (preview)

- A transcription model says whether it takes a language
  ([#691](https://github.com/liberation-data/fornax4j/issues/691)): fornax-api's `Capability.LANGUAGE`, listed as
  `"language"` in a Fornax4j Server's `GET /v1/models` `capabilities`, beside `transcription`, for Whisper's sets, any
  whisper.cpp file and `lfm3-audio-asr`, and not for Qwen3-ASR's, which detect the language themselves and refuse one.
  `Fornax.models(Capability.LANGUAGE)` finds them in-process or on a server alike, and Fornax4j Studio's `GET
  /api/models` and `GET /api/catalogue` carry it in their `capabilities`, so a client that sends a language by habit can
  leave it out for a model that takes none, before the call. A server from before it lists it for no model, so its
  absence means "no, or not known". Which languages a model knows isn't listed: one it doesn't know is still refused.

### Models and engines

- The catalogue has embedding sets: `qwen3-embedding-0.6b` and `bge-m3`, of a new kind, `ModelSet.Kind.EMBEDDING`, each
  pinned to its commit and SHA-256 (Qwen3 Embedding's is now pinned too: a copy downloaded before from its repo's main
  is still found where it is the same file). `fornax pull bge-m3` and `fornax list` take them like any alias, `new
  LlamaModel("bge-m3", Mode.EMBED)` loads one by its alias, a server's download route and `GET /v1/models` list them as
  before, and Fornax4j Studio's Get models offers them for a Fornax4j Server, not for its own computer.
  `LocalRuntime.EMBEDDINGS` is read from the sets ([#671](https://github.com/liberation-data/fornax4j/issues/671)).

### Fornax4j Studio's backend

- Fornax4j Studio transcribes with LFM3-Audio in a chosen language: its preset lists the 18 languages its prompt can
  name (a `languages` default), and `/api/transcribe` takes one by code or name, here or with a Fornax4j Server (which
  takes it since #608), refusing one it doesn't know before the model loads or the server is asked.
  `SpeechRecognition.Recogniser.languages()` gives them
  ([#660](https://github.com/liberation-data/fornax4j/issues/660)).
- Fornax4j Studio's own Whisper transcription holds its audio's copies against Studio's model budget while it runs, as a
  server's does ([#460](https://github.com/liberation-data/fornax4j/issues/460),
  [#670](https://github.com/liberation-data/fornax4j/issues/670)).
- Fornax4j Studio's backend says what a model is beyond its files, for the Models window's detail (fornax-studio#191):
  `GET /api/models/about?id=` gives its Hugging Face description (its card's first paragraph of prose, read from the Hub
  at the first ask or when its download completes, and kept in Studio's home so it shows offline), the person's own
  notes on it, and how it has been used (uses, last used, and for chat and vision a moving average of tokens per second
  and seconds to the first token). `POST /api/models/notes` saves the notes, up to 10,000 characters, in the home's
  `settings.json`; usage is kept in its `usage.json`. Both are Studio's own with a Fornax4j Server too. A
  `settings.json` or `usage.json` that is there but can't be read is never saved over, so the notes, the budget and the
  counts in it aren't lost ([#678](https://github.com/liberation-data/fornax4j/issues/678)).
- Fornax4j Studio's server names it "Fornax4j Studio" in what a user sees: its refusals of a caller that isn't the
  Studio, the token a download sends ("The token from Fornax4j Studio was sent"), and its core-dump setting's label.

### Fixes

- An image, video or upscaling model whose GPU computation failed part-way is now closed and loaded again, as text and
  audio models are. The failed call throws a `ModelFailedException`, and so does every later call on that model, with
  nothing more sent to the GPU, until the pool closes it; the next request loads it afresh. Before, stable-diffusion.cpp
  went on with a model the GPU might still have been using. A lost device still asks for a restart
  ([#592](https://github.com/liberation-data/fornax4j/issues/592)).
- Fornax4j Server: deleting a video job while its set downloads now stops the download, and the next queued clip starts
  at once. It no longer waits for a download nobody needs. What was downloaded is kept for the set's next pull, and a
  pull of the same set by another caller carries on.
- `fornax pull <repo>` without a terminal suggests the repo's Q4_K_M file however its name is cased
  (`qwen2.5-1.5b-instruct-q4_k_m.gguf`), not the first file listed.

## 0.3.10 (2026-12-10)

The default model budget is now worked out from the machine instead of a fixed 24 GB, so a large GPU or shared-memory
machine loads what fits. Fornax4j Server makes video as jobs, as OpenAI's videos API does, and fornax-api's
`VideoMaker` runs there too. LiquidAI's LFM3-Audio speaks and transcribes, with a language on a server as in-process.
`/v1/models` gives each model a title from its own file, and Studio keeps a budget chosen in its Settings.

### Behaviour changes

- **The default model budget is now worked out from the machine**, not a fixed 24 GB, in
  Fornax4j Server, `fornax server`, Studio and `Fornax.open()` alike. It is the machine's memory less the pool's
  free-memory floor, and no more than its GPUs may hold: a Mac's or an AMD APU's share of the system's memory, or
  graphics cards' own. A 128 GB Strix Halo gets about 64.7 GB, an 8 GB card 8 GB and a 128 GB Mac 96 GB. 24 GB stays
  the default only where the machine's memory can't be read, with a warning. A budget you set (`--budget-gb`,
  `budgetBytes`, `FORNAX_STUDIO_BUDGET_GB`) always wins. The server and Studio say the budget and where it came from at
  start and in `/health` (`budget`); fornax-core's `Budget` gives the rule
  ([#247](https://github.com/liberation-data/fornax4j/issues/247)).

### Fornax4j Server

- Video on Fornax4j Server ([#554](https://github.com/liberation-data/fornax4j/issues/554), part 2): `POST /v1/videos`
  makes an LTX-2.5 clip as a job, as OpenAI's videos API does, which `GET /v1/videos/{id}` reports as it goes (its
  status, phase, step and stage, place in the line, the clip's size and the draft's), `GET /v1/videos` lists,
  `GET /v1/videos/{id}/content` fetches as an mp4 once completed, and `DELETE /v1/videos/{id}` deletes, stopping the clip
  between steps. Everything is checked before the job is queued: the request (its frames now at most 313, and width ×
  height × frames at most 1536 × 1536 × 49, in-process too, since every frame is held whole before the mp4; Studio's
  video takes 313 frames at most as well), the model (a 409 `model_not_loaded` under `--load explicit`) and ffmpeg (a
  400 `ffmpeg_not_found` without it; `GET /health` says `"video"`). One clip is made at a time and 4 more may wait;
  past that, or while the finished clips kept take 2 GB or 100 jobs are kept, a new one is a 429 with `Retry-After`.
  Finished jobs are kept an hour, their mp4s in a folder of the server's own in `--data-dir`'s `videos` folder (or a
  temporary one), deleted when it stops, so servers sharing a data directory keep their own clips. A video set is
  listed with `video` and loads, pins and downloads as any model. A clip at the default size takes about 45 GB: past a
  machine's default budget, raise `--budget-gb` for it.
- Fornax4j Server's `/v1/audio/transcriptions` takes `language` for `lfm3-audio-asr`, whose prompt names the language
  spoken, as in-process and `fornax transcribe --language` already did: a code (`de`) or a name (`German`) it knows,
  or `auto`. One it doesn't know is a 400 naming `language`, before anything loads. Qwen3-ASR still refuses one: it
  detects the language itself ([#608](https://github.com/liberation-data/fornax4j/issues/608)).
- Each model in `GET /v1/models` has a `title`, a name to show people: the model's own, as its GGUF names it
  (`general.name`, "BGE M3"), else its id. It is read with the rest of the header, once per file. fornax-api's
  `ModelInfo` has it as `title()`, in-process and from a server alike (its id from a server from before titles, and
  for a title with a control or format character or over 256 characters), so Studio and Worlds needn't parse
  references for a name. `ModelFacts` has the name as `name()`
  ([#621](https://github.com/liberation-data/fornax4j/issues/621)).

### fornax-api (preview)

- fornax-api's `VideoMaker` runs on a server too: `Fornax.videoMaker(id)` for a model the config puts there posts the
  job, polls it about once a second, tells its progress, and fetches the clip, then deletes the job, freeing the server's
  slot and storage; cancelling the future, or closing the `Fornax` while the clip is made, deletes the job. A
  server's 429 is the new `ServerBusyException` (a `ServerFailedException`), with `retryAfter()`
  ([#554](https://github.com/liberation-data/fornax4j/issues/554)).

### Engines

- LiquidAI's LFM3-Audio 2B in the catalogue, from the same two files (Q8_0 and its F16 mmproj), under the LFM Open
  License v1.0, which the catalogue shows before anything downloads (no commercial use by an organisation with US$10M or
  more in annual revenue) ([#607](https://github.com/liberation-data/fornax4j/issues/607)): `lfm3-audio` speaks, in
  its `female` and `male` voices, and `lfm3-audio-asr` (Fornax Studio's `transcription:lfm3-audio`) transcribes, as text
  alone, with `fornax transcribe --model lfm3-audio-asr [--language de]`, in-process through
  `Fornax.open().transcriber("lfm3-audio-asr")`, or on a Fornax4j Server. `SpeechRecognition` now asks each model in its
  own way, a `SpeechRecognition.Recogniser` that is a property of its weights (`LlamaModel.Weights.recogniser()`):
  Qwen3-ASR as before, and LFM3-Audio as llama.cpp's `common_chat_get_asr_prompt` does (a system turn, "Perform ASR."
  or "Perform ASR in German.", and the audio alone), each piece after half a second of silence, as its streaming
  encoder drops the first word without it.

### Fornax4j Studio's backend

- Fornax4j Studio says the devices models run on: its backend's `/api/health` lists this computer's, from
  `Devices.list()`, and `/api/placement` a Fornax4j Server's, from its `/health`, for About
  ([fornax-studio#163](https://github.com/liberation-data/fornax-studio/issues/163)).
- Fornax4j Studio keeps a model budget chosen in its Settings: `POST /api/settings/memory/budget` `{budgetGb}` saves
  it in Studio's home `settings.json` for the next start, and `GET /api/settings/memory` says the budget in force and
  who chose it. `fornax.studio.budget` / `FORNAX_STUDIO_BUDGET_GB` still win over it
  ([#638](https://github.com/liberation-data/fornax4j/issues/638)).
- Fornax4j Studio holds each image model to its own limit of reference images, as `fornax server` does: 3 for
  Qwen-Image-Edit and 4 for FLUX.2 [klein], where it allowed 4 for any model
  ([#520](https://github.com/liberation-data/fornax4j/issues/520)).

### Fixes

- On a server whose language engine is jitllm, a model opened through its own `Fornax` (as Fornax4j Studio's chat
  does) is now fornax-api's `Chat` or `Embedder`, as its traits say: `as(Chat.class)` threw a `ClassCastException`.
  An interface its traits don't list gives `UnsupportedCapabilityException`, as on every other engine
  ([#567](https://github.com/liberation-data/fornax4j/issues/567)).
- A song set whose engine's module isn't on the classpath now says which module to add (`org.fornax4j:fornax-yue2` for
  YuE2, `org.fornax4j:fornax-acestep` for ACE-Step) rather than "no model here", as transcription already did. With
  neither of the two modules that split songs (or transcription) on the classpath, the message names both.
- A YuE2 song can now run to the length asked, up to 600 seconds. It used to stop at 360 seconds: yue2.cpp's default
  frame budget ends there, and a requested length could lower it but not raise it. The model may still end a song
  sooner, as it may any song. `fornax song` now refuses a YuE2 song over 600 seconds, as it does ACE-Step's
  ([#587](https://github.com/liberation-data/fornax4j/issues/587)).
- A response schema on a catalogue model that never thinks (Qwen3 4B Instruct 2507 among them) is now always kept to.
  The grammar used to allow a thinking block before the answer, with free text inside it. A model kept from the token
  it wanted could open that block and never close it, so the reply came back with no content and the output in
  `reasoning` until `max_tokens`. Seen with tools and `tool_choice: "none"`
  ([#618](https://github.com/liberation-data/fornax4j/issues/618)).

## 0.3.9 (2026-12-09)

A chat model can be loaded and pinned at the context it needs, on Fornax4j Server and through fornax-api, and a
client can weigh each size's memory before it loads; a chat model's KV cache now counts in the memory budget on one
slot too. fornax-api, in preview, calls rerankers, image edits, songs and stems, makes video in-process, and types
every failure of a server. Fornax4j Server transcribes with Qwen3-ASR, and transcriptions carry word times. Fornax4j
Studio with a Fornax4j Server lists, gets and runs every kind of model the server serves. `tool_choice` and
`parallel_tool_calls` are now kept to, a streamed reply streams its tool calls as OpenAI does, tools work with a
response format, `/health` and `fornax info` name the devices models run on, and each release attaches its docs as
Markdown.

### Behaviour changes

- **`context_length` in `GET /v1/models` is the context a language model has**, not the one it was trained for, which
  is now `max_context_length`; a `--ctx` past the trained window gives the window. See Fornax4j Server below.
  ([#525](https://github.com/liberation-data/fornax4j/issues/525))
- **A chat model's KV cache counts in the memory budget on one slot too**, so fewer models fit in the same
  `--budget-gb`, and its `size_bytes` and `resident_bytes` include the KV cache. See Fornax4j Server.
  ([#525](https://github.com/liberation-data/fornax4j/issues/525))
- **fornax-api's `ModelInfo` and `Transcription` have more components** (`contextLength`, `maxContextLength`, `kind`;
  `words`), so a record pattern on them no longer compiles, and `equals` compares the new ones too. The old
  constructors are kept (`new Transcription(text, language)` makes one with no words). fornax-api is a preview. See
  fornax-api below.
  ([#525](https://github.com/liberation-data/fornax4j/issues/525),
  [#579](https://github.com/liberation-data/fornax4j/issues/579))
- **`tool_choice: "required"` (or a function by name) and `parallel_tool_calls: false` are kept to**: the call now
  comes first, and one call a turn where parallel calls are off. `required` with no tools is a 400, where the engine
  answered in words. See Tools and model traits.
  ([#390](https://github.com/liberation-data/fornax4j/issues/390),
  [#391](https://github.com/liberation-data/fornax4j/issues/391))
- **A streamed chat reply streams its tool calls as they are written**, as OpenAI does, where they came whole at the
  end; fornax-api gives them as `TOOL_CALL` deltas, so a `switch` over `ChatDelta.Kind` with no `default` needs a
  case for it, and a record pattern on `ChatDelta` a fourth component. See Tools and model traits.
  ([#392](https://github.com/liberation-data/fornax4j/issues/392))
- **Tools with a `response_format` are kept together**: a required call is the reply, and under `"auto"` the model
  calls a tool or answers to the schema, where the schema won and the tools were dropped without a word. See Tools
  and model traits. ([#603](https://github.com/liberation-data/fornax4j/issues/603))
- **Image models run with flash attention on**, unless the model's options set it, so the same request and seed draw
  the same picture every run. Where the timing used to choose plain attention, a picture can differ slightly from
  before; `flash_attn_mode: "auto"` restores the timing. See Engines.
  ([#574](https://github.com/liberation-data/fornax4j/issues/574))
- **A GGUF that is only an encoder for another model (`t5encoder`, `clip`) is refused**, in-process and by Fornax4j
  Server (a 400 on `model`), where it was taken for a chat model, and Fornax4j Studio no longer lists one as a chat
  model. See Tools and model traits.
  ([#590](https://github.com/liberation-data/fornax4j/issues/590))
- **A missing model's error names `fornax pull <name>`** for a catalogue model, not `hf download`, and so does
  `downloadCommand()`. See Engines. ([#543](https://github.com/liberation-data/fornax4j/issues/543))
- **A YuE2 song with no room left in its language model's context is a 400 `context_length_exceeded`**, not a 500,
  and every song refused so names the limit it ran into. See Fixes.
  ([#557](https://github.com/liberation-data/fornax4j/issues/557),
  [#586](https://github.com/liberation-data/fornax4j/issues/586))
- **Fornax4j Studio's server refuses to start on a malformed setting** (a port, a budget such as `NaN` or 0, an idle
  or shutdown time, a parent process id, or a `FORNAX_STUDIO_STUB` kind no stub answers), saying which in one line and
  exiting with status 1, where it accepted some and printed a stack trace for others. See Fornax4j Studio's backend.
  ([#568](https://github.com/liberation-data/fornax4j/issues/568),
  [#571](https://github.com/liberation-data/fornax4j/issues/571),
  [fornax-studio#108](https://github.com/liberation-data/fornax-studio/issues/108))
- **Fornax4j Studio's home moves from `~/.kiln-studio` to `~/.fornax-studio`**, once, when the new one doesn't exist
  yet. See Fornax4j Studio's backend.
  ([fornax-studio#163](https://github.com/liberation-data/fornax-studio/issues/163))

### fornax-api (preview)

- fornax-api types the rest of a Fornax4j Server's failures, as it typed a refused key
  ([#515](https://github.com/liberation-data/fornax4j/issues/515)), from every call on it, a streamed chat's included,
  so that a client tells them apart by type rather than by their words. `ServerFailedException`: the server's own
  error that no other type stands for (a 500 or 502, another 409, its download route turned off, an error event in a
  streamed chat), with `server()`, `status()`, `code()` and `serverMessage()`, the server's words apart from
  fornax-api's. `UnexpectedReplyException`: a success that isn't what was asked for (not JSON, not a model, a chat
  completion, embeddings or a transcription, not the images or the speech asked for), rather than a
  `NullPointerException` or `ClassCastException` for JSON of the wrong shape, in fornax-api's words, with `server()`.
  `ServerUnreachableException`: a server that can't be reached, or is lost during a call, with `server()`. Each names
  the server without user info, a query or a fragment, and is the `IllegalStateException` or `UncheckedIOException` it
  was before, with the same message. Fornax4j Studio's backend says each by its type, the server's words under its
  name as they are, rather than by reading fornax-api's naming of the server off the front of a message.
- fornax-api has `ContextFullException`, an `IllegalArgumentException`, for a request longer than the context its
  model was loaded with: a chat's conversation, or a song's prompt and lyrics. Through a server it is the 400
  `context_length_exceeded`, read by its code alone, as an error status or as an error event in a streamed chat, where
  it was a plain `IllegalArgumentException`; in-process, fornax-llama's chat throws it for a prompt past the context,
  and fornax-core's `ContextFullException`, which the song engines throw, is one now. An app can tell it from the
  request's other faults and offer a shorter request, or a load with a larger `context_length`
  ([#525](https://github.com/liberation-data/fornax4j/issues/525)), as Fornax4j Studio asked
  ([fornax-studio#117](https://github.com/liberation-data/fornax-studio/issues/117)).
- fornax-api calls rerankers, image edits, songs and stems, in-process and on a Fornax4j Server
  ([#555](https://github.com/liberation-data/fornax4j/issues/555)): `Reranker` (`rerank(query, documents)`, a
  `Ranking` of each document's score, best first), `ImageEditor` (`edit(ImageEditRequest)` and `editAsync`, the images
  given as PNGs), `SongMaker` (`song(SongRequest)` and `songAsync`, a `Song`: its `Track` and seed) and
  `StemSeparator` (`separate(track)`, the `Stems` by name), given by `Fornax.reranker(id)`, `imageEditor(id)`,
  `songMaker(id)` and `stemSeparator(id)` or `Model.as(...)` for the `RERANK`, `IMAGE_EDIT`, `SONG` and `STEMS` traits.
  In-process they run on fornax-llama, fornax-sd, fornax-acestep and fornax-yue2, and fornax-demucs; remotely on the
  server's `/v1/rerank`, `/v1/images/edits`, `/v1/audio/songs` and `/v1/audio/stems`. A request is checked alike on
  both sides before anything is sent or loaded, and a server's 409 `model_not_loaded` is `NotLoadedException`.
- Video through fornax-api, in-process ([#554](https://github.com/liberation-data/fornax4j/issues/554), part 1):
  `Capability.VIDEO` is called through `VideoMaker` (`Fornax.videoMaker(id)`), with `video(VideoRequest)` and
  `videoAsync(request, progress)`, whose `VideoProgress` says the phase (queued, loading, generating, encoding), the
  place in the line while queued where it is known, the step of each stage and the fraction done, as the clip goes
  (a step may be skipped or told twice); cancelling its future stops the clip between steps. A `Video` is the clip's
  mp4 bytes with its size, frames, fps, length, seed and whether it has sound. fornax-sd's new `VideoProvider` runs the
  catalogue's LTX-2.5 sets with each set's recommended recipe, the one Fornax4j Studio uses (moved out of Studio, so
  the two render the same clip): two-stage for `ltx-2.5-distilled`, one pass for `ltx-2.5-dev`, and Studio's
  defaults. `Fornax.models()` lists downloaded video sets with `video`. **ffmpeg is required**: it writes the mp4, and
  without it a call fails at once, naming it. A Fornax4j Server doesn't list or run video yet, and refuses a video set
  on every model route alike, a download's cancel among them; its route comes next. `Fornax.videoMaker(id)` for a
  model the config puts on a server is an `IllegalStateException` saying to run it in-process, before any request.
- fornax-api's `Transcription` carries each word with its start and end in seconds
  ([#579](https://github.com/liberation-data/fornax4j/issues/579)): `words()`, a list of `Transcription.Word`
  (`text`, `start`, `end`), the same in-process, where Whisper's words come from `WhisperModel`, as from a Fornax4j
  Server, whose `verbose_json` `words` the client now reads. A model that gives text alone (Qwen3-ASR), or a server
  from before, gives no words. A reply whose words are malformed (not a list of words each with a start and an end,
  a time negative or not finite, an end before its start, or more words than the text has characters) is
  `UnexpectedReplyException`. `new Transcription(text, language)` still makes one, with no words.

### Tools and model traits

- A required tool call is now kept to: `tool_choice: "required"`, or a function by name, held Qwen3 and other models
  whose template writes each call as a `<tool_call>` block to calling a tool, but let them write text first, which ran
  on until `max_tokens` and called nothing. The call now comes first, after any reasoning (a llama.cpp patch). The
  server also takes `tool_choice` as `allowed_tools`, its `mode` with those tools alone, which OpenAI's Java SDK (and
  so Spring AI) can send, and fornax-api's `ChatRequest` takes it too, `withToolChoice(ToolChoice.REQUIRED)` or
  `ToolChoice.of("get_weather")`, in-process and remote alike. `required` with no tools, which the engine dropped to
  answer in words, is now refused (a 400) ([#390](https://github.com/liberation-data/fornax4j/issues/390)).
- `parallel_tool_calls: false` now holds the model to one tool call a turn: Qwen3 and other models whose template
  writes each call as a `<tool_call>` block made as many as they liked (a llama.cpp patch). fornax-api's `ChatRequest`
  takes it too (`withParallelToolCalls(false)`). With parallel calls allowed, every call of a turn comes back, each
  with an id of its own, streamed or not, in-process and remote
  ([#391](https://github.com/liberation-data/fornax4j/issues/391)).
- A transcription model says whether it times its words
  ([#582](https://github.com/liberation-data/fornax4j/issues/582)): fornax-api's `Capability.WORD_TIMES`, listed as
  `"word_times"` in a Fornax4j Server's `GET /v1/models` `capabilities`, beside `transcription`, for Whisper's sets and
  any whisper.cpp file, and not for Qwen3-ASR's, which give text alone. `Fornax.models(Capability.WORD_TIMES)` finds
  them in-process or on a server alike, and Fornax4j Studio's `GET /api/models` and `GET /api/catalogue` carry it in
  their `capabilities`, so a client knows before a run whether to offer word times. A server from before it lists it
  for no model, so its absence means "no, or not known".
- A GGUF that is an encoder for another model to use, with no use of its own, is refused by fornax-api in-process
  and by a Fornax4j Server, where it was taken for a chat model: a text encoder that image and video models use
  (`general.architecture` `t5encoder`, such as UMT5-XXL), or a `clip` encoder (a projector, or an image model's text
  encoder) ([#590](https://github.com/liberation-data/fornax4j/issues/590)). In-process, opening or calling it throws
  a `ModelRefusedException`, and a Fornax4j Server answers a 400 on `model` (by path or reference, a `-m` or a load),
  saying what it is: "a text encoder that image and video models use (t5encoder), not a model to run on its own".
  `GgufHeader.encoderOnly` and `LocalModels.encoder` tell one by its header, by the architectures
  `GgufHeader.ENCODER_ARCHITECTURES` names, the one set Fornax4j Studio's chat listing asks too.
- A streamed chat reply now streams its tool calls as they are written, as OpenAI does: a call's index, id and name
  first, then its arguments in pieces, one call's pieces before the next call's, so that LangChain4j, Spring AI and
  OpenAI's Java SDK read them. They used to come whole at the end. fornax-api gives them as `TOOL_CALL` deltas, each
  with the call so far (`ChatDelta.call()`); a delta's text stays the answer's alone. A `switch` over
  `ChatDelta.Kind` with no `default` needs a `TOOL_CALL` case, and a record pattern on `ChatDelta` a fourth component
  ([#392](https://github.com/liberation-data/fornax4j/issues/392)).
- Tools with a `response_format` (fornax-api's `withResponseSchema`) now work together, as OpenAI's do: the schema is
  the answer's, so a required call is the reply, and under `tool_choice: "auto"` the model either calls a tool or
  answers to the schema. The schema used to win alone, and the tools were dropped without a word, a required call
  among them (a llama.cpp patch; [#603](https://github.com/liberation-data/fornax4j/issues/603)).

### Fornax4j Server

- A chat model can be loaded with the context it needs
  ([#525](https://github.com/liberation-data/fornax4j/issues/525)), not only the server's `--ctx`:
  `POST /v1/models/{id}/load` and `/pin` take an optional body, `{"context_length": N}`, and fornax-api has
  `Fornax.load(id, contextLength)` and `pin(id, contextLength)`, in-process and through a server alike. The KV cache
  for that size counts in what the load is held to. A size past the model's trained window is a 400
  `context_too_large` with `max_context_length` (`ContextLengthException`, whose `reason()` says which of the two
  400s it is, read by the server's code, the fields beside it optional:
  [#532](https://github.com/liberation-data/fornax4j/issues/532)); one for a model that takes none (an embedding
  model, a reranker, a model that isn't a language model) a 400 `context_length_unsupported`; one for a model loaded
  with another size, or asked for while a load with another is under way, a 409 `context_mismatch` with the size it
  has (`ContextMismatchException`), the model kept; and one that doesn't fit the `insufficient_memory` 409, which now
  has `budget_bytes` and the model's `max_context_length` too, as fornax-api's `NoRoomException.budgetBytes()` and
  `maxContextLength()`. `--engine jitllm` takes no size (`context_length_unsupported`): its KV cache can't be sized
  ahead of a load. A pin refused for the pin cap is still the `insufficient_memory` 409, now with `pin_cap_bytes`
  (`NoRoomException.pinCapBytes()`), which no other refusal has.
  `GET /v1/models/{id}/estimate?context_length=N` (up to 16 sizes) and `Fornax.estimate(id, sizes...)` say what each
  size would take (`memory_bytes`), the budget and what is free of it, and whether it fits, with the reason where it
  doesn't, worked out by the load's own sizing; and whether a pin of it would be let in (`pin_fits`, `pinFits()`), by
  the pin's own check, with the pin cap and what the other pinned models hold (`pin_cap_bytes`, `pinned_bytes`) and
  the reason where it wouldn't (`pin_reason`, `pinReason()`: those, or `pin_cap_exceeded`), as a size within the
  budget may be over the pin cap ([#539](https://github.com/liberation-data/fornax4j/issues/539)). A pin's size is
  saved in `pins.json` (`context_lengths`) and the model pinned again with it at start; a file without sizes pins at
  the default as before. `GET /health` says `"context_sizes": true`, as a server from before sizes, which drops a size
  and loads the model at its `--ctx`, doesn't; fornax-api asks it once for each server before a sized load, pin or
  estimate, and against a server that doesn't say it throws `UnsupportedByServerException` without sending anything.
  `Fornax.takesContextSizes(id)` asks the same, for an app to offer a size only where one is taken
  ([#533](https://github.com/liberation-data/fornax4j/issues/533)).
- `context_length` in `GET /v1/models` is now the context a language model has here, each slot's (what it was loaded
  with, or what a load without a size would give it), not the one it was trained for, which is now
  `max_context_length` ([#525](https://github.com/liberation-data/fornax4j/issues/525)). A client that read the
  trained window from `context_length` reads `max_context_length` instead. fornax-api's `ModelInfo` has both, as
  `contextLength` and `maxContextLength`, and the listing's `kind` too. A model is never loaded with more than its
  trained window: a `--ctx` (or context size setting) past it gives the window, as `--ctx 0` does.
- A llama.cpp chat model's KV cache now counts in what it takes of the memory budget on one slot too, for the default
  context as for a size asked for ([#525](https://github.com/liberation-data/fornax4j/issues/525)): it was counted
  only with `--parallel` above 1, so a model on one slot was held to its files alone, and more models were let in
  than the memory had room for. Fewer models now fit in the same budget, and a chat model's `size_bytes` and
  `resident_bytes` in `GET /v1/models` (`sizeBytes()` and `residentBytes()` in fornax-api) include its KV cache. To
  keep more models loaded, raise the budget (`--budget-gb`), or give them less context: a smaller `--ctx`, or a
  smaller `context_length` in a load or pin. Sizing it reads the model's header through the llama engine library, so a
  listing of chat models now loads that library on one slot too (it starts no GPU backend), unless
  `fornax.isolation=process` reads headers in its helper process.
- A client can find out how long an idle model stays loaded
  ([#542](https://github.com/liberation-data/fornax4j/issues/542)): Fornax4j Server's `GET /health` gains
  `idle_minutes`, its `--idle-minutes` (`null` for `--idle-minutes 0`, which never unloads a model for being idle), and
  fornax-api has `Fornax.idleTimeout(id)`, an `Optional<Duration>` (empty for never), and `reportsIdleTimeout(id)`,
  in-process (the pool's timeout, always reported) and through a server alike. On a server from before the field,
  `idleTimeout(id)` throws `UnsupportedByServerException` with the feature `idle_minutes`, as the context sizes do.
  fornax-api asks a server's `/health` once for both.
- `GET /health` gives the devices llama.cpp would run a model on as `devices`
  ([#611](https://github.com/liberation-data/fornax4j/issues/611)). `Devices.list()` (fornax-llama) names them without
  loading a model: each one's name, backend (Vulkan, Metal, HIP, CUDA, CPU), type (GPU, integrated GPU, CPU,
  accelerator), total and free memory, and, for Vulkan, its driver (such as `radv Mesa 26.2.8`), absent where it can't
  be told, never guessed; and a one-line `label()`. `fornax info`'s Backend line names them, such as "AMD Radeon 8060S
  Graphics (RADV STRIX_HALO) (Vulkan, radv Mesa 26.2.8, 70 GB)", where it said `unknown` unless a folder or jar name
  told it. With `fornax.isolation=process` they are listed in the helper process that reads headers.
- Fornax4j Server lists and serves Qwen3-ASR (`qwen3-asr-0.6b`, `qwen3-asr-1.7b`) on `/v1/audio/transcriptions`
  ([#553](https://github.com/liberation-data/fornax4j/issues/553)), as `kind: transcription` with
  `capabilities: ["transcription"]`, loaded, pinned and refused under `--load explicit` as any model is, and counted
  in the memory budget as its GGUF, its audio mmproj and an 8192-token KV cache. It gives text alone: `json` and
  `text` as Whisper's, and `verbose_json` without `segments` or `words` and with `language` null; `srt`, `vtt`,
  `timestamp_granularities`, `language` and `prompt` are a 400 that says why. fornax-api's `Transcriber` runs it too,
  in-process through fornax-llama's new `SpeechRecognitionProvider` or on a server, its `Transcription`'s language
  null and a language asked for refused. With only one of fornax-llama and fornax-whisper on the classpath, a model
  the other runs says which module to add, as before, rather than "no model here".

### Fornax4j Studio's backend

- Fornax4j Studio connected to a Fornax4j Server lists, loads, unloads and pins every kind of model the server
  serves, not only chat, vision and embedding models: its image (drawing or editing), song, speech, transcription,
  stems and rerank models too, each with its state, sizes, pin and the `capabilities` the server lists it with
  ([#558](https://github.com/liberation-data/fornax4j/issues/558)). Its speech, stems and rerank models are there for
  the server's other clients, and nothing runs on this computer instead. Its Get models lists the image, song, speech
  and transcription sets as the server has them, Qwen3-ASR's among them
  ([#553](https://github.com/liberation-data/fornax4j/issues/553)), and downloads one to the server through its
  download route, as a chat model, with its progress, cancel and refusals
  ([#560](https://github.com/liberation-data/fornax4j/issues/560)). A set of several files (an image model with its
  VAE and text encoder, ACE-Step with its LM) downloads as one, by its id. Video sets stay out until the server serves
  video; embedding, stems and rerank models are got by their Hugging Face reference, as before, an embedding model by
  a short name too (below).
- Fornax4j Studio runs images, songs and transcription on a Fornax4j Server
  ([fornax-studio#143](https://github.com/liberation-data/fornax-studio/issues/143)): in server placement
  `/api/placement` says `server` for `image`, `song` and `transcription` (video stays unsupported), and `/api/image`,
  `/api/song` and `/api/transcribe` run on the model the server serves through fornax-api's typed calls
  (`/v1/images/generations`, `/v1/images/edits` with reference images, `/v1/audio/songs`,
  `/v1/audio/transcriptions`), writing the result to Studio's outputs as a run on this computer does, with `ranOn`
  saying where. A run there streams no progress, and its `done` leaves out what the server doesn't say (an image's
  steps and guidance where the server chose them, a song's resolved request and score, a word's probability, and a
  transcription's word times where the server timed none); a model the server doesn't serve is a 409
  `model_not_served`, and its refusals (`insufficient_memory`, `model_not_loaded`) end the stream with an `error` in
  the server's words, as a chat's do.
- Fornax4j Studio can load and pin a model at a context size you choose, and weigh sizes before it does
  ([#531](https://github.com/liberation-data/fornax4j/issues/531), for
  [fornax-studio#103](https://github.com/liberation-data/fornax-studio/issues/103)): Studio's server takes an optional
  `contextLength` on `POST /api/models/load` and `/pin`, lists each language model's `contextLength` and
  `maxContextLength`, and answers `POST /api/models/estimate` with what each size would take and whether it fits; with
  a server, also whether a pin would, by the server's pin cap (`pinFits`, `pinReason`, `pinCapBytes`, `pinnedBytes`),
  and a pin refused for that cap is the `insufficient_memory` 409 with `pinCapBytes`. A prompt longer than the
  model's context ends a chat's stream with an `error` event coded `context_length_exceeded`, here or on a server, so
  Studio can offer a larger context.
- Fornax4j Studio's `/api/placement` gives `idleMinutes` where the server's `/health` says its idle timeout
  ([#542](https://github.com/liberation-data/fornax4j/issues/542)): how long an unpinned model stays loaded unused
  there, or null for a server that never unloads one, so that Studio's Load and Pin can say when a model unloads.
- Fornax4j Studio's `GET /api/models` gives each model a Fornax4j Server serves its `residentBytes`: what the model
  holds of the server's memory while loading or loaded, KV cache included
  ([#545](https://github.com/liberation-data/fornax4j/issues/545), for
  [fornax-studio#131](https://github.com/liberation-data/fornax-studio/issues/131)). It is 0 for a model that holds
  nothing, and for a server whose listing doesn't say.
- Fornax4j Studio's model lists say which chat models call tools
  ([#540](https://github.com/liberation-data/fornax4j/issues/540), for
  [fornax-studio#122](https://github.com/liberation-data/fornax-studio/issues/122)): each model in Studio's server's
  `GET /api/models` and each set in `GET /api/catalogue` has `capabilities`, its traits as a Fornax4j Server's
  `GET /v1/models` names them, `"tools"` for a chat model that calls tools (`"generic_tools"` too where Fornax4j calls
  them through its generic format). They come from where the website's Tools segment does: what the catalogue declares
  for its sets (`ModelCatalog.declared`), and for any other GGUF what llama.cpp reads from its chat template once it is
  downloaded; with a server, what the server lists. `LlamaModel.templateTraits(gguf)` gives that reading of a GGUF's
  template to a caller that lists models itself.
- Fornax4j Studio's lookup of a model added by reference says what the GGUF is
  ([#541](https://github.com/liberation-data/fornax4j/issues/541)), so Studio can sort an added embedding model under
  Embedding: `POST /api/models/lookup` gains `poolingType`, the GGUF's `<arch>.pooling_type` (`none`, `mean`, `cls`,
  `last` or `rank`; `null` when the header has none), and `kind`, what Fornax4j Server's `/v1/models` will say the
  model is once downloaded, worked out by the same code (`chat`, `embedding`, `rerank`, ...). Both are read from the
  start of the model's GGUF on the Hub (a range request of 256 KiB at most, up to its tokenizer's keys), not a
  download, and are `null` when that header can't be read.
- Fornax4j Studio, with a Fornax4j Server, takes an embedding model the server knows by a short name (`bge-m3`,
  `qwen3-embedding-0.6b`) by that name: Get models downloads it on the server as the server's own download route does
  ([#572](https://github.com/liberation-data/fornax4j/issues/572)), and the Add a model sheet's lookup answers as for
  its pinned Hugging Face reference, with its licence, kind and files, and the sheet gets that reference
  ([#598](https://github.com/liberation-data/fornax4j/issues/598)). Both took only a full Hugging Face reference
  before.
- Fornax4j Studio lists an embedding model a Fornax4j Server serves outside the catalogue by a readable title made of
  its id, the GGUF file's stem or else the repo's name without its owner and `-GGUF` (`bge-m3-q8_0` for
  `ggml-org/bge-m3-Q8_0-GGUF@9eba04c…:bge-m3-q8_0.gguf`), rather than by the whole id; a catalogue set keeps its title
  ([fornax-studio#107](https://github.com/liberation-data/fornax-studio/issues/107)).
- Fornax4j Studio leaves encoders for other models out
  ([#589](https://github.com/liberation-data/fornax4j/issues/589),
  [#590](https://github.com/liberation-data/fornax4j/issues/590),
  [#594](https://github.com/liberation-data/fornax4j/issues/594)): a GGUF whose header's architecture is encoder-only
  (`t5encoder`, as UMT5-XXL's that image and video models use, or `clip`) is left out of the cache's chat models, so
  Models offers no chat Load for it. `/api/models/lookup` refuses one with a 422, `reason` `ENCODER`, before anything
  downloads, an mmproj named alone by its tag included; and so a repo of several GGUFs that are all encoders, named
  without a tag (such as `city96/umt5-xxl-encoder-gguf`), worded for the repo ("holds text encoders that image and
  video models use (t5encoder), not models to run on their own"), where it asked for one of them to be named and
  refused it only once named, and a tag that matches several encoders, worded for the tag ("matches text encoders
  ..."). The header of the first of them (an mmproj skipped) decides, read unless the Hub's card gives a model's
  architecture for a repo named without a tag; a repo whose first model isn't an encoder, or whose header can't be
  read, is still asked to name one.
- Fornax4j Studio's `/api/health` says what its backend was built from: `fornaxCommit`, and `engines`, each engine's
  upstream release or commit with how many Fornax4j patches it carries (such as `llama.cpp` "22b9912 + 19 Fornax4j
  patches"), recorded when the jar is built, so the About window no longer shows them as unknown. A home made before
  the rename, `~/.kiln-studio`, is moved to `~/.fornax-studio` once, when that doesn't exist yet; if it can't be
  moved, the old one is kept and a warning says why
  ([fornax-studio#163](https://github.com/liberation-data/fornax-studio/issues/163)).
- Fornax4j Studio's server started with a malformed setting says which in one line, naming the setting as it was
  given (the system property or the environment variable) and its value, and exits with status 1 before it starts
  anything, where it printed a stack trace ([#571](https://github.com/liberation-data/fornax4j/issues/571)): a port
  that isn't one from 0 to 65535, a budget that isn't a number of GB above 0 (`NaN`, 0, a negative or an infinite one
  got through before), an idle or shutdown time that isn't a whole number, 0 or more, and a `FORNAX_STUDIO_PARENT_PID`
  that isn't a process id, where it printed a `NumberFormatException` stack trace (unset or blank is still no parent;
  [#568](https://github.com/liberation-data/fornax4j/issues/568)). A `FORNAX_STUDIO_STUB` kind that no stub answers,
  such as `embedding`, is refused too, naming the kinds it takes, where it was accepted and did nothing
  ([fornax-studio#108](https://github.com/liberation-data/fornax-studio/issues/108)).

### Engines

- Images are now reproducible run to run: the same request and seed draw the same picture, in-process and on a
  server, whatever else the machine is doing ([#574](https://github.com/liberation-data/fornax4j/issues/574)).
  stable-diffusion.cpp chose flash attention by timing it against plain attention as each model loaded, and where the
  two timed close (on Metal, within 5%) the machine's load decided, so a draw came out one of two slightly different
  pictures. Flash attention is now on unless the model's options set `flash_attn_mode` (or the older `flash_attn` or
  `diffusion_flash_attn`): `"auto"` there restores the timing. Measured the same speed on Metal and Vulkan, with less
  memory where the timing had chosen plain attention.
- A missing model's error names `fornax pull <name>` when the model is in the catalogue
  ([#543](https://github.com/liberation-data/fornax4j/issues/543)): `HfCache.require`'s failure ("fetch it with: …"),
  and so `LlamaModel.Weights`, `TtsModel.Weights`, `WhisperModel.Weights`, `WhisperModel.VadWeights`,
  `DemucsModel.Weights` and `VisionWeights` when a file is missing, and their `downloadCommand()`, say
  `fornax pull qwen3-4b` for a file a catalogue model pulls, at the commit the catalogue pins it to. Any other file
  still gets the `hf download` command, as does a catalogue file whose part is on disk as another copy (another
  repo's, or one in a model folder), which a pull would take instead of downloading the file.
  `HfCache.fetchCommand(...)` builds that hint, and `ModelCatalog.pulling(files)` names the catalogue model that pulls
  the files; `HfCache.downloadCommand(...)` still gives the `hf download` command, for any file.
- fornax-core's `EngineFailure.typed` turns an engine's failure into the exception the providers throw for it: a
  prompt longer than the context as `ContextFullException`, the request's other faults as `IllegalArgumentException`,
  the engine's failure kept as the cause. It is public for code that runs an engine's model directly, such as Fornax4j
  Studio's server, which gets the raw `IllegalStateException` from `LlamaModel`
  ([#538](https://github.com/liberation-data/fornax4j/issues/538)).
- `DiffusionModel.generateVideo(request, onStep)` and `generateVideoAsync(request, onStep)` tell a run's own sink its
  sampling steps, as well as the process-wide one, so two models generating at once each tell their own caller
  ([#554](https://github.com/liberation-data/fornax4j/issues/554)).

### Docs

- **The docs as Markdown, pinned to each release.** Every release attaches `fornax4j-docs-<version>.zip`: the
  website's docs pages as plain Markdown, at paths that mirror fornax4j.org's (`docs/guides/cli.md` is
  `https://fornax4j.org/docs/guides/cli/`), with components flattened to text and links absolute, and an `index.md`
  and an `index.json` (format 1) listing every page's path, title and URL. Its sha256 is in `SHA256SUMS` and in
  `fornax4j-docs-<version>.zip.sha256`. The format is stable, documented in `RELEASING.md`, and any change to it is
  called out here. fornax4j.org serves the same pages as `/llms.txt` and `/llms-full.txt`
  ([#617](https://github.com/liberation-data/fornax4j/issues/617)).
- The README, the site's guides, the hello-fornax sample and the examples' usage text fetch a catalogue model with
  `fornax pull <name>` (pinned to the commit the catalogue tested), not `hf download`
  ([#543](https://github.com/liberation-data/fornax4j/issues/543)). `hf download` stays only for files the catalogue
  doesn't hold (the embedders and rerankers, all-MiniLM-L6-v2, HTDemucs, Real-ESRGAN, LoRAs and OCRia-1's prompt), as
  the fallback; both use the same Hugging Face cache.
- The docs now say plainly that Fornax4j's native and GPU memory isn't garbage-collected: a model that is never closed
  holds its weights until the JVM exits, so close it, use try-with-resources, or let a `ModelPool` own it
  ([#615](https://github.com/liberation-data/fornax4j/issues/615)).

### Fixes

- A chat model's KV cache is counted as llama.cpp loads it, each slot's context rounded up to a multiple of 256 tokens
  ([#525](https://github.com/liberation-data/fornax4j/issues/525)): a `--ctx` with `--parallel` that isn't one was held
  to up to 255 tokens a slot less than it takes. A load's new `context_length` is counted the same way.
- A Fornax4j Server request that read a model's load progress just as that load ended (`GET /v1/models` beside a load)
  could lose its connection without an answer ([#525](https://github.com/liberation-data/fornax4j/issues/525)): the
  progress's memory, freed as the request read it, left the request's thread interrupted, and its reply's write then
  failed. A read and the free no longer overlap.
- Fornax4j Server keeps the models named by `org/name:TAG` reference that a client added (a reranker, a stems model,
  any GGUF downloaded with `POST /v1/models/{id}/download`, or loaded or pinned by its route) in its data directory,
  as `requested.json` beside `pins.json`, and serves them again after a restart: listed as `not_loaded` and loadable,
  without `--allow-downloads` and with `--load explicit` too. One whose files are gone from the cache at start is
  dropped and not listed. Before, such a model left `/v1/models` at the next start
  ([#552](https://github.com/liberation-data/fornax4j/issues/552)).
- `Fornax.download` against a server keeps following the download through a passing fault: a poll of its progress
  that fails because the server was lost for a moment, or a proxy answered 502, 503 or 504, is asked again, waiting
  longer each time, up to four times in a row (some 15 seconds), before the download's result fails as that poll
  did. One such poll failed the result while the server's download went on
  ([#466](https://github.com/liberation-data/fornax4j/issues/466)).
- A song request too long for its set's language model now says the limit it ran into: the `context_length_exceeded`
  400 (and the `ContextFullException` in-process) names the LM's context in tokens (8192 for ACE-Step's lyric LM,
  24,576 for YuE2's), what shares it (the plan or score the LM writes, and the song's audio codes or frames a second,
  counted for the song's length), and what to shorten. The server passes the message on as the provider gives it, so
  a client of the server reads what an in-process caller does. `GET /v1/models` still gives song sets no
  `context_length` or `max_context_length`, now on purpose and documented: their context is the engine's, which no
  load changes and a client can't count lyrics against. `AceStepModel.LM_CONTEXT` and `Yue2Model.LM_CONTEXT` name the
  contexts ([#557](https://github.com/liberation-data/fornax4j/issues/557)).
- A YuE2 song request whose style and lyrics leave the language model no room for a stage's tokens is refused as too
  long for the context, the `context_length_exceeded` 400 (`ContextFullException` in-process), naming the limit as
  other song requests too long for it do; it failed as a 500, `pipeline_generate failed`, when yue2.cpp's own check
  found it before it ran ([#586](https://github.com/liberation-data/fornax4j/issues/586)).
- Fornax4j Studio: with a Fornax4j Server whose health doesn't say it takes context sizes (0.3.8 and older), Load
  and Pin no longer offer sizes the server refuses; they load and pin at its default
  ([fornax-studio#177](https://github.com/liberation-data/fornax-studio/issues/177)).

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
