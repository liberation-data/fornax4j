---
title: Language models
description: Chat with a GGUF model through llama.cpp from Java, stream the reply, constrain it to a JSON schema, and let the model call your tools.
---

`fornax-llama` runs any GGUF language model through [llama.cpp](https://github.com/ggml-org/llama.cpp): Qwen, Llama,
Gemma, Mistral and the rest. The class is `LlamaModel`. The same class embeds text and reranks documents: see
[Embeddings and reranking](/docs/guides/embeddings/).

## Load a model

<!-- snippet: LanguageModels#load -->
```java
import org.fornax4j.llama.LlamaModel;

try (var llm = new LlamaModel("unsloth/Qwen3-4B-Instruct-2507-GGUF:Q4_K_M")) {   // all layers on the GPU, 8192 tokens
    // ...
}

try (var llm = new LlamaModel("unsloth/Qwen3-4B-Instruct-2507-GGUF:Q4_K_M", -1, 32768)) {   // gpuLayers (-1 = all), contextSize (0 = the model's own)
    // ...
}
```

The first argument is a path to a `.gguf` file, or a model by name:

- **`owner/repo:TAG`**, a Hugging Face repo and a quant (`Q4_K_M`, `Q8_0`, matched against the repo's GGUF file
  names, ignoring case) or a file name. `owner/repo` alone takes the repo's only GGUF model. Add `@revision` for a
  branch, tag or commit other than `main`.
- **a catalogue alias**, such as `qwen3-4b` or `qwen3-vl-4b`, which brings the model's mmproj too (see
  [Downloading models](/docs/guides/models/)).

A model with a learnt table of positions, such as GPT-2 (1024), gets no more context than its own length, whatever
size you ask for: a longer prompt is refused as too long, and a reply stops there.

The first time, Fornax4j downloads the model into the Hugging Face cache, logging its progress (through
`System.Logger` `org.fornax4j.hub`). After that, the model loads from the cache with no network, under
`HF_HUB_OFFLINE` too. A path that names an existing file is always a path, and a URL is refused with the reference to
use instead. To download ahead of time, run `fornax pull qwen3-4b`, the same file by its catalogue name, or
`fornax pull unsloth/Qwen3-4B-Instruct-2507-GGUF:Q4_K_M`, the reference the code names. Both put it in the same
cache.

The constructor loads the weights onto the GPU, and they stay there until `close()`. Load once and reuse the model
for many calls; [ModelPool](/docs/guides/model-pool/) helps when an app has several models to juggle.

A `LlamaModel` can be called from any thread; its calls run one at a time, in arrival order (or several at once, with
[slots](#many-requests-at-once-slots)). From virtual threads,
use `chatAsync`, `chatJsonAsync` and `extractAsync`, which return a `CompletableFuture` and stream to a
`Flow.Subscriber`: see [Threading](/docs/guides/threading/).

## Chat

<!-- snippet: LanguageModels#chat -->
```java
import org.fornax4j.llama.LlamaModel.Message;
import org.fornax4j.llama.LlamaModel.Options;
import org.fornax4j.llama.LlamaModel.Result;

import java.util.List;

Result r = llm.chat(List.of(
        Message.system("You are a Nashville songwriter. Be concise."),
        Message.user("Give me three song titles about a robot.")), Options.DEFAULT);

System.out.println(r.text());
System.out.println(r.promptTokens() + " prompt tokens, " + r.generatedTokens() + " generated");
```

`chat` formats the messages with the model's own (Jinja) chat template, as `chatJson` does, and generates until the
end of the assistant's turn, the token limit, or a full context. A thinking model's reasoning (Qwen3's `<think>` block,
gpt-oss's analysis) is kept out of the answer: `r.text()` is the answer alone, and `r.reasoning()` the reasoning, empty
when there was none. To stream the reasoning too, pass a second consumer:
`llm.chat(messages, options, onAnswer, onReasoning)`. Each call starts from an empty
context: send the whole conversation every time, with earlier replies as `Message.assistant(...)`.

### Options

`Options` is a record of the sampling settings:

| Field | `Options.DEFAULT` | Meaning |
|---|---|---|
| `maxTokens` | 512 | tokens to generate at most; 0 or less means until the end of the turn or a full context |
| `temperature` | 0.7 | 0 or less means greedy (always the most likely token) |
| `topP` | 0.9 | nucleus sampling |
| `minP` | 0.05 | min-p sampling |
| `seed` | -1 | -1 means random |
| `thinking` | `true` | `false` asks a thinking model to answer without reasoning, where its chat template can turn it off (Qwen3.5, Qwen3's hybrids, Granite 4.2); other models ignore it |
| `reasoningEffort` | `null` | `"low"`, `"medium"` or `"high"`: how long a model whose template takes it reasons (gpt-oss; Granite 4.2 reads `"low"` alone); `null` leaves it to the template |

<!-- snippet: LanguageModels#options -->
```java
Options exact = Options.DEFAULT.withTemperature(0).withMaxTokens(1024);   // greedy, for repeatable answers
Options again = Options.DEFAULT.withSeed(42);                           // sampled, but the same each run
Options custom = new Options(256, 0.8f, 0.95f, 0.05f, 7);              // the sampling fields at once
Options direct = Options.DEFAULT.withThinking(false);                   // no reasoning first
```

With `thinking` false, `chat` asks the template to turn reasoning off, as `"enable_thinking": false` does in a
`chatJson` request; `reasoningEffort` goes as `"reasoning_effort"`.

:::note[Qwen3.5 thinks for a long time]
Asked with thinking on, Qwen3.5 4B and 9B can reason until `maxTokens` runs out and never answer: on a 120-word
question they used all 2,048 tokens on reasoning, where with thinking off they answered in about 160. Use
`withThinking(false)` unless the reasoning is what you want, or give it plenty of `maxTokens`. `fornax chat` and
`fornax see` ask it by its alias with thinking off unless told otherwise (`--think`), as Studio's Inspect window does.
:::

### Larger models

For machines with more memory, the catalogue has larger models: gpt-oss-20b fits a 16 to 24 GB machine, and the
others need more. All are Apache-2.0. Measured on the Radeon 8060S with Vulkan:

| Alias | What it is | GPU memory | Speed |
|---|---|---|---|
| `gpt-oss-20b` | OpenAI's gpt-oss-20b, a mixture of experts (about 3.6B active), text only; calls tools, and reasons before it answers | about 12 GB | about 60 tokens a second |
| `gemma4-26b` | Gemma 4 26B-A4B, a mixture of experts (about 4B active), with images | about 22 GB | about 38 tokens a second |
| `qwen3.8-27b` | Qwen3.8 27B, dense, with images; reasons before it answers, briefly | about 20 GB | about 9 tokens a second |
| `inkling-2-mini` | Thinking Machines' Inkling-2-Mini 26B, with images, a 1M-token context; reasons before it answers | about 32 GB | about 22 tokens a second |
| `qwen3-coder-30b` | Qwen3-Coder 30B-A3B Instruct, a mixture of experts (about 3B active), text only; for code and tool calls, answers without reasoning | about 17 GB | about 69 tokens a second |
| `qwen4-35b` | Qwen4 35B-A3B, a mixture of experts (about 3B active), with images, a 1M-token context; reasons before it answers | about 21 GB, plus about 11 GB of host memory | about 40 tokens a second |
| `gpt-oss-120b` | OpenAI's gpt-oss-120b, a mixture of experts (about 5B active), text only; reasons before it answers | about 65 GB | about 40 tokens a second |

gpt-oss's reasoning (its "analysis") comes back in `Result.reasoning()`, apart from the answer, like any other
model's. It doesn't take `thinking`; set how long it reasons with `reasoningEffort` instead (`--effort` in the CLI):

<!-- snippet: LanguageModels#effort -->
```java
try (var llm = new LlamaModel(LlamaModel.Weights.GPT_OSS_120B)) {
    var r = llm.chat(List.of(Message.user("What is 17 * 23?")), Options.DEFAULT.withReasoningEffort("low"));
    System.out.println(r.text());   // 391, after a line of reasoning rather than a paragraph
}
```

### DeepSeek-R1 distills

DeepSeek distilled R1's reasoning into Qwen models small enough for a desktop. Each reasons before every answer, at
length: give it `maxTokens` in the thousands. Its template has no switch for the reasoning, so `thinking` and
`reasoningEffort` don't shorten it. The reasoning comes back in `Result.reasoning()`, apart from the answer. All three
are MIT (on Apache-2.0 Qwen bases), and all three call tools: `deepseek-r1-8b` in DeepSeek-R1's own format, the
other two through Fornax4j's generic format ([Tool calls](#tool-calls)), as their templates have none. Measured on
the Radeon 8060S with Vulkan, with `fornax test <alias> --max-tokens 256`:

| Alias | What it is | GPU memory | Speed |
|---|---|---|---|
| `deepseek-r1-8b` | DeepSeek-R1-0528-Qwen3-8B, the newest distill | about 7 GB | about 40 tokens a second |
| `deepseek-r1-14b` | DeepSeek-R1-Distill-Qwen-14B, on Qwen2.5 14B | about 11.5 GB | about 22 tokens a second |
| `deepseek-r1-32b` | DeepSeek-R1-Distill-Qwen-32B, on Qwen2.5 32B | about 23 GB | about 10 tokens a second |

DeepSeek's own large models (V3, R1, V4) are far too big for a desktop. Their architecture (llama.cpp's
`deepseek2`) is tested on DeepSeek-V2-Lite-Chat, a 16B mixture of experts. That GGUF predates llama.cpp's
compressed (MLA) KV cache, so only the uncompressed path is tested.

### Granite 4.2 8B

IBM's Granite 4.2 8B (`granite-4.2-8b`, `LlamaModel.Weights.GRANITE_4_2_8B`) is a dense 8B model, text only, with a
128K-token context: about 5.3 GB at Q4_K_M, for 16 GB machines. Apache-2.0. It reasons in a `<think>` block before it
answers, and the reasoning comes back in `Result.reasoning()`, apart from the answer. Unlike the DeepSeek-R1 distills',
its template has a switch: with `withThinking(false)` it answers at once, with no reasoning, and with
`withReasoningEffort("low")` it still reasons, but briefly (12 tokens in all, where the default effort took 124, for
"What is 17 * 23?"). It calls tools in its template's own format (Qwen3-Coder's XML), reasoning first, and the calls
come back as OpenAI tool calls; a JSON schema constrains its answer with thinking on or off. IBM's card recommends
temperature 1.0 and top-p 0.95 for every task. Measured on the Radeon 8060S with Vulkan, with
`fornax test granite-4.2-8b --max-tokens 256`: about 7 GB of GPU memory, and about 39 tokens a second (31 after an
8,500-token prompt).

### Models not in the catalogue

Models not in the catalogue, such as Meta's Llama, run by reference: `fornax pull <org>/<repo>:<quant>`. Their licence
is yours to accept.

### Translation

Tencent's Hy-MT3 models translate between 102 languages: `hy-mt3-1.8b` (about 1.3 GB, for any laptop) and
`hy-mt3-7b` (about 5 GB). They are chat models with no system prompt, trained on their model card's prompts, so ask in
that form and name the target language in full:

<!-- snippet: LanguageModels#translate -->
```java
try (var mt = new LlamaModel(LlamaModel.Weights.HY_MT3_1_8B)) {
    String ask = """
            Translate the following text into French. Note that you should only output the translated result \
            without any additional explanation:

            %s""".formatted("The kiln has to cool for a full day before you open it.");
    var r = mt.chat(List.of(Message.user(ask)), Options.DEFAULT.withTemperature(0));
    System.out.println(r.text());
}
```

The card also gives forms for a glossary of terms, a style, and text with delimiters or structured data to keep. Both
are Apache-2.0. Measured on the Radeon 8060S with Vulkan, the 1.8B writes about 110 tokens a second in about 2 GB, and
the 7B about 37 in about 6 GB.

## Streaming

Pass a `Consumer<String>` and each piece of text arrives as soon as it is generated. The call still returns the whole
`Result` at the end.

<!-- snippet: LanguageModels#stream -->
```java
llm.chat(List.of(Message.user("Write a haiku about a fornax.")), Options.DEFAULT, System.out::print);
```

The callback runs on the calling thread, between tokens, so keep it quick: append to a buffer, push to a queue or
write to a socket. If it throws, the generation stops and `chat` throws that exception. For a subscriber on its own
thread, with a bounded buffer, use `chatAsync(messages, options, subscriber)` (see [Threading](/docs/guides/threading/#streaming)).

To stop early, call `cancel()` from any other thread (or from the callback). The generation stops after the current
token and the call returns what it has so far. It works with or without a callback.

<!-- snippet: LanguageModels#cancel -->
```java
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

var timer = Executors.newSingleThreadScheduledExecutor();
timer.schedule(llm::cancel, 5, TimeUnit.SECONDS);              // give up after five seconds
try {
    Result partial = llm.chat(List.of(Message.user("Tell me a long story.")), Options.DEFAULT.withMaxTokens(0),
            piece -> {});
    System.out.println(partial.text());
} finally {
    timer.shutdownNow();
}
```

## Requests in OpenAI's format: `chatJson`

`chatJson` takes a chat completions request as JSON and returns the reply as JSON. It renders the model's own
(Jinja) chat template and parses its reply with the same code as `llama-server`, so it understands tool calls and
reasoning in each model's own format.

<!-- snippet: LanguageModels#chat-json -->
```java
String reply = llm.chatJson("""
        {"messages": [{"role": "user", "content": "Say hello in French."}],
         "temperature": 0, "max_tokens": 64}""", null);
```

The reply has this shape:

```json
{"message": {"role": "assistant", "content": "..."},
 "finish_reason": "stop",
 "usage": {"prompt_tokens": 0, "completion_tokens": 0, "prompt_tokens_details": {"cached_tokens": 0}},
 "timings": {"cache_n": 0, "prompt_n": 0, "prompt_ms": 0.0, "prompt_per_token_ms": 0.0, "prompt_per_second": 0.0,
             "predicted_n": 0, "predicted_ms": 0.0, "predicted_per_token_ms": 0.0, "predicted_per_second": 0.0}}
```

`message` can also hold `reasoning_content` (a thinking model's reasoning, kept out of `content`) and `tool_calls`.
`finish_reason` is `stop`, `length` (the token limit or the context ran out) or `tool_calls`. `cached_tokens` counts
the prompt's tokens kept from the request before ([below](#a-prompt-that-starts-as-the-last-one-did)). `timings`
are llama-server's, measured by the engine as llama-server's slots measure them: `cache_n`, `prompt_n`, `prompt_ms`,
`predicted_n`, `predicted_ms` and their rates (the [server](/docs/guides/openai-server/#chat-completions) passes them
on).

The request keys it reads:

| Key | Default | |
|---|---|---|
| `messages` | (required) | OpenAI chat messages, including `tool` messages with a `tool_call_id` |
| `tools` | none | OpenAI function tools |
| `tool_choice` | `auto` | `auto`, `none` or `required` |
| `parallel_tool_calls` | `true` | `false`: at most one tool call a turn |
| `json_schema` | none | a JSON Schema the reply must follow (see below) |
| `enable_thinking` | `true` | `false` asks a thinking model to skip its reasoning, where its template allows that |
| `reasoning_effort` | the template's | `low`, `medium` or `high`, for a model whose template takes it (gpt-oss) |
| `chat_template_kwargs` | none | an object of variables for the chat template, as llama-server takes them; an `enable_thinking` in it acts as the key above, which wins when both are given |
| `temperature`, `top_p`, `min_p`, `top_k` | 0.7, 0.95, 0.05, 40 | sampling |
| `max_tokens` | until done | |
| `seed` | random | |

Its defaults are llama-server's, so they differ a little from `Options.DEFAULT` (`top_p` 0.95 rather than 0.9, and no
token limit).

The second argument streams the message's `content` as it is generated (not its reasoning, and not tool calls), or
pass `null`. `cancel()` works here as it does for `chat`, including while the model reasons or writes a tool call.

Fornax4j has no JSON library of its own on `main`; the examples below use Jackson, but any JSON library works.

### A prompt that starts as the last one did

A chat whose prompt begins as the model's last chat prompt did doesn't read that part again: the model's memory (its
KV cache) still holds it, and only the rest is read. A conversation's next turn, or a tool call's second round (the
first round's prompt, then the call and its result), starts the same way, and so does a new question after the same
system prompt and tools, so its first token comes sooner. On a Radeon 8060S (Vulkan), Qwen3 4B Instruct's first token
after a 3,000-token prompt comes in 0.3 s instead of 1.8 s, and gpt-oss-20b's after a 25,000-token one in 0.23 s
instead of 19 s (`./gradlew :fornax-llama:promptReuseBench --args=<gguf>`,
[#1043](https://github.com/liberation-data/fornax4j/issues/1043)).

With one slot (the default), the model keeps only its last chat's prompt start. A side call with a start of its own
(a classifier, a title, a summary) puts that start in its place, so the conversation's next turn reads its whole prompt
again: with gpt-oss-20b and a 16K-token prompt, its first token comes in 0.3 to 0.6 s when the start is kept and in
about 11 s when it is read again. Build a side call as the conversation's own messages with its instruction added at
the end: it then shares the conversation's start and keeps it, and the next turn's first token comes in 0.7 to 1.1 s. A
second [slot](#many-requests-at-once-slots) doesn't help when the two calls run at the same time
([#1067](https://github.com/liberation-data/fornax4j/issues/1067)); it does when the side call finishes before the next
turn starts, at the cost of a second slot's KV cache (about 3.2 GB more for gpt-oss-20b at a 64K context).

The reply is the same, to the last bit of every logprob, as the same prompt read whole on a freshly loaded model. The
prompt is read in pieces of 512 tokens (llama.cpp's ubatches) from its start, and a piece of another length would run
other GPU kernels, whose sums differ in their last bits, so only whole pieces are kept: up to the last one that both
prompts fill alike, and never the prompt's last piece. A prompt shorter than 512 tokens is always read whole, and so is
the piece where two prompts part. `usage.prompt_tokens_details.cached_tokens` says how many tokens were kept.

On Vulkan, a model with sliding-window layers (measured on gpt-oss-20b) isn't always the same to the last bit yet: when the
new part of the prompt is shorter than what was freed since the last chat, as when the same prompt is sent again, the
logprobs can differ a little, and sampling could pick another token. Qwen3 4B, which has none, was exact. Until
it is fixed, turning off the full window cache (below) avoids it, as every prompt is then read whole
([#1138](https://github.com/liberation-data/fornax4j/issues/1138)).

A kept start belongs to the caller whose chat left it, and only that caller's next chat keeps it. On
[Fornax4j Server](/docs/guides/openai-server/#api-keys) each caller a
[plugin identifies](/docs/guides/server-plugins/#rules-and-records) is one, and without one each API key; a server
with neither, or with one key, has one caller, as a model used from your own code does. Another caller's chat that
begins the same way reads its whole prompt, with `cached_tokens` 0, and with [slots](#many-requests-at-once-slots) it
isn't given the slot that holds the other caller's start. So it is in an [isolated](/docs/guides/isolation/) model's
worker process too. An embedded `LocalRuntime` or `LlamaModel` that binds no caller has all its chats as one caller,
as before.

A model with sliding-window layers (gpt-oss, Gemma 2 to 4) keeps a start too. Its window layers' cache is as large as
the context, as the other layers' is, so that it holds every position in order rather than reusing the cells of those
its window has passed; those layers still attend to their window only. That takes more memory than a window-sized
cache: about 1.6 GB more for gpt-oss-20b at a 64K context, and more for Gemma 3 at a long context, whose window layers
are five in six. The model pool's budget counts it, and when a model may not fit, the memory line `fornax chat` prints
says so: `KV cache 3.2 GB, estimated (window cache at full context, +1.6 GB, for prompt reuse)`.

Where memory matters more than the first token's wait, turn it off for the model, and it has llama-server's
window-sized cache and reads every prompt whole; other models are the same either way:

- in Java, load it with `new LlamaModel(gguf, null, -1, 65536, 1, false)`: the mmproj (or `null`), GPU layers, context,
  slots, and `fullWindowCache`;
- on [Fornax4j Server](/docs/guides/openai-server/), start it with `--no-full-window-cache` (or
  `FornaxServer.builder().fullWindowCache(false)`), for every model it loads;
- in `fornax chat`, `--no-full-window-cache`.

`LlamaModel.kvCacheBytes(gguf, contextTokens, slots, fullWindowCache)` says what the KV cache takes either way.

What reads the whole prompt as before:

- a prompt with images or audio, and the next chat after one;
- a model whose memory can't take tokens off its end: a recurrent or hybrid one (Mamba, RWKV, Qwen3.5, LFM2);
- the first chat after `complete` or `decide`, and a slot's first after its request failed.

### A reply that follows a JSON schema

Put a JSON Schema at the top level of the request, under `json_schema`. llama.cpp turns it into a grammar, so the
model can only produce JSON that fits.

<!-- snippet: LanguageModels#json-schema -->
```java
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

var json = new ObjectMapper();
String request = """
        {"messages": [{"role": "user",
                       "content": "Invent a country song: its title, its key and its tempo in beats per minute."}],
         "json_schema": {"type": "object",
                         "properties": {"title": {"type": "string"},
                                        "key": {"type": "string"},
                                        "bpm": {"type": "integer"}},
                         "required": ["title", "key", "bpm"]},
         "temperature": 0, "max_tokens": 256}""";

JsonNode reply = json.readTree(llm.chatJson(request, null));
JsonNode song = json.readTree(reply.at("/message/content").asText());   // the content is the JSON document
System.out.println(song.get("title").asText() + ", " + song.get("key").asText() + ", " + song.get("bpm").asInt() + " bpm");
```

Check `finish_reason`: with `length`, the model ran out of tokens and the JSON is cut off. Raise `max_tokens`.

`json_schema` is a top-level key, as in llama-server. OpenAI's `response_format` isn't read.

An object in the schema (or in a tool's parameters) can have at most 256 optional properties, the ones not in its
`required` (an `allOf` is one object, of its parts' properties): llama.cpp's grammar chains a rule for each, and
takes no more. A request with more fails at once with an `IllegalArgumentException`, before the engine, where
thousands of them would take minutes or crash it. So does a request nested more than 256 levels deep, or more than
128 when it names `properties` or a `pattern`, or has a `\u` escape; llama.cpp itself refuses a schema nested
more than 128.

### Tool calls

Describe your tools in OpenAI's format. When the model wants one, the reply's `finish_reason` is `tool_calls` and
`message.tool_calls` says which function to call with which arguments. Run it, add the model's message and your
result to the conversation, and ask again.

<!-- snippet: LanguageModels#tool-calls -->
```java
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

var json = new ObjectMapper();
ObjectNode request = (ObjectNode) json.readTree("""
        {"messages": [{"role": "user", "content": "What's the weather in Nashville right now?"}],
         "tools": [{"type": "function", "function": {
             "name": "get_weather",
             "description": "Current weather for a city",
             "parameters": {"type": "object",
                            "properties": {"city": {"type": "string"}},
                            "required": ["city"]}}}],
         "temperature": 0, "max_tokens": 256, "seed": 1}""");
ArrayNode messages = (ArrayNode) request.get("messages");

JsonNode reply = json.readTree(llm.chatJson(request.toString(), null));
while ("tool_calls".equals(reply.get("finish_reason").asText())) {
    JsonNode message = reply.get("message");
    messages.add(message);                                     // the assistant's turn, with its tool_calls
    for (JsonNode call : message.get("tool_calls")) {
        String name = call.at("/function/name").asText();
        JsonNode args = json.readTree(call.at("/function/arguments").asText());
        String result = name.equals("get_weather")
                ? "{\"city\": \"" + args.get("city").asText() + "\", \"temp_c\": 24, \"sky\": \"clear\"}"
                : "{\"error\": \"unknown tool\"}";
        messages.addObject().put("role", "tool").put("tool_call_id", call.get("id").asText()).put("content", result);
    }
    reply = json.readTree(llm.chatJson(request.toString(), null));
}
System.out.println(reply.at("/message/content").asText());
```

Every tool call has an `id` (Fornax4j numbers them `call_0`, `call_1`, ... when the model doesn't give one), which your
`tool` message refers back to. How well a model picks tools and fills in arguments is up to the model; small models
do best with few tools and clear descriptions.

`chatJson` uses the template's own tool-call format. On a model whose template has none (Gemma 2, Llama 2), which
llama.cpp would drop the tools on, it calls them through Fornax4j's generic format instead, as `Fornax.open()` and
Fornax4j Server do (the model lists `generic_tools`): see [the Fornax API](/docs/guides/fornax-api/#tools) for what
that format does less. There a reply cut off by `max_tokens` before its call or answer is complete throws an
`IllegalStateException` that says so (finish reason `length`), as the engine's other failures do, and one stopped by
`cancel()` before then throws a `CancellationException` rather than returning the JSON written so far. Tools for a
model whose template can't be read are refused with an `IllegalArgumentException`, rather than dropped.

## Raw completion

`complete` skips the chat template and continues the text you give it exactly as written. Use it for base models, or
when you format the prompt yourself.

<!-- snippet: LanguageModels#complete -->
```java
Result r = llm.complete("The three most common glazes for stoneware are", Options.DEFAULT.withMaxTokens(64), null);
```

## Many requests at once: slots

A model answers one request at a time, so concurrent callers queue for it. Load it with slots and it runs that many
together instead: each step decodes the next token of every running request in one batch (continuous batching, as
llama-server's parallel slots do), so several callers share the GPU for much the cost of one.

<!-- snippet: LanguageModels#slots -->
```java
// four requests at once, each with 4096 tokens of context of its own
try (var llm = new LlamaModel("unsloth/Qwen3-4B-Instruct-2507-GGUF:Q4_K_M", -1, 4096, 4)) {
    List<java.util.concurrent.CompletableFuture<Result>> replies = questions.stream()
            .map(q -> llm.chatAsync(List.of(Message.user(q)), Options.DEFAULT))
            .toList();   // up to four decode together; the rest wait for a free slot
    replies.forEach(f -> System.out.println(f.join().text()));
}
```

- Every method works as before, from any thread; up to `slots` requests run at once and the rest queue in arrival
  order.
- Each request keeps its own options, seed, `json_schema` or tools, and streaming. Cancelling a future stops only
  that request; `cancel()` stops every running one.
- Each slot has its own `contextSize` tokens (rounded up to a multiple of 256), so the context takes `slots` times
  the memory. A request that fills its
  slot ends with `finish_reason` "length", whatever the others are doing; a prompt longer than a slot is refused.
- A long prompt goes in alongside the running replies, a chunk a step, rather than stalling them.
- Greedy replies can differ slightly from a model without slots, because a batch adds up the numbers in a different
  order.
- A chat goes to the free slot whose last chat prompt shares the most of its start, and
  [keeps that start](#a-prompt-that-starts-as-the-last-one-did) there; a new conversation takes the slot that keeps
  least, so the others' stay. Only a slot whose start the same caller left counts. The reply
  is the same to the last bit as a whole read when the request had its steps to itself; read alongside others, its
  sums differ anyway, as above.
- A callback (`Consumer`) runs on the model's batch thread, so one that blocks holds up every slot. The async and
  streaming methods hand pieces to a buffer instead.
- [Isolated](/docs/guides/isolation/), the worker process batches: `LlamaModel.isolated(gguf, -1, 4096, 4)`, or
  the slots constructor under `-Dfornax.isolation=process`. Its requests reach the worker together, and each still
  stops on its own. A callback runs on the calling thread there, as for a model without slots, so one that blocks
  holds up only its own request's pieces. A crash fails every request in flight.
- Not yet: images (a vision model loads without its mmproj).

## Try it

```sh
./gradlew chat --args='"Write a haiku about a fornax"'
./gradlew chat --args='"Hello"' -Pmodel=/path/to/another-model.gguf
```

The example streams the reply and prints the prompt and generated token counts and the speed. On the Radeon 8060S
with Vulkan, Qwen3 4B Instruct (Q4_K_M) streams about 60 tokens a second.
