---
title: Audio decoding
description: Decode MP3, Ogg Opus and Vorbis, FLAC, WebM and WAV uploads and live streams to Fornax4j's Audio with fornax-av, through FFmpeg's LGPL libraries in a confined worker process, never in your JVM.
---

Fornax4j's `fornax-av` module turns audio files and live streams into Fornax4j's `Audio` (float PCM, at the sample
rate and channels you ask for), ready for [speech to text](/docs/guides/speech-to-text/) or
[stem separation](/docs/guides/stem-separation/). It decodes with [FFmpeg](https://ffmpeg.org)'s libraries, built
LGPL-only and with nothing in them but what it needs.

A decoder parses whatever bytes it is given, and an upload is bytes anyone can choose. So `fornax-av` never decodes in
your process: every decode runs in a [worker process](/docs/guides/isolation/) of its own, confined by the kernel
from its first instruction. There is no in-process mode, and no setting that turns one on.

**`fornax-av` decodes only on Linux for now.** On macOS and Windows its worker isn't confined yet, so it refuses: a
decoder's first call throws an `IllegalStateException` saying so, whatever its `Confinement`. Confinement for both
comes in a later release ([below](#the-worker-and-how-it-is-confined)).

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
    implementation(platform("org.fornax4j:fornax-bom:0.4.12"))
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

A time limit's kill is aimed at the worker serving that call, and only while the call runs: your process doesn't note
a process id to kill later, but kills whatever worker is running the call when its deadline comes, unless the call has
returned by then. A deadline that comes just as its call returns kills nothing, so it never ends a worker that the
next call is using.

The other reasons: `UNSUPPORTED_FORMAT` for anything the build doesn't read (its message lists what it reads),
`CORRUPT` for invalid data (the demuxers and decoders run strict: a checksum or bitstream error fails the input rather
than being skipped), a file cut short before its audio, or one with no audio in it; and `DECODER_CRASHED` when the
decoder crashed its worker. A crash fails what that worker was decoding: the input, and any live stream open in it
(streams decode in their decoder's worker, beside its calls), so give streams that mustn't fail together decoders of
their own. The worker restarts (after a short backoff that grows with crashes in a row), and the next decode runs in
the new one. No message ever quotes the input: not its tags, not its
bytes, not the worker's crash report, which the worker doesn't write (it could hold bytes of the input).

Some damage can't be told from sound: FLAC drops a frame whose checksum fails and goes on with the next, and Opus has
no checksum, so garbage in the middle of those decodes as noise, as it would in any decoder of them. The same goes for
WAV's PCM, μ-law and A-law, where any bytes are valid samples.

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

**What streams hold has a budget.** A stream's decoder reads its chunks as it decodes, and the PCM it decodes waits in
the worker for your next `pull`. All the streams of one decoder share one budget for both: the input fed and not yet
read, and the PCM decoded and not yet pulled. It is an eighth of the worker's heap (32 MiB with the default
`-Xmx256m`), or what `Confinement.withStreamBudget` sets; `decoder.streamBudget()` gives it in bytes. Raise it only
with the heap: a feed is copied into the worker's heap twice before it is checked, beside what the streams hold.

- **Decoding pauses until you pull.** When a stream's next block of PCM doesn't fit, its decoder stops and waits.
  A `pull` hands the PCM over and gives its share back, and paused decoders, that stream's or any other's, go on.
  The wait isn't decoding time, so it never counts toward the time limit. Pull from every stream you feed: one you
  leave unpulled keeps its share, and can pause the others.
- **A feed that doesn't fit is refused** with `AvException.Reason.BACKLOGGED`, and only the feed: nothing of the
  chunk is taken (the buffer's position stays where it was), and the stream goes on, unlike after any other
  `AvException`. Pull from a stream (or finish or close one), then feed the chunk again. Unread input alone may take
  half the budget, so the other half is always room for PCM: a chunk larger than half the budget is refused every
  time, so feed it in smaller ones.
- **Finish and close don't wait on the budget.** `finish` takes the rest of its stream as it is decoded (one block
  may go past the budget meanwhile), and `close` stops a stream at once, paused or not.

A chunk counts until its decoder has read all of it, and PCM until it is pulled. A stream gives its share back as it
goes, and all of it when it finishes, fails or is closed. The worker keeps to the budget itself, whatever your process
checks.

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
- **A stream budget**, across all its streams, for unread input and unpulled PCM: an eighth of its heap unless you
  set one ([Live streams](#live-streams)).

- **No processes.** Nothing in the worker starts a program, and it is started with a guard that makes sure of it:
  `ProcessBuilder` and `Runtime.exec` fail there (an invalid `jdk.lang.Process.launchMechanism`), and the worker
  checks the guard is set before it decodes.

**Linux: Landlock and a system-call filter, from the first instruction.** A JVM can't confine itself with Landlock: by
the time it could, it has dozens of threads, and confining them all at once needs a kernel few have. So the worker's
JVM is started through `fornax-av-sandbox`, a small single-threaded program (Apache 2.0) that ships beside FFmpeg's
libraries in the Linux jars. It connects to your process (the worker's channel for calls and results, which it passes
to the JVM as its standard input), sets `no_new_privs`, confines itself with Landlock and a seccomp system-call
filter, then runs `java` in its own place. All of them carry across `execve`, so every thread the worker's JVM ever
has is confined from its first instruction. The worker never opens a connection of its own: it uses the one it was
given, and ends when your process closes it or exits. The rules, worked out by your process before each start and
handed to it on its command line:

- **Read**: the JDK (and what links in it lead to outside it, such as a distribution's time-zone data), the worker's
  class path, the FFmpeg folder, the system libraries those link to (libc and the like, found as the dynamic loader
  finds them), the loader's cache, glibc's locale data, and the worker's own `/proc/self/status` (for its memory
  limits). Nothing else: not your files, not `/etc`, not the rest of `/proc` or `/sys`. The JVM does without what it
  would read there; in a container it sees the host's CPU count, as cgroup files are out of reach (its heap is set
  anyway).
- **Write**: its shared-memory folder alone (below).
- **Run**: `java` and its dynamic loader, which the kernel opens to start it. Nothing else: not a shell, not a JDK
  helper, not a file it wrote. (The loader can load a program it may read, as `ld.so FILE` does, and Landlock doesn't
  govern mapping a file as code; whatever runs that way runs in the worker's own confinement, which every process it
  starts inherits.)
- **Sockets**: it can't open network or local sockets. The system-call filter denies making one of any kind (`socket`,
  and `io_uring`, which can make them too) with `EPERM`, on every kernel; it allows pairs of connected Unix stream
  sockets, which reach nothing but each other (Java makes one as it starts). Landlock denies TCP as well, and, where
  the kernel's ABI has them, UDP (ABI 10), abstract Unix sockets (6) and Unix sockets by path (9).
- **Signals**: it can't signal other processes. The filter lets `kill`, `tgkill` and the like name only the worker
  itself (not its process group, which is your application's), denies `pidfd_send_signal`, and denies asking the
  kernel to send another process `SIGIO` (`F_SETOWN`). From ABI 6 Landlock denies signals outside it too. Landlock
  also keeps it from tracing or reading the memory of other processes, on every ABI.

A denied call fails with `EPERM`, never a signal, so the JVM goes on without it (it takes a refused socket as no
IPv6, say). `fornax-av-sandbox --abi` prints your kernel's Landlock ABI.

Inside, before its first input, the worker checks that it is confined (it can't list `/`, and making a socket fails
with `EPERM`), and refuses to decode if it isn't.

**The shared-memory folder.** Big payloads go between your process and the worker through files in a folder under
`/dev/shm`, made for each worker. Three things hold for it, each enforced and tested:

1. **Private to the worker.** It is made with mode `0700`, owned by you; your process checks that before it starts
   the worker, and `fornax-av-sandbox` checks again (not a link, your user's, `0700`) and refuses to start otherwise.
2. **Nothing runs from it.** Landlock lets the worker write files there, but not run them: running is allowed on
   `java` and its loader alone (the loader's way round that, above, stays as confined). Where `/dev/shm` is mounted
   `noexec`, that holds too.
3. **Deleted after use.** Your process deletes it when the decoder closes (before `close()` returns) and when the
   worker ends any other way, a crash or a kill included.

**The kernel it needs: Landlock ABI 4, Linux 6.7 or later**, with Landlock on (it is in most distributions' default
`lsm=` list), and seccomp filters (`CONFIG_SECCOMP_FILTER`, in every distribution's kernel), on x86_64 or aarch64.
Where there is less, the decoder refuses to decode, saying what the kernel has. Where Landlock is missing or older, you
can decode anyway: open it with `Confinement.DEFAULT.withWhenUnconfined(Confinement.Unconfined.WARN)`, and it logs a
warning and decodes in a worker that neither Landlock nor the filter confines (still a separate process, with the
limits above). A kernel with Landlock ABI 4 but no seccomp filters it refuses whatever the `Confinement`, with
`fornax-av-sandbox`'s line saying so.

**macOS and Windows: not yet.** The worker isn't confined there yet, so `fornax-av` refuses to decode on them,
whatever the `Confinement`. Confining it there (macOS's App Sandbox, Windows' AppContainer) is a later release's work.

<!-- snippet: AudioDecoding#options -->
```java
import org.fornax4j.Worker;
import org.fornax4j.av.Confinement;

var decoder = AudioDecoder.open(Worker.Options.DEFAULT.withJvmArgs("-Xmx512m"),
        Confinement.DEFAULT.withNativeMemory(2L << 30)          // 2 GiB beyond what the worker starts with
                .withStreamBudget(64L << 20)                 // unread input + unpulled PCM, across streams (default: an eighth of the heap)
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
`libfornax_av` in one folder (the jar's, or one `native/ffmpeg/build.sh` builds against your FFmpeg's headers), with
`fornax-av-sandbox` beside them on Linux (the jar's, or `build.sh`'s: the worker is started through the one in that
folder), and point the worker at it:

```
-Dfornax.ffmpeg.library.path=/opt/my-ffmpeg
```

Every `-Dfornax.*` property reaches the worker. The shim checks the libraries' major versions against the headers it
was built with, and refuses others, saying which. Your build decodes only what the bundled list allows all the same:
the worker holds every input to it.
