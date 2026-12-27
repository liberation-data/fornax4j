---
title: Server plugins
description: Run your own code inside a Fornax4j Server's process, sharing its loaded models and memory budget, from a jar the operator pins by its SHA-256, or from the code of an app that embeds the server.
---

:::caution[Alpha]
Fornax4j is alpha. Please don't use it in production without talking to us first: [Liberation Data](https://liberation-data.com).
:::

A plugin is code that a [Fornax4j Server](/docs/guides/openai-server/) runs inside its own process. It uses the
models the server has loaded, and its calls count against the server's one memory budget, so nothing is loaded twice
and two processes never compete for the GPU. A plugin typically serves a protocol or an endpoint the server doesn't
have, on a listener of its own (one that needs WebSockets, say, which the JDK's HTTP server lacks), without forking the
server.

## The security model

A plugin is code in the server's JVM. The JDK has had no in-process sandbox since the SecurityManager was removed, so
**a plugin is trusted the moment it loads**. The protection is in what gets loaded:

- **Nothing loads unless its operator lists it.** A server loads plugin jars only from its plugins file:
  `plugins/plugins.properties` in its data directory, if there is one, or the file `--plugins FILE` names. On Linux and
  macOS that file, and every folder on its path, must be root's or the server's user's and written by no one else, as
  the keys file must, or the server doesn't start. Fornax4j never downloads code.
- **Each jar is pinned by its SHA-256** in that file. A jar that isn't the one pinned stops the server from starting,
  naming the plugin and the jar. The jar is copied to a folder of the server's own as it is hashed, and loaded from
  that copy, so the bytes checked are the bytes that run.
- **Each plugin has a class loader of its own that sees only the JDK and fornax-api**: none of the server's classes,
  the engines', or another plugin's, so its libraries and theirs never clash. That keeps them apart, not out: like any
  code in the JVM, a plugin can still reach the server's objects by reflection. A jar that packs fornax-api's classes
  in, or whose manifest's `Class-Path` names more jars (which no pin would cover), is refused.
- **A plugin's own listener binds to loopback** unless its operator sets another address, and the server refuses to
  start with one set to any other address unless the server has an API key (`--api-key` or `--keys`), which the
  plugin's [guard](#its-own-listener) then requires.
- **Its memory goes through the server's model pool**, so one plugin can't overcommit the GPU. The `Fornax` it is
  given is the API surface it uses, not a security boundary.

Untrusted extensions belong out of process: a later option, not this one.

A plugin an app that embeds the server gives it from its own code ([below](#a-plugin-from-the-apps-own-code)) has no
jar, pin or class loader of its own: it is the app's code, already in the JVM and trusted as the rest of it is. Its
listener is held to the same rule as a jar plugin's, and it gets the same context.

## Writing a plugin

A plugin is one jar holding one implementation of `org.fornax4j.api.plugin.ServerPlugin`, built against
`org.fornax4j:fornax-api` without packing it in (Gradle's `compileOnly`, Maven's `provided` scope), and named in the
jar's `META-INF/services/org.fornax4j.api.plugin.ServerPlugin`. Anything else it uses, it packs into its
one jar. This one lists the server's models on a listener of its own:

<!-- snippet: ModelsPlugin#plugin -->
```java
import com.sun.net.httpserver.HttpServer;
import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.plugin.Admission;
import org.fornax4j.api.plugin.PluginContext;
import org.fornax4j.api.plugin.ServerPlugin;

import java.net.URI;
import java.nio.charset.StandardCharsets;

/** Lists the server's models on a listener of its own: GET / answers with their names, one a line. */
public class ModelsPlugin implements ServerPlugin {
    private HttpServer http;

    @Override public String name() { return "models-list"; }

    @Override public void start(PluginContext ctx) throws Exception {
        http = HttpServer.create(ctx.listenAddress(), 0);
        http.createContext("/", ex -> {
            var h = ex.getRequestHeaders();
            // the server's own checks: Host, Origin and CORS, and its API key
            Admission a = ctx.guard().admit(ex.getRequestMethod(), h.getFirst("Host"), h.getFirst("Origin"),
                    h.getFirst("Authorization"));
            a.headers().forEach(ex.getResponseHeaders()::set);
            if (!a.admitted() || a.preflight()) {
                ex.sendResponseHeaders(a.admitted() ? 204 : a.refusal().status(), -1);
                ex.close();
                return;
            }
            // the server's own models, in-process: nothing loads twice
            byte[] body = String.join("\n", ctx.fornax().models().stream().map(ModelInfo::id).toList())
                    .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            try (var out = ex.getResponseBody()) { out.write(body); }
        });
        http.start();
        ctx.log().log(System.Logger.Level.INFO, "listing models at {0}", url());
    }

    @Override public URI url() {
        return URI.create("http://127.0.0.1:" + http.getAddress().getPort() + "/");
    }

    @Override public void stop() { http.stop(1); }
}
```

`name()` is from 1 to 64 lower-case letters, digits and hyphens; the plugins file lists the plugin by it. `version()`
is its jar manifest's `Implementation-Version` unless it says otherwise. `url()` is where its listener serves, once
started (`null`, the default, for a plugin with none).

### What a plugin is given

`start(PluginContext ctx)` gives it:

| | |
|---|---|
| `ctx.fornax()` | the server's models, in-process: a `Fornax` over the server's own engines and model pool, the same objects `Fornax.open()` gives (`transcriber(id)`, `speaker(id)`, `chat(id)`, `models()` and the rest). A model the server has loaded is used as it is, and what a plugin's calls load and hold counts against the server's budget, as a request's does. The server owns it: `close()` does nothing, and it is closed once the plugin has stopped. On a server given stand-ins, it serves those instead ([Testing a plugin](#testing-a-plugin)) |
| `ctx.config()` | the plugin's own settings from the plugins file (or given with it to the builder), read-only |
| `ctx.log()` | a `System.Logger` named for the plugin (`org.fornax4j.plugin.NAME`): INFO and above go to the server's log as `plugin NAME: ...`, on one line: line breaks and other control characters are written escaped (`\n`). Safe from any thread, the plugin's own included, from `start` on; after `stop` its lines still go to the server's log |
| `ctx.auth()` | the server's API keys: `accepts(key)` checks one, hashed and compared in constant time, against the keys as they are now (a key added or revoked in the keys file is seen within a second); `required()` says whether the server takes keys at all |
| `ctx.listenAddress()` | where its own listener is to bind: the plugins file's `listen` (or the address given with it to the builder), else `127.0.0.1:0` (loopback, any free port) |
| `ctx.guard()` | the server's own request checks, for its listener (below) |
| `ctx.audioDecoder()` | the server's audio decoder, for a plugin that takes compressed audio, or empty where the server can't decode ([Decoding audio](#decoding-audio)) |

### Its own listener

`ctx.guard()` holds a plugin's listener to the rules the server's own routes are held to ([who may call
it](/docs/guides/openai-server/#who-may-call-it)), by the same code. Give it each header's value as the request has it,
or `null` when it hasn't the header:

- `admit(method, host, origin, authorization)` is the whole check: the `Host` (on loopback, a loopback name or address
  and the listener's port, which refuses DNS rebinding), the `Origin` (a web page only from an origin allowed with
  `--cors`), a CORS preflight (an `OPTIONS` with an `Origin`, which carries no credentials and is answered), and, when
  the server has keys, `Authorization: Bearer <key>` for one of them.
- `admitOrigin(method, host, origin)` is the same without the key: for a plugin whose callers send their credential
  another way (a query parameter, a first message), which it then checks with `ctx.auth().accepts(key)`. It is a
  method of its own so that skipping the key is always a visible choice, never a `null` header that happens to skip it.

Each gives an `Admission`: `refusal()`, `null` when the request may go on, else its `status` (401, 403 or 503), `code`
and `message`, generic, never repeating what was sent; `headers()`, the CORS headers to add, on a refusal too, so that
the page that sent it can read why; and `preflight()`, a preflight to answer with 204 and those headers. When the
listener's port is 0, the `Host` is checked against the port of the plugin's `url()`.

### Decoding audio

A plugin that takes audio files in compressed formats doesn't bring a decoder of its own: it asks the server's,
`ctx.audioDecoder()`. `decode(bytes, options)` takes a whole file's bytes (a stream is decoded once all of it has
come) and gives the audio as 32-bit float samples (`DecodedAudio`: `samples`, `sampleRate`, `channels`, `seconds()`),
at the rate and channels `DecodeOptions` asks for (16 kHz mono for speech recognition:
`DecodeOptions.DEFAULT.withSampleRate(16000).withChannels(1)`), or the input's own. It reads what fornax-av reads
([Decoding audio](/docs/guides/audio-decoding/)): MP3, Ogg Opus and Vorbis, FLAC, WebM and WAV, as `containers()` and
`codecs()` list them; `withContainers` and `withCodecs` narrow a call to those an endpoint promises.

- **Where it decodes.** In one worker process of the server's, confined by Landlock, with FFmpeg's libraries, never in
  the server's process or the plugin's. It starts on the first decode and ends with the server. A plugin neither opens
  nor closes it.
- **When it's empty.** The server checks once, the first time a plugin asks, without starting the worker: decoding
  is on Linux only for now, needs FFmpeg's libraries on the server's class path (a `fornax-ffmpeg` jar, which the
  `fornax` command's distribution has), and a kernel whose Landlock can confine the worker. The server's log says
  which was missing. A server older than this method answers empty too.
- **Its bounds.** Each call keeps to its options' bounds: the input's size (`maxInputBytes`, 100 MiB by default) and
  length (`maxDuration`, 30 minutes), the samples it returns (`maxDecodedBytes`, 128 MiB: they land in the server's
  heap), and its time (`timeLimit`, 60 s). Past one, `AudioDecodeException` says which in its `reason()`:
  `UNSUPPORTED_FORMAT`, `CORRUPT`, `TOO_LONG`, `TOO_LARGE`, `TIMED_OUT` or `DECODER_CRASHED`. Its message never quotes
  the input.
- **One at a time.** The server's plugins share the one worker, and their calls queue in the order they come. The
  wait counts toward a call's `timeLimit`, so a call never waits longer than its own limit. The worker's start, on the
  first call and after a crash, isn't counted, and a decoder that doesn't stop at the limit is ended with its worker
  within two seconds. A decode that crashes the worker fails as `DECODER_CRASHED`, and the next call starts a new one.
  The worker's memory is its own, outside the server's model budget.

### Start and stop

The server calls `start` once its models given to start with (`-m`) have loaded, before it answers requests, in the
order of the plugins' names. A plugin whose `start` throws stops the server from starting, naming the plugin: those
started before it are stopped again. Long-running work belongs on the plugin's own threads.

A plugin named for the server's `caller`, `decision` or `record` ([Rules and records](#rules-and-records)) starts
first, before the server's own start work (its saved pins restored, the models it starts with loaded and warmed up),
so that work is decided on and recorded by a plugin that has taken its settings: the `decision` plugin first, then the
`record` one, then the `caller` one, then the server's own work, then the other plugins by name. Such a plugin's
`start` can use `ctx.fornax()`, its calls decided on as `(plugin NAME)` by the policy, started by then (but for the
`decision` plugin's own `start`, whose calls its policy decides on before that start has returned, so a policy not
ready yet should refuse rather than allow); no model given to start with is loaded yet. The records of calls made
before the `record` plugin has started are given to it once it has.

As the server stops, it gives the records still waiting to their plugin, then calls each plugin's `stop`, all at once,
before the models are unloaded, and waits for them 10
seconds at most (less when `--shutdown-seconds` gives less): a plugin still stopping then is interrupted, named in the
log, and left. A plugin still in `start` as the server stops is waited for in the same time, and stopped if its
`start` returns; past that its `start` is interrupted. Its `Fornax` is closed after, so nothing it left running can
open, list or load a model through it as the pool closes; a model it opened before is cut off as the engines close.

## Installing a plugin

The operator puts each jar in the `plugins` folder of the server's data directory (`--data-dir`, or
`FORNAX_DATA_DIR`; by default `$XDG_DATA_HOME/fornax/server` or `~/.local/share/fornax/server` on Linux,
`~/Library/Application Support/fornax/server` on macOS and `%LOCALAPPDATA%\fornax\server` on Windows) and lists it,
with its SHA-256, in `plugins.properties` there. `fornax server` loads that file when it is there; `--plugins FILE`
names another instead:

```sh
sha256sum models-list-1.0.jar      # 3f5a...  models-list-1.0.jar
fornax server -m qwen3-4b                                            # DATA-DIR/plugins/plugins.properties
fornax server -m qwen3-4b --plugins /etc/fornax/plugins.properties   # another file
```

```properties
# where the jars are (default: this file's folder); relative to this file's folder
dir = /opt/fornax/plugins
# a plugin, by its name: its jar (in dir, or a path) and the jar's SHA-256, both required
plugin.models-list.jar = models-list-1.0.jar
plugin.models-list.sha256 = 3f5a...
# where its own listener binds (default 127.0.0.1:0); an address past loopback needs the server's API key
plugin.models-list.listen = 127.0.0.1:8095
# anything else under plugin.NAME. is the plugin's own setting, in ctx.config() without the prefix
plugin.models-list.greeting = hello
```

It is a Java properties file, so a backslash escapes: write a Windows path with `/` (or `\\`). A line the server
doesn't take is refused, rather than a misspelt one ignored, and so is a line given twice. A jar in `dir` that the file doesn't list isn't loaded.
An app that starts the server itself gives the file to `FornaxServer.builder().plugins(path)`: the builder loads no
file of its own accord. Updating a plugin is replacing its jar and its pin, then restarting the server.

The plugins file says what code runs in the server, so it is held to the keys file's rules (see
[API keys](/docs/guides/openai-server/#api-keys)). On Linux and macOS the server doesn't start when the file can be
written by its group or others, is in a folder they can write, isn't root's or the server's user's, or has a folder or
link on its path that isn't root's or the server's user's or that its group or others can write (a sticky one such as
`/tmp` aside): whoever could would name a plugin of their own. The refusal says which, and the `chmod` that fixes it:

```text
plugins file /srv/fornax/plugins/plugins.properties can be written by group, who could name a plugin of their own: chmod g-w /srv/fornax/plugins/plugins.properties
```

A `dir` set in the file is held to the same rule for its folder and the folders on its path: no one else could run a
jar from it, as each is pinned, but one put in place of a pinned jar would stop the server starting. Keep the file and
its folders the server user's alone, such as `plugins` in the data directory (0700).

## A plugin from the app's own code

An app that embeds the server, and ships a plugin in its own code, gives it to the builder instead: no jar, no pin and
no plugins file. The pin is there so that a server runs only the third-party code its operator chose; the app's own
code is already in its JVM, so there is nothing to pin. Third-party jars still go through the plugins file.

<!-- snippet: EmbeddedPlugin#builder -->
```java
import org.fornax4j.server.FornaxServer;

import java.net.InetSocketAddress;
import java.util.Map;

// the app's own plugin, from its own code: no jar, pin or plugins file
var server = FornaxServer.builder()
        .plugin(new ModelsPlugin(), new InetSocketAddress("127.0.0.1", 8095), Map.of("greeting", "hello"))
        .build().start();
try {
    // the plugin is running, beside the server's own routes, on the same models
} finally {
    server.close();
}
```

`plugin(plugin, listen, settings)` takes the instance, where its listener binds (`null` for `127.0.0.1:0`, as a plugins
file without a `listen` line gives) and its own settings (copied; `Map.of()` for none). Its name is its `name()`, held
to the same rule, and no two plugins may share one, given to the builder or listed in the plugins file: `build()`
fails, naming both. From then on it is a plugin like any other, by the same code: an address past loopback needs the
server's API key (`apiKey` or `keysFile`), or `build()` fails; it starts among the others in the order of their names,
with the same `ctx`; a `start` that throws stops the server from starting, naming it; and it stops before the models
unload. It runs in its own class's loader, as the rest of the app does. Call `plugin` once for each. An instance runs
in one server at a time: `build()` fails for one that another server, not yet closed, holds, such as the same builder's
earlier server, or one whose `start` or `stop` was still running when its server gave up waiting for it (a new instance
runs then).

`GET /health` lists the plugins running: `"plugins": [{"name": "models-list", "version": "1.0", "url":
"http://127.0.0.1:8095/"}]`, and the server's log says each one as it starts.

## Voice on this computer

A plugin that listens and speaks on its own listener, and keeps keys of its own, such as
[Mauna](https://github.com/liberation-data/mauna), can serve voice to an app beside the server through the server's
own port. `fornax server --voice-plugin NAME` (`FornaxServer.Builder.voicePlugin`) adds, beside `/v1` and under the
server's checks and keys:

| Route | Answer |
|---|---|
| `GET /api/voice` | `{available, reason, baseUrl}`: whether the plugin NAME has started, listens on loopback, a GPU is here (one of the server's devices isn't the CPU) and it has a speech recognition model and a voice (its `GET /v1/models` lists `stt` and `tts`); `reason` says which isn't so; `baseUrl` is its own listener, only ever a loopback one |
| `POST /api/voice/keys {"user"}` | `201 {keyId, key, baseUrl}`: a key for that user's listen and speak sockets only; a 409 with the reason while voice isn't available |
| `DELETE /api/voice/keys/{keyId}` | 204 revoked; 404 for no such key; 503 while the plugin isn't running |

The server keeps no keys for these: it asks the plugin's own key routes (`GET /v1/projects`, `POST` and `DELETE
/v1/projects/{id}/keys`) over loopback with the caller's key, which the plugin takes as an admin key, as it takes every
key of the server's (`ctx.auth()`). A key made so is in neither `--api-key` nor the keys file, so it opens nothing on
`/v1`. All of a request's calls to the plugin end within 4 seconds; one that doesn't answer in time is a 502 to a POST
or DELETE, and `GET /api/voice` says so in `reason`.

## Rules and records

A plugin can supply the server's rules on who may use which model, and where a record of each request goes. The
plugins file names the plugin for each, by its name (or the builder's `callerFrom`, `decisionFrom` and `recordFrom`):

```properties
caller = rules     # ServerPlugin.identifier(): who a request is for, in place of the API keys
decision = rules   # ServerPlugin.accessPolicy(): whether they may do what they ask of a model
record = rules     # ServerPlugin.usageRecorder(): what was done, off the request's thread
```

- **Who.** An `Identifier` is given the request's head (method, path, headers, client address), after its `Host` and
  `Origin` are checked and before its body is read, and returns a `Caller`: null is a 401, an
  `IdentificationRefusedException` its own 401 or 403 (with a `WWW-Authenticate` challenge, if any). Without one, a
  request's caller is named after its API key, or `(open)` on a server with no keys. A name in brackets is the
  server's own (`(open)`, `(server)`, `(plugin NAME)`): an identifier that gives one fails the request with a 503.
  A caller's name and attributes are recorded and logged as given, so they hold labels (a team, a plan), never what a
  caller sent.
  With one, a video job is seen only by the caller named for the request that made it.
- **Whether.** An `AccessPolicy` decides each `Action`: what is asked (`run`, `load`, `pin`, `unpin`, `unload`,
  `download`, `cancel`, `estimate`, `info` or `observe`), what the model is used as (`chat`, `embedding`, `rerank`,
  `image`, `video`, `speech`, `transcription`, `song`, `detection` or `stems`), the model's id as `GET /v1/models` lists
  it, the SHA-256 of its main file (the Hub's for a file it keeps in LFS, before its download too; none for a file it
  keeps in git until that is downloaded, when it is decided on again), the request's id, and the id of the call it is
  decided for (`call`, below). Every kind reaches the policy, for requests and for the server's own callers alike (a listing asks `info`, a start with models `load`), so a
  policy answers each; a later release can add a kind or a use, so a policy should refuse one it doesn't know. It is
  asked by the server's runtime once a model's name is resolved to its files and before any is downloaded, loaded or
  read, once per call for each action on each model. Files the runtime runs beside a model (a live transcription's
  VAD, an image set's prompt upsampler) are decided on as models of their own, with no use, each a `run`. A refusal is a
  403 with its reason. A listing leaves out a model whose `info` is refused, and asked for by id it is a 404, as a model
  not here is. Nor does an `insufficient_memory` 409 name it: the memory error names only models the caller may see,
  asking `info` of each model holding the memory, and one refused, or that couldn't be decided on, is left out of its
  `holders` and its message ([the 409's fields](/docs/guides/openai-server/#load-unload-and-pin)). Once one couldn't be
  decided on, the rest aren't asked, and are left out too. That `info` refused is no refusal of the request: it is
  recorded `FAILED`, as a 409 is. A policy that implements `BatchAccessPolicy` is asked about all of a listing's models
  in one call, `decideAll(caller, actions)` (`GET /v1/models`, and what answers through the listing:
  `GET /v1/models/{id}`, a download's answer and its cancel's), and answers a `Map<Action, Decision>`: exactly one entry
  for each action given, keyed by that action, so it may be built in any order, with no null key or value, each meaning
  what `decide` would answer for it alone, all within the one time limit. A plain `AccessPolicy` (a lambda, a proxy) is
  asked `decide` on each model, each its own call with its own time limit. A policy that does better with the actions
  together (one that writes each decision durably before it answers can write them all at once) may implement it. The
  call holds each action the request hasn't decided yet, once; a model the allowed-models file refuses isn't in it, and
  an image set's prompt upsampler whose set the file hasn't let through yet is asked of `decide` alone once it has. On
  success, a listing's record holds the actions its lone decides would, each asked or not as then, those in the call
  first, save for a model that changed or went between the call and the listing, whose action as the call found it stays
  in the record too. A map whose keys aren't exactly the actions given (one missing, or one for an action not given),
  null, or holding a null key or value or anything but a `Decision` fails the listing with a 503, none of it taken, as a
  policy that throws or is late does, and every action in the call is recorded as asked where the call was made, since
  all were then handed to the policy; a call given up on before its thread began it, or refused a place, records them
  not asked.
- **Who sees the server's activity.** One kind is asked of the server, not of a model: `observe`, with model `(server)`
  and no use or SHA-256, once per `GET /health`, once per `GET /v1/models/{id}/estimate` (after the estimate's own
  `estimate` of its model) and for a request refused for want of memory. It decides whether the caller may see what the
  server is doing now, which tells of its other callers' work. Refused, the request isn't: it is answered as it would
  be, with less in it.
  - `/health` keeps `status`, `load`, `downloads`, `context_sizes`, `idle_minutes`, `video`, `detection` and each device
    and plugin, so a liveness check works for every caller. It leaves out `gpu` (what runs and waits, and `last_job`,
    which names a model), `budget`, each device's `memory_free` and `memory_total`, its `label` then without the
    memory (fixed or not, beside what an estimate's `fits` says is free they would tell what the models hidden from the
    caller hold), `memory_checked_at`, and each plugin's `url`: a plugin is `{"name", "version"}`, as in
    `GET /v1/info`.
  - An estimate keeps, for each size, `context_length`, `memory_bytes`, `fits` and `pin_fits`, with `reason` and
    `pin_reason` where one doesn't fit, and leaves out the server-wide totals: `budget_bytes`, `available_bytes`,
    `pin_cap_bytes` and `pinned_bytes`.
  - An `insufficient_memory` 409, from any route, keeps only the model's `id` and `pinned`, `needed_bytes`,
    `max_context_length`, `limit` (`budget` or `pin_cap`) and the `holders` (each with its `id`, `resident_bytes`,
    `pinned` and `in_use`), and adds `visible_holders_bytes`, the sum of the `resident_bytes` of the holders it lists
    (the pinned ones alone for `pin_cap`; for `budget`, those in use too, so not strictly what unloading them would
    free), so the caller can still act on it; the message quotes that sum and names no model. Its `holders` are only
    those the caller may see (above), so a hidden holder's size isn't in that sum either. Anything else, `budget_bytes`,
    `available_bytes` and `pin_cap_bytes` among it, is left out, and its message quotes none of those. Here `observe` is
    asked only once the request is refused for memory.

  A refused `observe` hides the server's memory totals, but some of what the server is doing stays visible:
  - whether a load fits: `fits`, `pin_fits` and the 409 always answer that. One estimate asks up to 16 `context_length`s
    and gives each one's `memory_bytes` with them, so a single call narrows the free memory and the pin cap's room to
    one size step;
  - a video job's own `queue_position`;
  - each device's `description`, such as its GPU's model, from which its total memory may be inferred;
  - timings: detection's `waited_ms` and `loaded_ms`, and a stream's comment that its model is loading.

  Not yet covered, and planned: the voice plugin's address on `GET /api/voice`, and the video 429s' totals of kept clips
  and their `Retry-After` timing.

  A policy that fails on `observe` (throws, answers null or is late) gets the same reduced answer (a `200` for
  `/health`), not a 503, so a liveness check keeps being answered. For a policy that hangs, that is after the policy's
  time limit (5 s), longer than a 1 s probe timeout such as Kubernetes' default. The request's `Event` is `FAILED` with
  that `200`, and the failure is logged. Without a policy, every caller gets the whole of each, as before, and a
  recorder alone isn't given a record of each `/health`. With a policy, every `GET /health`, so every liveness probe,
  asks it about `observe` and makes an `Event`, where before it asked nothing: a recorder that counts events sees one
  for each probe. A policy that refuses a kind it doesn't know, as it should, gives its callers the reduced view until
  it allows `observe`.
- **What.** A `UsageRecorder` is given an `Event` for each call that decided on a model or on `observe`, or was
  refused: its caller (none for a request refused before it was known), its actions, how it ended (`COMPLETED` for a
  request answered in full, a listing that left out a refused model among them; `REFUSED`; `FAILED`, a supplier's 503, a
  stream that ended in an error event and a reduced `/health` or estimate whose `observe` the policy failed on among
  them; `CANCELLED` for a client that went), its status and times, its request's id, and its call's id (`call`). Every
  action it lists carries that `call`, so a policy can match each decision to its own record: one request can have
  several calls under it (a video's clips, a saved pin decided as `(server)`) deciding the same action at once, each
  with a call id of its own. For a request's own call, `call` is the request's id. Ids are random UUIDs, not counters,
  so ids kept across a restart don't repeat. It also carries `gpuTime`, how long its call's engine calls held their
  turns of the GPU: their work once their turn was given, prefill and generation alike, less the time they were parked
  for other work, and zero for a call that ran no GPU work the server could tie to it. It is the time a call held its
  seat, not a share of the device: calls the gate runs at once (live and interactive ones, a chat model's slots) each
  count their whole span. A call whose client hung up while its engine work ran on (a drawing still stopping) is counted
  in full: its record waits for that work to end, up to 60 seconds, and `gpuTimeComplete` is false for one made when
  that wait ran out or the server stopped, its `gpuTime` then what was held so far. And `bodySha256`, the SHA-256 of its request's body as the
  client sent it (a chunked transfer's framing taken off, no gzip undone), worked out as the server read it and never
  buffered: null for a call with no body of its own (a video's clip, a saved pin, the server's own work, whose request's
  own record has it), and for a request whose body wasn't read to its end (one its identifier refused, a `GET`), never
  a part of one. Each action is marked by whether it was
  handed to the policy (`asked(i)`): true for one it allowed or refused, and for one whose call to it threw, answered
  null or was late, as the policy may have kept its decision on it; false for one the allowed-models file refused, one
  the policy wasn't called for (64 calls to it still running, a call timed out before it began, the server closing), and
  every action with no policy. An `insufficient_memory` 409's record holds the `info` actions it decided on the models
  holding the memory too, besides the call's own, so a recorder sees them in the caller's record. A call's record
  holds every action it will ever decide on: one still being handed to the policy as the call ends is waited for and
  marked as it then was, and once the record is made, the call's later decisions (work still running for a client
  that went) are refused with a 503 ("the request has ended"), the policy not asked. Records are written one at a time
  on a thread of the server's own; past 10,000 waiting, a record is dropped and counted, and the count given to
  `dropped(count)` before the next record: the outcomes of those calls are missing from what the recorder sees, so
  one that relies on them can note the gap.
- **Which models at all.** `fornax server --allowed-models FILE` (the builder's `allowedModels`) runs only the models
  the file lists, whatever a policy says: see the server guide's
  [Allowed models](/docs/guides/openai-server/#allowed-models).

Each is asked within 5 seconds (`AccessPolicy.TIME_LIMIT`), on a thread of its own, at most 64 calls to each running at once (those past their
time limit included; a listing's `decideAll`, where the policy implements `BatchAccessPolicy`, is one call, its 5 seconds
for all its models), and the server fails closed: an identifier or a policy that throws, answers null or is late
fails the request with a 503 and a generic message (a recorder's record is lost, as below), and a plugin named that the server hasn't, or that supplies nothing,
stops it from starting. Without any of them, the server sets no rules and works as it always has.

Past the 5 seconds, the call's thread is interrupted, and whatever it returns or throws after that is ignored. For an
`Identifier` or an `AccessPolicy` the request fails with a 503, even where the late answer is an allow, and its
`Event` is `FAILED` with status 503; for a `UsageRecorder`, that record isn't given again, and the request it is of
was answered already. So a plugin that keeps its own record of what it allowed should take each call's outcome
from the `Event` its `UsageRecorder` is given, not from its `decide` or `identify` having returned. Each should respond
to the interrupt, as blocking calls that throw `InterruptedException` do, or by checking `Thread.interrupted()`: a
call still running holds one of its 64 places until it ends. A hook that waits on something of its own (a service it
asks, a store it writes to) should bound that wait below the limit, so it answers in time.

What is held to the rules: every HTTP route's models, the server's own work at start (its saved pins, the models it
starts with, as caller `(server)`), each plugin's `start` (as `(plugin NAME)`), and a video job's clip, made for the
caller whose request asked for it, who alone sees the job; a video is decided on when it is asked for, so one refused
makes no job. A request that loads a model the server keeps pinned, and that isn't pinned, loaded and well now, pins
it, and that `pin` is the server's setting, not the caller's: it is decided and recorded as `(server)`, in an `Event` of its own with the
request's id and a call id of its own (its `Action` carries both), while the request's own `run` is decided as its caller's. A `pin` refused there is
logged and not applied: the request goes on with the model loaded without that pin (one still pinned from before it failed keeps its pin), and the next request that loads it decides
the pin again. A pin that fails otherwise (over the pin cap or the memory budget, or a policy that fails: a 503)
fails the request. With a policy or a recorder, a call with no request behind it (a plugin's own threads, or an embedding
app's `FornaxServer.fornax()` outside one of its routes) is refused with a 503, and where it came from logged: there is
no caller to decide for. Its listing (`fornax().models()`) fails with that 503 too, as the server's own listing fails
with a policy that is down, rather than leaving the models out as refused. With the allowed-models file alone, such a call is held to the file, which is the same for
every caller.

A plugin's own call through `ctx.fornax()` that the rules refuse, or that they couldn't decide on, throws fornax-api's
`RefusedException` (an `IllegalStateException`), which a plugin can catch, as it sees fornax-api alone: its `status()`
is 403 for a refusal, with the policy's reason as its message, or 503 where the rules couldn't decide
(`isUndecided()`), and `code()` is the server's error code (`forbidden`, `server_error`). A plugin that answers clients
of its own tells them a refusal as a model not available to them, and an undecided one as a 503, "the server couldn't
decide just now: try again", never as a model that isn't there. Its listing leaves out a model whose `info` is refused,
and throws an undecided one, as the server's `GET /v1/models` does. What is trusted, as the server itself is: code in the server's JVM that uses fornax-core directly, and anyone
who can write the model cache, the model files or the server's files as the server's own OS user.

## Required plugins

The plugins file can go missing, or lose a plugin's lines, and a server started then runs without that plugin. To
stop that, name the plugins the server must have when you start it, apart from the file:

```sh
fornax server --require-plugin rules:caller,decision,record --require-plugin models-list
```

Each `--require-plugin NAME[:POINT,...]` (the builder's `requirePlugin(name, points)`, with `FornaxServer.Point`)
names a plugin that must be loaded and must start, and, for each `POINT` (`caller`, `decision` or `record`), be the
plugin the plugins file names for it. A name given again adds its points. A plugin not loaded, or not the one named for
a point, stops the server before any plugin starts or any model loads, the error saying which plugin and what is
missing:

```text
plugin rules is required for decision, but the plugins file names no decision
plugin rules is required for decision, but the plugins file names plugin other for decision
plugin rules is required, but the plugins file names no plugin rules
plugin rules is required, but the server has no plugins file
```

A required plugin whose `start` throws stops the start, as any plugin's does.

A required plugin is matched by its name, not by its jar or its code, so whoever can edit the plugins file can still
put another jar under that name. Keep the plugins file, and the jars it names, writable only by those you'd let choose
the server's plugins, as for any plugin.

## Testing a plugin

A plugin's integration test can run a real server, and the plugin's own code unchanged, without native libraries or
model files: give the server a stand-in for each model the plugin uses with `FornaxServer.builder().standIn(model)`.
A stand-in is any fornax-api model of the test's own (a `Chat`, `Speaker`, `Transcriber` and so on). The plugin's
`ctx.fornax()` gives each one under its `id()` (`transcriber(id)`, `speaker(id)`, `chat(id)` and the rest, as the
traits it lists in `capabilities()` allow, as on a server with models: a trait a stand-in hasn't is an
`UnsupportedCapabilityException`, and an id no stand-in has an `UnknownModelException`), and `models()` lists them as
loaded. A `load`, `pin`, `unload` or `unpin` of one changes nothing.

<!-- snippet: PluginTest#standin -->
```java
import org.fornax4j.api.Speaker;
import org.fornax4j.api.Transcriber;
import org.fornax4j.server.FornaxServer;

import java.nio.file.Path;

// ears and voice: the test's own Transcriber and Speaker, with the ids the plugin asks for
var server = FornaxServer.builder().port(0).plugins(pluginsFile)
        .standIn(ears).standIn(voice)
        .build().start();
try {
    // the plugin is running: call its listener; its ctx.fornax().transcriber(ears.id()) gives ears
} finally {
    server.close();
}
```

With any stand-in given, the server makes no engines and loads no native library. Its own `/v1` routes serve none of
the stand-ins: they answer as a server with no models does. The stand-ins are the test's, so the server never closes
them. `standIn(null)` throws at once, and `build()` refuses two stand-ins with the same id, and stand-ins together
with models of the server's own (`model(...)`). Stand-ins are for tests only.

### Its rules and records on `/v1`

A stand-in serves only the plugin's `ctx.fornax()`, and `build()` refuses stand-ins together with a policy, a recorder
or an allowed-models file. A plugin that supplies rules or records tests them with `TestEngines`, from fornax-server's
test fixtures: a real server whose `/v1` routes run through the server's own runtime, its identifier, policy,
recorder and allowed-models file, as on a server with models, over an engine that loads nothing and needs no native
library. In Gradle:

```kotlin
dependencies {
    testImplementation("org.fornax4j:fornax-server:0.4.10")
    testImplementation(testFixtures("org.fornax4j:fornax-server:0.4.10"))
}
```

In Maven, the same artifact with the classifier `test-fixtures`, beside fornax-server itself:

```xml
<dependency>
    <groupId>org.fornax4j</groupId>
    <artifactId>fornax-server</artifactId>
    <version>0.4.10</version>
    <scope>test</scope>
</dependency>
<dependency>
    <groupId>org.fornax4j</groupId>
    <artifactId>fornax-server</artifactId>
    <version>0.4.10</version>
    <classifier>test-fixtures</classifier>
    <scope>test</scope>
</dependency>
```

`TestEngines.builder(dir, models...)` writes each catalogue model named to `dir` as a Hugging Face cache holds a
download, but with each file only a GGUF header, and gives `FornaxServer.builder()` with engines over them. The server
lists each model by its catalogue id, and its policy decides on it with the SHA-256 of its main file, as on a server
that downloaded it, so an allowed-models file may name either. The engine's replies are canned: a chat's is "Hi.", and
each other use's is as small.

<!-- snippet: PluginTest#testengines -->
```java
import org.fornax4j.server.TestEngines;

// dir: a folder of the test's own, such as a JUnit @TempDir; the plugins file names the plugin and its rules
var server = TestEngines.builder(dir, "qwen3-0.6b").port(0).plugins(pluginsFile)
        .build().start();
try {
    // POST /v1/chat/completions with "model": "qwen3-0.6b": the plugin's policy is asked to run qwen3-0.6b,
    // the engine answers "Hi.", and the plugin's recorder is given the request's record
} finally {
    server.close();
}
```

The engines' own settings are fixed, so that a test runs the same on any machine: models load as requests ask for
them, none at start, nothing is downloaded, the budget is 1 GiB, each model has its own context and runs one request at
a time, and none is unloaded for being idle. So the builder's `model`, `hub`, `allowDownloads`, `loading`, budget, pin
cap, context, `parallel`, `fullWindowCache`, idle, `languageEngine` and `pullListener` settings don't apply to them,
and `/health` says the engines' own loading and budget. `build()` refuses a `standIn`: the plugins are served the
engines' models. The rest of the builder applies. The server closes the engines when it closes. They are for tests
only: a production server has no such engine, and nothing in its options gives one.

## Not yet

- **Routes on the server's own listener.** A plugin serves on a listener of its own for now. An app that embeds the
  server can add routes of its own there (`FornaxServer.Builder.route`), and find where a plugin serves with
  `FornaxServer.pluginUrl(name)`.
- **Fornax4j Studio's server** loads plugins only with the server in its backend (`FORNAX_STUDIO_ENGINE=server`), from
  the plugins file the app names (`FORNAX_STUDIO_PLUGINS`), with its voice plugin (`FORNAX_STUDIO_VOICE_PLUGIN`). Its
  own model pool, used otherwise, has none, and neither has the shared server (`FORNAX_STUDIO_ENGINE=shared`).
- **Out-of-process plugins**, for code that isn't trusted.
