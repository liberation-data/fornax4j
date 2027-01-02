---
title: Chat through fornax-api
description: One Chat interface for a model in-process or on a Fornax4j Server, streaming its answer and reasoning, calling your tools, following a JSON schema and reading images.
---

`fornax-api` asks for a capability rather than an engine. `Fornax.open()` gives a `Chat` for a model that runs
in-process (with `fornax-llama` on the classpath) or on a [Fornax4j Server](/docs/guides/openai-server/), as the
configuration says (`fornax.server`, see the [reference](/docs/reference/#fornax-api)). The code is the same either
way, and so are the answers and the exceptions.

<!-- snippet: FornaxApi#open -->
```java
import org.fornax4j.api.Chat;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.Message;
import org.fornax4j.api.Reply;

import java.util.List;

try (Fornax fornax = Fornax.open()) {   // in-process, or on the Fornax4j Server that fornax.server names
    Chat chat = fornax.chat("qwen3-4b");
    Reply r = chat.chat(List.of(Message.user("Why is the sky blue? One sentence.")));
    System.out.println(r.text());
}
```

Closing the `Fornax` unloads its models, and nothing else does it for you: the garbage collector doesn't free a model's
native or GPU memory (see [Native memory isn't garbage-collected](/docs/guides/model-pool/#native-memory-isnt-garbage-collected)).

## Streaming

`chat(ChatRequest, onDelta)` streams the reply: each piece goes to the callback as it is generated, the model's
reasoning apart from its answer (`piece.reasoning()`), and the whole `Reply` comes back at the end. The answer's
pieces, joined, are `reply.text()`, and the reasoning's `reply.reasoning()`. A `ChatRequest` carries the conversation and
what you set beyond it: thinking on or off, `temperature`, `topP`, `minP`, `maxTokens` and `seed`, and OpenAI's
`frequencyPenalty`, `presencePenalty` (-2 to 2) and `logitBias` (token id to a bias from -100 to 100; a token id the
model hasn't got is refused when it is asked, an `IllegalArgumentException`), and `logprobs` (see
[Logprobs](#logprobs)); anything left out is the model's own.

<!-- snippet: FornaxApi#stream -->
```java
import org.fornax4j.api.ChatRequest;

var request = ChatRequest.of(List.of(Message.user("Write a haiku about a kiln.")))
        .withThinking(false).withTemperature(0.7).withMaxTokens(256);
Reply r = chat.chat(request, piece -> {
    if (!piece.reasoning()) System.out.print(piece.text());   // the answer as it comes; the reasoning apart
});
System.out.printf("%n%.1f tokens/s, first token after %d ms%n", r.tokensPerSecond(), r.firstToken().toMillis());
```

The reply has its finish reason (`stop`, `length`, `tool_calls`), the prompt's and the reply's tokens, and its times,
taken where you call, a server's network included: to the first piece (`firstToken()`) and to the end (`elapsed()`).
`tokensPerSecond()` counts the tokens after the first, over the time after it.

### A model's own defaults

A catalogue model can have its own sampling defaults, for what greedy or plain sampling gets wrong with it. A model's
default applies only when the request sets none; explicit 0 means off. It applies to free text only: a request with a
JSON schema (`responseSchema`, or a server's `response_format` of `json_schema` or `json_object`), a grammar, or tools
the model may call is asked without it, as a count-based penalty would shift the keys and digits the JSON repeats.
MedGemma 1.5 4B (`medgemma-4b`) has one: `frequencyPenalty` 0.3, for free text, as greedy it can list "Cannot assess
for ..." lines until `maxTokens` runs out. The same runtime gives it to a chat in-process, on a Fornax4j Server's
`/v1/chat/completions` and in `fornax chat` and `fornax see` (`--frequency-penalty 0` turns it off), so all of them
answer alike. `ModelCatalog.chatDefaults("medgemma-4b")` gives a model's, and the website's catalogue lists them as
`chatDefaults`. Defaults go by catalogue name alone: a GGUF given by path or reference gets no catalogue defaults; pick
the catalogue name to get them (a fine-tune `fornax pull` keeps has its base's). Fornax4j Studio works the value out once for each chat it starts (its chat, tools and
Inspect windows, an OCR model's read and the fill after it): the request's own `frequencyPenalty`, 0 included, else the
model's default for free text, else 0. It sends that number to a model on this computer and to a Fornax4j Server alike,
so the two answer alike. A default applies only where the engine takes the option: jitllm samples with temperature and
top-p alone and is given none, while a value you set is refused there rather than dropped.

### While the model loads

A model is loaded on its first call, which can take seconds before anything is generated. When a call loads its
model, the callback hears so first: a `LOADING` delta as the load begins, and a `LOADED` one with how long it took
(`d.load()`), both before any piece; a call on a model already loaded gets neither. The pieces and the load come through
the same callback, so one `switch` on `d.kind()` handles them all; a load's `text()` is empty, so a callback that only
prints the text needs no change.

<!-- snippet: FornaxApi#load -->
```java
Reply r = chat.chat(ChatRequest.of(List.of(Message.user("Hello"))), d -> {
    switch (d.kind()) {
        case LOADING -> System.out.println("loading the model...");
        case LOADED -> System.out.printf("loaded in %.1f s%n", d.load().toMillis() / 1000.0);
        case REASONING -> {}                     // the model thinking, shown apart or not at all
        case TEXT -> System.out.print(d.text());
        case TOOL_CALL -> {}                     // a tool call taking shape: d.call() so far
    }
});
// r.load() is the wait for the model (zero once it is loaded); firstToken() and tokensPerSecond() start after it
```

The reply then times the wait for the model (`load()`) apart from the generation: `firstToken()` and
`tokensPerSecond()` are measured from when the model is ready, so they say how fast the model answers, the same on its
first call as on the next. `elapsed()` is still the whole call. It is the same in-process and on a Fornax4j Server,
which says so in its stream as comments that other OpenAI clients skip. Only the call that loads the model hears of
it: another call that waits for that load meanwhile gets no `LOADING`, and its `firstToken()` includes the wait.

A `LOADING` delta has the load's report too, `d.loadReport()`: the models unloaded to make room for it
(`unloaded()`, each with its id, the bytes it held and how long it took to load last), and about how long the load
will take (`expectedLoad()`: the model's own last loads where it has loaded before, else an estimate from its size, or
null). A clip's `LOADING` progress has the same report (`VideoProgress.loadReport()`), so an app can say "Making room:
unloading qwen3-8b; loading takes about 20 s" for any request. It is the same in-process and from a Fornax4j Server,
which names only the models its caller may know of; it is null from a server from before it.

The pieces arrive in order, one at a time, on a thread of Fornax4j's, so take them quickly. `chatAsync` gives a
`CompletableFuture` instead. Cancelling it stops the reply: in-process the engine stops after the token under way, and
on a server the request is hung up, which stops the generation there. No new piece comes after that, though one
already on its way to the callback may still arrive. An exception thrown from the callback (a page that has gone away)
stops the reply the same way, and the call throws it.

<!-- snippet: FornaxApi#cancel -->
```java
var reply = chat.chatAsync(ChatRequest.of(List.of(Message.user("Tell me a long story."))), piece -> {});
reply.cancel(true);   // in-process the engine stops; on a server the request is hung up, and it stops there
```

### Logprobs

`withLogprobs(top)` asks for each token of the answer with its log-probability and its `top` likeliest alternatives (0
to 20), as OpenAI's `logprobs` and `top_logprobs`: `reply.logprobs()` lists them in order, each a `TokenLogprob` with
its `token()`, `logprob()`, `bytes()` and `top()` (likeliest first). The probabilities are the model's own, over its
whole vocabulary, before temperature, `topP`, `minP`, the penalties and `logitBias`, so a sampled token may be less
likely than an alternative. Streamed, a `TEXT` delta's `logprobs()` are the tokens that piece finishes (a piece may end
part way through a token, and have none), and the deltas' tokens, joined, are the reply's. Only the answer's tokens are
listed, not the reasoning's or a tool call's. A token holding part of a character (an emoji is often several tokens) has
a `token()` without the bytes it doesn't finish, and U+FFFD for those an earlier token began, as llama.cpp's server
writes it: join their `bytes()` for the exact text, which they make unless a token's bytes aren't UTF-8: the answer has
U+FFFD for those, and leaves out (with its tokens) a character it ends inside of. Without `withLogprobs` nothing has
any, and an empty `logprobs()` otherwise means the answer had no text tokens (tool calls alone). It is the same
in-process and from a Fornax4j Server, which must be one that has logprobs (an older one answers a 400, an
`IllegalArgumentException`); jitllm refuses it, and so does a model whose template has no tool-call format, with tools.

## Tools

Give the model tools, each a name, a description and its parameters as a JSON schema. When it wants one run, the reply
has `toolCalls()` (its finish reason is `tool_calls`). Run them, add the model's turn (`reply.message()`) and each answer
(`Message.tool(call.id(), result)`) to the conversation, and ask again.

<!-- snippet: FornaxApi#tools -->
```java
import org.fornax4j.api.Tool;
import org.fornax4j.api.ToolCall;

import java.util.ArrayList;

var weather = new Tool("get_weather", "The weather in a city now", """
        {"type": "object", "properties": {"city": {"type": "string"}}, "required": ["city"]}""");
List<Message> conversation = new ArrayList<>(List.of(Message.user("What's the weather in Nashville?")));
var request = ChatRequest.of(conversation).withTools(List.of(weather)).withTemperature(0);

Reply reply = chat.chat(request, piece -> {});
while (!reply.toolCalls().isEmpty()) {
    conversation.add(reply.message());                        // the model's turn, with its calls
    for (ToolCall call : reply.toolCalls()) {
        String result = call.name().equals("get_weather")     // call.arguments() is the model's JSON
                ? "{\"temp_c\": 24, \"sky\": \"clear\"}" : "{\"error\": \"unknown tool\"}";
        conversation.add(Message.tool(call.id(), result));
    }
    reply = chat.chat(request.withMessages(conversation), piece -> {});
}
System.out.println(reply.text());
```

A call's arguments are the JSON the model wrote, as a string: parse them with the JSON library you use. Each call has
an id of its own, unique in the conversation, for the `tool` message that answers it. A streamed reply shows the calls
taking shape too, as `TOOL_CALL` deltas: each has the call so far (`d.call()`, its id and name, and its arguments as
written up to then, perhaps not yet whole JSON), one call's deltas before the next call's, and the last one's call is
the reply's (but for a call with no arguments written: empty in its delta, `{}` in the reply). In the generic format, or with jitllm, each call comes in one delta at the end.

A model that can call tools has `TOOLS` among its `capabilities()` (in `Fornax.models()` too): a catalogue model
before it is downloaded, as the catalogue declares it, and any other once its GGUF is. Its chat template has a tool-call
format, or has none and Fornax4j calls the tools through a generic
format of its own, when it has `GENERIC_TOOLS` too. There the reply is held to a JSON schema of a call to one of the
tools or an answer, so it does less than a template's own format: one tool call a turn, the answer delivered in one
piece at the end rather than streamed, and no `withResponseSchema` with tools (an `IllegalArgumentException`). A
reply cut off by `withMaxTokens` before its call or answer is complete fails with an `IllegalArgumentException` that
says so (finish reason `length`), rather than giving the JSON written so far as an answer. A reply that ends
otherwise before it is complete, or one in any format that the model wrote in a form its parser can't read, is the
model's failure, not the request's: an `IllegalStateException` in-process, from a server a `ServerFailedException`
whose `code()` is `model_reply_unreadable`, and the same request may succeed when sent again. Tools
for a model whose template can't be read are refused with an `IllegalArgumentException` that names it, rather than
dropped. Reading the template of a downloaded GGUF that isn't the catalogue's, or sizing a chat model's KV cache from its
header for `sizeBytes()`, loads the llama engine library,
so on a GPU build `Fornax.models()` runs the library's GPU device check, though it starts no GPU backend: only a model's
load does. With `-Dfornax.isolation=process` the templates and headers are read in a short-lived helper process instead,
which skips that check, so your JVM doesn't load the library to list models ([isolation](/docs/guides/isolation/)).

`THINKING` among them says its chat template accepts thinking on or off (`withThinking`). A catalogue model has it as
the catalogue declares, which knows better than the template: `qwen3-4b` (Qwen3 4B Instruct 2507) has a template that
takes it, but the model never thinks, so it isn't listed. A catalogue model without it is also kept from opening a
thinking block when a schema or tools constrain its reply, so the reply can't escape them into a block that never
closes. The DeepSeek-R1 distills (`deepseek-r1-8b` and the rest) list
it, but reason whatever `withThinking` says. Any other GGUF has what llama.cpp reads from its template.

## A reply that follows a JSON schema

<!-- snippet: FornaxApi#schema -->
```java
var request = ChatRequest.of(List.of(Message.user("Invent a country song: its title and tempo.")))
        .withResponseSchema("""
                {"type": "object", "properties": {"title": {"type": "string"}, "bpm": {"type": "integer"}},
                 "required": ["title", "bpm"]}""");
String json = chat.chat(request, piece -> {}).text();   // JSON that follows the schema
```

The reply can still be cut short by `maxTokens` (its finish reason is then `length`), when it isn't whole JSON. An
object in a schema, here or in a tool's parameters, can have at most 256 optional properties, as llama.cpp's grammar
can't take more: in-process and on a server alike, the request is refused with the same message.

With tools too, the schema is the answer's: the model can call a tool first (with `ToolChoice.REQUIRED` it must), and
its answer after the call's result follows the schema, as an agent asking for structured output expects. In the
generic tool format, tools and a schema together are refused, as above.

## Images

A user's message can show a [vision model](/docs/guides/vision/) images, as PNGs: `Image.of(png)` reads the size from
the file's header. A model without the `VISION` trait refuses them before anything is sent or loaded.

<!-- snippet: FornaxApi#image -->
```java
import org.fornax4j.api.Image;

import java.nio.file.Files;
import java.nio.file.Path;

Image invoice = Image.of(Files.readAllBytes(Path.of("invoice.png")));
var request = ChatRequest.of(List.of(Message.user("What is the total?", List.of(invoice))));
System.out.println(fornax.chat("qwen3-vl-4b").chat(request, piece -> {}).text());
```

## Reranking, image edits, songs and stems

The kinds a Fornax4j Server runs beside chat have their interfaces too, in-process (with `fornax-llama`, `fornax-sd`,
`fornax-acestep` or `fornax-yue2`, and `fornax-demucs`) or on a server alike: a `Reranker` scores documents against a
query, best first; an `ImageEditor` makes new images of the PNGs it is given, as its prompt says (the first image's
size by default); a `SongMaker` makes a song from a style and lyrics, handed back with its seed; and a `StemSeparator`
splits a song into its stems. A song takes minutes, so `songAsync` doesn't hold the calling thread: cancelling it stops
the engine in-process, but on a server only hangs up, as the server's reply isn't streamed. (`editAsync`'s is, so
cancelling it stops a server's drawing too.) The
audio is a `Track`, stereo samples with `wav()`, on the 16-bit grid of a server's WAV either way.

<!-- snippet: FornaxApi#others -->
```java
import org.fornax4j.api.Ranking;
import org.fornax4j.api.Song;
import org.fornax4j.api.SongRequest;
import org.fornax4j.api.Stems;
import org.fornax4j.api.Track;

Ranking ranking = fornax.reranker("ggml-org/Qwen3-Reranker-0.6B-Q8_0-GGUF:qwen3-reranker-0.6b-q8_0.gguf")
        .rerank("Which glaze is food-safe?", List.of("Raw lead glazes leach.", "Celadon over stoneware is fine."));
int best = ranking.scores().getFirst().index();          // the document that answers it best

Image photo = Image.of(Files.readAllBytes(Path.of("vase.png")));
Image blue = fornax.imageEditor("flux2-klein").edit("make the vase cobalt blue", photo);
Files.write(Path.of("vase-blue.png"), blue.png());

Song song = fornax.songMaker("ace-step-turbo").songAsync(SongRequest.of("lo-fi piano, rain").withSeconds(60)).get();
Files.write(Path.of("song.wav"), song.track().wav());   // song.seed() makes it again

Stems stems = fornax.stemSeparator("thepatch/htdemucs-GGUF:htdemucs-42M-v1.0-F32.gguf")
        .separate(Track.of(Files.readAllBytes(Path.of("song.wav"))));
Files.write(Path.of("vocals.wav"), stems.get("vocals").wav());
```

A `VideoMaker` makes a clip with sound from a prompt and, if given, a first or end frame, handed back as an mp4: in-process
(`fornax-sd`) or on a server, as a job there that fornax-api polls, and it needs ffmpeg installed where it runs. See
[Video](/docs/guides/video/#with-fornax-api) and [on a server](/docs/guides/video/#on-a-server).

## Detection

A `Detector` finds things in an image: give it a PNG or JPEG, and the words to look for if the model needs them, and it
answers with a box round each thing it finds, in the image's own pixels, with its label. It runs the catalogue's
detection sets in-process with `fornax-onnx` (and ONNX Runtime's natives jar), or on a server at
`POST /v1/detections`: `grounding-dino-tiny` looks for what the labels name and scores each find, best first, and
`florence-2-base` names what it finds itself, unscored, in the order it wrote them. A request is checked before anything is sent or loaded, in the same words on either side: up to
64 labels, an image of at most 50 MB and 16 megapixels, and a `threshold` and `nmsIou` above 0 and at most 1. WebP
isn't taken yet, as the JDK doesn't read it.

<!-- snippet: FornaxApi#detect -->
```java
import org.fornax4j.api.DetectRequest;
import org.fornax4j.api.Detections;

byte[] photo = Files.readAllBytes(Path.of("aerial.jpg"));   // a PNG or JPEG
Detections found = fornax.detector("grounding-dino-tiny")
        .detect(DetectRequest.of(photo, List.of("roof", "swimming pool")).withThreshold(0.35f));
for (Detections.Detection d : found.detections()) {          // best first, in the photo's pixels
    System.out.printf("%s %.2f [%.0f, %.0f, %.0f, %.0f]%n", d.label(), d.score(), d.x0(), d.y0(), d.x1(), d.y1());
}
```

`Detections` has the image's `width()` and `height()` (upright, as a JPEG's EXIF orientation turns it) beside the
`detections()`. `withMaxDetections(n)` caps how many come back (100 by default), and `withNmsIou(x)` how much two boxes
of a label may overlap before the better is kept alone (0.5). [Detection](/docs/guides/detection/) has what the scores
mean and how to choose the labels and thresholds.

`florence-2-base` finds things without being told what to look for: give it no labels, and it names what it finds
itself. Its `score()` is null, as Florence-2 writes its boxes without saying how sure it is, and the detections come in
the order it wrote them. It takes no `threshold` or `nmsIou` either; `withMaxDetections(n)` keeps the first `n`. Labels,
a threshold or an overlap sent to it, or no labels sent to Grounding DINO, are an `IllegalArgumentException` before the
model is loaded, rather than ignored.

<!-- snippet: FornaxApi#detect-florence -->
```java
Detections things = fornax.detector("florence-2-base").detect(photo);   // no labels: it names what it finds
for (Detections.Detection d : things.detections()) {         // as it wrote them; d.score() is null
    System.out.printf("%s [%.0f, %.0f, %.0f, %.0f]%n", d.label(), d.x0(), d.y0(), d.x1(), d.y1());
}
```

## Decisions

A `Decider` asks a chat model to choose among labels: each label is scored as the model's whole answer, the end of its
turn included, in one pass rather than sampled, so the answer is always one of the labels and says how sure the model
was. Every chat model llama.cpp runs decides, in-process or on a server (`POST /v1/decide`); jitllm's don't. A
`Decision` has each label's `logprob` and `probability` (its share of the labels', which add up to 1) in the labels'
order, its `best()`, and its `coverage()`, how much of the model's probability the labels had between them: well below
1, the model wanted to say something else, as for an input none of the labels fits. Consecutive requests with the
same instruction, labels and system prompt go to the engine as one call, which reads their shared system message once.
A model loaded with slots (`parallel` above 1) can't decide yet.

What it costs: the prompt, then one evaluation per label. Five labels for a short customer message, on a Radeon 8060S
(Vulkan) in-process:

| Model | One request at a time | 64 in one call | A chat reply of up to 8 tokens, for comparison |
|---|---|---|---|
| Qwen3 4B Instruct (Q4_K_M) | 181 ms a request | 120 ms a request | 81 ms |
| Gemma 4 E4B (Q8_0) | 235 ms a request | 187 ms a request | 91 ms |

A decision takes longer than a short reply, about as many evaluations as it has labels; what it gives for that is
every label's probability, and an answer that is always one of them. Fewer labels cost less.

Its logprobs are llama.cpp's own: on the CPU, each label's is within 3e-5 nats of llama-server's for the same prompt
and GGUF, read a token at a time from its `/completion` (`DecideReferenceIT`). A request scores exactly the same alone or
in a batch, on every backend. On a GPU its scores can differ from the CPU's, though: see
[GPU backends](/docs/guides/gpu-backends/).

<!-- snippet: FornaxApi#decide -->
```java
import org.fornax4j.api.DecideRequest;
import org.fornax4j.api.Decider;
import org.fornax4j.api.Decision;

Decider decider = fornax.decider("qwen3-4b");
List<String> kinds = List.of("bug", "feature", "question");
Decision d = decider.decide(DecideRequest.of("Classify the issue by its kind.", "The app crashes on save.", kinds));
System.out.println(d.best().label() + " " + d.best().probability() + " coverage " + d.coverage());

// many inputs against one instruction: one engine call, which reads the instruction once
List<Decision> all = decider.decide(List.of(
        DecideRequest.of("Classify the issue by its kind.", "Please add a dark mode.", kinds),
        DecideRequest.of("Classify the issue by its kind.", "How do I export?", kinds)));
```

## Loading, unloading and pinning

A model loads on its first call, and may be unloaded to make room for another or once it has been idle. A host that
manages memory itself (a desktop app sharing the machine) does that explicitly: `load(id)` loads a model ahead of its
first call, `pin(id)` keeps it loaded until `unpin(id)` or `unload(id)`, and `unload(id)` frees it once its running
calls are done. Each answers with the model as `models()` lists it after: its `state()` (`LOADED`, `LOADING`,
`DOWNLOADING` or `NOT_LOADED`), the bytes it holds of the memory budget (`residentBytes()`), what loading it takes of
that budget (`sizeBytes()`: its files, and a llama.cpp chat model's KV cache for its context and slots or a song model's working
memory) and its files' bytes on disk (`diskBytes()`), whether it is `pinned()`, and its `kind()`, as a server's
listing says it (`chat`, `vision`, `embedding`, `rerank`, `image`, `song`, ...; null from a server too old to say), and
a speech model's `voices()`, for a voice picker: each a `Voice` with its `id` (what `speak` takes), and its `language`
(`en-US`) and `gender` (`female`) where the model says them, else null; read from the model's files without loading it
where they list its voices (Kokoro's, ZONOS3's), and empty where they don't. The sizes are there for a model not loaded too, worked out without
loading it, so an app can order models by size or warn that one won't fit before it tries: `sizeBytes()` is the figure
a load is held to, the one a `NoRoomException` (`needed()`) or `NotLoadedException` (`sizeBytes()`) names. Both are
-1 for a model not wholly on disk (being downloaded), or one whose header can't be read. In-process they
act on the `Fornax`'s own pool; with `fornax.server` they call the server's model routes with your key
(`POST /v1/models/{id}/load`, and the rest: see the [server guide](/docs/guides/openai-server/#load-unload-and-pin)).
The two behave alike.

<!-- snippet: FornaxApi#models -->
```java
import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.NoRoomException;

try {
    fornax.load("qwen3-4b");                 // ahead of the first call; idle models are unloaded to make room
} catch (NoRoomException e) {
    System.out.println(e.getMessage());      // what it needs, what is free, and which models hold the rest
    for (var h : e.holders()) System.out.println("held by " + h.id() + (h.pinned() ? " (pinned)" : ""));
}
fornax.pin("qwen3-embedding-0.6b");          // kept loaded until it is unpinned or unloaded
for (ModelInfo m : fornax.models())
    System.out.printf("%s: %s, %d MB%s%n", m.id(), m.state(), m.residentBytes() >> 20, m.pinned() ? ", pinned" : "");
long spare = 8L << 30;                       // what the app can give a model
for (ModelInfo m : fornax.models())          // what a load would take, known before it: -1 if not all on disk
    if (m.state() == ModelInfo.State.NOT_LOADED && m.sizeBytes() > spare) System.out.println(m.id() + " won't fit");
fornax.unload("qwen3-4b");                   // once its running calls are done; unpins it too
```

Only models already on disk load this way: nothing is downloaded (`download(id)` or `fornax pull` fetches one), and a model that isn't
there is an `UnknownModelException`. A load or a pin makes room as a call's load does: idle models that aren't pinned
are unloaded for it, least recently used first, never one in use, to fit the budget and to keep the machine's
free-memory floor. One that would leave the machine less free memory than the floor kept for the rest of it even so,
within the budget or over it (on a Mac, only over it), or any load while macOS says its memory is under pressure
(warning or critical), is a `NoRoomException`
whose `holders()` are the models holding the memory, in use or pinned, by id and bytes, so a UI can offer to unload
them; a pin is refused too once the pinned models would take more than the pin cap (half the budget by default). A
load of a loaded model, a pin of a pinned one and an unload of one not loaded do nothing. Unloading a pinned model
unpins it without asking: a UI that wants to ask ("qwen3-4b is pinned. Unload it anyway?") checks `pinned()` first. A
call that comes while its model is being unloaded waits, and then loads it again.

`idleTimeout(id)` says how long a model stays loaded unused, where the config puts it, before it is unloaded: an
`Optional<Duration>`, empty where idle models are never unloaded (only to make room, or by `unload`); a pinned model
stays loaded however long it is idle. In-process it is the pool's (15 minutes for `Fornax.open()`); on a Fornax4j
Server it is the server's `--idle-minutes`, as its `/health` says it (`idle_minutes`, `null` for `--idle-minutes 0`),
asked once for each server. A server from before that leaves it out, and there `idleTimeout(id)` throws
`UnsupportedByServerException` (its `feature()` is `idle_minutes`): `reportsIdleTimeout(id)` asks first, always true
in-process.

A chat model's context is much of what it takes, as its KV cache grows with it. `contextLength()` in `models()` is
the context a model has (each slot's): the one it was loaded with, or, not loaded, what a load would give it (a saved
pin's size on a server, else the context size setting, never past what it was trained for); `maxContextLength()` is
what it was trained for, and both are -1 where not known or for a model that takes no context. `load(id, contextLength)`
and `pin(id, contextLength)` load it with another, its KV cache counted in what the load is held to, and
`estimate(id, contextLengths...)` says, before any load, what each size would take (`memoryBytes()`), the budget
(`budgetBytes()`) and what is free of it (`availableBytes()`, the model's own memory counted as free if it is loaded),
and whether it `fits()`, with the `reason()` where it doesn't (`CONTEXT_TOO_LARGE`, `INSUFFICIENT_MEMORY`), each by
the code a load would be refused with. `pinFits()` says whether a pin with that size would be let in, by the pin's own
check: as a load that fits, and within the pin cap (`pinCapBytes()`) beside what the other pinned models hold
(`pinnedBytes()`, the model's own pin counted as free if it is pinned), with the `pinReason()` where it wouldn't
(`CONTEXT_TOO_LARGE`, `PIN_CAP_EXCEEDED`, `INSUFFICIENT_MEMORY`, in the order the pin checks), so an app can offer a
size for a load but not for a pin. A catalogue language model not downloaded yet is estimated too, from the
catalogue: `sized()` says how (`FILES` for a model on disk, `MEASURED` or `ESTIMATED` for one sized by the catalogue's
figure, which covers up to 10,240 tokens over all its slots, a larger size answered as `CONTEXT_TOO_LARGE` with
`memoryBytes()` -1), `downloadBytes()` what its download still takes, `diskFreeBytes()` what is free where the models
are kept, and `diskFits()` whether the download would find room, as the
[server's estimate](/docs/guides/openai-server/#context-size) says them. A pin refused for the pin cap is a `NoRoomException` whose `pinCapBytes()` says
the cap (-1 for any other refusal), and whose `available()` is what is left of it. A server leaves the estimate's
`budgetBytes()`, `availableBytes()`, `pinCapBytes()`, `pinnedBytes()` and `diskFreeBytes()`, and a refusal's `available()`,
`budgetBytes()` and `pinCapBytes()`, out for a caller its [access policy](/docs/guides/server-plugins/#rules-and-records)
doesn't let `observe` it: they are -1 then, not said, never 0. A refusal's `limit()`, `BUDGET` or `PIN_CAP`, still says
which refused it. A size past the trained window, or one for a model that takes none (an
embedding model, a reranker, or one that isn't a language model), is a `ContextLengthException`, its `reason()`
saying which (`CONTEXT_TOO_LARGE`, `CONTEXT_LENGTH_UNSUPPORTED`) and `maxContextLength()` the window where it is known;
a size for a model loaded with another is a `ContextMismatchException` (its
`contextLength()`), the model kept: unload it first, as it is for the second of two loads under way at once asking
for different sizes. A size that doesn't fit is a `NoRoomException` whose `budgetBytes()` and `maxContextLength()`
say the budget and the window, for an app to offer a smaller size. In-process and through a server they behave alike, as the
[server's routes](/docs/guides/openai-server/#context-size) do.

A Fornax4j Server from before context sizes would drop a size and load the model at its own, so a sized load, pin or
estimate on a server first asks its `/health` whether it takes sizes (once for each server), and throws
`UnsupportedByServerException` (its `server()`, and the `feature()` it lacks, `context_sizes`) without sending
anything if it doesn't say so. `takesContextSizes(id)` asks the same, for an app to offer a size only where one is
taken: always in-process, and as the server says for a model the config puts on one.

### Downloading a model

`download(id, progress)` downloads a model to the cache without loading it, in the background: what `fornax pull`
takes (a catalogue alias, an `org/name:TAG` reference or `org/name@<commit>:TAG`; never a path or a URL), with the
same file checks. `progress` hears how far it has got (`DownloadProgress`: the bytes so far of those still missing, and
`fraction()`), from another thread. Its `Download` has the model's `result()` once it is on disk, and `cancel()`, which
stops it and deletes its partial files. A model on disk already is done at once; a model being downloaded already (by
another call, or another client of the same server) is joined rather than downloaded twice, and `models()` lists it as
`DOWNLOADING` meanwhile. The free disk is checked before it starts: a model that doesn't fit is a
`NoDiskSpaceException`. With `fornax.server` it calls the server's download route, and the files land on the server's
machine ([server guide](/docs/guides/openai-server/#downloading-a-model)); a model downloaded so is served after,
without `--allow-downloads`.

<!-- snippet: FornaxApi#download -->
```java
import org.fornax4j.api.Download;
import org.fornax4j.api.NoDiskSpaceException;

try {
    Download d = fornax.download("qwen3-4b", p ->   // on the server's disk with fornax.server, else this one's
            System.out.printf("%s: %.0f%%%n", p.id(), p.fraction() * 100));
    ModelInfo m = d.result().get();          // on disk now, not loaded; d.cancel() stops it and deletes its parts
    System.out.println(m.id() + " is " + m.state());
} catch (NoDiskSpaceException e) {
    System.out.println(e.getMessage());      // what it needs, and what is free
}
```

A download that fails once started fails its `result()`: a `NoDiskSpaceException` if the disk filled meanwhile, an
`UnknownModelException` for a file the Hub hasn't, a `HubAccessDeniedException` for a repo the Hub won't give the
downloader, else an `IllegalStateException` that says what the Hub or the disk refused.

`fornax.models()` says it too, to whoever lists, not only whoever started the download: a model whose download failed is
`NOT_LOADED` with a `downloadError()`, its `code` (`insufficient_disk`, `hub_access_denied`, `model_not_found`, ...:
switch on that, never the message) and `message`, and `failure(id)` gives the exception above. It is gone once the
model's next download starts or the model is on disk, and a cancelled download leaves none.

### Importing a model file

`importModel(id, file)` puts a model file the app already has (one it ships) into the cache, so it isn't downloaded:
`id` is a catalogue id or a pinned reference to one of its files (`org/name@<commit>:<file>`), and `file` an absolute
path to a regular file. The file is placed only as the bytes Fornax4j's catalogue pins for that file, checked by its
sha256 as it is written; it is cloned where the file system can, else copied, never hard-linked. `importModel(id, file,
true)` pins the model after, whatever was found. Its `ModelImport` says what the import found (`outcome()`) and the
model as listed after (`model()`):

<!-- snippet: FornaxApi#importModel -->
```java
import org.fornax4j.api.ModelImport;

ModelImport m = fornax.importModel("all-minilm-l6-v2", Path.of("/opt/some-app/models/all-MiniLM-L6-v2.Q8_0.gguf"));
switch (m.outcome()) {
    case WRITTEN, PRESENT -> System.out.println(m.id() + " is in the cache");   // m.inCache()
    case WRONG, OTHER -> System.out.println(m.message());   // something else in its place, left as it is
}
```

`PRESENT` reads none of the file, so an app can import at every start. Bytes that aren't the catalogue's, a path that
isn't absolute or a regular file, or a name the catalogue doesn't pin are an `IllegalArgumentException` in-process; on
a server they are a `ServerInvalidRequestException` whose code is `checksum_mismatch`, `invalid_path` or
`model_not_importable`. A disk without room for a copy is a `NoDiskSpaceException`. A cancel of the model's
download while bytes are placed (on a server, `DELETE /v1/models/{id}/download`) stops it with a
`CancellationException`, nothing of it left in the cache. With `fornax.server` it calls the
server's import route, and `file` is a path on the server's machine
([server guide](/docs/guides/openai-server/#importing-a-model-file)).

## Join the shared server

Several apps on one machine can share one [Fornax4j Server](/docs/guides/openai-server/), so each model is loaded once
for all of them rather than once in each. `Fornax.shared()` gives a `Fornax` on the server this user's apps share,
found if one is running and started if not:

<!-- snippet: FornaxApi#shared -->
```java
import org.fornax4j.api.Fornax;
import org.fornax4j.api.SharedServer;
import org.fornax4j.api.SharedServerException;

import java.nio.file.Path;
import java.time.Duration;

var options = SharedServer.Options.builder()
        .serverCommand(Path.of("/opt/my-app/fornax/bin/fornax"))   // the app's bundled one, if none is installed
        .timeout(Duration.ofSeconds(60))                           // to start one (30 s by default)
        .onRejoin(s -> System.out.println("joined it again, pid " + s.pid()))   // after a restart
        .client("org.example.my-app", "My App")                  // registered, and named on each request
        .build();
try (Fornax fornax = Fornax.shared(options)) {                     // found, or started and waited for
    System.out.println(fornax.models().size() + " models");
} catch (SharedServerException.IncompatibleServer e) {
    System.out.println("running " + e.found() + ", not one of " + e.wanted());
} catch (SharedServerException e) {
    System.out.println(e.getMessage());   // not installed, failed to start, or still starting
}
```

`SharedServer.connect()` does the same without the `Fornax`: it returns the `RunningServer`, whose `openAiBase()` and
`token()` any OpenAI client can use:

<!-- snippet: FornaxApi#shared-connect -->
```java
import org.fornax4j.api.ServerDiscovery.RunningServer;
import org.fornax4j.api.SharedServer;

import java.net.URI;

RunningServer server = SharedServer.connect();
URI base = server.openAiBase();          // http://127.0.0.1:54154/v1, for any OpenAI client...
String key = server.token().reveal();    // ...with this as its API key
```

How it goes:

1. **The running server**, found by its [`server.json`](/docs/guides/openai-server/#find-the-running-server-serverjson)
   in the data directory (the shared server's, [below](#where-the-shared-server-keeps-its-data-and-models);
   `FORNAX_DATA_DIR` or `dataDir(path)` for another), which proves it
   holds its token before the token is sent. Its version is then asked of the server itself, `GET /v1/info`, with the
   token; a server from before that route answers 404, and the version in its `server.json` is taken.
2. **If none runs**, a launcher, the first of:
   - `FORNAX_SERVER_COMMAND`, a full path: an override, for tests and operators;
   - the launcher the install record names: `~/.local/share/fornax/install.json`, which install.sh writes at each
     install and update, even when `FORNAX_HOME` puts the versions elsewhere. When the account's home has none, it
     is looked for in one legacy place: `$FORNAX_HOME`, where install.sh up to 0.4.8 wrote it, else
     `$XDG_DATA_HOME/fornax` (when set), where it installed up to 0.4.8 (both deprecated; to be removed in 0.5.0,
     [#1272](https://github.com/liberation-data/fornax4j/issues/1272)), on Linux and macOS alike; Windows has no installer, so no record, yet. `~` is the
     account's home from the OS ([below](#where-the-shared-server-keeps-its-data-and-models)), not `HOME` or
     `user.home`, so an app whose `HOME` is a sandbox's still finds the user's install, `PATH` or not. The record,
     the folders above it and the launcher it names are taken only as an installed launcher is (below). A record of
     a format this version doesn't read, or one that
     isn't valid JSON, is passed over, as is one naming a launcher that is missing or not executable. A record whose
     version is on another line than the app wants is still the one run: the server it starts is then refused by its
     own version, as an `IncompatibleServer`, rather than the app's bundled launcher starting a shared server of
     another version for every app;
   - where the installer puts it, for an install from before the record: `current/bin/fornax` in those same folders,
     then `$FORNAX_BIN_DIR/fornax` (`~/.local/bin/fornax`, under the account's home). `FORNAX_HOME` and
     `FORNAX_BIN_DIR` are the caller's choices, and still taken to find the launcher, but not the sets the shared
     server keeps. One that someone else could change is refused, as sshd's
     StrictModes would: every folder on its path, every link to it and the file itself must be root's or the user's,
     and written by no one else;
   - on Linux, the launcher the machine's install record names, `/usr/share/fornax4j/install.json`, which a package
     installed for all users writes (Fornax4j Studio's rpm and deb), checked the same way. A record that names an
     `app` (Fornax4j Studio's, which it writes on each launch) is passed over once that app has moved or been
     removed, and with nothing else found, `connect()` throws `InstallMoved`, a `NotInstalled` naming where the app was;
   - `serverCommand(path)`, the fallback: an app that bundles Fornax4j names its own bundled `fornax` here, so the
     server starts on a machine where Fornax4j isn't installed. An installed one comes first, so that the user's
     install, which they keep up to date, serves every app, rather than whichever app's bundled version started first.
     Whichever launcher starts it, the server keeps its data and finds its models where the machine and the account
     say ([below](#where-the-shared-server-keeps-its-data-and-models)), never where the app's own environment does.

   Never one on `PATH`: a `fornax` there may be another program by that name, which would be run with the app's
   environment. A launcher named by `FORNAX_SERVER_COMMAND` that isn't an executable file is a failure at once, not
   passed over for an installed one; one named by `serverCommand` is a failure once it is reached, with nothing
   installed.
3. **It starts one:** `<launcher> server --detach --wait <seconds left> --data-dir <data directory>`, the shared
   server's too, so an installed launcher from an earlier release starts it where apps look for it.
   [`--detach`](/docs/guides/openai-server/#keep-it-running-on-its-own---detach) chooses how the server leaves the app
   (the systemd user unit, `systemd-run --user`, the launchd agent, or a session of its own), the same on Linux and
   macOS. For the shared server's data directory the launcher gets only an allowlist of the app's environment (the
   system's basics, the GPU drivers' tuning settings and `FORNAX_VERBOSE`; the
   [shared server config](/docs/guides/shared-server-config/#which-one-wins) page lists it), with `HF_HOME` the shared
   server's model cache and `FORNAX_MODEL_DIRS` the configured `model-dirs`, or unset, and `library-path`, `backend`,
   `allow-cpu` and the drivers' loading variables (`VK_ICD_FILENAMES` and the like, `driver-environment`) from the
   config; never the app's key, token, Java options, driver-loading variables or other settings. For a data directory
   the app named, the launcher gets the app's environment, but `JAVA_TOOL_OPTIONS`, `_JAVA_OPTIONS`,
   `JDK_JAVA_OPTIONS`, `FORNAX_API_KEY` and `FORNAX_KEYS_FILE`. Once the launcher says it serves, the server is found again
   in the data directory, rather than taken from what the launcher printed, and its version is checked as in 1. When
   another app started one at the same moment, its server wins and this app joins it.
4. **It registers the app**, when the options name one with `client(id, name)`: `POST /v1/clients` with the id, the
   name and the range `connect` checks (`options.range()`), so that an update prompt can name the apps an update
   affects ([F4J-001 Rule 5.1](/docs/sharing/#rule-5-1)). It is best effort: a server that refuses it, fails, or is
   from before the route (a 404) is joined all the same, the failure logged (`System.Logger`, as
   `org.fornax4j.api.SharedServer`). The `Fornax` from `Fornax.shared(options)` then names the app on every request it
   sends, `Fornax4j-Client: <id>`, which the server counts only for a registered id: a plugin that records usage sees it
   as `Event.client`. It is a label, not proof: every app on the shared server holds the same token. The id is
   reverse-DNS (`org.example.my-app`, at most 200 characters) and the name 1 to 100 characters with no control
   characters; the builder refuses anything else, as the server would
   ([registered apps](/docs/guides/openai-server/#registered-apps-v1clients)). There is no unregistering yet.

### Where the shared server keeps its data and models

The shared server is one per account on a machine, so where it keeps its data (its pins, its `server.json`) and finds
its models are settings of the machine and the account, never of the app that happens to start it. An app with a home of
its own (a sandbox, a per-app `HOME`) starts, and finds, the same server as every other. The launcher (`fornax server
--detach`, however it was reached), the server and `ServerDiscovery` all take each of them from the first of: the
machine's `shared-server.properties` (`/etc/fornax4j`, `%ProgramData%\fornax4j` on Windows), the account's (`~/.config/fornax4j`, `~/Library/Application
Support/fornax4j` on macOS, `~\AppData\Local\fornax4j` on Windows), else the default under the account's home:
`~/.local/share/fornax/server` (or the platform's place) and `~/.cache/huggingface`. The machine-wide file is taken
only when an administrator owns it and no one else can write it: by sshd's StrictModes on Linux and macOS, by its owner
and ACL on Windows. The account's home comes from the OS's record of the account, never
from `HOME` or the `user.home` property: the passwd entry (`getpwuid_r`) on Linux and macOS, and the profile folder
(`SHGetKnownFolderPath`) on Windows. It is looked up once, the first time
a shared place is needed; an account the OS gives no home for is an error that says so, with no fallback. Its keys are
`data-dir`, `model-cache` and `model-dirs` (the model folders, which the shared server takes in place of
`FORNAX_MODEL_DIRS`); the [shared server config](/docs/guides/shared-server-config/) page has the rest: precedence, how
strict the file is, and examples.

Fornax4j keeps fine-tune sets in your account's data folder (`~/.local/share/fornax/sets`;
`~\AppData\Local\fornax\sets` on Windows), for every app: the shared server, `Fornax.open` and a server of an app's
own alike. install.sh moves them into `~/.local/share/fornax/sets` from an earlier `FORNAX_HOME` or `XDG_DATA_HOME`
install.
No variable of the app's moves these places, nor those sets
([the account's home](/docs/guides/shared-server-config/#the-accounts-home-on-each-os); `XDG_DATA_HOME`
still finds an install made before 0.4.9): not `HOME`, `HF_HOME`, `HF_HUB_CACHE`, `XDG_DATA_HOME`, `XDG_CACHE_HOME`,
`LOCALAPPDATA`, `FORNAX_HOME`, `-Dfornax.home` or `FORNAX_MODEL_DIRS`; nor do the app's `HF_ENDPOINT` and `HF_HUB_OFFLINE` reach it: it
asks the `hub-endpoint` its [config](/docs/guides/shared-server-config/) names, by default `https://huggingface.co`,
online unless the config says `offline = true`. The shared server reads its models from that cache itself, however it was started
(by an app, in a shell, by an installed unit), and says once at start which of those variables it ignored. The launcher
passes the cache on as `HF_HOME` too.

**If you set `HF_HOME` for your models today**, name that folder as `model-cache` in your `shared-server.properties`
(for `HF_HUB_CACHE=/x/hub`, the folder `/x`): the shared server no longer reads it, and `fornax pull`, `list` and
`info` then use it too. A data directory under a custom `XDG_DATA_HOME` (or `LOCALAPPDATA`) is left where it is: the
server names it at start when it finds no new one; set `data-dir` to it, or move it. **If you set
`FORNAX_MODEL_DIRS`** for the shared server, list those folders as `model-dirs` there instead.

**Native access.** That lookup is a native call (Java's FFM API), so run the app with
`--enable-native-access=ALL-UNNAMED` (fornax-api on the class path) or `--enable-native-access=fornax.api` (on the
module path, the jar's automatic module name), as an app with an in-process engine already does; the `fornax`
launchers pass it. A library jar's `Enable-Native-Access` manifest entry counts only for the jar run with `java -jar`,
so an app that bundles fornax-api adds the flag to its own launcher (or to its `java -jar` jar's manifest). Without
it, Java 22 to 25 print a warning the first time and go on:

```
WARNING: A restricted method in java.lang.foreign.Linker has been called
WARNING: java.lang.foreign.Linker::downcallHandle has been called by org.fornax4j.api.internal.AccountHome$Posix in an unnamed module (file:...)
WARNING: Use --enable-native-access=ALL-UNNAMED to avoid a warning for callers in this module
WARNING: Restricted methods will be blocked in a future release unless native access is enabled
```

With `--illegal-native-access=deny` the shared places can't be found, and the error says so. `Fornax.open` never
makes the call, nor does joining a running server of an app's own (`dataDir(path)` or `FORNAX_DATA_DIR`); starting
one does, to look for the user's install.

**A server of an app's own** keeps its own options: `dataDir(path)` here, or `FORNAX_DATA_DIR`, names a server of its
own for that app or environment, whose cache is the one its own environment names; so does `fornax server --data-dir
DIR` started by hand. `Fornax.open` with a config of its own runs no server at all. `SharedLocations.resolve()` gives
the shared server's places, and where each came from, to an app that wants to show them.

A server started this way keeps running after the app quits, so the next app joins it rather than start another.
There is no idle exit: its idle models unload as any server's do (after 15 minutes, unless pinned), and
`SharedServer.stop()`, or `fornax server stop`, ends it. Closing the `Fornax` cuts off its calls and leaves the server
running.

**Stopping it.** `SharedServer.stop()` (or `stop(Options)`, for the server of a `dataDir` of its own) stops the
server and waits for it to be gone, up to the options' `timeout`. It finds the server as `connect()` does, and once the
server has proved it holds its `server.json`'s token, asks it to stop itself with that token
([`POST /v1/shutdown`](/docs/guides/openai-server/#stop-it-post-v1shutdown)), the one credential the server takes for
that. The server stops as at Ctrl-C and exits 0; nothing is signalled, so a login service sees a clean exit, and it is
the same on every platform. `stop()` waits until the `server.json` no longer names that server and it no longer
answers. It returns a `StopResult`: `STOPPED`, `NOT_RUNNING` (a `server.json` whose server doesn't prove itself is
left as it is, and nothing is sent), `PREDATES_STOP` (a server from before `POST /v1/shutdown`, which answers 404 and
runs on: its `pid` and `version` are set, for the person to stop it with `kill` or update Fornax4j), or
`COULD_NOT_STOP` (one too busy to prove itself, a refusal, one still there when the wait ended), with a `reason` to
show, and the server's `version` once it has proved itself. Up to 0.4.14, a server from before the route was
`COULD_NOT_STOP`, told apart by its `reason` alone. Every app using the server
loses its models, so ask the person first; a `Fornax` from `Fornax.shared()` joins or starts a server again at its
next request.

**Stopping it once idle.** `SharedServer.stop(options, SharedServer.Stop.whenIdle(Duration.ofMinutes(30)))` stops it
without cutting anyone off: the server takes no new work from then on (a request for any, from any app, is refused
with `503 server_stopping`), and stops once nothing is under way, or at the deadline (at most a week), as
`Stop.now()`, the same as `stop(options)`, does. It returns once the server has gone, waiting up to the deadline and
then the options' `timeout`. It asks the server's `/health` first: one from before this (no `"stop_when_idle": true`)
would stop at once, so it isn't asked, and the result is `CANNOT_STOP_WHEN_IDLE`, with the server's `version`, for an
app to offer "Restart now" instead. Should another app cancel the stop meanwhile (`DELETE /v1/shutdown`), the result
is `COULD_NOT_STOP`, saying so. While it waits, the server's `GET /health` says what it waits for, in `stopping`
([stop it once idle](/docs/guides/openai-server/#stop-it-once-idle)).

**After an update.** Updating Fornax4j doesn't always restart the server already running, so the server an app joined
can be older than the install. `SharedServer.installed(options)` says what a fresh start would run now: an
`Optional<SharedServer.Installed>` with the `launcher`, the `version` its install record gives (null where nothing
records one: an install from before the record, `FORNAX_SERVER_COMMAND`'s launcher, or the app's own; null too when
what the record says isn't a version, so it is safe to show) and the
`source`, `INSTALLED`, `APP` (the app's `serverCommand`) or `OVERRIDE` (`FORNAX_SERVER_COMMAND`). It finds the
launcher as `connect` does, passing an older install over for the app's own when `olderInstall` asks, and is empty
when `connect` would start nothing (not installed, the install has moved, or on Windows). It runs nothing and asks
no server, only reads files, so it is cheap to call at each check. When its version is set, differs from the
running server's and is in the range your options take (`versions(...)`, by default your line at your version or
later), say so ("X is installed, Y is running") and offer a restart: `SharedServer.stop(options,
SharedServer.Stop.whenIdle(deadline))`, then `connect`, which starts the installed version
([F4J-001 Rule 4.4](/docs/sharing/#rule-4-4)). An older version in the range counts too; one outside it doesn't, as
the restart would bring back the version running now, or a server `connect` refuses. `options.range()` is the range
`connect` checks, as a `VersionRange` (`contains`, `below`; `VersionRange.parse` reads one as `versions(...)` does),
and `Version.parse` reads a version to compare, `Comparable` in SemVer's order and empty for one that can't be read
(`dev`), so the check is `connect`'s own rule:

<!-- snippet: FornaxApi#after-update -->
```java
import org.fornax4j.api.ServerDiscovery.RunningServer;
import org.fornax4j.api.SharedServer;
import org.fornax4j.api.SharedServer.StopResult;
import org.fornax4j.api.Version;

import java.time.Duration;

RunningServer running = SharedServer.connect(options);
String installed = SharedServer.installed(options).map(SharedServer.Installed::version).orElse(null);
if (installed != null && options.range().contains(installed)   // what a restart would run, and connect takes
        && !Version.parse(installed).equals(Version.parse(running.version()))) {
    System.out.println(installed + " is installed, " + running.version() + " is running");
    // the person says yes to a restart:
    StopResult r = SharedServer.stop(options, SharedServer.Stop.whenIdle(Duration.ofMinutes(30)));
    switch (r.outcome()) {
        case STOPPED, NOT_RUNNING -> SharedServer.connect(options);   // starts the installed version
        case CANNOT_STOP_WHEN_IDLE -> System.out.println("offer to restart it now");   // Stop.now()
        case PREDATES_STOP -> System.out.println("stop it with kill " + r.pid());   // from before stop
        case COULD_NOT_STOP -> System.out.println(r.reason());
    }
}
```

Compare with `installed`, not with a running server's
[`GET /v1/info`](/docs/guides/openai-server/#its-version-get-v1info) `installed_version`, which is for clients without
fornax-api: the server knows neither your range nor your `olderInstall`, so it names an install you would pass over.

**When the shared server restarts.** Any app may stop or restart the shared server, and a restarted server has a new
token, and may have a new port. A `Fornax` from `Fornax.shared()` joins it again, with the same options, when a
request finds it gone, and goes on there: the models opened from it before go on too.
Whether a request is sent again depends on whether a server could have acted on it:

- **Sent again, once:** a request the old token was refused for (a 401), or one whose connection was never made (the
  server not there). No server did anything with it, so it goes once more to the server joined. If that fails too, it
  is the request's error, with no third try.
- **Never sent again:** a request lost once it was sent: the server died mid-load, a reply didn't begin in time, a
  streamed chat was cut off. It may have done its work, and doing it twice (a second load, download or song) is
  worse than an error, so it fails with a `ServerUnreachableException` ("lost the connection to ..."), and the next
  request finds the server gone and joins it again. That holds for every route, loads, pins and downloads included.
  `neverConnected()` on the exception tells the two apart, for an app that retries for itself.

The server joined may be another version, so what it takes is asked of it afresh: whether it takes a context size,
its idle timeout, and the traits of a model opened before (a trait it lacks is refused, one it adds is allowed). A
model opened before asks for its traits at its first use there, `capabilities()`, `is()` and `as()` included, so a
model the server joined doesn't have fails then with `UnknownModelException`.

Requests that find the server gone at once make one join between them, and a call joins at most once, even one
of several requests (`decide` of a list, in several runs).

**Work on the server.** A download and a video are jobs on the server that answered their first request. Their
follow-ups (polls, a video's clip, a cancel or a DELETE, and those `close()` sends) go to that server only: never to
another, whose "not found" would look like the work was stopped, and never through a join, so they never start a
shared server that someone stopped. Each follow-up asks that server to prove it holds the token it was joined with.
The token is new at each start, and the server proves it on every reply, refusals and errors included. So:

- **A reply that proves the token** is the work's own server, whatever it says. A "not found" there means the work
  really was stopped there.
- **A reply that doesn't** is some other server on its port: the work is lost. The exception is a passing fault, a
  502, 503 or 504 with no error code (a proxy's, or the server's own while its keys file can't be read): it is
  asked again.
- **No reply at all** (a connection refused, timed out or cut off) is settled by the server's process and the shared
  server's discovery file: the server is gone if its process has exited (even if a crash left its file behind), or
  if the file names another run of it. Otherwise it may be alive but busy, and a poll asks again.

Once that server is gone:

- **A download** is asked after once on the shared server as it is now (joining a running one, never starting one).
  If that server is downloading the model too, the download is followed there. If it has the model whole on disk,
  the download is done. Otherwise it fails with a `ServerUnreachableException` saying the server stopped or
  restarted; download it again. Cancelling it then sends nothing and throws nothing: the result is cancelled.
- **A video** job lives in its server's memory only, so it is gone: it fails with a `ServerUnreachableException`
  saying the server stopped or restarted, never as cancelled, which an app may take for its own cancel. Nothing is
  sent to the new server; ask for the video again.

**What the server joined doesn't have.** A load, a pin, or a size it was loaded with were made on the server that
stopped. They aren't made again on the new one: a model loaded with `load(id, contextLength)` comes back as that
server loads it, or not at all. An app that needs a model loaded a certain way loads it again in `onRejoin`.

`onRejoin(listener)` is told of each server joined again (never the first), for a log line, on the thread of the
request that found the old one gone (an async request's own thread); what it throws is dropped. Once the `Fornax` is
closed it never joins again, so nothing starts the shared server for an app that has closed: a call then fails as on
any closed `Fornax`.

`server()` says which server a `Fornax` from `Fornax.shared()` is on now: the `RunningServer` it joined, with its URL,
process and token, for an app's own requests to it (its `/health`, say). It is empty for any other `Fornax`. It changes
when the server is joined again, so read it again in `onRejoin`, where it already gives the new server, rather than
keep the first one. Its `toString()` hides the token, but `token().reveal()` is the real one: don't log it or send it
anywhere but that server.

**Versions.** By default, a server on the app's own compatibility line at its version or later: `[0.4.14,0.5)` for an
app on fornax-api 0.4.14. The app's version is fornax-api's own, from its jar's manifest (`Implementation-Version`);
classes run outside a jar, a build from source or a test, have none, and then no version is checked. `versions(range)`
takes another:

- `*`: any version, unchecked (a server built from source says `dev`, which only `*` takes);
- a [compatibility line](/docs/guides/openai-server/#its-version-get-v1info): `0.4` (any 0.4.x, snapshots included)
  or `1`;
- an interval, as Maven writes them: `[0.4.14,0.5)` (0.4.14 or later before 0.5), `[0.4.14,)` (0.4.14 or later); `[`
  and `]` take their bound, `(` and `)` leave it out. A pre-release is just below its release (`0.4.14-SNAPSHOT` is
  below `0.4.14`), and an upper bound left out leaves out its pre-releases too, so `[0.4,0.5)` never takes a
  `0.5.0-SNAPSHOT`.

A bare version (`0.4.14`) is refused, as it could mean "exactly" or "or later". A server of another version is left
running, as it is other apps' too.

An app whose jar's manifest doesn't say its version, because the app ships one jar of every module with a manifest of
its own, gives it with `clientVersion("0.4.14")`, for the same default range; without it, no version is checked.

**An installed launcher too old for the app.** By default an installed launcher is run whatever its version, as above.
An app that bundles its own (`serverCommand`) can ask for an older install to be passed over for it, with
`olderInstall(told)`: an install whose record says a version below the range is passed over before it runs, so no
server older than the app wants is started; and one that exits 2 at `--detach`, a launcher from before that option, is
passed over once it has. `told` gets a `SharedServer.OlderInstall` first, with the launcher, the version its record
gives (null for an install from before the record) and the reason, such as
`it is version 0.4.9, older than [0.4.10,0.5)`, <!-- version-history -->
for the app to say so and offer to update the install, as Fornax4j Studio does. `FORNAX_SERVER_COMMAND`'s
launcher is never passed over, nor is a newer install, nor a running server: one too old is still an
`IncompatibleServer`.

**Other options:** `timeout(duration)`, how long to wait for one to start, or for one running but busy to answer
(30 seconds by default). The launcher is
given 10 seconds past it to say how it went before it is killed, so `connect` can take that long more, and a few seconds
for the server it finds to prove itself and say its version. `start(false)`, to join one only.

**When it fails,** each is a `SharedServerException` (an `IllegalStateException`), whose message never has the token:

- `NotRunning`: none runs, and `start(false)` said not to start one; `dataDir()` says where it looked.
- `NotInstalled`: none runs, and no launcher was found (an install record or an installed launcher others could change
  is refused, and the message says why), or the one named isn't an executable file; `searched()` lists where it
  looked, the install record first. `InstallMoved`, a `NotInstalled`, is one where the only install found was an
  app's that has moved or been removed since it last ran: `record()` names its install record, `app()` where it was.
- `IncompatibleServer`: the server's version isn't in the range; `found()`, `wanted()`, `url()` and `pid()`.
- `ServerStartFailed`: the launcher didn't start one. `exitCode()` is 1 for a server that exited before serving, 2
  for a usage mistake (a launcher from before `--detach`, likely), or any other code it exited with (-1 where it
  couldn't be run); `output()` is the end of what it said on stderr, which holds the server's reason and its log's
  last lines.
- `StartTimedOut`: no server serves within the timeout. One still starting goes on, and a later connect finds it;
  `output()` names its pid and log.
- `ServerBusy`: a server is running for the data directory (its `server.json` names a live process, and it holds the
  data directory's lock), but it didn't prove itself within the timeout, loading a model, say. Nothing is started, as
  a second server couldn't serve beside it, and its token is never sent to it before it has proved itself; a later
  connect joins it once it answers. `url()`, `pid()` and `timeout()`. One holding the lock with no `server.json` yet,
  still starting, is waited for the same way, and is a `StartTimedOut` if it doesn't serve in time. `start(false)`
  waits for both too.
- `SharedServerException` itself: a server that wouldn't say its version, or a wait that was interrupted (a start under way goes on, for the next call to join).

**Windows:** not yet. A server already running is joined; with none, `connect` throws an
`UnsupportedOperationException`, as `fornax server --detach` isn't available there yet.

An app that has to keep a server of its own (its own data directory, models or keys) starts one itself, with
`--no-discovery`, rather than call this.

## How long a server is waited for

fornax-api waits for a server up to three bounds, the same on every route, a streamed chat's included: to connect
(10 seconds), for a reply to begin (an hour, as a server writes an image, a song or a chat that isn't streamed only once
it is made), and, once a reply has begun, for each next byte of it (5 minutes). The last is what bounds a streamed chat,
whose reply begins at once and goes on as long as the answer does; a Fornax4j Server writes a keep-alive into it every
3 seconds, through a load and a long prompt, so a stream silent for minutes has lost its server. The time your
`onDelta` takes over a piece isn't counted. An app that calls a server while a person waits sets them shorter, in code:

<!-- snippet: FornaxApi#timeouts -->
```java
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.ServerUnreachableException;

import java.net.URI;
import java.time.Duration;

var config = FornaxConfig.builder().server(URI.create("https://gpu-box:8080"))
        .connectTimeout(Duration.ofSeconds(5))   // to connect (10 s by default)
        .requestTimeout(Duration.ofMinutes(1))   // for a reply to begin (an hour by default)
        .readTimeout(Duration.ofSeconds(30))     // between a begun reply's bytes, a stream's (5 minutes)
        .build();
try (Fornax fornax = Fornax.open(config)) {
    System.out.println(fornax.models().size() + " models");
} catch (ServerUnreachableException e) {
    System.out.println(e.getMessage());          // which bound ran out, and the setting for it
}
```

A bound that runs out is a `ServerUnreachableException` that names it and the setting for it; a stream that falls
silent is hung up, which stops the generation on the server. A reply not begun in time is dropped, but the server may
still be at the work (an image, say), as with an async call cancelled. `/health` is waited for a minute at most, and a
video job's delete 2 seconds, or the request timeout where that is shorter.

A server on this machine (`localhost`, `127.x.y.z` or `[::1]`, the shared server always) is talked to directly, never
through a proxy the JVM is set to use, a debugging proxy's included; a server elsewhere goes through the JVM's proxy
selector.

## When it fails

The same exceptions in-process and from a server, with the same messages:

- `IllegalArgumentException`: the request's fault, refused before anything is sent or loaded where it can be (no
  messages, a temperature outside 0 to 2, a schema that isn't a JSON object, images of more than 67 megapixels in all),
  or once the engine has it (a schema its grammar can't take); tools for a model whose chat template can't be read,
  and tools with a response schema for one that calls them through the generic format (`GENERIC_TOOLS`).
- `ContextFullException` (an `IllegalArgumentException`): a conversation longer than the context the model was loaded
  with (a server's 400 `context_length_exceeded`, or that code's error event in a streamed chat). Send a shorter one,
  or load the model with a larger context (`load(id, contextLength)`, up to its `maxContextLength()`). A song too long
  for its set's language model throws it too, but a song set's context is its engine's, listed by neither field: the
  message names it, and what the song's length takes of it, so send shorter lyrics or ask for a shorter song.
- `UnsupportedCapabilityException`: images to a model without `VISION`.
- `UnknownModelException` (an `IllegalArgumentException`): a model name that names nothing here, or, to load or pin,
  a model not on disk.
- `ModelRefusedException` (an `IllegalArgumentException`): a model that is there but can't be used as asked (another
  kind, a file that isn't a GGUF, an encoder for another model to use, such as a `t5encoder` text encoder that image
  and video models use, or, to load or pin on a server, a model none of its routes runs).
- `ServerInvalidRequestException` (an `IllegalArgumentException`): a server's refusal of a request as invalid that
  none of the types above stands for (another 400 or 404, an `invalid_request_error` event in a stream, a video job's
  `invalid_request`), so that a client tells it apart from fornax-api's own refusal. `serverMessage()` is the server's
  words as it gave them (null where it gave none), apart from `server()`, `status()` (400, 404, or
  `ServerFailedException.IN_STREAM` for an error event or a video job's error) and `code()`; its message is those
  words, or where it gave none what it was before (the status, "an error mid-stream", or "the clip failed on" and the
  server).
- `NoRoomException` (an `IllegalStateException`): a load or pin that doesn't fit; nothing was unloaded for it. Its
  `holders()` name the models holding the memory.
- `NoDiskSpaceException` (an `IllegalStateException`): a download the disk hasn't room for; nothing was downloaded for
  it.
- `HubAccessDeniedException` (an `IllegalStateException`): a download of a gated or private repo that the downloader's
  Hugging Face access (on a server, the server's own) can't read; nothing was downloaded for it.
- `NotLoadedException` (an `IllegalStateException`): a call for a model that isn't loaded, on a server started with
  `--load explicit`, which loads only what it is told to; `sizeBytes()` is what loading it takes.
- `ModelFailedException`: the model failed part-way, usually on the GPU; not the request's fault.
- `ServerRefusedException` (an `IllegalStateException`): a server that refuses the key (a 401 or 403), from any call
  on it, a streamed chat's included. Nothing ran, and it isn't tried again: check `fornax.api.key` (or
  `fornax.model.<id>.api.key`). `server()` and `status()` say which server and what it answered; its message never has
  the key, nor the server's reply.
- `ServerFailedException` (an `IllegalStateException`): a server that fails with an error of its own (a 500 or a 502,
  another 409, a server whose download route is off, an error event in a streamed chat). `serverMessage()` is the
  server's own words as it gave them (null for a body that isn't its JSON error, such as a proxy's page, which is never
  repeated), apart from `server()`, `status()` (200 for an error event in a stream, `ServerFailedException.IN_STREAM`)
  and `code()`; its message is the server and then those words, or the status. Its `code()` is
  `model_reply_unreadable` for a chat reply the model wrote in a form that couldn't be read (see
  [Tools](#tools)), which in-process is the engine's `IllegalStateException`: the same request may succeed when sent
  again.
- `UnexpectedReplyException` (an `IllegalStateException`): a server that answers with something that isn't what was
  asked for (not JSON, not a model, a chat completion, embeddings or a transcription, not the images or the speech
  asked for), or more of it than this client takes (an event of a streamed chat, speech or image past
  `fornax.stream.max.event.mb`, 64 MiB by default), in fornax-api's words, naming `server()`.
- `ServerUnreachableException` (an `UncheckedIOException`): a server that can't be reached, or is lost during a call
  (a streamed chat that ends before its end, or a wait past one of [the bounds](#how-long-a-server-is-waited-for)),
  naming `server()`; the I/O failure is its cause.
- `IllegalStateException`: calls once the `Fornax` is closed, and calls it cut off.

Every exception about a server names it as `server()` does: without user info, a query or a fragment, which may hold
a password. So a client tells the server's words (`ServerFailedException.serverMessage()`) apart from fornax-api's by
the type, never by reading the message.

`ChatRequest.withToolChoice` says which tools the model may or must call: `ToolChoice.AUTO` (it chooses, the default),
`NONE` (the tools stay in the prompt, but it calls none), `REQUIRED` (at least one) or `ToolChoice.of("get_weather")`
(that one). `withParallelToolCalls(false)` holds it to one call a turn; otherwise it may make several, each with an id
of its own. Both are kept to by the engine's grammar, not asked for in the prompt, in-process and remote alike, and a
named tool that isn't among the request's, or `REQUIRED` with no tools, is refused before anything is sent.
A tool choice holds for every turn of the request, `withMessages` keeping it: a tool loop like the one in
[Tools](#tools), asked again with `REQUIRED` or a named tool, calls again each turn and never answers, so ask the turns
after the call with `withToolChoice(ToolChoice.AUTO)`.

Not there yet: OpenAI's `stop` sequences, `reasoning_effort`, `n`
above 1, `top_k`, other `chat_template_kwargs` than thinking, and JPEG images (convert to PNG); a Fornax4j Server
takes them all but `n` from other clients.
