package org.fornax4j;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.api.Capability;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.GgufHeaderTest;
import org.fornax4j.hub.HubException;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.PullListener;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Finding a model by name, what it is for, and leasing it: what the server and the engine providers share. The hub is
 * offline over an empty cache unless a test says otherwise, so nothing is downloaded, and the loaders are stand-ins.
 */
class LocalModelsTest {
    static final String REF = "someone/some-model-GGUF:Q4_K_M";
    /** An embedding model known by name, whose file a test can put in the model folder. */
    static final Map<String, String> EMBEDDINGS = Map.of("tiny-embed", "someone/tiny-embed-GGUF:tiny-embed-Q8_0.gguf");
    /** A server's wording, as fornax-server's: the messages these tests check read as its operator sees them. */
    static final LocalModels.Wording SERVER = new LocalModels.Wording("this server",
            (name, download) -> "Start it with -m " + name + ", or with --allow-downloads to let requests name any model", "GET /v1/models lists what is here");
    @TempDir Path dir;
    final List<String> logged = new CopyOnWriteArrayList<>();

    FornaxHub hub() {
        return FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(dir.resolve("models"))))
                .offline(true).build();
    }

    LocalModels models(boolean allowDownloads, String... configured) {
        return models(hub(), new ModelPool(1L << 30, null), allowDownloads, configured);
    }

    LocalModels models(FornaxHub hub, ModelPool pool, boolean allowDownloads, String... configured) {
        return new LocalModels(hub, pool, List.of(configured), allowDownloads, EMBEDDINGS, Map.of(), PullListener.NONE,
                logged::add, SERVER);
    }

    private Path gguf(String name, Object... header) throws IOException {
        return Files.write(dir.resolve(name), GgufHeaderTest.gguf(header));
    }

    // ---- what a model is for ----

    /** An embedding GGUF by its header's pooling type, whatever its name; the name decides only when the header doesn't. */
    @Test void aModelsHeaderSaysWhetherItIsForEmbeddings() throws Exception {
        String bge = gguf("bge-m3-Q8_0.gguf", "general.architecture", "bert", "bert.pooling_type", 2L).toString();
        String reranker = gguf("embed-reranker.gguf", "general.architecture", "qwen3", "qwen3.pooling_type", 4L).toString();
        String chat = gguf("qwen3-0.6b.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2").toString();
        String silent = gguf("old-embed.gguf", "general.architecture", "nomic-bert", "tokenizer.ggml.model", "gpt2").toString();
        var m = models(false, chat, bge, reranker, silent);
        assertEquals(Capability.EMBEDDING, m.use(bge), "no \"embed\" in its name");
        assertEquals(Capability.RERANK, m.use(reranker), "a reranker is for reranking: not embeddings, whatever its name, nor chat");
        assertEquals(Capability.CHAT, m.use(chat));
        assertEquals(Capability.EMBEDDING, m.use(silent), "no pooling type: an embedding model's encoder, whatever its name");
        assertEquals(Optional.of(LocalModels.unpooled("nomic-bert")), m.noUseOf(silent), "which pools nothing: refused (#748)");
    }

    /**
     * The server's rule and the kind of a pulled file are one rule ({@code ModelKinds}), name fallbacks included: a
     * language model with no pooling type and an embed name, a header-less file named for demucs, reranking or
     * embeddings, an unknown architecture, an image, video, speech or encoder file, a reranker and a stems model.
     */
    @Test void theServersRuleAndTheKindOfAPulledFileAgreeOnEveryHeader() throws Exception {
        Object[][] cases = {
            {"chat-Q4.gguf", new Object[]{"general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"}},
            {"embed-Q4.gguf", new Object[]{"general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"}},
            {"embed-pooled-none.gguf", new Object[]{"general.architecture", "qwen3", "qwen3.pooling_type", 0L, "tokenizer.ggml.model", "gpt2"}},
            {"bge-m3.gguf", new Object[]{"general.architecture", "bert", "bert.pooling_type", 2L}},
            {"scorer.gguf", new Object[]{"general.architecture", "qwen3", "qwen3.pooling_type", 4L, "tokenizer.ggml.model", "gpt2"}},
            {"flux-dev.gguf", new Object[]{"general.architecture", "flux"}},
            {"ltx-video.gguf", new Object[]{"general.architecture", "ltxv"}},
            {"voice.gguf", new Object[]{"general.architecture", "kokoro", "tokenizer.ggml.model", "llama"}},
            {"umt5.gguf", new Object[]{"general.architecture", "t5encoder", "tokenizer.ggml.model", "t5"}},
            {"umt5-embed.gguf", new Object[]{"general.architecture", "t5encoder", "tokenizer.ggml.model", "t5"}},
            {"htdemucs.gguf", new Object[]{"general.architecture", "htdemucs", "stems.model", "htdemucs"}},
            {"mystery.gguf", new Object[]{"general.architecture", "acestep-dit"}},
            {"mystery-embed.gguf", new Object[]{"general.architecture", "acestep-dit"}},
        };
        var m = models(false);
        for (var c : cases) {
            Path file = gguf((String) c[0], (Object[]) c[1]);
            check(file, (String) c[0]);
        }
        for (String headerless : new String[]{"demucs-v4.gguf", "bge-rerank.gguf", "nomic-embed.gguf", "plain.gguf"}) {
            Path file = Files.writeString(dir.resolve(headerless), "not a gguf");
            check(file, headerless);
        }
    }

    private static void check(Path file, String name) {
        String ref = "org/repo:" + name;
        assertEquals(org.fornax4j.hub.ModelKinds.use("org/repo", name, file).orElse(Capability.CHAT),
                LocalModels.use(ref, Optional.of(file)), name);
    }

    /**
     * A GGUF whose header's pooling type is rank (4) is a reranker, whatever its name says: not chat, as a reranker's
     * header has no chat use, nor embeddings. A header with another pooling type isn't one, though its name says so.
     */
    @Test void aPoolingType4HeaderIsARerankerWhateverItsName() throws Exception {
        String scorer = gguf("Scorer-Q8_0.gguf", "general.architecture", "qwen3", "qwen3.pooling_type", 4L).toString();
        String bert = gguf("bge-reranker-v2-m3.gguf", "general.architecture", "bert", "bert.pooling_type", 4).toString();
        String notOne = gguf("not-a-reranker.gguf", "general.architecture", "qwen3", "qwen3.pooling_type", 3L).toString();
        var m = models(false, scorer, bert, notOne);
        assertEquals(Capability.RERANK, m.use(scorer), "no \"rerank\" in its name");
        assertEquals(Capability.RERANK, m.use(bert), "an int32 pooling type, as some tools write it");
        assertEquals(Capability.EMBEDDING, m.use(notOne), "its header says embeddings, whatever its name");
        assertEquals(Capability.RERANK, LocalModels.use("someone/Qwen3-Reranker-0.6B-GGUF:Q8_0", Optional.empty()),
                "with no header to read, its name says so");
    }

    /**
     * A path's file name says "rerank", not the folder it is in, and only with no header to read: a chat GGUF kept in
     * a folder named for reranking is still for chat, and found for it. A BERT GGUF named for one with no pooling type
     * in its header is no reranker, as llama.cpp couldn't rerank with it, and no chat model either: refused (#748).
     */
    @Test void aFolderNamedRerankDoesntMakeAChatModelAReranker() throws Exception {
        Files.createDirectories(dir.resolve("rerank-tests"));
        String chat = gguf("rerank-tests/qwen3-0.6b.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2").toString();
        String named = gguf("rerank-tests/old-reranker.gguf", "general.architecture", "bert", "tokenizer.ggml.model", "gpt2").toString();
        var m = models(false, chat, named);
        assertEquals(Capability.CHAT, m.use(chat));
        assertEquals("CHAT:" + chat, m.find(chat, Capability.CHAT, false).key());
        assertNotEquals(Capability.RERANK, m.use(named), "a header without rank pooling: llama.cpp couldn't rerank it, whatever its name");
        for (Capability use : List.of(Capability.CHAT, Capability.EMBEDDING, Capability.RERANK))
            assertTrue(badRequest(() -> m.find(named, use, false)).startsWith(named + " is " + LocalModels.unpooled("bert")), use.name());
        assertEquals(Capability.RERANK, LocalModels.use(dir.resolve("rerank-tests/absent-reranker.gguf").toString(), Optional.empty()),
                "with no header to read, its own file name still says so");
    }

    /**
     * Before it is downloaded, a reference's own name says "rerank", not its org: a chat model an org named for
     * reranking publishes is for chat. Its repository name or tag still says so.
     */
    @Test void anOrgNamedRerankDoesntMakeAChatModelAReranker() {
        assertEquals(Capability.CHAT, LocalModels.use("rerank-lab/Qwen3-4B-GGUF:Q4_K_M", Optional.empty()));
        assertEquals(Capability.RERANK, LocalModels.use("someone/Qwen3-Reranker-0.6B-GGUF:Q8_0", Optional.empty()));
        assertEquals(Capability.RERANK, LocalModels.use("someone/Scorers-GGUF:qwen3-reranker-0.6b-q8_0.gguf", Optional.empty()));
    }

    /**
     * A reranker is refused for chat and embeddings, and a chat or embedding model for reranking, as a model of another
     * kind is: by its header once it is on disk (a catalogue alias by its kind, an embedding model known by name by that
     * name), before anything is fetched or loaded. A reranker is found for reranking, keyed for it in the pool.
     */
    @Test void aRerankerIsOnlyForReranking() throws Exception {
        String reranker = gguf("scorer.gguf", "general.architecture", "qwen3", "qwen3.pooling_type", 4L).toString();
        String chat = gguf("chat.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2").toString();
        String embedding = gguf("e5.gguf", "general.architecture", "bert", "bert.pooling_type", 2L).toString();
        var m = models(true, reranker, chat, embedding);
        for (Capability use : List.of(Capability.CHAT, Capability.EMBEDDING))
            assertEquals(reranker + " is a reranker, which " + (use == Capability.CHAT ? "chat" : "embeddings")
                    + " can't use: it scores documents against a query (reranking)", badRequest(() -> m.find(reranker, use, false)));
        assertEquals(chat + " isn't a reranker (it is for chat); reranking takes qwen3-reranker-0.6b, or a reranker GGUF by org/name:TAG or path",
                badRequest(() -> m.find(chat, Capability.RERANK, false)));
        assertTrue(badRequest(() -> m.find(embedding, Capability.RERANK, false)).contains("(it is for embeddings)"));
        assertEquals("qwen3-4b is " + ModelCatalog.require("qwen3-4b").kind().aNoun()
                + "; reranking takes qwen3-reranker-0.6b, or a reranker GGUF by org/name:TAG or path", badRequest(() -> m.find("qwen3-4b", Capability.RERANK, false)));
        assertTrue(badRequest(() -> m.find("tiny-embed", Capability.RERANK, false)).startsWith("tiny-embed isn't a reranker (it is for embeddings)"));
        var f = m.find(reranker, Capability.RERANK, true);
        assertEquals("RERANK:" + reranker, f.key());
        assertEquals(Map.of("gguf", Path.of(reranker)), f.files());
        assertEquals(Set.of(Capability.RERANK), LocalModels.traits(Capability.RERANK, null));
    }

    /**
     * A reference downloaded for chat whose header says it is a reranker is refused once it is here, before it loads:
     * until then only its name, which doesn't say so, was there to go by. The Hub is the test's own, on loopback, which
     * answers for the file itself, as huggingface.co does for a small one.
     */
    @Test void aReferenceDownloadedForChatThatIsARerankerIsRefused() throws Exception {
        String ref = "someone/scorer-GGUF:scorer-Q8_0.gguf";
        var asked = new AtomicInteger();
        var api = hubServing("scorer-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 4L), asked);
        try {
            var m = models(hubAt(api), new ModelPool(1L << 30, null), true);
            assertEquals(Capability.CHAT, m.use(ref), "not downloaded: its name says chat");
            assertTrue(badRequest(() -> m.find(ref, Capability.CHAT, true)).startsWith(ref + " is a reranker"));
            assertTrue(m.found(Capability.CHAT, ref).isEmpty(), "not remembered as found");
            int before = asked.get();
            assertTrue(badRequest(() -> m.find(ref, Capability.CHAT, true)).startsWith(ref + " is a reranker"),
                    "the file the refused download left behind is refused again");
            assertEquals(before, asked.get(), "by its header on disk, before the Hub is asked again");
            assertEquals(Capability.RERANK, m.use(ref), "its header, read once it is here");
            assertEquals("RERANK:" + ref, m.find(ref, Capability.RERANK, true).key());
        } finally {
            api.stop(0);
        }
    }

    /**
     * A download asked for by reference that names a part of a ComfyUI model set is refused before any file is
     * requested (#889): the Hub is asked for the repo's file list only.
     */
    @Test void aReferenceToASetsPartIsRefusedBeforeItIsDownloaded() throws Exception {
        String ref = "someone/tune-GGUF:split/diffusion_models/tune-Q8_0.gguf";
        var asked = new AtomicInteger();
        var api = hubServing("split/diffusion_models/tune-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "ltxv"), asked);
        try {
            var m = models(hubAt(api), new ModelPool(1L << 30, null), true);
            assertTrue(badRequest(() -> m.find(ref, Capability.CHAT, true)).contains("part of a ComfyUI model set"));
            assertEquals(1, asked.get(), "the file list, no file");
        } finally {
            api.stop(0);
        }
    }

    /**
     * A test's own Hub, on loopback, for one repo of one GGUF ({@code file}, of these bytes) at one commit, answering
     * for the file itself as huggingface.co does for a small one; {@code asked} counts its requests. Started.
     */
    private static com.sun.net.httpserver.HttpServer hubServing(String file, byte[] gguf, AtomicInteger asked) throws Exception {
        String commit = "c".repeat(40);
        var blob = new java.io.ByteArrayOutputStream();
        blob.write(("blob " + gguf.length + "\0").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        blob.write(gguf);
        String etag = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-1").digest(blob.toByteArray()));
        var api = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        api.createContext("/", x -> {
            asked.incrementAndGet();
            try (x) {
                byte[] body = x.getRequestURI().getPath().startsWith("/api/models/")
                        ? ("{\"sha\":\"" + commit + "\",\"siblings\":[{\"rfilename\":\"" + file + "\",\"size\":"
                                + gguf.length + "}]}").getBytes(java.nio.charset.StandardCharsets.UTF_8)
                        : gguf;
                x.getResponseHeaders().set("X-Repo-Commit", commit);
                x.getResponseHeaders().set("ETag", "\"" + etag + "\"");
                if (x.getRequestMethod().equals("HEAD")) {
                    x.getResponseHeaders().set("Content-Length", String.valueOf(body.length));
                    x.sendResponseHeaders(200, -1);
                } else {
                    x.sendResponseHeaders(200, body.length);
                    x.getResponseBody().write(body);
                }
            }
        });
        api.start();
        return api;
    }

    /** A hub over the test's cache that downloads from {@link #hubServing}'s. */
    private FornaxHub hubAt(com.sun.net.httpserver.HttpServer api) {
        return FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(false).token(null)
                .endpoint(java.net.URI.create("http://127.0.0.1:" + api.getAddress().getPort())).build();
    }

    /** What a refusal says a t5encoder GGUF is, and a clip one (#590). */
    static final String T5ENCODER = "a text encoder that image and video models use (t5encoder), not a model to run on its own",
            CLIP = "an encoder that other models use (clip: a vision or audio model's projector, or an image model's text"
                    + " encoder), not a model to run on its own";

    /**
     * A GGUF that is an encoder for another model to use (UMT5-XXL's t5encoder, a clip projector) is refused for every
     * use, by path, saying what it is: its header has no pooling type, so it would have been loaded for chat, with no
     * decoder to answer with (#590). Nothing else is said to be one: a T5 that decodes too, or a BERT that embeds.
     */
    @Test void anEncoderGgufIsRefusedForEveryUse() throws Exception {
        String umt5 = gguf("umt5-xxl-encoder-Q8_0.gguf", "general.architecture", "t5encoder", "tokenizer.ggml.model", "t5").toString();
        String clip = gguf("mmproj-F16.gguf", "general.architecture", "clip", "clip.has_vision_encoder", true).toString();
        String t5 = gguf("t5.gguf", "general.architecture", "t5", "tokenizer.ggml.model", "t5").toString();
        var m = models(true, umt5, clip, t5);
        for (Capability use : List.of(Capability.CHAT, Capability.EMBEDDING, Capability.RERANK, Capability.STEMS)) {
            assertEquals(umt5 + " is " + T5ENCODER, badRequest(() -> m.find(umt5, use, false)), use.toString());
            assertEquals(clip + " is " + CLIP, badRequest(() -> m.find(clip, use, true)), use.toString());
        }
        assertEquals("CHAT:" + t5, m.find(t5, Capability.CHAT, true).key(), "a T5 that decodes is no encoder alone");
        m.requested(umt5);
        m.requested(t5);
        assertEquals(List.of(t5), m.here(LocalModels.USES).stream().map(LocalModels.Here::id).filter(id -> id.endsWith(".gguf")).toList(),
                "an encoder downloaded when asked isn't listed, as it has no use to list it for");
        assertEquals(Optional.of(T5ENCODER), LocalModels.encoder(header("general.architecture", "t5encoder")));
        assertEquals(Optional.empty(), LocalModels.encoder(header("general.architecture", "bert", "bert.pooling_type", 2L)));
        assertEquals(Optional.empty(), LocalModels.encoder(Map.of()));
        // said of several, as a repo of them is refused (#594)
        assertEquals(Optional.of("text encoders that image and video models use (t5encoder), not models to run on their own"),
                LocalModels.encoders(header("general.architecture", "t5encoder")));
        assertEquals(Optional.of("encoders that other models use (clip: a vision or audio model's projector, or an image model's"
                + " text encoder), not models to run on their own"), LocalModels.encoders(header("general.architecture", "clip")));
        assertEquals(Optional.empty(), LocalModels.encoders(header("general.architecture", "bert", "bert.pooling_type", 2L)));
        assertEquals(Optional.empty(), LocalModels.encoders(Map.of()));
    }

    /** A GGUF's metadata, as {@link org.fornax4j.hub.GgufHeader#read} gives it. */
    private static Map<String, Object> header(Object... keysAndValues) {
        return org.fornax4j.hub.GgufHeader.readUntil(new java.io.ByteArrayInputStream(GgufHeaderTest.gguf(keysAndValues)),
                key -> false).orElseThrow();
    }

    /**
     * What a file is for, by the rule every caller shares (#707, #706): chat only for a language model llama.cpp's chat
     * path loads, a header with a tokenizer and none of the other architectures. An image or video model's GGUF (wan,
     * flux, ltxv, lumina2, sd*) is that; a TTS model's has a tokenizer, yet is speech; one with no tokenizer can't be
     * told, and none of these is a model to run by reference ({@link LocalModels#noUse}).
     */
    @Test void useSaysChatOnlyForALanguageModelWithATokenizer() {
        Object[][] cases = {
                {Capability.VIDEO, new Object[]{"general.architecture", "wan"}},
                {Capability.VIDEO, new Object[]{"general.architecture", "ltxv"}},
                {Capability.IMAGE, new Object[]{"general.architecture", "flux"}},
                {Capability.IMAGE, new Object[]{"general.architecture", "lumina2"}},
                {Capability.IMAGE, new Object[]{"general.architecture", "sdxl"}},
                {Capability.IMAGE, new Object[]{"general.architecture", "sd1"}},
                {Capability.SPEECH, new Object[]{"general.architecture", "qwen3tts", "tokenizer.ggml.model", "gpt2"}},
                {Capability.CHAT, new Object[]{"general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"}}};
        for (Object[] c : cases) {
            var h = header((Object[]) c[1]);
            assertEquals(c[0], LocalModels.use("someone/Some-GGUF:x-Q8_0.gguf", h), h.toString());
            assertEquals(c[0] == Capability.CHAT, LocalModels.noUse(h).isEmpty(), h.toString());
        }
        var ltx = LocalModels.noUse(header("general.architecture", "ltxv")).orElseThrow();
        assertTrue(ltx.startsWith("the weights of an image or video model (ltxv), which run only as part of a catalogue set"), ltx);
        assertTrue(ltx.contains("video generation takes ltx-2.5-distilled"), ltx);
        assertTrue(LocalModels.noUse(header("general.architecture", "kokoro", "tokenizer.ggml.model", "llama")).orElseThrow()
                .startsWith("a text-to-speech model (kokoro)"));
        assertEquals(Optional.of("a GGUF whose header doesn't say what it is for (architecture qwen3, no tokenizer), so not a"
                        + " language model to chat with; Fornax4j can't tell what runs it"),
                LocalModels.noUse(header("general.architecture", "qwen3")), "a chat header without a tokenizer");
        assertEquals(Optional.empty(), LocalModels.noUse(Map.of()), "no header yet: the name decides");
    }

    /**
     * A GGUF on a chat architecture beside a projector that makes speech, or only hears it, is refused for chat by path
     * as by reference, saying what it is, and isn't listed (#736): the server and the in-process providers go by the
     * projector as {@code fornax pull} does.
     */
    @Test void aChatHeaderBesideASpeechProjectorIsRefused() throws Exception {
        Path voices = Files.createDirectories(dir.resolve("voices")), ears = Files.createDirectories(dir.resolve("ears"));
        String tts = Files.write(voices.resolve("orpheus-Q8_0.gguf"),
                GgufHeaderTest.gguf("general.architecture", "llama", "tokenizer.ggml.model", "llama")).toString();
        Files.write(voices.resolve("mmproj-orpheus-F16.gguf"), GgufHeaderTest.gguf("clip.has_gen_audio_encoder", true));
        String asr = Files.write(ears.resolve("asr-Q8_0.gguf"),
                GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2")).toString();
        Files.write(ears.resolve("mmproj-asr-F16.gguf"), GgufHeaderTest.gguf("clip.has_audio_encoder", true,
                "clip.projector_type", "qwen3a"));
        var m = models(true, tts, asr);
        assertEquals(Capability.SPEECH, m.use(tts));
        assertEquals(Capability.TRANSCRIPTION, m.use(asr));
        assertTrue(badRequest(() -> m.find(tts, Capability.CHAT, false)).startsWith(tts + " is a text-to-speech model (llama)"));
        String said = badRequest(() -> m.find(asr, Capability.CHAT, false));
        assertTrue(said.startsWith(asr + " is a speech-recognition model (qwen3), which hears only with its projector"), said);
        assertTrue(said.contains("transcription takes "), said);
        for (String name : List.of(tts, asr)) m.requested(name);
        assertEquals(List.of(), m.here(LocalModels.USES).stream().map(LocalModels.Here::id)
                .filter(id -> id.endsWith(".gguf")).toList(), "neither listed");
    }

    /**
     * An image, video or speech model's GGUF, and one whose header doesn't say, is refused for chat and every other use
     * up front, saying what it is, and isn't listed once downloaded when asked (#707): a file by path, and a reference
     * pulled before and sitting in the cache, which is read again rather than trusted as chat.
     */
    @Test void aDiffusionTtsOrUnknownGgufIsRefusedAndNotListed() throws Exception {
        String ltx = gguf("ltx-Q8_0.gguf", "general.architecture", "ltxv").toString();
        String flux = gguf("flux1-dev-Q8_0.gguf", "general.architecture", "flux").toString();
        String tts = gguf("Qwen3-TTS-Q8_0.gguf", "general.architecture", "qwen3tts", "tokenizer.ggml.model", "gpt2").toString();
        String odd = gguf("odd-Q8_0.gguf", "general.architecture", "qwen3").toString();
        String ref = "someone/LTX-Video-GGUF:ltx-Q8_0.gguf", commit = "c".repeat(40);
        Path repo = dir.resolve("hf/models--someone--LTX-Video-GGUF");
        Files.createDirectories(repo.resolve("snapshots/" + commit));
        Files.createDirectories(repo.resolve("refs"));
        Files.writeString(repo.resolve("refs/main"), commit);
        Files.write(repo.resolve("snapshots/" + commit + "/ltx-Q8_0.gguf"), GgufHeaderTest.gguf("general.architecture", "ltxv"));
        var m = models(true, ltx, flux, tts, odd);
        assertEquals(Capability.VIDEO, m.use(ref), "its header, read again from the cache: not chat");
        for (String name : List.of(ltx, flux, tts, odd, ref))
            for (Capability use : List.of(Capability.CHAT, Capability.EMBEDDING, Capability.RERANK)) {
                String said = badRequest(() -> m.find(name, use, false));
                assertTrue(said.startsWith(name + " is " + (name.equals(tts) ? "a text-to-speech model (qwen3tts)"
                        : name.equals(odd) ? "a GGUF whose header doesn't say what it is for"
                        : "the weights of an image or video model (" + (name.equals(flux) ? "flux" : "ltxv") + ")")), said);
            }
        for (String name : List.of(ltx, flux, tts, odd, ref)) m.requested(name);
        assertEquals(List.of(), m.here(LocalModels.USES).stream().map(LocalModels.Here::id)
                .filter(id -> id.endsWith(".gguf")).toList(), "none listed: none has a use to list it for");
    }

    /** A reference in the cache whose header says it is a text encoder is refused before anything is fetched. */
    @Test void aCachedEncoderIsRefused() throws Exception {
        String ref = "city96/umt5-xxl-encoder-gguf:Q8_0", commit = "c".repeat(40);
        Path repo = dir.resolve("hf/models--city96--umt5-xxl-encoder-gguf");
        Files.createDirectories(repo.resolve("snapshots/" + commit));
        Files.createDirectories(repo.resolve("refs"));
        Files.writeString(repo.resolve("refs/main"), commit);
        Files.write(repo.resolve("snapshots/" + commit + "/umt5-xxl-encoder-Q8_0.gguf"),
                GgufHeaderTest.gguf("general.architecture", "t5encoder"));
        var m = models(false, ref);
        assertEquals(ref + " is " + T5ENCODER, badRequest(() -> m.find(ref, Capability.CHAT, false)));
        assertEquals(ref + " is " + T5ENCODER, badRequest(() -> m.findDownloaded(ref, Capability.CHAT)));
    }

    /**
     * A reference downloaded for chat whose header says it is a text encoder is refused once it is here, before it
     * loads, and isn't remembered as found; the file left behind is refused again without the Hub.
     */
    @Test void aReferenceDownloadedThatIsAnEncoderIsRefused() throws Exception {
        String ref = "someone/umt5-xxl-GGUF:umt5-xxl-encoder-Q8_0.gguf";
        var asked = new AtomicInteger();
        var api = hubServing("umt5-xxl-encoder-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "t5encoder"), asked);
        try {
            var m = models(hubAt(api), new ModelPool(1L << 30, null), true);
            assertEquals(ref + " is " + T5ENCODER, badRequest(() -> m.find(ref, Capability.CHAT, true)));
            assertTrue(m.found(Capability.CHAT, ref).isEmpty(), "not remembered as found");
            int before = asked.get();
            assertEquals(ref + " is " + T5ENCODER, badRequest(() -> m.find(ref, Capability.EMBEDDING, true)));
            assertEquals(before, asked.get(), "by its header on disk, before the Hub is asked again");
        } finally {
            api.stop(0);
        }
    }

    /** A reference in the cache whose header says it is a reranker is refused for chat before anything is fetched. */
    @Test void aCachedRerankerIsRefusedForChat() throws Exception {
        String ref = "someone/Scorer-GGUF:Q8_0";
        String commit = "c".repeat(40);
        Path repo = dir.resolve("hf/models--someone--Scorer-GGUF");
        Files.createDirectories(repo.resolve("snapshots/" + commit));
        Files.createDirectories(repo.resolve("refs"));
        Files.writeString(repo.resolve("refs/main"), commit);
        Files.write(repo.resolve("snapshots/" + commit + "/Scorer-Q8_0.gguf"),
                GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 4L));
        var m = models(false, ref);
        assertTrue(badRequest(() -> m.find(ref, Capability.CHAT, false)).startsWith(ref + " is a reranker"));
        assertEquals("RERANK:" + ref, m.find(ref, Capability.RERANK, true).key());
    }

    /**
     * A reference in the cache whose name says "rerank" but whose header has no rank pooling is for chat: refused for
     * reranking before anything is fetched, and found for chat.
     */
    @Test void aCachedReferenceNamedForRerankingThatIsntOneIsForChat() throws Exception {
        String ref = "someone/Scorer-Reranker-GGUF:Q8_0";
        String commit = "c".repeat(40);
        Path repo = dir.resolve("hf/models--someone--Scorer-Reranker-GGUF");
        Files.createDirectories(repo.resolve("snapshots/" + commit));
        Files.createDirectories(repo.resolve("refs"));
        Files.writeString(repo.resolve("refs/main"), commit);
        Files.write(repo.resolve("snapshots/" + commit + "/Scorer-Reranker-Q8_0.gguf"),
                GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"));
        var m = models(false, ref);
        assertEquals(Capability.CHAT, m.use(ref), "its header, not its name");
        assertEquals(ref + " isn't a reranker (it is for chat); reranking takes qwen3-reranker-0.6b, or a reranker GGUF by org/name:TAG or path",
                badRequest(() -> m.find(ref, Capability.RERANK, false)));
        assertEquals("CHAT:" + ref, m.find(ref, Capability.CHAT, true).key());
    }

    /** A header as stems.cpp's converter writes HTDemucs': no pooling type, which would otherwise say chat. */
    static final Object[] HTDEMUCS = {"general.architecture", "htdemucs", "general.name", "htdemucs", "stems.model", "htdemucs",
            "stems.samplerate", 44100, "stems.audio_channels", 2};

    /**
     * A stems.cpp GGUF is for stem separation by its header's stems.model, whatever its name, as a RoFormer's is; with no
     * header to read, by its own name saying "demucs" (a path's file name, a reference's repository or tag, not its org).
     * A header without stems.model is no stem model, whatever its name.
     */
    @Test void aStemsHeaderIsForStemSeparationWhateverItsName() throws Exception {
        String demucs = gguf("htdemucs-42M-v1.0-F32.gguf", HTDEMUCS).toString();
        String unnamed = gguf("separator.gguf", "general.architecture", "bs_roformer", "stems.model", "bs_roformer_viperx_317").toString();
        String named = gguf("demucs-chat.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2").toString();
        var m = models(false, demucs, unnamed, named);
        assertEquals(Capability.STEMS, m.use(demucs));
        assertEquals(Capability.STEMS, m.use(unnamed), "no \"demucs\" in its name: its header says so");
        assertEquals(Capability.CHAT, m.use(named), "a header without stems.model: stems.cpp couldn't load it, whatever its name");
        assertEquals(Capability.STEMS, LocalModels.use("thepatch/htdemucs-GGUF:htdemucs-42M-v1.0-F32.gguf", Optional.empty()),
                "not downloaded: its repository's name says so");
        assertEquals(Capability.STEMS, LocalModels.use("someone/Separators-GGUF:htdemucs_6s-27M-v1.0-F32.gguf", Optional.empty()),
                "or its tag");
        assertEquals(Capability.CHAT, LocalModels.use("demucs-lab/Qwen3-4B-GGUF:Q4_K_M", Optional.empty()), "not its org");
        assertEquals(Capability.STEMS, LocalModels.use(dir.resolve("absent-htdemucs.gguf").toString(), Optional.empty()));
        assertEquals(Set.of(Capability.STEMS), LocalModels.traits(Capability.STEMS, null));
    }

    /**
     * A stem-separation model is refused for every other use, and every other model for stem separation, before
     * anything is fetched or loaded, as a reranker is: by its header once it is on disk, a catalogue alias by its kind.
     * One is found for stem separation, keyed for it in the pool.
     */
    @Test void aStemsModelIsOnlyForStemSeparation() throws Exception {
        String demucs = gguf("htdemucs.gguf", HTDEMUCS).toString();
        String chat = gguf("chat.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2").toString();
        String reranker = gguf("scorer.gguf", "general.architecture", "qwen3", "qwen3.pooling_type", 4L).toString();
        var m = models(true, demucs, chat, reranker);
        for (Capability use : List.of(Capability.CHAT, Capability.EMBEDDING, Capability.RERANK, Capability.TRANSCRIPTION))
            assertEquals(demucs + " is a stem-separation model, which " + LocalModelsTest.what(use) + " can't use: it splits a "
                    + "song into stems (stem separation)", badRequest(() -> m.find(demucs, use, false)));
        assertEquals(chat + " isn't a stem-separation model (it is for chat); stem separation takes a stems.cpp GGUF (such as "
                + "HTDemucs) by org/name:TAG or path", badRequest(() -> m.find(chat, Capability.STEMS, false)));
        assertTrue(badRequest(() -> m.find(reranker, Capability.STEMS, false)).startsWith(reranker + " is a reranker, which "
                + "stem separation can't use"));
        assertTrue(badRequest(() -> m.find("qwen3-4b", Capability.STEMS, false)).endsWith("; stem separation takes a stems.cpp GGUF "
                + "(such as HTDemucs) by org/name:TAG or path"));
        assertTrue(badRequest(() -> m.find("tiny-embed", Capability.STEMS, false)).startsWith("tiny-embed isn't a stem-separation model"));
        var f = m.find(demucs, Capability.STEMS, true);
        assertEquals("STEMS:" + demucs, f.key());
        assertEquals(Map.of("gguf", Path.of(demucs)), f.files());
        assertTrue(m.downloaded(demucs, Capability.STEMS));
    }

    /** A reference in the cache whose header is stems.cpp's is for stem separation, and refused for chat before any fetch. */
    @Test void aCachedStemsModelIsForStemSeparation() throws Exception {
        String ref = "someone/Separator-GGUF:separator-F32.gguf";
        String commit = "c".repeat(40);
        Path repo = dir.resolve("hf/models--someone--Separator-GGUF");
        Files.createDirectories(repo.resolve("snapshots/" + commit));
        Files.createDirectories(repo.resolve("refs"));
        Files.writeString(repo.resolve("refs/main"), commit);
        Files.write(repo.resolve("snapshots/" + commit + "/separator-F32.gguf"), GgufHeaderTest.gguf(HTDEMUCS));
        var m = models(false, ref);
        assertEquals(Capability.STEMS, m.use(ref), "its header, though its name doesn't say so");
        assertTrue(badRequest(() -> m.find(ref, Capability.CHAT, false)).startsWith(ref + " is a stem-separation model"));
        assertEquals("STEMS:" + ref, m.find(ref, Capability.STEMS, true).key());
    }

    /** How a refusal names each use. */
    static String what(Capability use) {
        return switch (use) {
            case CHAT -> "chat";
            case EMBEDDING -> "embeddings";
            case RERANK -> "reranking";
            case TRANSCRIPTION -> "transcription";
            default -> throw new IllegalArgumentException(use.toString());
        };
    }

    /** An embedding model known by name is for embeddings, though its name doesn't say so and its file isn't here. */
    @Test void anEmbeddingKnownByNameIsForEmbeddings() {
        var m = new LocalModels(hub(), new ModelPool(1L << 30, null), List.of(), false,
                Map.of("multi-m3", "someone/multi-m3-GGUF:multi-m3-q8_0.gguf"), Map.of(), PullListener.NONE, logged::add, SERVER);
        assertEquals(Capability.EMBEDDING, m.use("multi-m3"));
        assertEquals(Capability.EMBEDDING, m.use("MULTI-M3"), "in any case, as find takes it");
        assertEquals(Capability.CHAT, LocalModels.use("multi-m3", Optional.empty()), "the name alone says chat");
    }

    /** The file of an embedding model known by name, by that name in any case; nothing for a name it doesn't know. */
    @Test void anEmbeddingsFileIsFoundByItsNameInAnyCase() throws Exception {
        var m = new LocalModels(hub(), new ModelPool(1L << 30, null), List.of(), false,
                Map.of("multi-m3", "someone/multi-m3-GGUF:multi-m3-q8_0.gguf"), Map.of(), PullListener.NONE, logged::add, SERVER);
        Path file = Files.createDirectories(dir.resolve("models")).resolve("multi-m3-q8_0.gguf");
        Files.write(file, GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2L));
        assertEquals(Optional.of(file), m.fileByName("multi-m3"));
        assertEquals(Optional.of(file), m.fileByName("MULTI-M3"), "as find and use take it");
        assertEquals(Optional.empty(), m.fileByName("qwen3-4b"));
    }

    @SuppressWarnings("deprecation")
    @Test void embeddingFileIsStillFileByName() throws Exception {
        var m = new LocalModels(hub(), new ModelPool(1L << 30, null), List.of(), false,
                Map.of("multi-m3", "someone/multi-m3-GGUF:multi-m3-q8_0.gguf"), Map.of(), PullListener.NONE, logged::add, SERVER);
        Path file = Files.createDirectories(dir.resolve("models")).resolve("multi-m3-q8_0.gguf");
        Files.write(file, GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2L));
        assertEquals(Optional.of(file), m.embeddingFile("MULTI-M3"), "kept for its callers until a later minor release");
        assertEquals(Optional.empty(), m.embeddingFile("qwen3-4b"));
    }

    /** With no file to read: the catalogue's kind, else the name. */
    @Test void withoutAFileTheCatalogueOrTheNameSays() {
        assertEquals(Capability.CHAT, LocalModels.use("qwen3-4b", Optional.empty()));
        assertEquals(Capability.CHAT, LocalModels.use("qwen3-vl-4b", Optional.empty()));
        assertEquals(Capability.IMAGE, LocalModels.use("flux2-klein", Optional.empty()));
        assertEquals(Capability.SPEECH, LocalModels.use("kokoro", Optional.empty()));
        assertEquals(Capability.TRANSCRIPTION, LocalModels.use("whisper-base.en", Optional.empty()));
        assertEquals(Capability.EMBEDDING, LocalModels.use("someone/My-Embed-GGUF:Q8_0", Optional.empty()));
        assertEquals(Capability.RERANK, LocalModels.use("someone/My-Reranker-GGUF:Q8_0", Optional.empty()));
        assertEquals(Capability.TRANSCRIPTION, LocalModels.use("/models/ggml-whisper-small.bin", Optional.empty()));
        assertEquals(Capability.CHAT, LocalModels.use("/models/whisper-small.gguf", Optional.empty()), "a whisper GGUF is llama.cpp's");
        assertEquals(Capability.CHAT, LocalModels.use(REF, Optional.empty()));
    }

    /** A reference's header once it is in the cache; until then its name, as there's nothing to read. */
    @Test void aReferenceIsReadOnceItIsDownloaded() throws Exception {
        String ref = "someone/bge-m3-GGUF:Q8_0";
        assertEquals(Capability.CHAT, models(false, ref).use(ref), "not downloaded: its name says chat");
        String commit = "c".repeat(40);
        Path repo = dir.resolve("hf/models--someone--bge-m3-GGUF");
        Files.createDirectories(repo.resolve("snapshots/" + commit));
        Files.createDirectories(repo.resolve("refs"));
        Files.writeString(repo.resolve("refs/main"), commit);
        Files.write(repo.resolve("snapshots/" + commit + "/bge-m3-Q8_0.gguf"),
                GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2L));
        assertEquals(Capability.EMBEDDING, models(false, ref).use(ref));
    }

    /** A path whose file isn't there yet goes by its name until it is, as a reference does until it's downloaded. */
    @Test void aPathIsReadOnceItsFileIsThere() throws Exception {
        String path = dir.resolve("bge-m3-Q8_0.gguf").toString();
        var m = models(false, path);
        assertEquals(Capability.CHAT, m.use(path), "no file: its name says chat");
        gguf("bge-m3-Q8_0.gguf", "general.architecture", "bert", "bert.pooling_type", 2L);
        assertEquals(Capability.EMBEDDING, m.use(path));
    }

    /** What the file fetched for a name says is remembered for it: a reference on a branch has no file the cache can name. */
    @Test void aFileReadAgainIsRememberedForItsName() throws Exception {
        String ref = "someone/bge-m3-GGUF@main:Q8_0";
        Path file = gguf("fetched.gguf", "general.architecture", "bert", "bert.pooling_type", 2L);
        var m = models(false, ref);
        assertEquals(Capability.CHAT, m.use(ref));
        assertEquals(Capability.EMBEDDING, m.reread(ref, file));
        assertEquals(Capability.EMBEDDING, m.use(ref));
    }

    // ---- names ----

    /** A catalogue alias or an embedding model known by name in another case is the same model, not a second one loaded. */
    @Test void aNameInAnotherCaseIsTheSameModel() {
        var m = models(true);
        assertEquals("EMBEDDING:tiny-embed", m.find("TINY-EMBED", Capability.EMBEDDING, false).key());
        assertEquals("EMBEDDING:tiny-embed", m.find("tiny-embed", Capability.EMBEDDING, false).key());
        assertEquals("CHAT:qwen3-4b", m.find("QWEN3-4B", Capability.CHAT, false).key());
        assertEquals("qwen3-4b", m.find("QWEN3-4B", Capability.CHAT, false).id());
        String upper = REF.toUpperCase(Locale.ROOT);
        assertEquals("CHAT:" + upper, m.find(upper, Capability.CHAT, false).key(), "a reference keeps its case");
        assertEquals("/Models/My-Embed.gguf", m.canonical("/Models/My-Embed.gguf", Capability.EMBEDDING));
        assertEquals("Some-Embed", m.canonical("Some-Embed", Capability.EMBEDDING), "not one known by name: as given");
        assertEquals("EMBEDDING:x", LocalModels.key(Capability.EMBEDDING, "x"));
    }

    /** Only a model found with its files is remembered: one only checked has none to give. */
    @Test void aModelFoundWithItsFilesIsRemembered() throws Exception {
        String path = gguf("chat.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2").toString();
        var m = models(false, path);
        m.find(path, Capability.CHAT, false);
        assertTrue(m.found(Capability.CHAT, path).isEmpty());
        var f = m.find(path, Capability.CHAT, true);
        assertSame(f, m.found(Capability.CHAT, path).orElseThrow());
        assertEquals(Path.of(path), f.file("gguf"));
        assertTrue(m.found(Capability.EMBEDDING, path).isEmpty(), "another use is another model");
        var x = assertThrows(IllegalStateException.class, () -> f.file("mmproj"));
        assertEquals(path + " has no mmproj among [gguf]", x.getMessage());
    }

    /** A Whisper file by path is found in the role whisper.cpp's loader takes. */
    @Test void aWhisperFileByPathIsTheModelRole() throws Exception {
        String path = Files.write(dir.resolve("ggml-base.en.bin"), new byte[] {0}).toString();
        var f = models(false, path).find(path, Capability.TRANSCRIPTION, true);
        assertEquals(Map.of("model", Path.of(path)), f.files());
    }

    @Test void anEmbeddingReferenceMustNameItsFile() {
        var x = assertThrows(IllegalArgumentException.class, () -> new LocalModels(hub(), new ModelPool(1L << 30, null), List.of(),
                false, Map.of("e", "someone/e-GGUF"), Map.of(), PullListener.NONE, s -> {}, LocalModels.Wording.IN_PROCESS));
        assertEquals("e: someone/e-GGUF isn't an org/name[@revision]:file reference", x.getMessage());
        assertThrows(IllegalArgumentException.class, () -> new LocalModels(hub(), new ModelPool(1L << 30, null), List.of(),
                false, Map.of("e", "not a reference"), Map.of(), PullListener.NONE, s -> {}, LocalModels.Wording.IN_PROCESS));
    }

    /** A caller's embedding model can't go by a reranker's name (#745): a name known by name is one model, for one use. */
    @Test void anEmbeddingModelCantTakeARerankersName() {
        var x = assertThrows(IllegalArgumentException.class, () -> new LocalModels(hub(), new ModelPool(1L << 30, null),
                List.of(), false, Map.of("Qwen3-Reranker-0.6B", "someone/e-GGUF:e.gguf"), Map.of(), PullListener.NONE,
                s -> {}, LocalModels.Wording.IN_PROCESS));
        assertEquals("qwen3-reranker-0.6b is a reranker known by name, not an embedding model", x.getMessage());
    }

    /**
     * A caller's own pinned embedding model, with the sha256 it gives: the file under another commit that links to the
     * blob of that hash is it. A hash for a reference that isn't at a commit fails when it is made, not on first use.
     */
    @Test void aCallersPinnedEmbeddingIsFoundByTheHashItGives() throws Exception {
        String commit = "a".repeat(40), sha = "b".repeat(64);
        String ref = "someone/multi-m3-GGUF@" + commit + ":multi-m3-q8_0.gguf";
        Path repo = dir.resolve("hf/models--someone--multi-m3-GGUF");
        Path blob = Files.createDirectories(repo.resolve("blobs")).resolve(sha);
        Files.write(blob, GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2L));
        Path file = Files.createDirectories(repo.resolve("snapshots/" + "0".repeat(40))).resolve("multi-m3-q8_0.gguf");
        Files.createSymbolicLink(file, file.getParent().relativize(blob));
        var unhashed = new LocalModels(hub(), new ModelPool(1L << 30, null), List.of(), false, Map.of("multi-m3", ref),
                Map.of(), PullListener.NONE, logged::add, SERVER);
        assertEquals(Optional.empty(), unhashed.fileByName("multi-m3"), "without its hash, another commit's isn't it");
        var hashed = new LocalModels(hub(), new ModelPool(1L << 30, null), List.of(), false, Map.of("multi-m3", ref),
                Map.of(ref, sha), PullListener.NONE, logged::add, SERVER);
        assertEquals(Optional.of(file), hashed.fileByName("multi-m3"));
        String unpinned = "someone/multi-m3-GGUF:multi-m3-q8_0.gguf";
        assertThrows(IllegalArgumentException.class, () -> new LocalModels(hub(), new ModelPool(1L << 30, null), List.of(),
                false, Map.of("multi-m3", unpinned), Map.of(unpinned, sha), PullListener.NONE, s -> {}, SERVER));
        assertThrows(IllegalArgumentException.class, () -> new LocalModels(hub(), new ModelPool(1L << 30, null), List.of(),
                false, Map.of("multi-m3", ref), Map.of(ref, "xyz"), PullListener.NONE, s -> {}, SERVER), "not a sha256");
        String typo = ref.toUpperCase(Locale.ROOT);   // a hash for no reference: refused, not ignored
        var x = assertThrows(IllegalArgumentException.class, () -> new LocalModels(hub(), new ModelPool(1L << 30, null),
                List.of(), false, Map.of("multi-m3", ref), Map.of(typo, sha), PullListener.NONE, s -> {}, SERVER));
        assertEquals("a sha256 for " + typo + ", which isn't an embedding model's reference", x.getMessage());
    }

    // ---- what is refused, and how ----

    static UnknownModelException notServed(org.junit.jupiter.api.function.Executable call) {
        var e = assertThrows(UnknownModelException.class, call);
        assertTrue(e.getMessage().contains("--allow-downloads"), e.getMessage());
        return e;
    }

    /**
     * By default, only the models it was started with and models already downloaded (catalogue models, and GGUFs in the
     * cache by reference); none is "bad input". A path isn't downloaded, whatever is there: only -m serves one.
     */
    @Test void aModelItWasntStartedWithIsUnknown() throws Exception {
        Path file = Files.write(dir.resolve("model.gguf"), GgufHeaderTest.gguf(CHAT_HEADER));
        var m = models(false);
        assertTrue(notServed(() -> m.find("qwen3-4b", Capability.CHAT, false)).getMessage().contains("isn't downloaded"));
        assertTrue(notServed(() -> m.find(REF, Capability.CHAT, false)).getMessage().contains("isn't downloaded"));
        assertTrue(notServed(() -> m.find(file.toString(), Capability.CHAT, false)).getMessage()
                .contains("isn't one this server was started with"));
        notServed(() -> m.find(REF, Capability.EMBEDDING, false));
        assertTrue(notServed(() -> m.find("tiny-embed", Capability.EMBEDDING, false)).getMessage().contains("isn't downloaded"));
        // an UnknownModelException is still an IllegalArgumentException, for a caller that only wants "bad input"
        assertInstanceOf(IllegalArgumentException.class, assertThrows(UnknownModelException.class,
                () -> m.find("no such model!", Capability.CHAT, false)));
        assertTrue(assertThrows(UnknownModelException.class, () -> m.find("nothing", Capability.CHAT, false))
                .getMessage().startsWith("no model nothing: name a catalogue alias"));
    }

    /** An embedding model known by name is served once its file is here, whatever it was started with. */
    @Test void anEmbeddingModelKnownByNameIsServedOnceDownloaded() throws Exception {
        Files.createDirectories(dir.resolve("models"));
        Files.write(dir.resolve("models/tiny-embed-Q8_0.gguf"), new byte[] {0});
        var f = models(false).find("Tiny-Embed", Capability.EMBEDDING, false);
        assertEquals("tiny-embed", f.id());
        assertEquals(Map.of(), f.files(), "checked only");
    }

    /** A model that is there but can't be used so is a plain IllegalArgumentException, not an unknown model. */
    @Test void aModelOfTheWrongKindIsABadRequest() throws Exception {
        String path = gguf("chat.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2").toString();
        var m = models(true, path);
        assertEquals("flux2-klein is " + ModelCatalog.require("flux2-klein").kind().aNoun() + "; chat takes "
                + LocalModels.ids(ModelSet.Kind.CHAT), badRequest(() -> m.find("flux2-klein", Capability.CHAT, false)));
        assertTrue(badRequest(() -> m.find(path, Capability.IMAGE, false)).contains("image generation needs several files"));
        assertTrue(badRequest(() -> m.find(path, Capability.SPEECH, false)).contains("speech needs several files"));
        assertTrue(badRequest(() -> m.find(REF, Capability.IMAGE, false)).contains("loads a model set from the catalogue"));
        assertEquals("qwen3-4b is " + ModelCatalog.require("qwen3-4b").kind().aNoun()
                        + "; embeddings take tiny-embed, or an embedding GGUF by org/name:TAG or path",
                badRequest(() -> m.find("qwen3-4b", Capability.EMBEDDING, false)));
        var none = new LocalModels(hub(), new ModelPool(1L << 30, null), List.of(), true, Map.of(), Map.of(), PullListener.NONE, s -> {}, LocalModels.Wording.IN_PROCESS);
        assertTrue(badRequest(() -> none.find("qwen3-4b", Capability.EMBEDDING, false))
                .endsWith("; embeddings take an embedding GGUF by org/name:TAG or path"), "none known by name");
        assertTrue(badRequest(() -> m.find("qwen3-4b", Capability.VISION, false)).startsWith("VISION isn't a use"));
    }

    private static String badRequest(org.junit.jupiter.api.function.Executable call) {
        var e = assertThrows(IllegalArgumentException.class, call);
        assertFalse(e instanceof UnknownModelException, e.getMessage());
        return e.getMessage();
    }

    /**
     * Qwen3-ASR's sets are found for transcription as Whisper's are (#553), and are the ones that give text alone; the
     * refusals that name what transcription takes name both.
     */
    @Test void qwen3AsrIsFoundForTranscriptionAndGivesTextAlone() {
        var m = models(true);
        var found = m.find("qwen3-asr-0.6b", Capability.TRANSCRIPTION, false);
        assertEquals("qwen3-asr-0.6b", found.id());
        assertEquals("llama.cpp", found.set().engine());
        assertTrue(LocalModels.textOnly(ModelCatalog.require("qwen3-asr-0.6b")));
        assertTrue(LocalModels.textOnly(ModelCatalog.require("qwen3-asr-1.7b")));
        assertFalse(LocalModels.textOnly(ModelCatalog.require("whisper-base.en")));
        assertFalse(LocalModels.textOnly(ModelCatalog.require("qwen3-4b")), "a chat model isn't a transcription model");
        assertTrue(LocalModels.textOnly(ModelCatalog.require("lfm3-audio-asr")));
        assertEquals("qwen3-asr-0.6b, qwen3-asr-1.7b, lfm3-audio-asr", LocalModels.transcriptionIds(true));
        assertEquals("whisper-large-v3-turbo, whisper-base.en", LocalModels.transcriptionIds(false));
        assertTrue(badRequest(() -> m.find("kokoro", Capability.TRANSCRIPTION, false))
                .contains("transcription takes whisper-large-v3-turbo, whisper-base.en, qwen3-asr-0.6b, qwen3-asr-1.7b, lfm3-audio-asr"));
        assertTrue(LocalModels.ids(ModelSet.Kind.CHAT).contains("qwen3-vl-4b"), "chat's with vision's");
    }

    /**
     * A transcription model whisper.cpp runs times its words (#582): each catalogue transcription set's traits are what
     * the catalogue declares for it, {@code WORD_TIMES} for Whisper's and not for Qwen3-ASR's, and a whisper.cpp file
     * (no set) has it too; a chat set named for transcription still has nothing.
     */
    @Test void aTranscriptionModelWhisperRunsTimesItsWords() {
        for (ModelSet s : ModelCatalog.of(ModelSet.Kind.TRANSCRIPTION))
            assertEquals(ModelCatalog.declared(s), LocalModels.traits(Capability.TRANSCRIPTION, s), s.id());
        var whisper = Set.of(Capability.TRANSCRIPTION, Capability.WORD_TIMES, Capability.LANGUAGE);
        assertEquals(whisper, LocalModels.traits(Capability.TRANSCRIPTION, ModelCatalog.require("whisper-base.en")));
        assertEquals(Set.of(Capability.TRANSCRIPTION), LocalModels.traits(Capability.TRANSCRIPTION, ModelCatalog.require("qwen3-asr-0.6b")));
        assertEquals(whisper, LocalModels.traits(Capability.TRANSCRIPTION, null));
        assertEquals(Set.of(), LocalModels.traits(Capability.TRANSCRIPTION, ModelCatalog.require("qwen3-4b")));
    }

    /**
     * Which transcription models take a language (#691): Whisper's sets, a whisper.cpp file (no set) and LFM3-Audio's
     * set, whose prompt names one, but not Qwen3-ASR's, which detect it themselves; LFM3-Audio's gives text alone.
     */
    @Test void aTranscriptionModelSaysWhetherItTakesALanguage() {
        java.util.function.Function<String, Set<Capability>> traits =
                id -> LocalModels.traits(Capability.TRANSCRIPTION, id == null ? null : ModelCatalog.require(id));
        for (String id : List.of("whisper-large-v3-turbo", "whisper-base.en"))
            assertTrue(traits.apply(id).contains(Capability.LANGUAGE), id);
        assertTrue(traits.apply(null).contains(Capability.LANGUAGE), "a whisper.cpp file");
        assertEquals(Set.of(Capability.TRANSCRIPTION, Capability.LANGUAGE), traits.apply("lfm3-audio-asr"));
        for (String id : List.of("qwen3-asr-0.6b", "qwen3-asr-1.7b"))
            assertEquals(Set.of(Capability.TRANSCRIPTION), traits.apply(id), id);
    }

    /** The Hub not having a reference is an unknown model; the Hub failing otherwise is an I/O failure. */
    @Test void aFailureOfTheHubIsUnknownOrIo() throws Exception {
        var answer = new AtomicInteger(404);
        var fake = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        fake.createContext("/", x -> { x.getResponseHeaders().set("X-Error-Code", "RepoNotFound"); x.sendResponseHeaders(answer.get(), -1); x.close(); });
        fake.start();
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(false)
                .endpoint(java.net.URI.create("http://127.0.0.1:" + fake.getAddress().getPort()))
                .retryDelay(java.time.Duration.ofMillis(1)).build();
        try {
            var m = models(hub, new ModelPool(1L << 30, null), true);
            var unknown = assertThrows(UnknownModelException.class, () -> m.find(REF, Capability.EMBEDDING, true));
            assertTrue(unknown.getMessage().startsWith(REF + ": "), unknown.getMessage());
            assertInstanceOf(HubException.class, unknown.getCause());
            answer.set(500);
            var io = assertThrows(UncheckedIOException.class, () -> m.find(REF, Capability.EMBEDDING, true));
            assertTrue(io.getMessage().startsWith(REF + ": "), io.getMessage());
            assertTrue(m.found(Capability.EMBEDDING, REF).isEmpty(), "a failure isn't remembered");
        } finally {
            fake.stop(0);
        }
    }

    /** Offline, a catalogue model or a reference that isn't downloaded is an I/O failure that says why. */
    @Test void offlineADownloadIsAnIoFailure() {
        var m = models(true);
        var set = assertThrows(UncheckedIOException.class, () -> m.find("qwen3-4b", Capability.CHAT, true));
        assertTrue(set.getMessage().startsWith("qwen3-4b: ") && set.getMessage().contains("HF_HUB_OFFLINE"), set.getMessage());
        var ref = assertThrows(UncheckedIOException.class, () -> m.find(REF, Capability.CHAT, true));
        assertTrue(ref.getMessage().startsWith(REF + ": ") && ref.getMessage().contains("HF_HUB_OFFLINE"), ref.getMessage());
        assertTrue(logged.contains("downloading qwen3-4b: " + ModelCatalog.require("qwen3-4b").title()), logged.toString());
    }

    /** A reference to a file that isn't a GGUF is whisper.cpp's model for transcription, and a bad request for anything else. */
    @Test void aReferenceThatIsntAGgufIsOnlyForTranscription() throws Exception {
        String ref = "someone/whisper-GGML:ggml-tiny.bin";
        String commit = "c".repeat(40);
        Path repo = dir.resolve("hf/models--someone--whisper-GGML");
        Files.createDirectories(repo.resolve("snapshots/" + commit));
        Files.createDirectories(repo.resolve("refs"));
        Files.writeString(repo.resolve("refs/main"), commit);
        Path bin = Files.write(repo.resolve("snapshots/" + commit + "/ggml-tiny.bin"), new byte[] {0});
        var m = models(false, ref);
        assertEquals(Map.of("model", bin), m.find(ref, Capability.TRANSCRIPTION, true).files());
        assertEquals(ref + " isn't a GGUF model (it names [model])", badRequest(() -> m.find(ref, Capability.CHAT, true)));
    }

    /**
     * A catalogue set run beside a model (silero-vad, for a live transcription, #679) is found as a catalogue model is:
     * refused, with the pull that fetches it, where it isn't downloaded and may not be; where downloads are allowed but
     * the call fetches nothing (models load only when told to), refused with the pull, without asking the Hub; offline,
     * the download fails as a model's does; once on disk, its files. An id that isn't a set of that kind is the
     * engine's mistake, not the caller's.
     */
    @Test void aCompanionSetIsFoundAsACatalogueModelIs() throws Exception {
        var refused = notServed(() -> models(false).companion("silero-vad", Kind.VAD, true));
        assertTrue(refused.getMessage().startsWith("no model silero-vad here: it isn't downloaded"), refused.getMessage());
        var notFetched = assertThrows(UnknownModelException.class, () -> models(true).companion("silero-vad", Kind.VAD, false));
        assertTrue(notFetched.getMessage().startsWith("no model silero-vad on disk here: it isn't downloaded")
                && notFetched.getMessage().contains("fornax pull silero-vad."), notFetched.getMessage());
        assertThrows(UncheckedIOException.class, () -> models(true).companion("silero-vad", Kind.VAD, true), "offline");
        assertTrue(logged.contains("downloading silero-vad: Silero VAD v6.2.0"), logged.toString());

        Path file = Files.createDirectories(dir.resolve("models")).resolve("ggml-silero-v6.2.0.bin");
        Files.write(file, new byte[] {1});
        assertEquals(Map.of("model", file), models(false).companion("silero-vad", Kind.VAD, false));
        assertEquals(Map.of("model", file), models(true).companion("silero-vad", Kind.VAD, true));
        assertThrows(IllegalStateException.class, () -> models(true).companion("silero-vad", Kind.TRANSCRIPTION, true));
        assertThrows(IllegalStateException.class, () -> models(true).companion("no-such-set", Kind.VAD, true));
    }

    /**
     * What a load or pin takes never asks the Hub, online with downloads allowed: a reference in the cache, with no
     * revision or at a commit, is found there. One not downloaded is refused with the pull that fetches it; one on a
     * branch, whose file the cache can't name, with the name that loads it once pulled, as pulling it again wouldn't.
     */
    @Test void findDownloadedNeverAsksTheHub() throws Exception {
        var asked = new AtomicInteger();
        var fake = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        fake.createContext("/", x -> { asked.incrementAndGet(); x.sendResponseHeaders(500, -1); x.close(); });
        fake.start();
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(false)
                .endpoint(java.net.URI.create("http://127.0.0.1:" + fake.getAddress().getPort()))
                .retryDelay(java.time.Duration.ofMillis(1)).build();
        try {
            String commit = "c".repeat(40);
            Path repo = dir.resolve("hf/models--someone--some-model-GGUF");
            Files.createDirectories(repo.resolve("snapshots/" + commit));
            Files.createDirectories(repo.resolve("refs"));
            Files.writeString(repo.resolve("refs/main"), commit);
            Path file = Files.write(repo.resolve("snapshots/" + commit + "/some-model-Q4_K_M.gguf"),
                    GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"));
            var m = models(hub, new ModelPool(1L << 30, null), true);
            assertEquals(file, m.findDownloaded(REF, Capability.CHAT).file("gguf"));
            String atCommit = "someone/some-model-GGUF@" + commit + ":Q4_K_M";
            assertEquals(file, m.findDownloaded(atCommit, Capability.CHAT).file("gguf"));

            String other = "someone/other-GGUF:Q4_K_M";
            var missing = assertThrows(UnknownModelException.class, () -> m.findDownloaded(other, Capability.CHAT));
            assertTrue(missing.getMessage().contains("fornax pull " + other + "."), missing.getMessage());
            String onMain = "someone/some-model-GGUF@main:Q4_K_M";
            var branch = assertThrows(UnknownModelException.class, () -> m.findDownloaded(onMain, Capability.CHAT));
            assertTrue(branch.getMessage().startsWith("no model " + onMain + " on disk here: "), branch.getMessage());
            assertFalse(branch.getMessage().contains("fornax pull " + onMain), "pulling it again wouldn't help: " + branch.getMessage());
            assertTrue(branch.getMessage().contains(REF), branch.getMessage());
            assertEquals(0, asked.get(), "the Hub was asked");
        } finally {
            fake.stop(0);
        }
    }

    /**
     * What a listing sizes never asks the Hub, online with downloads allowed: a catalogue model, a reference (whisper's
     * file for transcription, nothing for chat, which takes only a GGUF) and an embedding model known by name are found
     * with their files from the disk alone, and not kept. Files that come and go meanwhile (deleted, evicted, pulled
     * again) make a model unsized for that listing, never a download, whenever they go.
     */
    @Test void onDiskWithFilesNeverAsksTheHub() throws Exception {
        var asked = new AtomicInteger();
        var fake = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        fake.createContext("/", x -> { asked.incrementAndGet(); x.sendResponseHeaders(500, -1); x.close(); });
        fake.start();
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(dir.resolve("models"))))
                .offline(false).endpoint(java.net.URI.create("http://127.0.0.1:" + fake.getAddress().getPort()))
                .retryDelay(java.time.Duration.ofMillis(1)).build();
        var stop = new java.util.concurrent.atomic.AtomicBoolean();
        Thread churn = null;
        try {
            Map<String, Path> qwen = new java.util.LinkedHashMap<>();
            for (var p : ModelCatalog.require("qwen3-0.6b").parts()) {
                Path f = dir.resolve("models").resolve(p.primary().file());
                Files.createDirectories(f.getParent());
                qwen.put(p.role(), Files.write(f, new byte[] {0}));
            }
            String commit = "c".repeat(40);
            Path repo = dir.resolve("hf/models--someone--some-model-GGUF");
            Files.createDirectories(repo.resolve("snapshots/" + commit));
            Files.createDirectories(repo.resolve("refs"));
            Files.writeString(repo.resolve("refs/main"), commit);
            Path file = Files.write(repo.resolve("snapshots/" + commit + "/some-model-Q4_K_M.gguf"), new byte[] {0});
            String whisper = "someone/some-model-GGUF:ggml-tiny.bin";
            Path bin = Files.write(repo.resolve("snapshots/" + commit + "/ggml-tiny.bin"), new byte[] {0});
            Path embed = Files.write(dir.resolve("models/tiny-embed-Q8_0.gguf"), new byte[] {0});
            var m = models(hub, new ModelPool(1L << 30, null), true);

            assertEquals(qwen, m.onDiskWithFiles("qwen3-0.6b", Capability.CHAT).orElseThrow().files());
            assertEquals(Map.of("gguf", file), m.onDiskWithFiles(REF, Capability.CHAT).orElseThrow().files());
            assertEquals(Map.of("model", bin), m.onDiskWithFiles(whisper, Capability.TRANSCRIPTION).orElseThrow().files());
            assertEquals(Optional.empty(), m.onDiskWithFiles(whisper, Capability.CHAT), "not a GGUF: a load refuses it");
            assertEquals(Map.of("gguf", embed), m.onDiskWithFiles("tiny-embed", Capability.EMBEDDING).orElseThrow().files());
            assertEquals(Optional.empty(), m.found(Capability.CHAT, "qwen3-0.6b"), "not kept");
            assertEquals(Optional.empty(), m.found(Capability.CHAT, REF), "not kept");

            Path churned = qwen.get("gguf");
            churn = Thread.ofPlatform().start(() -> {   // gone and back, over and over, as the listings run
                try {
                    while (!stop.get()) {
                        Files.deleteIfExists(churned);
                        Files.deleteIfExists(file);
                        Thread.onSpinWait();
                        Files.write(churned, new byte[] {0});
                        Files.write(file, new byte[] {0});
                    }
                } catch (IOException e) { throw new UncheckedIOException(e); }
            });
            for (int i = 0; i < 500; i++) {
                try {   // a file gone as it is sized is the disk failing, which the listing leaves unsized too
                    m.onDiskWithFiles("qwen3-0.6b", Capability.CHAT).ifPresent(f -> assertEquals(qwen, f.files()));
                    m.onDiskWithFiles(REF, Capability.CHAT).ifPresent(f -> assertEquals(Map.of("gguf", file), f.files()));
                } catch (UncheckedIOException gone) { /* as LocalRuntime.sizes takes it */ }
            }
            stop.set(true);
            churn.join();
            Files.delete(churned);
            Files.delete(file);
            Files.delete(bin);
            Files.delete(embed);
            assertEquals(Optional.empty(), m.onDiskWithFiles("qwen3-0.6b", Capability.CHAT), "gone");
            assertEquals(Optional.empty(), m.onDiskWithFiles(REF, Capability.CHAT), "gone");
            assertEquals(Optional.empty(), m.onDiskWithFiles(whisper, Capability.TRANSCRIPTION), "gone");
            assertEquals(Optional.empty(), m.onDiskWithFiles("tiny-embed", Capability.EMBEDDING), "gone");
            assertEquals(0, asked.get(), "the Hub was asked");
        } finally {
            stop.set(true);
            if (churn != null) churn.join();
            fake.stop(0);
        }
    }

    /** A catalogue model already downloaded is found with its files, and nothing is downloaded for it. */
    @Test void aDownloadedCatalogueModelIsFoundWithItsFiles() throws Exception {
        var set = ModelCatalog.require("qwen3-0.6b");
        for (var p : set.parts()) {
            Path f = dir.resolve("models").resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, new byte[] {0});
        }
        var f = models(false).find("Qwen3-0.6B", Capability.CHAT, true);
        assertEquals("CHAT:qwen3-0.6b", f.key());
        assertEquals(set, f.set());
        assertTrue(f.files().containsKey("gguf"), f.files().toString());
        assertTrue(logged.isEmpty(), logged.toString());
    }

    // ---- what a model's template adds ----

    /**
     * A chat model's template adds its traits (TOOLS, THINKING) to its kind's; no other use gets them, nor a set chat
     * can't be asked anything of (a song model named for chat), whatever its file's template holds, nor any model on an
     * engine that reads no templates (jitllm). Every chat model on the engine that reads them (llama.cpp's) decides,
     * whatever its template; none on jitllm does.
     */
    @Test void onlyAChatModelGetsItsTemplatesTraits() {
        Set<Capability> tools = Set.of(Capability.TOOLS, Capability.THINKING);
        assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.THINKING, Capability.DECIDE),
                LocalModels.traits(Capability.CHAT, null, tools));
        assertEquals(Set.of(Capability.CHAT, Capability.DECIDE), LocalModels.traits(Capability.CHAT, null, Set.of()),
                "a template with neither");
        assertEquals(Set.of(Capability.EMBEDDING), LocalModels.traits(Capability.EMBEDDING, null, tools));
        assertEquals(Set.of(Capability.RERANK), LocalModels.traits(Capability.RERANK, null, tools), "a reranker decides nothing");
        assertEquals(Set.of(), LocalModels.traits(Capability.CHAT, ModelCatalog.require("ace-step"), tools));
        assertEquals(Set.of(Capability.CHAT), LocalModels.traits(Capability.CHAT, null, tools, false), "an engine that reads none");
        assertEquals(Set.of(Capability.CHAT, Capability.VISION),
                LocalModels.traits(Capability.CHAT, ModelCatalog.require("qwen3-vl-4b"), tools, false), "nor the catalogue's");
    }

    /**
     * A catalogue chat model has what the catalogue declares, whatever its template says or before it is read: Qwen3
     * 4B Instruct 2507's template takes thinking, but it doesn't think; Hy-MT3 translates, which no file says. A GGUF
     * that isn't the catalogue's (a path, or a set of the same id from elsewhere) keeps all llama.cpp says. Each decides,
     * as llama.cpp decides with any chat model, though the catalogue declares it for none.
     */
    @Test void aCatalogueModelHasWhatTheCatalogueDeclares() {
        Set<Capability> tools = Set.of(Capability.TOOLS, Capability.THINKING);
        ModelSet qwen = ModelCatalog.require("qwen3-4b");
        assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.DECIDE), LocalModels.traits(Capability.CHAT, qwen, tools));
        assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.DECIDE), LocalModels.traits(Capability.CHAT, qwen, Set.of()),
                "before its template is read");
        assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.THINKING, Capability.DECIDE),
                LocalModels.traits(Capability.CHAT, ModelCatalog.require("qwen3-0.6b"), Set.of()), "a model that thinks");
        assertEquals(Set.of(Capability.CHAT, Capability.VISION, Capability.TOOLS, Capability.DECIDE),
                LocalModels.traits(Capability.CHAT, ModelCatalog.require("qwen3-vl-4b"), tools));
        assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.GENERIC_TOOLS, Capability.TRANSLATION, Capability.DECIDE),
                LocalModels.traits(Capability.CHAT, ModelCatalog.require("hy-mt3-1.8b"), Set.of()));
        assertEquals(Set.of(Capability.EMBEDDING), LocalModels.traits(Capability.EMBEDDING, qwen, Set.of()),
                "only for chat");
        assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.THINKING, Capability.DECIDE),
                LocalModels.traits(Capability.CHAT, null, tools), "not a catalogue set: llama.cpp's answer");
        var lookalike = ModelSet.of(qwen.id(), ModelSet.Kind.CHAT, qwen.title(), qwen.engine(),
                ModelSet.Part.of("gguf", "someone/else", "q.gguf"));
        assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.THINKING, Capability.DECIDE),
                LocalModels.traits(Capability.CHAT, lookalike, tools), "nor a set of its id from elsewhere");
        for (ModelSet m : ModelCatalog.all())
            assertFalse(ModelCatalog.declared(m).contains(Capability.DECIDE), m.id() + ": the engine's, not the catalogue's");
    }

    /** A model's GGUF where it is on disk, by each kind of name, without a fetch; its template read only from there. */
    @Test void aModelsGgufIsFoundOnDiskWithoutAFetch() throws Exception {
        var m = models(true);
        Path path = gguf("chat.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2");
        assertEquals(Optional.of(path), m.gguf(path.toString(), Capability.CHAT));
        assertEquals(Optional.empty(), m.gguf(dir.resolve("gone.gguf").toString(), Capability.CHAT));
        assertEquals(Optional.empty(), m.gguf("qwen3-0.6b", Capability.CHAT), "not downloaded");
        assertEquals(Optional.empty(), m.gguf(REF, Capability.CHAT), "nor in the cache");
        assertEquals(Optional.empty(), m.template("qwen3-0.6b", Capability.CHAT, g -> Set.of(Capability.TOOLS)),
                "no file to read the template of yet");
        Files.createDirectories(dir.resolve("models"));
        Path qwen = Files.write(dir.resolve("models").resolve(ModelCatalog.require("qwen3-0.6b").parts().stream()
                .filter(p -> p.role().equals("gguf")).findFirst().orElseThrow().primary().file()), new byte[] {0});
        assertEquals(Optional.of(qwen), m.gguf("Qwen3-0.6B", Capability.CHAT), "a catalogue model, by its alias in any case");
        assertEquals(Optional.of(Set.of(Capability.TOOLS)), m.template("qwen3-0.6b", Capability.CHAT, g -> Set.of(Capability.TOOLS)));
        Path embed = Files.write(dir.resolve("models/tiny-embed-Q8_0.gguf"), new byte[] {0});
        assertEquals(Optional.of(embed), m.gguf("tiny-embed", Capability.EMBEDDING), "an embedding model known by name");
        assertEquals(Optional.of(Set.of()), m.template("tiny-embed", Capability.EMBEDDING, g -> { throw new AssertionError("read"); }),
                "no template is read for any use but chat");
        var found = m.find(path.toString(), Capability.CHAT, true);
        assertEquals(Optional.of(found.file("gguf")), m.gguf(path.toString(), Capability.CHAT), "a model found with its files");
    }

    /** The stamp a cache keys a file's reading by changes with the file, and is empty for one that isn't there. */
    @Test void aFilesStampChangesWithIt() throws Exception {
        Path f = Files.write(dir.resolve("a.gguf"), new byte[] {1});
        String before = LocalModels.stamp(f);
        assertFalse(before.isEmpty());
        assertEquals(before, LocalModels.stamp(f), "unchanged");
        Files.write(f, new byte[] {1, 2});
        assertNotEquals(before, LocalModels.stamp(f), "another size");
        Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(0));
        String old = LocalModels.stamp(f);
        Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(60_000));
        assertNotEquals(old, LocalModels.stamp(f), "another modification time");
        assertEquals("", LocalModels.stamp(dir.resolve("gone.gguf")));
    }

    // ---- leasing ----

    /** Its files' size and the extra bytes in the budget, its slots taken at once, loaded once, and said so. */
    @Test void aLeaseLoadsOnceSizedByItsFilesAndTheExtra() throws Exception {
        String path = Files.write(dir.resolve("chat.gguf"), new byte[1234]).toString();
        var pool = new ModelPool(1L << 30, null);
        var m = models(hub(), pool, false, path);
        var f = m.find(path, Capability.CHAT, true);
        var loads = new AtomicInteger();
        var model = new AutoCloseable() { @Override public void close() {} };
        try (var a = m.lease(f, 1000, 2, found -> { assertSame(f, found); loads.incrementAndGet(); return model; });
             var b = m.<AutoCloseable>lease(f, 1000, 2, found -> { loads.incrementAndGet(); return model; })) {   // a second slot
            assertSame(model, a.model());
            assertSame(model, b.model());
            assertEquals(1, loads.get());
            var entry = pool.entries().getFirst();
            assertEquals("CHAT:" + path, entry.key());
            assertEquals(1234 + 1000, entry.sizeBytes());
        }
        assertEquals(List.of("loading " + path + " for chat"), logged);
        assertThrows(IllegalArgumentException.class, () -> m.lease(f, 0, 1, found -> model), "a key keeps its slots");
    }

    /** A loader's I/O failure names the model; anything else it throws goes up as it is. */
    @Test void aLoadersIoFailureNamesTheModel() throws Exception {
        String path = Files.write(dir.resolve("chat.gguf"), new byte[] {0}).toString();
        var m = models(false, path);
        var f = m.find(path, Capability.CHAT, true);
        var cause = new IOException("disk gone");
        var e = assertThrows(UncheckedIOException.class, () -> m.lease(f, 0, 1, found -> { throw new UncheckedIOException(cause); }));
        assertEquals(path + ": " + cause, e.getMessage());
        assertSame(cause, e.getCause());
        var other = new IllegalStateException("engine (rc=3): failed");
        assertSame(other, assertThrows(IllegalStateException.class, () -> m.lease(f, 0, 1, found -> { throw other; })));
    }

    /** A file gone since the model was found can't be sized: an I/O failure before anything is loaded. */
    @Test void aLeaseOfAFileGoneSinceItWasFoundIsAnIoFailure() throws Exception {
        Path file = Files.write(dir.resolve("chat.gguf"), new byte[] {0});
        var m = models(false, file.toString());
        var f = m.find(file.toString(), Capability.CHAT, true);
        Files.delete(file);
        var loads = new AtomicInteger();
        assertThrows(UncheckedIOException.class, () -> m.<AutoCloseable>lease(f, 0, 1, found -> { loads.incrementAndGet(); return () -> {}; }));
        assertEquals(0, loads.get());
        assertTrue(logged.isEmpty(), logged.toString());
    }

    /** A wording without one of its parts fails when it is made, not as a NullPointerException in a refusal's place. */
    @Test void aWordingNeedsEachPart() {
        assertThrows(NullPointerException.class, () -> new LocalModels.Wording(null, (n, d) -> "", ""));
        assertThrows(NullPointerException.class, () -> new LocalModels.Wording("this", null, ""));
        assertThrows(NullPointerException.class, () -> new LocalModels.Wording("this", (n, d) -> "", null));
    }

    /** Each part a LocalModels is made with is required when it is made, not first used in a download, load or refusal. */
    @Test void aLocalModelsNeedsEachPart() {
        var pool = new ModelPool(1L << 30, null);
        var w = LocalModels.Wording.IN_PROCESS;
        var none = PullListener.NONE;
        List<org.junit.jupiter.api.function.Executable> nulls = List.of(
                () -> new LocalModels(null, pool, List.of(), false, Map.of(), Map.of(), none, s -> {}, w),
                () -> new LocalModels(hub(), null, List.of(), false, Map.of(), Map.of(), none, s -> {}, w),
                () -> new LocalModels(hub(), pool, List.of(), false, Map.of(), null, none, s -> {}, w),
                () -> new LocalModels(hub(), pool, List.of(), false, Map.of(), Map.of(), null, s -> {}, w),
                () -> new LocalModels(hub(), pool, List.of(), false, Map.of(), Map.of(), none, null, w),
                () -> new LocalModels(hub(), pool, List.of(), false, Map.of(), Map.of(), none, s -> {}, null));
        for (var call : nulls) assertThrows(NullPointerException.class, call);
    }

    @Test
    void aRefusalNamesItsCallerAsTheWordingSays() {
        var app = new LocalModels(hub(), new ModelPool(1L << 30, null), List.of(), false, EMBEDDINGS, Map.of(), PullListener.NONE, s -> {},
                LocalModels.Wording.IN_PROCESS);
        for (String name : List.of(REF, "qwen3-4b", "/no/such/model.gguf", "not a name at all")) {
            String m = assertThrows(UnknownModelException.class, () -> app.find(name, Capability.CHAT, false)).getMessage();
            assertFalse(m.contains("server") || m.contains("/v1/") || m.contains("-m ") || m.contains("--allow"), m);
        }
        String m = assertThrows(UnknownModelException.class, () -> app.find(REF, Capability.CHAT, false)).getMessage();
        assertTrue(m.contains("this application only serves") && m.contains("fornax pull " + REF) && m.endsWith("Fornax.models() lists what is here"), m);
        // an embedding model known by name: pull takes its reference, from this LocalModels' own names, not the name
        String embed = assertThrows(UnknownModelException.class, () -> app.find("TINY-EMBED", Capability.EMBEDDING, false)).getMessage();
        assertTrue(embed.contains("Download it first: fornax pull " + EMBEDDINGS.get("tiny-embed") + "."), embed);
        // a server restarts with the name, which -m takes
        String server = assertThrows(UnknownModelException.class, () -> models(false).find("tiny-embed", Capability.EMBEDDING, false))
                .getMessage();
        assertTrue(server.contains("Start it with -m tiny-embed,"), server);
    }

    // ---- what the cache has (#747) ----

    static final Object[] CHAT_HEADER = {"general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"};

    /**
     * A file of a repo in a Hugging Face cache under {@code root}, in the snapshot {@code refs/main} names, as a pull
     * leaves it; null bytes for none written.
     */
    static Path cached(Path root, String repo, String file, byte[] bytes) throws IOException {
        Path folder = root.resolve("models--" + repo.replace("/", "--"));
        String commit = "c".repeat(40);
        Files.createDirectories(folder.resolve("refs"));
        Files.writeString(folder.resolve("refs/main"), commit);
        Path f = folder.resolve("snapshots/" + commit).resolve(file);
        Files.createDirectories(f.getParent());
        return Files.write(f, bytes);
    }

    private Path cached(String repo, String file, Object... header) throws IOException {
        return cached(dir.resolve("hf"), repo, file, GgufHeaderTest.gguf(header));
    }

    private List<String> listed(LocalModels m) {
        return m.here(LocalModels.USES).stream().map(LocalModels.Here::id).toList();
    }

    /**
     * Every GGUF model in the cache that runs by reference is listed by it, with its use from its header, though this
     * was started with none of them and downloads aren't allowed: a chat model, an embedding model, a split model once
     * by its first part. Not a download still under way (a link to no blob, a copy not yet whole), a split model with a
     * part to come, a projector, an encoder for another model, an embedding encoder that pools nothing (#748), a file
     * whose header can't be read, nor a file of a catalogue set, which is that set's (listed by its alias, once whole).
     */
    @Test void theCacheListsEveryGgufModelThatRunsByReference() throws Exception {
        cached("someone/chat-GGUF", "chat-Q4_K_M.gguf", CHAT_HEADER);
        cached("someone/chat-GGUF", "mmproj-F16.gguf", "general.architecture", "clip");
        cached("someone/embed-GGUF", "embed-Q8_0.gguf", "general.architecture", "bert", "bert.pooling_type", 2L);
        cached("someone/big-GGUF", "Q8_0/big-Q8_0-00001-of-00002.gguf", CHAT_HEADER);
        cached("someone/big-GGUF", "Q8_0/big-Q8_0-00002-of-00002.gguf");
        cached("someone/big-GGUF", "Q4_0/big-Q4_0-00001-of-00002.gguf", CHAT_HEADER);   // its second part to come
        Path partial = cached("someone/partial-GGUF", "partial-Q8_0.gguf.copying", CHAT_HEADER);
        Files.createSymbolicLink(partial.resolveSibling("linked-Q8_0.gguf"), dir.resolve("hf/blobs-missing/x.incomplete"));
        cached("someone/umt5-GGUF", "umt5-Q8_0.gguf", "general.architecture", "t5encoder", "tokenizer.ggml.model", "t5");
        cached("someone/minilm-GGUF", "minilm-Q8_0.gguf", "general.architecture", "bert", "tokenizer.ggml.model", "bert");
        cached(dir.resolve("hf"), "someone/broken-GGUF", "broken-Q8_0.gguf", "not a gguf".getBytes());
        var qwen = ModelCatalog.require("qwen3-0.6b").parts().get(0).primary();
        cached(qwen.repo(), qwen.file(), CHAT_HEADER);

        var m = models(false);
        String big = "someone/big-GGUF:Q8_0/big-Q8_0-00001-of-00002.gguf";
        assertEquals(List.of(big, "someone/chat-GGUF:chat-Q4_K_M.gguf", "someone/embed-GGUF:embed-Q8_0.gguf"), listed(m));
        var uses = m.here(LocalModels.USES).stream().collect(java.util.stream.Collectors.toMap(LocalModels.Here::id, LocalModels.Here::use));
        assertEquals(Capability.CHAT, uses.get(big));
        assertEquals(Capability.EMBEDDING, uses.get("someone/embed-GGUF:embed-Q8_0.gguf"), "by its header's pooling type");
        assertEquals(List.of("someone/embed-GGUF:embed-Q8_0.gguf"),
                m.here(Set.of(Capability.EMBEDDING)).stream().map(LocalModels.Here::id).toList(), "only the uses asked for");
    }

    /**
     * A model in the cache is served as a catalogue model already downloaded is, downloads allowed or not: found with
     * its file from the disk, by its listed reference or another that names the same file (its quant), loaded and pinned
     * through {@link LocalModels#findDownloaded}. One not in the cache is refused as not downloaded, saying how to get it.
     */
    @Test void aModelInTheCacheIsServedWithoutDownloadsAllowed() throws Exception {
        Path file = cached("someone/some-model-GGUF", "some-model-Q4_K_M.gguf", CHAT_HEADER);
        var m = models(false);
        for (String ref : List.of("someone/some-model-GGUF:some-model-Q4_K_M.gguf", REF)) {
            assertEquals(file, m.find(ref, Capability.CHAT, true).file("gguf"), ref);
            assertEquals(file, m.findDownloaded(ref, Capability.CHAT).file("gguf"), ref);
        }
        var missing = notServed(() -> m.find("someone/other-GGUF:Q4_K_M", Capability.CHAT, false));
        assertTrue(missing.getMessage().startsWith("no model someone/other-GGUF:Q4_K_M here: it isn't downloaded"), missing.getMessage());
        assertTrue(missing.getMessage().contains("models already downloaded (catalogue models, and GGUFs in the Hugging Face cache"),
                missing.getMessage());
        String branch = "someone/some-model-GGUF@main:Q4_K_M";
        var onBranch = notServed(() -> m.find(branch, Capability.CHAT, false));   // its file only the Hub can name
        assertTrue(onBranch.getMessage().startsWith("no model " + branch + " here: it is on a branch or tag, whose file only"
                + " the Hub can name, so it is served from the cache only as " + REF + " (or at a commit)"), onBranch.getMessage());
        // nothing outside the cache, by a reference that climbs out of its repo or the cache
        Path outside = Files.write(dir.resolve("outside-Q4_K_M.gguf"), GgufHeaderTest.gguf(CHAT_HEADER));
        for (String climbs : List.of("someone/some-model-GGUF:../../../../" + outside.getFileName(),
                "../..:" + outside.getFileName(), "someone/some-model-GGUF:" + outside))
            assertThrows(IllegalArgumentException.class, () -> m.find(climbs, Capability.CHAT, true), climbs);
        Files.delete(file);
        notServed(() -> models(false).find(REF, Capability.CHAT, true));   // gone: refused, never downloaded
    }

    /**
     * A model pulled into the cache is listed without a load, listed as loaded while it is, and still listed once
     * unloaded: the listing is the cache's, not the pool's.
     */
    @Test void aPulledModelStaysListedOnceUnloaded() throws Exception {
        String ref = "someone/some-model-GGUF:some-model-Q4_K_M.gguf";
        cached("someone/some-model-GGUF", "some-model-Q4_K_M.gguf", CHAT_HEADER);
        var pool = new ModelPool(1L << 30, null);
        var m = models(hub(), pool, false);
        assertEquals(List.of(ref), listed(m), "listed before any load");
        var f = m.findDownloaded(ref, Capability.CHAT);
        try (var lease = m.<AutoCloseable>lease(f, 0, 1, found -> () -> {})) {
            assertEquals(List.of(new LocalModels.Here(ref, Capability.CHAT, Set.of(Capability.CHAT), true)),
                    m.here(LocalModels.USES));
        }
        assertTrue(pool.unload(f.key()));
        assertEquals(List.of(new LocalModels.Here(ref, Capability.CHAT, Set.of(Capability.CHAT), false)),
                m.here(LocalModels.USES), "still listed, not loaded");
    }

    /**
     * A file in the cache is listed once: by the name a model listed before it has, when that is the same file (a
     * reference by its quant, asked for or loaded), not again by its file's reference; nor is a catalogue set's file
     * listed by reference, whether the set is whole or not.
     */
    @Test void aFileListedByAnotherNameIsntListedAgain() throws Exception {
        cached("someone/some-model-GGUF", "some-model-Q4_K_M.gguf", CHAT_HEADER);
        cached("someone/some-model-GGUF", "some-model-Q8_0.gguf", CHAT_HEADER);
        var pool = new ModelPool(1L << 30, null);
        var m = models(hub(), pool, false);
        m.requested(REF);
        assertEquals(List.of(REF, "someone/some-model-GGUF:some-model-Q8_0.gguf"), listed(m));

        var other = models(hub(), pool, false);   // a pool another LocalModels loaded the quant by its tag into
        var f = other.findDownloaded("someone/some-model-GGUF:Q8_0", Capability.CHAT);
        try (var lease = other.<AutoCloseable>lease(f, 0, 1, found -> () -> {})) {
            assertEquals(List.of("someone/some-model-GGUF:Q8_0", "someone/some-model-GGUF:some-model-Q4_K_M.gguf"),
                    listed(models(hub(), pool, false)));
        }

        var qwen = ModelCatalog.require("qwen3-0.6b").parts().get(0).primary();
        cached(qwen.repo(), qwen.file(), CHAT_HEADER);
        assertFalse(listed(m).contains(qwen.repo() + ":" + qwen.file()), "a part of qwen3-0.6b, not whole: not by reference");
    }

    /**
     * An optional group's file in the cache (FLUX 3 Image Klein's prompt upsampler, #773) is that set's helper, not a
     * model the server lists by reference, though its header is a chat model's: the server ignores optional parts.
     */
    @Test void anOptionalGroupsFileIsntListedByReference() throws Exception {
        var pup = ModelCatalog.require("flux3-klein").optionalGroup(ModelCatalog.UPSAMPLER).orElseThrow().parts().get(0).primary();
        cached(pup.repo(), pup.file(), CHAT_HEADER);
        cached("someone/some-model-GGUF", "some-model-Q8_0.gguf", CHAT_HEADER);
        var m = models(hub(), new ModelPool(1L << 30, null), false);
        assertEquals(List.of("someone/some-model-GGUF:some-model-Q8_0.gguf"), listed(m));
    }

    /**
     * A variant's pool key is its model's with the file's real path after it, and reads back to its model's key, so
     * each pool over these models (a server's, Studio's) keys and unloads a variant alike (#813).
     */
    @Test void aVariantsKeyReadsBackToItsModels() {
        Path file = Path.of("models", "enc.gguf").toAbsolutePath();
        String key = LocalModels.variantKey("IMAGE:flux2-klein", "llm", file);
        assertEquals("IMAGE:flux2-klein (with llm " + file + ")", key);
        assertEquals("IMAGE:flux2-klein", LocalModels.variantOf(key));
        assertEquals("IMAGE:flux2-klein", LocalModels.variantOf("IMAGE:flux2-klein"), "any other key as it is");
    }
}
