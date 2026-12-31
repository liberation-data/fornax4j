---
title: Isolation
description: Run a model in a worker process so that a native crash fails the call instead of killing your JVM, what it costs, and how it works with ModelPool.
---

Fornax4j calls its engines in-process, through FFM. That is the default and the fast path: no copies, direct GPU access,
the engines' own builds. The catch is that a native crash, such as a failed `GGML_ASSERT`, a segfault, or a malformed
or hostile GGUF, kills the whole JVM, and Java code can't catch it.

Isolation runs a model in a **worker**: a child JVM, launched from your class path, that loads the model through the
normal in-process API. Your code keeps the same `LlamaModel` and the same methods. If the worker crashes, only the
worker dies. The call in flight fails with a `WorkerCrashedException`, and the next call starts a new worker and
loads the model again.

## Turning it on

<!-- snippet: Isolation#isolated -->
```java
import org.fornax4j.WorkerCrashedException;
import org.fornax4j.llama.LlamaModel;

try (var llm = LlamaModel.isolated(gguf)) {           // the model loads in a worker process of its own
    llm.chat(messages, Options.DEFAULT, System.out::print);
} catch (WorkerCrashedException e) {
    // the engine crashed: e.signal(), e.fatalSignal() ("SIGSEGV"), e.lastOutput() (its last log lines)
}
```

It returns a `LlamaModel`, so everything in [Threading](/docs/guides/threading/) applies unchanged: `chat`,
`chatJson`, `extract` and `complete`; images; the `...Async` methods; `Flow` streaming with its bounded buffer;
`cancel()`, which crosses to the worker and stops the generation there (a chat returns the text so far); cancelling a
future; and `close()`, which also stops the worker.

To isolate every `LlamaModel` without changing code, set `-Dfornax.isolation=process` (or `FORNAX_ISOLATION=process`).
`new LlamaModel(...)` then loads in a worker too. The default is `inprocess`.

`isolated(...)` also takes the constructor's other forms: `isolated(Weights)`, and
`isolated(gguf, mmproj, gpuLayers, contextSize)`. To put several models in one worker, so they share one JVM's
overhead (and one crash), pass a `Worker` you own:

<!-- snippet: Isolation#shared-worker -->
```java
try (var worker = new Worker("chat-models", Worker.Options.DEFAULT)) {
    var small = LlamaModel.isolated(worker, smallGguf, null, -1, 8192);
    var large = LlamaModel.isolated(worker, largeGguf, null, -1, 8192);
    // ...
}
```

Isolation covers `LlamaModel`, `fornax-onnx`'s `OnnxModel` ([ONNX models](/docs/guides/onnx/#in-process-or-in-a-worker))
and `fornax-jitllm`'s `JitLlmModel` ([jitllm](/docs/guides/jitllm/)) today.
The worker itself is generic: other engines need a `WorkerService` each, as `fornax-llama`'s `LlamaService` is.
Within `LlamaModel` it covers every mode: chat and vision (`Mode.CHAT`), embeddings (`Mode.EMBED`) and reranking
(`Mode.RERANK`). Pass the mode as the constructor takes it: `LlamaModel.isolated(Weights.QWEN3_EMBEDDING_0_6B,
Mode.EMBED)`, `isolated(gguf, gpuLayers, contextSize, Mode.RERANK)`, or `isolated(worker, gguf, gpuLayers, contextSize,
mode)` for a shared worker. A chat model with [slots](/docs/guides/language-models/#many-requests-at-once-slots)
batches in its worker: `isolated(gguf, gpuLayers, contextSize, slots)`. Embeddings come back through shared memory once a batch is large, so a big `embed` costs
little more than in-process.

## When to choose it

Choose isolation when a crash would cost more than the overhead:

- **Models you didn't pick.** User-supplied or downloaded GGUFs, where a malformed file can crash the loader.
- **Long-running servers.** One request that trips an engine bug shouldn't take down every other request, or the
  app around them.
- **New or experimental engine builds**, before you trust them.

Stay in-process for desktop apps, CLIs, tests and single-user tools, where a model is an object in your JVM and a
crash costs a restart anyway. For files you trust, pin them to a commit
([trusting a model file](/docs/guides/models/#trusting-a-model-file)).

What isolation can't fix: a GPU driver hang or reset, which sits below both processes. And a worker runs as your user,
with your files and network: it contains a crash, and it isn't a sandbox.

## Running in production

In-process is the fast default, for development and tests. In production, a model can run in one of three places:

| | What a crash takes down | Overhead | When to use it |
|---|---|---|---|
| **In-process**, the default | Your JVM, and everything in it | None: a call is a native function call | Development, tests, desktop apps, CLIs and single-user tools, where a crash costs a restart anyway |
| **An isolated worker**: `LlamaModel.isolated(...)`, or `-Dfornax.isolation=process` | The worker: its calls in flight fail with a `WorkerCrashedException`, and the next call starts a new worker and loads the model again | About 15 µs a call and 1 µs a streamed token, one more JVM per worker (about 60 MB), and a reload after a crash ([below](#what-it-costs)) | A long-running app that calls `LlamaModel` (chat, embeddings, reranking), `OnnxModel` or `JitLlmModel` itself, and models you didn't pick. Other engines (images, speech, songs) run in-process |
| **A [Fornax4j Server](/docs/guides/openai-server/)**: set `fornax.server`, and your [fornax-api](/docs/guides/fornax-api/) code is unchanged | The server: its calls in flight fail in your app with a `ServerUnreachableException` ("lost the connection to ..."), and your app goes on. Once the server is back, a model loads again on its first use | An HTTP round trip a call, with the request and the reply sent over the connection | Production, for every kind of model the server runs, and for several apps sharing one GPU machine |

The two combine: run the server with `FORNAX_ISOLATION=process`, and a crash in one of its language or ONNX models
takes down only that model's worker, while the server goes on serving the rest.

## What it costs

Measured on a Ryzen AI Max+ 395 (Radeon 8060S, Vulkan), with the GPU shared with other work. The numbers come from
`./gradlew :fornax-core:workerBench` and
`./gradlew :fornax-llama:isolationBench --args='Qwen3-0.6B-Q8_0.gguf 256 3'`.

| | In-process | Isolated |
|---|---|---|
| A call that does nothing (an echo service), blocking | 0.1 µs | 12 to 16 µs |
| The same call, async | 3 to 7 µs | 17 to 19 µs |
| Starting a worker (JVM up and connected) | | 70 ms |
| Each streamed item (a token) | 0.08 µs | 0.9 µs |
| An 8 MB payload, there and back | none (no copy) | 3.5 ms (5.9 ms through the socket) |
| Qwen3 0.6B tokens/s, 256 tokens (three rounds) | 248, 224, 226 | 227, 154, 225 |
| Qwen3 0.6B, a 1-token chat | 12 to 37 ms | 13 to 16 ms |
| Loading Qwen3 0.6B | 180 to 340 ms | 390 to 910 ms |

- **Latency per call** is about 15 µs: a round trip over a Unix domain socket. That is noise next to any real
  generation, which takes milliseconds per token.
- **Streaming** adds about a microsecond per token. At 250 tokens a second, a token takes 4 ms.
- **Throughput** is the same within the noise of a shared GPU. The engine runs the same native code on the same GPU.
  Only the process around it changes.
- **Memory per worker** is one more JVM: about 60 MB resident when idle, on top of the model. The model's own
  memory (weights, KV cache, GPU buffers) moves to the worker; it isn't doubled. The worker's heap grows with the
  payloads it handles (to 700 MB after the benchmark's hundred 8 MB round trips), up to the JVM's default maximum of a
  quarter of RAM. Cap it with `Worker.Options.DEFAULT.withJvmArgs("-Xmx1g")` if that matters.
- **A crash costs a reload.** The worker's models are gone with it, so the next call starts a JVM (about 70 ms to
  connect, more to load the engine library) and loads the weights again: well under a second for a small model, but seconds to minutes for tens of gigabytes. A
  model that crashes every time it loads won't make the worker spin: restarts back off, from 250 ms and doubling up to
  30 s, and the backoff resets after a call succeeds.

## How it works

- **The worker** is `java` from your JVM's `java.home`, with the same class path, every `-Dfornax.*` property and
  `--enable-native-access=ALL-UNNAMED`. It finds the same natives your JVM
  would. Workers start when the model loads.
- **Headers are read in a helper.** Listing models reads the template of each downloaded chat model that isn't the
  catalogue's (whose traits the catalogue declares) for `tools` and `thinking` (llama.cpp parses it), and the server reads a chat model's header to size its KV cache. With
  `fornax.isolation=process` both run in a short-lived helper worker, not in your JVM: a GGUF and its template are
  untrusted input, so a parser that crashes or hangs on one takes down the helper. A read that crashes it, or takes
  longer than 20 seconds (the helper is then ended), leaves that file unreadable until it changes: such a model lists
  neither `tools` nor `thinking`, and a chat with tools on it is refused. The helper opens the engine library without
  Fornax's GPU check and runs no model, so listing models never reaches the GPU driver from your JVM; it starts on the
  first read (a first listing waits for its JVM to start) and ends after 30 seconds without one. Each file is read once, until
  it changes. The devices (`Devices.list()`, a server's `/health`, `fornax info`) are listed in the same helper,
  which does reach the GPU driver there, so a driver that crashes takes down the helper, not your JVM. Your JVM still
  loads the engine library if you call `LlamaModel.kvCacheBytes` or `LlamaModel.mediaMarker()` yourself.
- **Its environment** is only what a worker needs: the system's variables (`PATH`, `HOME`, the locale, `LD_LIBRARY_PATH`,
  ...), the settings of the GPU drivers and engines (`VK_*`, `GGML_*`, `HSA_*`, `HIP_*`, `CUDA_*`, `MESA_*`, ...), where
  models are (`HF_HOME`, `HF_HUB_CACHE`), and Fornax's `FORNAX_ACESTEP_VAE_CHUNK`, `FORNAX_ALLOW_CPU`, `FORNAX_BACKEND`,
  `FORNAX_CACHE_DIR`, `FORNAX_LIBRARY_PATH`, `FORNAX_MODEL_DIRS` and `FORNAX_VERBOSE`. Tokens, keys and the rest of your
  app's environment aren't passed, and neither is `JAVA_TOOL_OPTIONS` (use `withJvmArgs`). Pass a service of your own what
  else it needs: `Worker.Options.DEFAULT.withEnvironment(Map.of("MY_SETTING", value))`. Don't pass a secret as a `-Dfornax.*` property
  or a JVM option: those are on the worker's command line, which other users of the machine can see.
- **Interrupts.** Interrupting a thread that waits for a model's call stops that call, where the engine can stop. A load, a
  close, a ping, or an `Instance.invoke` without a `Call` goes on to its end. The thread's interrupt status is kept, and the
  worker's other calls aren't touched.
- **Calls** go over a Unix domain socket in a private temporary directory: the call, each streamed token, the result
  or the exception, and cancels. The worker's exceptions arrive as the same class, with the worker's stack trace, when
  the class is one your JVM rebuilds: the JDK's common unchecked exceptions (`IllegalStateException`,
  `CancellationException`, `UncheckedIOException` with its `IOException` cause, ...), Fornax4j's own, and those an
  engine module lists with `Worker.rebuilds`. Any other
  arrives as a `WorkerException`, whose `className()` names it; its class is never loaded in your JVM. An error
  (`UnsatisfiedLinkError`, say) arrives as a `WorkerException` whose cause is the error.
- **Large payloads** (over 64 KB: images, audio) go through shared memory: files on `/dev/shm`, each mapped once by
  both sides and reused, so a payload is copied in and out once and never pushed through the socket. Where there is
  no `/dev/shm` (macOS), the files go in the worker's private temporary directory instead.
- **Health.** The worker is pinged every 2 seconds. One that answers nothing for 30 seconds is killed and treated as
  crashed. The worker's own reader answers pings while a model loads or generates, or a big call is copied in, so only a wedged process times out.
- **Crashes.** When the worker dies, every call in flight fails with a `WorkerCrashedException`. It names the exit code
  or signal (`SIGABRT` for an abort), the fatal signal the JVM's crash handler reported (`SIGSEGV` for a segfault in
  native code), and the worker's last lines of output, which include the path of its `hs_err` crash report. On Linux and macOS a worker
  turns its core dumps off as it starts, since a core would hold your prompts and the model: no file, and on Linux no
  program that handles them either, unless the limit you started your JVM under is already 0 (the program may then still
  be run, with nothing to store). On Windows, what Windows Error
  Reporting keeps is up to its settings.
- **A failed model.** When a computation fails part-way in an isolated model, the call fails with a
  [`ModelFailedException`](/docs/troubleshooting/#a-computation-in-this-model-failed) and the worker is ended: a new
  process is what a lost device needs, and it gives back everything the old one held. If the device was lost, the
  message says it was lost in the model's worker (the backend's own message, which says to restart the application, is
  its cause): your process goes on, and a `ModelPool` in it goes on loading. The same goes for a load that finds the
  device lost. The next call to any of the worker's models loads it in a new worker. If the worker has other models
  whose calls, loads or closes are running, it is retired instead of ended at once: nothing new goes to it, so the next
  call of every model, the failed one's too, goes to a new worker straight away, and none is refused. The old worker
  ends when those calls have returned, and holds its memory until then, beside the new one's. Only the failed model's
  own calls still in it fail.
- **Reaping.** The worker exits as soon as its standard input or its socket closes. That happens when you close the
  model or the worker, and when your JVM dies, however it dies: the OS closes a dead process's pipes. A worker never
  outlives its parent.

`Worker.Options` sets the JVM options, class path, environment, heartbeat, start timeout, shared-memory threshold and backoff, and
whether the worker's output (the engines' logs) is copied to your standard error. It is on by default. `withEnvironmentEdit`
gives it code that edits each start's environment, removing variables as well as setting them, before `withEnvironment`'s
are added: how a runtime gives the workers its loads start its own locations (`LocalRuntime.workerEnvironment`; a shared
server's model cache and folders). The heartbeat must be
shorter than its timeout, or a healthy worker could be killed between two pings.

Your JVM bounds what it accepts from a worker. A single payload (a result, an event, an error) may be up to
`maxPayload` bytes, 1 GiB by default, whether it comes over the socket or through shared memory: the size is checked,
against the frame and the shared file, before anything is mapped or copied. A call's events that wait for your
callback may take up to `eventBacklog` bytes, 256 MiB by default (one event always fits when none waits). Past either
limit the call fails, with an `IllegalStateException` or a `StreamOverflowException` that names the setting, and is
cancelled in the worker; the worker's other calls and its pings never wait for a slow callback. An error's causes,
stack frames and message are cut to a fixed size. A frame that names another instance than the one its call went to
is dropped, and logged by the call's id. A worker that sends something that can't be read at all is ended, and its
calls fail as in a crash. Of the worker's output, each line is kept to its first 8 KiB (the rest is dropped, and the
line says it was cut), and the last lines a `WorkerCrashedException` shows to 64 K characters in all. Set the limits
with `withMaxPayload` and `withEventBacklog`.

The class path is your JVM's `java.class.path`. An app that loads its classes some other way (a Spring Boot fat jar,
an IDE plugin's class loader) passes the jars the worker needs with `withClassPath`, with the same version of
fornax-core as its own: the two speak a protocol of their own, which may change between versions.

## With a ModelPool

`ModelPool` takes any loader, so a pooled model is isolated when its loader says so:

<!-- snippet: Isolation#pool -->
```java
try (var lease = pool.acquire("qwen3-4b", ModelPool.sizeOf(gguf) + (100L << 20),   // weights + the worker JVM
                              () -> LlamaModel.isolated(gguf.toString()))) {
    lease.model().chat(messages, Options.DEFAULT);
}
```

- **Budgets.** A model's memory is in its worker, so the size you pass still estimates it. Add about 100 MB for each
  worker JVM. The pool's budget then counts workers too.
- **Unloading** closes the model, which stops its worker and returns all its memory to the OS. Nothing is left
  behind in your JVM.
- **After a crash**, the pooled model stays in the pool and reloads on its next call. The pool doesn't see the crash:
  the lease's call fails with `WorkerCrashedException`, and the next caller pays for the reload. The same goes for a
  computation that fails, with `ModelFailedException`, and for a lost device: the worker restarts itself.

To serve many models from a few workers, with affinity, one budget and priorities, see
[Dispatch](/docs/guides/dispatch/).
