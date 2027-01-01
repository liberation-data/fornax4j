---
title: "Vision: images in, text or JSON out"
description: Send images to a vision language model from Java - Qwen3-VL, PaddleOCR-VL, MedGemma - ask about them, or extract their contents to JSON that follows a schema.
---

A vision language model is a language model with a vision encoder in front. In GGUF form it comes as two files: the
language model, and an **mmproj** that holds the vision encoder and its projector. Load both into a `LlamaModel` and
user messages can carry images. It runs through llama.cpp's `mtmd` library, the way `llama-mtmd-cli` and
`llama-server --mmproj` run these models.

Everything on the [Language models](/docs/guides/language-models/) page still applies: options, streaming,
`cancel()`, `chatJson`, JSON schemas and tool calls all work with images.

To find things in an image and measure them (a box round each roof or pool, its exact outline, its area in square
metres), use an object detector and a segmentation model instead: see
[Detection and segmentation](/docs/guides/detection/), with Grounding DINO and SAM 2.1.

## Ask about an image

```sh
fornax pull qwen3-vl-4b     # the model and its mmproj, by the name in Fornax4j's catalogue
```

<!-- snippet: Vision#chat -->
```java
import org.fornax4j.llama.LlamaModel;
import org.fornax4j.llama.LlamaModel.Image;
import org.fornax4j.llama.LlamaModel.Message;
import org.fornax4j.llama.LlamaModel.Options;

import java.nio.file.Path;
import java.util.List;

try (var vlm = new LlamaModel(LlamaModel.Weights.QWEN3_VL_4B)) {        // the GGUF and its mmproj, 8192 tokens of context
    var question = Message.user("What is in this picture?", Image.read(Path.of("photo.jpg")));
    vlm.chat(List.of(question), Options.DEFAULT.withTemperature(0).withMaxTokens(512), System.out::print);
}
```

`Message.user(text, images...)` puts the images before the text. An image counts against the context like text does:
a 1000×1300 invoice is about 1,200 Qwen3-VL tokens. With images, `chat` formats the conversation with the model's own
(Jinja) chat template, as `chatJson` does, and `Result.promptTokens()` includes the image's tokens.

`supportsVision()` tells you whether a loaded model takes images. An mmproj can hold an audio encoder instead, or as
well (Gemma 4 E4B's has both): `supportsAudio()` says so, and `Message.user(text, audio...)` sends `Audio` the same way
([Speech to text](/docs/guides/speech-to-text/#qwen3-asr-through-llamacpp)).

### Images

`Image` is packed RGB, three bytes a pixel; alpha is dropped. There's no need to resize: the model's mmproj scales
each image to what its encoder takes.

<!-- snippet: Vision#images -->
```java
import java.awt.image.BufferedImage;

Image a = Image.read(Path.of("scan.png"));          // a file ImageIO can read: PNG, JPEG, BMP, GIF, ...
Image b = Image.decode(bytes);                      // encoded bytes, from an upload say
Image c = Image.of(bufferedImage);                  // any Java2D image
```

<a id="the-models-fornax-knows-by-name"></a>

## The models Fornax4j knows by name

`LlamaModel.Weights` names the models Fornax4j has been tried with. `new LlamaModel(Weights)` loads the model and, for a
vision model, its mmproj, from the Hugging Face cache. If they're missing it fails with the command that fetches
them, `fornax pull <name>` for a catalogue model or else `hf download`, which `downloadCommand()` also gives you.

| `Weights` | What it's for | Licence |
|---|---|---|
| `QWEN3_VL_4B` | questions about images, documents and charts; grounding (boxes on a 0 to 1000 grid) | Apache-2.0 |
| `PADDLEOCR_VL` | PaddleOCR-VL 1.6 (0.9B): reading documents. It takes task prompts, not questions (below) | Apache-2.0 |
| `GLM_OCR` | GLM-OCR (0.9B): reading documents, with task prompts: `Text Recognition:`, `Table Recognition:`, `Formula Recognition:` | MIT |
| `LIGHTONOCR_2_1B` | LightOnOCR-2 1B: a document page to markdown, tables as HTML | Apache-2.0 |
| `QWEN3_5_4B`, `QWEN3_5_9B` | Qwen3.5 4B and 9B: images and chat; [ask them with thinking off](#what-the-models-are-good-at) | Apache-2.0 |
| `GEMMA4_E4B` | Gemma 4 E4B: images, audio and chat, for 16 GB machines (about 10 GB); [it hears audio](/docs/guides/speech-to-text/#gemma-4-e4b-chat-about-a-recording) | Apache-2.0 |
| `GEMMA4_26B` | Gemma 4 26B-A4B: images and chat, for 32 GB machines (about 22 GB) | Apache-2.0 |
| `QWEN3_8_27B` | Qwen3.8 27B: images and chat, dense, for 32 GB machines (about 20 GB); reasons before it answers | Apache-2.0 |
| `INKLING_2_MINI` | Inkling-2-Mini 26B: images and chat, a 1M-token context (about 32 GB) | Apache-2.0 |
| `QWEN4_35B` | Qwen4 35B-A3B: images and chat, a mixture of experts (about 3B active), a 1M-token context, for 64 GB machines (about 33 GB, in three files); reasons before it answers | Apache-2.0 |
| `MEDGEMMA_4B` | MedGemma 1.5 4B: medical images and text. Using it to diagnose or treat patients may need a health regulator's authorization | Health AI Developer Foundations terms |
| `OCRIA_1` | OCRia-1 4B: a document page to markdown, tables as HTML; [run it with thinking off](#ocria-1) | OCRia-1 license, not open source: [read it first](#ocria-1) |
| `QWEN3_4B` | Qwen3 4B Instruct: text only | Apache-2.0 |
| `QWEN3_EMBEDDING_0_6B`, `EMBEDDINGGEMMA_2`, `QWEN3_RERANKER_0_6B`, `QWEN3_RERANKER_4B` | embeddings and reranking, loaded with `Mode.EMBED` or `Mode.RERANK`; see [Embeddings and reranking](/docs/guides/embeddings/) | Apache-2.0 |
| `BGE_M3` | multilingual embeddings, loaded with `Mode.EMBED`; see [bge-m3](/docs/guides/embeddings/#bge-m3) | MIT |
| `ALL_MINILM_L6_V2`, `BGE_SMALL_EN_V1_5` | small English embeddings, loaded with `Mode.EMBED`; see [MiniLM and BGE small](/docs/guides/embeddings/#minilm-and-bge-small) | Apache-2.0, MIT |
| `NOMIC_EMBED_TEXT_V1_5` | English embeddings, loaded with `Mode.EMBED`; see [nomic-embed-text](/docs/guides/embeddings/#nomic-embed-text) | Apache-2.0 |
| `QWEN3_ASR_0_6B`, `QWEN3_ASR_1_7B` | speech recognition: their mmproj is an audio encoder, so they take `Audio`, not images; see [Speech to text](/docs/guides/speech-to-text/#qwen3-asr-through-llamacpp) | Apache-2.0 |
| `LFM3_AUDIO` | LFM3-Audio 2B speech recognition, asked with its own prompt (`recogniser()`); see [Speech to text](/docs/guides/speech-to-text/#lfm3-audio-through-llamacpp) | LFM Open License v1.0, not open source |

Any other vision GGUF llama.cpp runs works too:

<!-- snippet: Vision#load -->
```java
try (var vlm = new LlamaModel("/models/model.gguf", "/models/mmproj.gguf")) {   // or (gguf, mmproj, gpuLayers, contextSize)
    // ...
}
```

The vision encoder runs on the GPU unless `gpuLayers` is 0.

## Extract to JSON

`extract` asks for a reply that follows a JSON Schema, and returns the JSON text. llama.cpp turns the schema into a
grammar, so the reply can only be JSON of that shape. A thinking model's reasoning is left out.

<!-- snippet: Vision#extract -->
```java
String schema = """
        {"type": "object",
         "properties": {
           "vendor": {"type": "string"},
           "invoice_number": {"type": "string"},
           "date": {"type": "string", "description": "YYYY-MM-DD"},
           "total": {"type": "number"}},
         "required": ["vendor", "invoice_number", "date", "total"]}""";

try (var vlm = new LlamaModel(LlamaModel.Weights.QWEN3_VL_4B)) {
    String json = vlm.extract(
            List.of(Message.user("Extract this invoice's fields.", Image.read(Path.of("invoice.png")))),
            schema, Options.DEFAULT.withTemperature(0).withMaxTokens(1024));

    Object invoice = org.fornax4j.llama.Json.parse(json);
    System.out.println(org.fornax4j.llama.Json.get(invoice, "total"));
}
```

If the reply runs out of tokens before the JSON is complete, `extract` throws an `IllegalStateException`; raise
`maxTokens`. Use any JSON library to read the result, or the small `Json` helper that comes with `fornax-llama`:
`Json.parse` gives maps, lists, strings, numbers, booleans and nulls, and `Json.get(doc, "a", "b", 0)` follows a
path.

On the Radeon 8060S with Vulkan, Qwen3-VL 4B read a synthetic 1000×1300 invoice to schema-checked JSON (vendor,
number, date, four line items, subtotal, tax and total, all correct) in about 6 seconds.

## Images in `chatJson`

In a `chatJson` request, an image part `{"type": "image", "index": i}` stands for the `i`-th image in the list you
pass. OpenAI's `image_url` parts with a base64 `data:` URI work too.

<!-- snippet: Vision#chat-json -->
```java
String reply = vlm.chatJson("""
        {"messages": [{"role": "user", "content": [
             {"type": "image", "index": 0},
             {"type": "text", "text": "Read this invoice."}]}],
         "json_schema": {"type": "object", "properties": {"total": {"type": "number"}}, "required": ["total"]},
         "temperature": 0}""",
        List.of(Image.read(Path.of("invoice.png"))), null);
```

Tool definitions work here as they do without images.

## OCRia-1

:::caution[Not open source]
OCRia-1's weights come under LlamaIndex's OCRia-1 license, a modified OpenRAIL-M. If your organisation had more than
US$2M revenue last year, or has raised more than US$2M, you may use it only for personal use or research. No one may
use it in a service that does OCR or document extraction in competition with LlamaParse or LlamaCloud. Read the
[license](https://huggingface.co/llamaindex/OCRia-1-GGUF/blob/main/LICENSE) before you use the model or what it makes.
:::

LlamaIndex's OCRia-1 (4B, built on Qwen3.5) reads a document page to markdown, with tables as HTML. Run it as its
model card says: its own system prompt, the page image with no text, thinking off and greedy. Fetch the weights by
their catalogue name, and the prompt, which the catalogue doesn't hold, from the same repo:

```sh
fornax pull ocria-1
hf download llamaindex/OCRia-1-GGUF prompt.txt      # not in the catalogue: the model's system prompt
```

Turn thinking off with `Options.withThinking(false)`: with it on, the model writes the page inside its think block
and then again after it, so the reply takes twice as long and can run out of tokens. `fornax see ocria-1` and Fornax4j
Studio's Inspect window turn it off for you.

<!-- snippet: Vision#ocria -->
```java
try (var ocr = new LlamaModel(LlamaModel.Weights.OCRIA_1)) {
    var page = List.of(Message.system(java.nio.file.Files.readString(Path.of("prompt.txt"))),   // from the model's repo
                       Message.user("", Image.read(Path.of("page.png"))));                     // the page, no text
    String markdown = ocr.chat(page, Options.DEFAULT.withTemperature(0).withMaxTokens(4096).withThinking(false)).text();
}
```

On the Radeon 8060S with Vulkan, it read the synthetic 1000×1300 invoice exactly, line items as an HTML table, in
about 17 s (2,347 prompt tokens with the system prompt and the image, 518 generated). On an M2 Max with Metal the
transcript was the same, word for word, in about 15 s. Its model card asks for a
32k context for large pages. `new LlamaModel(Weights)` gives 8192 tokens, so for those use
`new LlamaModel(LlamaModel.Weights.OCRIA_1, -1, 32768)`.

## Raw completion with images

`complete(prompt, images, options, onPiece)` takes a prompt you have formatted yourself. Put
`LlamaModel.mediaMarker()` in it once per image, in order, where the model's image tokens go.

## What the models are good at

From trying them on synthetic documents and parts:

- **PaddleOCR-VL takes task prompts, not instructions.** Ask it `OCR:`, `Table Recognition:`, `Formula Recognition:`,
  `Chart Recognition:`, `Seal Recognition:` or `Spotting:`, and use it greedy (temperature 0). It ignores a request to
  fill a schema: a grammar-constrained reply comes back as well-formed JSON with the wrong values. So read the text
  with PaddleOCR-VL, then extract with a text model. Its OCR of the same invoice took about 1.5 s, at about 200
  tokens a second.
- **Qwen3-VL 4B grounds what is there, not what is missing.** Asked for defects on a tray of parts, it boxed a dented
  part accurately, but never found an empty slot, with or without a schema. Its boxes are on a 0 to 1000 grid over
  the image.
- **MedGemma** (Gemma 3's vision) gives each image 256 tokens. It read the invoice to JSON correctly in about 6 s.
  Asked greedy for free text, a chest X-ray review, it can end with a list of "Cannot assess for ..." lines that
  repeats until `maxTokens` runs out, or stop after about 170 tokens, depending on the GPU's rounding. A light frequency
  penalty (0.3) ends it on every backend tried, so that is MedGemma's default for free text, in-process through
  fornax-api, on the server, in `fornax see` and in Studio's Inspect window, unless the request sets its own (0 turns it
  off); a request with a JSON schema is asked without it, as a count penalty could shift the keys and digits the schema
  forces (see [A model's own defaults](/docs/guides/fornax-api/#a-models-own-defaults)). A `LlamaModel` you load
  yourself, as here, is asked as you give it: `Options.withFrequencyPenalty(0.3)` for free text.
- **Qwen3.5 needs thinking off.** Qwen3.5 4B read the invoice to JSON correctly in about 8 s (9B in 12 s), as
  Qwen3-VL 4B did in about 7 s. With thinking on it can reason until `maxTokens` runs out,
  so ask it with `withThinking(false)`; `fornax see` and Studio's Inspect window do that for it.
- **Gemma 4 26B and Inkling-2-Mini** read the invoice to JSON correctly too, in about 9 s and 40 s; Inkling reasons
  before every answer.
- **Images are quick to read.** The 1000×1300 invoice was read (encoded and prefilled) in about 1.6 s by Qwen3-VL;
  a 720×480 picture in about 0.4 s.

## Try it

```sh
fornax pull qwen3-vl-4b
./gradlew see --args='photo.jpg "What is in this picture?"'           # -Pmodel=qwen3-vl-4b|paddleocr-vl|medgemma-4b|qwen3.5-4b
./gradlew see --args='form.png "Fill in the fields."' -Pschema=schema.json
./gradlew invoice     # draws a made-up invoice and reads it into JSON; -Pmodel=paddleocr-vl reads it with OCR first
./gradlew defects     # a tray of parts with a dented one: Qwen3-VL boxes the defects (out/defects-found.png)
```
