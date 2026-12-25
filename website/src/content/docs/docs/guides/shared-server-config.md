---
title: Shared server config
description: Where the shared Fornax4j Server keeps its data, finds its models and downloads them from, set for the machine or the account in shared-server.properties.
---

The [shared server](/docs/guides/fornax-api/#join-the-shared-server) is one per account on a machine, so where it
keeps its data (its pins, its `server.json`) and finds its models are settings of the machine and the account, never
of the app that happens to start it. An app with a home of its own (a sandbox, a per-app `HOME`) starts and finds the
same server as every other app. `shared-server.properties` sets those places, and the Hub it downloads models from,
for the whole machine or for one account.

## Where the file goes

| | Linux and others | macOS | Windows |
|---|---|---|---|
| The machine's (an administrator's) | `/etc/fornax4j/shared-server.properties` | `/etc/fornax4j/shared-server.properties` | `%ProgramData%\fornax4j\shared-server.properties` |
| The account's | `~/.config/fornax4j/shared-server.properties` | `~/Library/Application Support/fornax4j/shared-server.properties` | `~\AppData\Local\fornax4j\shared-server.properties` |

On Windows, `%ProgramData%` is the machine's `ProgramData` folder as Windows gives it (`SHGetKnownFolderPath`), usually
`C:\ProgramData`; the variable itself, which any app can set, doesn't move it. Its folder and file must be an
administrator's ([below](#on-windows)).

On macOS the user's file is in Apple's place for an app's own files, beside the data directory's `fornax` folder. On
Windows it is local, not roaming, as it names this machine's disks. Neither is moved by `XDG_CONFIG_HOME` or
`LOCALAPPDATA`.

## The keys

```properties
# where the shared server keeps its pins and its server.json
data-dir = /srv/fornax/server
# the Hugging Face home whose hub folder holds the models: what HF_HOME would name
model-cache = ~/models/huggingface
# model folders searched after the cache, as FORNAX_MODEL_DIRS lists them
model-dirs = ~/ComfyUI/models:/mnt/models
# folders the GPU runtime's libraries are in, given to the server as LD_LIBRARY_PATH (DYLD_LIBRARY_PATH on macOS)
library-path = /opt/rocm/lib
# the natives to run, as FORNAX_BACKEND names them, and whether a GPU build may run on the CPU (FORNAX_ALLOW_CPU)
backend = vulkan
allow-cpu = false
# the Hub models are downloaded from, as HF_ENDPOINT names it, and whether to ask it at all (HF_HUB_OFFLINE)
hub-endpoint = https://hf-mirror.example
offline = false
# the GPU drivers' loading variables the server and its workers are given, one key each: never an app's
driver-environment.VK_ICD_FILENAMES = /usr/share/vulkan/icd.d/radeon_icd.x86_64.json
# the machine's file only: let each account's file set these instead (default false)
allow-user-config = true
```

- `data-dir`: the shared server's data directory. By default `~/.local/share/fornax/server`
  (`~/Library/Application Support/fornax/server` on macOS, `~\AppData\Local\fornax\server` on Windows).
- `model-cache`: a Hugging Face home, the folder `HF_HOME` would name; the models are in its `hub` folder. By default
  `~/.cache/huggingface`. For a cache named today by `HF_HUB_CACHE=/x/hub`, it is `/x`.
- `model-dirs`: folders searched for models after the cache, such as a ComfyUI `models` folder, in order, separated
  by `:` (`;` on Windows), as `FORNAX_MODEL_DIRS` separates them. By default none. The shared server never reads
  the caller's `FORNAX_MODEL_DIRS`: this is where its folders are set. The launcher gives the shared server this list
  as `FORNAX_MODEL_DIRS`, so a launcher from an earlier release, which reads only that, still starts it with these
  folders. A folder that isn't there finds nothing; it isn't an error.
- `library-path`: folders the GPU runtime's libraries are found in, such as `/opt/rocm/lib`, separated as
  `model-dirs` is. The shared server is given them as `LD_LIBRARY_PATH` (`DYLD_LIBRARY_PATH` on macOS), and never an
  app's. macOS takes `DYLD_*` out of the environment of the launcher's `/bin/sh`, so there they come as
  `FORNAX_DYLD_LIBRARY_PATH`, which the launcher exports as `DYLD_LIBRARY_PATH` for java; a launcher installed before
  0.4.9 doesn't, so run install.sh again. It applies on Linux and macOS; on Windows it has no effect yet, as DLLs
  are found through `PATH`. By default none: the system's linker finds them. When a GPU backend fails to load in the shared server, the
  error names this key and the file to set it in.
- `backend`: the natives the shared server runs, as `FORNAX_BACKEND` and `-Dfornax.backend` name them (`vulkan`,
  `hip`, `cuda`, `metal`, `cpu`). By default Fornax4j's own choice. No app's `FORNAX_BACKEND` reaches the shared server.
- `allow-cpu`: `true` or `false`, as `FORNAX_ALLOW_CPU` and `-Dfornax.allowCpu` say: whether a GPU build may run on
  the CPU when it finds no GPU. By default `false`. With no GPU, the shared server's error names this key and its file.
- `hub-endpoint`: the Hub the shared server downloads models from, as `HF_ENDPOINT` names it: a mirror, or a Hub
  inside your network. An `http` or `https` URL with a host, and nothing after its path (no `?`, `#`, user name or
  password: Fornax4j never sends those). Write a host with letters outside ASCII in its `xn--` (punycode) form. By
  default `https://huggingface.co`. No app's `HF_ENDPOINT` reaches the shared server. The model cache's token is sent
  to it, as to `https://huggingface.co`; to an `http` one it goes in the clear, so use `https` unless the mirror is on
  a network you trust.
- `offline`: `true` or `false`, as `HF_HUB_OFFLINE` says: `true` asks no Hub at all, for an air-gapped machine, so a
  model that isn't in the cache or a model folder fails to load at once, saying so, and naming this key and its file.
  By default `false`. No app's `HF_HUB_OFFLINE` reaches the shared server.
- `driver-environment.NAME`: a variable that tells a GPU runtime which driver, layer or tool library to load, given
  to the shared server, its workers and its launcher, as `NAME=value`. One key for each, as a value can hold `:`, `;`,
  `=`, commas and spaces (a list of Vulkan drivers is separated by `:`), so no separator could be told from the
  value's own. The value is given as written: `~` isn't expanded, and on Windows write `\` as `\\` or `/`, as for a
  path (`C:\drivers\x.json` reads as `C:driversx.json`, and fails).
  `NAME` is one of these, and any other is refused, naming the key and the file:
  - Vulkan's loader: `VK_ICD_FILENAMES`, `VK_DRIVER_FILES`, `VK_ADD_DRIVER_FILES`, `VK_LOADER_DRIVERS_SELECT`,
    `VK_LOADER_DRIVERS_DISABLE`, `VK_LAYER_PATH`, `VK_ADD_LAYER_PATH`, `VK_IMPLICIT_LAYER_PATH`,
    `VK_ADD_IMPLICIT_LAYER_PATH`, `VK_INSTANCE_LAYERS`, `VK_LOADER_LAYERS_ENABLE`, `VK_LOADER_LAYERS_DISABLE`,
    `VK_LOADER_LAYERS_ALLOW`;
  - ROCm: `HSA_TOOLS_LIB`, `ROCBLAS_TENSILE_LIBPATH`; CUDA: `CUDA_INJECTION64_PATH`;
  - OpenCL's ICD loader: `OCL_ICD_VENDORS`, `OCL_ICD_FILENAMES`; Mesa: `LIBGL_DRIVERS_PATH`,
    `MESA_LOADER_DRIVER_OVERRIDE`.

  No app's own of these reaches the shared server its launcher starts, or any shared server's model workers, even
  when the file sets none ([one in an app's own JVM](#which-one-wins) loads its own process's): whichever app
  started the server would otherwise decide which driver libraries it loads for every app that joins it. An app or
  `fornax server --detach` that has one the file doesn't give the same says once that the server ignores it, and to
  set it here. By default none: each runtime finds its drivers where it looks without them. The drivers' tuning
  settings (`RADV_PERFTEST`, `VK_LOADER_DEBUG`, `HIP_VISIBLE_DEVICES`, ...) still come from the caller.
- `allow-user-config`: only in the machine's file, `true` or `false`.

The shared server's workers (`fornax.isolation=process`) and the server `fornax server --detach` starts are given
`hub-endpoint` as `HF_ENDPOINT` and `offline = true` as `HF_HUB_OFFLINE=1`, in place of the caller's.

A path, and each of `model-dirs`' and `library-path`'s, is a full one, or starts with `~/`. `~` is the account's home from the OS
([below](#the-accounts-home-on-each-os)), never the `HOME` or `user.home` of whatever started the server. A
properties file reads `\` as an escape, so on Windows write a path with `/` or `\\`: `model-cache = D:/models` or
`D:\\models`. `D:\models` reads as `D:models`, which isn't a full path, and fails.

## Which one wins

For each key, the first of:

1. **The machine's file.** It wins over the account's, unless it says `allow-user-config = true`. Then the account's
   settings win, and the machine's fill in what the account's leaves out. Without it the account's file isn't read,
   and the shared server says so once at start, naming both files; `fornax info` says so too, on its `Config` line.
   A `model-dirs` in the account's file replaces the machine's list; the two aren't joined. So do the account's
   `driver-environment.*` keys, any at all, replace all of the machine's, as the variables go together (Vulkan's
   loader takes `VK_DRIVER_FILES` over `VK_ICD_FILENAMES`).
2. **The account's file.**
3. **The default**, above.

No variable of the caller's moves these places, nor the fine-tune sets
([below](#the-accounts-home-on-each-os); `XDG_DATA_HOME` still finds an install made before 0.4.9): not `HOME`, `HF_HOME`, `HF_HUB_CACHE`, `XDG_DATA_HOME`,
`XDG_CACHE_HOME`, `LOCALAPPDATA`, `FORNAX_HOME` or `FORNAX_MODEL_DIRS`. A shared server, or an app that starts it,
says once that it ignores one that names another place (`HF_HUB_CACHE`, `HF_HOME`, `XDG_CACHE_HOME`,
a `FORNAX_MODEL_DIRS` listing a folder that isn't in `model-dirs`), a `FORNAX_HOME` whose `sets/` holds fine-tune sets
(which aren't the account's: running install.sh again moves them), or a token variable that is set. Nor does the caller's `HF_ENDPOINT` or `HF_HUB_OFFLINE` reach it: the shared server asks
its `hub-endpoint`, online unless `offline = true`, as one app's mirror or offline setting shouldn't be every app's.

The launcher is given only an allowlist of the caller's environment: the system's basics (`PATH`, `HOME`, the locale,
`TMPDIR`, Windows' own), `XDG_RUNTIME_DIR` and `DBUS_SESSION_BUS_ADDRESS` (to start it as a user service), the GPU
drivers' tuning settings (`VK_*`, `HIP_*`, ...) and `FORNAX_VERBOSE`. Nothing else of an app's reaches it: not what picks what
it runs (`FORNAX_JAVA`, `JAVA_HOME`, `FORNAX_CLI_LIB`, `FORNAX_LIBRARY_PATH`, `JAVA_OPTS`, `FORNAX_OPTS`,
`FORNAX_SERVER_COMMAND`, `FORNAX_BACKEND`, `FORNAX_ALLOW_CPU`), where its libraries are (`LD_LIBRARY_PATH`, `DYLD_*`),
which driver libraries it loads (`VK_ICD_FILENAMES` and the rest above), the variables above, or an app's secrets.
Its Java is the one install.sh found, written into the installed launcher; its libraries, drivers and backend are the
`library-path`, `driver-environment`, `backend` and `allow-cpu` keys. A launcher with no Java written in
(one installed before 0.4.9, or when install.sh found no Java 22 or newer) is given the caller's `JAVA_HOME`, where it
finds Java; run install.sh again to write yours in. On Linux and macOS its `HOME` is the account's home
([below](#the-accounts-home-on-each-os)), not the caller's: with no `XDG_*` folder passed, the Vulkan loader looks for
drivers and implicit layers under `~/.local/share/vulkan` and `~/.config/vulkan`, so an app with a `HOME` of its own
would otherwise choose them; an app or `fornax server --detach` with another `HOME` says once that the server ignores
it. `fornax server --detach` gives the
shared server's process the same, with the `FORNAX_API_KEY` or `FORNAX_KEYS_FILE` it was given.

`FORNAX_DATA_DIR`, `--data-dir DIR` and `SharedServer.Options.dataDir(path)` name a server of their own for that
environment, or that app: it keeps its data there and reads the caller's cache (`HF_HOME`, `HF_HUB_CACHE`), model
folders (`FORNAX_MODEL_DIRS`), `HF_ENDPOINT` and `HF_HUB_OFFLINE`. Naming the
shared server's own data directory that way is still the shared server.

So is a `FornaxServer` an app builds itself with `discovery(true)` and the shared server's data directory: its
`build()` applies this file as `fornax server` does, whoever builds it. Its models are in `model-cache`, with that
cache's token file, the account's fine-tune sets and `model-dirs`; the Hub is `hub-endpoint`, online unless `offline`
is `true`; the workers its models run in (`fornax.isolation=process`) are given the same, by the server, so an app's own server in
the same JVM gives its workers its own. What the app gives its builder wins: a hub built with its own `cacheRoot`,
`token` or `tokenFile`, `sets` or `home`, `modelFolders`, `endpoint` or `offline` keeps each of those, and the file
fills in the rest. `Builder.effectiveHub()` returns the hub the server will use, for an app that downloads models
before it builds the server.

The workers its models run in are given its `driver-environment` in place of the JVM's driver-loading variables, as
a shared server its launcher started has them. But the drivers it loads in its own process follow that process's
environment, which no JVM can change, and so does the helper worker that lists the GPUs, which every runtime in the
JVM shares; as do those of a `fornax server` run in a shell or by a service: when that environment has one
of those variables that `driver-environment` doesn't give the same, or lacks one it gives, it warns at start. Start the shared server through
its launcher (`Fornax.shared()`, `fornax server --detach`) for `driver-environment` alone to decide.

`backend` and `allow-cpu` apply to its whole JVM, as natives load once in a JVM: its `start()` sets them, and they
stay set after the server closes. A build that fails changes nothing. The first engine library a JVM loads fixes its
backend for the life of the JVM, and once a GPU build has run there without a GPU, running on the CPU stays allowed;
a shared server started after that refuses to start if its file names another backend or `allow-cpu=false`, saying
which the JVM runs and which the file asks for, rather than run a second backend's natives beside the first. Natives
found by `fornax.library.path` with no `fornax.backend` named are of no backend it knows, so a `backend` in the file
fails the start there too. Start the shared server in its own JVM (`fornax server`), or set the same backend for the app.

## How strict it is

Nothing else is taken. A key the file doesn't take, one given twice, a value missing, a path that isn't a full one,
a `hub-endpoint` that isn't an `http` or `https` URL with a host (the message doesn't repeat it, as it might hold a
password), an `offline` or `allow-cpu` that isn't `true` or `false`, `allow-user-config` in an account's file, or a file someone else could change is a failure that names the file and
says why. It is never passed over for the next place, as whoever wrote it meant it. The one exception is a machine's
file on Windows in a folder another account made, with nothing of an administrator's in it ([below](#on-windows)): it is skipped with a warning. On Linux and macOS someone else
could change the file when it, or a folder on its path, isn't root's or the account's, or its group or others may write it, as sshd's
StrictModes has it: they could move the server's data, where it loads plugins from, to a folder of theirs.

The failure stops only what could be the shared server: `Fornax.shared()`, `fornax server` with no data directory
named. A server of its own (`--data-dir` naming another folder, `FORNAX_DATA_DIR`, `dataDir(path)`) warns once and
starts; `--no-discovery` starts too when its data directory is named, but without one its data directory is the
shared server's, which the file decides, so it fails as well. So do `fornax pull`, `list` and `info`, with the environment's cache.

### On Windows

The machine's file is taken only when it and its folder, `%ProgramData%\fornax4j`, are owned by an administrator or
the system, and no one else may write either. Windows names these accounts in the machine's language, so Fornax4j
checks them by their well-known SIDs:

- **The owner** is `Administrators` (`S-1-5-32-544`), `SYSTEM` (`S-1-5-18`) or `TrustedInstaller`
  (`S-1-5-80-956008885-3425870120-2394578227-3539581890-3437007066`).
- **No rule of the ACL** that applies to the file or folder itself gives anyone else a right that writes: write or
  append data (on the folder, add a file or folder), delete, change permissions, take ownership, generic write or
  full control, and on the folder, delete what is in it or write its attributes (which can make it a link elsewhere).
  Read and execute are fine. A rule that is only inherited by what is made in the folder, such as `CREATOR OWNER`'s,
  isn't counted. Deny rules aren't weighed: a right granted is refused even where a deny would stop it.
- **The file has an ACL.** One with none (a NULL DACL) lets everyone do anything.

The file's settings bind every account's shared server (an account's own file is read only when it says
`allow-user-config = true`), so an administrator's file is never dropped quietly. What happens depends on what is
found, the folder judged before what is in it:

| The folder | `shared-server.properties` in it | Outcome |
|---|---|---|
| Another account owns it, or it is a link or junction, or this user can't read who owns it | none, one another account owns, or one that can't be examined | **Skipped, with a warning.** Nothing shows an administrator meant it. The shared server runs as if there were no machine's file: the account's file, then the defaults. |
| Another account owns it | one an administrator owns | **Refused.** An administrator meant to set the machine's config, but whoever owns the folder could swap the file for one of their own. |
| An administrator owns it, but its ACL lets someone else write | anything | **Refused** for the folder's ACL. With nothing of that name in it, there is no machine's file. |
| An administrator owns it, and its ACL is right | one another account owns | **Refused.** Only an administrator could have let that happen. |
| An administrator owns it, and its ACL is right | one an administrator owns, whose ACL lets someone else write | **Refused** for the file's ACL. |
| An administrator owns it, and its ACL is right | one an administrator owns, whose ACL is right | **Read.** |
| An administrator owns it, and its ACL is right | the same, but another program holds it open or has locked it | **Tried again** for about two seconds, then **refused** ([below](#a-file-held-open)). |

Any user can make a folder in `ProgramData`, so a folder another account owns, with nothing of an administrator's in
it, could be anyone's: refusing it would let one user stop every account's shared server, so it is skipped instead.
Everything else that is wrong is an administrator's own doing, or shows an administrator meant to set the machine's
config, so it stops the server until it is fixed. Refused, the shared server doesn't start until it is fixed
([below](#fixing-a-refusal)).

When an administrator owns the folder but its ACL lets others add to it, as a folder made with `mkdir` alone does,
anything named `shared-server.properties` in it is refused for the folder's ACL, naming the folder and who can write
it: a file, a folder, a link, or one this user can't look at. Any user could have put it there, so what it is says
nothing; the folder's ACL is the mistake. Only in a folder no one else can add to is what is there judged itself: one
that isn't a regular file, or whose owner and ACL can't be read, is refused as it is.

Fornax4j opens the folder once, reads its owner and ACL from that handle, then opens the file inside that same handle,
reads its owner and ACL, and reads its settings through it, shared with readers only. So what is judged is what is
read: nothing renamed, deleted or swapped between the steps changes it, and no one can write the file while it is read.
One limit can't be helped: in a folder another account owns, they can delete or replace an administrator's file before
Fornax4j looks, and then it is skipped, with the warning, rather than refused. Making the folder as below is the only
fix.

#### A file held open

Any user who can read the file can also open it in a way that keeps others from opening it, or lock part of it. When
the file is right but can't be opened or read for that reason, Fornax4j tries again for about two seconds, then refuses,
since skipping it would let any user drop the machine's settings:

```text
the Fornax4j shared server's config C:\ProgramData\fornax4j\shared-server.properties is held open, or locked, by
another program, so it couldn't be read: only a shared server starting while it is held is affected; try again, or
have an administrator find what holds it
```

Only a shared server starting while the file is held fails; one already running isn't affected. Start it again once the
program lets go, or have an administrator find which program holds it (for example with Resource Monitor's "Associated
Handles" search).

#### Making the folder

`ProgramData` lets every user make a folder in it, and a folder made there inherits a rule that lets every user add
files to it, so a folder made with `mkdir` alone isn't enough. Make the folder from an elevated prompt (Run as
administrator) once, even if you leave it empty: until an administrator makes it, any user can, and a folder another
account made means an administrator's file in it is refused.

```bat
mkdir "%ProgramData%\fornax4j"
icacls "%ProgramData%\fornax4j" /setowner *S-1-5-32-544
icacls "%ProgramData%\fornax4j" /reset
icacls "%ProgramData%\fornax4j" /inheritance:r /grant:r *S-1-5-18:(OI)(CI)F *S-1-5-32-544:(OI)(CI)F *S-1-5-32-545:(OI)(CI)RX
```

That leaves `SYSTEM` and `Administrators` in full control, and `Users` (`S-1-5-32-545`) reading, and no one else:
`/reset` turns every rule set on the folder itself (such as one for the account that made it) into the ones it
inherits, `/inheritance:r` removes those, and `/grant:r` adds the three. Without `/reset`, a rule of the folder's own
would stay, as `/inheritance:r` removes only inherited rules and `/grant:r` replaces only those for the accounts it
names. Then write
`shared-server.properties` in it from the elevated prompt, and give it to `Administrators`:

```bat
icacls "%ProgramData%\fornax4j\shared-server.properties" /setowner *S-1-5-32-544
```

If `mkdir` says the folder is there already and you didn't make it, another account may have: delete it first
(`rmdir /s "%ProgramData%\fornax4j"`), then make it as above. Don't set its owner and ACL right with `icacls`
instead: whoever made it may still hold it, or a file in it, open, and Windows checks what a program may do only when it
opens a file, so they could still write it.

#### Fixing a refusal

A refusal's fix is to delete what is wrong and make it again, never to set its ACL right with `icacls`. Whoever the ACL
let write may already hold the file, or the folder, open with the right to write or add to it, and Windows checks what
a program may do only when it opens a file, so they could go on writing after the ACL is fixed. A delete while they
hold it either fails, saying so, or leaves their handle on what was deleted, never on what is made again. The refusal
names which:

- **The folder's ACL** lets others write: an administrator deletes `%ProgramData%\fornax4j` and makes it again as
  [above](#making-the-folder), then writes the file again.

  ```text
  the Fornax4j shared server's config C:\ProgramData\fornax4j\shared-server.properties is in a folder,
  C:\ProgramData\fornax4j, that Users (S-1-5-32-545) can write: they could put a file of their own in its place; to fix
  it, an administrator should delete C:\ProgramData\fornax4j and re-create it as the docs say (…)
  ```

- **The file's owner or ACL** is wrong, in a folder that is right: an administrator deletes the file and writes it
  again in the folder, from an elevated prompt, and gives it to `Administrators` as above. It takes the folder's ACL.

  ```text
  the Fornax4j shared server's config C:\ProgramData\fornax4j\shared-server.properties can be written by Users
  (S-1-5-32-545), who could move the shared server's data and models; to fix it, an administrator should delete
  C:\ProgramData\fornax4j\shared-server.properties and write it again in C:\ProgramData\fornax4j
  ```

- **Another account owns the folder**, and an administrator's file is in it: a user made the folder before an
  administrator did, and the administrator later wrote the file into it. Whoever made the folder can still replace the
  file, so it isn't read; as it shows an administrator meant to set the machine's config, it is refused rather than
  skipped. An administrator deletes `%ProgramData%\fornax4j` and makes it again as [above](#making-the-folder), then
  writes the file again.

  ```text
  the Fornax4j shared server's config C:\ProgramData\fornax4j\shared-server.properties belongs to Administrators
  (S-1-5-32-544), but its folder, C:\ProgramData\fornax4j, belongs to S-1-5-21-…-1001, not Administrators, SYSTEM or
  TrustedInstaller: an administrator meant to set the machine's config, but whoever owns the folder could swap the file
  for one of their own; to fix it, an administrator should delete C:\ProgramData\fornax4j and re-create it as the docs
  say (…)
  ```

#### The skip warning

A skipped file is said in the shared server's log at start, by `fornax server --detach`, and on the `Config` line of
`fornax info`. It names the file, the owners it found (by SID), and the fix. When another account made the folder and
the file:

```text
the Fornax4j shared server's config C:\ProgramData\fornax4j\shared-server.properties is skipped, as another account
made it: it belongs to S-1-5-21-…-1001, and its folder, C:\ProgramData\fornax4j, to S-1-5-21-…-1001, not
Administrators, SYSTEM or TrustedInstaller, so nothing in it is used: the shared server runs as if there were no
machine's config; to fix it, an administrator should delete C:\ProgramData\fornax4j and re-create it as the docs say
(…)
```

An empty folder another account made is said too, as it keeps an administrator from making it. To fix it, an
administrator deletes `%ProgramData%\fornax4j` and makes it again as [above](#making-the-folder), then writes the file
again. Setting the owner and ACL right with `icacls` isn't a fix: the other account may still hold the folder or the
file open, and deleting the folder also removes anything else they put in it.

## The CLI's own commands

`fornax pull`, `fornax list`, `fornax info`, and the commands that load or remove a model, use the shared server's
places, found as the shared server finds them: its `model-cache` (its token file with it), its `model-dirs`, and the
account's fine-tune sets, `~/.local/share/fornax/sets`. So a model you pull is one the shared server serves, and
`fornax list` shows what it sees. They ask the shared server's `hub-endpoint`, and nothing when `offline = true`, so a
pull fills the cache from the mirror the shared server uses; a command's own `HF_ENDPOINT` or `HF_HUB_OFFLINE` wins
over the file, each apart, as it is what that one command was asked to do. That includes `HF_HUB_OFFLINE=0` over the
machine's `offline = true`: the file keeps the shared server off the network, but not a user's own `fornax pull`, so on
an air-gapped machine don't rely on the file alone to stop one. `fornax info`'s `Hub` line shows the Hub,
`offline` when no Hub is asked, and which file set them. `HF_HUB_CACHE`, `HF_HOME`, `XDG_CACHE_HOME`, `HF_TOKEN`, `FORNAX_HOME` and
`FORNAX_MODEL_DIRS` don't move them: a command warns once when one of them names another place (for `FORNAX_HOME`,
when its `sets/` holds sets; or a token variable is set), in the shared server's words. Each says which cache and folders it used, and why:
`shared-server.properties (<file>)` or `the shared server's default`. Only where the shared server's places can't be
found (a file that isn't taken, an account with no home) do they use the environment's, as before, with a warning.

To fill a cache of an app's own, one that isn't the shared server's, use `hf download` with that `HF_HOME`, or the
app's own `FornaxHub`.

## Upgrading from 0.4.9 or earlier

A GPU driver's loading variable you exported for the shared server (`VK_ICD_FILENAMES`, `HSA_TOOLS_LIB` and the
others under [`driver-environment`](#the-keys)) no longer reaches it, nor its workers. Put it in the file as a
`driver-environment.NAME` key instead, such as
`driver-environment.VK_ICD_FILENAMES = /usr/share/vulkan/icd.d/radeon_icd.x86_64.json`, and start the server again.
install.sh doesn't write it for you, as it does `HF_HOME` below: a driver variable in the installing shell is often
set for that session alone (a test, a debugging layer), and the file's applies to every app that joins the server.

## Upgrading from 0.4.8 or earlier

Run [install.sh](/docs/guides/cli/#installing-it) again: it keeps the shared server where your shell put it, writing
into the account's file only keys no file names yet, appended, and saying what it wrote:

- **`HF_HOME` or `HF_HUB_CACHE` set** to another cache than `~/.cache/huggingface`: it writes `model-cache`, the
  Hugging Face home whose `hub` folder that is. An `HF_HUB_CACHE` whose last folder isn't `hub` belongs to no Hugging
  Face home, so it says so and writes nothing.
- **`XDG_DATA_HOME` set** (Linux), with the shared server's folder there (`$XDG_DATA_HOME/fornax/server`, its pins):
  it writes `data-dir`. Nothing is moved.

Where the machine's file names the key, it wins and nothing is written; where it doesn't allow the account's file
(`allow-user-config`), install.sh says so.

## Examples

**An administrator** keeps every account's models on a big disk, and lets no one move them:

```properties
# /etc/fornax4j/shared-server.properties
model-cache = /srv/models/huggingface
```

**A user who set `HF_HOME`** for their models (`export HF_HOME=/big/hf`) names it once, so the shared server, whoever
starts it, and `fornax pull` use it:

```properties
# ~/.config/fornax4j/shared-server.properties
model-cache = /big/hf
```

**An air-gapped machine** whose models are copied in, and a machine that downloads through a mirror:

```properties
# /etc/fornax4j/shared-server.properties on the air-gapped machine
model-cache = /srv/models/huggingface
offline = true
```

```properties
# /etc/fornax4j/shared-server.properties behind a mirror
hub-endpoint = https://hf-mirror.internal.example
```

**A user whose data directory was under a custom `XDG_DATA_HOME`** (`/data/fornax/server`), which no longer moves it,
names it, or moves the folder to the default. The server says so at start when it finds the old one and no new one:

```properties
data-dir = /data/fornax/server
```

## The Hugging Face token

The shared server reads its token for gated and private repos from one place: the `token` file in its model cache,
`<model-cache>/token`. No app's `HF_TOKEN`, `HF_TOKEN_PATH` or `HF_HOME` token reaches it: the launcher takes them
out of the server's environment, so one app's token isn't every app's. `fornax pull`, `list` and the other commands
use the same file.

- **With the default model cache** (`~/.cache/huggingface`), `hf auth login` writes the token there already.
- **With a `model-cache` of your own**, log in for it: `HF_HOME=<model-cache> hf auth login`, or write the token,
  alone on a line, into `<model-cache>/token`.

`fornax` has no login command of its own. A server of an app's own (`FORNAX_DATA_DIR`, `--data-dir`) keeps finding
its token as before: `HF_TOKEN`, else the file `hf auth login` wrote for its environment's `HF_HOME`.

## The account's home on each OS

`~` is the account's home as the OS records it, asked with a native call the first time a shared place is needed,
never `HOME`, `USERPROFILE` or the JVM's `user.home` (which `-Duser.home=...` sets):

- **Linux and macOS:** the account's passwd entry, `getpwuid_r(getuid())`.
- **Windows:** the profile folder, `SHGetKnownFolderPath(FOLDERID_Profile)`, whatever `USERPROFILE` says.

An account the OS gives no home for (a container's uid with no passwd entry, say) is an error that says so, where
the server could be the shared one; nothing falls back to `HOME`. As with a config that isn't taken, a server of its
own warns and starts, and `fornax pull`, `list` and `info` use the environment's cache. The same home finds the
install: install.sh puts it in `~/.local/share/fornax` and `~/.local/bin` under the account's home from the user
database (`getent passwd` on Linux, `dscl` on macOS), whatever `HOME` or `XDG_DATA_HOME` say, or where `FORNAX_HOME`
and `FORNAX_BIN_DIR` name; its record is always in the account's `~/.local/share/fornax/install.json`, naming the
launcher wherever `FORNAX_HOME` put it. Apps look there first, then in `$XDG_DATA_HOME/fornax`, where
install.sh up to 0.4.8 installed when `XDG_DATA_HOME` was set, so such an install is still found (deprecated; to be removed in
0.5.0, [#1272](https://github.com/liberation-data/fornax4j/issues/1272)). Running install.sh again installs under the
account's home and names the old one, with the command that removes it. So an app with a home of its own still
starts the user's install.

Fine-tune sets now always live in your account's data folder (`~/.local/share/fornax/sets`), for every app: the
shared server, `fornax`'s commands, `Fornax.open` and a server of an app's own. install.sh moves them there from an
earlier `FORNAX_HOME` or `XDG_DATA_HOME` install. No app's `FORNAX_HOME`, `-Dfornax.home` or `XDG_DATA_HOME`, and no
install record, moves them, and the launcher takes `FORNAX_HOME` out of the shared server's environment.

**If you installed with `FORNAX_HOME`, run install.sh once more after upgrading**, with the same `FORNAX_HOME`.
install.sh up to 0.4.8 wrote the record in `$FORNAX_HOME/install.json`; the run writes the account's record naming
your install, removes the old one, and moves your sets from `$FORNAX_HOME/sets` into `~/.local/share/fornax/sets`
when that folder has none and both are on one file system. Otherwise it names the folders, and you move what you want
to keep. Nothing is deleted.

The call is Java's FFM API, a restricted method: run the app with `--enable-native-access=ALL-UNNAMED` (or
`=fornax.api` on the module path), as the `fornax` launchers do. Without it Java prints a warning once and goes on;
see [native access](/docs/guides/fornax-api/#where-the-shared-server-keeps-its-data-and-models).
