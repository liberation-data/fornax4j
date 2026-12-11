---
title: "Detection and segmentation (ONNX)"
description: Find things in an image by name with Grounding DINO, outline each with SAM 2.1, and measure them in square metres; caption an image, find what's in it and read its text with Florence-2. From Java on the CPU through ONNX Runtime. Roofs, pools and solar panels from an aerial photo, as an example.
---

Fornax4j's `fornax-onnx` module runs three vision models that are not chat models:

- **Grounding DINO tiny, an object detector.** Give it an image and the names of what to look for (`"roof"`,
  `"swimming pool"`, `"solar panel"`) and it gives back a box round each one it finds, with the label and a score. The
  labels are plain words, not a fixed list of classes it was trained on, so you can ask for what your business cares
  about.
- **SAM 2.1, a segmentation model** (tiny or small). Give it an image and a box and it gives back the exact pixels of
  the thing in the box: a `Mask`. With the image's ground size per pixel, a mask is an area in square metres, and two
  masks tell you how much of one the other covers.
- **Florence-2 base, one model for several tasks.** Ask it for a caption, for the things in the image with their
  names (without being told what to look for), or for the image's text, line by line with each line's corners.

Together they turn a photo into measurements: find with Grounding DINO, outline each find with SAM 2.1, and measure the
outlines. Both run in your JVM through [ONNX Runtime](https://onnxruntime.ai/), with no Python and no model server. They
run on the CPU for now.

These are a different kind of model from the [vision-language models](/docs/guides/vision/) (Qwen3-VL and the like),
which read an image and answer in words. A vision-language model can tell you a roof looks to be in poor condition. It
can't tell you where the roof's edges are or how big it is. A detector and a segmentation model can.

## Set up

Add `fornax-onnx`, and ONNX Runtime's natives jar for your machine, as [Maven and Gradle](/docs/maven-and-gradle/#onnx-models)
shows: with Maven, `org.fornax4j:fornax-onnxruntime` (type `pom`, scope `runtime`), whose profiles pick the jar for the
machine; with Gradle, the jar itself, such as `runtimeOnly("org.fornax4j:fornax-onnxruntime-linux-x86_64")`. The jars
hold ONNX Runtime 1.29.0, built from its release commit without telemetry, for `linux-x86_64`, `linux-aarch64` and
`macos-aarch64`. These are separate from the GPU natives jars that the other engines use, and one jar serves whichever
GPU backend you have.

Fetch the models ahead of time with the [`fornax` command](/docs/guides/cli/), one catalogue name at a time:

```sh
fornax pull grounding-dino-tiny     # about 720 MB: the model and its tokenizer
fornax pull sam2.1-tiny             # about 160 MB: an image encoder and a mask decoder
fornax pull sam2.1-small            # about 185 MB, if you want the larger SAM 2.1
fornax pull florence-2-base         # about 1.1 GB: a vision encoder, a text encoder, a decoder and a tokenizer
```

They go into the Hugging Face cache. Each file is pinned in Fornax4j's catalogue to a commit and a sha256, and checked
against the pin before it is loaded. Unlike the GGUF engines, opening one of these models never downloads it: a missing
file fails with the command that fetches it (`fornax pull <name>`). To check first, and to name the models in your app:

<!-- snippet: DetectionGuide#weights -->
```java
for (var w : List.of(VisionWeights.GROUNDING_DINO_TINY, VisionWeights.SAM2_1_TINY)) {
    System.out.println(w.title() + ", " + w.kind());            // "Grounding DINO tiny, object detector"
    if (!w.downloaded()) System.out.println("  fetch it with: " + w.downloadCommand());
}
```

`title()` and `kind()` come from the catalogue entry that was loaded, so an app that shows them always names the model
it actually ran.

## Find things by name

<!-- snippet: DetectionGuide#detect -->
```java
import org.liberationdata.fornax.onnx.OrtSession;
import org.liberationdata.fornax.onnx.vision.Detection;
import org.liberationdata.fornax.onnx.vision.GroundingDino;
import org.liberationdata.fornax.onnx.vision.Rgb;
import org.liberationdata.fornax.onnx.vision.VisionWeights;

import java.nio.file.Path;
import java.util.List;

Rgb photo = Rgb.read(Path.of("aerial.jpg"), Rgb.Limits.standard());

try (var dino = GroundingDino.open(VisionWeights.GROUNDING_DINO_TINY, OrtSession.Options.defaults())) {
    List<Detection> found = dino.detect(photo, List.of("roof", "swimming pool", "solar panel"),
            GroundingDino.Options.defaults());
    for (Detection d : found) {
        System.out.printf("%s %.2f %s%n", d.label(), d.score(), d.box());   // box in the photo's own pixels
    }
}
```

Each `Detection` is a `label` (one of the labels you asked for), a `score` from 0 to 1, and a `Box`: left, top, right
and bottom, in the image's own pixels. A `Box` gives its `width()`, `height()` and `area()`, and `iou(other)`, how much
two boxes overlap.

The image is prepared once, and the model runs once for each label. Grounding DINO's ONNX export only scores the first
phrase of a prompt the way the model was trained, so each label is asked on its own. Three labels cost about three
times one.

A score is how sure the model is, not a probability. Compare scores within one model, and set thresholds by trying it
on your own images.

### Choosing what to keep

`GroundingDino.Options.defaults()` keeps detections that score 0.3 or more, keeps the best of a label's boxes where they
overlap by more than half, and returns at most 100. The score threshold is Hugging Face's post-processing; the merging
of overlapping boxes and the cap are added. Three more filters are off unless you turn them on:

<!-- snippet: DetectionGuide#options -->
```java
var options = GroundingDino.Options.defaults()      // keep 0.3 and up; one box of a label where boxes overlap by over 0.5
        .withLabelThreshold("shed", 0.45f)          // a word the model is less sure of needs a higher score
        .withMaxBoxShare(0.5f)                      // drop a box over half the image: a guess, not a thing
        .withCrossLabelIou(0.8f);                   // one thing found under two labels: keep the better
```

Grounding DINO is surer of some words than others. On aerial photos, `"tree"` and `"swimming pool"` are found well at
0.3, while `"trampoline"` and `"shed"` are mostly wrong below 0.4. A box covering most of the image is usually the
model's guess at the whole scene, and its area would be the whole image's.

## Caption, find and read: Florence-2

Florence-2 answers a fixed set of tasks, each a `Florence2.Task`, and gives each its kind of answer: a caption
(`CAPTION`, `DETAILED_CAPTION`, `MORE_DETAILED_CAPTION`) or the image's text run together (`OCR`) as `Florence2.Text`;
the things in the image (`OD`), or regions each with a caption of its own (`DENSE_REGION_CAPTION`), as
`Florence2.Boxes`; the text line by line with each line's four corners (`OCR_WITH_REGION`) as `Florence2.Lines`.

<!-- snippet: DetectionGuide#florence -->
```java
import org.liberationdata.fornax.onnx.vision.Florence2;

try (var florence = Florence2.open(VisionWeights.FLORENCE_2_BASE, OrtSession.Options.defaults())) {
    var caption = (Florence2.Text) florence.run(photo, Florence2.Task.CAPTION).answer();
    System.out.println(caption.text());                  // "A brick oven with a fire inside of it."

    var things = (Florence2.Boxes) florence.run(photo, Florence2.Task.OD).answer();
    for (var t : things.boxes()) {
        System.out.println(t.label() + " " + t.box());   // no score: Florence-2 writes boxes, it doesn't score them
    }

    var text = (Florence2.Lines) florence.run(photo, Florence2.Task.OCR_WITH_REGION).answer();
    for (var line : text.lines()) {
        System.out.println(line.text() + " " + line.quad());   // four corners, in the photo's pixels
    }
}
```

Boxes and corners are in the photo's own pixels. Unlike Grounding DINO, Florence-2 picks the names itself and gives no
score, so it suits a first look at an image ("what's here?") better than a search for something you name.

It writes its answer a token at a time, with 3 beams by default, as its generation config asks. A run takes about a
second on eight CPU threads, and two or three for a paragraph. `Florence2.Options` sets the beams and a limit on the
tokens:

<!-- snippet: DetectionGuide#florence-options -->
```java
var quick = florence.run(photo, Florence2.Task.DETAILED_CAPTION, Florence2.Options.greedy());   // one beam
var shortOne = florence.run(photo, Florence2.Task.CAPTION, new Florence2.Options(3, 20));       // 3 beams, 20 tokens at most
```

Fornax4j runs it as transformers does: the same preprocessing (Pillow's bicubic resize to 768 by 768, checked tensor
for tensor against the processor), the same beam search, and the same reading of the answer. On the images Fornax4j
tests with, every task gives the same tokens as transformers' Florence-2, greedy and with beams, and the same boxes to
the pixel.

## Outline and measure

<!-- snippet: DetectionGuide#segment -->
```java
import org.liberationdata.fornax.onnx.vision.Mask;
import org.liberationdata.fornax.onnx.vision.Sam2;

double metresPerPixel = 0.1;                       // the photo's ground size per pixel

try (var sam = Sam2.open(VisionWeights.SAM2_1_TINY, OrtSession.Options.defaults());
     var encoded = sam.encode(photo)) {            // the image encoder: once per photo
    for (Detection d : found) {
        Mask mask = encoded.mask(d.box());         // the mask decoder: once per box, quick
        System.out.printf("%s: about %.0f m²%n", d.label(), mask.squareMetres(metresPerPixel));
    }
}
```

SAM 2.1 comes in two parts. `encode` runs the large image encoder once, and each `mask(box)` runs only the small
decoder, so outlining every find in a photo costs one encoder run. Close the `Encoded` to free the image's features.

A `Mask` is the image's size, one bit per pixel. `count()` is its pixels, and `squareMetres(metresPerPixel)` its area on
the ground. Masks combine:

<!-- snippet: DetectionGuide#overlap -->
```java
double shaded = roof.shareCoveredBy(trees);        // 0 to 1: how much of the roof the trees cover
Mask both = roof.or(otherRoof);                     // two outlines as one, for one area
Mask where = roof.and(trees);                       // the pixels in both
Box around = roof.bounds();                         // the smallest box around it, or null if empty
```

The ground size per pixel comes with the image. Aerial imagery services give it for each tile or crop, and for a drone
or a fixed camera it follows from the height and the lens. An area is only as good as that figure. Edges blur, too: at
10 cm a pixel, round a roof's area to the nearest 10 m², not the nearest 1.

## Images from outside

`Rgb` is an 8-bit RGB image, and what both models take. `Rgb.read` and `Rgb.decode` read a PNG or JPEG and check its
size first: the byte count, then the width and height its header gives, against `Rgb.Limits`. A small file that claims
a huge image is refused before memory is allocated for it. `Limits.standard()` allows 50 MB, 8192 pixels a side and 40
megapixels. Set your own for uploads:

<!-- snippet: DetectionGuide#images -->
```java
var limits = new Rgb.Limits(10L * 1024 * 1024, 4096, 16_000_000L);   // bytes, a side, pixels
try {
    Rgb a = Rgb.decode(upload, limits);            // a PNG or JPEG from a request: sizes checked before decoding
    Rgb b = Rgb.of(bufferedImage);                 // any Java2D image
} catch (Rgb.Refused e) {
    System.out.println("Not that image: " + e.getMessage());
}
```

Each model prepares an image as its Hugging Face image processor does, down to Pillow's resize (bilinear for Grounding
DINO and SAM 2.1, bicubic for Florence-2; checked byte for byte against Pillow, and tensor for tensor against the
processors), so a model sees the input it would see in Python.

## CPU only, for now

ONNX Runtime runs these models on the CPU. Each model opened takes its own ONNX Runtime threads; to share the machine
with other work, give it fewer:

<!-- snippet: DetectionGuide#threads -->
```java
var sam = Sam2.open(VisionWeights.SAM2_1_TINY, new OrtSession.Options(4));   // 4 threads; 0 leaves ONNX Runtime's default
```

Before ONNX Runtime parses a model file, Fornax4j checks it: tensor data must be inside the file or in a sibling file
the catalogue pins, and operators must be ONNX's or ONNX Runtime's own. ONNX Runtime's telemetry is off.
[ONNX models](/docs/guides/onnx/) has the details, and how to run these models, or your own, in an isolation worker.

## From fornax-api, or on a server

The same detector is a [fornax-api](/docs/guides/fornax-api/#detection) `Detector`, which runs `grounding-dino-tiny`
or `florence-2-base` in-process with `fornax-onnx`, in the model pool every engine's models share, or on a Fornax4j Server. The server's
route is `POST /v1/detections`: the image as base64, the labels, and optionally `threshold`, `max_detections` and
`nms_iou`, answered with each find's label, score and box ([OpenAI-compatible server](/docs/guides/openai-server/#detections)):

```sh
fornax server -m grounding-dino-tiny
curl http://127.0.0.1:54154/v1/detections -H 'Content-Type: application/json' \
  -d '{"model": "grounding-dino-tiny", "image": "'"$(base64 -w0 aerial.jpg)"'", "labels": ["roof", "swimming pool"]}'
```

Through either, a request takes `GroundingDino.Options`' threshold, overlap and cap, but not its per-label thresholds,
largest box share or cross-label merging: for those, open `GroundingDino` as above. Images are PNG or JPEG; WebP isn't
read yet, as the JDK has no decoder for it.

`florence-2-base` is a `Detector` too, for its `OD` task: send no labels, and it answers with what it finds, named by
itself, each with a `score` of null, as Florence-2 gives none, in the order it wrote them. It takes a cap
(`max_detections`) but no threshold or overlap, and labels sent to it are refused before it loads:

```sh
fornax server -m florence-2-base
curl http://127.0.0.1:54154/v1/detections -H 'Content-Type: application/json' \
  -d '{"model": "florence-2-base", "image": "'"$(base64 -w0 photo.jpg)"'"}'
```

Its other tasks (captions, dense region captions and reading text) aren't served yet: run them with `Florence2` as
above.

## Worked example: a property from the air

We built a property-readout demo on these models. Give it an address. It fetches an aerial photo and elevation data
for the spot, and writes a short report, the kind an insurer, a property manager or an inspector would read before a
visit or a phone call. Three local models read the photo, each named in the report with its kind:

1. **Qwen3-VL 4B, a vision-language model** ([Vision](/docs/guides/vision/)), looks at the roof and answers in JSON
   that follows a schema: the material, the condition, visible damage, and whether there are overhanging trees, a pool
   or solar panels.
2. **Grounding DINO tiny, an object detector**, looks for `"roof"`, `"tree"`, `"swimming pool"` and `"solar panel"`,
   with a higher threshold for solar panels, which it is less sure of, and no box that covers most of the photo.
3. **SAM 2.1 tiny, a segmentation model**, outlines each box the demo keeps: one encoder run for the photo, one decoder
   run per box.

From the outlines and the photo's ground size per pixel come the numbers a person would otherwise measure by hand:
the roof's area, how much of the roof is under tree canopy (`roof.shareCoveredBy(trees)`), and the pool's and the solar
panels' areas. The report gives each as a sentence that names its source, such as "Roof about … m² (photo, Grounding
DINO tiny + SAM 2.1 tiny, local)". Those numbers answer questions an underwriter asks: how much roof would need
replacing after a storm, how much debris the trees could drop on it, and whether there's a pool on the property.

Some rules from building it that carry over to other uses:

- **Two models agreeing beats one.** The demo measures a pool or solar panels only where both the detector found it
  and the vision-language model said it is there. Where only one did, the box is drawn as possible, with no area.
- **A miss is not absence.** When the detector finds no pool, the report says none was seen in the photo, not that
  there is none: a pool can be under shade, cover or cloud.
- **Check where a thing is, not just that it's there.** Solar panels count only where their outline lies mostly
  on the property's roof (`panels.shareCoveredBy(roof)`), so a neighbour's panels, or a white car, aren't counted.
- **Round to what the photo can tell.** Areas are given as "about" so much, and the larger the area, the coarser the
  rounding.

The same steps carry over to other images: shopfronts and signage from street photos, stock on shelves, or defects on a
production line. Name what you're looking for, outline each find, and measure the outlines. Everything runs on your own
machine, so the images never leave it.

## Licenses

Grounding DINO (IDEA-Research) and SAM 2.1 (Meta) are Apache-2.0, and Florence-2 (Microsoft) is MIT. The files
Fornax4j pins are onnx-community's ONNX conversions, which state the same licenses on their model cards. `VisionWeights.license()` gives it, as the
[catalogue](/docs/guides/models/) records it.
