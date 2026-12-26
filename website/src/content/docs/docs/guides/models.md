---
title: Downloading models
description: Pull a model's files into the Hugging Face cache, find weights you already have in a ComfyUI folder, see what is on disk, and evict what you no longer need.
---

A Fornax4j model is often several files. FLUX.2 [klein] is a diffusion model, a VAE and a text encoder, from three
Hugging Face repos; LTX-2.5 is five files. `FornaxHub`, in `fornax-core`, handles a model's files as one **model set**:
it downloads what is missing, finds what is already on the machine, reports what is there, and removes it again.

Files go into the Hugging Face cache, in the layout `huggingface_hub` uses. `hf`, transformers and diffusers see what
Fornax4j downloads, and Fornax4j sees what they download. Nothing is stored twice.

## From the command line

The quickest way to fetch a model is the [`fornax` command](/docs/guides/cli/), which pulls through `FornaxHub`:

```sh
fornax pull flux2-klein     # an alias from the catalogue: all three files
fornax list                 # what of each model is on disk
fornax rm flux2-klein       # evict it again (--dry-run to see what would go)
```

[Installing it](/docs/guides/cli/#installing-it) shows the ways to get `fornax`: JBang, install.sh, Fornax4j Studio's
menu, or a build from source. For a model that isn't in
[the catalogue](#the-catalogue), `fornax pull` takes a repo and file names instead, and the Hugging Face CLI
(`hf download <repo> <file>...`) is the fallback. Both use the same Hugging Face cache, so each sees the other's files.
[Bring any model](/docs/guides/bring-any-model/) walks through pulling a model that isn't in the catalogue, a gated
one included, and running it.
The rest of this page is the Java API.

## By reference

`fetch` takes a model by name, downloads whatever of it is missing, and returns its files by role. This is what
`new LlamaModel("owner/repo:Q4_K_M")` does, and `WhisperModel`, `TtsModel` and `DemucsModel` too. The engines that
load several files take a catalogue set's name (`new AceStepModel("ace-step")`, `new Yue2Model("yue2")`,
`DiffusionModel.Config.builder().model("flux2-klein")`), and a reference for each file. Each refuses an alias or file
it can't load before downloading it:

<!-- snippet: Models#fetch -->
```java
Map<String, Path> files = hub.fetch("unsloth/Qwen3-4B-Instruct-2507-GGUF:Q4_K_M", PullListener.logging());
Path gguf = files.get("gguf");

Map<String, Path> vlm = hub.fetch("qwen3-vl-4b", PullListener.logging());   // an alias: "gguf" and "mmproj"
```

The name is a catalogue alias, or a `ModelRef`: `owner/repo[@revision][:tag]`, the form `fornax pull` takes. The tag
is a quant, matched against the repo's GGUF file names ignoring case, or a file's name or path (an mmproj only this way). With no tag, the repo
must hold one GGUF model, not counting mmproj files. A split GGUF brings all its parts. A tag that matches several
files fails and lists them. A file in one of ComfyUI's model folders (`diffusion_models/`, `vae/`, `text_encoders/`
and the others but `checkpoints/` and `LLM/`, at any depth) is one part of a model set: `fetch` refuses it before
downloading anything, while an engine's per-file reference (`vae_path`) takes it. A model already in the cache needs no request to the Hub (with no revision, or a commit); otherwise `fetch` reads the
repo's file list first, to 4 MiB at most: a longer one fails with `HubException` (reason `PROTOCOL`). `hub.isReference(s)` says whether a string is a name to fetch rather than a path.

## Pulling a model

<!-- snippet: Models#pull -->
```java
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;

import java.nio.file.Path;
import java.util.Map;

FornaxHub hub = FornaxHub.standard();
ModelSet flux = ModelCatalog.require("flux2-klein");

Map<String, Path> files = hub.pull(flux, p ->
        System.out.printf("%s %s %.0f%%%n", p.part().role(), p.phase(), p.fraction() * 100));

Path diffusionModel = files.get("diffusion_model");
Path vae = files.get("vae");
Path textEncoder = files.get("llm");
```

`pull` returns each part's file, by role. It downloads only the parts that are not already on disk; if every part is
there, it makes no network requests at all.

A pull:

- **resumes.** A download in progress is kept as `blobs/<hash>.incomplete`. If the connection drops, the pull
  retries with an HTTP `Range` request from the last byte received, for as long as each try adds bytes; it gives up
  after five tries in a row that add none. If the pull is cancelled or the process exits, the
  next pull continues from the same place. `hf download` uses the same file name, so either tool can finish a download
  the other started.
- **verifies.** Each file is checked against the hash the Hub gives for it: the SHA-256 of an LFS file (the
  `X-Linked-Etag` header), or the git blob hash of a small file. If the hash does not match, the file is deleted and the
  pull fails with `HubException` (reason `CHECKSUM_MISMATCH`). A `Source` with its own SHA-256 (every catalogue file
  has one) is checked against that instead: if the Hub gives another, the pull fails with the same reason before it
  downloads anything.
- **checks free space first.** Before it downloads anything, the pull adds up what it still needs to fetch. If that
  would leave less than 1 GB free on the cache's disk, it fails with reason `DISK_SPACE`. Change the margin with
  `FornaxHub.builder().reserveBytes(...)`.
- **waits for another pull of the same file.** Each file is downloaded under a lock file,
  `.locks/models--org--name/<hash>.lock` in the cache. A second pull of the same file, from another thread or another
  process, waits until the first finishes and then uses its file. It does not download the file a second time.
  `hf download` uses the same lock file but a different kind of lock, so the lock does not hold between Fornax4j and `hf`:
  don't download the same file with both at once.
- **sends a token for gated repos.** See [Gated repos](#gated-repos).

## Progress and cancelling

The listener receives a `PullProgress` when a part changes phase, and about ten times a second while bytes arrive.
It has what a progress bar needs:

| Field | |
|---|---|
| `phase()` | `CHECKING` (asking the Hub for the file's size and hash), `PRESENT` (already on disk), `WAITING` (another pull is downloading this file), `DOWNLOADING`, `COPYING` (copying the file into its snapshot, on a disk where it can't be a link, such as Windows without Developer Mode), `DONE` |
| `part()`, `index()`, `count()` | which part, and how many there are |
| `bytesDone()`, `bytesTotal()` | this part's bytes on disk, and its size |
| `setBytesDone()`, `setBytesTotal()` | the same for all the parts this pull downloads. Parts that were already on disk are not counted |
| `fraction()` | `setBytesDone / setBytesTotal`, from 0 to 1; `-1` while the sizes are not known yet (the `CHECKING` events) |
| `bytesPerSecond()` | the download rate so far. Bytes resumed from an earlier pull are not counted |
| `eta()` | the time left at that rate |

The listener runs on the pulling thread, so keep it short. To run a pull in the background and cancel it, use
`pullAsync`:

<!-- snippet: Models#async -->
```java
PullTask task = hub.pullAsync(flux, progress -> ui.update(progress));
// later, if the user clicks Cancel:
task.cancel();
// or wait for it:
Map<String, Path> files = task.result().join();
```

Cancelling closes the connection immediately. The partial file stays on disk, so pulling again resumes it.
`task.result()` then completes with a `CancellationException`. A blocking `pull` is cancelled by interrupting its
thread.

To show the download size before the user starts a pull, call `plan`. It makes one HEAD request for each missing part
(none for a pinned one whose blob is already in the cache):

<!-- snippet: Models#plan -->
```java
PullPlan plan = hub.plan(flux);
long bytes = plan.bytesToDownload();   // what is left to fetch, minus what an earlier pull left
```

## Status

`status` reads only the disk, so it is cheap enough to call for every model each time a list is drawn:

<!-- snippet: Models#status -->
```java
ModelStatus s = hub.status(flux);
s.state();         // PRESENT, PARTIAL or MISSING
for (var part : s.parts())
    System.out.println(part.part().role() + " " + part.state() + " " + part.bytesOnDisk() + " / " + part.size());
```

A part is `PRESENT` when its file is in the Hugging Face cache or a model folder. It is `PARTIAL` when a pull started
it and did not finish; its `size()` is then the full size, recorded when the pull started. A `MISSING` part's size is
`-1`, because only the Hub knows it; use `plan` to find out. The set's own state is `PRESENT` when every part is,
`MISSING` when no part has any bytes on disk, and `PARTIAL` otherwise.

## Finding files

`find(part)` looks for a part's file:

1. In the Hugging Face cache: in the snapshot that the source's branch (usually `main`) points to, then in any other
   snapshot. An older snapshot's file still loads, and when you are offline it is the only one there is. A source
   pinned to a commit (every catalogue file is) looks in that commit's snapshot only, unless it names the file's SHA-256:
   then another snapshot's file is it too when it links to the blob of that hash.
2. In the configured model folders, in order.

`require(set)` returns every part's file, by role, or throws an exception that names the missing parts.

A part can list more than one source. Qwen-Image's text encoder is published in both the Qwen-Image and the
HunyuanVideo repos, and a machine that has either copy does not need to download it again. `pull` downloads the first
source when none of them is on disk.

### Model folders

A machine that has run ComfyUI already has many of these weights in `ComfyUI/models/`. List such folders in the system
property `fornax.modelDirs` or the environment variable `FORNAX_MODEL_DIRS`, separated by `:` (`;` on Windows). Fornax4j
Studio's earlier names for it, `fornax.studio.modelDirs` and `FORNAX_STUDIO_MODEL_DIRS`, are still read. When several
are set, all their folders are searched, in the order named here.

```sh
export FORNAX_MODEL_DIRS=~/ComfyUI/models:/mnt/models
```

The shared server reads none of these: list its folders as `model-dirs` in
[`shared-server.properties`](/docs/guides/shared-server-config/#the-keys), so every app that joins it sees the same.

For a part whose file is `split_files/vae/flux2-vae.safetensors`, Fornax4j looks in each folder for:

1. `split_files/vae/flux2-vae.safetensors`, the file's path in the repo;
2. `vae/flux2-vae.safetensors`, the same path without the `split_files/` prefix that Comfy-Org's repos use;
3. `flux2-vae.safetensors` in the ComfyUI folders for the part's role, then in the others: `diffusion_models/`, `unet/`
   and `checkpoints/` for a diffusion model; `text_encoders/` and `clip/` for a text encoder; `vae/` for a VAE;
   `latent_upscale_models/` for an upscaler; `loras/` for a LoRA.

Before those, it looks in a folder named for the file's repo: `<org>/<repo>/<file>`, then `<repo>/<file>`
(and before them `<file>` itself, when the model folder is the `<repo>` one). A vision projector whose name doesn't say
which model it is for, such as the `mmproj-F16.gguf` several repos have, is found only there, so that one model never
gets another's: put MedGemma's in `unsloth/medgemma-1.5-4b-it-GGUF/`.

A folder that contains a `models/` directory (the ComfyUI folder itself) is searched there too. Fornax4j only reads model
folders. It never writes to them or deletes anything from them.

## Gated repos

Some repos, such as `Lightricks/LTX-2.5`, ask you to accept their terms before you can download from them. Accept the
terms on the repo's page while signed in to Hugging Face, then create a token (Settings, Access Tokens; read access is
enough). Give the token to Fornax4j in one of these ways:

- set `HF_TOKEN` (or `HUGGING_FACE_HUB_TOKEN`, its older name, which Fornax4j reads after it, as `hf` does);
- run `hf auth login`, which saves it where Fornax4j looks for it (`HF_TOKEN_PATH`, else `$HF_HOME/token`, else
  `$XDG_CACHE_HOME/huggingface/token`, else `~/.cache/huggingface/token`);
- pass it to the builder: `FornaxHub.builder().token("hf_...").build()`, or `.token("hf_...", "the app's settings")` to name
  where it came from;
- or, for a token that may change while the app runs, as its settings change it, a supplier:
  `.token(settings::hfToken, "the app's settings")`. Each request to the Hub asks it for the token (null or blank: none),
  so a new token is used from the next request on, with the same hub. It is called on the threads that download, so it
  must be quick and must not throw.

Without a token, or with a token that has not accepted the terms, the pull fails with `HubException` (reason
`ACCESS_DENIED`). The message names the repo and the page where you accept its terms, and where the token came
from, if one was sent and Fornax4j knows. `ModelSet.gated()` tells an app
in advance which models need a token, and `FornaxHub.sendsToken()` whether the hub sends one at all. The Hub refuses a
mistyped, expired or revoked token with the same reason even for a public repo.

The token is sent to the Hub's own host only. It is not sent to the CDN that the Hub redirects downloads to.

## Evicting a model

<!-- snippet: Models#evict -->
```java
EvictionPlan plan = hub.planEviction(flux);
plan.files();    // what it would delete, and plan.bytes() their size
plan.breaks();   // other downloaded models that would lose a file: name them, and ask
Eviction e = hub.evict(flux);
e.bytesFreed();
e.kept();   // parts left in place because another model on disk uses the same file
```

`evict` removes the set's files from the Hugging Face cache: the file's entry in every snapshot of its repo, then the
blob that entry pointed to (for a pinned file, the blob of its sha256, even where the entry is a copy), and any partial
download of it or copy a stopped pull left. A part that more than one repo publishes is removed only
from the repo it was found in (the one `find` and `status` report): evicting `qwen-image` removes its text encoder
from the Qwen-Image repo, and leaves the copy in the HunyuanVideo repo, which other tools may use. It keeps:

- a blob that another snapshot entry still points to;
- a file that another model set on disk also uses. Evicting ACE-Step turbo keeps the VAE and text encoder that ACE-Step
  XL turbo also needs, if XL is downloaded. "Other model sets" means the catalogue's, or the ones you pass to
  `evict(set, others)`;
- a file that another pull is downloading right now.

A file is kept for another model only while that model has files of its own on disk. A model all of whose files this
one shares loses them: ACE-Step turbo's are all in ACE-Step, so evicting ACE-Step leaves turbo to be pulled again, and
two models that share every file can still be removed. `planEviction` says beforehand what `evict` would delete and,
in `breaks()`, which models complete on disk would lose a file, deleting nothing; `fornax rm` names them and asks.

When a repo has no snapshots or blobs left, its folder is removed. Files in model folders are never deleted.

## The catalogue

`ModelCatalog` lists the models Fornax4j's examples, the CLI and Fornax4j Studio use, so that all of them offer the same
models with the same files:

<!-- catalogue:kinds -->

| Kind | Sets |
|---|---|
| `CHAT` | `qwen3-0.6b`, `qwen3-4b`, `gpt-oss-20b` (about 12 GB), `qwen3-coder-30b` (about 18 GB), `hy-mt3-1.8b`, `hy-mt3-7b`, `deepseek-r1-8b`, `deepseek-r1-14b`, `deepseek-r1-32b` (about 20 GB), `gpt-oss-120b` (about 63 GB) |
| `VISION` | `qwen3-vl-4b`, `paddleocr-vl`, `glm-ocr`, `lightonocr-2-1b`, `medgemma-4b`, `ocria-1`, `qwen3.5-4b`, `qwen3.5-9b`, `gemma4-e4b`, `gemma4-26b` (about 18 GB), `qwen3.8-27b` (about 20 GB), `inkling-2-mini` (about 28 GB), `qwen4-35b` (about 34 GB) |
| `EMBEDDING` | `all-minilm-l6-v2`, `bge-small-en-v1.5`, `nomic-embed-text-v1.5`, `qwen3-embedding-0.6b`, `bge-m3` |
| `RERANK` | `qwen3-reranker-0.6b` |
| `SPEECH` | `kokoro`, `zonos3-mini`, `voxcpm2`, `lfm3-audio` |
| `TRANSCRIPTION` | whisper.cpp: `whisper-large-v3-turbo`, `whisper-base.en`; llama.cpp: `qwen3-asr-0.6b`, `qwen3-asr-1.7b`, `lfm3-audio-asr` |
| `IMAGE` | `flux2-klein` (about 12 GB), `flux3-klein`, `qwen-image` (about 30 GB), `qwen-image-edit` (about 50 GB), `z-image-turbo` (about 21 GB), `ernie-image-turbo` (about 13 GB) |
| `SONG` | acestep.cpp: `ace-step-turbo`, `ace-step`, `ace-step-xl-turbo`, `ace-step-xl` (about 11 GB); yue2.cpp: `yue2` |
| `VIDEO` | `ltx-2.5-distilled` (about 40 GB, gated), `ltx-2.5-dev` (about 40 GB, gated) |
| `DETECTION` | `grounding-dino-tiny`, `florence-2-base` |
| `SEGMENTATION` | `sam2.1-tiny`, `sam2.1-small` |
| `VAD` | `silero-vad` |

<!-- /catalogue:kinds -->

The table is written from the catalogue (`./gradlew syncCatalog`), and the [Models page](/docs/models/) lists each
model with its sizes, memory and license. `hy-mt3-1.8b` and `hy-mt3-7b` are chat models made for translation, and
`gemma4-e4b` hears audio too. `ace-step` and `ace-step-xl` have the 4B lyric LM, which writes a song's words.
`qwen3-asr-0.6b` and `qwen3-asr-1.7b` give text only, with no word times. The `EMBEDDING` sets are
text embedding models, which Fornax4j Server serves at `/v1/embeddings` and Java loads by name
([embeddings guide](/docs/guides/embeddings/)); Fornax4j Studio gets them only for a server. So is the `RERANK` set,
`qwen3-reranker-0.6b`, at `/v1/rerank` ([reranking](/docs/guides/embeddings/#rerank)). `grounding-dino-tiny` and the SAM 2.1
models run on ONNX Runtime. `silero-vad` (whisper.cpp) finds the speech in a recording for a Whisper transcription;
it isn't a model asked for on its own.

What each set's model can do is declared with it, known before anything is downloaded: `ModelCatalog.declared(set)`,
such as `TOOLS` for a chat model that calls tools, `THINKING` for one that reasons first, and what no file says
(`OCR`, `TRANSLATION`, `AUDIO_INPUT`). A chat model's are what its chat template gives, checked against the real GGUFs,
less what the model hasn't got. It is the one source for every listing: the Models page's Tools segment, a server's
`GET /v1/models` `capabilities` and `Fornax.models()`, and Fornax4j Studio's model list and Get models, which list
`"tools"` among a model's `capabilities` too. A GGUF outside the catalogue lists what llama.cpp reads from its template
once it is downloaded (`LlamaModel.templateTraits`).

`ModelCatalog.byName` also accepts Fornax4j Studio's ids, such as `image:flux2-klein`. A set's `license()` is filled in
where the weights' license limits what you may do with them or with what they make: YuE2 is CC BY-NC 4.0, MedGemma
comes with Google's Health AI Developer Foundations terms, and OCRia-1's license is not open source: only personal or
research use for organisations over US$2M in revenue or funding, and none in a service that competes with LlamaParse
or LlamaCloud. It is also filled in for the ONNX vision models: onnx-community's conversions of Grounding DINO and
SAM 2.1 state Apache-2.0, the original models' license.

Your own models are model sets too:

<!-- snippet: Models#custom -->
```java
ModelSet mine = ModelSet.of("my-model", ModelSet.Kind.IMAGE, "My model", "stable-diffusion.cpp",
        ModelSet.Part.of("diffusion_model", "me/my-model", "model.safetensors"),
        ModelSet.Part.of("vae", "Comfy-Org/flux2-dev", "split_files/vae/flux2-vae.safetensors"));
hub.pull(mine, PullListener.NONE);
```

A `Source` can pin a revision: `new ModelSet.Source(repo, file, "<40-character commit>")`. Without one, it uses `main`.
Give the file's sha256 at that commit as well, `new ModelSet.Source(repo, file, commit, sha256)`, and a download is
checked against it, and the file already in the cache from another commit of the repo, with that hash, isn't downloaded
again.
The catalogue's models are all pinned so, so a download is the same file every time.

## Fine-tunes of a set

A community fine-tune of a catalogue model, such as a community LTX-2.5 fine-tune, usually ships the parts it changed
in a Hugging Face repo of its own, often in ComfyUI's layout (`split/diffusion_models/`, `split/text_encoders/`,
`split/vae/`, `split/latent_upscale_models/`, or Comfy-Org's `split_files/`) and in several precisions of each: GGUF
quants and fp8 or int8 safetensors. Fornax4j runs one as a set of its own, named by one string wherever a catalogue
alias goes (`FornaxHub.fetch`, `fornax pull`, a command's model, `fornax server -m`, a server's
`POST /v1/models/{id}/download`, and a request's `model` once it is pulled):

```text
<set>+<org/name>[@revision][:variant]       ltx-2.5-distilled+some/fine-tune:q8_0
```

<!-- snippet: Models#fineTune -->
```java
// a community LTX-2.5 fine-tune: its parts from its repo, at Q8_0; the rest from ltx-2.5-distilled
Map<String, Path> files = hub.fetch("ltx-2.5-distilled+some/fine-tune:q8_0", PullListener.logging());

// or assembled and checked first, keeping the base's own text encoder, then pulled
ModelSet tuned = hub.fineTune(FineTuneRef.parse("ltx-2.5-distilled+some/fine-tune:q8_0"), List.of("llm"));
hub.pull(tuned, PullListener.logging());
```

To find one, `hub.fineTunesOf(set, words, limit)` asks the Hub's model search for the repos whose card names the set's
diffusion model as their `base_model`, those whose name holds the words (null for any), most downloaded first, with
their downloads, likes, licence and whether they are gated. LoRAs and the catalogue's own repos are passed over, and
no repo is read: what a repo really holds is for its plan to say.

The set is put together from the repo's file list and the files' headers, before anything is downloaded:

- **Each part by its folder.** A part's role says which of ComfyUI's folders it is in (a VAE in `vae/`, a diffusion
  model in `diffusion_models/`, `unet/` or `checkpoints/`), at any depth. Two parts that share a folder, as LTX-2.5's
  video and audio VAEs do, are told apart by their headers. A repo without those folders has each file matched to a
  part by its header alone. No model's name is known to the matching, so it works for any multi-part image or video
  set: LTX-2.5, FLUX, Qwen-Image, Z-Image.
- **The variant picks a precision.** Where the repo has a part in several precisions, the variant (`q8_0`, `q4_k_m`,
  `fp8`, `int8`, `bf16`) picks the file of that precision, ignoring case (`fp8` isn't `fp8_scaled`), or, where no
  file is of it, those with it as a word of their names. Without one, or with one that a part in several precisions
  hasn't, `fineTune` and `fetch` fail and list every part with its variants and sizes, and whether it would come from the repo or
  the base; where two such parts share no variant, it lists the first's and keeps the base's for the rest. A part the repo has in one precision only is taken as it is. Where several files of a part are left that the variant doesn't tell
  apart (a spatial and a temporal upscaler, both bf16), the one whose header fits the base's part is taken; where none
  or more than one does, the pull fails, naming the part and its files, and the pull with `--keep` that takes the
  base's part instead. A projector (`mmproj-*.gguf`) beside a text encoder is never taken for the text encoder.
- **Choosing a variant.** `hub.offerFineTune(ref, keep, fit)` gives the diffusion model's variants as options, each
  with its plan, what pulling it would download, the whole set's bytes, and whether it fits as `fit` says (for this
  machine, `bytes -> MemoryCheck.fit("stable-diffusion", bytes + working)`), and recommends the largest that fits:
  what `fornax pull` lists. `hub.fineTuneOf(info, revision, variant)` tells a repo named
  alone as a fine-tune of the set whose diffusion model its card's `base_model` names.
- **Notes before the download.** `offer.notes()` gives the lines to show before a fine-tune is downloaded: the
  licence its card declares beside its base's ("not stated" where a card names none), and what a community fine-tune of
  the base's kind may do (`FineTuneOffer.riskNote(kind)`). Show them; they ask for nothing.
- **The rest is the base's.** A part the repo hasn't got comes from the base set. Every part the repo has replaces the
  base's, its text encoder too; `fornax pull ... --keep llm` (or `fineTune(ref, List.of("llm"))`) keeps the base's.
  A part of the repo's own that doesn't load for the base is never swapped for the base's unasked (the fine-tune may
  have retrained it): the refusal names the pull that keeps the base's for each such part, and says results may differ
  from the fine-tune as published. An offer's option gives it as `keepInstead()` (`Refusal.keep()` lists its roles).
- **Each part is checked.** Its header is read with an HTTP `Range` request (the token goes to the Hub, never to the
  CDN it redirects to) and held to the base's part, read from disk when the base is there: the same tensors, of the
  same shapes, whatever their precision or format (a GGUF's names without ComfyUI's `model.diffusion_model.` prefix,
  its dimensions in ggml's order, and ComfyUI's quantization scales are allowed for). A text encoder is held to the
  base's by its width and layers, as [another text encoder](/docs/guides/images/#another-text-encoder) is; a GGUF
  one that names its tensors as a safetensors file does, without llama.cpp's metadata, gives them by its tensors. An
  int8 part whose weights have no ComfyUI `.comfy_quant` config is refused, as the engine would read them unscaled. A part of
  another shape fails the whole set, naming the file, the part and the first tensor that differs; nothing is
  downloaded until every part fits. A GGUF part's tensor names are held to what the set's engine takes (159 bytes for
  stable-diffusion.cpp, which LTX-2.5's 78-byte names fit), and one with a longer name is refused as too long.

A pull pins the set: the revision (default `main`) resolves to its commit, and each part to its sha256. It is kept as
a small JSON manifest in your account's data folder, `~/.local/share/fornax/sets` (`~\AppData\Local\fornax\sets` on
Windows), for every app: the shared server, `fornax`'s commands, `Fornax.open` and a server of an app's own alike,
but that the shared server and `fornax`'s commands keep theirs in the `sets` folder of the shared server's `data-dir`
when its [config](/docs/guides/shared-server-config/#the-keys) sets one (sets an earlier Fornax4j kept elsewhere: see
[below](#moving-fine-tune-sets-from-an-earlier-folder)). From then on its reference names it offline too:
`ModelCatalog.byName` and `hub.named` find it, `fornax list`, a server's `GET /v1/models` and `ModelCatalog.withSaved()`
list it beside the catalogue's sets, titled after its base, repo and variant ("LTX-2.5 22B distilled, some/fine-tune
Q8_0 (fine-tune)"), and `fornax rm` or `hub.evict` removes its files and its manifest, keeping the base's files while the
base has files of its own on disk. A pull of the same reference again resolves the revision again, and replaces it,
with the roles that pull keeps: give `--keep` again to keep them (`fornax list` shows the pull to repeat).
A pulled fine-tune can also have a short name, recorded in its manifest: `hub.nameFineTune(set, asked)` gives it the
name asked for, else the one it has, else its repo's name made unique (`fornax pull` and Studio's pull name every
fine-tune they pull, `--as` asking for one, and Studio's Models lists each by it). `ModelCatalog.byName` and
`hub.named` find the set by it, as by its reference; `hub.fineTuneName(set)` says it; `hub.fineTuneNameRefusal(name, ref)` says why a name can't be one before anything is
downloaded. Evicting the set drops the name with its manifest.
A pull that can't save the set there (a read-only `sets` folder) fails, saying so; running a fine-tune whose files are
on disk never needs to write there: a manifest already as it is isn't written again, and one that can't be written is
only logged.

No app's `FORNAX_HOME`, `-Dfornax.home`, `XDG_DATA_HOME` or `HOME` moves that folder: see
[the account's home](/docs/guides/shared-server-config/#the-accounts-home-on-each-os). install.sh moves the sets an earlier install kept in
`FORNAX_HOME` or under `XDG_DATA_HOME` there. An app that keeps its sets elsewhere names the folder to its hub,
`FornaxHub.builder().sets(path)`.

A fine-tune behaves as its base wherever Fornax4j keys behaviour on a set: its steps, guidance and reference images,
its video recipe (the distilled set's two stages), its capabilities and kind, and its chat defaults (MedGemma's
frequency penalty). `ModelCatalog.base(set)` gives the
catalogue set it is a fine-tune of. Its license is the base's, and the fine-tune's own, which its repo's model card
states, applies to its parts too.

### Moving fine-tune sets from an earlier folder

This is for you if Fornax4j warns about fine-tune sets in a folder where an earlier Fornax4j kept them: that it is
using them from there, or that it isn't. Up to 0.4.7, `-Dfornax.home`, `FORNAX_HOME` or `XDG_DATA_HOME` set to a value
that isn't a full path, such as `~/fx` or `fx`, named that folder: Fornax4j still finds the sets you pulled there while
your account's folder has none, but a later release stops looking there. Up to 0.4.8, a full-path `FORNAX_HOME` or
`-Dfornax.home` kept them in its `sets/`: neither moves the sets now, and Fornax4j reads those the same way, while your
account's folder has none (running install.sh again moves its own install's). And since
[#1275](https://github.com/liberation-data/fornax4j/issues/1275), the shared server keeps its sets in its `data-dir`'s
`sets` when a `shared-server.properties` sets `data-dir`, and on Windows your account's sets are in
`~\AppData\Local\fornax\sets`: sets in `~/.local/share/fornax/sets` (`~\.local\share\fornax\sets`), where they
were kept before, are read the same way while the new folder has none. Either way, move them. The warning names both folders. To move them:

1. Stop Fornax4j: every app, server, Studio and `fornax` command using it. One still running keeps using the old
   folder until it restarts.
2. If the new `sets/` holds a `.names.lock` file, delete that file first: it is a lock a pull leaves behind, not a
   set, and the old `sets/` may have one too.
3. Check for sets of the same name before moving. A file of the same name in both `sets/` is the same fine-tune
   reference, pulled at both places, perhaps pinned to another commit or given another short name: compare their
   `commit` and `name`, keep the one you want, and delete the other.
4. Move the contents of the old `sets/` into the new `sets/`, making the new folder if it isn't there: on macOS, drag
   them across in Finder; on Linux, in your file manager; on Windows, in File Explorer.

The next run uses the new folder and logs nothing, and `fornax list` lists the sets. The old folder, once empty, can
be deleted.

## Trusting a model file

A model file is read by native code in your process, so trust it as you would a native library: a file from a source
you don't know can end the process. Two things protect you:

- **Pin what you load.** A revision that is a commit, `owner/repo@<commit>` or `new ModelSet.Source(repo, file, commit)`,
  fixes the file's contents, and each download is checked against the hash the Hub gives for it. Without a revision, a
  model follows the repo's `main`, which the repo's owner can change; the catalogue's sets do too.
- **Load files you don't trust in a worker.** With [isolation](/docs/guides/isolation/), the worst such a file can do is
  fail its own call, and the next call starts a new worker. A worker runs as your user, with your files and network:
  it contains a crash, and it isn't a sandbox.

A server that loads models its callers name, as [`fornax-server --allow-downloads`](/docs/guides/openai-server/#models)
does, should run them in workers unless you trust every caller. Fornax4j Server serves every GGUF model in its
Hugging Face cache, so with GGUFs there from repos you don't trust, run it in workers too, or give it a cache of its
own (`HF_HUB_CACHE`).

## Settings

| Setting | |
|---|---|
| `HF_HUB_CACHE`, `HF_HOME` | where the cache is: `HF_HUB_CACHE`, else `$HF_HOME/hub`, else `$XDG_CACHE_HOME/huggingface/hub`, else `~/.cache/huggingface/hub`, as `hf` has it. `FornaxHub.builder().cacheRoot(path)` overrides them |
| `-Dfornax.modelDirs`, `FORNAX_MODEL_DIRS` | model folders searched after the cache |
| `HF_TOKEN`, `HUGGING_FACE_HUB_TOKEN`, `HF_TOKEN_PATH` | the access token for gated repos |
| `HF_ENDPOINT` | the Hub to download from (default `https://huggingface.co`), for a mirror. The shared server's is `hub-endpoint` in [its config](/docs/guides/shared-server-config/) instead |
| `HF_HUB_OFFLINE` | when set to `1`, a pull that needs the network fails at once with reason `OFFLINE`. The shared server's is `offline` in [its config](/docs/guides/shared-server-config/) instead |
| `-Dfornax.home`, `FORNAX_HOME` | `FORNAX_HOME` is where install.sh puts Fornax4j's versions (default `~/.local/share/fornax`; `XDG_DATA_HOME` no longer moves it), taken only as a full path, as the installer takes it: no `~`, nothing relative. Neither moves the [fine-tunes](#fine-tunes-of-a-set) pulls assemble, which every app keeps in your account's data folder (`~/.local/share/fornax/sets`, `~\AppData\Local\fornax\sets` on Windows; [the account's home](/docs/guides/shared-server-config/#the-accounts-home-on-each-os)): sets an earlier Fornax4j kept where such a value pointed are named in a warning that links [moving them](#moving-fine-tune-sets-from-an-earlier-folder). `FornaxHub.builder().sets(path)` names another folder for an app's own hub |
