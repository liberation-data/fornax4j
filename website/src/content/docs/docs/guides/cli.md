---
title: The fornax command
description: Fetch models with fornax pull, see what is on disk, chat with a language model, make images, video clips, songs and speech, transcribe audio, ask about images and serve models over an OpenAI-compatible API from a terminal, and how fornax is installed and launched.
---

`fornax` is Fornax4j's command-line tool. It fetches models into the Hugging Face cache and runs them without any code:

```sh
fornax pull qwen3-4b                                 # an alias from Fornax's catalogue: every file the model needs
fornax chat qwen3-4b "Write a haiku about a fornax"
fornax image flux2-klein "a brick kiln at dusk"      # like chat, downloads the model first if it isn't in the cache
fornax video ltx-2.5-distilled "a fox in the snow at dusk"   # a clip with sound, as clip.mp4
```

## Installing it

- **Nothing to install, with [JBang](https://www.jbang.dev)**. JBang runs the `fornax` command from
  Maven Central, with the natives for your platform, on a Java 22 or newer that it fetches if you have none:

  ```sh
  jbang fornax@fornax4j chat qwen3-4b "Write a haiku about a kiln"
  jbang image@fornax4j flux2-klein "a brick kiln at dusk"      # also song@, speak@, transcribe@, see@ and server@
  ```

  `jbang app install fornax@fornax4j` puts it on your `PATH` as `fornax`. The aliases are in
  [jbang-catalog.json](https://github.com/liberation-data/fornax4j/blob/main/jbang-catalog.json), and run
  `org.fornax4j:fornax-cli`, which JBang can also run by those coordinates: `jbang org.fornax4j:fornax-cli:0.4.14 chat qwen3-4b`
  (add `--java 22+ -R--enable-native-access=ALL-UNNAMED`, as the aliases do).
- **With install.sh**, on Linux x86_64 or an Apple-silicon Mac, for a machine with no JBang, such
  as a server. It downloads the `fornax-cli` zip for your platform from the
  [GitHub release](https://github.com/liberation-data/fornax4j/releases), checks it against the release's `SHA256SUMS`,
  unpacks it into `~/.local/share/fornax` and links `~/.local/bin/fornax` to it. It needs no root and edits no shell
  startup file: if `~/.local/bin` isn't on your `PATH`, it prints the line to add. In one line:

  ```sh
  curl -fsSL https://fornax4j.org/install.sh | sh
  ```

  Or read it first:

  ```sh
  curl -fsSLO https://fornax4j.org/install.sh
  less install.sh      # press q to continue
  sh install.sh
  ```

  Releases after 0.4.9 sign their downloads with [minisign](https://jedisct1.github.io/minisign/), by Fornax4j's
  release key: each `fornax-cli` zip, `SHA256SUMS` and the [release manifest](/docs/sharing/#the-release-manifest)
  has a `.minisig` beside it on the release. The key, also in
  [`fornax4j-release.pub`](https://github.com/liberation-data/fornax4j/blob/main/fornax4j-release.pub):

  ```
  untrusted comment: minisign public key B65C5F3976113F2A
  RWQqPxF2OV9ctlwlyfWy16Pjj6AVjtQtmNb9ywEJl9t8q0cN8GE4h1ZU
  ```

  To check a download by hand, fetch its `.minisig` from the same release and run, with your download's name:

  ```sh
  minisign -Vm fornax-cli-<version>-linux-x86_64-vulkan.zip -P RWQqPxF2OV9ctlwlyfWy16Pjj6AVjtQtmNb9ywEJl9t8q0cN8GE4h1ZU
  ```

  It says `Signature and comment signature verified` and the trusted comment, which names the file and version
  (`file:fornax-cli-<version>-linux-x86_64-vulkan.zip version:<version>`); anything else, don't use the download.

  `fornax` runs on Java 22 or newer (`FORNAX_JAVA`, `JAVA_HOME`, or `java` on `PATH`). The script installs no Java:
  it checks for one, and if there is none it says how to get one (`sdk install java` with
  [SDKMAN](https://sdkman.io), `jbang jdk install 25`, or your package manager). On Linux the engines need the Vulkan
  loader and your GPU's Vulkan driver ([Installing GPU drivers](/docs/gpu-drivers/)): the script says which GPU it sees and whether either
  looks to be missing, and installs neither. It also fixes the folders `fornax server` keeps its
  [discovery file](/docs/guides/openai-server/#find-the-running-server-serverjson) in by default, which older versions
  made under your umask: `fornax` and `fornax/server` lose group and others' write, and it says which it changed.
  It touches nothing inside `server`: the server makes `hosts` and each machine's folder in it `700` itself. Where
  your shell set `HF_HOME` or `HF_HUB_CACHE`, or (on Linux) `XDG_DATA_HOME` held the shared server's folder, which no
  longer move the shared server, it writes `model-cache` or `data-dir` into your `shared-server.properties` and says
  so ([upgrading](/docs/guides/shared-server-config/#upgrading-from-048-or-earlier)). It
  records the install in `~/.local/share/fornax/install.json`, so that apps starting the
  [shared server](/docs/guides/fornax-api/#join-the-shared-server) find it, and the server says
  `"installed": "install.sh"` in `GET /v1/info`:

  ```json
  {
    "format": 1,
    "launcher": "/home/jo/.local/share/fornax/fornax-cli-0.4.14/bin/fornax",
    "version": "0.4.14",
    "installedBy": "install.sh",
    "installedAt": "2026-12-23T01:02:03Z"
  }
  ```

  The launcher is the installed version's own, by its real path, not `current`. The record says no compatibility line:
  `CompatibilityLine.of(version)` gives it. The file is `644`, as nothing in it is secret; apps take it only when no one
  else could change it or a folder above it. Run it again to update, which rewrites the record;
  `FORNAX_VERSION=0.4.14` installs that release, and `FORNAX_HOME` and `FORNAX_BIN_DIR` move the two folders
  (`FORNAX_HOME` is ignored unless it is a full path, and install.sh says so). `FORNAX_HOME` moves only the versions
  and `current`: the record stays in `~/.local/share/fornax/install.json`, naming the launcher in `FORNAX_HOME`, so
  apps that start the [shared server](/docs/guides/shared-server-config/) find the install. Fornax4j keeps fine-tune sets in your account's data folder (`~/.local/share/fornax/sets`), for every app; install.sh moves them there from an earlier `FORNAX_HOME` or `XDG_DATA_HOME` install.
  **If you installed with `FORNAX_HOME`, run install.sh once more after upgrading**, with the same `FORNAX_HOME`: an
  earlier install.sh wrote the record in `FORNAX_HOME`; the run writes the account's record naming your install,
  removes the old one, and moves your sets (or, when it can't rename them in one step, names them; nothing is
  deleted). `~` is your account's home from the
  user database (`getent passwd`, or `dscl` on macOS), never `HOME`: **setting `HOME` doesn't move the install**, so
  that every app on the account, whatever its own `HOME`, finds the same install and the same shared server. To put
  it elsewhere, set `FORNAX_HOME` and `FORNAX_BIN_DIR`; the record still goes in the account's `~/.local/share/fornax`.
  install.sh stops, saying why, when the user database gives no home for you, or one that isn't a full path, isn't
  there, can't be written or is `/`; it never falls back to `HOME`. `XDG_DATA_HOME` no longer moves the install:
  one an earlier install.sh made under it is still found by apps, and install.sh names it, with how to remove it
  ([the account's home](/docs/guides/shared-server-config/#the-accounts-home-on-each-os)). To uninstall, delete those two: `~/.local/share/fornax`, the record with
  it, and `~/.local/bin/fornax`, and the `FORNAX_HOME` folder and the `fornax` link in `FORNAX_BIN_DIR` if you set them (on macOS, also
  `~/Library/Application Support/fornax`, where `fornax server` saves its pins).
- **With Fornax4j Studio:** choose **Install fornax command** from Studio's menu.
  Studio writes a `fornax` launcher into a folder on your `PATH` (`~/.local/bin` on Linux; `/usr/local/bin`, or
  `~/.local/bin`, on macOS). That `fornax` runs on Studio's own Java and engines, so it needs nothing else installed.
- **From source**, for a machine without a desktop, such as a server. It needs JDK 25 to build and Java 22 or newer to
  run (`JAVA_HOME`, or `java` on `PATH`):

  ```sh
  git clone https://github.com/liberation-data/fornax4j.git && cd fornax4j
  native/build.sh vulkan               # the engines, or skip this and add -Pfornax.cli.nativesVersion=0.4.14 below
  ./gradlew :fornax-cli:installDist      # -> fornax-cli/build/install/fornax-cli/bin/fornax and lib/
  export PATH="$PWD/fornax-cli/build/install/fornax-cli/bin:$PATH"
  ```

  The distribution's `lib/` holds the Fornax4j jars and the natives jar for each platform built in `build/native/`.
  `-Pfornax.cli.nativesVersion=0.4.14` takes this platform's natives jar from Maven Central instead. Copy the
  `fornax-cli` folder anywhere; `bin/fornax` can also be reached through a symlink.

`fornax info` shows which Java, engines and cache it uses (and, on a `Config` line, a
[`shared-server.properties`](/docs/guides/shared-server-config/#which-one-wins) of yours that isn't read, as the
machine's doesn't allow it), and the devices models would run on: its Backend line names
each device ggml lists, with its backend, driver (Vulkan's, where it can be told) and memory, such as

```
Backend   AMD Radeon 8060S Graphics (RADV STRIX_HALO) (Vulkan, radv Mesa 26.2.8, 70 GB)
          AMD RYZEN AI MAX+ 395 w/ Radeon 8060S (CPU, 130 GB)
```

It loads the engine library to list them, which starts the GPU's runtime, but loads no model. When there is no library,
or it can't list them, the line names the backend from the library's folder or natives jar instead, and says why.

## When a model may not fit

Before a command loads a model, it compares the model's size with the memory that is free.

- **It can't fit:** a language model is refused when the layers it must put on the GPU are more than the machine has, or
  more than is free now. `--force` loads it anyway, and `FORNAX_MEMORY_CHECK=off` turns the check off. With `--gpu-layers`
  it isn't refused: layers on the CPU are read from the file as they're needed.
- **On a Mac, more than is free now is a notice:** macOS counts the pages of a model file Metal has mapped as in use,
  though it gives them up when they're wanted, so what reads as free may be less than a model can have. A model over
  it is loaded, with a notice that says so; only one over all the Mac's memory is refused.
- **It probably won't fit, or may not:** the command says so, with what its figure is made of, and goes on. "Probably won't"
  is for a language model whose GPU layers would fit, but are well over what is free once its estimated KV cache is added,
  and only for common architectures, where the estimate should be about what is allocated. "May not" is for anything closer or
  less well known. They are judgements, not measured odds. Image, song and Whisper models only ever get "may not", as how
  much of them is in memory at once isn't known beforehand. Nor is what a large image takes while it is made, so a model
  that loads can still run out later.
- **It may not fit on the graphics card:** beside a card with memory of its own, the two memories are added up for what is
  refused, as what doesn't fit on the card may run from the system's, and slower. A model that wants more than is free on
  the card has a notice that says so; with `--gpu-layers` there is none, as what goes there isn't known. If the kind of
  GPU can't be read, it counts as a card, and any notice says that.
- **It can't tell:** free GPU memory is read on AMD GPUs on Linux, and on Macs. Elsewhere, or where a
  setting such as `FORNAX_ALLOW_CPU` may keep the model off the GPU, the command says that it couldn't check, and goes on.

A download larger than the machine's memory is noted, and goes on. `fornax server` and `--engine jitllm` don't check yet.

## Fetching models

```sh
fornax pull flux2-klein                                   # three files, from three repos
fornax pull flux3-klein --with pup                        # and an optional part: FLUX 3 Image Klein's prompt upsampler
fornax pull unsloth/Qwen3-4B-Instruct-2507-GGUF           # lists the repo's GGUF models and asks which
fornax pull unsloth/Qwen3-4B-Instruct-2507-GGUF:Q4_K_M    # a quant by its tag
fornax pull Qwen/Qwen3-0.6B-GGUF Qwen3-0.6B-Q8_0.gguf README.md
fornax pull some/repo '*.json' --revision v1.0            # globs match paths in the repo
fornax pull some/repo@v1.0:Q8_0                           # a revision in the reference itself
```

`org/name[@REV][:TAG]` is the same reference `new LlamaModel("org/name:TAG")` and `FornaxHub.fetch` take, so a model
your code names can be fetched ahead of time with `fornax pull` and the same string. One difference: with no `:TAG`,
`fornax pull` lists the repo's GGUF models to choose from, where the code takes the repo's only one. Another: a part
of a ComfyUI model set (below) that your code names for an engine's per-file option (`DiffusionModel`'s `vae_path`,
or `fornax image --text-encoder`) is downloaded by the engine when it loads, but `fornax pull` refuses it; to fetch one ahead of time, use
`hf download <repo> <file>`, which puts it in the same cache.

A file in one of ComfyUI's model folders (`diffusion_models/`, `text_encoders/`, `vae/` and the others, at any depth,
as a fine-tune's `split/` layout has them) is one part of a model set, which runs only beside the set's other parts.
`fornax pull` and `FornaxHub.fetch` refuse it before downloading anything, and the list of a repo's models leaves such
files out; one already in the cache, fetched by an engine's per-file reference, is used as it is. Image and video models run as the catalogue's sets. A file in `checkpoints/` or `LLM/` is a whole model, so
is taken as any other. Where the repo's model card names the repo a catalogue set's diffusion model comes from as its
`base_model` (a fine-tune of LTX-2.5 names `Lightricks/LTX-2.5`; a repo the set takes only its text encoder or VAE
from is no base), `fornax pull some-org/ltx-2.5-finetune` pulls it as a fine-tune of that set (the first such set,
the others named), as below.

An alias is a model set from [the catalogue](/docs/guides/models/#the-catalogue); `fornax` with no arguments lists
them. `fornax pull` downloads with [`FornaxHub`](/docs/guides/models/): into the Hugging Face cache, in the layout
`hf download` uses, so `fornax`, `hf`, Fornax4j Studio and your own app share one copy of each file. Which cache:
the shared server's, found as the shared server finds it, so it serves what you pull: the `model-cache` a
[`shared-server.properties`](/docs/guides/shared-server-config/) names, else `~/.cache/huggingface` under your
account's home. `HF_HUB_CACHE`, `HF_HOME`, `XDG_CACHE_HOME` and `FORNAX_HOME` don't move it, nor the fine-tune sets
(the account's, `~/.local/share/fornax/sets`, `~\AppData\Local\fornax\sets` on Windows): when one of them names
another place, the command warns once, as the shared server does ([the CLI's own commands](/docs/guides/shared-server-config/#the-clis-own-commands)). `fornax pull`, `list` and
`info` each say which cache, and why. To fill a cache of an app's own instead, use `hf download` with its `HF_HOME`.
Files already in the cache, or in a [model folder](/docs/guides/models/#model-folders) (the shared server's
`model-dirs`), are used as they are. An interrupted download
resumes; each file is checked against its hash (for an alias, the one the catalogue pins it to). The progress line
shows each file's bytes, the download rate and the time left.

When it is done, a `Try it:` line names a command that runs what was pulled: `fornax chat` for a language model,
`see`, `image`, `song`, `speak` or `transcribe` for the others, and `fornax server -m` for an embedding model, a
reranker or a video model, which only the server runs. One GGUF from a repo gets the hint of the catalogue set that
uses it, of whatever kind; one no set uses gets what its header says it is, as the server reads it: `fornax chat`
only for a language model llama.cpp's chat path loads (a header with a tokenizer, of no image, video or
text-to-speech model's architecture, and not a text-to-speech model on a chat model's architecture: one whose model card
tags say `text-to-speech` and not chat). For such a file of a chat, embedding, reranking or stem-separation model,
a second line names the server's route for it by the same reference: a Fornax4j Server using this cache lists it in
`GET /v1/models` and serves it without `-m` or a restart (not after `--kind`, which a server doesn't read).
Where no command runs it (an object detector), there is no `Try it:` line;
a GGUF
that is no model to run on its own (an encoder that other models use, an image or video model's weights no set uses, a
text-to-speech or speech-recognition model's language model, or one whose header doesn't say) gets a line saying what it is instead, and one
whose header can't be read a line saying Fornax4j can't tell. None is taken for a chat model. A language model whose
model card (pulled with it, into the same snapshot) says it is a text encoder for image models gets
`Try it: fornax image <model> "…" --text-encoder <org/name:TAG>`, naming the image models whose own encoder has its
shape, or a line saying it fits none ([Another text encoder](/docs/guides/images/#another-text-encoder)).

What a repo's model is for is told from its files, in this order: the catalogue set that uses the file; the GGUF's
header, and a projector beside it that makes speech or only hears it (in the GGUF's folder or, in the cache, any folder
above it in its repo; in a folder of your own, only when it holds that one model); for a file that isn't a GGUF, the repo's own description in the files pulled beside it (diffusers'
`model_index.json`, or `config.json`'s `architectures`). Nothing is stored: `fornax list`, the server and Fornax4j
Studio read it again each time, so a file pulled before lists by what it is now. Detection is the default and
`--kind` is never needed, but for a repo it tells wrongly, `--kind KIND` (`chat`, `vision`, `embedding`, `rerank`,
`speech`, `transcription`, `image`, `song`, `video`, `detection`, `segmentation` or `vad`) overrides it for that pull's `Try it:`
line:

```sh
fornax pull some/Odd-GGUF odd-Q8_0.gguf --kind chat
```

Some aliases have optional parts, which `fornax pull <alias>` leaves out: `flux3-klein`'s prompt upsampler, `pup`
([The prompt upsampler](/docs/guides/images/#the-prompt-upsampler)), is pulled only with `--with pup`. The model works
without them, and `fornax list` shows each under its model, downloaded or not.

A community fine-tune of a multi-part image or video set, such as a community LTX-2.5 fine-tune, is pulled as a set of
its own: the parts its repo has, the base set's for the rest.

```sh
fornax pull some/fine-tune                                      # its card names LTX-2.5: a fine-tune of ltx-2.5-distilled
fornax pull ltx-2.5-distilled+some/fine-tune                    # the same, naming the set
fornax pull ltx-2.5-distilled+some/fine-tune:q8_0               # its parts at Q8_0, the rest from ltx-2.5-distilled
fornax pull ltx-2.5-distilled --from some/fine-tune --variant q8_0 --keep llm   # the same, keeping the base's text encoder
fornax video ltx-2.5-distilled+some/fine-tune:q8_0 "a fox in the snow"          # then run it by the same name
```

The repo's files are matched to the set's parts by ComfyUI's folders (`split/diffusion_models/`, `text_encoders/`,
`vae/`, `latent_upscale_models/`, at any depth), or by their headers where it has none; the variant (`q8_0`,
`q4_k_m`, `fp8`, `int8`, `bf16`, ...) picks a part the repo has in several precisions. Each part's header is checked
against the base's before anything is downloaded, and one of another shape is refused by name: the file, the part and
the first tensor that differs. `--keep ROLE,...` takes the base's part for those roles (`fornax pull` prints each
role and where it comes from). The pull pins the repo's commit and each file's sha256 and keeps the set, so the
reference names it from then on, offline too: `fornax list` shows it under its kind, `fornax image`, `fornax video` or
`fornax server -m` runs it with the base's defaults, and `fornax rm <reference>` removes it.

The pull also gives the set a short name to type in place of its reference, and its last lines say so:

```
🔥 ready as "ltx-2.5-finetune"
→ fornax video ltx-2.5-finetune "a fox in the snow at dusk"
```

The name is the repo's (`some-org/ltx-2.5-finetune` is `ltx-2.5-finetune`), made unique with the variant, then a
number, where another set has it; the same set pulled again keeps its name; `--as NAME` picks your own (lower-case
letters, digits, `.`, `_` and `-`), checked before anything is downloaded. A set has one name: `--as` replaces the one
it had. The name works wherever the reference does (every command, `fornax server -m`, the API's `model`, Fornax4j
Studio), `fornax list` shows it beside the reference, and `fornax rm <name>` removes the set as `fornax rm <reference>`
does: its files, except those the base or another set on disk still uses, and its name. The name, or the reference,
pulls it again. Where the name can't be written (a `sets` folder that can't be written now), the pull says so and ends
ready as the reference.

Without a variant, the pull offers the diffusion model's: each with its size and whether the whole set
fits this machine's memory now (with a video set's working memory), `✓` fitting, `⚠` with little room left, `✗`
too large or not loadable for this model, and which are downloaded already. At a terminal, Enter takes the largest
that fits, or type another; then the plan (each part, its precision and size, the fine-tune's or the base's, and what
is already downloaded), two notes, and `Download 8.9 GB? [Y/n]`. Piped, or with `--yes`, it takes the largest that
fits and says so, and downloads without asking. Where none fits, Enter cancels at a terminal; piped or with `--yes`,
the pull fails, naming the pull that takes one anyway. `:VARIANT` or `--variant` skips the choice.

A variant whose own text encoder or VAE doesn't load for the base is marked `✗` with the reason. The base's part is
never taken in its place unasked: some fine-tunes retrain their text encoder, so it wouldn't be the fine-tune as
published. Below it is the one pull that takes the base's instead, such as
`→ use the base's text encoder instead: fornax pull ltx-2.5-distilled+some-org/ltx-2.5-finetune:q8_0 --keep llm`,
with a note that results may differ from the fine-tune as published.

The two notes come before every fine-tune's download, `⚠` in front at a terminal. They are information, not a question:
with `--yes` or piped they are printed once and the pull goes on.

- **The licence.** A fine-tune can carry different terms from its base (no commercial use, say). The note names the
  licence the repo's model card declares (its `license:`) beside the base's, and says "not stated" where a card names
  none.
- **What a community fine-tune may do**, by the base's kind. Language models: "Community fine-tunes can follow
  instructions hidden in web pages, files or tool output more readily than the original. If it uses tools, keep its
  permissions narrow." Image, video and audio models: "Community fine-tunes can make content the original wouldn't."

[Fine-tunes of a set](/docs/guides/models/#fine-tunes-of-a-set) has the details.

A gated repo (`ltx-2.5-distilled`, for one) needs its terms accepted on its huggingface.co page and a token in the
shared cache's `token` file, the one the shared server reads ([the token](/docs/guides/shared-server-config/#the-hugging-face-token)):
`hf auth login` writes it there for the default cache, `HF_HOME=<model-cache> hf auth login` for one of your own.
`HF_TOKEN` isn't read; `fornax info` names the file.
Without them, the pull stops with a message that names the repo and what to do.
With `HF_HUB_OFFLINE=1`, `fornax pull` touches no network: an alias stops at the first file not already on disk, and
a repo (`org/name`) stops at once, as listing its files needs the Hub.

```sh
fornax list            # each alias: downloaded, partly downloaded or not; sizes; its optional parts; other GGUF models in the cache, each with what its header says it is
fornax rm flux2-klein  # delete a model's files from the cache (its optional parts' too), keeping any another downloaded model uses
fornax rm ace-step --dry-run   # list each file it would delete, and each model it would break
fornax rm unsloth/Qwen3-4B-Instruct-2507-GGUF:Q4_K_M   # a model pulled by reference; org/name alone removes the repo's every file
```

A model whose files are all another's (`ace-step-turbo`'s are all in `ace-step`) would lose them when that one is
removed. `fornax rm` names it and asks first; without a terminal it refuses, and `--yes` removes them anyway.

### fornax models import

```sh
fornax models import all-minilm-l6-v2 ./models/all-MiniLM-L6-v2.Q8_0.gguf          # a model file you have, into the cache
fornax models import all-minilm-l6-v2 ./models/all-MiniLM-L6-v2.Q8_0.gguf --pin    # and pinned in the running server
```

`fornax models import <model> <file>` puts a model file you already have (one an app ships, say) into the cache, so
nothing downloads it again. `<model>` is a catalogue id or a pinned reference to one of its files
(`org/name@<commit>:<file>`), and the file is placed only if its sha256 is the one Fornax4j's catalogue pins; else it
stops, with nothing left in the cache. The file is cloned where the cache's file system can (a reflink on Btrfs or XFS,
a clone on APFS, which takes no room) and copied elsewhere; never hard-linked, so your file stays your own. When the
shared server runs, the import goes through it ([Importing a model file](/docs/guides/openai-server/#importing-a-model-file)),
and `--pin` pins the model there after; else it is done here, into the cache `fornax pull` fills, and `--pin` is
refused. It says what it found: `written`, `present` (in the cache already: nothing read), or `wrong` or `other`
(something else is in the file's place, left as it is; exit code 1, and `fornax rm <model>` then an import puts it
right).

[Bring any model](/docs/guides/bring-any-model/) walks through a model that isn't in the catalogue, from `fornax pull`
to running it. For one, the Hugging Face CLI (`hf download <repo> <file>...`) also works as a fallback:
both use the same Hugging Face cache, so `fornax` sees what it downloads, and the other way round. For a catalogue
model, prefer `fornax pull <alias>`: it fetches every file the model needs, at the commit the catalogue pins, where
`hf download` fetches `main`.

## Trying models

```sh
fornax chat qwen3-0.6b "What is 2+2?"     # one reply, streamed
fornax chat qwen3-0.6b                    # interactive: /reset clears the history, /exit quits
echo "Summarise this" | fornax chat qwen3-4b
fornax test qwen3-4b                      # load time, time to first token, tokens a second
fornax test flux2-klein                   # one 256x256 image in 4 steps
fornax test ace-step --seconds 5          # a short song
```

`<model>` is an alias, `org/name[@REV]:TAG`, `org/name:file.gguf`, `org/name` (when the repo has one GGUF model) or a
path to a `.gguf` file. `chat` and `test` download a model that isn't in the cache yet before loading it, with the same
progress line as `fornax pull`, and refuse one of another kind before downloading anything.

A reasoning model, such as Qwen3 or gpt-oss, thinks before it answers. llama.cpp's parser for the model's chat format
keeps that out of the answer, so `fornax chat` shows only the answer; `--think` shows the reasoning too, between
`<think>` tags, as it comes, and `--no-think` asks the model not to reason at all, where its chat template can turn
that off (Qwen3.5, Qwen3's hybrids). Qwen3.5 by its alias (`qwen3.5-4b`, `qwen3.5-9b`) is asked with thinking off
unless `--think` is given, as it can reason until `--max-tokens` runs out; a GGUF by path or reference is asked as
given, so add `--no-think` for one. `--effort low`, `medium` or `high` sets how long gpt-oss reasons.
`--frequency-penalty F` (-2 to 2) has the model repeat itself less; without it a model with its own default is asked
with that (MedGemma's 0.3, [A model's own defaults](/docs/guides/fornax-api/#a-models-own-defaults)), and 0 turns it
off. Other options:
`--system`, `--max-tokens`, `--temperature`, `--seed`, `--ctx`, `--gpu-layers` and `--engine jitllm`, which runs the
model on [jitllm](/docs/guides/jitllm/) instead of llama.cpp, with neither `--gpu-layers`, `--effort` nor `--frequency-penalty`
(`fornax chat --help`). Each turn reads only what is new since the last, the conversation's start kept; a
sliding-window model (gpt-oss, Gemma 2 to 4) does so with its window cache as large as its context, and
`--no-full-window-cache` trades that for less memory
([prompt reuse](/docs/guides/language-models/#a-prompt-that-starts-as-the-last-one-did)).

## Making things

```sh
fornax image flux2-klein "a brick kiln at dusk, a fox by the door"
fornax image flux2-klein "a fox" --width 768 --height 512 --steps 12 --seed 42 --out fox.png
fornax image qwen-image-edit "make it night" --ref kiln.png
fornax video ltx-2.5-distilled "a fox in the snow at dusk"                  # 1344x896, 49 frames with sound -> clip.mp4
fornax video ltx-2.5-distilled "the fox turns its head" --first fox.png --size 512x320 --frames 25 -o fox.mp4
fornax video ltx-2.5-distilled "the fox walks a circle in the snow" --first fox.png --last fox.png -o loop.mp4
fornax song ace-step-turbo "acoustic folk, fingerpicked guitar, warm male vocal" --lyrics words.txt --seconds 60
fornax song ace-step "upbeat synth pop about a robot"     # with its lyric LM, it writes the words too
fornax speak "Hello from Fornax"                          # kokoro, voice af_heart -> speech.wav
fornax speak "Good evening" --voice bm_george --out evening.wav
fornax speak --list-voices
fornax speak --speed 1.15 "Your table is ready"           # Kokoro paces itself; other models are stretched, pitch kept
fornax transcribe speech.wav                              # whisper-base.en: the text
fornax transcribe interview.wav --model whisper-large-v3-turbo --words   # start, end and word, a line each
fornax transcribe interview.wav --model qwen3-asr-0.6b    # text only, about twice large-v3-turbo's speed
fornax transcribe interview.wav --vad                     # only the speech: silence isn't heard as words
fornax see qwen3-vl-4b kiln.png                           # "Describe this image."
fornax see qwen3-vl-4b receipt.jpg "What is the total?"
```

Each is a thin wrapper over its engine (`DiffusionModel` for images and video, `AceStepModel` or `Yue2Model`, `TtsModel`,
`WhisperModel` or Qwen3-ASR's `LlamaModel`, and a vision `LlamaModel`), and `--help` lists its options. Like `chat`, these download a model
that isn't in the cache yet before loading it, with the same progress line as `fornax pull`. A model of the wrong
kind is refused before anything is downloaded, with the ones that fit: `fornax image qwen3-4b` says qwen3-4b is a
chat model and names the image models.

- **image** takes an image alias (`flux2-klein`, `flux3-klein`, `qwen-image`, `qwen-image-edit`, `z-image-turbo`, `ernie-image-turbo`) and draws
  1024x1024 in 20 steps (8 for Z-Image Turbo and ERNIE-Image-Turbo, 16 for FLUX 3 Image Klein), at the guidance the model is tuned for (4.0 for FLUX.2
  [klein], 2.5 for Qwen-Image, 1.0 for FLUX 3 Image Klein and the Turbos). Width and height are
  multiples of 16. `qwen-image-edit` edits the image given with `--ref`, at that image's size unless told otherwise;
  `flux2-klein` and `flux3-klein` may have one to compose from, and the other image models refuse a `--ref` rather than drop it.
  The seed is random unless given, and printed, so a good image can be made again. The prompt may be at most 4000
  characters, as a server takes. `--text-encoder` loads another text encoder in place of the model's own (a path, an
  `org/name:TAG` reference or a chat model's alias), checked first against the one the model was trained with
  ([Another text encoder](/docs/guides/images/#another-text-encoder)). `--upsample` (`flux3-klein`) has the model's
  prompt upsampler rewrite the prompt into a detailed caption first, prints it, and draws with it; it must be pulled
  first with `fornax pull flux3-klein --with pup` ([The prompt upsampler](/docs/guides/images/#the-prompt-upsampler)).
- **video** takes a video alias (`ltx-2.5-distilled`, `ltx-2.5-dev`) or a fine-tune of one, renders in this process
  (no server) by the same recipe a server and Studio use, and writes an H.264 mp4 with the model's soundtrack, which
  needs ffmpeg (it is looked for before anything is downloaded). `ltx-2.5-distilled` drafts at `--size` (default
  672x448) in 8 steps and refines that to twice the size, so the default clip is 1344x896; `ltx-2.5-dev` makes one
  pass of 20 steps at a guidance of 3, at `--size`. `--frames` is 8n + 1 (default 49, about 2 seconds at 24 fps), and
  `--first` starts the clip from a picture, cropped to its shape; `--last` ends it on one, taken the same way, with a
  first frame or without (the same picture for both makes a loop). The size, frames, rate and prompt are checked as a
  server checks them. On a terminal it shows the stage, the step and about how long is left; Ctrl+C stops it between
  steps, writing nothing. The memory check counts what a clip takes besides the files, about 6 GB at the default
  size ([Video](/docs/guides/video/)).
- **song** takes a song alias and a description of the style: genre, instruments, voice, mood. `--lyrics` reads the
  words from a file (`-` for stdin), with section tags such as `[Verse]` and `[Chorus]`. Without it, `ace-step`
  and `ace-step-xl` (which have the 4B lyric LM) and `yue2` write their own words, and `ace-step-turbo` and
  `ace-step-xl-turbo` make an instrumental. ACE-Step takes a description of at most 2048 characters and lyrics of
  at most 8192. 30 seconds unless `--seconds` says otherwise. YuE2's weights are
  CC BY-NC 4.0: no commercial use of them or of what they make.
- **speak** uses `kokoro` and its first voice, `af_heart`, unless `--model` and `--voice` say otherwise; without text
  it reads stdin. `zonos3-mini` has British and Irish English voices among its 27 (`--list-voices`); `voxcpm2` has
  none, and takes a description of one in parentheses before the text: `fornax speak --model voxcpm2 "(A warm
  Australian woman)G'day."`. A TTS model that isn't in the catalogue loads by reference or path with its `--mmproj`:
  `fornax speak --model ggml-org/tiny-voca-GGUF:tiny-voca-F32.gguf --mmproj ggml-org/tiny-voca-GGUF:mmproj-tiny-voca-F32.gguf "Hi"`.
- **transcribe** reads a WAV at any rate (convert other formats first: `ffmpeg -i in.mp3 in.wav`) and prints the
  text, or with `--words` each word's start and end in seconds and the word, tab-separated. `whisper-base.en` hears
  English only; `whisper-large-v3-turbo` hears 99 languages (`--language` names one, else it is detected).
  `--model` also takes `org/name:file.bin` or a path to a whisper.cpp model. `--vad` has Whisper hear only the speech
  that voice activity detection (`silero-vad`, pulled first if need be) finds, so long silences are skipped rather
  than heard as words ([Silence, music and repeated lines](/docs/guides/speech-to-text/#silence-music-and-repeated-lines)).
  Or, for text alone, `qwen3-asr-0.6b`
  (30 languages, detected; about twice large-v3-turbo's speed at a slightly higher word error rate) or
  `qwen3-asr-1.7b`, through llama.cpp: they time no words, so `--words`, `--language` and `--vad` are refused with them, and
  audio over 4 minutes is cut at pauses and heard a piece at a time. `lfm3-audio-asr` (LFM3-Audio 2B; LFM Open
  License, not open source) is heard the same way, with its own prompt, and takes `--language`
  ([Which to use](/docs/guides/speech-to-text/#which-to-use)).
- **see** takes a vision alias (`qwen3-vl-4b`, `paddleocr-vl`, `glm-ocr`, `lightonocr-2-1b`, `medgemma-4b`, `ocria-1`,
  `qwen3.5-4b`, `qwen3.5-9b`, `gemma4-e4b`, `gemma4-26b`, `qwen3.8-27b`, `inkling-2-mini`, `qwen4-35b`), or a GGUF by
  reference or path with its `--mmproj`, an image (PNG, JPEG, BMP or GIF) and a question, and streams the answer as
  `chat` does, with `chat`'s options. Without a question it asks "Describe this image.", or for `paddleocr-vl` "OCR:" and for `glm-ocr`
  "Text Recognition:", which read the image's text out; `lightonocr-2-1b` is given the page alone and writes it as
  markdown. For `ocria-1` it asks "Transcribe this page in markdown.", and turns its thinking off, which
  OCRia-1 needs.

`image`, `video`, `song` and `speak` write to `--out` (`-o` for `video`): a file, which is written over, or a folder
(an existing one, or a name ending in `/`). Otherwise they write `image.png`, `clip.mp4`, `song.wav` or `speech.wav`
in the current folder, numbered
(`image-2.png`) rather than overwrite one an earlier run made. A wrong extension, or an input file that isn't
there, fails before any model loads. Timings and other notes go to stderr; stdout has only the file written, the
transcript or the answer, for scripts.

Set `FORNAX_VERBOSE=1` to see the engines' own logs.

At a terminal, fornax marks its lines so they're easier to scan: `✓` (green) for a thing done, `⚠` (yellow) for a
warning, `✗` (red) for a refusal or failure, and the command to run next in bold. Piped or redirected output stays
plain, exactly as without them (also when only stderr is redirected, as in `fornax image ... 2>log`), and so does a terminal under `NO_COLOR` (see [no-color.org](https://no-color.org)),
`TERM=dumb` or with `--no-color` on the command line (before any `--`). A terminal whose characters aren't UTF-8 gets `ok`, `!`, `x`
and `->` in place of the symbols. On Windows, colour is shown in Windows Terminal, or where `TERM` is set; the older console stays plain.

## Serving models

```sh
fornax server -m qwen3-4b                                 # http://127.0.0.1:54154/v1
fornax server -m qwen3-4b -m qwen3-embedding-0.6b --port 8080 --budget-gb 32
fornax server keys add laptop --file ~/.config/fornax/keys  # prints a new key, once
fornax server stop                                        # stops the shared server
fornax server --host 0.0.0.0 --keys ~/.config/fornax/keys  # reachable from other machines, with keys
```

`fornax server` serves models over an OpenAI-compatible HTTP API: chat completions (streaming, tool calls, JSON
schemas, images for a vision model), models, embeddings, images, speech, transcription, stem separation and songs. Point an OpenAI client's
base URL at it. The `-m` models are downloaded if need be and loaded first; a request may also name a catalogue
model already downloaded, or any GGUF model in the Hugging Face cache by `org/name:TAG` reference, which is loaded on
first use and kept loaded within `--budget-gb`. Any other is refused
(404) unless `--allow-downloads` lets requests name any model, downloaded on first use. A client may also download a model to the server's cache with `POST /v1/models/ID/download` ([downloading a model](/docs/guides/openai-server/#downloading-a-model)), unless `--no-download-route` turns that off. It listens on 127.0.0.1 only, and refuses web
pages unless `--cors` allows their origin. `fornax server keys add|revoke|list` manages the named keys that `--keys`
takes (or `--api-key K`, one key you choose). With `--exit-on-stdin-eof`, it stops when its stdin ends, for an app
that starts it as a child process with a pipe to its stdin ([run it as a child
process](/docs/guides/openai-server/#run-it-as-a-child-process---exit-on-stdin-eof)). With `--detach`, it goes on after
whatever started it ends, on Linux and macOS: the command waits until the server serves, prints its URL, then its
pid, and exits ([keep it running on its own](/docs/guides/openai-server/#keep-it-running-on-its-own---detach)).
`fornax server stop` stops the running server, the shared one unless `--data-dir` names another: once the server has
proved it holds its `server.json`'s token, it is asked to stop itself with that token ([`POST
/v1/shutdown`](/docs/guides/openai-server/#stop-it-post-v1shutdown)), and exits 0 as at Ctrl-C. The command exits 0
when it stopped or none was running, 1 when it wasn't stopped, saying why. With `--when-idle [--deadline M]` it
stops once nothing is under way, or after `M` minutes (60 by default), taking no new work meanwhile ([stop it once
idle](/docs/guides/openai-server/#stop-it-once-idle)). And with
`--progress-file F` it writes how far its start has got to `F`, for that app's bar ([show its
startup](/docs/guides/openai-server/#show-its-startup---progress-file)). With `--warm-up`, it runs one small request on
each `-m` model before it serves, so the first client's doesn't pay the engine's first-run costs ([warm the models
up](/docs/guides/openai-server/#warm-the-models-up---warm-up)). With `--load explicit`, a request loads
nothing: one for a model not loaded is a 409, and only `POST /v1/models/{id}/load` or `/pin` load one ([loading only
when told to](/docs/guides/openai-server/#loading-only-when-told-to---load-explicit)). The models pinned, and those downloaded or loaded by `org/name:TAG` reference, are
saved in `--data-dir` (by default `FORNAX_DATA_DIR`, else the shared server's: `data-dir` in
`shared-server.properties`, else `fornax/server` in the platform's data folder under the account's home, such as
`~/.local/share`; see [shared server config](/docs/guides/shared-server-config/)) and served and pinned again when it next starts ([load, unload and
pin](/docs/guides/openai-server/#load-unload-and-pin)). There too, once it is listening, it writes `server.json`, its
URL and a token it takes as a key, for other apps on the machine to find and share it; a second server for the same
data directory exits with code 3, naming the one running, and `--no-discovery` turns both off ([find the running
server](/docs/guides/openai-server/#find-the-running-server-serverjson)). See
[OpenAI-compatible server](/docs/guides/openai-server/) and its [API keys](/docs/guides/openai-server/#api-keys).

## The launcher

`bin/fornax` (and `bin/fornax.cmd` on Windows) runs `org.fornax4j.cli.Main` from three inputs. Each comes from
an environment variable, else from a value written into the launcher, else from a default:

| Input | Environment variable | Placeholder | Default |
|---|---|---|---|
| the `java` to run, Java 22 or newer | `FORNAX_JAVA` | `@FORNAX_JAVA@` | `$JAVA_HOME/bin/java`, else `java` on `PATH` |
| the folder of jars: `fornax-cli`, the `fornax-*` modules it uses and, for the engines, a `fornax-natives-<os>-<arch>-<backend>` jar | `FORNAX_CLI_LIB` | `@FORNAX_CLI_LIB@` | `../lib` next to the launcher, after following symlinks |
| the full path of a folder of native engine libraries, loaded before any natives jar | `FORNAX_LIBRARY_PATH` | `@FORNAX_LIBRARY_PATH@` | none |

`FORNAX_OPTS` and `JAVA_OPTS` add JVM options; the launcher always passes `--enable-native-access=ALL-UNNAMED`.

An app that starts the [shared server](/docs/guides/shared-server-config/) runs the installed launcher with none of
these, nor `JAVA_HOME`: the launcher's own placeholders, else its defaults, decide, whatever the app's environment says.
install.sh writes the Java it found into `@FORNAX_JAVA@`, so the shared server runs on it; a launcher with none written
in (installed before 0.4.9, or with no Java 22 or newer found) is given the app's `JAVA_HOME` until install.sh runs
again. On macOS the launcher exports `FORNAX_DYLD_LIBRARY_PATH` as `DYLD_LIBRARY_PATH`: the shared server's
`library-path` comes that way, as macOS takes `DYLD_*` out of `/bin/sh`'s environment.

An installer such as Fornax4j Studio renders the launcher by replacing each placeholder with an absolute path (or
leaving it, for the default) and writes the result, executable, into a folder on `PATH`. Studio's `fornax` points at
Studio's bundled Java, its jars and its engines, and uses the same Hugging Face cache as everything else.
