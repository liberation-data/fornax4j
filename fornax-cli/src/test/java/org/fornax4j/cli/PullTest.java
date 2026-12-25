package org.fornax4j.cli;

import org.fornax4j.http.TestHttpServers;
import org.fornax4j.hub.RepoIndex;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.HfCache;
import org.fornax4j.LocalModels;
import org.fornax4j.hub.HubException;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.GgufHeaderTest;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelKinds;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelSet;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code fornax pull} of a repo's files against a fake Hub on localhost: the file list from the Hub's API, the files
 * through {@link FornaxHub} (HEAD for commit, size and hash, then the CDN). No network, no GPU.
 */
class PullTest {
    static final String REPO = "acme/Tiny-GGUF", GATED = "acme/Gated-GGUF", COMMIT = "0123456789abcdef0123456789abcdef01234567";
    /** A repo whose files are named in lower case, as some are (#547): listed only. */
    static final String LOWER = "acme/lower-GGUF";

    @TempDir Path root;
    HttpServer server;
    final List<String> requests = new CopyOnWriteArrayList<>(), cdnAuth = new CopyOnWriteArrayList<>();
    byte[] model, readme;
    ByteArrayOutputStream out;

    @BeforeEach
    void start() throws Exception {
        // a chat model's header (a tokenizer is what makes a GGUF one to chat with), then 300 kB in all
        byte[] header = GgufHeaderTest.gguf("general.architecture", "llama", "tokenizer.ggml.model", "llama");
        model = java.util.Arrays.copyOf(header, 300_000);
        for (int i = header.length; i < model.length; i++) model[i] = (byte) (i * 31);
        readme = "# Tiny\n".getBytes(StandardCharsets.UTF_8);
        server = TestHttpServers.create(new InetSocketAddress("127.0.0.1", 0));
        int port = server.getAddress().getPort();
        server.createContext("/api/models/", ex -> {
            requests.add("API " + ex.getRequestURI().getPath());
            String path = ex.getRequestURI().getPath();
            String repo = path.equals("/api/models/" + REPO + "/revision/main") || path.equals("/api/models/" + REPO + "/revision/" + COMMIT) ? REPO
                    : path.equals("/api/models/" + GATED + "/revision/main") ? GATED : null;
            if (path.equals("/api/models/" + LOWER + "/revision/main")) {
                send(ex, 200, """
                        {"id": "%s", "sha": "%s", "siblings": [
                          {"rfilename": "lower-f16.gguf", "blobId": "a", "size": 30},
                          {"rfilename": "lower-q4_k_m.gguf", "blobId": "b", "size": 10},
                          {"rfilename": "lower-q8_0.gguf", "blobId": "c", "size": 20}]}""".formatted(LOWER, COMMIT).getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (repo == null) { send(ex, 404, new byte[0]); return; }
            String json = """
                    {"id": "%s", "sha": "%s", "siblings": [
                      {"rfilename": "README.md", "blobId": "x", "size": %d},
                      {"rfilename": "tiny-Q8_0.gguf", "blobId": "y", "size": %d, "lfs": {"sha256": "%s", "size": %d}},
                      {"rfilename": "tiny-Q4_0.gguf", "blobId": "z", "size": 10, "lfs": {"sha256": "%s", "size": 10}}]}"""
                    .formatted(repo, COMMIT, readme.length, model.length, sha256(model), model.length, "f".repeat(64));
            send(ex, 200, json.getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/", ex -> {   // /<repo>/resolve/<rev>/<path>, HEAD and GET
            String path = ex.getRequestURI().getPath();
            requests.add(ex.getRequestMethod() + " " + path);
            if (path.startsWith("/" + GATED + "/")) {
                ex.getResponseHeaders().set("X-Error-Code", "GatedRepo");
                send(ex, 401, new byte[0]);
                return;
            }
            String prefix = "/" + REPO + "/resolve/" + (path.startsWith("/" + REPO + "/resolve/" + COMMIT + "/") ? COMMIT : "main") + "/";
            if (!path.startsWith(prefix)) { send(ex, 404, new byte[0]); return; }
            var h = ex.getResponseHeaders();
            h.set("X-Repo-Commit", COMMIT);
            switch (path.substring(prefix.length())) {
                case "README.md" -> {   // a small git file the Hub serves itself
                    h.set("ETag", "\"" + gitSha1(readme) + "\"");
                    send(ex, 200, readme);
                }
                case "tiny-Q8_0.gguf" -> {   // an LFS file: a redirect to the CDN
                    h.set("X-Linked-Etag", "\"" + sha256(model) + "\"");
                    h.set("X-Linked-Size", String.valueOf(model.length));
                    h.set("Location", "http://localhost:" + port + "/cdn/" + sha256(model));
                    send(ex, 302, new byte[0]);
                }
                default -> { h.set("X-Error-Code", "EntryNotFound"); send(ex, 404, new byte[0]); }
            }
        });
        server.createContext("/cdn/", ex -> {
            requests.add("CDN " + ex.getRequestURI().getPath());
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            if (auth != null) cdnAuth.add(auth);
            send(ex, 200, model);
        });
        server.start();
    }

    @AfterEach
    void stop() { TestHttpServers.stop(server); }

    private static void send(HttpExchange ex, int code, byte[] body) throws IOException {
        boolean head = ex.getRequestMethod().equals("HEAD");
        if (head) ex.getResponseHeaders().set("Content-Length", String.valueOf(body.length));
        ex.sendResponseHeaders(code, head || body.length == 0 ? -1 : body.length);
        if (!head && body.length > 0) ex.getResponseBody().write(body);
        ex.close();
    }

    URI endpoint() { return URI.create("http://127.0.0.1:" + server.getAddress().getPort()); }

    FornaxHub hub() {
        return FornaxHub.builder().cacheRoot(root.resolve("hub")).endpoint(endpoint()).token("hf_secret")
                .modelFolders(ModelFolders.none()).reserveBytes(0).retryDelay(Duration.ofMillis(10)).build();
    }

    private int pull(String input, String... argv) throws IOException {
        out = new ByteArrayOutputStream();
        var ps = new PrintStream(out, true, StandardCharsets.UTF_8);
        var in = new BufferedReader(new StringReader(input == null ? "" : input));
        return new Pull(hub(), new RepoIndex(endpoint(), "hf_secret"), ps, ps, in, input != null)
                .run(Args.parse(List.of(argv), Pull.OPTIONS, Set.of()));
    }

    Path snapshot(String file) { return root.resolve("hub/models--acme--Tiny-GGUF/snapshots/" + COMMIT + "/" + file); }

    private String listed(List<String> names, boolean terminal) throws IOException { return listed(names, terminal, "\n"); }

    private String listed(List<String> names, boolean terminal, String input) throws IOException {
        var b = new ByteArrayOutputStream();
        var ps = new PrintStream(b, true, StandardCharsets.UTF_8);
        String files = String.join(",", names.stream().map(n -> "{\"rfilename\":" + org.fornax4j.Json.quote(n) + ",\"size\":5}").toList());
        var hub2 = TestHttpServers.create(new InetSocketAddress("127.0.0.1", 0));
        hub2.createContext("/", ex -> send(ex, 200, ("{\"sha\":\"" + COMMIT + "\",\"siblings\":[" + files + "]}").getBytes(StandardCharsets.UTF_8)));
        hub2.start();
        try {
            new Pull(hub(), new RepoIndex(URI.create("http://127.0.0.1:" + hub2.getAddress().getPort()), null), ps, ps,
                    new BufferedReader(new StringReader(input)), terminal).run(Args.parse(List.of(REPO), Pull.OPTIONS, Set.of()));
        } finally {
            TestHttpServers.stop(hub2);
        }
        return b.toString(StandardCharsets.UTF_8);
    }

    @Test
    void aRepoListingPrintsNoNameThatATerminalActsOn() throws Exception {
        for (boolean gguf : new boolean[]{true, false}) {
            String ext = gguf ? ".gguf" : ".bin";
            String s = listed(List.of("a\u202eb" + ext, "c" + ext, "evil\u001b[2J" + ext, "line\nbreak" + ext), gguf);
            assertTrue(s.contains("a?b" + ext) && s.contains(" c" + ext), s);
            assertFalse(s.contains("evil") || s.contains("break") || s.contains("\u001b") || s.contains("\u202e"), s);
        }
    }

    @Test
    void aCommandToCopyHasNoNameThatAShellReads() throws Exception {
        for (String ext : new String[]{".gguf", ".bin"}) {
            String join = ext.equals(".gguf") ? ":" : " ";
            String s = listed(List.of("$(touch x)-Q4_K_M" + ext, "-o" + ext, "good-Q8_0" + ext), false);
            assertTrue(s.contains("fornax pull " + REPO + join + "good-Q8_0" + ext), s);
            s = listed(List.of("$(touch x)-Q4_K_M" + ext), false);
            assertTrue(s.contains("fornax pull " + REPO + join + "FILE") && !s.contains("fornax pull " + REPO + join + "$("), s);
        }
    }

    @Test
    void downloadsIntoTheHubLayout() throws Exception {
        assertEquals(0, pull(null, REPO, "README.md", "tiny-Q8_0.gguf"));
        Path snap = snapshot("tiny-Q8_0.gguf");
        assertTrue(Files.isSymbolicLink(snap));
        assertEquals(Path.of("../../blobs/" + sha256(model)), Files.readSymbolicLink(snap));
        assertArrayEquals(model, Files.readAllBytes(snap));
        assertArrayEquals(readme, Files.readAllBytes(snapshot("README.md")));
        assertEquals(COMMIT, Files.readString(root.resolve("hub/models--acme--Tiny-GGUF/refs/main")));
        assertTrue(out.toString().contains("[2/2] tiny-Q8_0.gguf  100%"), out.toString());
        assertTrue(out.toString().contains("Try it: fornax chat " + REPO + ":tiny-Q8_0.gguf"), out.toString());
        assertEquals(snap, Models.fetch(REPO + ":Q8_0", java.util.EnumSet.of(org.fornax4j.hub.ModelSet.Kind.CHAT), "chat", true, hub(),
                new java.io.PrintStream(java.io.OutputStream.nullOutputStream()), false).file("gguf"));
        assertEquals(List.of(), cdnAuth, "the token goes to the Hub only");

        requests.clear();   // a second pull finds both on disk and asks the Hub for nothing but the list
        assertEquals(0, pull(null, REPO, "tiny-Q8_0.gguf"));
        assertTrue(out.toString().contains("tiny-Q8_0.gguf  300 kB  (already downloaded)"), out.toString());
        assertEquals(List.of("API /api/models/" + REPO + "/revision/main"), requests);
    }

    @Test
    void theCommandsThatMakeThingsPullAReferenceFirst() throws Exception {
        out = new ByteArrayOutputStream();
        var ps = new PrintStream(out, true, StandardCharsets.UTF_8);
        var m = Models.fetch(REPO + ":Q8_0", org.fornax4j.hub.ModelSet.Kind.VISION, "see", true, hub(), ps, false);
        assertEquals(snapshot("tiny-Q8_0.gguf"), m.file("gguf"));
        assertTrue(out.toString().contains("[fornax] downloading " + REPO + ":Q8_0\n"), out.toString());
        assertTrue(out.toString().contains("tiny-Q8_0.gguf  100%"), out.toString());   // fornax pull's progress line

        out.reset();   // then from the cache: no Hub, nothing said
        requests.clear();
        assertEquals(snapshot("tiny-Q8_0.gguf"), Models.fetch(REPO + ":Q8_0", org.fornax4j.hub.ModelSet.Kind.VISION, "see",
                true, hub(), ps, false).file("gguf"));
        assertEquals("", out.toString());
        assertEquals(List.of(), requests);
    }

    @Test
    void aReferenceToTheWrongKindOfFileIsRefusedBeforeItsDownload() throws Exception {
        out = new ByteArrayOutputStream();
        var ps = new PrintStream(out, true, StandardCharsets.UTF_8);
        var e = assertThrows(Main.Failure.class, () -> Models.fetch(REPO + ":tiny-Q8_0.gguf",
                org.fornax4j.hub.ModelSet.Kind.TRANSCRIPTION, "transcribe", true, hub(), ps, false));
        assertTrue(e.getMessage().contains("not a whisper.cpp model"), e.getMessage());
        assertEquals(List.of("API /api/models/" + REPO + "/revision/main"), requests);   // the file list only
        assertEquals("", out.toString());
    }

    @Test
    void withoutFilesListsTheModelsAndAsksOnATerminal() throws Exception {
        assertEquals(0, pull(null, REPO));
        assertTrue(out.toString().contains("tiny-Q8_0.gguf"), out.toString());
        assertTrue(out.toString().contains("Pick one, e.g.: fornax pull " + REPO + ":"), out.toString());
        assertTrue(HfCache.files(root.resolve("hub"), REPO).isEmpty());

        assertEquals(0, pull("2\n", REPO));   // sorted: tiny-Q4_0, tiny-Q8_0
        assertTrue(Files.isRegularFile(snapshot("tiny-Q8_0.gguf")));
        assertEquals(0, pull("\n", REPO));    // Enter cancels
    }

    /** Q4_K_M is suggested whatever the case of a repo's file names (#547): not its first file, f16 here. */
    @Test
    void theSuggestionIsQ4KMInAnyCase() throws Exception {
        assertEquals(0, pull(null, LOWER));
        String pick = out.toString().lines().filter(l -> l.startsWith("Pick one")).findFirst().orElseThrow(() -> new AssertionError(out));
        assertTrue(pick.contains(LOWER + ":lower-q4_k_m"), pick);
    }

    @Test
    void selectsByNameGlobAndTag() throws Exception {
        var info = new RepoIndex(endpoint(), null).info(REPO, "main");
        assertEquals(COMMIT, info.commit());
        assertEquals(List.of("README.md"), Pull.select(info, null, List.of("*.md")).stream().map(RepoIndex.RepoFile::path).toList());
        assertEquals(List.of("tiny-Q4_0.gguf", "tiny-Q8_0.gguf"),
                Pull.select(info, null, List.of("tiny-*.gguf")).stream().map(RepoIndex.RepoFile::path).sorted().toList());
        assertEquals(model.length, Pull.select(info, "Q8_0", List.of()).get(0).size());
        assertTrue(Pull.select(info, null, List.of()).isEmpty());
        assertThrows(Main.Failure.class, () -> Pull.select(info, "tiny", List.of()));        // two models
        assertThrows(Main.Failure.class, () -> Pull.select(info, null, List.of("nope.bin")));
    }

    @Test
    void aRevisionInTheReference() throws Exception {
        assertEquals(0, pull(null, REPO + "@" + COMMIT + ":Q8_0"));
        assertEquals("API /api/models/" + REPO + "/revision/" + COMMIT, requests.get(0));
        assertTrue(Files.isRegularFile(snapshot("tiny-Q8_0.gguf")));
        var twice = assertThrows(Args.UsageException.class, () -> pull(null, REPO + "@" + COMMIT + ":Q8_0", "--revision", "main"));
        assertTrue(twice.getMessage().contains("give the revision once"), twice.getMessage());
        var url = assertThrows(Args.UsageException.class, () -> pull(null, "https://huggingface.co/" + REPO + "/blob/main/tiny-Q8_0.gguf"));
        assertTrue(url.getMessage().contains("use fornax pull " + REPO + ":tiny-Q8_0.gguf"), url.getMessage());
    }

    @Test
    void aTagCanNameAFileThatIsntAGguf() throws Exception {
        var info = new RepoIndex(endpoint(), null).info(REPO, "main");
        assertEquals(List.of("README.md"), Pull.select(info, "README.md", List.of()).stream().map(RepoIndex.RepoFile::path).toList());
    }

    @Test
    void aGatedRepoSaysWhatToDo() {
        var e = assertThrows(HubException.class, () -> pull(null, GATED, "tiny-Q8_0.gguf"));
        assertEquals(HubException.Reason.ACCESS_DENIED, e.reason());
        assertTrue(e.getMessage().contains("Accept") || e.getMessage().contains("accept"), e.getMessage());
        assertTrue(e.getMessage().contains(GATED), e.getMessage());
    }

    @Test
    void reportsMissingRepos() {
        var e = assertThrows(HubException.class, () -> pull(null, "acme/Nope", "x"));
        assertEquals(HubException.Reason.NOT_FOUND, e.reason());
        assertTrue(e.getMessage().contains("not found"), e.getMessage());
    }

    @Test
    void offlineListsNothingFromTheHub() {
        var e = assertThrows(HubException.class, () -> new RepoIndex(endpoint(), null, true).info(REPO, "main"));
        assertEquals(HubException.Reason.OFFLINE, e.reason());
        assertTrue(e.getMessage().contains("the app made its index offline"), e.getMessage());
        assertEquals(List.of(), requests);
    }

    @Test
    void anUnreachableHubSaysSo() throws Exception {
        int port;
        try (var s = new java.net.ServerSocket(0)) { port = s.getLocalPort(); }   // closed again: nothing listens
        var e = assertThrows(IOException.class, () -> new RepoIndex(URI.create("http://127.0.0.1:" + port), null).info(REPO, "main"));
        String m = Main.describe(e);
        assertTrue(m.contains("couldn't reach") && m.contains("network"), m);
    }

    static String sha256(byte[] b) { return hex("SHA-256", b); }

    static String gitSha1(byte[] b) {
        byte[] header = ("blob " + b.length + "\0").getBytes(StandardCharsets.UTF_8);
        byte[] all = new byte[header.length + b.length];
        System.arraycopy(header, 0, all, 0, header.length);
        System.arraycopy(b, 0, all, header.length, b.length);
        return hex("SHA-1", all);
    }

    static String hex(String algorithm, byte[] b) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(b)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    @Test
    void aUrlsReferenceIsACommandToCopyOnlyIfNoShellReadsIt() {
        String hub = "https://huggingface.co/";
        var e = assertThrows(Args.UsageException.class, () -> pull(null, hub + REPO + "/blob/dev/sub/x.gguf"));
        assertTrue(e.getMessage().endsWith("use fornax pull " + REPO + "@dev:sub/x.gguf"), e.getMessage());
        for (String odd : new String[]{"/blob/main/$(touch x).gguf", "/blob/main/a b.gguf", "/blob/$(x)/a.gguf", "/blob/main/a;x"}) {
            e = assertThrows(Args.UsageException.class, () -> pull(null, hub + REPO + odd));
            assertEquals("a URL isn't a model reference: give org/name[@REV][:TAG]", e.getMessage());
        }
    }

    @Test
    void theTryItLineHasNoNameThatAShellReads() throws Exception {
        Path odd = snapshot("$(touch x).gguf");
        Files.createDirectories(odd.getParent());
        Files.writeString(odd, "12345");
        assertFalse(listed(List.of("$(touch x).gguf"), true, "1\n").contains("Try it"));
        Files.write(snapshot("good.gguf"), model);   // a chat model's header
        assertTrue(listed(List.of("good.gguf"), true, "1\n").contains("Try it: fornax chat " + REPO + ":good.gguf"));
    }

    /** A split GGUF's hint is its first part's header's, the part that holds the metadata (#703). */
    @Test
    void aSplitGgufsHintIsItsFirstPartsHeaders() throws Exception {
        var split = List.of("s-00001-of-00002.gguf", "s-00002-of-00002.gguf");
        Files.createDirectories(snapshot(split.get(0)).getParent());
        Files.write(snapshot(split.get(0)), model);   // a chat model's header
        Files.writeString(snapshot(split.get(1)), "12345");
        assertTrue(listed(split, true, "1\n").contains("Try it: fornax chat " + REPO + ":" + split.get(0) + System.lineSeparator()));
        Files.writeString(snapshot(split.get(0)), "12345");   // the header only in the second part: no chat hint
        Files.write(snapshot(split.get(1)), model);
        assertFalse(listed(split, true, "1\n").contains("Try it"));
    }

    /**
     * A GGUF by repo that no catalogue set uses gets the hint its own header gives, as the server reads it (#703): an
     * embedding model's, a reranker's and a stems.cpp model's are the server's endpoint for it, an encoder for another
     * model's none, and only a language model's chat.
     */
    @Test
    void aGgufByRepoGetsTheHintItsHeaderGives() throws Exception {
        String ref = REPO + ":tiny-Q8_0.gguf";
        final String NOT_RUN = "No command runs " + ref + " on its own: it is ";
        String server = "Try it: fornax server -m " + ref + ", then POST ";
        Object[][] cases = {
                {server + "/v1/embeddings", new Object[]{"general.architecture", "bert", "bert.pooling_type", 2L}},
                {server + "/v1/rerank", new Object[]{"general.architecture", "qwen3", "qwen3.pooling_type", 4L}},
                {server + "/v1/audio/stems",
                        new Object[]{"general.architecture", "htdemucs", "stems.model", "htdemucs"}},
                {null, new Object[]{"general.architecture", "t5encoder"}},
                {"Try it: fornax chat " + ref,
                        new Object[]{"general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"}},
                // an image or video model's GGUF, a TTS model's (with a tokenizer, #706), and one whose header doesn't
                // say: no command runs it, and the line says what it is (#707)
                {NOT_RUN + "the weights of an image or video model (wan)", new Object[]{"general.architecture", "wan"}},
                {NOT_RUN + "the weights of an image or video model (ltxv)", new Object[]{"general.architecture", "ltxv"}},
                {NOT_RUN + "the weights of an image or video model (flux)", new Object[]{"general.architecture", "flux"}},
                {NOT_RUN + "the weights of an image or video model (lumina2)", new Object[]{"general.architecture", "lumina2"}},
                {NOT_RUN + "the weights of an image or video model (sdxl)", new Object[]{"general.architecture", "sdxl"}},
                {NOT_RUN + "a text-to-speech model (zonos3)",
                        new Object[]{"general.architecture", "zonos3", "tokenizer.ggml.model", "gpt2"}},
                {NOT_RUN + "a GGUF whose header doesn't say what it is for (architecture qwen3, no tokenizer)",
                        new Object[]{"general.architecture", "qwen3"}},
                // an embedding model's encoder with no pooling type, as an older MiniLM conversion: pools nothing (#748)
                {NOT_RUN + LocalModels.unpooled("bert"),
                        new Object[]{"general.architecture", "bert", "tokenizer.ggml.model", "bert"}}};
        for (Object[] c : cases) {
            if (Files.exists(root.resolve("hub")))   // a fresh cache, as the file is another each time
                try (var old = Files.walk(root.resolve("hub"))) {
                    old.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
                }
            model = GgufHeaderTest.gguf((Object[]) c[1]);
            assertEquals(0, pull(null, REPO, "tiny-Q8_0.gguf"));
            String said = out.toString(StandardCharsets.UTF_8);
            if (c[0] == null) assertFalse(said.contains("Try it"), said);
            else if (((String) c[0]).startsWith(NOT_RUN)) {
                assertTrue(said.contains(c[0] + ""), said);
                assertFalse(said.contains("Try it"), said);
            } else {
                assertTrue(said.contains(c[0] + "\n") || said.contains(c[0] + System.lineSeparator()), said);
                // then the server's route for it, as a server lists it by this reference once it is in the cache (#747)
                String route = ((String) c[0]).startsWith("Try it: fornax chat") ? "/v1/chat/completions"
                        : ((String) c[0]).substring(server.length());
                assertTrue(said.contains("A Fornax4j Server lists it in GET /v1/models, without -m or a restart: POST "
                        + route + " with \"model\": \"" + ref + "\""), said);
            }
            if (!"Try it: fornax chat ".concat(ref).equals(c[0])) assertFalse(said.contains("fornax chat"), said);
        }
    }

    /**
     * A GGUF on a chat model's architecture beside a projector that makes speech, or only hears it, gets the line that
     * says what it is, not chat's hint (#736).
     */
    @Test
    void aChatHeaderBesideASpeechProjectorGetsNoChatHint() throws Exception {
        byte[] llama = GgufHeaderTest.gguf("general.architecture", "llama", "tokenizer.ggml.model", "llama");
        Path voices = Files.createDirectories(root.resolve("voices")), ears = Files.createDirectories(root.resolve("ears"));
        Path tts = Files.write(voices.resolve("orpheus-Q8_0.gguf"), llama);
        Files.write(voices.resolve("mmproj-orpheus-F16.gguf"), GgufHeaderTest.gguf("clip.has_gen_audio_encoder", true));
        Path asr = Files.write(ears.resolve("asr-Q8_0.gguf"), llama);
        Files.write(ears.resolve("mmproj-asr-F16.gguf"), GgufHeaderTest.gguf("clip.has_audio_encoder", true,
                "clip.projector_type", "qwen3a"));
        String ref = REPO + ":";
        assertTrue(Pull.tryIt(REPO, "orpheus-Q8_0.gguf", tts, null).startsWith("No command runs " + ref
                + "orpheus-Q8_0.gguf on its own: it is a text-to-speech model (llama)"));
        assertTrue(Pull.tryIt(REPO, "asr-Q8_0.gguf", asr, null).startsWith("No command runs " + ref
                + "asr-Q8_0.gguf on its own: it is a speech-recognition model (llama)"));
    }

    /**
     * A file of a catalogue set pulled by repo gives that set's try-it line, whatever its kind (#703): a video model's
     * or an image model's file names the command that runs that set, never chat. A file that is one set's model (its
     * first part) gives that set's, before a set that only shares it.
     */
    @Test
    void aCatalogueSetsFilePulledByRepoGivesTheSetsHint() {
        for (String id : List.of("ltx-2.5-distilled", "flux2-klein", "qwen-image-edit", "bge-m3", "kokoro")) {
            var m = ModelCatalog.require(id);
            var s = m.parts().get(0).primary();
            assertEquals(Pull.tryIt(m), Pull.tryIt(s.repo(), s.file(), null), id);
            assertFalse(Pull.tryIt(s.repo(), s.file(), null).startsWith("Try it: fornax chat"), id);
        }
        for (ModelSet m : ModelCatalog.all())
            for (var part : m.parts())
                for (var s : part.sources()) {
                    var set = ModelKinds.set(s.repo(), s.file());
                    assertTrue(set.isPresent(), m.id() + ": " + s.file());
                    assertEquals(Pull.tryIt(set.get()), Pull.tryIt(s.repo(), s.file(), null), m.id() + ": " + s.file());
                }
        var qwen = ModelCatalog.require("qwen3-4b").parts().get(0).primary();
        assertEquals("Try it: fornax chat qwen3-4b", Pull.tryIt(qwen.repo(), qwen.file(), null));
    }

    /**
     * {@code --kind} overrides what the files say, for a repo they say wrongly (#707): the hint follows it. It is never
     * needed, is checked against the kinds there are, and an alias, which has its own kind, refuses it.
     */
    @Test
    void kindOverridesWhatTheFilesSayForTheHint() throws Exception {
        String ref = REPO + ":tiny-Q8_0.gguf";
        model = GgufHeaderTest.gguf("general.architecture", "qwen3");   // no tokenizer: can't tell
        assertEquals(0, pull(null, REPO, "tiny-Q8_0.gguf"));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("No command runs " + ref), out.toString(StandardCharsets.UTF_8));
        assertEquals(0, pull(null, REPO, "tiny-Q8_0.gguf", "--kind", "chat"));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("Try it: fornax chat " + ref), out.toString(StandardCharsets.UTF_8));
        // --kind is for that pull's line only: the file is still no model to chat with, so fornax chat refuses it
        var refused = assertThrows(Main.Failure.class, () -> Models.fetch(ref, java.util.EnumSet.of(ModelSet.Kind.CHAT, ModelSet.Kind.VISION),
                "chat", true, hub(), new PrintStream(new java.io.ByteArrayOutputStream()), false));
        assertTrue(refused.getMessage().startsWith(ref + " is a GGUF whose header doesn't say"), refused.getMessage());
        assertEquals(0, pull(null, REPO, "tiny-Q8_0.gguf", "--kind", "EMBEDDING"));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("Try it: fornax server -m " + ref + ", then POST /v1/embeddings"));
        assertEquals(0, pull(null, REPO, "tiny-Q8_0.gguf", "--kind", "rerank"));   // a kind since #745
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("Try it: fornax server -m " + ref + ", then POST /v1/rerank"));
        assertEquals(0, pull(null, REPO, "tiny-Q8_0.gguf", "--kind", "video"));
        assertFalse(out.toString(StandardCharsets.UTF_8).contains("Try it"), "no command runs a video model's file by reference");
        var bad = assertThrows(Args.UsageException.class, () -> pull(null, REPO, "tiny-Q8_0.gguf", "--kind", "movie"));
        assertEquals("--kind movie isn't a kind: give one of chat, vision, embedding, rerank, speech, transcription, image, song,"
                + " video, detection, segmentation, vad", bad.getMessage());
        var alias = assertThrows(Args.UsageException.class, () -> pull(null, "qwen3-4b", "--kind", "chat"));
        assertEquals("qwen3-4b is an alias; it is a chat model", alias.getMessage());
        assertTrue(Pull.USAGE.contains("--kind KIND (one of chat, vision, embedding"), Pull.USAGE);
    }

    /** The set a pull by repo makes has the kind its files give, the override's when given, and none it can't tell (#707). */
    @Test
    void aPullByReposSetHasTheKindItsFilesGive() throws Exception {
        var pull = new Pull(hub(), new RepoIndex(endpoint(), null), System.out, System.err,
                new BufferedReader(new StringReader("")), false);
        var files = List.of(new RepoIndex.RepoFile("tiny-Q8_0.gguf", 5));
        assertNull(pull.adHoc(REPO, REPO, "main", files, null).kind(), "not here yet, in no catalogue set: not told");
        assertEquals(ModelSet.Kind.VIDEO, pull.adHoc(REPO, REPO, "main", files, ModelSet.Kind.VIDEO).kind());
        Files.createDirectories(snapshot("x").getParent());
        Files.createDirectories(root.resolve("hub/models--acme--Tiny-GGUF/refs"));
        Files.writeString(root.resolve("hub/models--acme--Tiny-GGUF/refs/main"), COMMIT);
        Files.write(snapshot("tiny-Q8_0.gguf"), GgufHeaderTest.gguf("general.architecture", "ltxv"));
        assertEquals(ModelSet.Kind.VIDEO, pull.adHoc(REPO, REPO, "main", files, null).kind(), "here: by its header");
        var ltx = ModelCatalog.require("ltx-2.5-distilled").parts().get(0).primary();
        assertEquals(ModelSet.Kind.VIDEO, pull.adHoc(ltx.repo(), ltx.repo(), "main",
                List.of(new RepoIndex.RepoFile(ltx.file(), 5)), null).kind(), "a catalogue set's file: the set's");
    }

    /** A model card's front matter that says its model is a text encoder for an image model, as such repos publish them. */
    static final String TEXT_ENCODER_CARD = """
            ---
            base_model: Qwen/Qwen3-VL-4B-Instruct
            pipeline_tag: text-to-image
            tags:
            - text-encoder
            ---
            # A fine-tuned text encoder
            """;

    /**
     * A language model's GGUF whose card says it is a text encoder for image models is said to be one, for the image
     * sets its shape fits, with the command that draws with it, not chat's (#758); the card comes with the pull, into
     * the GGUF's snapshot.
     */
    @Test
    void aTextEncodersPullNamesTheImageModelsItIsFor() throws Exception {
        readme = TEXT_ENCODER_CARD.getBytes(StandardCharsets.UTF_8);
        model = GgufHeaderTest.gguf("general.architecture", "qwen3vl", "qwen3vl.embedding_length", 2560L,
                "qwen3vl.block_count", 36L, "tokenizer.ggml.model", "gpt2");
        String ref = REPO + ":tiny-Q8_0.gguf";
        assertEquals(0, pull(null, REPO, "tiny-Q8_0.gguf"));
        String said = out.toString(StandardCharsets.UTF_8);
        assertTrue(said.contains(ref + " is a text encoder for flux3-klein, as its model card says."
                + System.lineSeparator() + "Try it: fornax image flux3-klein \"a brick kiln at dusk\" --text-encoder " + ref), said);
        assertFalse(said.contains("fornax chat"), said);
        assertEquals(TEXT_ENCODER_CARD, Files.readString(snapshot("README.md")));
        assertTrue(requests.contains("HEAD /" + REPO + "/resolve/" + COMMIT + "/README.md"), requests.toString());

        // a model pulled before its card was: a pull again brings the card, and says what it is
        Files.delete(snapshot("README.md"));
        assertEquals(0, pull(null, REPO, "tiny-Q8_0.gguf"));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("Try it: fornax image flux3-klein"), out.toString(StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(snapshot("README.md")));
    }

    @Test
    void aTextEncoderOfNoImageModelsShapeSaysSoWithoutACommand() throws Exception {
        readme = TEXT_ENCODER_CARD.getBytes(StandardCharsets.UTF_8);
        model = GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.embedding_length", 1024L,
                "qwen3.block_count", 28L, "tokenizer.ggml.model", "gpt2");
        assertEquals(0, pull(null, REPO, "tiny-Q8_0.gguf"));
        String said = out.toString(StandardCharsets.UTF_8);
        assertTrue(said.contains(REPO + ":tiny-Q8_0.gguf is a text encoder (no matching image model here)"), said);
        assertFalse(said.contains("Try it"), said);
    }

    /** The command names the first set's own way to run (an edit model's reference image), then the encoder. */
    @Test
    void aTextEncodersCommandIsItsSetsWithTheEncoder() {
        var edit = ModelCatalog.require("qwen-image-edit");
        assertEquals("o/n:x.gguf is a text encoder for qwen-image-edit, as its model card says." + System.lineSeparator()
                + "Try it: fornax image qwen-image-edit --ref picture.png \"make it night\" --text-encoder o/n:x.gguf",
                Pull.textEncoder("o/n:x.gguf", List.of(edit)));
    }

    @Test
    void theDownloadingHeaderIsPrintedWithoutWhatATerminalActsOn() throws Exception {
        server.createContext("/api/models/" + REPO + "/revision/de", ex -> send(ex, 200, ("{\"sha\":\"" + COMMIT
                + "\",\"siblings\":[{\"rfilename\":\"gone.gguf\",\"size\":5}]}").getBytes(StandardCharsets.UTF_8)));
        out = new ByteArrayOutputStream();
        assertThrows(HubException.class, () -> Models.fetch(REPO + "@de\u001b[2Jv", org.fornax4j.hub.ModelSet.Kind.CHAT, "chat", true,
                hub(), new PrintStream(out, true, StandardCharsets.UTF_8), false));
        String s = out.toString(StandardCharsets.UTF_8);
        assertTrue(s.startsWith("[fornax] downloading " + REPO + "@de?[2Jv"), s);
        assertFalse(s.contains("\u001b"), s);
    }

    /**
     * A fake Hub serving one repo whose files are {@code files} (path to bytes), each straight from the resolve
     * route with its sha256 as the etag, as an LFS file's HEAD gives it after the CDN redirect. Records every request.
     */
    private HttpServer repoHub(String repo, java.util.Map<String, byte[]> files, List<String> seen) throws IOException {
        return repoHub(repo, files, seen, null);
    }

    /** {@link #repoHub(String, java.util.Map, List)}, its model info with {@code cardData} (JSON) where not null. */
    private HttpServer repoHub(String repo, java.util.Map<String, byte[]> files, List<String> seen, String cardData) throws IOException {
        var hub = TestHttpServers.create(new InetSocketAddress("127.0.0.1", 0));
        String siblings = String.join(",", files.entrySet().stream().map(e -> "{\"rfilename\":" + org.fornax4j.Json.quote(e.getKey())
                + ",\"size\":" + e.getValue().length + ",\"lfs\":{\"sha256\":\"" + sha256(e.getValue()) + "\",\"size\":"
                + e.getValue().length + "}}").toList());
        hub.createContext("/api/models/", ex -> {
            seen.add("API " + ex.getRequestURI().getPath());
            send(ex, 200, ("{\"id\":\"" + repo + "\",\"sha\":\"" + COMMIT + "\"" + (cardData == null ? "" : ",\"cardData\":" + cardData)
                    + ",\"siblings\":[" + siblings + "]}").getBytes(StandardCharsets.UTF_8));
        });
        hub.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            seen.add(ex.getRequestMethod() + " " + path);
            String prefix = "/" + repo + "/resolve/";
            byte[] body = null;
            if (path.startsWith(prefix)) {
                String rest = path.substring(prefix.length());
                body = files.get(rest.substring(rest.indexOf('/') + 1));
            }
            if (body == null) { ex.getResponseHeaders().set("X-Error-Code", "EntryNotFound"); send(ex, 404, new byte[0]); return; }
            ex.getResponseHeaders().set("X-Repo-Commit", COMMIT);
            ex.getResponseHeaders().set("ETag", "\"" + sha256(body) + "\"");
            send(ex, 200, body);
        });
        hub.start();
        return hub;
    }

    private int pullFrom(HttpServer hub, String... argv) throws IOException {
        out = new ByteArrayOutputStream();
        var ps = new PrintStream(out, true, StandardCharsets.UTF_8);
        URI at = URI.create("http://127.0.0.1:" + hub.getAddress().getPort());
        var h = FornaxHub.builder().cacheRoot(root.resolve("hub")).endpoint(at).modelFolders(ModelFolders.none())
                .reserveBytes(0).retryDelay(Duration.ofMillis(10)).build();
        return new Pull(h, new RepoIndex(at, null), ps, ps, new BufferedReader(new StringReader("")), false)
                .run(Args.parse(List.of(argv), Pull.OPTIONS, Set.of()));
    }

    /** A community fine-tune in ComfyUI's split/ layout (#889): its files are parts of a set, several variants of each. */
    static java.util.Map<String, byte[]> comfySplit() {
        var m = new java.util.LinkedHashMap<String, byte[]>();
        m.put("README.md", "# Tune\n".getBytes(StandardCharsets.UTF_8));
        m.put("split/diffusion_models/tune-Q4_K_M.gguf", GgufHeaderTest.gguf("general.architecture", "ltxv"));
        m.put("split/diffusion_models/tune-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "ltxv", "x", "y"));
        m.put("split/diffusion_models/tune-fp8.safetensors", new byte[40]);
        m.put("split/text_encoders/gemma-int8.safetensors", new byte[30]);
        m.put("split/vae/tune-video-vae.safetensors", new byte[20]);
        return m;
    }

    @Test
    void aPartOfAComfyUiSetIsRefusedBeforeAnyDownload() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer hub = repoHub("acme/Tune", comfySplit(), seen);
        try {
            for (String[] argv : List.of(new String[] {"acme/Tune"}, new String[] {"acme/Tune:Q8_0"}, new String[] {"acme/Tune", "split/diffusion_models/tune-Q8_0.gguf"},
                    new String[] {"acme/Tune", "split/vae/*"})) {
                seen.clear();
                var e = assertThrows(Main.Failure.class, () -> pullFrom(hub, argv), String.join(" ", argv));
                assertTrue(e.getMessage().contains("part of a ComfyUI model set"), e.getMessage());
                assertTrue(e.getMessage().contains("Nothing was downloaded"), e.getMessage());
                assertEquals(List.of("API /api/models/acme/Tune/revision/main"), seen, "the file list only");
            }
            assertFalse(Files.exists(root.resolve("hub/models--acme--Tune")), "nothing in the cache");
        } finally {
            TestHttpServers.stop(hub);
        }
    }

    /**
     * A fine-tune whose card names the catalogue's LTX-2.5 repo as its base_model: pulled by its name alone as a fine-tune
     * of the first set whose diffusion model is that repo's, the other named (#931; the refusal of #898 before).
     */
    @Test
    void aPartOfAFineTuneOfACatalogueSetIsPulledAsItsFineTune() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer hub = repoHub("acme/Tune", comfySplit(), seen, "{\"base_model\":\"Lightricks/LTX-2.5\"}");
        try {
            for (String[] argv : List.of(new String[] {"acme/Tune"}, new String[] {"acme/Tune:Q8_0"}, new String[] {"acme/Tune@v2:Q8_0"})) {
                assertThrows(Exception.class, () -> pullFrom(hub, argv), String.join(" ", argv));   // this hub has no base set
                // the other set's pull at the revision and variant asked
                String asked = argv[0].substring("acme/Tune".length()).toLowerCase(java.util.Locale.ROOT);
                assertTrue(out.toString(StandardCharsets.UTF_8).startsWith("acme/Tune is a fine-tune of ltx-2.5-distilled's model: "
                        + "pulled as a set beside it (for fornax pull ltx-2.5-dev+acme/Tune" + asked + ")\n"), out.toString(StandardCharsets.UTF_8));
            }
            assertFalse(Files.exists(root.resolve("hub/models--acme--Tune")), "nothing in the cache");
        } finally {
            TestHttpServers.stop(hub);
        }
    }

    /**
     * A fine-tune whose card names a repo two catalogue sets take parts from: only the set whose diffusion model is that
     * repo's is named, not one that shares its text encoder (#898).
     */
    @Test
    void aSetThatOnlySharesATextEncoderIsNotNamedAsTheBase() throws Exception {
        String named = ModelCatalog.require("z-image-turbo").parts().get(0).primary().repo();
        org.junit.jupiter.api.Assumptions.assumeTrue(ModelCatalog.all().stream().anyMatch(m -> !m.id().equals("z-image-turbo")
                && m.parts().stream().anyMatch(p -> p.primary().repo().equals(named))), "a set sharing the repo's parts");
        HttpServer hub = repoHub("acme/Tune", comfySplit(), new CopyOnWriteArrayList<>(), "{\"base_model\":\"" + named + "\"}");
        try {
            assertThrows(Exception.class, () -> pullFrom(hub, "acme/Tune"));   // this hub has no base set
            String o = out.toString(StandardCharsets.UTF_8);
            assertTrue(o.startsWith("acme/Tune is a fine-tune of z-image-turbo's model: pulled as a set beside it\n"), o);   // #931
        } finally {
            TestHttpServers.stop(hub);
        }
    }

    /**
     * A fine-tune whose card names a repo catalogue sets take only a VAE or a text encoder from, and no set its diffusion
     * model: none of those sets is its base, so no pull is named (#898).
     */
    @Test
    void aRepoNoSetsDiffusionModelIsFromNamesNoBase() throws Exception {
        List<ModelSet> sets = ModelCatalog.all().stream().filter(m -> (m.kind() == ModelSet.Kind.IMAGE || m.kind() == ModelSet.Kind.VIDEO)
                && m.parts().size() > 1).toList();
        String named = sets.stream().flatMap(m -> m.parts().stream().skip(1)).map(p -> p.primary().repo())
                .filter(r -> sets.stream().noneMatch(m -> m.parts().get(0).primary().repo().equals(r))).findFirst().orElse(null);
        org.junit.jupiter.api.Assumptions.assumeTrue(named != null, "a repo only a set's other parts come from");
        HttpServer hub = repoHub("acme/Tune", comfySplit(), new CopyOnWriteArrayList<>(), "{\"base_model\":\"" + named + "\"}");
        try {
            var e = assertThrows(Main.Failure.class, () -> pullFrom(hub, "acme/Tune"));
            assertFalse(e.getMessage().contains("→ fornax pull "), e.getMessage());
            assertFalse(e.getMessage().contains("It is a fine-tune of"), e.getMessage());
        } finally {
            TestHttpServers.stop(hub);
        }
    }

    /** A repo with a whole model beside a set's parts (#889): the chooser offers the model, never a part. */
    @Test
    void theChooserLeavesOutASetsPartsAndOffersTheRest() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        var files = comfySplit();
        files.put("LLM/prompter-Q4_K_M.gguf", GgufHeaderTest.gguf("general.architecture", "llama"));
        HttpServer hub = repoHub("acme/Tune", files, seen);
        try {
            assertEquals(0, pullFrom(hub, "acme/Tune"));
            String s = out.toString(StandardCharsets.UTF_8);
            assertTrue(s.contains("acme/Tune has 1 GGUF model:") && s.contains("LLM/prompter-Q4_K_M.gguf"), s);
            assertFalse(s.contains("diffusion_models"), s);
            assertEquals(List.of("API /api/models/acme/Tune/revision/main"), seen, "nothing downloaded");
        } finally {
            TestHttpServers.stop(hub);
        }
    }

    @Test
    void aFileInAFolderIsLinkedIntoTheSnapshot() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        byte[] gguf = java.util.Arrays.copyOf(GgufHeaderTest.gguf("general.architecture", "llama", "tokenizer.ggml.model", "llama"), 4096);
        HttpServer hub = repoHub("acme/Nested", java.util.Map.of("Q8_0/nested-Q8_0.gguf", gguf), seen);
        try {
            assertEquals(0, pullFrom(hub, "acme/Nested:Q8_0"));
            Path snap = root.resolve("hub/models--acme--Nested/snapshots/" + COMMIT + "/Q8_0/nested-Q8_0.gguf");
            assertTrue(Files.isSymbolicLink(snap), "linked, as huggingface_hub links it");
            assertEquals(Path.of("../../../blobs/" + sha256(gguf)), Files.readSymbolicLink(snap));
            assertArrayEquals(gguf, Files.readAllBytes(snap));
            assertEquals(List.of("Q8_0/nested-Q8_0.gguf"), List.copyOf(HfCache.files(root.resolve("hub"), "acme/Nested").keySet()));
        } finally {
            TestHttpServers.stop(hub);
        }
    }
}
