package org.fornax4j.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.LocalModels;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.HubException;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelSet.Kind;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ModelsTest {
    @TempDir Path root;

    FornaxHub hub() throws Exception {
        Path cache = root.resolve("hub");
        put(cache, "Qwen/Qwen3-0.6B-GGUF", "Qwen3-0.6B-Q8_0.gguf");
        put(cache, "some/Multi-GGUF", "m-Q4_K_M.gguf");
        put(cache, "some/Multi-GGUF", "m-Q8_0.gguf");
        put(cache, "some/Multi-GGUF", "mmproj-m-F16.gguf");
        put(cache, "Serveurperso/ACE-Step-1.5-GGUF", "vae-BF16.gguf");   // one part of the ACE-Step sets
        put(cache, "ggerganov/whisper.cpp", "ggml-base.en.bin");
        return FornaxHub.builder().cacheRoot(cache).modelFolders(ModelFolders.none()).offline(true).build();
    }

    /**
     * A file in the hub layout: a blob, and a snapshot link to it. A catalogue file's blob is named its sha256, so the
     * catalogue's pin takes the link for it, from whichever commit.
     */
    static void put(Path cache, String repo, String file) throws Exception {
        Path repoDir = cache.resolve("models--" + repo.replace("/", "--"));
        String name = org.fornax4j.hub.ModelCatalog.source(repo, file).map(s -> s.sha256()).orElse(file + ".blob");
        Path blob = repoDir.resolve("blobs/" + name);
        Files.createDirectories(blob.getParent());
        Files.writeString(blob, file);
        Path snap = repoDir.resolve("snapshots/abc/" + file);
        Files.createDirectories(snap.getParent());
        Files.createSymbolicLink(snap, snap.getParent().relativize(blob));
    }

    static final java.util.Set<Kind> CHAT = java.util.EnumSet.of(Kind.CHAT, Kind.VISION);

    @Test
    void chatFindsPathsAliasesAndReposInTheCacheWithoutDownloading() throws Exception {
        var hub = hub();
        var err = new ByteArrayOutputStream();
        var ps = new PrintStream(err, true, StandardCharsets.UTF_8);
        Path file = Files.writeString(root.resolve("local.gguf"), "x");
        assertEquals(file, Models.fetch(file.toString(), CHAT, "chat", true, hub, ps, false).file("gguf"));
        Path alias = Models.fetch("qwen3-0.6b", CHAT, "chat", true, hub, ps, false).file("gguf");
        assertEquals("Qwen3-0.6B-Q8_0.gguf", alias.getFileName().toString());
        assertEquals(alias, Models.fetch("Qwen/Qwen3-0.6B-GGUF", CHAT, "chat", true, hub, ps, false).file("gguf"));   // one model in the repo
        assertEquals("m-Q8_0.gguf", Models.fetch("some/Multi-GGUF:q8_0", CHAT, "chat", true, hub, ps, false).file("gguf").getFileName().toString());
        assertEquals("m-Q4_K_M.gguf", Models.fetch("some/Multi-GGUF:m-Q4_K_M.gguf", CHAT, "chat", true, hub, ps, false).file("gguf").getFileName().toString());
        assertEquals("", err.toString(StandardCharsets.UTF_8), "all in the cache: nothing said");
    }

    @Test
    void chatDownloadsWhatIsMissingAndRefusesOtherKindsFirst() throws Exception {
        var hub = hub();
        var err = new ByteArrayOutputStream();
        var ps = new PrintStream(err, true, StandardCharsets.UTF_8);
        // missing: pulled (this hub is offline, so the pull stops at the first file, after saying what it fetches)
        var offline = assertThrows(HubException.class, () -> Models.fetch("qwen3-4b", CHAT, "chat", true, hub, ps, false));
        assertEquals(HubException.Reason.OFFLINE, offline.reason());
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("[fornax] downloading qwen3-4b"), err.toString());
        // a split model missing a part is finished, not used (offline: the missing part stops it)
        put(hub.cacheRoot(), "some/Split-GGUF", "s-Q4_K_M-00001-of-00002.gguf");
        assertThrows(HubException.class, () -> Models.fetch("some/Split-GGUF:Q4_K_M", CHAT, "chat", true, hub, ps, false));
        err.reset();
        var image = assertThrows(Main.Failure.class, () -> Models.fetch("flux2-klein", CHAT, "chat", true, hub, ps, false));
        assertTrue(image.getMessage().startsWith("flux2-klein is an image model; chat takes a chat model: qwen3-0.6b"), image.getMessage());
        assertTrue(image.getMessage().contains(", or a vision-language model: qwen3-vl-4b"), image.getMessage());
        assertEquals("", err.toString(StandardCharsets.UTF_8), "refused before any download");
        var unknown = assertThrows(Main.Failure.class, () -> Models.fetch("what", CHAT, "chat", true, hub, ps, false));
        assertTrue(unknown.getMessage().startsWith("No such file or model: what"), unknown.getMessage());
    }

    @Test
    void offlineARepoWithSeveralModelsInTheCacheSaysToNameOne() throws Exception {
        var hub = hub();
        var ps = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        // the cache alone can't pick one, and the Hub can't be asked: name one, rather than "needs the Hub"
        var several = assertThrows(IllegalArgumentException.class, () -> Models.fetch("some/Multi-GGUF", CHAT, "chat", true, hub, ps, false));
        assertTrue(several.getMessage().contains("name one") && several.getMessage().contains("some/Multi-GGUF:m-Q8_0.gguf"),
                several.getMessage());
        assertFalse(several.getMessage().contains("mmproj"), several.getMessage());
        // nothing in the cache matches: the Hub would be asked, so offline says so
        var none = assertThrows(HubException.class, () -> Models.fetch("some/Multi-GGUF:IQ2", CHAT, "chat", true, hub, ps, false));
        assertEquals(HubException.Reason.OFFLINE, none.reason());
        // a named revision is fetched as pull fetches it, not taken from main's copy in the cache
        var revision = assertThrows(HubException.class, () -> Models.fetch("some/Multi-GGUF@dev:Q8_0", CHAT, "chat", true, hub, ps, false));
        assertEquals(HubException.Reason.OFFLINE, revision.reason());
    }

    /** Not offline, but nothing answers at the Hub's address: the same as offline, by the cache. */
    @Test
    void anUnreachableHubWithSeveralModelsInTheCacheSaysToNameOne() throws Exception {
        int port;
        try (var s = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) { port = s.getLocalPort(); }   // closed: refused
        Path cache = hub().cacheRoot();
        var hub = FornaxHub.builder().cacheRoot(cache).modelFolders(ModelFolders.none()).token(null).offline(false)
                .endpoint(java.net.URI.create("http://127.0.0.1:" + port)).reserveBytes(0).build();
        var ps = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        var several = assertThrows(IllegalArgumentException.class, () -> Models.fetch("some/Multi-GGUF", CHAT, "chat", true, hub, ps, false));
        assertTrue(several.getMessage().contains("name one"), several.getMessage());
        // nothing in the cache to name: the Hub that couldn't be reached (#1274), the connection's failure its cause,
        // not a refusal made up for it
        var none = assertThrows(HubException.class, () -> Models.fetch("some/Multi-GGUF:IQ2", CHAT, "chat", true, hub, ps, false));
        assertEquals(HubException.Reason.UNREACHABLE, none.reason(), none.toString());
        assertInstanceOf(java.net.ConnectException.class, none.getCause(), none.toString());
    }

    @Test
    void testRunsChatImageAndSongModelsButNotOthers() throws Exception {
        var hub = hub();
        var ps = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        assertEquals("Qwen3-0.6B-Q8_0.gguf", Models.fetch("qwen3-0.6b", SmokeTest.KINDS, "test", true, hub, ps, false).file("gguf").getFileName().toString());
        var speech = assertThrows(Main.Failure.class, () -> Models.fetch("kokoro", SmokeTest.KINDS, "test", true, hub, ps, false));
        assertTrue(speech.getMessage().startsWith("kokoro is a speech model; test takes a chat model"), speech.getMessage());
        assertTrue(speech.getMessage().contains("an image model: flux2-klein") && speech.getMessage().contains("a song model: ace-step-turbo"),
                speech.getMessage());
    }

    /** A real download for chat, from a Hub on localhost: the file lands in the cache and its path comes back. */
    @Test
    void chatDownloadsFromTheHub() throws Exception {
        String commit = "0123456789abcdef0123456789abcdef01234567";
        byte[] content = "not really a gguf".getBytes(StandardCharsets.UTF_8);
        String etag = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content));
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            byte[] body = new byte[0];
            int code = 404;
            if (path.equals("/api/models/fresh/model-GGUF/revision/main")) {
                code = 200;
                body = ("{\"sha\": \"" + commit + "\", \"siblings\": [{\"rfilename\": \"model-Q8_0.gguf\", \"size\": " + content.length + "}]}")
                        .getBytes(StandardCharsets.UTF_8);
            } else if (path.matches("/fresh/model-GGUF/resolve/(main|" + commit + ")/model-Q8_0.gguf")) {
                code = 200;
                ex.getResponseHeaders().set("X-Repo-Commit", commit);
                ex.getResponseHeaders().set("ETag", "\"" + etag + "\"");
                if (ex.getRequestMethod().equals("HEAD")) ex.getResponseHeaders().set("Content-Length", String.valueOf(content.length));
                else body = content;
            }
            boolean head = ex.getRequestMethod().equals("HEAD");
            ex.sendResponseHeaders(code, head || body.length == 0 ? -1 : body.length);
            if (!head) ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        try {
            var hub = FornaxHub.builder().cacheRoot(root.resolve("empty")).modelFolders(ModelFolders.none()).token(null).offline(false)
                    .endpoint(java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort())).reserveBytes(0).build();
            var err = new ByteArrayOutputStream();
            Path gguf = Models.fetch("fresh/model-GGUF:Q8_0", CHAT, "chat", true, hub, new PrintStream(err, true, StandardCharsets.UTF_8), false)
                    .file("gguf");
            assertArrayEquals(content, Files.readAllBytes(gguf));
            assertTrue(gguf.startsWith(root.resolve("empty")), gguf.toString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fetchTakesOneKindAndPullsWhatIsMissing() throws Exception {
        var hub = hub();
        var err = new ByteArrayOutputStream();
        var ps = new PrintStream(err, true, StandardCharsets.UTF_8);
        var whisper = Models.fetch("whisper-base.en", Kind.TRANSCRIPTION, "transcribe", true, hub, ps, false);
        assertEquals("ggml-base.en.bin", whisper.file("model").getFileName().toString());
        assertEquals("whisper-base.en", whisper.set().id());
        assertEquals("", err.toString(StandardCharsets.UTF_8), "nothing to download, so nothing said");

        Path file = Files.writeString(root.resolve("my.bin"), "x");   // a path, for a command that loads one file
        assertEquals(file, Models.fetch(file.toString(), Kind.TRANSCRIPTION, "transcribe", true, hub, ps, false).file("model"));
        assertEquals(Path.of("Qwen3-0.6B-Q8_0.gguf"), Models.fetch("Qwen/Qwen3-0.6B-GGUF:Q8_0", Kind.VISION, "see", true, hub, ps, false)
                .file("gguf").getFileName());

        // missing: pulled, which offline stops at the first file, after saying what it is fetching
        var offline = assertThrows(HubException.class, () -> Models.fetch("whisper-large-v3-turbo", Kind.TRANSCRIPTION, "transcribe", true, hub, ps, false));
        assertEquals(HubException.Reason.OFFLINE, offline.reason());
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("[fornax] downloading whisper-large-v3-turbo: Whisper large-v3-turbo"), err.toString());
    }

    @Test
    void fetchRefusesTheWrongKindAndUnknownNamesBeforeDownloading() throws Exception {
        var hub = hub();
        var ps = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        var chat = assertThrows(Main.Failure.class, () -> Models.fetch("qwen3-4b", Kind.IMAGE, "image", false, hub, ps, false));
        assertEquals("qwen3-4b is a chat model; image takes an image model: flux2-klein, flux3-klein, qwen-image, qwen-image-edit, z-image-turbo, ernie-image-turbo", chat.getMessage());
        var song = assertThrows(Main.Failure.class, () -> Models.fetch("flux2-klein", Kind.SONG, "song", false, hub, ps, false));
        assertTrue(song.getMessage().startsWith("flux2-klein is an image model; song takes a song model: ace-step-turbo"), song.getMessage());
        var stt = assertThrows(Main.Failure.class, () -> Models.fetch("kokoro", Kind.TRANSCRIPTION, "transcribe", true, hub, ps, false));
        assertTrue(stt.getMessage().contains("takes a speech-to-text model: whisper-large-v3-turbo, whisper-base.en"), stt.getMessage());
        var ref = assertThrows(Main.Failure.class, () -> Models.fetch("some/Multi-GGUF:Q8_0", Kind.IMAGE, "image", false, hub, ps, false));
        assertTrue(ref.getMessage().contains("not a reference"), ref.getMessage());
        var unknown = assertThrows(Main.Failure.class, () -> Models.fetch("what", Kind.SONG, "song", false, hub, ps, false));
        assertTrue(unknown.getMessage().startsWith("No such model: what") && unknown.getMessage().contains("ace-step-turbo"), unknown.getMessage());
        var unknownFile = assertThrows(Main.Failure.class, () -> Models.fetch("what.bin", Kind.TRANSCRIPTION, "transcribe", true, hub, ps, false));
        assertTrue(unknownFile.getMessage().startsWith("No such file or model: what.bin"), unknownFile.getMessage());
        var notWhisper = assertThrows(Main.Failure.class, () -> Models.fetch("Qwen/Qwen3-0.6B-GGUF:Q8_0", Kind.TRANSCRIPTION, "transcribe", true, hub, ps, false));
        assertTrue(notWhisper.getMessage().contains("not a whisper.cpp model"), notWhisper.getMessage());
    }

    @Test
    void aNameThatCannotBeAPathIsStillAName() {
        // On Windows a reference's ':' is no path at all (InvalidPathException); a NUL is the same on every OS.
        String notAPath = "acme/x\0y";
        assertFalse(Models.withoutMmproj(notAPath));
        var ps = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        var e = assertThrows(Main.Failure.class, () -> Models.fetch(notAPath, Kind.SPEECH, "speak", true, hub(), ps, false));
        assertTrue(e.getMessage().startsWith("No such file or model"), e.getMessage());
    }

    @Test
    void aSplitModelMissingAPartIsntListedAsRunnable() throws Exception {
        var hub = hub();
        put(hub.cacheRoot(), "some/Split-GGUF", "s-Q4_K_M-00001-of-00002.gguf");   // part 2 never arrived
        assertEquals(java.util.List.of(), Listing.otherLlms(hub.cacheRoot()).stream()
                .filter(x -> x.repo().equals("some/Split-GGUF")).toList());
    }

    @Test
    void listShowsTheCatalogueAndOtherModels() throws Exception {
        var out = new ByteArrayOutputStream();
        assertEquals(0, Listing.run(hub(), new PrintStream(out, true, StandardCharsets.UTF_8)));
        String s = out.toString(StandardCharsets.UTF_8);
        assertTrue(s.contains("Chat (fornax chat <alias>):\n  qwen3-0.6b"), s);
        assertTrue(s.contains("ace-step-turbo") && s.contains("partly downloaded"), s);   // the VAE alone
        assertTrue(s.contains("some/Multi-GGUF:m-Q8_0.gguf"), s);
        assertFalse(s.contains("Qwen/Qwen3-0.6B-GGUF:"), s);   // a catalogue model shows by its alias
        assertFalse(s.contains("mmproj"), s);
        assertTrue(s.contains("Not downloaded (fornax pull <alias>): ") && s.contains("flux2-klein"), s);
    }

    /**
     * A language model's GGUF whose card, pulled beside it, says it is a text encoder for image models is listed as one
     * for the image sets its shape fits, not as chat (#758); one of no set's shape says it fits none.
     */
    @Test
    void aTextEncoderIsListedForTheImageModelsItFits() throws Exception {
        var hub = hub();
        String card = "---\npipeline_tag: text-to-image\ntags: [text-encoder]\n---\n";
        Object[][] files = {
                {"someone/Klein-TE-GGUF", new Object[]{"general.architecture", "qwen3vl", "qwen3vl.embedding_length", 2560L,
                        "qwen3vl.block_count", 36L, "tokenizer.ggml.model", "gpt2"}, card},
                {"someone/Small-TE-GGUF", new Object[]{"general.architecture", "qwen3", "qwen3.embedding_length", 1024L,
                        "qwen3.block_count", 28L, "tokenizer.ggml.model", "gpt2"}, card},
                {"someone/Plain-GGUF", new Object[]{"general.architecture", "qwen3vl", "qwen3vl.embedding_length", 2560L,
                        "qwen3vl.block_count", 36L, "tokenizer.ggml.model", "gpt2"}, null}};
        for (Object[] f : files) {
            Path snap = Files.createDirectories(hub.cacheRoot().resolve("models--" + ((String) f[0]).replace("/", "--") + "/snapshots/abc"));
            Files.write(snap.resolve("te-Q4_K_M.gguf"), org.fornax4j.hub.GgufHeaderTest.gguf((Object[]) f[1]));
            if (f[2] != null) Files.writeString(snap.resolve("README.md"), (String) f[2]);
        }
        Map<String, String> said = new java.util.HashMap<>();
        for (var l : Listing.otherLlms(hub.cacheRoot())) said.put(l.spec(), l.what());
        assertEquals("a text encoder for flux3-klein (fornax image <set> \"...\" --text-encoder <it>)",
                said.get("someone/Klein-TE-GGUF:te-Q4_K_M.gguf"));
        assertEquals("a text encoder (no matching image model here)", said.get("someone/Small-TE-GGUF:te-Q4_K_M.gguf"));
        assertEquals("chat", said.get("someone/Plain-GGUF:te-Q4_K_M.gguf"), "no card: what its header says");
        var out = new ByteArrayOutputStream();
        assertEquals(0, Listing.run(hub, new PrintStream(out, true, StandardCharsets.UTF_8)));
        assertTrue(out.toString(StandardCharsets.UTF_8).lines().anyMatch(l -> l.contains("someone/Klein-TE-GGUF:te-Q4_K_M.gguf")
                && l.contains("a text encoder for flux3-klein")), out.toString(StandardCharsets.UTF_8));
    }

    /**
     * A language model's GGUF in a ComfyUI set's {@code text_encoders/} folder, already in the cache: used as it is, by
     * {@code fornax chat} as by {@code fornax image --text-encoder} (an engine's per-file option, which takes a part from
     * the Hub too), as a server serves it; only a download of one is refused (#889).
     */
    @Test
    void aSetsPartInTheCacheIsUsedAsItIs() throws Exception {
        var hub = hub();
        String spec = "someone/LTX-Split:split/text_encoders/te-Q4_K_M.gguf";
        Path f = hub.cacheRoot().resolve("models--someone--LTX-Split/snapshots/abc/split/text_encoders/te-Q4_K_M.gguf");
        Files.createDirectories(f.getParent());
        Files.write(f, org.fornax4j.hub.GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"));
        var ps = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        assertTrue(Models.fetch(spec, CHAT, "chat", true, hub, ps, false).file("gguf").endsWith(Path.of("split/text_encoders/te-Q4_K_M.gguf")));
        assertTrue(Models.fetchPart(spec, CHAT, "image --text-encoder", hub, ps, false).file("gguf")
                .endsWith(Path.of("split/text_encoders/te-Q4_K_M.gguf")));
    }

    /**
     * The same part on the Hub, not yet downloaded (#889): {@code fornax chat} refuses it before any download, as a
     * whole model it can't be, while {@code image --text-encoder}'s per-file reference downloads it.
     */
    @Test
    void aSetsPartOnTheHubIsRefusedForChatAndFetchedAsAPart() throws Exception {
        String commit = "0123456789abcdef0123456789abcdef01234567", file = "split/text_encoders/te-Q4_K_M.gguf";
        byte[] content = org.fornax4j.hub.GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2");
        String etag = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content));
        List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            seen.add(ex.getRequestMethod() + " " + path);
            byte[] body = new byte[0];
            int code = 404;
            if (path.equals("/api/models/someone/LTX-Split/revision/main")) {
                code = 200;
                body = ("{\"sha\": \"" + commit + "\", \"siblings\": [{\"rfilename\": \"" + file + "\", \"size\": " + content.length + "}]}")
                        .getBytes(StandardCharsets.UTF_8);
            } else if (path.matches("/someone/LTX-Split/resolve/(main|" + commit + ")/" + file)) {
                code = 200;
                ex.getResponseHeaders().set("X-Repo-Commit", commit);
                ex.getResponseHeaders().set("ETag", "\"" + etag + "\"");
                if (ex.getRequestMethod().equals("HEAD")) ex.getResponseHeaders().set("Content-Length", String.valueOf(content.length));
                else body = content;
            }
            boolean head = ex.getRequestMethod().equals("HEAD");
            ex.sendResponseHeaders(code, head || body.length == 0 ? -1 : body.length);
            if (!head) ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        try {
            var hub = FornaxHub.builder().cacheRoot(root.resolve("empty")).modelFolders(ModelFolders.none()).token(null).offline(false)
                    .endpoint(java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort())).reserveBytes(0).build();
            var ps = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
            String spec = "someone/LTX-Split:" + file;
            var e = assertThrows(IllegalArgumentException.class, () -> Models.fetch(spec, CHAT, "chat", true, hub, ps, false));
            assertTrue(e.getMessage().contains("part of a ComfyUI model set"), e.getMessage());
            assertEquals(List.of("GET /api/models/someone/LTX-Split/revision/main"), seen, "the file list only");
            assertFalse(Files.exists(root.resolve("empty/models--someone--LTX-Split")), "nothing downloaded");
            Path gguf = Models.fetchPart(spec, CHAT, "image --text-encoder", hub, ps, false).file("gguf");
            assertArrayEquals(content, Files.readAllBytes(gguf));
        } finally {
            server.stop(0);
        }
    }

    /**
     * A GGUF pulled by repo before #707 and sitting in the cache is listed by what its header says now, and refused for
     * chat saying what it is, before anything loads: an LTX model's weights, a Flux model's, a TTS model's and one whose
     * header doesn't say are no chat models, as the chat and embedding models beside them still are.
     */
    @Test
    void aFilePulledBeforeIsListedAndLoadedByWhatItsHeaderSaysNow() throws Exception {
        var hub = hub();
        Map<String, Object[]> files = new java.util.LinkedHashMap<>();
        files.put("someone/LTX-Video-GGUF:ltx-Q8_0.gguf", new Object[]{"general.architecture", "ltxv"});
        files.put("someone/Flux-GGUF:flux1-dev-Q8_0.gguf", new Object[]{"general.architecture", "flux"});
        files.put("someone/TTS-GGUF:tts-Q8_0.gguf", new Object[]{"general.architecture", "qwen3tts", "tokenizer.ggml.model", "gpt2"});
        files.put("someone/Odd-GGUF:odd-Q8_0.gguf", new Object[]{"general.architecture", "qwen3"});
        // an older MiniLM conversion: a BERT encoder with no pooling type, which pools nothing (#748)
        files.put("someone/MiniLM-GGUF:all-MiniLM-L6-v2-Q8_0.gguf", new Object[]{"general.architecture", "bert", "tokenizer.ggml.model", "bert"});
        // a TTS and a speech-recognition model on chat architectures, told by the projector beside each (#736)
        files.put("someone/Orpheus-GGUF:orpheus-Q8_0.gguf", new Object[]{"general.architecture", "llama", "tokenizer.ggml.model", "llama"});
        files.put("someone/Orpheus-GGUF:mmproj-orpheus-F16.gguf", new Object[]{"clip.has_gen_audio_encoder", true});
        files.put("someone/Asr-GGUF:asr-Q8_0.gguf", new Object[]{"general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"});
        files.put("someone/Asr-GGUF:mmproj-asr-F16.gguf", new Object[]{"clip.has_audio_encoder", true, "clip.projector_type", "qwen3a"});
        files.put("someone/Chat-GGUF:c-Q8_0.gguf", new Object[]{"general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"});
        files.put("someone/Embed-GGUF:e-Q8_0.gguf", new Object[]{"general.architecture", "bert", "bert.pooling_type", 2L,
                "tokenizer.ggml.model", "t5"});
        for (var e : files.entrySet()) {
            String[] rf = e.getKey().split(":");
            Path f = hub.cacheRoot().resolve("models--" + rf[0].replace("/", "--") + "/snapshots/abc/" + rf[1]);
            Files.createDirectories(f.getParent());
            Files.write(f, org.fornax4j.hub.GgufHeaderTest.gguf(e.getValue()));
        }
        var out = new ByteArrayOutputStream();
        assertEquals(0, Listing.run(hub, new PrintStream(out, true, StandardCharsets.UTF_8)));
        String s = out.toString(StandardCharsets.UTF_8);
        Map<String, String> said = new java.util.HashMap<>();
        for (var l : Listing.otherLlms(hub.cacheRoot())) said.put(l.spec(), l.what());
        assertEquals("an image or video model's weights (ltxv): only its catalogue set runs it", said.get("someone/LTX-Video-GGUF:ltx-Q8_0.gguf"));
        assertEquals("an image or video model's weights (flux): only its catalogue set runs it", said.get("someone/Flux-GGUF:flux1-dev-Q8_0.gguf"));
        assertEquals("a text-to-speech model (qwen3tts): only its catalogue set runs it", said.get("someone/TTS-GGUF:tts-Q8_0.gguf"));
        assertEquals("unknown: its header doesn't say (qwen3, no tokenizer)", said.get("someone/Odd-GGUF:odd-Q8_0.gguf"));
        assertEquals(LocalModels.unpooled("bert"), said.get("someone/MiniLM-GGUF:all-MiniLM-L6-v2-Q8_0.gguf"));
        assertEquals("a text-to-speech model (llama): only its catalogue set runs it", said.get("someone/Orpheus-GGUF:orpheus-Q8_0.gguf"));
        assertEquals("a speech-recognition model (qwen3): only its catalogue set runs it", said.get("someone/Asr-GGUF:asr-Q8_0.gguf"));
        assertEquals("chat", said.get("someone/Chat-GGUF:c-Q8_0.gguf"));
        assertEquals("embeddings: fornax server -m, then POST /v1/embeddings", said.get("someone/Embed-GGUF:e-Q8_0.gguf"));
        assertTrue(s.lines().anyMatch(l -> l.contains("someone/LTX-Video-GGUF:ltx-Q8_0.gguf") && l.endsWith("only its catalogue set runs it")), s);
        var ps = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        for (String spec : List.of("someone/LTX-Video-GGUF:ltx-Q8_0.gguf", "someone/Flux-GGUF:flux1-dev-Q8_0.gguf",
                "someone/TTS-GGUF:tts-Q8_0.gguf", "someone/Odd-GGUF:odd-Q8_0.gguf", "someone/MiniLM-GGUF:all-MiniLM-L6-v2-Q8_0.gguf", "someone/Orpheus-GGUF:orpheus-Q8_0.gguf",
                "someone/Asr-GGUF:asr-Q8_0.gguf")) {
            var refused = assertThrows(Main.Failure.class, () -> Models.fetch(spec, CHAT, "chat", true, hub, ps, false), spec);
            assertTrue(refused.getMessage().startsWith(spec + " is "), refused.getMessage());
            assertTrue(refused.getMessage().contains("; chat takes a chat model"), refused.getMessage());
        }
        assertEquals("someone/Chat-GGUF:c-Q8_0.gguf", Models.fetch("someone/Chat-GGUF:c-Q8_0.gguf", CHAT, "chat", true, hub, ps, false).name());
    }

    @Test
    void aNameInTheCacheStaysOnItsLineInAnError() throws Exception {
        var hub = hub();
        var ps = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        put(hub.cacheRoot(), "odd/Names-GGUF", "a\nfornax: b.gguf");
        put(hub.cacheRoot(), "odd/Names-GGUF", "c.gguf");
        put(hub.cacheRoot(), "odd/Names-GGUF", "d\nfornax: e/w.bin");
        var several = assertThrows(IllegalArgumentException.class, () -> Models.fetch("odd/Names-GGUF", CHAT, "chat", true, hub, ps, false));
        assertTrue(several.getMessage().contains("odd/Names-GGUF:a?fornax: b.gguf\n"), several.getMessage());
        var other = assertThrows(Main.Failure.class, () -> Models.fetch("odd/Names-GGUF:w.bin", CHAT, "chat", true, hub, ps, false));
        assertTrue(other.getMessage().contains(" names d?fornax: e/w.bin, not a GGUF model"), other.getMessage());
        var role = assertThrows(IllegalStateException.class, () -> new Models.Fetched("m", null, java.util.Map.of("f\ng.gguf", root)).file("gguf"));
        assertEquals("m has no gguf among [f?g.gguf]", role.getMessage());
    }

    @Test
    void theListingPrintsNoCachedNameThatATerminalActsOn() throws Exception {
        var hub = hub();
        put(hub.cacheRoot(), "odd/Names-GGUF", "a\u001b[2J\nb.gguf");
        var out = new ByteArrayOutputStream();
        Listing.run(hub, new PrintStream(out, true, StandardCharsets.UTF_8));
        String s = out.toString(StandardCharsets.UTF_8);
        assertTrue(s.contains("odd/Names-GGUF:a?[2J?b.gguf"), s);
        assertFalse(s.contains("\u001b"), s);
    }

    /**
     * A detection model is listed under the server's route, which runs it (#751); a segmentation model has no command to
     * run it: listed under its kind, as one run from Java.
     */
    @Test
    void listShowsDetectionUnderTheServerAndSegmentationAsRunFromJava() throws Exception {
        var hub = hub();
        put(hub.cacheRoot(), "onnx-community/grounding-dino-tiny-ONNX", "tokenizer.json");
        put(hub.cacheRoot(), "onnx-community/sam2.1-hiera-tiny-ONNX", "onnx/vision_encoder.onnx");
        var out = new ByteArrayOutputStream();
        assertEquals(0, Listing.run(hub, new PrintStream(out, true, StandardCharsets.UTF_8)));
        String s = out.toString(StandardCharsets.UTF_8);
        assertTrue(s.contains("Detection (fornax server -m <alias>, then POST /v1/detections):\n  grounding-dino-tiny"), s);
        assertTrue(s.contains("Segmentation (from Java):\n  sam2.1-tiny"), s);
    }

    /** A voice activity detector runs inside a transcription: listed under the flag that uses it, not as one run from Java. */
    @Test
    void listShowsTheVadUnderTranscribeVad() throws Exception {
        var hub = hub();
        put(hub.cacheRoot(), "ggml-org/whisper-vad", "ggml-silero-v6.2.0.bin");
        var out = new ByteArrayOutputStream();
        assertEquals(0, Listing.run(hub, new PrintStream(out, true, StandardCharsets.UTF_8)));
        String s = out.toString(StandardCharsets.UTF_8);
        assertTrue(s.contains("Voice activity detection (fornax transcribe --vad):\n  silero-vad"), s);
    }

    /**
     * An embedding set is listed under the server that serves it (#671), as no fornax command embeds, once: its repo's
     * GGUF isn't listed again among the other models in the cache.
     */
    @Test
    void listShowsTheEmbeddingSetsUnderTheServer() throws Exception {
        var hub = hub();
        put(hub.cacheRoot(), "ggml-org/bge-m3-Q8_0-GGUF", "bge-m3-q8_0.gguf");
        var out = new ByteArrayOutputStream();
        assertEquals(0, Listing.run(hub, new PrintStream(out, true, StandardCharsets.UTF_8)));
        String s = out.toString(StandardCharsets.UTF_8);
        assertTrue(s.contains("Embeddings (fornax server -m <alias>, then POST /v1/embeddings):\n  bge-m3 "), s);
        assertEquals(1, s.lines().filter(l -> l.contains("bge-m3")).count(), "listed once: " + s);
        assertTrue(s.contains("Not downloaded (fornax pull <alias>): ") && s.contains("qwen3-embedding-0.6b"), s);
    }

    /**
     * The catalogue's reranker is listed under the server that serves it (#745), as the embedding sets are, once: its
     * repo's GGUF isn't listed again among the other models in the cache.
     */
    @Test
    void listShowsTheRerankerUnderTheServer() throws Exception {
        var hub = hub();
        put(hub.cacheRoot(), "ggml-org/Qwen3-Reranker-0.6B-Q8_0-GGUF", "qwen3-reranker-0.6b-q8_0.gguf");
        var out = new ByteArrayOutputStream();
        assertEquals(0, Listing.run(hub, new PrintStream(out, true, StandardCharsets.UTF_8)));
        String s = out.toString(StandardCharsets.UTF_8);
        assertTrue(s.contains("Reranking (fornax server -m <alias>, then POST /v1/rerank):\n  qwen3-reranker-0.6b "), s);
        assertEquals(1, s.lines().filter(l -> l.contains("qwen3-reranker-0.6b")).count(), "listed once: " + s);
    }

    /** transcribe --vad pulls silero-vad when it isn't downloaded (offline here, so the pull stops), before Whisper loads. */
    @Test
    void transcribeVadPullsSileroVadFirst() throws Exception {
        var hub = hub();
        Path wav = root.resolve("a.wav");
        org.fornax4j.Audio.ofMono(new float[16000], 16000).writeWav(wav.toFile());
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var offline = assertThrows(HubException.class, () -> Transcribe.run(
                Args.parse(java.util.List.of(wav.toString(), "--vad"), Transcribe.OPTIONS, Transcribe.FLAGS), hub,
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8)));
        assertEquals(HubException.Reason.OFFLINE, offline.reason());
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("[fornax] downloading silero-vad"), err.toString());
        assertFalse(err.toString(StandardCharsets.UTF_8).contains("[fornax] loading"), err.toString());
        assertEquals("", out.toString(StandardCharsets.UTF_8));
    }
}
