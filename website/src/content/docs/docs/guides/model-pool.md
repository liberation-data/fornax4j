---
title: ModelPool and memory
description: Keep models loaded between uses within a memory budget, share them safely between threads, and unload them when they sit idle.
---

Loading a model means reading gigabytes of weights onto the GPU, so Fornax4j's models keep their weights loaded until
you `close()` them. Load each model once and reuse it.

An app with several models (a chat model, an image model, a song model) can't always keep all of them loaded at once.
`ModelPool`, in `fornax-core`, does what ComfyUI does: it keeps models loaded between uses, within a memory budget,
and unloads the ones used least recently when it needs room.

## Native memory isn't garbage-collected

A model's weights, on the GPU too, live in native memory that the garbage collector doesn't manage, and Fornax4j has no
`Cleaner` or finalizer for them. A model you never close keeps its weights until the JVM exits, even once nothing refers
to it. This differs from CPython, where an object's memory is freed when its last reference goes. Close the model, use
try-with-resources, or let a `ModelPool` own it: closing the pool unloads its models.

## Borrowing a model

<!-- snippet: ModelPoolGuide#pool -->
```java
import org.fornax4j.HfCache;
import org.fornax4j.ModelPool;
import org.fornax4j.llama.LlamaModel;
import org.fornax4j.llama.LlamaModel.Message;
import org.fornax4j.llama.LlamaModel.Options;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

Path gguf = HfCache.require("unsloth/Qwen3-4B-Instruct-2507-GGUF", "Qwen3-4B-Instruct-2507-Q4_K_M.gguf");

try (var pool = new ModelPool(96L << 30, Duration.ofMinutes(10))) {   // a 96 GB budget; unload after 10 idle minutes
    try (var lease = pool.acquire("qwen3-4b", ModelPool.sizeOf(gguf), () -> new LlamaModel(gguf.toString()))) {
        lease.model().chat(List.of(Message.user("Hello!")), Options.DEFAULT, System.out::print);
    }
    // The model is still loaded: the next acquire("qwen3-4b", ...) gets it at once.
}
```

`acquire(key, sizeBytes, loader)` returns a `Lease`. The first time a key is asked for, the loader runs; after that,
the loaded model is handed out again. Closing the lease gives the model back to the pool, which keeps it loaded.
Closing the pool unloads everything.

## The rules

- **A model loads on first `acquire` and stays loaded** after its lease closes.
- **Room is made least recently used first.** Loading a model that would take the pool over its budget first unloads
  idle models, the one used longest ago first. A model counts against the budget from the moment its load starts, so
  two models loading at once make room for both.
- **Models in use are never unloaded, nor are pinned ones.** `pin(key, sizeBytes, loader)` loads a model if need be
  and keeps it loaded, however long it is idle and whatever else needs the room, until `unpin(key)` (it stays loaded,
  and is unloaded like any other from then on) or `unload(key)` (which unpins it too). `unloadAll()` leaves pinned
  models loaded and pinned; `unloadAll(true)` unloads and unpins them too. Pinning a pinned model does nothing. Pinned
  models may take at most the pin cap, half the budget unless you choose.
- **Every load keeps the machine's floor.** A load, within the budget or over it, is let in only if the machine's
  free memory, less the model, stays at or above the free-memory floor; idle unpinned models are unloaded to keep it,
  least recently used first, as they are to fit the budget. If the models in use and the pinned ones leave too little
  of the budget, the load may still go over it while the floor holds. The floor is an eighth of the machine's memory
  (a container's limit, in one) and at least 16 GiB, but at most a quarter of it (`ModelPool.defaultFloorBytes()`;
  16 GiB where the machine's memory can't be read). On a Mac, free memory is macOS's own memory-pressure level, the
  figure it goes by when it kills a process. It may read low while a model's file is mapped, so on a Mac the floor
  holds only a load over the budget: one within the budget that the reading says would break the floor is let in, with
  a warning in the log naming the model, the free memory read and the floor, while one over the budget is refused, and
  the refusal says the reading may be low on macOS. macOS's own pressure level (`kern.memorystatus_vm_pressure_level`)
  doesn't read low while a file is mapped: while it is at warning or critical, when macOS is already compressing or
  swapping to make room, every load is refused, within the budget or over it, and the refusal says so. Nothing is
  unloaded for it. Where free memory can't be read, the budget alone decides: a load
  within it is let in, one past it refused. Otherwise `acquire` throws a `NoRoomException` that says what the model needs,
  what is free and which models hold the rest, pinned ones included (`needed()`, `available()`, `budget()`,
  `floor()`, `holders()`). Nothing is unloaded for a load that is then refused, unless unloading idle models gives the
  machine back less memory than the pool counted on: it reads free memory again after each unload, and unloads the
  next idle model while the floor still doesn't hold, so it refuses only once none is left.
  `new ModelPool(budget, idleTimeout, floorBytes, pinCapBytes)` chooses the
  floor and the pin cap.

  A big shared machine keeps the headroom its other heavy jobs need, while a laptop, for which 16 GiB would be all or
  half its memory, can still load and pin:

  | Machine's memory | Floor |
  |---|---|
  | 16 GB | 4 GB |
  | 32 GB | 8 GB |
  | 64 GB | 16 GB |
  | 128 GB | 16 GB |
  | 256 GB | 32 GB |

- **A budget over the machine's memory less the floor gets a warning.** Every load keeps the floor, so with a 120 GB
  budget on a 121 GB machine whose floor is 16 GB, the floor refuses loads before the budget is full; on a Mac, where
  the floor refuses only a load over the budget, the warning says instead that a load within it may leave the machine
  less than the floor free. The pool allows it, and logs a warning when it is created (`System.Logger` `org.fornax4j.ModelPool`), once per process for a budget and floor, so that
  each `Fornax.open()` doesn't repeat it; where the machine's memory can't be read, it says nothing. The default
  budget (below) is never over it.
- **A pin, or an explicit load, makes room as a request's load does.** There is one way a model is let in
  (`Admission.ON_DEMAND`): `pin` unloads idle unpinned models for it, least recently used first, as `acquire` does,
  and the pinned models with it must stay within the pin cap, in which no unload makes room. `Admission.EXISTING` lends
  a model only if it is loaded already, and throws `NotLoadedException` otherwise, even for a request that waited
  behind an `unload`. (`Admission.STRICT`, which unloaded nothing, was removed in #733.)
- **A model that has failed isn't lent again.** When a computation in it
  [failed part-way](/docs/troubleshooting/#a-computation-in-this-model-failed), the pool closes it, which gives its memory
  back, and the next `acquire` loads it anew. Should the close itself fail part-way (another model lost the device), its
  memory is kept until the process ends: it counts against the budget, and no load goes past the budget any more. A
  model whose close kept its memory twice, or too much kept memory in all, makes `acquire` throw a
  `ModelFailedException` that says to restart.
- **A lost device stops every load.** When a failure says the device was lost, no model is loaded again in the process:
  each `acquire` that would load one throws a `ModelFailedException` with that message, without trying. Models still
  loaded and well are lent as before. Restart the process.
- **Idle models are unloaded in the background** once they have been idle longer than the timeout, pinned ones aside.
  Pass `null` for no timeout.
- **One user at a time.** A model has one lease at a time; `acquire` waits until the model is free (on a fair
  semaphore, which a virtual thread waits on without pinning its carrier). Different models can be used from different
  threads at once. From virtual threads, call the model's `...Async` methods and await them before closing the lease:
  see [Threading](/docs/guides/threading/#with-a-modelpool).
- **Or several, for a model with slots.** `acquire(key, sizeBytes, concurrency, loader)` lets that many leases hold
  the model at once: a [language model with slots](/docs/guides/language-models/#many-requests-at-once-slots), which
  runs that many requests together. It loads once, for the first, and is unloaded (or evicted) only when no lease holds
  it. A key keeps the concurrency it was first acquired with. Count its slots' context in `sizeBytes`
  (`LlamaModel.kvCacheBytes(gguf, slots * contextSize)`).


## The default budget

`new ModelPool(budget, ...)` takes the budget you give it. Fornax4j Server, Studio and `Fornax.open()` give one that
fits the machine unless one is set (`--budget-gb`, `FornaxServer.Builder.budgetBytes`, Studio's setting): `Budget.of`,
in `fornax-core`, works it out from what is read at start. It is the machine's memory less the floor above, and no
more than its GPUs may hold, as models are meant to run there:

- **A GPU that shares the system's memory** (a Mac, an AMD APU such as Strix Halo): the GPU's share of it. On an APU,
  its own small part and what amdgpu lets it map (GTT). On a Mac, Metal's: about three quarters of the memory over
  36 GB and two thirds at or under, or `iogpu.wired_limit_mb` where it was set.
- **Graphics cards**: their own memory, all of them together. A model's layers that don't fit there may still run from
  the system's, slowly, but the budget doesn't count on it.
- **A GPU whose memory can't be read** (NVIDIA's isn't read yet): the machine's memory less the floor, said so.
- **A machine whose memory can't be read**: 24 GB (`ModelPool.DEFAULT_BUDGET_BYTES`), with a warning.

**In a container**, or under any other memory limit on the process (a systemd scope's `MemoryMax`), the machine's
memory is that limit (cgroup v2's `memory.max`, the lowest above the process), where that is less, and the budget's
reason says "this process's 16 GB memory limit (of the machine's 64 GB)". A server in a 16 GB container on a 64 GB
host works its budget out from 16 GB, and its floor too, 4 GB rather than the host's 16 GB, which would leave nothing.
The limit holds only that side of the rule: what a card or an APU maps needn't be charged to the container, so a GPU's
share is still read from the host.

There is no other cap. A model larger than the budget may still load, as before, with the memory check's notice. The
server and Studio say the budget, and where it came from, in their first lines and in `/health` (`budget`).

| Machine | Default budget |
|---|---|
| 8 GB card, 16 GB of memory | 8 GB (the card) |
| 8 GB card, 64 GB of memory | 8 GB (the card) |
| Mac, 16 GB | 10.7 GB (Metal's share) |
| 32 GB, GPU not read | 24 GB (32 less the 8 GB floor) |
| Strix Halo, 128 GB, 4 GB of VRAM and 60.7 GB of GTT | 64.7 GB (the GPU's share) |
| Mac, 128 GB | 96 GB (Metal's share) |
| Mac, 512 GB | 384 GB (Metal's share) |
| 16 GB container on 64 GB, GPU not read | 12 GB (16 less the 4 GB floor) |
| 16 GB container on 64 GB, 8 GB card | 8 GB (the card) |
| memory not read | 24 GB |

Of these, the Strix Halo and the 16 GB Mac are real machines' figures; the rest are worked out from what their drivers
would say.

## Sizes

The size you pass is your estimate of the memory a model uses. `ModelPool.sizeOf(Path...)` adds up the sizes of its
weight files, which is a reasonable estimate of what loading them takes. Add a margin for large contexts or large images if you need
to.

<!-- snippet: ModelPoolGuide#mixed -->
```java
import org.fornax4j.sd.DiffusionModel;

Path flux = HfCache.require("black-forest-labs/FLUX.2-klein-base-4b-fp8", "flux-2-klein-base-4b-fp8.safetensors");
Path vae = HfCache.require("Comfy-Org/flux2-dev", "split_files/vae/flux2-vae.safetensors");
Path qwen3 = HfCache.require("Comfy-Org/z_image_turbo", "split_files/text_encoders/qwen_3_4b.safetensors");

try (var lease = pool.acquire("flux2-klein", ModelPool.sizeOf(flux, vae, qwen3), () -> new DiffusionModel(
        DiffusionModel.Config.builder().diffusionModel(flux.toString()).vae(vae.toString()).llm(qwen3.toString()).build()))) {
    var img = lease.model().generate(new DiffusionModel.Request("a fornax at dusk", 768, 768, 12, 4.0, 7)).get(0);
}
```

Any `AutoCloseable` can go in a pool, so the same pool can hold your own resources too.

What a request makes beside its model can be held against the budget as well: `pool.hold(what, bytes)` admits
`bytes` as a load of that size is admitted (idle models unloaded to make room and keep the floor, past the budget only
while the floor holds; a `NoRoomException` naming `what` if not), and counts it until the hold is closed. Take it once the model is
leased, so that the model isn't unloaded for its own request. `pool.hold(what, bytes, Admission.EXISTING)` unloads
nothing, and must fit in the budget and keep the floor as things are (on a Mac, fitting in the budget is enough, as
above, unless macOS says its memory is under pressure): Fornax4j's calls hold that way where models load
only when told to, as unloading the models loaded for one request's memory would leave the other requests refused. Fornax4j's stem
separation and Whisper transcription hold their decoded audio and output this way, Studio's own Whisper transcription
too: 15 minutes of a song into four stereo stems is about 2.7 GB.

Until the request has taken that memory, the machine's free memory doesn't show it yet, so a hold counts against the
floor too, as a load under way does: else a load let in meanwhile could leave the machine under its floor once both
have their memory. Call the hold's `allocated()` once the request has its memory, and from then on it counts in the
budget only, as the free memory now shows it; until then, or without the call, it counts against the floor until it
is closed, which errs on the side of the floor. Fornax4j's prompt upsampler says so once its model has loaded; stem
separation and transcription, whose memory grows until they end, don't.

## Looking inside, and letting go

<!-- snippet: ModelPoolGuide#entries -->
```java
for (ModelPool.Entry e : pool.entries()) {
    System.out.printf("%s: %d MB, loaded=%s, inUse=%s, last used %s%n",
            e.key(), e.sizeBytes() >> 20, e.loaded(), e.inUse(), e.lastUsed());
}
System.out.println((pool.loadedBytes() >> 20) + " MB loaded");

pool.unload("flux2-klein");   // waits until it is free, then unloads it; false if it wasn't loaded
pool.unloadAll();             // unloads every model that isn't in use, but not pinned ones
pool.unloadAll(true);         // pinned ones too, which it unpins
```

Closing the pool unloads every model. `close()` first waits for each load and call under way to end, however long that
takes: a native load can't be cancelled safely. A process about to exit can use `close(Duration)` instead, which waits
at most that long and gives back the models still loading or in use then; it unloads them once they end, and the
process's end frees them if they never do. Fornax4j Server stops this way.

## Sharing the GPU

The pool decides what is loaded; it doesn't decide who computes. When an image is drawing and a live transcription
decodes on the same GPU, both run at once, and the decode can take many times as long as it does alone. So the
in-process engines (`Fornax.open()`, Fornax4j Server, Studio) take a turn of a `GpuGate` (in `fornax-gpu-arbiter`,
which any Java program can use on its own), one per device for the whole process, for each engine call, once its
model is leased: memory first, then the GPU. A call waiting for its model or for room holds no turn,
and nor does a model on the CPU (a CPU build, `fornax.backend=cpu`, a transcription or stem model
loaded to run on the CPU, or a detection, which ONNX Runtime runs on the CPU): it doesn't share the GPU. A chat or
speech model with no GPU layers still takes one, as llama.cpp runs its prompt's batches on the GPU. Each call has a
class (`org.fornax4j.api.Priority`), from what it does:

| Class | Calls |
|---|---|
| live | a live transcription's decodes (`listen`), speech |
| interactive | chat, embeddings, reranking, a whole file's transcription, everything else |
| batch | images, edits, video, songs, stems |
| background | nothing by default: whatever a caller lowers to it |

A caller can lower its calls' class for a while, for work nobody waits for, such as an index built while you work:
`Priority.where(Priority.BACKGROUND, () -> embedder.embed(texts))` runs every call made inside it, on that thread, at
background, and an async call (`embedAsync`, a stream) made inside it keeps the class wherever it runs. A class is only
ever lowered, never raised: a call runs at the lower of its own class and the one asked for, so
`Priority.where(Priority.LIVE, ...)` doesn't put an image before live work, and a `where` inside another can only lower
it further. A [`RemoteServer`](/docs/guides/fornax-api/) sends the class asked for as the `X-Fornax-Priority` header, for
the server to do the same.

Only batch and background work ever waits. A live or interactive call starts at once, so it is never slower than it would be without
the gate. A batch call parks at its next step while a higher class runs, and goes on 300 ms after the last one is done
(`-Dfornax.gpu.lingerMs`), so the gap between one decode and the next is no room for another step. It keeps its memory
meanwhile. One batch call runs on a device at a time; the others wait their turn, in the order they came, before they
start. Background calls wait for the same turn, after every batch call waiting, so a batch call that comes later
still goes first; and they park at their steps as batch work does.

So that a long chat, an hour of dictation or an open microphone can't freeze a render, batch work has a bound. A batch
call parked more than half of the last 60 s (`-Dfornax.gpu.starveWindowMs`, 0 for never) is starved: its next step waits
only for the live calls running, not for the 300 ms after them, nor for interactive work that has begun to answer. It
does wait while an interactive call is still before its first output, a chat reading its prompt: someone waiting for an
answer sees nothing until its first token, and a step beside the prompt's read delays it (by 7 to 8 s for a 25,830-token
prompt beside a FLUX.2 klein step on Vulkan). Chats say their first token to the gate, whether streamed or not; a model
that thinks says its answer's first token, after the reasoning, unless the reasoning is streamed (a streamed request to
the server); a call that never does, an embedding or a whole file's transcription, whose output comes at its end, is
before its first output throughout. Either way it waits at most 60 s (`GpuGate.FIRST_OUTPUT_CEILING`, not a setting)
past when it would have run, and then one step goes on regardless, so chats that come back to back, one always reading
its prompt, can't starve a render; the step after waits again. Live work still goes first at each step: a decode running
when the step comes due runs to its end before the step starts. A decode that comes while the step runs starts at once,
as always, and shares the GPU with that one step rather than wait for it, so the gate never makes a live call wait; but
the GPU may. On some GPUs a decode that lands mid-step waits for the step's work already queued on the device. On
Vulkan, an image or video step keeps at most four GPU submissions queued, so on a Strix Halo GPU a whisper base.en
decode beside one waits 0.5 s at most, where it waited 1 to 4.6 s before (up to the rest of an 18 s FLUX.2 klein step),
and the step takes no longer; a large-v3-turbo decode still waits 2 to 3.5 s; song and stem steps still queue all their
work at once. A starved call makes such a wait more likely, as it runs more steps while live work is about, and can
start one in the gap between two decodes. Once its parks are back under half the minute, the call parks as before; so
under steady interactive work that streams, or live work whose calls are shorter than its steps, a render gets about
half the GPU's time, and takes at most about twice as long as it would alone, plus a minute, rather than a step a
minute. Live calls longer than its steps hold each step for one call, as live work goes first. An occasional decode
never makes a call starved. Behind that, a batch call parked for 60 s (`-Dfornax.gpu.maxParkMs`, 0 for never) runs one
step, and then parks again; but never while live work runs. There is no cap on how often it yields, which would make
live work wait just when there is most of it.

Background work has no such bound: it stays parked for as long as live or interactive work keeps coming. And it gives
way to batch work too: a background call holding the turn parks at its next step while a batch call waits, and, parked,
hands the turn to it. So a batch call waits for one step of a background call at most, never for the whole of it, nor
for as long as live work keeps a background call parked; that is, where the background call's engine has steps (below):
one with none, an embedding or a chat, holds the turn for its whole call. The batch call then runs as batch work does:
it parks for live work, with batch work's bound. The background call stays parked, and takes the turn back once no
batch call holds it or waits for it and no live or interactive work is pending; cancelled meanwhile, or its thread
interrupted, it stops there instead, without taking the turn back or running another step. A park keeps its memory, so
meanwhile both calls' models are on the device; a parked call's memory isn't given back to make room yet.

A step is the unit: stable-diffusion.cpp's engine yields between steps, tiles and stages, so images, edits, video and
the upscale in a two-stage clip park; ACE-Step and YuE2 songs park between language-model tokens, diffusion (ACE-Step)
or NAR (YuE2) steps and decoder tiles, and stems between the segments they separate. A step already running finishes
first: a decode that comes mid-step shares the GPU until the step ends, and runs alone after it.
`CallTiming.gpuWaited()` is how long a call waited for the GPU, and the server's
[`/health`](/docs/guides/openai-server/) says each gate's state, parks and the last batch or background call's yields
(`gpu`). The log says a park of a second or more, and each batch or background call's yields when it is done, as
`GPU 0: IMAGE:flux2-klein: 16 yield points, yielded 5×, waited 3.2 s (longest park 1.1 s), 0 maxPark steps`, with
`, 9 starved steps` after it for a call that was starved; a park that ends as the call is starved, at the first of a
run of them or after a second or more, with how long it was held for a chat before its first token, if it was (a hold that runs to the default `maxPark` is
counted as a maxPark step instead, without that note); at
DEBUG, each shorter yield as it happens, and the summary of a call that never yielded.

## Isolated models

A loader can return an isolated model (`() -> LlamaModel.isolated(path)`), which runs in a worker process of its own.
Add about 100 MB to its size for the worker's JVM; unloading it stops the worker. See
[Isolation](/docs/guides/isolation/#with-a-modelpool).

A server with many callers and several models can use [Dispatch](/docs/guides/dispatch/) instead: a pool of worker
processes with the same LRU rules across all of them, plus model affinity and priority queues.

## Without a pool

For one or two models, plain try-with-resources is enough, and keeps memory use obvious. `./gradlew single` loads
the language model, the song model and the image model one after the other, closing each before the next, so the
three never hold memory at the same time.

Two of the engines also have a setting of their own: ACE-Step and YuE2 take `keepLoaded`. With `false`, they keep at
most one of their parts on the GPU at a time. See [Songs](/docs/guides/songs/).
