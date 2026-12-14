---
title: Audio decoding
description: Decode MP3, Ogg Opus and Vorbis, FLAC, WebM and WAV uploads and live streams to Fornax4j's Audio with fornax-av, through FFmpeg's LGPL libraries in a confined worker process, never in your JVM.
---

Fornax4j's `fornax-av` module turns audio files and live streams into Fornax4j's `Audio` (float PCM, at the sample
rate and channels you ask for), ready for [speech to text](/docs/guides/speech-to-text/) or
[stem separation](/docs/guides/stem-separation/). It decodes with [FFmpeg](https://ffmpeg.org)'s libraries, built
LGPL-only and with nothing in them but what it needs.

A decoder parses whatever bytes it is given, and an upload is bytes anyone can choose. So `fornax-av` never decodes in
your process: every decode runs in a [worker process](/docs/guides/isolation/) of its own, which confines itself
before it reads its first input. There is no in-process mode, and no setting that turns one on.

## Set up

Add `fornax-av`, and FFmpeg's natives jar for your machine: `fornax-ffmpeg-<os>-<arch>`, for `linux-x86_64`,
`linux-aarch64`, `macos-aarch64` and `windows-x86_64`. With Maven, `fornax-av` brings in the right one by itself (its
POM depends on `fornax-ffmpeg`, whose profiles pick the jar by OS and architecture, as `fornax-natives` does):

```xml
<dependency>
    <groupId>org.fornax4j</groupId>
    <artifactId>fornax-av</artifactId>
</dependency>
```

With Gradle, which doesn't activate a dependency's profiles, name the jar for the machine that builds:

```kotlin
val ffmpeg = when {
    System.getProperty("os.name").startsWith("Mac") -> "macos-aarch64"
    System.getProperty("os.name").startsWith("Windows") -> "windows-x86_64"
    else -> "linux-x86_64"   // or linux-aarch64
}

dependencies {
    implementation(platform("org.fornax4j:fornax-bom:0.4.2"))
    implementation("org.fornax4j:fornax-av")
    runtimeOnly("org.fornax4j:fornax-ffmpeg-$ffmpeg")
}
```

Both take their versions from `fornax-bom` ([Maven and Gradle](/docs/maven-and-gradle/)). Run with
`--enable-native-access=ALL-UNNAMED`, as for any Fornax4j app. The worker extracts the jar's libraries to Fornax4j's
cache (`-Dfornax.cache.dir` moves it) and checks each against the SHA-256 the jar lists.

## Decode

<!-- snippet: AudioDecoding#decode -->
```java
import org.fornax4j.Audio;
import org.fornax4j.av.AudioDecoder;
import org.fornax4j.av.AvException;
import org.fornax4j.av.Channels;
import org.fornax4j.av.Decode;

try (var decoder = AudioDecoder.open()) {             // its worker process starts on the first decode
    Decode speech = Decode.DEFAULT.withSampleRate(16000).withChannels(Channels.MONO)
            .withMaxDuration(Duration.ofMinutes(10)).withTimeLimit(Duration.ofSeconds(20));
    Audio a = decoder.decode(upload, speech);          // MP3, Ogg Opus or Vorbis, FLAC, WebM, WAV
    Audio b = decoder.decode(file, speech);            // read here, handed to the worker as bytes
    var info = decoder.probe(upload);                  // container, codec, channels, rate, duration
} catch (AvException e) {
    switch (e.reason()) {
        case UNSUPPORTED_FORMAT -> { /* e.getMessage() names what the build reads */ }
        case CORRUPT, TOO_LONG, TOO_LARGE, TIMED_OUT, DECODER_CRASHED -> { /* refuse the upload */ }
    }
}
```

`decode` takes a `byte[]`, a `Path` or an `InputStream`; a file or stream is read in your process, up to the input
limit, and its bytes are handed to the worker, which gives them to FFmpeg through a read callback. FFmpeg never opens a
file or a connection: the build has no protocols at all. `probe` reads the headers only: the container, the codec,
the channels, the sample rate and the duration the container gives.

Each `AudioDecoder` keeps one worker, started on the first call and reused after it: past the first call, a decode
costs the decoding and the copy back. Calls on one decoder run one at a time; open more decoders to decode in
parallel. Close a decoder to end its worker.

**Sample rate and channels.** `withSampleRate` resamples through libswresample (0, the default, keeps the input's).
`Channels.MONO` averages two channels, as `Audio.mono()` does; `STEREO` puts a mono input on both sides as it is;
`ORIGINAL` keeps one or two channels as they are. More than two are mixed down to two by libswresample's standard
matrix first. A mono result has the same samples on both sides of the `Audio`.

## Limits

Every `Decode` has limits, and past one the decode stops with an `AvException` saying which:

| Limit | Default | Past it |
|---|---|---|
| `maxDuration` | 30 minutes | `TOO_LONG`: by the container's word before decoding, then by what is decoded |
| `maxInputBytes` | 100 MiB | `TOO_LARGE`, before anything is sent to the worker |
| `maxDecodedBytes` | 512 MiB | `TOO_LARGE`: the PCM out, as 32-bit floats, every channel counted |
| `timeLimit` | 60 seconds | `TIMED_OUT`: FFmpeg's interrupt callback stops the decode; a decoder that hasn't stopped two seconds later is killed with its worker |
| `withContainers`, `withCodecs` | the build's | `UNSUPPORTED_FORMAT`: narrows what the build reads, never widens it |

The other reasons: `UNSUPPORTED_FORMAT` for anything the build doesn't read (its message lists what it reads),
`CORRUPT` for invalid data (the demuxers and decoders run strict: a checksum or bitstream error fails the input rather
than being skipped), a file cut short before its audio, or one with no audio in it; and `DECODER_CRASHED` when the
decoder crashed its worker. A crash fails only that input: the worker restarts (after a short backoff that grows with
crashes in a row), and the next decode runs in the new one. No message ever quotes the input: not its tags, not its
bytes, not the worker's crash report, which the worker doesn't write (it could hold bytes of the input).

Some damage can't be told from sound: FLAC drops a frame whose checksum fails and goes on with the next, and Opus has
no checksum, so garbage in the middle of those decodes as noise, as it would in any decoder of them.

## Live streams

<!-- snippet: AudioDecoding#stream -->
```java
import org.fornax4j.av.PushDecoder;

try (PushDecoder live = decoder.stream(Decode.DEFAULT.withSampleRate(16000).withChannels(Channels.MONO))) {
    for (ByteBuffer chunk : chunks) {                  // WebM/Opus from a browser's MediaRecorder, say
        live.feed(chunk);
        listener.accept(live.pull());                  // what has been decoded so far
    }
    listener.accept(live.finish());                    // the rest, at the stream's end
}
```

A `PushDecoder` decodes in its decoder's worker as the chunks arrive, in any sizes: what `pull` and `finish` give,
put together, is what a one-shot decode of the whole input gives. Its time limit counts the time spent decoding, not
the time waiting for the next chunk. One difference: a stream can't seek, and an MP3 decoded as one may come out a
frame or so longer or shorter at its ends than the same file decoded whole. After a failure, every call on the stream
throws the same `AvException`.

## The formats

What the bundled build reads, and nothing else ([#894](https://github.com/liberation-data/fornax4j/issues/894)):
patent-free or expired-patent codecs only.

| Container | Codecs |
|---|---|
| Ogg (`ogg`) | Opus, Vorbis, FLAC |
| WebM and Matroska audio (`matroska`) | Opus, Vorbis, FLAC, PCM |
| MP3 (`mp3`) | MP3 |
| FLAC (`flac`) | FLAC |
| WAV (`wav`) | PCM (8, 16, 24 and 32-bit integer, 32 and 64-bit float), μ-law, A-law |

No AAC (so no M4A), H.264, HEVC or any video. `AudioDecoder.formats()` gives the build's list of containers and
codecs, read from the one list the build is made from (`native/ffmpeg/allowlist.properties`), and an
`UNSUPPORTED_FORMAT` names them.

## The worker, and how it is confined

The worker is Fornax4j's child JVM ([Isolation](/docs/guides/isolation/)): a trimmed environment, no core files, a
heartbeat, and a new process after a crash. `fornax-av` adds:

- **A small heap**, `-Xmx256m`, and the serial collector, unless the `Worker.Options` you open the decoder with give
  their own. Decoded PCM goes back to your process in chunks as it is decoded, so the worker never holds a whole
  decode.
- **Memory limits**: FFmpeg's largest single allocation is capped (`av_max_alloc`, 256 MiB), and on Linux the worker
  sets its own `RLIMIT_AS` and `RLIMIT_DATA` at what it uses once started plus 1 GiB.
- **No crash report** (`-XX:+SuppressFatalErrorMessage`): a JVM's report holds memory near the crash.
- **A deadline** on every call, as above.

Then it confines itself, after its JVM and libraries have loaded and before it reads its first input:

- **Linux: Landlock**, on every thread of the worker at once. It reads its JDK, its class path and the FFmpeg
  libraries, and nothing else: not your files, not `/etc`, not `/proc` beyond its own. It writes nothing but its own
  shared-memory folder (what it answers through). It runs no program. It can't bind, connect or send on a TCP socket,
  or (on kernels with Landlock ABI 10) a UDP one, nor reach an abstract Unix socket or signal a process outside it. That
  needs Landlock ABI 4 (Linux 6.7) and a kernel that confines every thread of a process at once
  (`LANDLOCK_RESTRICT_SELF_TSYNC`); a JVM always has many threads, and a rule set on one of them alone leaves the
  others' rights within reach of code running in it. Where the kernel can't, the decoder refuses to decode, saying why.
  To decode there anyway, open it with `Confinement.DEFAULT.withWhenUnconfined(Confinement.Unconfined.WARN)`: it logs
  a warning and decodes with what the kernel offers (Landlock on the decoding threads alone, or none).
- **macOS: no sandbox.** macOS's sandbox can't be entered by a JVM that wasn't started with its entitlements, and
  macOS doesn't enforce `RLIMIT_AS` or `RLIMIT_DATA` on mapped memory. The worker is still a separate process with a
  small heap, FFmpeg's allocation cap and the deadline.
- **Windows: a job object.** The worker puts itself in one: no child processes, no more committed memory than its heap
  plus 1 GiB and some for the JVM, and no reach into other processes' windows or the clipboard. It doesn't lower
  itself to low integrity: it couldn't write the shared-memory files it answers through then.

<!-- snippet: AudioDecoding#options -->
```java
import org.fornax4j.Worker;
import org.fornax4j.av.Confinement;

var decoder = AudioDecoder.open(Worker.Options.DEFAULT.withJvmArgs("-Xmx512m"),
        Confinement.DEFAULT.withNativeMemory(2L << 30)          // 2 GiB beyond what the worker starts with
                .withWhenUnconfined(Confinement.Unconfined.WARN)); // decode on a kernel without Landlock, warning
```

## FFmpeg's licence, and your own build

The `fornax-ffmpeg` jars hold FFmpeg 9.1's libavutil, libavcodec, libavformat and libswresample, under the
**LGPL 2.1 or later**, built without any of FFmpeg's GPL or nonfree parts, with no encoders, muxers, protocols or
devices, and with no library found on the build machine. Each jar carries the LGPL's text, its NOTICE and `SOURCE.txt`
(the release, its commit, the configure line and the script) under `META-INF/ffmpeg/`, and its `-sources` jar holds the
exact FFmpeg tarball it was built from. They stay separate shared libraries, loaded at run time: `fornax-av` and your
code stay under their own licences. Beside them is `libfornax_av`, `fornax-av`'s small C shim (Apache 2.0), which
links them dynamically and gives Java a stable ABI, so Java never reads FFmpeg's structures.

The LGPL lets you swap in your own build of FFmpeg, modified or not, of the same major versions (the numbers in the
libraries' file names: libavutil 61, libswresample 7, libavcodec 63 and libavformat 63). Put your four libraries and a
`libfornax_av` in one folder (the jar's, or one `native/ffmpeg/build.sh` builds against your FFmpeg's headers), and
point the worker at it:

```
-Dfornax.ffmpeg.library.path=/opt/my-ffmpeg
```

Every `-Dfornax.*` property reaches the worker. The shim checks the libraries' major versions against the headers it
was built with, and refuses others, saying which. Your build decodes only what the bundled list allows all the same:
the worker holds every input to it.
