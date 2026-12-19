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
| `ctx.log()` | a `System.Logger` named for the plugin (`org.fornax4j.plugin.NAME`): INFO and above go to the server's log as `plugin NAME: ...`, on one line: line breaks and other control characters are written escaped (`\n`) |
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

- `admit(RequestHead head)` is `admit`'s check on the request's whole head (method, path, headers, client address),
  which also says who is asking, as the server's own routes identify their callers: the key's name, or, where the
  server's settings name a plugin to identify callers ([Access rules and records](#access-rules-and-records)), that
  plugin's caller. A plugin's listener is then no way round the server's own identification. Where such a plugin is
  named, `admit(method, host, origin, authorization)` asks it too, from those headers alone, and carries the caller it
  gave; where none is, that older method gives no caller: use `admit(RequestHead)` to have the key's.

Each gives an `Admission`: `refusal()`, `null` when the request may go on, else its `status` (401, 403 or 503), `code`
and `message`, generic, never repeating what was sent; `headers()`, the CORS headers to add, on a refusal too, so that
the page that sent it can read why; `preflight()`, a preflight to answer with 204 and those headers; and `caller()`,
who is asking, from `admit(RequestHead)` alone. When the listener's port is 0, the `Host` is checked against the port
of the plugin's `url()`.

To make a request's calls on the server's models as its caller, run them in `ctx.onBehalfOf(caller, () -> ...)`: the
server's access rules decide each call as that caller's, through the plugin (the `Action`'s `via` is the plugin's
name), so a rule changed during a long session applies from its next call; its records record the whole once, with
every action decided in it; and the calls run at no higher a class than the caller's own. Calls made outside it are
the plugin's own, each decided and recorded as `(plugin NAME)`'s.

**A loaded plugin is trusted.** It runs in the server's process, with the server's rights: the server takes any
`Caller` a plugin gives `onBehalfOf` as it is, and can't tell whether the plugin identified it. Load only plugins you
would trust with the server itself. What the access rules can see is that a call came through a plugin: its
`Action.via()` names the plugin (null for a request to the server's own routes), so a policy can tell "plugin X, for
alice" from alice, and refuse what mustn't be done through a plugin.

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

As the server stops, it calls each plugin's `stop`, all at once, before the models are unloaded, and waits for them 10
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

## Access rules and records

A server has four extension points so an organisation can add its own access rules and records. A plugin supplies
any of them from `ServerPlugin`'s optional methods, and does so only where the server's settings name it for that
point; with none named, the server behaves as it always has.

| Point | The plugin's method | Asked | Without one |
|---|---|---|---|
| Who is asking (`caller`) | `identifier()`: an `Identifier`, a `Caller` from the request's head | once per request, after the `Host` and `Origin` checks and before the body is read | the API key: its name in the keys file, `(open)` with no keys |
| Whether they may (`decision`) | `accessPolicy()`: an `AccessPolicy`, a `Decision` on a `Caller` and an `Action` | once per request (at each call for a plugin's), after the model's name is resolved and before anything loads or downloads | allowed |
| What was done (`record`) | `usageRecorder()`: a `UsageRecorder`, given an `Event` | once per request that decided an action or was refused, as it ends, off the request's thread | nothing recorded |
| Which models may run (`allowed-models`) | `allowedModels()`: an `AllowedModels`, the ids and SHA-256s allowed | with each decision, before the policy | an `--allowed-models FILE`, or every model |

Make the types with their factories (`Caller.of`, `Action.of`, `Decision.allow` and `refuse`, `Event.of`): a later
version may add components to the records, and keeps the factories as they are.

An `Action` names the kind of work (`chat`, `embed`, `images`, `speak`, `transcribe`, `load`, `unload`, `pin`, `unpin`,
`download`, ...; a later server may add kinds, so a policy should refuse one it doesn't know), the plugin it came
through (`via`, null for the server's own routes) and the model in one form however it was named, with its file's
SHA-256 where it is on disk, so that an alias, a reference and a path that name one model can't be told apart to get
round a rule:

- a catalogue alias by its catalogue id (`qwen3-4b`);
- a path by its real path (so `/m/./a.gguf` and a link to `/m/a.gguf` are `/m/a.gguf`), which is also what the engines
  then load, and what a model a plugin opens by a path is opened by (its `id()` is the real path);
- a Hugging Face reference with its `owner/repo` in lower case and no `@main`; where the server's cache has the model,
  its tag is the path in the repo of the file it picks, so `Owner/Repo:Q4_K_M`, `owner/repo@main:q4_k_m`,
  `owner/repo:Model-Q4_K_M.gguf` and, for a repo of one model, `owner/repo` are all `owner/repo:Model-Q4_K_M.gguf`.
  One not in the cache yet is decided on that form with its tag as given, a quant in lower case
  (`owner/repo:q4_k_m`): nothing is downloaded to decide it.

`GET /v1/models` lists paths and references as they were named, so write a rule on one in this form. An allowed-models
list may give a path or a reference as the server lists it.

Every route is decided, a request that names no model with the default model it gets, an image request that names a
text encoder in place of its model's own on that model too, and so are the calls plugins make through `ctx.fornax()`
and an embedding app's `FornaxServer.fornax()` (in a request, as its caller; outside one, as the server's own). Stopping
a download (`DELETE /v1/models/{id}/download`, which deletes its partial files) is decided as a `download` of the
model, and stopping and deleting a video job (`DELETE /v1/videos/{id}`) as a `video` on the job's model: one refused
leaves the download or the job as it was. With access rules, a video job is its caller's: another caller gets 404 for
its status, its clip, its deletion, and doesn't see it listed.

The server's own work, with no request behind it, is decided too, as the caller `(server)`: the models it starts with
(`-m`), a refusal of which stops the start, since the server would otherwise run a model its rules refuse (one given
by a path is loaded, and listed, by its real path, as a request's would be); and its
saved pins, one refused being logged and not pinned. Fornax4j Studio's own pages reach its models through its
embedded server's `fornax()` outside a request, so they are decided as `(server)` as well. Work that reaches the rules
with no request or server context at all is refused (503) and where it came from logged once, so a path that loses its
request's context fails closed.

An `Event` says who asked, for what (every action decided in the request, not only the first), how it ended and when:
never what was sent or answered. A request that ran no model and wasn't refused (`/health`, `GET /v1/models`) has no
record.

The server gives each request an id, `Action.request()` on every action it decides and `Event.request()` on its
record, so a plugin can match what it decided with what it records. The server makes it (an opaque, random value,
unique within one server run) and never takes it from anything a client sends. What one id covers:

- one HTTP request to the server's routes: every action decided in it and its one record; the calls a plugin makes
  inside it (`ctx.fornax()`, and an `onBehalfOf` run inside it, whose own record carries the same id);
- the server's own work at start (its saved pins, the models it starts with): one id for that start, shared by every
  action it decides and its one record;
- outside a request: each call a plugin makes on its own, and each call on an embedding app's `FornaxServer.fornax()`,
  has its own id; each `onBehalfOf` has one, shared by every call in it and its record, and by an `onBehalfOf` run
  inside it, whose own record carries the same id.

The plugins file names the plugin for each point (the builder's `callerFrom`, `decisionFrom`, `recordFrom` and
`allowedModelsFrom` do the same):

```properties
caller = sign-in
decision = sign-in
record = usage
# how long each may take to answer, in milliseconds (default 5000)
access-timeout-ms = 2000
```

A plugin named that the server hasn't, that fails to load, or that doesn't supply its point stops the server from
starting, naming it, as does one that doesn't give its point within the time limit: a missing jar never means no
rules. And the server fails closed: a caller the identifier doesn't know is refused (401); an identifier may refuse
with its own 401 or 403, reason and `WWW-Authenticate` challenge by throwing `IdentificationRefusedException`; one it
can't identify, or an action the policy can't decide, because the plugin threw, answered `null`, or took longer than
the time limit, is refused (503) with a generic message; an action refused is a 403 with the decision's reason. A
call past its time limit may go on running in the plugin; once 64 calls to one plugin's point are running, the next is
refused (503) at once until some end. A request's decision stands for the rest of it: a stream under way isn't cut
off by a rule changed meanwhile.

Records are written off the requests' threads, each within the time limit, and may land a moment after the response;
one that fails, takes too long, or finds 10,000 records already waiting is logged (once a run of them) and the request
goes on. A request never waits for its record. Losing single records that way is accepted, so that a slow recorder
never holds up requests: the server counts each record it drops for a full queue and tells the recorder
(`UsageRecorder.dropped(count)`, which does nothing by default) on the records' thread before the next record it
writes, so the trail says how big its gap is. A `dropped` that throws or takes too long is logged with the count, as
is a count the server stops before giving.

The SHA-256 an action carries, and an allowed-models list's SHA-256 lines, are the file's as it is decided; the engine
opens it a moment later. A model file's hash is kept while its size, its times and, where the file system has them,
its inode and change time are unchanged. Whoever may write the server's model files can change what runs, and is
trusted as the server is: keep model folders writable only by the server's user and those you trust.

Without a plugin for it, `fornax server --allowed-models FILE` (`FornaxServer.builder().allowedModels(path)`) gives
the list: one model to a line, its id as `GET /v1/models` lists it or the SHA-256 of its file, `#` for a comment. It
says what runs, so it is held to the keys file's rules on who may write it. It is read once, at start: one that
can't be read, isn't safe or is malformed stops the server from starting, and a change to it is seen by the next
server started. A plugin's list (`allowedModels()`) is asked at each decision instead, so it may change while the
server runs.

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

## Not yet

- **Routes on the server's own listener.** A plugin serves on a listener of its own for now. An app that embeds the
  server can add routes of its own there (`FornaxServer.Builder.route`), and find where a plugin serves with
  `FornaxServer.pluginUrl(name)`.
- **Fornax4j Studio's server** loads plugins only with the server in its backend (`FORNAX_STUDIO_ENGINE=server`), from
  the plugins file the app names (`FORNAX_STUDIO_PLUGINS`), with its voice plugin (`FORNAX_STUDIO_VOICE_PLUGIN`). Its
  own model pool, used otherwise, has none.
- **Out-of-process plugins**, for code that isn't trusted.
