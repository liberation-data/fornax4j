# Fornax4j: open models as plain Java calls

The Fornax4j explainer: about two and a half minutes. One voice, cards and real screenshots, over an original bossa
nova bed rendered with Muse Sounds, whose two-bar intro plays under the title. It segues into Endless Country episode 2 as an example of what these open models make. Episode 2 is being
remade in Fornax before this video is published; the video says it was made in Fornax. The script may run ahead of the
code (vocal isolation, transcription): the video is made first, and the features land before it ships. Before
publishing, check every claim against the README.

voice: jasper-clone (local; spoken as "Fornax four J"; its narration/*.mp3 are kept off the repo, so --no-voice rebuilds need them locally)
pace: 1.0
opening: 3.96
duck: on
outro: stinger/out/stinger-fire.mp4 | stinger/out/stinger-1344x768-dub.mp4 | stinger/out/stinger-1344x768-hold.mp4 | stinger/out/stinger-1344x768.mp4 | stinger/out/stinger-352x192.mp4

## 1. The what

Cards: title 6s, one-line

> Fornax4j runs open models in your JVM. [pause 0.4] For business, industrial, medical and creative work, or anywhere a
> specialized model earns its keep.
> [pause 0.5] Plain Java calls, on your GPU.

## 2. The why

Cards: options-today, stuck @"you were stuck", stack-before, stack-after @"Fornax4j calls"

> If you want a local language model or embeddings in Java, there are options. They work, though they're often slower
> than they should be. [pause] But what if you want to flag a fracture on an X-ray for review? Spot defects on a
> production line? Read a stack of invoices? Isolate the vocals from a track? Or any of a plethora of other
> capabilities? [pause] Until now, from the
> JVM, you were stuck. It meant a Python stack, or a tool like ComfyUI behind HTTP: another runtime, another process,
> and a network hop on every call.
>
> Fornax4j calls the native engines directly. No Python, no server, nothing in between.

## 3. How

Cards: code, models @"Weights load once"

> It uses Java's Foreign Function and Memory API, so the call into the engine is a plain native call. Weights load
> once and stay on the GPU between requests, and when memory runs short, Fornax4j unloads the models you've used least
> recently. Text streams back token by token, and models can call your tools.

## 4. Show me

Cards: studio-invoice, studio-defects @"spot a defect", studio-review @"an X-ray", studio @"Or chat", numbers @"two and a half"

(studio is the two-window screenshot; studio-* are screen recordings of Studio's Inspect window, in footage/.)

> Try a model in Fornax4j Studio before you write any code: read an invoice into JSON, spot a defect on a part, or flag an X-ray for a doctor's review.
> Or chat, speak and transcribe, paint an image, write a song, or render a clip.
> On our test laptop, Fornax4j made a one-minute song up to two and a half times as fast as ComfyUI, on the same GPU.

(Backed by the website's benchmarks.json, songs group, ACE-Step 1.5 turbo + 4B LM, 60 s song: Fornax4j on Vulkan
against ComfyUI on ROCm PyTorch, cold 17.9 s against 46.7 s (2.6×), warm 14.1 s against 22.9 s (1.6×). Hence "up to two
and a half times".)

## 5. Your own

Cards: jbang, pull @"Fornax4j Studio", embabel @"Embabel Agent"

> Try a model with one line, with nothing installed but JBang. Or pull one from Hugging Face and try it in Fornax4j
> Studio. Fornax4j needs no other Java libraries, just its native engines, so it works in any app. [pause 0.4] And it's a great companion for Embabel Agent: add
> Embabel Agent Capabilities, and your agents can see, hear, speak and draw with local models, in process.

## 6. An example

Cards: endless-country

> Here's what open models can make, running in Fornax4j. This is Endless Country, episode two.

Clip: endless-country-ep2-titled (8 s from 2:15: "…what will the dog think?", the tear, the dog's stare; with its own sound; the violin bed ducks under it)

## 7. Close

Cards: end

> Fornax4j! Open models, inside your JVM! [pause 0.5] I'm Jasper Blues, and Fornax4j is sponsored by Rod Johnson.
> [pause 0.8] fornax4j.org!
