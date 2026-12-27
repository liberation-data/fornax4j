---
title: Studio as a local model server
description: Use Fornax4j Studio, or fornax server without a window, as a local model server that OpenAI clients, Spring AI, LangChain4j, Embabel and curl can call, for chat, embeddings, rerank, speech, images, songs, video and OCR.
---

:::caution[Alpha]
Fornax4j is alpha. Please don't use it in production without talking to us first: [Liberation Data](https://liberation-data.com).
:::

Fornax4j Studio downloads open models and runs them on your GPU. With one setting, other programs on the same
computer can use those models too, through an HTTP API in OpenAI's shape. Anything that talks to OpenAI (the official
SDKs, Spring AI, LangChain4j, Embabel, a chat UI, `curl`) then works with local models when you change its base URL. You
pick, download and load the models in Studio's windows, and your apps call them. On a server, or in CI, `fornax server`
does the same [without a window](#without-studio-fornax-server).

This guide covers the everyday steps. The [OpenAI-compatible server](/docs/guides/openai-server/) reference has every
route, field and option.

## Turn it on

In Studio (0.4.1 or later), open **Settings → Other apps** and turn on **Let other apps use these models**. Studio reads the setting
when it starts, so quit Studio and open it again.

<img class="dark:sl-hidden" src="/guides/studio-other-apps-switch-light.webp" width="560" height="560" alt="Settings → Other apps in Fornax4j Studio 0.4.4: Let other apps use these models, turned on, saying From the next start: on" /> <!-- version-history -->
<img class="light:sl-hidden" src="/guides/studio-other-apps-switch-dark.webp" width="560" height="560" alt="Settings → Other apps in Fornax4j Studio 0.4.4: Let other apps use these models, turned on, saying From the next start: on" /> <!-- version-history -->

After the restart, Settings → Other apps shows two things:

- **The address**, normally `http://127.0.0.1:54154`, with **Copy address**. If another program has port 54154, Studio's server takes a free
  port and Settings shows that one. Look again after Studio restarts.
- **Copy key.** Other apps send this key as a bearer token, which is what an OpenAI client's `api_key` is. Studio
  makes the key and keeps it in the system keychain. **Copy key** puts it on the clipboard and never shows it. Where
  there's no keychain, Studio makes no key, says why, and its server takes only Studio's own requests.

<img class="dark:sl-hidden" src="/guides/studio-other-apps-running-light.webp" width="560" height="560" alt="After the restart, in Fornax4j Studio 0.4.4: the address Studio's server listens on, with Copy address and Copy key" /> <!-- version-history -->
<img class="light:sl-hidden" src="/guides/studio-other-apps-running-dark.webp" width="560" height="560" alt="After the restart, in Fornax4j Studio 0.4.4: the address Studio's server listens on, with Copy address and Copy key" /> <!-- version-history -->

The examples below read both from the environment:

```sh
export FORNAX_URL=http://127.0.0.1:54154
export FORNAX_KEY=...        # paste from Copy key
```

Studio's windows keep working as before. Video makes its clip on the server as a job, as an app's `POST /v1/videos`
does, and waits its turn behind theirs. The windows and your apps share the same loaded models, so a model that Chat
has loaded answers an app's request without loading again.

## Models: get, load, pin

- **Get a model** in Studio's **Models** window. It lists what Fornax4j can run, from chat models to speech,
  embedding and reranking models. Kinds that Studio has no window for are marked *For its other apps*.
- **Load** it there, or don't: a model also loads the first time a request names it. That first request waits for
  the load.
- **Pin** keeps it loaded. Without a pin, Studio unloads a model that has been idle for a while, or when it needs the
  memory for another one. **Memory** shows what's loaded and what it holds.

Apps can do the same over HTTP, and see what's there:

```sh
curl -s -H "Authorization: Bearer $FORNAX_KEY" $FORNAX_URL/v1/models | jq -r '.data[] | "\(.id)  \(.kind)  \(.state.status)"'
curl -s -X POST -H "Authorization: Bearer $FORNAX_KEY" $FORNAX_URL/v1/models/qwen3-4b/load
curl -s -X POST -H "Authorization: Bearer $FORNAX_KEY" $FORNAX_URL/v1/models/qwen3-4b/pin
```

A request names a model by its `id` in that list. That's an alias such as `qwen3-4b`, or any GGUF in your Hugging
Face cache as `org/name:file`. See [what `GET /v1/models` lists](/docs/guides/openai-server/#what-get-v1models-lists)
and [load, unload and pin](/docs/guides/openai-server/#load-unload-and-pin).

## Chat and embeddings from any OpenAI client

### curl

```sh
curl -s $FORNAX_URL/v1/chat/completions -H "Authorization: Bearer $FORNAX_KEY" -H "Content-Type: application/json" \
  -d '{"model": "qwen3-4b", "messages": [{"role": "user", "content": "Name three glazes for stoneware."}]}' \
  | jq -r '.choices[0].message.content'
```

Add `"stream": true` to get the reply token by token as server-sent events, as OpenAI sends them.

```sh
curl -s $FORNAX_URL/v1/embeddings -H "Authorization: Bearer $FORNAX_KEY" -H "Content-Type: application/json" \
  -d '{"model": "bge-m3", "input": ["kiln", "furnace"]}' | jq '.data[].embedding | length'
```

### The OpenAI Python SDK

```python
import os
from openai import OpenAI

client = OpenAI(base_url=os.environ["FORNAX_URL"] + "/v1", api_key=os.environ["FORNAX_KEY"])

reply = client.chat.completions.create(model="qwen3-4b",
                                       messages=[{"role": "user", "content": "Name three glazes for stoneware."}])
print(reply.choices[0].message.content)

for chunk in client.chat.completions.create(model="qwen3-4b", stream=True,
                                            messages=[{"role": "user", "content": "Count to five."}]):
    print(chunk.choices[0].delta.content or "", end="", flush=True)
print()

vectors = client.embeddings.create(model="bge-m3", input=["kiln", "furnace"])
print(len(vectors.data[0].embedding))
```

The JavaScript SDK takes the same `baseURL` and `apiKey`.

### Spring AI

With Spring AI's OpenAI starter (2.x), the base URL ends in `/v1`, as with the SDKs:

```properties
spring.ai.openai.base-url=${FORNAX_URL}/v1
spring.ai.openai.api-key=${FORNAX_KEY}
spring.ai.openai.chat.options.model=qwen3-4b
spring.ai.openai.embedding.options.model=bge-m3
```

### LangChain4j

<!-- snippet: LocalModelServer#langchain4j -->
```java
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiEmbeddingModel;

var chat = OpenAiChatModel.builder()
        .baseUrl(System.getenv("FORNAX_URL") + "/v1")
        .apiKey(System.getenv("FORNAX_KEY"))
        .modelName("qwen3-4b")
        .build();
System.out.println(chat.chat("Name three glazes for stoneware."));

var embeddings = OpenAiEmbeddingModel.builder()
        .baseUrl(System.getenv("FORNAX_URL") + "/v1")
        .apiKey(System.getenv("FORNAX_KEY"))
        .modelName("bge-m3")
        .build();
System.out.println(embeddings.embed("kiln").content().dimension());
```

### Embabel

Embabel's OpenAI-compatible provider (the `embabel-agent-starter-openai-custom` starter) reads its server and models
from the environment. Its base URL ends in `/v1` too:

```sh
export OPENAI_CUSTOM_BASE_URL=$FORNAX_URL/v1
export OPENAI_CUSTOM_API_KEY=$FORNAX_KEY
export OPENAI_CUSTOM_MODELS=qwen3-4b
```

Then name `qwen3-4b` as an LLM in your agent's options, or make it the default
(`embabel.models.default-llm=qwen3-4b`).

## The other kinds of model

Beyond chat and embeddings, the same server runs the other kinds of model that Fornax4j has. OpenAI clients reach
the routes in OpenAI's shape (speech, transcription, images). For the rest, use plain HTTP:

| Kind | Route | A model to try |
|---|---|---|
| Rerank | `POST /v1/rerank` | `qwen3-reranker-0.6b` |
| Speech to text | `POST /v1/audio/transcriptions` | `whisper-large-v3-turbo`, `qwen3-asr-0.6b` |
| Text to speech | `POST /v1/audio/speech` | `kokoro` |
| Image | `POST /v1/images/generations` | `z-image-turbo`, `flux2-klein` |
| Song | `POST /v1/audio/songs` | `ace-step` |
| Video | `POST /v1/videos` (a job) | `ltx-2.5-distilled` |
| OCR and vision | `POST /v1/chat/completions` with an image | `glm-ocr`, `qwen3-vl-4b` |

One example of each, with the same `FORNAX_URL` and `FORNAX_KEY`:

```sh
auth="Authorization: Bearer $FORNAX_KEY"

# Rerank: which document answers the query, best first
curl -s $FORNAX_URL/v1/rerank -H "$auth" -H "Content-Type: application/json" -d '{"model": "qwen3-reranker-0.6b",
  "query": "How hot does a kiln get?",
  "documents": ["Nashville is the capital of Tennessee.", "A pottery kiln fires stoneware at around 1250 C."]}'

# Speech to text, from a WAV
curl -s $FORNAX_URL/v1/audio/transcriptions -H "$auth" -F model=whisper-large-v3-turbo -F file=@talk.wav

# Text to speech, to a WAV
curl -s $FORNAX_URL/v1/audio/speech -H "$auth" -H "Content-Type: application/json" -o hello.wav \
  -d '{"model": "kokoro", "input": "Hello from Fornax4j.", "voice": "af_heart", "response_format": "wav"}'

# An image, as a base64 PNG
curl -s $FORNAX_URL/v1/images/generations -H "$auth" -H "Content-Type: application/json" \
  -d '{"model": "z-image-turbo", "prompt": "a brick kiln at dusk", "size": "512x512", "seed": 7}' \
  | jq -r '.data[0].b64_json' | base64 -d > kiln.png

# A song, as a base64 WAV
curl -s $FORNAX_URL/v1/audio/songs -H "$auth" -H "Content-Type: application/json" \
  -d '{"model": "ace-step", "prompt": "upbeat acoustic folk, guitar and fiddle", "duration": 30, "seed": 42}' \
  | jq -r '.audio' | base64 -d > song.wav

# A video: ask, poll until "status" is "completed", then fetch the mp4
id=$(curl -s $FORNAX_URL/v1/videos -H "$auth" -H "Content-Type: application/json" \
  -d '{"model": "ltx-2.5-distilled", "prompt": "a potter at a wheel, clay rising, warm light", "seed": 42}' | jq -r .id)
curl -s -H "$auth" $FORNAX_URL/v1/videos/$id | jq -r .status
curl -s -H "$auth" -o clip.mp4 $FORNAX_URL/v1/videos/$id/content

# OCR: a page's text, by a vision model
curl -s $FORNAX_URL/v1/chat/completions -H "$auth" -H "Content-Type: application/json" -d "{\"model\": \"glm-ocr\",
  \"messages\": [{\"role\": \"user\", \"content\": [{\"type\": \"text\", \"text\": \"Text Recognition:\"},
  {\"type\": \"image_url\", \"image_url\": {\"url\": \"data:image/png;base64,$(base64 -w0 page.png)\"}}]}]}" \
  | jq -r '.choices[0].message.content'
```

Each has more options than these: see [Endpoints](/docs/guides/openai-server/#endpoints) in the reference.

Studio's server doesn't run detection yet (`/v1/detections`, with Grounding DINO or Florence-2), nor other models
that run on ONNX Runtime: Studio's package doesn't include ONNX Runtime. `fornax server` runs them.

## Without Studio: `fornax server`

`fornax server` is the same server with no window, for a server, a container or CI. Studio's
**Install fornax command…** (in the Fornax4j Studio menu) puts `fornax` on your `PATH`, or run it with JBang (`jbang fornax@fornax4j server`).

```sh
fornax pull qwen3-4b
fornax server -m qwen3-4b -m bge-m3
```

`-m` loads a model at start; any other model in the cache loads when a request first names it. It listens on
`http://127.0.0.1:54154`. With no key set, it takes requests without one, so drop the `Authorization` header from the
examples above, or give it keys: [API keys](/docs/guides/openai-server/#api-keys) covers `fornax server keys add`.
The [options](/docs/guides/openai-server/#options) cover the memory budget, context size, how many requests run at
once, and running it as a child process of your app.

## What listens where

| | Address | Who may call it |
|---|---|---|
| Studio's server, with the setting on | `127.0.0.1:54154`, or the free port Settings shows | programs on this computer, with Studio's key |
| `fornax server` | `127.0.0.1:54154`, unless `--host` or `--port` say otherwise | programs on this computer; with `--api-key` or `--keys`, only those that send a key |
| Studio's own backend | `127.0.0.1:5191` | Studio's window only |

Studio's server, and `fornax server` without `--host`, listen on 127.0.0.1 alone, so other machines can't reach them. They also refuse web pages open in your
browser, which can send requests to 127.0.0.1 too, unless you allow a page's origin. [Who may call
it](/docs/guides/openai-server/#who-may-call-it) says how, and what `--cors` changes.

Studio's server stays on this computer. To serve models to other machines, run `fornax server` with keys and
`--host`, as [Who may call it](/docs/guides/openai-server/#who-may-call-it) and [API
keys](/docs/guides/openai-server/#api-keys) describe.

## Advanced: `FORNAX_STUDIO_ENGINE`

The setting has an environment variable that wins over it, for a launcher script or a test:
`FORNAX_STUDIO_ENGINE=server` turns Studio's server on, and `FORNAX_STUDIO_ENGINE=studio` turns it off, whatever
Settings says. While it's set, Settings shows the switch greyed out and says why. With `FORNAX_SERVER` set, Studio
runs its models on that server instead and has none of its own to share.

`FORNAX_STUDIO_ENGINE=shared` runs Studio's models on the
[shared server](/docs/guides/fornax-api/#join-the-shared-server), the one `fornax server --detach` starts for every app of yours on this computer. Studio's backend finds it, or starts it
when none runs, and it goes on running after Studio quits. Studio uses the installed `fornax` when there is one, and its
own launcher when there isn't, named by `FORNAX_STUDIO_SERVER_COMMAND` (a full path). If the installed one is too old
for this Studio, Studio uses its own instead and logs one line saying which one it passed over and why. If the server
restarts, Studio joins it again through fornax-api, by the same rule as
[any app on it](/docs/guides/fornax-api/#join-the-shared-server). A request the old token was refused for, or one that
never reached a server, is sent again, once. A request lost after it was sent, such as a load or a chat cut off when
the server stopped, fails with "can't reach the server" and is never sent again, so nothing runs twice. Studio's log
has one line for each server it joins again, and its status shows the new one. A request that has to start the
server again waits for the start as well, up to 30 seconds more, rather than fail while the server comes up. If no
server can be joined when Studio starts, Studio starts anyway and says why in its status, and each request tries to
join again first.
The setting for this is on its way to Settings.

With the shared server:

- **Video** runs on the shared server, as a job there (`POST /v1/videos`), like any app's. Models lists the server's
  video models, loads and pins them there, and gets them there. The Video window shows the clip's progress as before,
  and says when it waits behind other clips. Closing the window, or stopping the clip, deletes the job, which stops
  the server's work. A video fine-tune kept on this computer isn't listed unless the server has it. The server makes
  each set's clip by its own recipe, so it refuses a one-pass clip from the distilled set. The same goes for a server
  named in Settings or by `FORNAX_SERVER`. A server needs ffmpeg to make a clip: where it has none, Studio shows video
  as off there and says "This server can't make videos: it has no ffmpeg", and loads no video model on it. Install
  ffmpeg where the server runs.
- **Plugins** stay with Studio's own server. `FORNAX_STUDIO_PLUGINS`, `FORNAX_STUDIO_VOICE_PLUGIN` and
  `FORNAX_STUDIO_CORS_ORIGINS` aren't given to the shared server, and Studio's log says so when they're set.
- **Hugging Face token.** Studio doesn't send the shared server its token. The server reads `HF_TOKEN`, then the file
  `hf auth login` writes, when it starts, as any Hugging Face tool on this computer does.
