---
title: API overview
description: The public classes of each Fornax4j module, what they're for, and how to build the Javadoc.
---

Fornax4j's public API is small: one model class per engine, plus a few shared helpers. This page lists it by module.
For every method and parameter, build the Javadoc from a clone:

```sh
./gradlew javadoc        # one site per module, in <module>/build/docs/javadoc/index.html
```

All packages are under `org.liberationdata.fornax`. Every model class is `AutoCloseable` (its weights are freed on
`close()`, which is idempotent, and not before: the garbage collector doesn't free them, see
[Native memory isn't garbage-collected](/docs/guides/model-pool/#native-memory-isnt-garbage-collected)).
A model can be called from any thread, one call at a time; the `...Async` methods run
on its own thread. See [Threading](/docs/guides/threading/).

## fornax-core

Package `org.liberationdata.fornax`. The engine modules depend on it.

| Type | |
|---|---|
| `HfCache` | finds files in the Hugging Face cache: `root()`, `home()`, `find(repo, path)`, `require(repo, path)`, `requireAny(repo, path, ...)`, `downloadCommand(repo, path...)`, `fetchCommand(repo, path...)` (`fornax pull <name>` for a catalogue model's files, else `hf download`), and by a file's `ModelSet.Source` (at its commit, or the branch it names) `find(source)`, `require(source)`, `downloadCommand(source...)`, `fetchCommand(source...)`, and the cache's contents: `repos(root)`, `files(root, repo)` |
| `hub.FornaxHub` | pulls, finds, reports and evicts model sets: `standard()`, `builder()`, `pull(set, listener)`, `pullAsync`, `plan`, `checkDisk(plan)` (refuses a plan the disk hasn't room for, before a background pull starts), `discardPartial(set)` (deletes the partial files interrupted downloads of a set left, but not a part another pull is downloading), `status`, `find`, `require`, `evict`, `planEviction`, `fetch(reference, listener)`, `isReference`. See [Downloading models](/docs/guides/models/) |
| `hub.ModelRef` | a model reference, `owner/repo[@revision][:tag]`: `parse`, `tryParse`, `pick`, `onBranch` (a branch or tag, not a commit). See [By reference](/docs/guides/models/#by-reference) |
| `hub.ModelReferences` | what an engine's constructor does with a path or reference: `locate(model, engine)`, `path(model, engine)` for one file, `set(name, engine, runs)` for a catalogue set, `check(model, engine)` (its refusals, before any request), `isPath`, `file` |
| `hub.ModelSet` | a model as a set of files by role: `id`, `kind`, `title`, `engine`, `parts`, `license`, `gated`, `aliases`; `Part` (role and sources), `Source` (repo, file, revision) |
| `hub.ModelCatalog` | the models Fornax4j's examples, CLI and Studio use: `all()`, `of(kind)`, `byName`, `require`, `pulling(files)` (the set `fornax pull` fetches files with), `thinksTooLong(id)` (Qwen3.5 and OCRia-1, whose thinking the CLI and Studio turn off by default), `declared(set)` (what one of its sets can do, known before a download: a chat model's tools and thinking, OCR, translation), `withoutTraits(set)` (template traits a set's model hasn't got: Qwen3 4B Instruct 2507 doesn't think) |
| `hub.ModelFolders` | folders searched after the cache (a ComfyUI `models/`): `configured()`, `find(part)` |
| `hub.PullProgress`, `PullTask`, `PullPlan`, `ModelStatus`, `Eviction`, `EvictionPlan`, `HubException`, `HubToken` | a pull's progress, a background pull, its sizes, what is on disk, what eviction did or would do, failures by reason, and where the token comes from |
| `ModelPool` | keeps models loaded within a memory budget: `acquire(key, sizeBytes, loader)` returns a `Lease` (`Admission.STRICT` or `EXISTING` for an explicit load, or a loaded model only); `pin`, `unpin`, `unload`, `unloadAll` (`unloadAll(true)` for pinned ones too), `acquire` and `pin` with a `variant` (what the model is loaded as, such as its context; with `mustMatch`, a model loaded or loading as another throws `VariantMismatchException`, whose `held()` says which, and is kept as it is), `room(key, neededBytes)` (a `Room`: the budget, what is free of it, and whether a strict load of that size would be let in now, the model under `key` counted as unloaded; and the pin cap, what the other pinned models hold of it, `inPinCap` and `pinFits()`, whether a pin would be, the model's own pin counted as free), `entries` (each with the `variant` its owner loaded it as: a language model's context), `loadedBytes`, `sizeOf(Path...)`, `defaultFloorBytes()`; `close()` waits for the loads and calls under way, however long, while `close(Duration)` waits at most that long and gives back the models still loading or in use then (as `Entry`s), unloading them once they end. Throws `NoRoomException` (what is needed, free and held) and `NotLoadedException`. See [ModelPool and memory](/docs/guides/model-pool/) |
| `ModelPool.Lease<M>` | a borrowed model: `model()`; `close()` gives it back |
| `ModelPool.Entry` | a snapshot of one pooled model: `key`, `sizeBytes`, `loaded`, `inUse`, `lastUsed`, `loading` (its loader running), `loadFraction` (0 to 1 where the engine reports how far its load has got, else NaN), `pinned` (kept loaded by `pin`) and `variant` (what its owner loaded it as, or is loading it as: a language model's context; null for none) |
| `LocalModels` | models by name for a use (a `Capability`: chat, embeddings, rerank, image, speech, transcription, stems, song; a GGUF's header says which of chat, embeddings and rerank it is, by its pooling type, and whether it is a stems.cpp model, by its `stems.model` key; a reranker is for reranking alone, and a stems model for stem separation alone; a GGUF whose architecture is an encoder for another model, `t5encoder` or `clip`, is for nothing and refused, as `encoder(header)` says it, and `encoders(header)` of several), found with a `FornaxHub` and leased from a `ModelPool`: `find(name, use, fetch)` (a `Found`: key, id, files by role, catalogue set), `lease(found, extraBytes, slots, loader)` (or with an `Admission`), `findDownloaded(name, use)` and `downloaded(name, use)` (only from what is on disk, never fetched: what an explicit load or pin takes), `onDiskWithFiles(name, use)` (as `findDownloaded` finds it, but empty rather than refused, and not kept: for a listing), `pin(found, extraBytes, slots, loader)`, `sizeBytes(found, extraBytes)` (what a lease or pin claims of the budget: `diskBytes(found)`, its files, and what it takes besides), `use(name)`, `canonical`, `onDisk`, `gguf(name, use)` (a model's GGUF if it is on disk, nothing fetched), `traits` (a model's traits for a use, a chat model's template's among them, or for a catalogue chat model those the catalogue declares, as `declares(use, set)` says), `template`, `stamp`, `downloadable(name)` (the set a download of a name fetches, by `fornax pull`'s rules: never a path or a URL), `requested(name)` (serves a model downloaded when asked, as if started with it), `embeddingFile(name)` (the downloaded file of an embedding model known by name: in the Hugging Face cache (at its pinned commit, or the blob of its sha256, where pinned; else any snapshot), then by file name in the model folders). What the server and the engine modules' local providers share; you won't usually call it |
| `UnknownModelException` | what `LocalModels.find` throws for a name that names nothing here (an `IllegalArgumentException`, as a bad request about a model that is there is); a fornax-api `UnknownModelException` |
| `InProcessProvider` | the engine-free part of an engine module's provider for `Fornax.open()`: models by name through its `LocalRuntime`, shared by the providers of one `Fornax` and kept in its shared state, calls cut off by `close()`, `manage(id, action)` through the runtime's `manage`, `models()` with each model's state, resident bytes and pin from the pool, and its sizes (`LocalRuntime.sizes`), and `slots(found)` and `extraBytes(found)` for an engine whose models take several calls at once or more memory than their files, and `takesContextSize(found)`, `load(found, context)`, `extraBytes(found, context)` and `contextLength(found, size)` for one that loads a language model with a context of the caller's choosing (its KV cache for that size counted in what the load is held to), `estimate(id, sizes)` through the runtime's `estimate`, and `templateTraits(gguf)` for a language engine that reads what a chat model's template can do (`TOOLS`, `GENERIC_TOOLS`, `THINKING`), with `readsTemplates()` true, without which it isn't asked and a catalogue chat model has only its kind's traits; made with `engines` (`engines()` gives them back), it runs only those catalogue engines' sets (as fornax-acestep's and fornax-yue2's song providers each run their own), and made with `files` false too, no model named by reference or path (as fornax-llama's Qwen3-ASR provider leaves those to fornax-whisper's). For engine modules; you won't usually call it |
| `LocalRuntime` | what the in-process providers of one `Fornax` (or one server) share, made from one `Settings` (hub, budget, pin cap (half the budget unless given), idle timeout, context size, `parallel`, the models it starts with, downloads, `loading` (`Loading.ON_REQUEST`, or `EXPLICIT`: a call loads nothing, and one for a model not loaded throws `NotLoadedException`), embedding models known by name (`EMBEDDINGS`, with `EMBEDDING_SHA256` for the files pinned to a commit), wording, pull listener, log): one `ModelPool`, one `LocalModels`, the threads async calls run on, and `warm()`, which loads the models it starts with through the providers, `load(found)` and `pin(found)`, an explicit load or pin through them, which unloads nothing to make room, `manage(name, action, contextSize, check)`, what a server's model routes and fornax-api's `Fornax.load`, `unload`, `pin` and `unpin` in-process both do (a model on disk, through `load` or `pin`, or to the pool's `unload` or `unpin`), `info(...)`, a model as fornax-api lists it (state, resident bytes, pin) from the pool, with its `sizes(name, use)` (a `Sizes`: what loading it claims of the budget, as its provider sizes a lease (`Leases.sizeBytes`; a catalogue set's, the provider for its engine, as a load goes), and its files' bytes; `Sizes.UNKNOWN`, -1 each, for a model not wholly on disk or that can't be sized without a load), and `forCall(name, use)` and `callAdmission()`, how a provider's call finds and leases its model as `loading` allows, `context(found, size)` (the context a load gives it: the size asked, else a saved pin's, else `Settings`' context size, never past its trained window; `defaultContext(found)` the last of these), `contexts(name, use)` (its `contextLength` and `maxContextLength`, as listed) and `estimate(name, sizes, check)` (what each size would take, as `Fornax.estimate` says it), and `savedPins(predicate, contextSizes)` and `pinsOnCall(found)`, the models its host keeps pinned (Fornax4j Server's saved pins), which a call with `Loading.ON_REQUEST` pins before it leases them, and `download(name)`, `downloadId(name)` and `downloads()`, a model downloaded to the cache in the background when asked (Fornax4j Server's download route and fornax-api's `Fornax.download` in-process), served after, as `requested(id)` serves a model on disk, telling the listener given to `onRequested(listener)` (Fornax4j Server's, which keeps one named by reference for its next start). `Fornax.open()`'s has `Settings.defaults()`: this machine's budget (`Budget.of`), idle models unloaded after 15 minutes, as the server's, an 8192-token context, one slot, downloads on first use. Internal plumbing for Fornax4j's own modules |
| `Downloads` | models downloaded in the background, each a `FornaxHub` pull: `start(set, hub)` (one download per set, joined by a second; at most `atOnce` running, the rest waiting; the free disk checked first), `active(id)`, `status(id)` and `statuses()` (each a `Status`: bytes so far and of all it needs, `progress()`, and why it failed, kept until the set's next download), `cancel(id, discardPartial)`, `code(failure)` (a failure's code, as the server and fornax-api name it), `error(failure)` (its code and message as a `ModelInfo.DownloadError`), `close()`. Internal plumbing for Fornax4j Server and the in-process providers |
| `ModelRefusedException` | what an in-process provider's call throws when the lookup refuses the model for it (another kind, a file that isn't a GGUF): an `IllegalArgumentException`, as a fault in the rest of the request is, but one a caller can tell apart, as a server's 400 on `model`; a fornax-api `ModelRefusedException` |
| `internal.JsonChat`, `internal.Stopper`, `internal.LoadListener` | how Fornax4j Server runs chat (the request and the engine's whole reply as JSON, with tool calls and reasoning), embeddings and reranking (`rerank`, a `Ranking`: the scores and the tokens counted) on a language engine's provider, stops one request, and hears that the request loads its model. Internal plumbing between Fornax4j's own modules, not API: chat through `Chat`, embed through `Embedder` |
| `ContextFullException` | what a song model's call (`AceStepModel`, `Yue2Model`) throws when the prompt and lyrics, or the song written from them, don't fit its language model's context, and fornax-llama's in-process chat for a conversation longer than its model's: an `IllegalArgumentException`, the request's fault, that a caller can tell apart. Fornax4j Server answers it with a 400, `context_length_exceeded`. It is fornax-api's `ContextFullException`, so a caller of fornax-api catches that one |
| `EngineFailure` | an engine's failure by its `(rc=N)` code: `byRequest(e)` (the request's fault: a prompt past the context, a bad schema, bad input), `withoutCode(e)`, and `typed(e)`, the exception the providers throw for one: `ContextFullException` for a prompt past the context, else `IllegalArgumentException`, the engine's failure its cause; for code that runs an engine's model directly, such as Fornax4j Studio's server. The server answers those with a 400 |
| `MemoryCheck` | asked before a model is loaded, whether it fits in free memory: `languageModel`, `files`, `most()`. What can't fit throws `NotEnoughMemoryException`, or its `ModelTooLargeException` when the machine can't hold it; what may not fit is a notice, as is more than is free on a Mac. Only the `fornax` commands ask it. See [When a model may not fit](/docs/guides/cli/#when-a-model-may-not-fit) |
| `Budget` | a model pool's budget and where it came from (`Source.SET`, `MACHINE`, `DEFAULT`), with a `reason` to show: `set(bytes)`, or `ofThisMachine()` / `of(memoryReader)`, the machine's memory (or its container's limit, `MemoryReader.allowed()`) less the pool's floor within what its GPUs may hold ([the default budget](/docs/guides/model-pool/#the-default-budget)); `describe()` as a log says it and `json()` as `/health` does. Fornax4j Server's, Studio's and `Fornax.open()`'s default |
| `MemoryReader` | what memory the machine has and its GPUs use, read by a reader picked for its OS and GPU at start: `thisMachine()`, `installed()`, `allowed()` (that, held to a container's limit: what a default budget and floor are worked out from), `gpus()` (amdgpu's counters, each card's), `gpuShare()` (what the GPUs may hold in all: an APU's VRAM and GTT, cards' own memory, a Mac's Metal share; empty where not read). `linux(root)` reads a copy of `/proc` and `/sys` under `root` |
| `MemoryReader.GpuCounters` | one GPU's counters, in bytes, each null where its driver doesn't give it: `card`, `vramUsed`, `vramTotal`, `gttUsed`, `gttTotal` |
| `Audio` | stereo float PCM in [-1, 1]: `left`, `right`, `sampleRate`, `seconds()`, `writeWav(File)` (16-bit), `readWav(File)`, `ofMono`, `mono()`, `resample(rate)`, `section(start, seconds)`, `splitAtPauses(maxSeconds)` (pieces cut where it's quietest, for a model with a fixed context) |
| `NativeLibrary` | finds and binds a native library, and sets the engines' tunables before the first one loads. You won't usually call it |
| `ModelThread` | what each model uses to run its calls one at a time, on the caller's thread or its own, and to cancel and close them. You won't usually call it |
| `SingleModelEngine` | binds any native library that follows `native/fornax_engine.h` (ACE-Step, YuE2, Demucs) by its prefix: `open(library, prefix, configJson, threadName[, contextFull])` (`contextFull`, the engine's code for a prompt longer than its language model's context, which a run throws as a `ContextFullException`), `info()`, `run`, `runAsync`, `cancel()`, `close()`; `Output` (`json`, `planes`, `sampleRate`, `audio(first)`). For engine bindings |
| `Call` | one call into an engine: its stop flag and the first exception a callback threw. For engine bindings |
| `StreamOverflowException` | what a streaming subscriber gets when it falls a whole buffer behind, and the generation stops |
| `Vectors` | search over embeddings in memory: `topK(query, vectors, k)` (by cosine), `cosine`, `dot`, `normalize`, `rank(scores)`. See [Embeddings and reranking](/docs/guides/embeddings/) |
| `Scored` | an item's `index` and `score`; `BEST_FIRST` |
| `http.EventStream`, `http.Loopback` | the server-sent-events writer (with its keep-alives) and the Host check that fornax-server and fornax-studio-server share. For those servers, not for applications: they may change in any release |

The catalogue's ids, each with its kind and the other names `ModelCatalog.byName` takes (written from the catalogue by
`./gradlew syncCatalog`; sizes, memory and licenses are on the [Models page](/docs/models/)):

<!-- catalogue:ids -->

| Id | Kind | Also |
|---|---|---|
| `qwen3-0.6b` | `CHAT` |  |
| `qwen3-4b` | `CHAT` |  |
| `gpt-oss-20b` | `CHAT` |  |
| `qwen3-coder-30b` | `CHAT` |  |
| `hy-mt3-1.8b` | `CHAT` |  |
| `hy-mt3-7b` | `CHAT` |  |
| `deepseek-r1-8b` | `CHAT` |  |
| `deepseek-r1-14b` | `CHAT` |  |
| `deepseek-r1-32b` | `CHAT` |  |
| `gpt-oss-120b` | `CHAT` |  |
| `qwen3-vl-4b` | `VISION` | `vision:qwen3-vl-4b` |
| `paddleocr-vl` | `VISION` | `vision:paddleocr-vl` |
| `glm-ocr` | `VISION` | `vision:glm-ocr` |
| `lightonocr-2-1b` | `VISION` | `vision:lightonocr-2-1b` |
| `medgemma-4b` | `VISION` | `vision:medgemma-4b` |
| `ocria-1` | `VISION` | `vision:ocria-1` |
| `qwen3.5-4b` | `VISION` | `vision:qwen3.5-4b` |
| `qwen3.5-9b` | `VISION` | `vision:qwen3.5-9b` |
| `gemma4-e4b` | `VISION` | `vision:gemma4-e4b` |
| `gemma4-26b` | `VISION` | `vision:gemma4-26b` |
| `qwen3.8-27b` | `VISION` | `vision:qwen3.8-27b` |
| `inkling-2-mini` | `VISION` | `vision:inkling-2-mini` |
| `qwen3-embedding-0.6b` | `EMBEDDING` |  |
| `bge-m3` | `EMBEDDING` |  |
| `kokoro` | `SPEECH` |  |
| `zonos3-mini` | `SPEECH` |  |
| `voxcpm2` | `SPEECH` |  |
| `lfm3-audio` | `SPEECH` |  |
| `whisper-large-v3-turbo` | `TRANSCRIPTION` | `transcription:whisper-large-v3-turbo` |
| `whisper-base.en` | `TRANSCRIPTION` | `transcription:whisper-base.en` |
| `qwen3-asr-0.6b` | `TRANSCRIPTION` | `transcription:qwen3-asr-0.6b` |
| `qwen3-asr-1.7b` | `TRANSCRIPTION` | `transcription:qwen3-asr-1.7b` |
| `lfm3-audio-asr` | `TRANSCRIPTION` | `transcription:lfm3-audio` |
| `flux2-klein` | `IMAGE` | `image:flux2-klein` |
| `qwen-image` | `IMAGE` | `image:qwen-image-2512` |
| `qwen-image-edit` | `IMAGE` | `image:qwen-image-edit` |
| `z-image-turbo` | `IMAGE` | `image:z-image-turbo` |
| `ernie-image-turbo` | `IMAGE` | `image:ernie-image-turbo` |
| `ace-step-turbo` | `SONG` | `song:acestep-turbo` |
| `ace-step` | `SONG` | `song:acestep-turbo-lm4b` |
| `ace-step-xl-turbo` | `SONG` | `song:acestep-xl-turbo` |
| `ace-step-xl` | `SONG` |  |
| `yue2` | `SONG` | `song:yue2-3b` |
| `ltx-2.5-distilled` | `VIDEO` | `video:ltx-2.5-distilled` |
| `ltx-2.5-dev` | `VIDEO` | `video:ltx-2.5-dev` |
| `grounding-dino-tiny` | `DETECTION` |  |
| `sam2.1-tiny` | `SEGMENTATION` |  |
| `sam2.1-small` | `SEGMENTATION` |  |
| `silero-vad` | `VAD` |  |

<!-- /catalogue:ids -->

## fornax-llama

Package `org.liberationdata.fornax.llama`. See [Language models](/docs/guides/language-models/).

| Type | |
|---|---|
| `LlamaModel` | a GGUF language model: `new LlamaModel(gguf)` or `(gguf, gpuLayers, contextSize)`; `(gguf, gpuLayers, contextSize, slots)` runs that many requests at once (see [slots](/docs/guides/language-models/#many-requests-at-once-slots)) |
| `chat(messages, options[, onPiece])` | a chat reply, optionally streamed; returns a `Result` |
| `chatJson(requestJson, onContent)` | an OpenAI-format request and reply, with tool calls and `json_schema`; with `"logprobs": true` (and `"top_logprobs"`, 0 to 20) the reply's `"logprobs"` lists the content's tokens as OpenAI's `logprobs.content`, and `onContent` gets each piece's just before it, after a `\u0003` |
| `complete(prompt, options, onPiece)` | raw completion of a prompt you've formatted |
| `cancel()` | stops the call in progress (every one, with slots), from any thread |
| `chatAsync(messages, options[, subscriber])`, `chatStream(messages, options)` | `chat` on the model's own thread: a `CompletableFuture<Result>`, optionally streaming to a `Flow.Subscriber`; or a cold `Flow.Publisher<String>` |
| `chatJsonAsync(requestJson[, images[, audio][, subscriber]])`, `extractAsync(...)`, `completeAsync(prompt, images, options)` | the same for `chatJson`, `extract` and `complete` |
| `streamOn(executor, bufferSize)` | where streamed pieces are delivered and how far a subscriber may fall behind (default: virtual threads, 1024) |
| `new LlamaModel(Weights)`, `(gguf, mmproj)` | a vision language model with its mmproj; see [Vision](/docs/guides/vision/). `supportsVision()` |
| `extract(messages, jsonSchema, options)` | a reply constrained to a JSON schema, as JSON text; messages may carry images |
| `chatJson(requestJson, images, onContent)`, `complete(prompt, images, options, onPiece)` | `chatJson` and `complete` with images; `mediaMarker()` |
| `chatJson(requestJson, images, audio, onContent)` | `chatJson` with audio too (`{"type": "audio", "index": i}` or `input_audio` parts), for a model whose mmproj has an audio encoder; `supportsAudio()`, `audioSampleRate()`. See [Speech to text](/docs/guides/speech-to-text/#qwen3-asr-through-llamacpp) |
| `new LlamaModel(Weights, Mode)`, `(gguf, Mode)`, `(Weights or gguf, gpuLayers, contextSize, Mode)` | a model loaded for `Mode.CHAT`, `EMBED` or `RERANK`; `mode()`. See [Embeddings and reranking](/docs/guides/embeddings/) |
| `embed(texts[, embedOptions])`, `embed(text)`, `embedAsync(texts, embedOptions)` | embeddings (`float[][]`, L2-normalised by default); `embeddingSize()`. `embeddings(texts, embedOptions)`: the vectors with the tokens they took (`Embeddings`) |
| `rerank(query, documents)`, `rerankAsync(query, documents)` | the documents' relevance scores, best first, as `List<Scored>`. `reranking(query, documents)`: the scores with the tokens the query and document pairs took (`Reranking`) |
| `LlamaModel.templateTraits(gguf)` | what a GGUF's chat template can do beyond chat, read from its header without loading it (`TOOLS`, with `GENERIC_TOOLS` for a template with no tool-call format, and `THINKING`; none for one that can't be read): what a server's `/v1/models` and `Fornax.models()` add to a chat model outside the catalogue, for a caller listing GGUFs itself, as Fornax4j Studio's server does |
| `LlamaModel.EmbedOptions` | `prefix`, `normalize`; `DEFAULT`, `query(task)` (Qwen3-Embedding's instruction format), `gemmaQuery(task)` and `gemmaDocument()` (EmbeddingGemma's prefixes), `withPrefix`, `withNormalize` |
| `LlamaModel.Message` | `role`, `content`, `images` and `audio`; `system(...)`, `user(...)`, `user(text, images...)`, `user(text, audio...)`, `assistant(...)` |
| `LlamaModel.Image` | packed RGB: `of(BufferedImage)`, `read(Path)`, `decode(bytes)` |
| `LlamaModel.Weights` | the models Fornax4j knows by name: `QWEN3_4B`, `QWEN3_VL_4B`, `PADDLEOCR_VL`, `GLM_OCR`, `LIGHTONOCR_2_1B`, `MEDGEMMA_4B`, `OCRIA_1`, `QWEN3_5_4B`, `QWEN3_5_9B`, `GEMMA4_E4B`, `GEMMA4_26B`, `QWEN3_8_27B`, `INKLING_2_MINI`, `GPT_OSS_20B`, `QWEN3_CODER_30B`, `DEEPSEEK_R1_8B`, `DEEPSEEK_R1_14B`, `DEEPSEEK_R1_32B`, `GPT_OSS_120B`, `HY_MT3_1_8B`, `HY_MT3_7B`, `QWEN3_EMBEDDING_0_6B`, `EMBEDDINGGEMMA_2`, `BGE_M3`, `QWEN3_RERANKER_0_6B`, `QWEN3_RERANKER_4B`, `QWEN3_ASR_0_6B`, `QWEN3_ASR_1_7B`, `LFM3_AUDIO`; `named(...)`, `vision()`, `audio()`, `recogniser()` (how `SpeechRecognition` asks it), `model()`, `mmproj()`, `downloaded()`, `downloadCommand()`; `revision` and `sha256`, the commit and model-file hash for weights pinned to a commit (`BGE_M3`), else null |
| `Json` | just enough JSON to read `chatJson` replies: `parse`, `get(doc, path...)`, `quote` |
| `LlamaModel.Options` | `maxTokens`, `temperature`, `topP`, `minP`, `seed`, `thinking`, `reasoningEffort`; `DEFAULT`, `withSeed`, `withMaxTokens`, `withTemperature`, `withThinking`, `withReasoningEffort` |
| `LlamaModel.Result` | `text` (the answer alone), `promptTokens`, `generatedTokens`, `reasoning` (the model's reasoning, apart from the answer; empty when none) |
| `SpeechRecognition` | speech to text with Qwen3-ASR or LFM3-Audio, as `fornax transcribe` and Fornax4j Studio run it: `transcribe(model, audio, listener)` (asked as Qwen3-ASR is), `transcribe(model, recogniser, audio, language, listener)`, `transcribe(pieces, hear, listener)`, `pieces(audio, sampleRate)`, `tooShort(audio)`, `cutShort(result)`, `languageIds()`, and its settings `ASK`, `OPTIONS`, `CONTEXT`, `PIECE_SECONDS`, `MIN_SECONDS`. See [Speech to text](/docs/guides/speech-to-text/#qwen3-asr-through-llamacpp) |
| `SpeechRecognition.Recogniser` | how a model is asked for a piece's transcript, a property of its weights (`LlamaModel.Weights.recogniser()`): `DEFAULT` (`ASK` after the audio, Qwen3-ASR's) or `LFM3` (system turn "Perform ASR.", the audio alone, after 0.5 s of silence); `ask(piece, language)`, `spoken(language)` (the language's name in the prompt, or null; an unknown one refused), `leadIn(piece)`, `leadInSeconds()`, `takesLanguage()`, and `of(set)` for a catalogue set's. See [LFM3-Audio](/docs/guides/speech-to-text/#lfm3-audio-through-llamacpp) |
| `Devices` | the devices llama.cpp would run a model on, without loading one: `Devices.list()`, in ggml's order, each a `Devices.Device` (`name`, `description`, `backend` (`Vulkan`, `Metal`, `HIP`, `CUDA`, `CPU`, or another ggml names), `type` (`GPU`, `INTEGRATED_GPU`, `CPU`, `ACCELERATOR`, `OTHER`), `driver`, an `Optional<Devices.Driver>` (`name`, `info`, `label()`: Vulkan's `driverName` and `driverInfo`, such as `radv Mesa 26.2.8`; empty, never guessed, where the backend can't say), `totalBytes`, `freeBytes`, and `label()`, one line such as `AMD Radeon 8060S Graphics (RADV STRIX_HALO) (Vulkan, radv Mesa 26.2.8, 70 GB)`). Starts ggml's backends, a GPU's runtime among them, in this JVM, or with `fornax.isolation=process` in the helper process that reads headers; throws `IllegalStateException` when the engine library can't be loaded. What `fornax info` and a server's `/health` show |
| `SpeechRecognition.Transcript`, `SpeechRecognition.Listener` | `text`, `pieces`; told about each piece as it is transcribed |
| `LlamaProvider` | `Fornax.open()`'s chat, embeddings and reranking in-process (a reranker GGUF opens and lists with the `RERANK` trait alone: a `Reranker`): found through `ServiceLoader` when fornax-llama is on the classpath; use it through `Fornax`. A chat model takes the runtime's `parallel` requests at once (one for a vision model), its KV cache for them counted in its size. Fornax4j Server makes it itself and runs its chat, embeddings and reranking through `internal.JsonChat`, which is internal plumbing, not API |
| `SpeechRecognitionProvider` | `Fornax.open()`'s transcription in-process with the catalogue's llama.cpp transcription sets (`qwen3-asr-0.6b`, `qwen3-asr-1.7b`, `lfm3-audio-asr`), as `SpeechRecognition` runs them: a `Transcriber` that gives text alone, its `language` null, and refuses a language to Qwen3-ASR (which detects it itself), while LFM3-Audio takes one into its prompt; found through `ServiceLoader` when fornax-llama is on the classpath; use it through `Fornax`. Its size in the budget is its GGUF, its mmproj and the KV cache of `SpeechRecognition.CONTEXT`. Fornax4j Server makes it itself and transcribes with it through the same `Transcriber` |

## fornax-tts

Package `org.liberationdata.fornax.tts`. See [Speech](/docs/guides/speech/).

| Type | |
|---|---|
| `TtsModel` | a TTS model: `new TtsModel(Weights)`, `(alias)`, `(model, mmproj)` or `(model, mmproj, gpuLayers, contextSize)`; paths or model references |
| `speak(text, voice)`, `(text, voice, onChunk)`, `(text, voice, options, onChunk)` | speech as `Audio`, optionally streamed in chunks; a voice of `@clip.wav` speaks like that clip |
| `voices()`, `sampleRate()`, `cancel()` | the built-in voices (the default first), the output rate, and stopping a streaming call |
| `speakAsync(text, voice, options[, subscriber])`, `speakStream(text, voice, options)` | `speak` on the model's own thread, optionally streaming chunks to a `Flow.Subscriber`; `streamOn(executor, bufferSize)` |
| `TtsModel.Weights` | the models Fornax4j knows by name: `KOKORO`, `ZONOS3`, `LFM3_AUDIO`, `TINY_VOCA`, `CHATTERBOX_TURBO`, `SOPRANO`, `VOXCPM2`, `QWEN3_TTS`; `named(...)`, `vision()`, `model()`, `mmproj()`, `downloaded()`, `downloadCommand()` |
| `TtsModel.Options` | `lang`, `temperature`, `seed`, `speed`, `maxFrames`; `DEFAULT` and a `with...` for each |
| `TtsProvider` | `Fornax.open()`'s speech in-process: found through `ServiceLoader` when fornax-tts is on the classpath; use it through `Fornax` |
| `SpeechGeneration` | how Fornax4j Server and `TtsProvider` both speak with a catalogue set (`load(found)`, `speak(tts, text, voice, speed)`), so the two speak alike. For Fornax's own modules |

## fornax-sd

Package `org.liberationdata.fornax.sd`. See [Images](/docs/guides/images/) and [Video](/docs/guides/video/).

| Type | |
|---|---|
| `DiffusionModel` | a stable-diffusion.cpp model: `new DiffusionModel(Config)` |
| `generate(Request)` | images, as `List<BufferedImage>` |
| `generateVideo(VideoRequest[, onStep])` | a `Video`; `onStep` (a `Sd.ProgressSink`) is told this run's steps, as well as the process-wide sink |
| `generateAsync(Request)`, `generateVideoAsync(VideoRequest[, onStep])`, `cancel()` | the same on the model's own thread, as a `CompletableFuture`; `cancel()` stops a run at the next step (it throws `CancellationException`) |
| `modelVersion()` | the model stable-diffusion.cpp detected |
| `onProgress(sink)`, `onLog(sink)` | process-wide progress (step, steps, seconds per step) and log callbacks |
| `DiffusionModel.Config` | `builder()`: `model(name)` for a catalogue set, `diffusionModel`, `vae`, `llm`, `controlNet`, and `set(key, value)` for any context option; a `_path` option may be a model reference. `LTX_BF16_TO_F32` (deprecated: not needed from 0.3.0) |
| `DiffusionModel.Request` | `prompt`, `width`, `height`, `steps`, `cfg`, `seed`, plus `refImages` and an `extra` options map; `withRefImages`, `withInitImage(image[, strength])` (img2img), `withMaskImage` (inpainting), `withControlImage(image[, strength])` (ControlNet), `withLoras`, `withExtra`. Settings the engine would ignore (a strength or mask without an init image, a control strength without a control image, a typed key in `extra`) throw `IllegalArgumentException` from `generate`, as does a `prompt` or `negative_prompt` of more than 4000 characters, the most a server takes (a longer `prompt` throws at once) |
| `DiffusionModel.Lora` | `file`, `weight` (default 1): a LoRA for one request |
| `DiffusionModel.VideoRequest` | the same (its prompts at most 4000 characters too), plus `frames` and `fps`; `withInitImage`, `withEndImage`, `withRefAudio`, `withExtra` |
| `DiffusionModel.Video` | `frames`, `fps`, `audio` (or `null`), `seconds()` |
| `Upscaler` | an ESRGAN-family upscaler: `new Upscaler(path[, tileSize])`, `scale()`, `upscale(image[, factor])` (a power of `scale()`), `upscaleAsync(...)` on its own thread, `cancel()` (stops at the next tile) |
| `Sd` | the raw bindings to stable-diffusion.cpp's C API; `Sd.SdException` is what a failed call throws |
| `DiffusionProvider` | `Fornax.open()`'s images and their edits in-process (an `ImageMaker` and an `ImageEditor`, as a set's traits allow): found through `ServiceLoader` when fornax-sd is on the classpath; use it through `Fornax` |
| `ImageGeneration` | how Fornax4j Server and `DiffusionProvider` both draw from a prompt with a catalogue set (`load(found)`, `requests(...)` with the set's own steps and guidance, `png(image)`), so the two give the same PNGs. For Fornax's own modules |
| `VideoProvider` | `Fornax.open()`'s video sets in-process (`ltx-2.5-distilled`, `ltx-2.5-dev`: each opens and lists with the `VIDEO` trait, a `VideoMaker`): found through `ServiceLoader` when fornax-sd is on the classpath; use it through `Fornax`. A set's size in the pool is its files and what a clip takes besides, as measured for the default clip (a 672x448 draft refined at 1344x896, 49 frames: 5.7 GB) |
| `VideoGeneration` | the video recipe `VideoProvider` and Fornax4j Studio's backend both run, so the two render the same clip: each set's `defaults(set)` (the distilled set's two-stage, 8 steps at a guidance of 1 alone; dev's one pass, 20 steps at 3; both 672x448, 49 frames at 24 fps), `check(...)`, `config(files)`, `load(found)`, `request(...)` (two-stage's sigmas, strength 0.7, the learned x2 upscaler and a tiled decode), `keyframe(...)` (a first frame cropped and scaled to the clip, through one H.264 frame for two-stage) and `Stages` (a run's progress through draft and refine). For Fornax's own modules |
| `Mp4` | a `DiffusionModel.Video` made into an mp4 with ffmpeg (H.264, and AAC when it has sound, so a browser plays it): `find(configured)` (the PATH, or where Homebrew puts it), `available()`, `write(video, file, ffmpeg)`, `encode(video, ffmpeg, audio)` (the bytes). For Fornax's own modules |

Option keys are stable-diffusion.cpp's, from its
[C API guide](https://github.com/leejet/stable-diffusion.cpp/blob/master/docs/guides/c_api.md).

## fornax-acestep

Package `org.liberationdata.fornax.acestep`. See [Songs](/docs/guides/songs/).

| Type | |
|---|---|
| `AceStepModel` | ACE-Step 1.5: `new AceStepModel(name)` or `(name, keepLoaded)` for a catalogue set, or `(lm, textEncoder, dit, vae, keepLoaded)` as paths or model references; `lm` may be `null` |
| `generate(requestJson)` | a song from acestep.cpp's JSON request; returns a `Result` |
| `generateAsync(requestJson)`, `cancel()` | the same on the model's own thread, as a `CompletableFuture`; `cancel()` stops it between LM tokens, DiT steps and VAE tiles (it throws `CancellationException`) |
| `MAX_CAPTION`, `MAX_LYRICS`, `MAX_AUDIO_CODES`, `checked(requestJson)` | the longest `caption` (2048 characters) and `lyrics` (8192) a request may have, and the most `audio_codes` (3000: 600 seconds at 5 a second); and the one check of a request as acestep.cpp will read it, which throws `IllegalArgumentException` past them (or for a request that isn't a JSON object, has a number too large for a double or half a surrogate pair, a `duration` over 600 seconds or under 0.04, or a float setting a float can't hold), with the engine's own messages, and returns the request to send, each key once. `generate` and `generateAsync` call it before anything runs; a caller with something costly to do first (a download, a load, an HTTP reply) calls it before that and sends what it returns |
| `LM_CONTEXT` | the lyric LM's context, 8192 tokens, whichever LM the set has: acestep.cpp's, which no request or load changes. The caption and lyrics, the plan the LM writes and the song's audio codes (up to 5 a second and 100 more) share it; a request that doesn't fit throws `ContextFullException` |
| `AceStepModel.Result` | `audio` (48 kHz stereo) and `resolvedRequestJson` |
| `AceStepProvider` | `Fornax.open()`'s ACE-Step sets in-process (each opens and lists with the `SONG` trait alone: a `SongMaker`; YuE2's sets are fornax-yue2's): found through `ServiceLoader` when fornax-acestep is on the classpath, keeping its models in the pool the other engines share. `request(set, caption, lyrics, seconds, seed, steps)` is acestep.cpp's request as `fornax song` and the server send it; `song` refuses a request past `internal.Songs`' bounds before it looks the model up, as `Yue2Provider`'s does, and there too one `AceStepModel` refuses (a prompt or lyrics with half a surrogate pair). A request the lyric LM can't hold is a `ContextFullException` naming its context (`LM_CONTEXT`) and the audio codes the song's length takes of it. A set's size in the pool (`sizeBytes()`) is its files and what making the longest song the server makes (600 seconds) takes besides, worked out from the files' headers: the lyric LM's KV cache and buffers, the text encoder's activations for the longest prompt the server takes (2048 characters), the lyric encoder's for the longest lyrics (8192 characters, or as many as the lyric LM's context takes), the DiT's activations, its attention masks over the song and over the song by the lyrics and the prompt and the tensors its graph keeps, the VAE's tile and the samples. Fornax4j Server makes songs through `internal.Songs`, which is internal plumbing, not API |

## fornax-yue2

Package `org.liberationdata.fornax.yue2`. See [Songs](/docs/guides/songs/#yue2).

| Type | |
|---|---|
| `Yue2Model` | YuE2: `new Yue2Model(name)` or `(name, keepLoaded, maxSeq)` for a catalogue set, or `(model, vae, keepLoaded, maxSeq)` as paths or model references; `maxSeq` 0 is the full context |
| `generate(requestJson)` | a song from yue2.cpp's JSON request; returns a `Result` |
| `generateAsync(requestJson)`, `cancel()` | the same on the model's own thread, as a `CompletableFuture`; `cancel()` stops it between LM tokens, diffusion steps and VAE tiles (it throws `CancellationException`) |
| `MAX_FRAMES`, `checked(requestJson)` | the most frames (24,576, the LM's context) a request's `semantic_tokens` or `source_tokens` may list, and the largest `max_tokens` its `abc_sampling` or `semantic_sampling` may set (from 1); and the one check of a request as yue2.cpp will read it, which throws `IllegalArgumentException` past them (or for a request that isn't a JSON object, has a number too large for a double or half a surrogate pair, a `duration` over 1,000,000 seconds, or a `cfg_scale`, `source_start` or `source_end` a float can't hold), with the engine's own messages, and returns the request to send, each key once. `generate` and `generateAsync` call it before anything runs; a caller with something costly to do first (a download, a load, an HTTP reply) calls it before that and sends what it returns. Every `resolvedRequestJson` is within them |
| `LM_CONTEXT` | the LM's context, 24,576 tokens with the engine's own sequence limit: the style and lyrics, the score it writes (up to 4096 tokens) and the song's frames (25 a second: 15,000 for the longest song, 600 seconds) share it |
| `Yue2Model.Result` | `audio` (48 kHz stereo), `resolvedRequestJson` and `abcScore` |
| `Yue2Provider` | `Fornax.open()`'s YuE2 set in-process, as `AceStepProvider` is ACE-Step's: the `SONG` trait alone, a `SongMaker`; `request(style, lyrics, seconds, seed, steps)` is yue2.cpp's request as `fornax song` and the server send it; `song` refuses a request past `internal.Songs`' bounds (a blank prompt or one over 2048 characters, lyrics over 8192 or with a NUL in them, a length outside 1 to 600 seconds) before it looks the model up, with the server's messages, and there too one `Yue2Model` refuses (a prompt or lyrics with half a surrogate pair). A request the LM can't hold is a `ContextFullException` naming its context (`LM_CONTEXT`) and the frames the song's length takes of it. Its size in the pool is its files and what making a 600-second song takes besides, from the model's header: the KV cache of its whole context, both halves' activations, the VAE's tile and the samples |

## fornax-whisper

Package `org.liberationdata.fornax.whisper`. See [Speech to text](/docs/guides/speech-to-text/).

| Type | |
|---|---|
| `WhisperModel` | a Whisper model: `new WhisperModel(Weights)`, `(path)`, `(path, alignment)` or `(path, alignment, gpu)`; a path or model reference |
| `transcribe(audio[, options][, listener])` | a `Transcript` from `Audio` at any rate, or from 16 kHz mono `float[]` |
| `multilingual()`, `type()`, `cancel()` | English-only or not, the model size, and stopping a call from another thread |
| `WhisperModel.Weights` | the models Fornax4j knows by name: `LARGE_V3_TURBO`, `LARGE_V3_TURBO_Q8_0`, `BASE_EN`; `named(...)`, `path()`, `downloaded()`, `alignment` |
| `WhisperModel.Alignment` | the DTW alignment heads for a model size (`LARGE_V3_TURBO`, `BASE_EN`, ...), or `NONE`; `ofFile(path)` for one of whisper.cpp's own files by its name |
| `WhisperModel.Options` | `language`, `translate`, `initialPrompt`, `threads`, `beamSize`, `temperature`, `conditionOnPreviousText`, `suppressNonSpeech`, `temperatureIncrement`, `entropyThreshold`, `logProbThreshold`, `noSpeechThreshold`, `vad`; `DEFAULT` and a `with...` for each |
| `WhisperModel.Vad` | voice activity detection: `Vad.of(path)` or `Vad.of(VadWeights)`, then `withThreshold`, `withMinSpeechMs`, `withMinSilenceMs`, `withMaxSpeechSeconds`, `withSpeechPadMs`, `withOverlapSeconds` |
| `WhisperProvider` | `Fornax.open()`'s transcription in-process with Whisper (its catalogue sets, and a model named by reference or path): found through `ServiceLoader` when fornax-whisper is on the classpath; use it through `Fornax`. Fornax4j Server makes it itself and gets whole transcripts from it through `internal.Transcripts`, which is internal plumbing, not API (Fornax4j Studio sizes its own Whisper transcription's hold on the budget with it too) |
| `WhisperModel.VadWeights` | Silero VAD models by name: `SILERO_V6_2_0` (the catalogue's `silero-vad`), `SILERO_V5_1_2`; `named(...)`, `path()`, `downloaded()` |
| `WhisperModel.Listener` | `progress(percent)` and `segment(segment)` as the transcription runs |
| `Transcript` | `text`, `language`, `segments`; `words()`, `wordsTsv()`, `srt()`, `vtt()` |
| `Transcript.Segment`, `Transcript.Word` | `start`, `end` (seconds), `text`; a segment's `words`, a word's `probability` |

## fornax-demucs

Package `org.liberationdata.fornax.demucs`. See [Stem separation](/docs/guides/stem-separation/).

| Type | |
|---|---|
| `DemucsModel` | an HTDemucs model: `new DemucsModel(Weights)`, `(path)` or `(path, gpu, cpuThreads)`; a path or model reference |
| `separate(audio[, options][, progress])` | `Stems` from `Audio` at any rate, at its rate and length |
| `separateAsync(audio[, options, progress])`, `cancel()` | the same on the model's own thread, as a `CompletableFuture`; `cancel()` stops it within a segment on the CPU and Metal, between segments on Vulkan and HIP (it throws `CancellationException`) |
| `name()`, `backend()`, `sources()`, `sampleRate()` | the checkpoint, the ggml backend, the stem names in order, and the model's own rate (44100) |
| `DemucsModel.Weights` | the models Fornax4j knows by name: `HTDEMUCS`, `HTDEMUCS_F16`, `HTDEMUCS_6S`, `HTDEMUCS_FT`; `named(...)`, `path()`, `downloaded()` |
| `DemucsModel.Options` | `shifts`, `overlap`, `seed`; `DEFAULT` and a `with...` for each |
| `DemucsModel.Progress` | `update(done, total)`, segment passes, as the separation runs |
| `Stems` | `names()`, `get(name)`, `vocals()`, `backing()` (every stem but the vocals), `mix()`, `asMap()`, `sampleRate()` |
| `DemucsProvider` | `Fornax.open()`'s stems models in-process (a stems.cpp GGUF opens and lists with the `STEMS` trait alone: a `StemSeparator`): found through `ServiceLoader` when fornax-demucs is on the classpath, keeping its models in the pool the other engines share. Fornax4j Server makes it itself and separates through `internal.Separations`, which is internal plumbing, not API |

## fornax-onnx

Package `org.liberationdata.fornax.onnx.vision`, on ONNX Runtime, on the CPU for now. See
[Detection and segmentation](/docs/guides/detection/).

| Type | |
|---|---|
| `GroundingDino` | Grounding DINO, an object detector: `GroundingDino.open(VisionWeights, OrtSession.Options)`; `detect(image, labels, options)` gives a `List<Detection>`, one model run per label |
| `GroundingDino.Options` | `threshold`, `nmsIou`, `maxDetections`; `defaults()` (0.3, 0.5, 100), then `withLabelThreshold`, `withMaxBoxShare`, `withCrossLabelIou` |
| `Detection`, `Box` | a `label`, a `score` and a `box`; a box's `x0`, `y0`, `x1`, `y1` in the image's pixels, `width()`, `height()`, `area()`, `iou(other)` |
| `Sam2` | SAM 2.1, a segmentation model: `Sam2.open(VisionWeights, OrtSession.Options)`; `encode(image)` runs the image encoder once and gives an `Encoded`, whose `mask(box)` runs the decoder |
| `Mask` | an image's pixels, one bit each: `count()`, `squareMetres(metresPerPixel)`, `and`, `or`, `shareCoveredBy(cover)`, `bounds()` |
| `Rgb`, `Rgb.Limits` | an 8-bit RGB image: `read(path, limits)`, `decode(bytes, limits)` (sizes checked before decoding; `Rgb.Refused` if over), `of(BufferedImage)`; `Limits.standard()` |
| `VisionWeights` | the models Fornax4j knows by name: `GROUNDING_DINO_TINY`, `SAM2_1_TINY`, `SAM2_1_SMALL`; `named(...)`, `title()`, `kind()`, `license()`, `downloaded()`, `downloadCommand()` |
| `OrtSession.Options` | `defaults()`, or `new OrtSession.Options(threads)` (package `org.liberationdata.fornax.onnx`) |

## fornax-api

Package `org.liberationdata.fornax.api`, JDK only: ask for a capability rather than an engine. A preview
([#324](https://github.com/liberation-data/fornax4j/issues/324)).

Where a model runs is the configuration's: on a Fornax4j Server (`fornax.server`), or in-process, by the engine modules
on the classpath. `fornax-llama` runs chat (a vision model's too), embeddings and Qwen3-ASR's and LFM3-Audio's transcription, `fornax-whisper` Whisper's,
`fornax-sd` images and video and `fornax-tts` speech, and `org.fornax4j:fornax` brings every engine at once. A model is named as
the server names it: a catalogue alias (`qwen3-4b`, `whisper-base.en`, `flux2-klein`, `kokoro`), an embedding model
known by name (`qwen3-embedding-0.6b`, `bge-m3`), an `org/name:TAG` reference or a path (images and speech take an alias: they load a set of files). In-process, a model
not yet downloaded is downloaded on its first call, as `new LlamaModel("qwen3-4b")` does; `Fornax.open(id)` itself
downloads and loads nothing. The models a `Fornax` loads share one memory budget, the server's default ([this machine's](/docs/guides/model-pool/#the-default-budget), idle
ones unloaded after 15 minutes), and load with the server's default context (8192 tokens), so a call answers and fails
alike in-process and on a server: a request's fault is an `IllegalArgumentException` on either, a model that failed
on the GPU a `ModelFailedException` with the same message on either, and `close()` cuts off calls under way on either. `load`, `unload`, `pin` and `unpin` act on a model already on disk, in-process or on a server alike. With no engine here for what is asked, the error says which module to add.

| Type | |
|---|---|
| `Fornax` | `Fornax.open()` (settings below) or `open(FornaxConfig)`; `open(id)` gives a `Model`, `chat(id)`, `embedder(id)`, `reranker(id)`, `transcriber(id)`, `imageMaker(id)`, `imageEditor(id)`, `speaker(id)`, `songMaker(id)`, `stemSeparator(id)` and `videoMaker(id)` its interfaces, `models(traits...)` lists; `load(id)`, `unload(id)`, `pin(id)` and `unpin(id)` manage a model on disk, in-process or through a server's model routes alike, and answer with it as `models` lists it (see the [guide](/docs/guides/fornax-api/#loading-unloading-and-pinning)); `load(id, contextLength)` and `pin(id, contextLength)` load a chat model with that context, and `estimate(id, contextLengths...)` says what each size would take and whether it fits (a list of `ContextEstimate`: `contextLength`, `memoryBytes`, `fits`, `budgetBytes`, `availableBytes`, and the `reason` where it doesn't, `CONTEXT_TOO_LARGE` or `INSUFFICIENT_MEMORY`; and for a pin `pinFits`, `pinReason` (those, or `PIN_CAP_EXCEEDED`), `pinCapBytes` and `pinnedBytes`, what the other pinned models hold), at most 16 sizes; `takesContextSizes(id)` whether those three can be asked where the model runs (always in-process; on a server, as its `/health` says, `"context_sizes": true`); `idleTimeout(id)` how long a model stays loaded unused there before it is unloaded, an `Optional<Duration>`, empty for never (in-process the pool's; on a server its `--idle-minutes`, as its `/health` says, `"idle_minutes"`), and `reportsIdleTimeout(id)` whether that can be asked (always in-process; a server from before it leaves the field out, and `idleTimeout` throws `UnsupportedByServerException`); `download(id)` and `download(id, progress)` download one to the cache in the background, without loading it ([guide](/docs/guides/fornax-api/#downloading-a-model)); `close()` unloads and cuts off calls under way |
| `FornaxConfig` | where each model runs: `local()`, `fromEnvironment()`, `fromSettings(lookup)` or `builder()` (`server(uri[, key])`, `model(id, server[, key])`, `local(id)`) |
| `Model`, `Capability` | a model's `id()` and traits (`capabilities()`); `as(Chat.class)` or `is(...)`, checked before any call; `UnsupportedCapabilityException` for a trait it lacks. Some traits are no interface of their own but say how a model behaves through one (`api()` null): `TOOLS`, `GENERIC_TOOLS` and `THINKING` for a chat model, `WORD_TIMES` for a transcription model that times each word in its `Transcription`'s `words` (Whisper's sets and whisper.cpp files, not Qwen3-ASR's), so `models(Capability.WORD_TIMES)` lists those before a run, and `LANGUAGE` for one that takes a language in `transcribe` (Whisper's sets, whisper.cpp files and LFM3-Audio's, not Qwen3-ASR's, which detect it themselves and refuse one). A server older than a trait lists it for no model, so its absence means "no, or not known" |
| `Chat`, `Embedder`, `Transcriber` | `chat(messages)` and `chatAsync` (a `Reply`; cancelling its future stops the answer, in-process or on a server, where it is streamed so the server sees the client go), `chat(ChatRequest, onDelta)` and `chatAsync(ChatRequest, onDelta)` (streamed: see the [guide](/docs/guides/fornax-api/)), `embed(texts)` (`Embeddings`), `transcribe(samples, sampleRate[, language])` (a `Transcription`: its `text`, `language` and `words`, each a `Transcription.Word` with its `text`, `start` and `end` in seconds from the start of the audio, the same in-process and from a server's `verbose_json`, and in-process its `timing()` (`CallTiming`, below); from Qwen3-ASR, text alone with no language and no words, and a language refused: a model that takes none doesn't list `LANGUAGE`) |
| `ChatRequest` | a streamed chat's request: `ChatRequest.of(messages)` (everything else the model's own), `withMessages`, `withTools(tools)`, `withResponseSchema(json)` (a JSON schema object the reply follows), `withThinking(boolean)`, `withTemperature` (0 to 2), `withTopP` and `withMinP` (0 to 1), `withMaxTokens` (1 or more), `withSeed`, `withFrequencyPenalty` and `withPresencePenalty` (-2 to 2), `withLogitBias(Map<Integer, Double>)` (token id to -100 to 100; an id the model hasn't got refused when it is asked), `withLogprobs(top)` (each token of the answer with its logprob and its `top` likeliest alternatives, 0 to 20; jitllm refuses it), `withToolChoice` (a `ToolChoice`: `AUTO`, `NONE`, `REQUIRED` or `ToolChoice.of(name)`), `withParallelToolCalls(boolean)` (false: one call a turn); checked when sent, before anything is sent or loaded, as a server checks it |
| `ChatDelta`, `Reply` | what a streamed reply gives as it goes, by its `kind()`: a piece of the answer (`TEXT`) or of the model's reasoning (`REASONING`, and `reasoning()`), with its `text()` (and, for a `TEXT` piece with `withLogprobs`, `logprobs()`: the tokens it finishes); or, before them, when the call loads its model, `LOADING` and then `LOADED`, with the load's time (`load()`). And the whole reply: `text()`, `reasoning()`, `toolCalls()`, `finishReason()`, `promptTokens()`, `completionTokens()`, `load()` (the wait for a model the call loaded; zero for one loaded already), `firstToken()` (from when the model was ready) and `elapsed()` (the whole call), measured at the caller and zero for `chat(messages)`; `tokensPerSecond()` (after the first token, the load left out), `logprobs()` (with `withLogprobs`, the answer's tokens: the pieces', joined), and `message()`, the model's turn to add to the conversation |
| `TokenLogprob` | one token of an answer, as OpenAI's `logprobs.content` lists it: `token()` (its text, U+FFFD for bytes of a character an earlier token began), `logprob()` (the model's own, before sampling), `bytes()` (its raw bytes: joined, the answer's UTF-8, but for bytes that aren't UTF-8, which the answer has as U+FFFD) and `top()` (its likeliest alternatives, likeliest first) |
| `Tool`, `ToolCall` | a tool the model may call: `name`, `description` and `parameters` (a JSON schema object, as a string); and a call it made: `id`, `name` and `arguments` (the model's JSON, as a string), answered with `Message.tool(id, result)` |
| `ImageMaker` | `generate(prompt)` (one 1024x1024 image), `generate(ImageRequest)` (a `List<Image>`, in order of their seeds) and `generateAsync`: cancelling its future stops the drawing in-process at its next step; on a server it hangs up, but the server draws on (an images reply isn't streamed, so the server can't tell). An image set that needs a picture to edit (`qwen-image-edit`) hasn't the trait: it has `IMAGE_EDIT` alone, an `ImageEditor`, as `flux2-klein` has it beside `IMAGE` |
| `ImageEditor`, `ImageEditRequest` | `edit(prompt, image)` (one image at its size), `edit(ImageEditRequest)` (a `List<Image>`, in order of their seeds, each drawn with all the request's images as its references) and `editAsync`, cancelled as `generateAsync` is; a server runs it at `POST /v1/images/edits`. `ImageEditRequest.of(prompt, images)`: at least one PNG image (`Image.of`), each at most 50 MB and 16 megapixels; the size the first image's (scaled down to at most 4 megapixels) unless `withSize(w, h)` says, and `withN`, `withSteps`, `withCfgScale`, `withSeed` as `ImageRequest`'s; more images than the model takes are refused before it loads |
| `Reranker`, `Ranking` | `rerank(query, documents)`: a query of at most 32768 characters, 1 to 1000 documents (an empty one is scored). A `Ranking` is one `Score` for each document (`index` in the documents given, `score`, higher for a better answer), best first, equal scores in the documents' order (`Ranking.BEST_FIRST`), and the `tokens` the reranker read; a server runs it at `POST /v1/rerank` |
| `ImageRequest`, `Image` | what to draw: `ImageRequest.of(prompt)` (a prompt of at most 4000 characters; 1024x1024, one image, the model's own steps and guidance, a random seed), `withSize(w, h)` (multiples of 16, 64 to 4096 a side, at most 4 megapixels), `withN` (1 to 8, seeds counting up), `withSteps` (1 to 100), `withCfgScale` (0 or more), `withSeed` (0 or more); and what was drawn: a PNG's bytes (`png()`, the same in-process and from a server) with its `width()` and `height()`; `Image.of(png)` reads the size from a PNG's header, for an image to show a vision model in a chat |
| `Speaker`, `Speech` | `speak(text[, voice[, speed[, sampleRate]]])`: up to 4096 characters, a voice of the model's own or null for its default (OpenAI's names, `alloy`, ..., get the default too; another is refused naming the model's voices), a speed from 0.25 to 4 or 0 for the model's own pace, and a sample rate from 8000 to 48000 or 0 for the model's own (resampled, the same samples in-process and from a server). A `Speech` is mono `samples()` from -1 to 1 (16-bit values, as a server's WAV carries them; in-process speech goes through that WAV too) at the model's `sampleRate()` or the one asked for, with `seconds()` and `wav()`; and in-process, its `timing()` (below) |
| `CallTiming` | where an in-process call's time went, on its `Speech` and `Transcription` (`timing()`, null from a server): `waited` for the model (its slots in use, or another call loading it), `loaded` by this call (zero if it was loaded), the whole call `elapsed` (not a download first), and `ran()`, the model's own time: what's left |
| `SongMaker`, `SongRequest`, `Song` | `song(prompt)` (30 seconds, the set's own lyrics), `song(SongRequest)` and `songAsync`: cancelling its future stops the song in-process between the engine's steps; on a server it hangs up, but the server goes on (its reply isn't streamed). `SongRequest.of(prompt)` (a style of at most 2048 characters), `withLyrics` (at most 8192 characters; null for the set's own: its lyric LM writes them where it has one, else an instrumental), `withSeconds` (1 to 600), `withSeed` (0 to 4294967295; random by default), `withSteps` (1 to 100); a server runs it at `POST /v1/audio/songs`. A `Song` is its `track()` and the `seed()` it was made with |
| `VideoMaker`, `VideoRequest`, `Video`, `VideoProgress` | in-process (fornax-sd), or on a Fornax4j Server as a job (`POST /v1/videos`) polled about once a second, its mp4 fetched once made (at most 1 GiB), and the job then deleted, freeing the server's slot and storage; cancelling deletes the job, which stops the server's work, and so does closing the `Fornax` for a job still followed. Needs **ffmpeg** installed where it runs, which makes the mp4: without it a call is an `IllegalStateException` naming it in-process, an `IllegalArgumentException` (the server's 400) on a server, before anything loads; a server whose line or storage is full is a `ServerBusyException`. `video(prompt)`, `video(VideoRequest)` and `videoAsync(request, progress)`: cancelling its future stops the clip between the engine's steps. Each set runs its recommended recipe, as Fornax4j Studio does: `ltx-2.5-distilled` two-stage (a draft at the request's size, upscaled x2 and refined, so the clip is twice it; a guidance of 1 alone), `ltx-2.5-dev` one pass. `VideoRequest.of(prompt)` (a prompt of at most 4000 characters; a 672x448 draft, 49 frames at 24 fps, the set's own steps and guidance, a random seed, sound), `withSize(w, h)` (multiples of 16, 128 to 1536 a side), `withFrames` (8n + 1, from 9 to 313; width × height × frames at most 1536 × 1536 × 49), `withFps` (1 to 60), `withSteps` (1 to 100), `withCfgScale`, `withSeed`, `withImage` (a first frame, a PNG: cropped about its centre to the clip's shape; each side at least 64, the longer at most 2.4 times the other), `withAudio(false)` (the same model runs, and the track is left out of the mp4). A `Video` is the `mp4()` bytes and its `width`, `height`, `frames`, `fps`, `seconds`, `seed` and `audio`; a `VideoProgress` its `phase()` (`QUEUED` while it waits its turn for the model, `LOADING`, `GENERATING`, `ENCODING`), `queuePosition()` (its place in the line while queued, from 1; -1 where not known, as in-process; 0 once it runs), `step`/`steps` of the `stage`/`stages` (two for two-stage, each counting from 1), and `fraction()` of all the steps. Progress comes as the clip goes: a step may be skipped or told twice, so don't count calls |
| `StemSeparator`, `Stems`, `Track` | `separate(song)`: a song of at most 15 minutes (and no more samples a side than 15 minutes at 48 kHz), split into its `Stems`: each a `Track` by the model's name for it (`names()` in its order, `get(name)`), at the song's rate and length; a server runs it at `POST /v1/audio/stems`. A `Track` is stereo `left()` and `right()` samples from -1 to 1 at a `sampleRate()`, with `seconds()` and `wav()`; `Track.of(wav)` reads a 16-bit WAV file's. What a model made is on the 16-bit grid of a server's WAV, in-process too |
| `ModelFailedException` | a model that failed part-way, usually on the GPU (an `IllegalStateException`): not the request's fault, so not to be sent again as it is. In-process and from a server alike, its message is one of two fixed sentences, `ModelFailedException.FAILED` (the next call loads the model again) or `DEVICE_LOST` (`deviceLost()`: restart the application), deliberately short: no path or worker, which in-process are in its cause, and on a server in its log. fornax-core's own, which the engines throw with the detail, is one; `of(cause)` gives the short one |
| `Message`, `ModelInfo` | a chat's turn: `system`, `user` (with images for a `VISION` model: `user(text, images)`), `assistant` (with its tool calls: `assistant(text, toolCalls)`) or `tool` (`tool(callId, result)`); and a model `models(...)` lists: its `id`, its traits (`capabilities`), its `state` (`LOADED`, `LOADING`, `DOWNLOADING` or `NOT_LOADED`), `residentBytes` (what it holds of the memory budget), `sizeBytes` (what loading it takes of that budget, loaded or not) and `diskBytes` (its files), each size -1 where not known (a model not wholly on disk), whether it is `pinned`, its `contextLength` (the context it has, or a load would give it) and `maxContextLength` (what it was trained for), -1 where not known or for a model that takes none (an image model; a song set, whose language model's context is its engine's), its `kind` as a server lists it (`chat`, `vision`, `embedding`, `rerank`, `image`, `song`, ...; null where not known), its `title` to show people (the model's own name from its GGUF's `general.name`, else its id; never null), and why its last download failed (`downloadError`, a `ModelInfo.DownloadError`: `code`, `message`, and `failure(id)`, the exception a download fails with for it; null where none did, once the model is on disk, and once its next download starts); `new ModelInfo(id, capabilities)` is one not loaded, of sizes not known |
| `ContextLengthException`, `ContextMismatchException` | a load, pin or estimate whose context size the model can't take: past its trained window, with `maxContextLength()` where it is known (a 400 `context_too_large`), or for a model that takes none, -1 then (a 400 `context_length_unsupported`), `reason()` saying which (`CONTEXT_TOO_LARGE`, `CONTEXT_LENGTH_UNSUPPORTED`), by the server's code; an `IllegalArgumentException`. And a load or pin with another size than a loaded model has, with `model()` and `contextLength()`, the size it has (a 409 `context_mismatch`; an `IllegalStateException`): unload it first |
| `ContextFullException` | a request longer than the context its model was loaded with: a chat's conversation, or a song's prompt and lyrics (a 400 `context_length_exceeded`, or an error event with that code in a streamed chat, read by the code alone, the message the server's); an `IllegalArgumentException`. The request is fine for the model otherwise: send a shorter one, or load a chat model with a larger context (`Fornax.load(id, contextLength)`, up to `ModelInfo.maxContextLength()`). A song set's context is its engine's, listed by neither field and shared with what its LM writes and the song's own tokens: its message names that limit, and a shorter song or shorter lyrics fit. fornax-core's, which the engines throw, is one |
| `UnknownModelException`, `ModelRefusedException`, `NoRoomException`, `NotLoadedException` | the same in-process and from a server, mapped from its status and code, never its words: a name that names nothing, or a model not on disk to load or pin (a 404 `model_not_found`; an `IllegalArgumentException`); a model there that can't be used as asked (a 400 on `model`; an `IllegalArgumentException`); a load or pin that doesn't fit, with `model()`, `needed()`, `available()`, `budgetBytes()` (-1 where not known), `maxContextLength()` (a language model's trained window; -1 otherwise), `pinCapBytes()` (the pin cap, for a pin refused by it; -1 otherwise) and `holders()` (each a `Holder`: `id`, `bytes`, `pinned`, `inUse`) (a 409 `insufficient_memory`; an `IllegalStateException`); a call for a model not loaded on a server that loads only what it is told to, with `model()` and `sizeBytes()` (a 409 `model_not_loaded`; an `IllegalStateException`). fornax-core's `UnknownModelException`, `ModelRefusedException` and `NoRoomException` are fornax-api's |
| `Download`, `DownloadProgress`, `NoDiskSpaceException`, `HubAccessDeniedException` | a model's download (`Fornax.download`): its `id()`, the model's `result()` once on disk, and `cancel()`, which stops it and deletes its partial files; how far it has got (`id`, `downloadedBytes`, `totalBytes`, each -1 where not known, and `fraction()`); and a disk without room for it, with `model()` (a 409 `insufficient_disk`; an `IllegalStateException`); and a gated or private repo the downloader's Hugging Face access can't read, with `model()` (a 502 `hub_access_denied`; an `IllegalStateException`) |
| `ServerRefusedException` | a Fornax4j Server that refused the key (a 401 or 403), from every call on it, a streamed chat's included, and from `open`, `models`, `load`, `download` and the other model routes: `server()`, the server as messages show it (without user info, a query or a fragment), and `status()`; never the key, nor the server's reply. An `IllegalStateException`, as a refused key was before; not tried again, as the same key would be refused again |
| `UnsupportedByServerException` | a Fornax4j Server older than what was asked of it, as its `/health` doesn't say it has it: a load, pin or estimate with a context size on a server from before sizes, which would load the model at its own, thrown before anything is sent, or `idleTimeout(id)` on a server from before it said one: `server()`, as messages show it, and `feature()`, the `/health` field it lacks (`context_sizes`, `idle_minutes`). An `IllegalStateException` |
| `ServerBusyException` | a Fornax4j Server that has no room for the work now (its 429: a video asked for while 4 wait already, `video_queue_full`, while its kept clips take 2 GB, `video_storage_full`, or while it keeps 100 jobs, `video_jobs_full`), with `retryAfter()`, how long it said to wait (a `Duration`, or null). A `ServerFailedException`, its `status()` 429 |
| `ServerFailedException`, `UnexpectedReplyException`, `ServerUnreachableException` | the rest of a Fornax4j Server's failures, from every call on it, a streamed chat's included, and from `open`, `models`, `load`, `download` and the other model routes, each with `server()` as `ServerRefusedException` has it, so that a client tells them apart by type, never by their words. `ServerFailedException`: the server's own error that no type above stands for (a 500 or 502, another 409, a 404 `download_route_off`, an error event in a streamed chat), with `status()` (200, `IN_STREAM`, for an error event in a stream), `code()` (null where it gave none) and `serverMessage()`, its words as it gave them (null for a body that isn't its JSON error, such as a proxy's page); its message is the server, then those words or the status. `UnexpectedReplyException`: a success that isn't what was asked for (not JSON, not a model or a list of them, a chat completion, an embedding for each text, a score for each document or a transcription, not the `n` PNG images asked for, not a WAV, a song or stems), in fornax-api's words. Both `IllegalStateException`s, as before. `ServerUnreachableException`: a server that can't be reached, or is lost during a call (a stream that ends before `data: [DONE]`), the I/O failure as its cause; an `UncheckedIOException`, as before. A call cut off by `close()` is a plain `IllegalStateException` |
| `spi.LocalProvider` | for engine modules: runs models in-process, found through `ServiceLoader` as a `LocalProvider.Factory`, which `create(config, shared)` gets the `Fornax`'s `LocalProvider.Shared` state: one of each type for all its providers (their models' pool), closed after them; `manage(id, action)` (a `LocalProvider.Action`: `LOAD`, `UNLOAD`, `PIN`, `UNPIN`) for `Fornax.load` and the rest, `manage(id, action, contextLength)` and `estimate(id, contextLengths)` for `Fornax.load(id, contextLength)`, `pin(id, contextLength)` and `Fornax.estimate`, and `download(id, progress)` for `Fornax.download`, each null by default for a model it doesn't run. fornax-llama's `LlamaProvider` and `SpeechRecognitionProvider`, fornax-whisper's `WhisperProvider`, fornax-sd's `DiffusionProvider`, fornax-tts's `TtsProvider`, fornax-demucs' `DemucsProvider`, fornax-acestep's `AceStepProvider` and fornax-yue2's `Yue2Provider`, each over fornax-core's `InProcessProvider` |

## fornax-server

Package `org.liberationdata.fornax.server`, JDK only: an OpenAI-compatible HTTP server over the engines. Its routes:
`POST /v1/chat/completions`, `GET /v1/models` (and `/v1/models/{id}`), `POST /v1/models/{id}/load`, `/unload` and
`/pin`, `DELETE /v1/models/{id}/pin`, `POST` and `DELETE /v1/models/{id}/download`, `POST /v1/embeddings`, `POST /v1/rerank` (llama-server's, Jina's and Cohere's
shape: `model`, `query` (at most 32768 characters), `documents` (strings, or objects with `text`; at most 1000), `top_n`; `results` of `index` and
`relevance_score`, best first, and `usage`), `POST /v1/images/generations`, `POST /v1/images/edits` (multipart: `image`,
one or several as the model takes, as `image` or `image[]`, each a PNG or JPEG of at most 50 MB and 16 megapixels;
`prompt` of at most 4000 characters, `model`, `n`, `size` (the first image's by default), `seed`, `steps`, `cfg_scale`;
`mask`, which no model takes yet; the reply as generations'), `POST /v1/audio/speech`,
`POST /v1/audio/transcriptions`, `POST /v1/audio/stems` (multipart `file`, a WAV of at most 15 minutes, `model`, a
stems.cpp GGUF, and `response_format`, `wav` only for now; `model`, `sample_rate`, `channels` and `stems`, each stem a
base64 WAV in the model's order), `POST /v1/audio/songs` (`model`, a catalogue song set, `prompt` of at most 2048
characters, and optionally `lyrics` of at most 8192, `duration`, `seed`, `steps` and `response_format`, `wav` only for now; `model`, `response_format`,
`sample_rate`, `channels`, `duration`, `seed` and `audio`, a base64 WAV), the video jobs (`POST /v1/videos`: `model`, a
catalogue video set, `prompt` of at most 4000 characters, and optionally `size` (the draft's), `frames`, `fps`, `steps`,
`cfg_scale`, `seed`, `input_reference` (a base64 PNG or `data:image/png;base64,` URL) and `audio`; the job, which
`GET /v1/videos/{id}` gives as it goes, `GET /v1/videos` lists, `GET /v1/videos/{id}/content` fetches the mp4 of once
completed, and `DELETE /v1/videos/{id}` deletes, stopping it; one made at a time, 4 waiting, 2 GB and 100 jobs kept for an
hour each, a 429 with `Retry-After` past those; ffmpeg needed, as `/health`'s `video` says) and `GET /health` (with
`devices`, the devices models run on, as `Devices.list()` gives them). See [OpenAI-compatible server](/docs/guides/openai-server/).

| Type | |
|---|---|
| `FornaxServer` | `builder()` (`host`, `port`, `apiKey`, `keysFile`, `corsOrigin`, `budgetBytes` (or `budget`, a `Budget`; by default [this machine's](/docs/guides/model-pool/#the-default-budget)), `pinCapBytes`, `idleTimeout`, `contextSize`, `parallel`, `hub`, `pullListener`, `preloading`, `log`, `model`, `allowDownloads`, `downloadRoute` (`POST /v1/models/{id}/download`, on by default), `loading` (a `LocalRuntime.Loading`: `ON_REQUEST`, the default, or `EXPLICIT`, where a request for a model not loaded is a 409 `model_not_loaded`), `dataDir` (where the pinned models are saved, in `pins.json`, and pinned again at start, before the `model`s; a saved pin that can't be honoured then is logged and kept, and the next load of its model is a pin; and the models named by `org/name:TAG` reference that the download route fetched or a model route loaded or pinned, in `requested.json`, served again at start, before the pins, while their files are in the cache; none by default, saving nothing), `languageEngine`, `maxBodyBytes`, `maxBufferedBytes`, `build()`; a data directory keeps the video jobs' mp4s too, in
its `videos` folder, a folder per server, deleted on close; without one, in a temporary directory), then `start()`, `url()`, `port()`, `await()`, `close()`, and `close(Duration)`, which waits at most that long for the models' loads and calls under way, logs each model it stopped waiting for, and says whether every model was unloaded (`fornax server`'s shutdown, by `--shutdown-seconds`) |
| `FornaxServer.Preloading` | what `Builder.preloading` takes: told, as `start()` loads the models given to `model`, which loads next (its index and the count) and how far its load has got (a `DoubleSupplier`, 0 to 1, or NaN where its engine doesn't say), for a startup progress bar |
| `FornaxServer.Builder.keysFile(Path)` | a file of named API keys a request may carry any of, re-read at most once a second so a revoked key stops working without a restart; `build()` fails on a file that can't be read, is malformed (or over 1 MiB) or isn't a regular file, or, on POSIX, that its group or others may write, or whose directory they may, or with a directory on its path up to `/` that they may write (sticky ones such as `/tmp` aside), or with the file, or a directory or link on its path, owned by someone other than root or the server's user; an empty one lets no request in, and one that turns bad while it runs, or a look at it that hangs for 5 s, makes every request a 503. With `apiKey`, that key is one more, named `default` |
| `ApiKeys` | the keys file: `add(file, name)` (makes a key, `fxk_` and 32 random bytes, adds its SHA-256's line, and returns the key, which isn't kept), `revoke(file, name)`, `list(file)` (`Entry`: name and created date, never the hash), `validName(name)`; writes go through a temporary file, an atomic rename and a directory flush, under `FILE.lock` (opened without following a link), and a new file is 0600 on POSIX; `add` and `revoke` refuse (`IllegalArgumentException`) a keys file that is a symbolic link, isn't a regular file or is over 1 MiB, and, on POSIX, one someone else owns, in a directory that isn't the writer's or that others may write, or with a directory or link on its path up to `/` that isn't root's or the writer's or that group or others may write (sticky ones aside); `add` makes a missing directory only in one its group can't write either. On POSIX, they then work in the directory by its file descriptor (`SecureDirectoryStream`), so a rename on its path can't redirect the write. `PREFIX` (`fxk_`), `DEFAULT_NAME` (`default`) |

## fornax-examples

Package `org.liberationdata.fornax.examples`: runnable programs, each a Gradle task, and the best place to see the API
used end to end.

| Task | Class | |
|---|---|---|
| `single` | `Single` | an LLM writes a song, ACE-Step sings it, FLUX.2 [klein] paints the cover |
| `chat` | `Chat` | streams a chat reply |
| `speak`, `speakBatch` | `Speak`, `SpeakBatch` | text to speech, one line or many at one seed |
| `image` | `Image` | text to image or image editing: `klein`, `qwen-image`, `qwen-edit` |
| `video` | `VideoClip` | an LTX-2.5 clip with sound, one- or two-stage |
| `song` | `Song` | an ACE-Step song |
| `yue2` | `Yue2Song` | a YuE2 song and its score |
| `transcribe` | `Transcribe` | speech to text: prints the text, writes `<name>.words.tsv` and `<name>.srt` |
| `separate` | `Separate` | stem separation: writes `<name>-vocals.wav` and `<name>-backing.wav` (`--all` for every stem) |

## System properties and environment

| Name | |
|---|---|
| `-Dfornax.library.path`, `FORNAX_LIBRARY_PATH` | where to look for the native libraries |
| `-Dfornax.<name>.lib` | one library's exact file; the names are `fornax_llama`, `fornax_tts`, `stable-diffusion`, `fornax_acestep`, `fornax_yue2`, `fornax_whisper`, `fornax_demucs` and `onnxruntime` |
| `-Dfornax.backend`, `FORNAX_BACKEND` | which natives jar's backend to load when several for this platform are on the classpath |
| `-Dfornax.cache.dir`, `FORNAX_CACHE_DIR` | where natives jars' libraries are extracted to |
| `-Dfornax.gpu.graphs` | ggml's CUDA and HIP graphs; `false` by default |
| `-Dfornax.vulkan.maxNodesPerSubmit` | graph nodes per Vulkan submission |
| `-Dfornax.onnxruntime.telemetry` | ONNX Runtime's telemetry, which Microsoft's builds send by default; `false` by default (see [Maven and Gradle](/docs/maven-and-gradle/#onnx-models)) |
| `-Dfornax.memoryCheck`, `FORNAX_MEMORY_CHECK` | `off` loads a model without checking that it fits in memory first (see [When a model may not fit](/docs/guides/cli/#when-a-model-may-not-fit)) |
| `FORNAX_VERBOSE` | the engines' own logs; `debug` for everything from stable-diffusion.cpp |
| `FORNAX_ACESTEP_VAE_CHUNK` | ACE-Step's VAE decode tile, in frames (512) |
| `SD_FA_CHUNK_FLOPS` | stable-diffusion.cpp's largest flash-attention node, in FLOPs, before it splits by query rows (1e12 on Vulkan, off elsewhere unless set; `0`, negative or unparsable never splits) |
| `SD_FF_CHUNK_FLOPS` | stable-diffusion.cpp's largest linear-layer matmul, in FLOPs, before it splits by token rows (4e11 on Vulkan, off elsewhere unless set; `0`, negative or unparsable never splits) |
| `HF_HUB_CACHE`, `HF_HOME` | where `HfCache` and `FornaxHub` look |
| `-Dfornax.modelDirs`, `FORNAX_MODEL_DIRS` | model folders `FornaxHub` searches after the cache |
| `HF_TOKEN` (or `HUGGING_FACE_HUB_TOKEN`), `HF_TOKEN_PATH`, `HF_ENDPOINT`, `HF_HUB_OFFLINE` | `FornaxHub`'s token for gated repos, the Hub to download from, and no network |
| `-Dfornax.server`, `FORNAX_SERVER` | `fornax-api`: the Fornax4j Server every model runs on, or `local` (the default) for in-process |
| `-Dfornax.model.<id>.server`, `FORNAX_MODEL_<ID>_SERVER` | `fornax-api`: one model's server, or `local`, whatever `fornax.server` says; the variable's name is the property's in upper case with `_` for anything else |
| `-Dfornax.api.key`, `FORNAX_API_KEY` | `fornax-api`: the key sent to the `fornax.server` server as `Authorization: Bearer`, and to no other; https, or http only on this machine (localhost, 127.x, ::1). `FORNAX_API_KEY` is refused when `-Dfornax.server` names a different server from `FORNAX_SERVER` (the same for a model's own pair) |
| `-Dfornax.model.<id>.api.key`, `FORNAX_MODEL_<ID>_API_KEY` | `fornax-api`: the key for that model's own server; a model on its own server gets this key or none |
| `FORNAX_KEYS_FILE` | `fornax server`'s `--keys` file, and `fornax server keys`'s `--file`, when they aren't given |
| `FORNAX_JAVA`, `FORNAX_CLI_LIB` | the `fornax` launcher's Java and jars folder (see [The fornax command](/docs/guides/cli/#the-launcher)) |
