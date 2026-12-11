---
title: "ONNX models"
description: Run ONNX models from Java with fornax-onnx, through ONNX Runtime on the CPU, with no JNI. Open pinned model files in process or in an isolation worker, see what the model scan refuses, and embed text with all-MiniLM-L6-v2 and a WordPiece tokenizer in plain Java.
---

Fornax4j's `fornax-onnx` module runs [ONNX](https://onnx.ai/) models through [ONNX Runtime](https://onnxruntime.ai/)
1.29, in your JVM through FFM: no JNI, and no Microsoft library on the class path. You give it model files pinned by
their sha256, and tensors in; you get tensors out. Some models already have Java around them,
[Grounding DINO tiny, SAM 2.1 tiny and small, and Florence-2 base](/docs/guides/detection/); this page is about the
layer under them, for any other ONNX model you want to run.

ONNX Runtime runs these models on the CPU for now. The rest of Fornax4j runs on the GPU; `fornax-onnx` doesn't use
the GPU natives at all.

## Set up

Add `fornax-onnx`, and ONNX Runtime's natives jar for your machine. The jars, `fornax-onnxruntime-<os>-<arch>`, are
for `linux-x86_64`, `linux-aarch64` and `macos-aarch64`, and hold ONNX Runtime 1.29.0 built from its release commit
without telemetry. One jar serves every GPU backend, so it is found whatever `fornax.backend` says, and you don't
need `fornax-natives` for it.

With Gradle, name the jar for the machine that builds (`linux-aarch64` on Linux on ARM):

```kotlin
val onnxRuntime =
    if (System.getProperty("os.name").startsWith("Mac")) "macos-aarch64" else "linux-x86_64"

dependencies {
    implementation(platform("org.fornax4j:fornax-bom:0.3.14"))
    implementation("org.fornax4j:fornax-onnx")
    runtimeOnly("org.fornax4j:fornax-onnxruntime-$onnxRuntime")
}
```

With Maven, add `fornax-onnxruntime`, a POM whose profiles pick the jar for the machine, as `fornax-natives` does:

```xml
<dependency>
    <groupId>org.fornax4j</groupId>
    <artifactId>fornax-onnx</artifactId>
</dependency>
<dependency>
    <groupId>org.fornax4j</groupId>
    <artifactId>fornax-onnxruntime</artifactId>
    <type>pom</type>
    <scope>runtime</scope>
</dependency>
```

Both take their versions from `fornax-bom`, imported as [Maven and Gradle](/docs/maven-and-gradle/) shows. Run with
`--enable-native-access=ALL-UNNAMED`, as for any Fornax4j app.

**Another ONNX Runtime library.** `-Dfornax.onnxruntime.lib` names an exact file, and wins over a natives jar; so does
a directory in `-Dfornax.library.path` or `FORNAX_LIBRARY_PATH` that holds it. Both take full paths. On Windows
there's no natives jar yet, so this is the way: point it at Microsoft's `onnxruntime.dll` (in its Maven Central jar,
`com.microsoft.onnxruntime:onnxruntime:1.29.0`, under `ai/onnxruntime/native/win-x64/`). Windows isn't tested yet
([#291](https://github.com/liberation-data/fornax4j/issues/291)). A library older than 1.29 is refused, and a process
loads one ONNX Runtime library only.

## Open a model

An `OnnxModel` is opened from an `OnnxModel.Source`: the model file, and the files it keeps tensor data in, each an
`OnnxModel.Pinned`, a path and its sha256 in lower-case hex. Most models are one file. A big one keeps its weights in
**sibling files** beside it, as SAM 2.1's image encoder does:

<!-- snippet: OnnxGuide#open -->
```java
import org.liberationdata.fornax.HfCache;
import org.liberationdata.fornax.onnx.OnnxModel;
import org.liberationdata.fornax.onnx.OrtSession;
import org.liberationdata.fornax.onnx.TensorSpec;

import java.util.List;

String repo = "onnx-community/sam2.1-hiera-tiny-ONNX";          // SAM 2.1 tiny's image encoder
var source = new OnnxModel.Source(
        new OnnxModel.Pinned(HfCache.require(repo, "onnx/vision_encoder.onnx"),
                "4f30aacd3aaefbca81a0b7fe4c1fc96345570ea0a6f80ced599493d1b3be2e8c"),
        List.of(new OnnxModel.Pinned(HfCache.require(repo, "onnx/vision_encoder.onnx_data"),   // its weights
                "e83df9866a5afe68ea7f0f721f18f65137fc3acbf0da1c74e946d363e09c69cc")));

try (var encoder = OnnxModel.open(source, OrtSession.Options.defaults())) {
    for (TensorSpec in : encoder.inputs()) {
        System.out.println(in.name() + " " + in.type() + " " + in.shape());   // "pixel_values", FLOAT32, its dimensions
    }
}
```

`HfCache.require` finds a file in the Hugging Face cache, or fails with the command that fetches it: `fornax pull <name>`
for a catalogue model, else `hf download`.
Opening a model never downloads anything.

What `open` does, in order:

1. **Checks each file against its pin.** The file is read into native memory a chunk at a time and hashed as it goes,
   so what was checked is what ONNX Runtime is given. A file that doesn't match fails with `ModelRefused`. The model
   is never on the Java heap: a model bigger than the heap opens.
2. **Scans the model** ([below](#what-the-scan-refuses)) before any native code parses it.
3. **Loads it in ONNX Runtime** from those bytes, never from a path. A sibling's bytes are handed over under its
   file name, so the model can reach only the files you pinned.

`OrtSession.Options.defaults()` leaves ONNX Runtime its own number of threads; `new OrtSession.Options(4)` gives it
four. Each model opened takes its own threads, so give them fewer to share the machine with other work.
`withInitializers` replaces initializers of the model by name (ONNX Runtime's `AddInitializer`), for an export with a
wrong constant baked in: Florence-2's vision encoder, for one, was traced at 224 pixels and needs the scales for 768.
ONNX Runtime ignores a name the model doesn't have, so check the outputs, not the names.

The model's `inputs()` and `outputs()` are `TensorSpec`s: a name, an `ElementType` (`FLOAT32`, `UINT8`, `INT8`,
`INT32`, `INT64`, `BOOL`, `FLOAT16`, or null for one Fornax4j doesn't use) and each dimension, a `TensorSpec.Dim.Fixed`
size or a `TensorSpec.Dim.Named` one chosen at run time. `expectedBytes()` is the files' size, the memory the model will take
besides ONNX Runtime's working memory. Before it loads, a memory check warns (in the log, or to the `notice` you pass)
if the model may not fit.

### Running it

`run` takes the inputs by name and gives every output by name, as `Tensor`s:

- `Tensor.ofFloats(arena, values, shape...)` and `Tensor.ofLongs(arena, values, shape...)` copy Java arrays into native
  memory; `Tensor.of(arena, type, shape...)` is a zeroed tensor to fill; `Tensor.wrap(segment, type, shape...)` wraps
  memory you have.
- The outputs are copied into the `Arena` you pass, so they live as long as it does, and nothing of ONNX Runtime's
  outlives the run. `floats()` and `longs()` copy them out to arrays.
- Runs on one model are one at a time; `run` is synchronized.

The [embeddings example](#embeddings-with-wordpiece) below runs a model end to end.

## In process or in a worker

ONNX files are parsed by native code that has had its share of bugs. In process, a crash in it ends your JVM. In an
[isolation worker](/docs/guides/isolation/), a child JVM, it ends only the worker.

`OnnxModel.open(source, options)` opens where `-Dfornax.isolation` (or `FORNAX_ISOLATION`) says: `inprocess`, the
default, or `process`. To choose in code, pass an `Isolation`:

<!-- snippet: OnnxGuide#isolated -->
```java
import org.liberationdata.fornax.Isolation;
import org.liberationdata.fornax.WorkerCrashedException;
import org.liberationdata.fornax.onnx.SessionBroken;

try (var model = OnnxModel.open(source, OrtSession.Options.defaults(), Isolation.PROCESS,
        notice -> System.err.println(notice));             // the memory check's warning, if it may not fit
     var arena = Arena.ofConfined()) {
    Map<String, Tensor> out = model.run(inputs, arena);     // tensors cross as bytes; the session lives there
} catch (SessionBroken e) {
    // the run left ONNX Runtime's state unknown; in a worker, the next run opens the model again
} catch (WorkerCrashedException e) {
    // ONNX Runtime crashed the worker, not this JVM; the next run starts a new one
}
```

The model's methods are the same either way, and `isolated()` says which you have. Nothing native crosses: tensors go
over as their type, shape and bytes, and the worker checks the pins and scans the model itself, as in process. Each
model opened this way gets a worker of its own. The worker has your class path and every `-Dfornax.*` property, so it
loads the same ONNX Runtime library.

`GroundingDino.open` and `Sam2.open` open their files with `OnnxModel.open` too, so `-Dfornax.isolation=process` puts
them in workers as well (SAM 2.1's encoder and decoder are two models, so two workers).

Choose a worker for models from outside Fornax4j's catalogue, and for servers, where one bad request shouldn't end
everything else. The [isolation guide](/docs/guides/isolation/) has what a worker costs.

### When a run fails

- `RuntimeFailure`: ONNX Runtime refused this run (a missing input, a wrong type), and the model can run again.
  `code()` is ONNX Runtime's error code, or -1 when it came from a worker.
- `SessionBroken`: the failure may have left ONNX Runtime's state unknown (an engine error, a runtime exception), so
  the session refuses every later run. The run that breaks it has the `RuntimeFailure` as its cause. In process,
  close the model and open it again; in a worker, the next run does that for you.

A `RuntimeFailure`'s message is ONNX Runtime's own text, which can quote names from the model: keep it to your logs
rather than an error reply.

## What the scan refuses

`OnnxScan` reads the model's bytes just far enough to decide whether ONNX Runtime may load them, before ONNX Runtime
parses anything. `open` runs it with `OnnxScan.Policy.standard()`, plus the siblings you pinned and their sizes. It
refuses:

- **Tensor data outside the file**, unless its location is a plain file name (no directory, no leading dot) of a
  sibling you pinned, with its offset and length inside that file.
- **Operators from other domains** than ONNX's and ONNX Runtime's own (`""`, `ai.onnx`, `ai.onnx.ml` and
  `com.microsoft`, whose contrib operators quantised exports use), except a domain the model's own functions define.
- **Training information.** Fornax4j only runs models.
- **An IR version newer than 14**, the newest the scan was written for.
- **Malformed bytes**: a length past the end of its message, a string that isn't UTF-8 or is over 4 KB, a single
  tensor field given twice, and the like.
- **More than the policy allows**: subgraphs nested more than 16 deep, or over a million fields in all.
- **A model file over 2 GB**, protobuf's limit (checked by `open`): a model that big keeps its weights in sibling
  files.

A refusal is a `ModelRefused`, whose message is fixed words, never text taken from the file, so a hostile file can't
write into your logs or replies through it. You can run the scan yourself, to see what a file uses before you pin it:

<!-- snippet: OnnxGuide#scan -->
```java
import org.liberationdata.fornax.onnx.ModelRefused;
import org.liberationdata.fornax.onnx.OnnxScan;

import java.nio.ByteBuffer;
import java.nio.file.Files;

try {
    OnnxScan.Report report = OnnxScan.scan(ByteBuffer.wrap(Files.readAllBytes(file)), OnnxScan.Policy.standard());
    System.out.println(report.opsets() + " " + report.opTypes().keySet());   // opset versions, operator domains
} catch (ModelRefused e) {
    System.out.println("refused: " + e.getMessage());     // fixed words, never text from the file
}
```

The `Report` gives the IR version, each domain's opset, the operator types used in each domain, every tensor kept in
a sibling file, and the deepest subgraph. `Policy.standard().withSiblings(Map.of("model.onnx_data", size))` allows a
sibling, as `open` does.

## Embeddings with WordPiece

`WordPiece` is BERT's uncased WordPiece tokenizer in plain Java, with no native library. With it, an ONNX
sentence-embedding model runs from Java alone. This example uses sentence-transformers' all-MiniLM-L6-v2 (its licence
is on its model card), which gives 384-float vectors. It isn't in Fornax4j's catalogue, so fetch its ONNX export and
tokenizer at the commit the example pins (about 90 MB):

```sh
hf download sentence-transformers/all-MiniLM-L6-v2 onnx/model.onnx tokenizer.json --revision 1110a243fdf4706b3f48f1d95db1a4f5529b4d41
```

<!-- snippet: OnnxGuide#embed -->
```java
import org.liberationdata.fornax.Vectors;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.onnx.Tensor;
import org.liberationdata.fornax.onnx.WordPiece;

import java.lang.foreign.Arena;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

String repo = "sentence-transformers/all-MiniLM-L6-v2", commit = "1110a243fdf4706b3f48f1d95db1a4f5529b4d41";
Path modelFile = HfCache.require(new ModelSet.Source(repo, "onnx/model.onnx", commit));
Path tokenizerFile = HfCache.require(new ModelSet.Source(repo, "tokenizer.json", commit));

byte[] tokenizerJson = OnnxModel.read(new OnnxModel.Pinned(tokenizerFile,   // checked against its pin as it's read
        "be50c3628f2bf5bb5e3a7f17b1f74611b2561a3a27eeab05e5aa30f411572037"));
WordPiece tokenizer = WordPiece.fromTokenizerJson(new String(tokenizerJson, StandardCharsets.UTF_8));
var source = new OnnxModel.Source(new OnnxModel.Pinned(modelFile,
        "6fd5d72fe4589f189f8ebc006442dbb529bb7ce38f8082112682524616046452"));

try (var miniLm = OnnxModel.open(source, OrtSession.Options.defaults())) {
    float[] q = embed(miniLm, tokenizer, "How hot does a fornax get?");
    float[] d = embed(miniLm, tokenizer, "A pottery fornax fires stoneware at around 1200 to 1300 degrees Celsius.");
    System.out.println(Vectors.cosine(q, d));
}

/** One text to one vector of 384 floats, length 1, as sentence-transformers makes it. */
static float[] embed(OnnxModel miniLm, WordPiece tokenizer, String text) {
    WordPiece.Encoding enc = tokenizer.encode(text);              // [CLS] ... [SEP], at most 128 tokens
    int n = enc.ids().length;
    try (var arena = Arena.ofConfined()) {
        Map<String, Tensor> out = miniLm.run(Map.of(
                "input_ids", Tensor.ofLongs(arena, enc.ids(), 1, n),
                "attention_mask", Tensor.ofLongs(arena, enc.attentionMask(), 1, n),
                "token_type_ids", Tensor.ofLongs(arena, enc.typeIds(), 1, n)), arena);
        float[] hidden = out.get("last_hidden_state").floats();  // n tokens × 384
        float[] mean = new float[384];
        for (int t = 0; t < n; t++) for (int i = 0; i < 384; i++) mean[i] += hidden[t * 384 + i];
        for (int i = 0; i < 384; i++) mean[i] /= n;
        return Vectors.normalize(mean);                           // the mean over the tokens, then length 1
    }
}
```

- **The tokenizer.** `WordPiece.fromTokenizerJson` reads a Hugging Face `tokenizer.json` (from a `String`, or a `Path`).
  It takes only the configuration it implements: a `BertNormalizer` that lower-cases, a `BertPreTokenizer`, a
  `WordPiece` model and BERT's `[CLS] … [SEP]` post-processor, as MiniLM has. Any other fails with an
  `IllegalArgumentException` rather than tokenizing differently. On MiniLM's tokenizer its ids match Hugging Face's
  `tokenizers` (accents, CJK, emoji, odd whitespace, long words, over-length input).
- **One text per `encode`.** An `Encoding` is the ids with `[CLS]` and `[SEP]` around them, the attention mask and
  the token type ids. It is cut to the tokenizer's maximum length (128 tokens for MiniLM, the two markers included),
  and not padded, so the example runs one text at a time.
- **Pinned like the model.** `OnnxModel.read` reads a small pinned file (64 MB at most) whole, checking its sha256 as
  it reads, so the tokenizer you use is the one you pinned.
- **Pooling is yours.** The model gives a vector per token (`last_hidden_state`); sentence-transformers' pipeline for
  MiniLM takes their mean and scales it to length 1, and so does the example. `Vectors` (in `fornax-core`) then
  compares and searches them, as in the [embeddings guide](/docs/guides/embeddings/#search-a-folder).

Before the scaling, MiniLM's mean vectors made this way match those made with ONNX Runtime's own Java binding and
DJL's tokenizer to within 1e-5.

For embeddings with no tensor code, on the GPU, use an embedding GGUF through llama.cpp instead: Qwen3-Embedding 0.6B,
EmbeddingGemma 2 or bge-m3, as the [embeddings guide](/docs/guides/embeddings/) shows.

## Detection and segmentation

Grounding DINO tiny, SAM 2.1 (tiny or small) and Florence-2 base come with Java of their own, in
`org.liberationdata.fornax.onnx.vision`.
`GroundingDino` finds what you name in an image, as boxes with labels and scores; it runs the model once per label,
because the ONNX export only scores a prompt's first phrase the way the model was trained. `Sam2` outlines what each
box holds: it encodes the image once, then runs its small decoder once per box, and gives a `Mask` with an area in
square metres and how much another mask covers it. `GroundingDino.Options` sets the score threshold, the merging of
overlapping boxes, and filters by label, box size and overlap across labels. `Florence2` captions an image, finds the
things in it and reads its text; `ByteLevelBpe`, the byte-level BPE tokenizer it uses (BART's and RoBERTa's kind), is
in `org.liberationdata.fornax.onnx` for other models.

They are in Fornax4j's catalogue, so `VisionWeights` names them and the `fornax` command fetches them:

```sh
fornax pull grounding-dino-tiny
fornax pull sam2.1-tiny             # or sam2.1-small
fornax pull florence-2-base
```

The [detection and segmentation guide](/docs/guides/detection/) covers all of it, with a worked example. For another
detector or segmenter exported the same way, `new GroundingDino(model, tokenizer, title)` and
`new Sam2(encoder, decoder, title)` take `OnnxModel`s you opened yourself.

## Telemetry is off

Microsoft's builds of ONNX Runtime send telemetry to Microsoft by default, on Linux and macOS too. Fornax4j's natives
jars are built without it. For any other library, such as Microsoft's `onnxruntime.dll` named with
`-Dfornax.onnxruntime.lib`, Fornax4j turns it off itself:

- it sets `ORT_DISABLE_TELEMETRY` before the library loads, since the library reads it as it starts (a value already
  in your environment is left as it is);
- and it calls ONNX Runtime's `DisableTelemetryEvents`, for Windows' trace events.

`-Dfornax.onnxruntime.telemetry=true` leaves both on.
