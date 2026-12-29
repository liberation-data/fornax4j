---
title: Maven and Gradle
description: Add Fornax4j to a Maven or Gradle build from Maven Central - the org.fornax4j engine modules, the natives jar for each platform, and how a GPU backend is chosen.
---

From the first release, Fornax4j is on Maven Central under the group **`org.fornax4j`**. A build needs two things: an
engine module, and the **natives jar** for your platform, which holds the engines' native libraries. Your app then
needs no native build of its own.

For a complete app to copy, see [`samples/hello-fornax`](https://github.com/liberation-data/fornax4j/tree/main/samples/hello-fornax):
a standalone Gradle and Maven project that streams a chat reply from Qwen3 4B. Fetch the model, then run
`./gradlew run` or `mvn -q compile exec:java`. To try it against a Fornax4j you built, `./gradlew publishToMavenLocal`
in the Fornax4j repository and run the sample with `-PfornaxLocal=true -PfornaxVersion=<version>` (Gradle) or
`-Dfornax.version=<version>` (Maven), `<version>` being the one in that repository's `gradle.properties`, a `-SNAPSHOT`.

## The artifacts

The Java modules, each with sources and javadoc jars:

| Artifact | |
|---|---|
| `fornax-llama` | language and vision language models, embeddings and reranking (llama.cpp, with `mtmd` for images) |
| `fornax-tts` | text to speech (llama.cpp's audio generation) |
| `fornax-sd` | images and video (stable-diffusion.cpp) |
| `fornax-acestep` | ACE-Step songs (acestep.cpp) |
| `fornax-yue2` | YuE2 songs (yue2.cpp) |
| `fornax-whisper` | speech to text with word timings (whisper.cpp) |
| `fornax-demucs` | stem separation: vocals and backing, drums, bass, ... (stems.cpp) |
| `fornax-onnx` | ONNX models through ONNX Runtime, on the CPU for now ([below](#onnx-models)) |
| `fornax-server` | an OpenAI-compatible HTTP server over the engines (the JDK's, no framework; through `fornax-core`, `org.tukaani:xz`) |
| `fornax-jitllm` | language and embedding models in Java on the GPU, through TornadoVM ([jitllm](/docs/guides/jitllm/)) |
| `fornax-core` | what they share; each engine module brings it in, and it brings in `fornax-api`, `fornax-gpu-arbiter` and `org.tukaani:xz` ([XZ for Java](https://tukaani.org/xz/java.html), 0BSD, to unpack the natives jar: its one dependency outside the JDK and Fornax4j) |
| `fornax-gpu-arbiter` | the GPU gate: who computes on a GPU when work of different kinds shares it, live before interactive before batch before background ([Sharing the GPU](/docs/guides/model-pool/#sharing-the-gpu)). Plain Java with nothing of Fornax4j's in its API, JDK only, so any Java program can use it to share a GPU politely; `fornax-core` brings it in |
| `fornax-api` | ask for a capability (`Fornax.open()`, `Chat`, `Embedder`, `Reranker`, `Transcriber`, `ImageMaker`, `ImageEditor`, `Speaker`, `SongMaker`, `StemSeparator`, `VideoMaker`), JDK only: on a Fornax4j Server, or in-process with the engine modules here (`fornax-llama` for chat, embeddings, reranking and Qwen3-ASR's transcription, `fornax-whisper` for Whisper's, `fornax-sd` for images, their edits and video, `fornax-tts` for speech, `fornax-acestep` and `fornax-yue2` for songs, `fornax-demucs` for stems) |
| `fornax` | every engine at once, for `Fornax.open()` in-process: `fornax-api`, `fornax-core`, `fornax-llama`, `fornax-whisper`, `fornax-tts`, `fornax-sd`, `fornax-acestep`, `fornax-yue2` and `fornax-demucs`, with no code of its own. Not `fornax-jitllm` (TornadoVM) or `fornax-onnx` (ONNX Runtime's natives); add those, and the natives jar, yourself |
| `fornax-cli` | the [`fornax` command](/docs/guides/cli/), with `Main-Class` set, for `jbang org.fornax4j:fornax-cli:0.4.10`. Its POM takes the natives through `fornax-natives` (below), so Maven and JBang pick the host's jar; a Gradle build adds one itself |
| `fornax-bom` | the versions of all of these and the natives below, to import once |

The natives, one jar per platform and GPU backend, each with all seven engines' libraries:

| Natives artifact | Platform | GPU backend |
|---|---|---|
| `fornax-natives-linux-x86_64-vulkan` | Linux x86-64 (glibc 2.39 or newer: Ubuntu 24.04, Fedora 40 or newer) | Vulkan (AMD, Intel, NVIDIA) |
| `fornax-natives-macos-aarch64-metal` | macOS 13.3 or newer on Apple silicon | Metal |
| `fornax-natives-windows-x86_64-vulkan` | Windows 10 or 11 on x86-64 | Vulkan (AMD, Intel, NVIDIA) |
| `fornax-natives-windows-x86_64-cpu` | Windows 10 or 11 on x86-64 | none: the CPU, for a machine with no GPU |

`fornax-natives` is a POM that depends on the one for the building machine (Maven only): on Windows, the Vulkan one.

The natives jars have a version of their own: the release that last changed them, which may be an earlier one than the
rest. The BOM names it, so give a natives jar no version of its own, as below. Fornax4j refuses to load natives built
from other sources than the ones its release names, and says which version it needs.

On Linux and Windows, the GPU's Vulkan driver must be installed; on Linux it usually is. The Linux natives jar is about 130 MB.

The Java packages keep their names: `org.fornax4j`, `org.fornax4j.llama` and so on.

## Gradle

In `build.gradle.kts`, pick the natives jar for the machine that builds:

```kotlin
val os = System.getProperty("os.name")
val fornaxNatives = when {
    os.startsWith("Mac") -> "macos-aarch64-metal"
    os.startsWith("Windows") -> "windows-x86_64-vulkan"
    else -> "linux-x86_64-vulkan"
}

dependencies {
    implementation(platform("org.fornax4j:fornax-bom:0.4.10"))  // versions for everything below
    implementation("org.fornax4j:fornax-llama")
    runtimeOnly("org.fornax4j:fornax-natives-$fornaxNatives")
}
```

Add more engine modules (`fornax-sd`, `fornax-tts`, ...) the same way, without a version; one natives jar covers all of
them. Gradle doesn't run Maven's OS profiles, so `fornax-natives` gives a Gradle build nothing: name the jar as above.

## Maven

Import the BOM once, then add modules without versions. `fornax-natives` brings in the natives jar for the machine
that builds: Maven activates its profiles by the OS and arch, so your POM needs none.

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>org.fornax4j</groupId>
            <artifactId>fornax-bom</artifactId>
            <version>0.4.10</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <dependency>
        <groupId>org.fornax4j</groupId>
        <artifactId>fornax-llama</artifactId>
    </dependency>
    <dependency>
        <groupId>org.fornax4j</groupId>
        <artifactId>fornax-natives</artifactId>
        <type>pom</type>
        <scope>runtime</scope>
    </dependency>
</dependencies>
```

To ship for another platform than the one building, name its natives jar instead (`fornax-natives-macos-aarch64-metal`,
version from the BOM).

## A release before Maven Central has it

Each release reaches Maven Central some minutes to hours after it is announced, while Central syncs it. To use one
sooner, add Liberation Data's own repository. It holds the latest release only, the same signed files that went to
Central, so add it as well as Central, never instead. Gradle asks it after Central, for Fornax4j alone; Maven asks a
POM's repositories before Central, for every dependency, and finds only Fornax4j's there.

Gradle:

```kotlin
repositories {
    mavenCentral()
    maven("https://maven.liberation-data.com") { content { includeGroup("org.fornax4j") } }
}
```

Maven:

```xml
<repositories>
    <repository>
        <id>liberation-data</id>
        <url>https://maven.liberation-data.com</url>
        <snapshots><enabled>false</enabled></snapshots>
    </repository>
</repositories>
```

## ONNX models

`fornax-onnx` runs ONNX models through ONNX Runtime 1.29.0, in process through FFM, on the CPU for now. ONNX Runtime
comes in natives jars of its own, `fornax-onnxruntime-<os>-<arch>`, for `linux-x86_64`, `linux-aarch64` and
`macos-aarch64`: built from ONNX Runtime's release commit without telemetry. One jar serves every backend, so it is
found whatever `fornax.backend` says. Their version is ONNX Runtime's and a build number, such as `1.29.0-1`, not
Fornax4j's: the BOM has it, so leave it out as for the other modules.

- **Maven:** add `org.fornax4j:fornax-onnxruntime` (type `pom`, scope `runtime`) beside `fornax-onnx`. Its profiles
  pick the jar for the machine, as `fornax-natives` does.
- **Gradle:** add the jar for your platform, such as `runtimeOnly("org.fornax4j:fornax-onnxruntime-linux-x86_64")`.
- **Windows:** there's no such jar yet. Point `-Dfornax.onnxruntime.lib` at Microsoft's `onnxruntime.dll` (in its Maven
  Central jar, `com.microsoft.onnxruntime:onnxruntime:1.29.0`, under `ai/onnxruntime/native/win-x64/`). Not tested on
  Windows yet ([#291](https://github.com/liberation-data/fornax4j/issues/291)).

ONNX Runtime's telemetry is off. Microsoft's own builds send telemetry by default, on Linux and macOS too; Fornax4j sets
`ORT_DISABLE_TELEMETRY` before the library loads (and `DisableTelemetryEvents` for Windows' trace events).
`-Dfornax.onnxruntime.telemetry=true` leaves it on.

## Running

Run with `--enable-native-access=ALL-UNNAMED`, as for any Fornax4j app.

The first time an engine loads, Fornax4j unpacks the natives jar's libraries into a per-version cache and loads them
from there:

- Linux: `~/.cache/fornax/<version>/<platform>/` (`$XDG_CACHE_HOME/fornax/...` when that is set)
- macOS: `~/Library/Caches/fornax/<version>/<platform>/`

Move the cache with `-Dfornax.cache.dir` or `FORNAX_CACHE_DIR`. A natives jar holds its libraries as one
`natives.tar.xz` (under half the jar's old size) and a `natives.sha256` giving each library's name, size and SHA-256.
Fornax4j unpacks the archive into a temporary folder beside `<platform>/`, checks every library against that list, and
only then renames the folder into place, so a run never loads a half-unpacked library; that takes a few seconds, once
per version. Several JVMs starting at once take turns: the first unpacks, the others find its folder. The folder is
reused for as long as it holds the jar's list and libraries of the sizes it gives. An archive that holds anything but
those libraries (a folder, a link, a name with a path), or that is cut short or doesn't match its list, is refused, and
nothing of it is kept. Natives jars up to 0.3.14, and ONNX Runtime's, hold the libraries themselves: each is copied to a
temporary file and moved into place, and reused for as long as it matches the jar's. A directory Fornax4j creates is
yours alone (0700), and one of yours that others may write to has that taken away. One that belongs to someone else
(other than root), that others may write to and you can't change, or that others could replace (a directory above it is
theirs, or is writable by them and not sticky) is refused, so give each user a cache of their own, somewhere only they
can write.

## Choosing a backend

Each natives jar is one platform and one GPU backend, so **the jar you add is the choice**.

- Natives jars for different platforms can sit side by side. To ship one build for every platform, add both;
  Fornax4j loads the one for the machine it runs on.
- If jars for several backends of the same platform are on the classpath, `-Dfornax.backend=vulkan` (or the
  `FORNAX_BACKEND` environment variable) picks one. Otherwise Fornax4j prefers Metal, then CUDA, HIP, Vulkan and the CPU,
  in that order. The first engine library a JVM loads fixes its backend for the life of the JVM, and its later
  libraries come from the same backend even if `fornax.backend` changes after. Once a GPU build has run there without
  a GPU (`fornax.allowCpu`), running on the CPU stays allowed. A shared server started after that refuses to start if
  its file names another backend or `allow-cpu=false`.
- For HIP (ROCm), CUDA or anything else without a natives jar, build the libraries yourself
  ([Choosing a GPU backend](/docs/guides/gpu-backends/)) and point `-Dfornax.library.path` at them. An explicit path
  always wins over a natives jar.

The full search order is then:

1. `-Dfornax.<name>.lib`, an exact file;
2. `-Dfornax.library.path`;
3. `FORNAX_LIBRARY_PATH`;
4. a natives jar on the classpath.

The first three must be full paths.
