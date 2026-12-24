---
title: Images
description: Generate and edit images from Java with stable-diffusion.cpp - FLUX.2 [klein], Qwen-Image, Qwen-Image-Edit, Z-Image and ERNIE-Image - and pass any engine option through.
---

`fornax-sd` runs image (and [video](/docs/guides/video/)) diffusion models through
[stable-diffusion.cpp](https://github.com/leejet/stable-diffusion.cpp): FLUX.1 and FLUX.2, Qwen-Image and
Qwen-Image-Edit, Z-Image, ERNIE-Image, SD 1.x, 2.x, XL and 3, and more. The class is `DiffusionModel`.

A diffusion model is usually several files: the **diffusion model** itself, a **VAE** that turns latents into pixels,
and a **text encoder** (a language model, for the models on this page). You name each one in a `Config`, and the
model loads all of them in its constructor and keeps them loaded across calls.

For the models Fornax4j's catalogue knows (`flux2-klein`, `flux3-klein`, `qwen-image`, `qwen-image-edit`, `z-image-turbo`, `ernie-image-turbo`), `Config.builder().model(name)`
names every file at once and downloads what's missing. Each file option also takes a
[model reference](/docs/guides/models/#by-reference) in place of a path, such as a GGUF quant from another repo.

## FLUX.2 [klein]

FLUX.2 [klein] base 4B is the model Fornax4j's demo paints its covers with, and a good first one to try. By name:

<!-- snippet: Images#flux-by-name -->
```java
try (var images = new DiffusionModel(DiffusionModel.Config.builder().model("flux2-klein").build())) {
    BufferedImage img = images.generate(new DiffusionModel.Request("a neon sign that says FORNAX", 768, 768, 12, 4.0, 7)).get(0);
}
```

Or file by file, after fetching them with the [`fornax` command](/docs/guides/cli/):

```sh
fornax pull flux2-klein     # the diffusion model, the VAE and the text encoder, from three repos
```

<!-- snippet: Images#flux -->
```java
import org.fornax4j.HfCache;
import org.fornax4j.sd.DiffusionModel;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;

var config = DiffusionModel.Config.builder()
        .diffusionModel(HfCache.require("black-forest-labs/FLUX.2-klein-base-4b-fp8", "flux-2-klein-base-4b-fp8.safetensors").toString())
        .vae(HfCache.require("Comfy-Org/flux2-dev", "split_files/vae/flux2-vae.safetensors").toString())
        .llm(HfCache.require("Comfy-Org/z_image_turbo", "split_files/text_encoders/qwen_3_4b.safetensors").toString())
        .build();

try (var images = new DiffusionModel(config)) {
    //                                              prompt, width, height, steps, cfg, seed
    var request = new DiffusionModel.Request("a neon sign that says FORNAX", 768, 768, 12, 4.0, 7);
    BufferedImage img = images.generate(request).get(0);
    ImageIO.write(img, "png", new File("fornax.png"));
}
```

`generate` returns a `List<BufferedImage>`, one image unless you ask for more (below). Fornax4j's examples use 20 steps
at CFG 4.0 for klein; at 768×768 and 12 steps it took about 130 s on the Radeon 8060S with Vulkan.

The text encoder here is Qwen3 4B, from Z-Image Turbo's repository: FLUX.2 [klein] 4B and Z-Image use the same one.

## FLUX 3 Image Klein

FLUX 3 Image Klein (`flux3-klein`) is Black Forest Labs' distilled model for drawing and editing: 16 steps without
guidance (CFG 1.0, the defaults for it), and up to 10 reference images to edit or compose from. Fornax4j's catalogue
takes stable-diffusion.cpp's own Q8_0 GGUF of it (6.2 GB), the FLUX.2 VAE above, and Qwen3-VL 4B as its text encoder,
the file the `qwen3-vl-4b` chat model uses, so one download serves both.

```sh
fornax image flux3-klein "A red fox sitting in fresh snow at dawn, soft golden light, photograph"
fornax image flux3-klein "The same fox at night, under a starry sky" --ref fox.png
```

On the Radeon 8060S with Vulkan, 1024x1024 took 67 s (4.2 s a step), and an edit from one reference image 160 s.

Black Forest Labs trained it on full scene captions, and its model card says to expand every prompt with an LLM first:
a short prompt gives generic pictures. Fornax4j sends the prompt as you write it, so write the caption out yourself
(medium and style, the scene, its lighting and camera, each subject with its colours and place in the frame), have
a chat model write it, or use the prompt upsampler below. Its weights are under the FLUX Kommunity License:
non-commercial use, except that an organisation under US$5M in annual revenue may use the images it makes commercially.

### The prompt upsampler

Black Forest Labs trained a model to write those captions: `flux-3-image-klein-pup`, a 9B vision-language model (a
fine-tune of Qwen3.5-9B) under Apache-2.0. Fornax4j runs it through llama.cpp, quantised to GGUF in unsloth's
`flux-3-image-klein-pup-GGUF` repo (Q8_0, 9.5 GB, and its 0.9 GB vision projector), with the system prompts from Black
Forest Labs' own repo. It is an optional part of `flux3-klein`: `fornax pull flux3-klein` leaves it out, and it is
downloaded only when asked for.

```sh
fornax pull flux3-klein --with pup
fornax image flux3-klein "a man walking his dog, afternoon sun" --upsample
fornax image flux3-klein "put a red bandana on the dog" --ref dog.png --upsample
```

`--upsample` loads the upsampler, has it rewrite the prompt, prints what it wrote, frees it, and then draws with that
caption, so the two models are never in memory together. Without `--ref` it writes a caption to draw from; with one it
looks at the image and writes the edit around what is in it. It is asked as Black Forest Labs' inference code asks it:
their system prompt for each, the reference images before the request, greedy decoding with their settings, and
thinking off. `fornax image` never downloads the upsampler itself: without it, `--upsample` says to pull it first. The
captions are in English, whatever the language of the request. `fornax list` shows it under `flux3-klein`, and
`fornax rm flux3-klein` removes it with the model. Box layouts, which the upsampler can also write, aren't supported yet.

A Fornax4j Server takes it as `upsample: true` on both image routes, and fornax-api as
`ImageRequest.withUpsample(true)` (and `ImageEditRequest`'s), in-process or on a server: the upsampler is loaded once
the image model is found, asked, and freed before the image model is drawn with, the memory it takes held from the
models' budget meanwhile, and each image comes back with the caption it was drawn from (`Image.revisedPrompt()`, a
server's `revised_prompt`). The upsampler must be on disk already: a request never downloads it, so `fornax pull
flux3-klein --with pup` first; one that isn't there is refused as an unknown model, and a model without an upsampler
refuses the request.

Fornax4j Studio's backend takes it as `"upsample": true` on `POST /api/image`, here or on a server. Its model list gives
a preset whose set has an upsampler the default `upsampler`: `onDisk`, `sizeBytes` (its files', once each is on disk or
part-downloaded, else null), `pull` (the body `POST /api/models/pull` takes to get it, `{"id": "flux3-klein", "with":
["pup"]}`), `command` (`fornax pull flux3-klein --with pup`), and its `title` and `license`, to show before it
downloads; with a server, `onDisk`, `sizeBytes` and `pull` are null, as Studio can't read the server's disk. On this
computer a model without an upsampler is a 400 and an upsampler not on disk a 404 before anything loads; the stream then
sends a status `upsampling`, and `done` has `revisedPrompt`, the caption drawn from, as the model wrote it (null when
not upsampled). Requests upsample one at a time, the others waiting their turn in the order they asked, and the
upsampler's memory is refused, not waited for, when the budget can't make room for it beside a model in use. A page
that leaves while its request waits gives up its turn, and one that leaves while the upsampler runs, which can't be
stopped once begun, has no image model loaded for it once the upsampler answers: on Linux and macOS a closed connection
is seen within about a tenth of a second; elsewhere only once a keep-alive to it fails, up to half a minute later.

From Java, `PromptUpsampler` (fornax-sd) asks it through any vision chat, such as a `LlamaModel` loaded with its GGUF and
projector, or loads, asks and frees it in one call (`PromptUpsampler.upsample(files, request, references, loader)`,
with `PromptUpsampler.files(set, hub)` finding its files on disk and `PromptUpsampler.LLAMA` loading it in llama.cpp);
`ModelSet.including` or `ModelSet.group` pulls the optional part or finds it with `FornaxHub`.

### Another text encoder

An image model reads the prompt through its text encoder, and some people publish fine-tunes of a model's encoder as
GGUFs, to change what it understands. `--text-encoder` loads one in place of the model's own, by path, by
`org/name:TAG` reference (downloaded first), or by a chat model's alias:

```sh
fornax image flux3-klein "A lighthouse on a cliff in a storm" --text-encoder Qwen/Qwen3-VL-4B-Instruct-GGUF:Q8_0
```

Fornax4j reads both headers before loading anything, and refuses an encoder that isn't the same architecture, width
and number of layers as the one the image model was trained with, naming both: Qwen3 4B in place of FLUX 3 Image
Klein's Qwen3-VL 4B is refused, though they are the same size, as it isn't the model FLUX 3 learned to read. A
safetensors encoder names no architecture, so against one only the width and layers are checked. From Java,
`TextEncoders.mismatch(own, replacement)` gives the same check, and `DiffusionModel.Config.Builder.llm` takes the file.

Such a repo's GGUF reads as a chat model to its header; its model card says what it is (`pipeline_tag: text-to-image`
and the tag `text-encoder`). `fornax pull` brings the card with the GGUF and goes by it: it names the image models whose
own encoder has the same shape and prints `Try it: fornax image <model> "…" --text-encoder <org/name:TAG>` in place of
`fornax chat`, or says it fits no image model here. `fornax list` and Fornax4j Studio's model list (`textEncoderFor`)
say the same; from Java, `TextEncoders.imageSets(gguf)`.

A Fornax4j Server takes another text encoder as `text_encoder` on both image routes, and fornax-api as
`ImageRequest.withTextEncoder(...)` (and `ImageEditRequest`'s), in-process or on a server, with the same check. The
encoder must be on disk already: a request never downloads one, so `fornax pull` it first; one that isn't there is
refused as an unknown model. In-process it may be named by path too; a server takes only an `org/name[@commit][:TAG]`
reference or a chat model's alias from the files it has cached, and refuses a path.

## Qwen-Image

Qwen-Image 2512 is a much larger model, and slower. Its text encoder is Qwen2.5-VL 7B.

```sh
fornax pull qwen-image      # the diffusion model, the VAE and the text encoder
```

<!-- snippet: Images#qwen-image -->
```java
String repo = "Comfy-Org/Qwen-Image_ComfyUI";
var config = DiffusionModel.Config.builder()
        .diffusionModel(HfCache.require(repo, "split_files/diffusion_models/qwen_image_2512_fp8_e4m3fn.safetensors").toString())
        .vae(HfCache.require(repo, "split_files/vae/qwen_image_vae.safetensors").toString())
        .llm(HfCache.require(repo, "split_files/text_encoders/qwen_2.5_vl_7b_fp8_scaled.safetensors").toString())
        .build();

try (var images = new DiffusionModel(config)) {
    BufferedImage img = images.generate(new DiffusionModel.Request(
            "a hand-painted shop sign reading 'Fornax & Co. Pottery'", 1024, 1024, 20, 2.5, 7)).get(0);
}
```

Fornax4j's examples use 20 steps at CFG 2.5. At 1024×1024 that took about 13 minutes on the 8060S with Vulkan.

### Editing an image: Qwen-Image-Edit

Qwen-Image-Edit 2511 takes a reference image and an instruction. It uses Qwen-Image's VAE and text encoder:

```sh
fornax pull qwen-image-edit     # its diffusion model, and Qwen-Image's VAE and text encoder if they aren't there yet
```

<!-- snippet: Images#edit -->
```java
import java.util.List;
import java.util.Map;

var config = DiffusionModel.Config.builder()
        .diffusionModel(HfCache.require("Comfy-Org/Qwen-Image-Edit_ComfyUI",
                "split_files/diffusion_models/qwen_image_edit_2511_bf16.safetensors").toString())
        .vae(HfCache.require(repo, "split_files/vae/qwen_image_vae.safetensors").toString())
        .llm(HfCache.require(repo, "split_files/text_encoders/qwen_2.5_vl_7b_fp8_scaled.safetensors").toString())
        .build();

BufferedImage photo = ImageIO.read(new File("vase.png"));
int w = photo.getWidth() / 16 * 16, h = photo.getHeight() / 16 * 16;   // a multiple of 16, near the original

try (var editor = new DiffusionModel(config)) {
    BufferedImage edited = editor.generate(new DiffusionModel.Request(
            "make the glaze deep cobalt blue", w, h, 20, 2.5, 7, List.of(photo), Map.of())).get(0);
}
```

`withRefImages` adds the reference images to a request (the eight-argument constructor takes them too, with a map
of extra options). FLUX.2 [klein] takes reference images the same way.

Qwen-Image-Edit 2511 needs its "zero conditioning timestep" mode. stable-diffusion.cpp turns it on when the
weights carry the `__index_timestep_zero__` marker, which Comfy-Org's files do. For other files, such as some GGUF
conversions, set it yourself with `.set("model_args", "qwen_image_zero_cond_t=true")` on the `Config`, or edits
come out much worse.

## Editing an image: img2img, inpainting and ControlNet

Any of these models can start from an image instead of from noise. All three inputs are fields on `Request`.

### img2img

`withInitImage(image, strength)` starts from your image. `strength` says how much of it to redraw: 0 keeps it as
it is, 1 ignores it, and 0.5 to 0.75 keeps the layout and changes the look. Leave out the strength to get the
engine's default of 0.75. The image is fitted to the request's width and height.

<!-- snippet: Images#img2img -->
```java
BufferedImage shop = ImageIO.read(new File("shop.png"));
var request = new DiffusionModel.Request("the same shop at night in heavy snow", 512, 512, 20, 4.0, 7)
        .withInitImage(shop, 0.6);
BufferedImage snowy = images.generate(request).get(0);
```

### Inpainting

Add a mask, the same size as the init image, and only its white parts are repainted. The rest of the image stays
as it was. With strength 1, the masked area is drawn from scratch.

<!-- snippet: Images#inpaint -->
```java
BufferedImage mask = ImageIO.read(new File("mask.png"));     // white where the bicycle was, black elsewhere
var request = new DiffusionModel.Request("a large terracotta pot", 512, 512, 20, 4.0, 7)
        .withInitImage(shop, 1.0)
        .withMaskImage(mask);
```

This works with any model, including FLUX.2 [klein] and Qwen-Image-Edit: the mask limits which part of the image
is denoised. Dedicated inpainting models (SD 1.5 inpaint, FLUX.1 Fill) also see the masked image, and blend the
edges better.

### ControlNet

A ControlNet steers the layout with a hint image, such as edges, a depth map or a pose. Name the ControlNet model
in the `Config`, and give each request a control image:

<!-- snippet: Images#controlnet -->
```java
var config = DiffusionModel.Config.builder()
        .diffusionModel(sdxl).vae(vae)
        .controlNet("controlnet-canny-sdxl.safetensors")
        .build();

var request = new DiffusionModel.Request("a glass teapot", 1024, 1024, 25, 6.0, 7)
        .withControlImage(cannyEdges, 0.8);     // strength defaults to 0.9
```

The control image is fitted to the request's width and height. The ControlNet has to match the base model family.
FLUX.1 Controls and Flex.2 take the control image directly and need no ControlNet file; they also ignore the control
strength.

Fornax4j has run SD 1.5 with the canny ControlNet (`comfyanonymous/ControlNet-v1-1_fp16_safetensors`); the example
below does the same:

```sh
./gradlew edit --args='shop.png out.png "a pottery shop, watercolour painting"' -Pmodel=sd15 -Pstrength=1.0 \
    -Pcontrol=canny.png -Pcontrolnet=control_v11p_sd15_canny_fp16.safetensors
```

### Settings that would be ignored are refused

stable-diffusion.cpp silently ignores some settings that don't fit together. Fornax4j refuses them instead, with an
`IllegalArgumentException` when you call `generate`:

- a strength without an init image (there is nothing to keep),
- a mask without an init image, or a mask that isn't the init image's size,
- a control strength without a control image,
- `strength`, `control_strength`, the images or `loras` in the `extra` map, when `Request` has a field for them.

## LoRA

A LoRA is a small adapter that teaches a model a style, a subject or a faster schedule. Give a request a list of
`Lora(file, weight)`; weight 1 is full strength.

LoRAs aren't in Fornax4j's [catalogue](/docs/guides/models/#the-catalogue), so fetch one by repo and file name, with
the Hugging Face CLI (or `fornax pull` with the same two arguments):

```sh
hf download adirik/pixel-art-lora-flux.2-klein-4B pixelart_lora.safetensors     # Apache 2.0
```

<!-- snippet: Images#lora -->
```java
var pixelArt = new DiffusionModel.Lora(
        HfCache.require("adirik/pixel-art-lora-flux.2-klein-4B", "pixelart_lora.safetensors"), 1.0f);

var request = new DiffusionModel.Request("PXART4. A pixel art of a small pottery shop", 512, 512, 20, 4.0, 7)
        .withLoras(pixelArt);
```

LoRAs are per request, so one loaded model can render with and without them. A LoRA only works with the model
family it was trained for: SD 1.x/2.x/XL/3, FLUX.1, FLUX.2 (klein too), Qwen-Image and Qwen-Image-Edit, Z-Image,
Wan and others. stable-diffusion.cpp reads the common LoRA formats (kohya, diffusers and PEFT, ai-toolkit) and
applies a LoRA to the diffusion model, the text encoder or both, whichever it has weights for. Many LoRAs also
have a trigger word, like `PXART4` above, which goes in the prompt.

By default the engine merges a LoRA into the weights before sampling when it can, and applies it at run time
for quantized weights and for fp8 weights the backend can't merge into (E5M2 everywhere, E4M3 on Vulkan and
Metal). `.set("lora_apply_mode", "forward")` (or `"merge"`; the older `"at_runtime"` and `"immediately"` still
work, though stable-diffusion.cpp deprecates them) on the `Config` chooses for you; `merge` is refused for fp8
weights on a backend that can't write to them, as Vulkan can't.

### Qwen-Image-Edit with the Lightning LoRA

The Lightning LoRAs cut Qwen-Image and Qwen-Image-Edit from 20 or more steps to 4, at CFG 1. Fornax4j compiles the same
program as sd-cli for this recipe, but hasn't rendered it on the Radeon 8060S: the bf16 Qwen-Image-Edit 2511 and
its text encoder take about 51 GB of the 64 GB the Vulkan driver lets the GPU use, which leaves too little to
compute with (see [engine notes](https://github.com/liberation-data/fornax4j/blob/main/docs/engine-notes.md)). A
smaller (fp8 or GGUF) file should fit. These are the
settings ComfyUI's Qwen-Image-Edit 2511 workflow uses (a LoRA, so not in the catalogue):

```sh
hf download lightx2v/Qwen-Image-Edit-2511-Lightning Qwen-Image-Edit-2511-Lightning-4steps-V1.0-bf16.safetensors
```

<!-- snippet: Images#edit-lightning -->
```java
var lightning = new DiffusionModel.Lora(HfCache.require("lightx2v/Qwen-Image-Edit-2511-Lightning",
        "Qwen-Image-Edit-2511-Lightning-4steps-V1.0-bf16.safetensors"), 1.0f);

var request = new DiffusionModel.Request("make the sign say FORNAX", w, h, 4, 1.0, 1)
        .withRefImages(List.of(photo))
        .withLoras(lightning)
        .withExtra(Map.of("sample.flow_shift", 3.1, "sample.method", "euler", "sample.scheduler", "simple"));
```

## Upscaling

`Upscaler` runs an ESRGAN-family model, such as RealESRGAN_x4plus (BSD-3-Clause), over an image. It loads the
model once and keeps it loaded. It isn't in the catalogue either:

```sh
hf download Comfy-Org/Real-ESRGAN RealESRGAN_x4plus.safetensors
```

<!-- snippet: Images#upscale -->
```java
import org.fornax4j.sd.Upscaler;

try (var up = new Upscaler(HfCache.require("Comfy-Org/Real-ESRGAN", "RealESRGAN_x4plus.safetensors"))) {
    BufferedImage big = up.upscale(img, 4);      // 512×512 -> 2048×2048
}
```

The model's own scale (4 for x4plus, read from the weights) is what one pass gives; `upscale(img, 16)` runs it
twice. Factors that aren't a power of the scale are refused: resize the result for those. The model works over
tiles of 128 input pixels by default. `new Upscaler(path, tileSize)` changes that: smaller tiles use less memory
and keep each GPU dispatch short.

`upscaleAsync` runs on the upscaler's own thread, as `generateAsync` does (see [Threading](/docs/guides/threading/)).
`cancel()`, or cancelling the future, stops an upscale part way, at its next tile (smaller tiles stop sooner), and
the call throws `CancellationException`. `close()` stops a pass that has started the same way, and waits for it.

## Z-Image

Z-Image Turbo is a distilled model: it needs only a few steps, at CFG 1. It shares Qwen3 4B with FLUX.2 [klein] and
uses the FLUX.1 VAE.

```sh
fornax pull z-image-turbo   # the diffusion model, the FLUX.1 VAE and Qwen3 4B
```

<!-- snippet: Images#z-image -->
```java
String z = "Comfy-Org/z_image_turbo";
var config = DiffusionModel.Config.builder()
        .diffusionModel(HfCache.require(z, "split_files/diffusion_models/z_image_turbo_bf16.safetensors").toString())
        .vae(HfCache.require(z, "split_files/vae/ae.safetensors").toString())
        .llm(HfCache.require(z, "split_files/text_encoders/qwen_3_4b.safetensors").toString())
        .build();

try (var images = new DiffusionModel(config)) {
    BufferedImage img = images.generate(new DiffusionModel.Request(
            "a rain-slicked street at night, neon reflections, a sign that says FORNAX", 1024, 1024, 8, 1.0, 7)).get(0);
}
```

The catalogue knows it as `z-image-turbo`, so `fornax image z-image-turbo "..."`, the OpenAI-compatible server and
Fornax4j Studio use these settings (8 steps, CFG 1.0) unless told otherwise.

## ERNIE-Image-Turbo

Baidu's ERNIE-Image-Turbo (Apache-2.0) is distilled like Z-Image Turbo: 8 steps at CFG 1. It uses the FLUX.2 VAE
that klein uses and a Ministral 3 3B text encoder, here both as GGUFs:

```sh
fornax pull ernie-image-turbo     # the diffusion model, the FLUX.2 VAE and Ministral 3 3B, from three repos
fornax image ernie-image-turbo "a brick kiln at dusk in the Australian outback, warm light, photograph"
```

On the Radeon 8060S with Vulkan it draws 1024x1024 in about 60 s, against Z-Image Turbo's 100 s (bf16), and both
spelled a neon sign's word right in a test prompt.

## Options

`Request` sets what most models need: the prompt, the size, the number of steps, the CFG scale and the seed. Anything
else that stable-diffusion.cpp accepts goes in the request's `extra` map, under the engine's own key names (from its
[C API guide](https://github.com/leejet/stable-diffusion.cpp/blob/master/docs/guides/c_api.md)). Values can be
`Boolean`, `Integer` or `Long` (set as an integer), any other `Number` (set as a float), `String` or `float[]`.
The engine doesn't convert between them, so a float option needs a floating-point value: `"strength", 1.0`, not
`"strength", 1`. The prompt, and a `negative_prompt` here, may be at most 4000 characters, as a server takes; a
longer one is refused with an `IllegalArgumentException`.

<!-- snippet: Images#extra -->
```java
var request = new DiffusionModel.Request("a neon sign", 1024, 1024, 20, 4.0, 7, List.of(), Map.of(
        "negative_prompt", "blurry, low quality",
        "sample.method", "euler",
        "batch_count", 2,                  // two images from one call
        "vae_tiling.enabled", true));      // decode in tiles, to use less memory
List<BufferedImage> two = images.generate(request);
```

Options for the model as a whole, such as the paths of extra files or how weights are stored, go in the `Config`,
with `set(key, value)`:

<!-- snippet: Images#config-set -->
```java
var config = DiffusionModel.Config.builder()
        .diffusionModel(flux).vae(vae).llm(textEncoder)
        .set("flash_attn", true)
        .build();
```

Flash attention is on unless the `Config` sets `flash_attn_mode` (or the older `flash_attn` or
`diffusion_flash_attn`, or stable-diffusion.cpp's `attn_type`, which overrides them all), so the same request and seed
draw the same picture every time: left to itself, stable-diffusion.cpp would choose it by timing it as the model loads.
`"auto"` there restores that timing, except on Metal, where stable-diffusion.cpp turns it on without timing.

A key or value the engine rejects fails with an `Sd.SdException` that names the key. A Java type Fornax4j can't pass
(anything but `Boolean`, `Integer`, `Long`, another `Number`, `String` or `float[]`) fails with an
`IllegalArgumentException`.

## Progress and logs

With fornax-api, `generateAsync(request, progress)` (and `editAsync(request, progress)`) tells you how far a call has
got, as a `Progress` shaped like MCP's progress notification: `progress()` of `total()` and a `message()` to show. The
total is the steps of every image asked for, so four images of 20 steps are 80. Before the first step it says what the
call waits on: "Waiting for the model", "Loading the model", or "Rewriting the prompt" for an upsampled request.
`remaining()` is about how long the steps left will take: from the call's own pace once it has run a step, and before
that from the pace the model kept in its earlier calls in this process (null before the model's first step). Only the
calls that tell progress, `generateAsync` and `editAsync`, keep that pace. The time to wait for the model or load it
isn't counted.

<!-- snippet: FornaxApi#image-progress -->
```java
List<Image> images = fornax.imageMaker("flux2-klein")
        .generateAsync(ImageRequest.of("a fornax at dusk").withN(4).withSteps(4), p ->
                System.out.printf("%.0f%% %s%n", p.fraction() * 100, p.message()))   // 31% Image 2 of 4, step 1 of 4
        .join();
```

From a Fornax4j Server the call is [streamed](/docs/guides/openai-server/#streamed-images), and the server's progress
is told the same way; cancelling the future then stops the server's drawing too. A server too old to stream images
answers whole, and tells nothing.

On `DiffusionModel` itself, `generate(request, onStep)` and `generateAsync(request, onStep)` tell that run's own
sink each step. `onProgress` and `onLog` are process-wide.

<!-- snippet: Images#progress -->
```java
DiffusionModel.onProgress((step, steps, seconds) -> System.out.printf("step %d/%d (%.2f s/it)%n", step, steps, seconds));
DiffusionModel.onLog((level, text) -> System.err.print(text));    // levels: 0 debug, 1 verbose, 2 info, 3 warn, 4 error
```

`modelVersion()` names the model stable-diffusion.cpp detected, which is a quick check that the files are the ones
you meant.

The engine is quiet by default, apart from errors. `FORNAX_VERBOSE=1` shows its info messages, and
`FORNAX_VERBOSE=debug` everything, including the program it compiles for each generation.

## Try it

```sh
./gradlew image --args='klein out.png "a neon sign that says FORNAX"' -Psteps=12 -Pwidth=768 -Pheight=768
./gradlew image --args='qwen-image out.png "a hand-painted shop sign"'
./gradlew image --args='qwen-edit out.png "make the glaze cobalt blue" vase.png'
./gradlew image --args='klein out.png "a fornax at night"' -Prepeat=2 -Pseed=3     # the second image reuses the loaded weights

# img2img, inpainting and LoRAs (klein by default; the size follows in.png)
./gradlew edit --args='in.png out.png "the same street in heavy snow"' -Pstrength=0.6
./gradlew edit --args='in.png out.png "a terracotta pot"' -Pstrength=1.0 -Pmask=mask.png
./gradlew edit --args='in.png out.png "PXART4. A pixel art shop"' -Pstrength=1.0 -Plora=pixelart_lora.safetensors:1.0
# an instruction edit with Qwen-Image-Edit 2511 and the Lightning LoRA
./gradlew edit --args='in.png out.png "make the sign say FORNAX"' -Pmodel=qwen-edit \
    -Plora=Qwen-Image-Edit-2511-Lightning-4steps-V1.0-bf16.safetensors:1 -Psteps=4 -Pcfg=1 -Pshift=3.1 \
    -Psampler=euler -Pscheduler=simple

./gradlew upscale --args='in.png out.png'          # RealESRGAN_x4plus; -Pfactor=16 -Ptile=64 -Pmodel=other.safetensors
```
