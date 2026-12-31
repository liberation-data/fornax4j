package org.fornax4j.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.LocalModels;
import org.fornax4j.LocalRuntime;
import org.fornax4j.MemoryReader;
import org.fornax4j.api.Capability;
import org.fornax4j.api.ContextEstimate;
import org.fornax4j.api.ContextLengthException;
import org.fornax4j.api.ContextMismatchException;
import org.fornax4j.api.DetectRequest;
import org.fornax4j.api.Detections;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.Image;
import org.fornax4j.api.ImageEditRequest;
import org.fornax4j.api.ImageEditor;
import org.fornax4j.api.ImageRequest;
import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.ModelRefusedException;
import org.fornax4j.api.NoRoomException;
import org.fornax4j.api.Ranking;
import org.fornax4j.api.Song;
import org.fornax4j.api.SongRequest;
import org.fornax4j.api.Stems;
import org.fornax4j.api.Track;
import org.fornax4j.api.Transcription;
import org.fornax4j.api.UnknownModelException;
import org.fornax4j.api.UnsupportedCapabilityException;
import org.fornax4j.api.Video;
import org.fornax4j.api.VideoProgress;
import org.fornax4j.api.VideoRequest;
import org.fornax4j.api.Voice;
import org.fornax4j.api.internal.Wav;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.PullListener;
import org.fornax4j.internal.CatalogueFigures;
import org.fornax4j.internal.Songs;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What fornax-api's {@link Fornax#load}, {@link Fornax#unload}, {@link Fornax#pin}, {@link Fornax#unpin} and
 * {@link Fornax#models} do, and its calls of the kinds a server's own routes run (reranking, image edits, songs, stems,
 * video and detection), wherever the model runs: in-process ({@link InProcessModelsTest}) and on a Fornax4j Server
 * through fornax-api's client ({@link RemoteModelsTest}). Both run on the real runtime and pool, and on Fornax4j
 * Server's own routes for the remote side, with a provider that loads nothing ({@link Fake}), so
 * that they run without models or natives. Four catalogue models are "downloaded" (files of a header, in a model folder
 * in the test's own directory), each counted as 300 MB in a 1 GB budget whose pin cap is half of it: three fit, and one
 * pinned beside another doesn't. The machine is a made-up one, a 16 GiB one with 6 GiB free, whose floor is 4 GiB, so
 * that nothing here hangs on the memory free where the test runs.
 */
abstract class ModelsContract {
    static final long MB = 1L << 20;
    static final String CHAT = "qwen3-0.6b", IMAGE = "flux2-klein", SPEECH = "kokoro", TRANSCRIPTION = "whisper-base.en";
    /** An image set that needs a picture to edit, on disk too: it has only IMAGE_EDIT. */
    static final String EDIT = "qwen-image-edit";
    /** A video set: on disk only where a test puts it there. */
    static final String VIDEO = "ltx-2.5-distilled";
    /** A song set, on disk too. */
    static final String SONG = "ace-step-turbo";
    /** A detection set: on disk only where a test puts it there. */
    static final String DETECTION = "grounding-dino-tiny";
    /** A detection set that names what it finds itself and takes no labels: on disk only where a test puts it there. */
    static final String FLORENCE = "florence-2-base";
    /** Qwen3-ASR's sets, on disk too: transcription as text alone, through llama.cpp (#553). */
    static final String ASR = "qwen3-asr-0.6b", ASR_LARGE = "qwen3-asr-1.7b";
    /**
     * The context the catalogue files' headers say their models were trained for ({@link ProviderEnginesTest#header}),
     * and so what a load without a size gives them here, where the settings' context is 0, the model's own.
     */
    static final int WINDOW = 32768;

    @TempDir Path dir;
    /** The bytes free on the made-up disk the model cache is on, as the side's hub reads them. */
    long diskFree = 100L << 30;
    Fornax fornax;
    /** The side's provider, made when the side opens: what it loaded. */
    Fake fake;
    /** Where the side's "loading ..." lines go, as a load starts in the pool: nowhere unless a test says. */
    volatile java.util.function.Consumer<String> logging = s -> {};

    /**
     * The side's {@code Fornax}, its models found and kept with these settings, on this machine; sets {@link #fake} to
     * its provider, whose models take {@code extra} besides their files.
     */
    abstract Fornax open(LocalRuntime.Settings settings, MemoryReader machine) throws Exception;

    /** How the side's refusals read ({@link LocalModels.Wording}). */
    abstract LocalModels.Wording wording();

    /** Closes what {@link #open} started besides the {@code Fornax}. */
    void closeSide() {}

    @BeforeEach void start() throws Exception {
        Path meminfo = dir.resolve("machine/proc/meminfo");
        Files.createDirectories(meminfo.getParent());
        Files.writeString(meminfo, "MemTotal: " + (16L << 20) + " kB\nMemAvailable: " + (6L << 20) + " kB\n");
        for (String id : List.of(CHAT, IMAGE, SPEECH, TRANSCRIPTION, EDIT, SONG, ASR, ASR_LARGE)) onDisk(id);
        Path odd = odd();
        Files.createDirectories(odd.getParent());
        Files.write(odd, ProviderEnginesTest.header(1024));
        Files.write(reranker(),
                org.fornax4j.hub.GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 4L));
        Files.write(separator(), org.fornax4j.hub.GgufHeaderTest.gguf("general.architecture", "htdemucs", "stems.model", "htdemucs"));
        Files.write(embedder(),
                org.fornax4j.hub.GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 3L));
        fornax = open(settings(LocalRuntime.Loading.ON_REQUEST, null), MemoryReader.linux(dir.resolve("machine")));
    }

    /** A catalogue set's files, each a header, in the test's model folder: "downloaded". */
    void onDisk(String id) throws java.io.IOException {
        for (var p : ModelCatalog.require(id).parts()) {
            Path f = dir.resolve("models").resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, ProviderEnginesTest.header(1024));
        }
    }

    /** The side's settings, its models loading as {@code loading} says. */
    LocalRuntime.Settings settings(LocalRuntime.Loading loading) { return settings(loading, null); }

    /** The contract's settings, with this idle timeout (null: never unload an idle model). */
    LocalRuntime.Settings settings(java.time.Duration idleTimeout) { return settings(LocalRuntime.Loading.ON_REQUEST, idleTimeout); }

    /** The side's settings, its models loading as {@code loading} says, with this idle timeout (null: never). */
    LocalRuntime.Settings settings(LocalRuntime.Loading loading, java.time.Duration idleTimeout) {
        FornaxHub hub = org.fornax4j.hub.FreeSpace.of(FornaxHub.builder().cacheRoot(dir.resolve("hf"))
                .modelFolders(new ModelFolders(List.of(dir.resolve("models")))).offline(true), diskFree).build();
        return new LocalRuntime.Settings(hub, 1L << 30, 1L << 29, idleTimeout, 0, 1,
                List.of(odd().toString(), reranker().toString(), separator().toString(), embedder().toString()), false, loading, LocalRuntime.EMBEDDINGS, LocalRuntime.EMBEDDING_SHA256, wording(),
                PullListener.NONE, s -> logging.accept(s));
    }

    /** The side closed and opened again, its models loading as {@code loading} says. */
    void reopen(LocalRuntime.Loading loading) throws Exception {
        try { fornax.close(); }
        finally { closeSide(); }
        fornax = open(settings(loading), MemoryReader.linux(dir.resolve("machine")));
    }

    /**
     * A chat model by a path with a space, {@code #}, {@code ?}, {@code %}, {@code +} and a non-ASCII letter in it, which
     * the side is started with (a path is served only then).
     */
    Path odd() { return dir.resolve("odd dir #1 ?50% +é").resolve("m é.gguf"); }

    /** A reranker (a GGUF whose header's pooling is rank), which the side is started with too. */
    Path reranker() { return dir.resolve("scorer.gguf"); }

    /** A stems.cpp model (a GGUF whose header has {@code stems.model}), which the side is started with too. */
    Path separator() { return dir.resolve("separator.gguf"); }

    /** An embedding model (a GGUF whose header's pooling is last-token), which the side is started with too. */
    Path embedder() { return dir.resolve("embed.gguf"); }

    @AfterEach void stop() {
        try { if (fornax != null) fornax.close(); }
        finally { closeSide(); }
    }

    /** The provider, made on first use (in-process) or with the server, each model counted as 300 MB besides its files. */
    void made(Fake f) {
        fake = f;
        f.extra = found -> 300 * MB;
    }

    /** The bytes of a catalogue model's files on disk here, or of the model by {@link #odd} path's. */
    long disk(String id) {
        long n = 0;
        try {
            if (id.equals(odd().toString())) return Files.size(odd());
            if (id.equals(reranker().toString())) return Files.size(reranker());
            if (id.equals(separator().toString())) return Files.size(separator());
            for (var p : ModelCatalog.require(id).parts()) n += Files.size(dir.resolve("models").resolve(p.primary().file()));
        } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        return n;
    }

    /** What loading a model on disk here takes of the budget: its files, and the 300 MB besides ({@link #made}). */
    long size(String id) { return disk(id) + 300 * MB; }

    /** The listing, by id. */
    Map<String, ModelInfo> listed() {
        return fornax.models().stream().collect(Collectors.toMap(ModelInfo::id, Function.identity()));
    }

    /** A load loads the model through its provider, and answers with it loaded, holding its size, unpinned. */
    @Test void loadLoadsTheModelAndAnswersWithIt() {
        ModelInfo m = fornax.load(CHAT);
        assertEquals(CHAT, m.id());
        assertEquals(ModelInfo.State.LOADED, m.state());
        assertTrue(m.residentBytes() >= 300 * MB, m.toString());
        assertFalse(m.pinned());
        assertTrue(m.capabilities().contains(Capability.CHAT), m.toString());
        assertEquals(List.of("CHAT:" + CHAT), fake.loaded);
    }

    /** A second load loads nothing, and answers the same. */
    @Test void aSecondLoadLoadsNothingAndAnswersTheSame() {
        ModelInfo first = fornax.load(CHAT);
        assertEquals(first, fornax.load(CHAT));
        assertEquals(List.of("CHAT:" + CHAT), fake.loaded, "not loaded again");
    }

    /** An unload frees the model: it holds nothing after, and an unload of a model not loaded does nothing. */
    @Test void unloadFreesTheModel() {
        fornax.load(CHAT);
        ModelInfo m = fornax.unload(CHAT);
        assertEquals(new ModelInfo(CHAT, m.capabilities(), ModelInfo.State.NOT_LOADED, 0, size(CHAT), disk(CHAT), false, null,
                WINDOW, WINDOW, "chat"), m);
        assertEquals(m, listed().get(CHAT));
        assertEquals(m, fornax.unload(CHAT), "not loaded: nothing to do");
        assertEquals(List.of("CHAT:" + CHAT), fake.loaded);
    }

    /** A pin loads the model and keeps it; an unpin lets it go, loaded still. */
    @Test void pinKeepsTheModelAndUnpinLetsItGo() {
        ModelInfo pinned = fornax.pin(CHAT);
        assertEquals(ModelInfo.State.LOADED, pinned.state());
        assertTrue(pinned.pinned());
        assertTrue(listed().get(CHAT).pinned());
        assertEquals(pinned, fornax.pin(CHAT), "pinning a pinned model does nothing");
        ModelInfo unpinned = fornax.unpin(CHAT);
        assertEquals(ModelInfo.State.LOADED, unpinned.state(), "still loaded");
        assertFalse(unpinned.pinned());
        assertEquals(pinned.residentBytes(), unpinned.residentBytes());
        assertFalse(listed().get(CHAT).pinned());
        assertEquals(List.of("CHAT:" + CHAT), fake.loaded, "loaded once");
    }

    /** Unloading a pinned model is allowed: it unpins it, without asking. */
    @Test void unloadingAPinnedModelUnpinsIt() {
        fornax.pin(CHAT);
        ModelInfo m = fornax.unload(CHAT);
        assertEquals(ModelInfo.State.NOT_LOADED, m.state());
        assertFalse(m.pinned());
        assertFalse(listed().get(CHAT).pinned());
        assertEquals(ModelInfo.State.LOADED, fornax.load(CHAT).state(), "loads again, unpinned");
        assertFalse(listed().get(CHAT).pinned());
    }

    /**
     * A model not on disk is unknown, whatever is asked, as nothing is downloaded: a catalogue model not downloaded,
     * and a reference (its slash and colon through the server's path). Nothing is loaded for it.
     */
    @Test void aModelNotOnDiskIsUnknown() {
        for (String missing : List.of("qwen3-4b", "someone/Missing-GGUF:Q4_K_M")) {
            assertThrows(UnknownModelException.class, () -> fornax.load(missing), missing);
            assertThrows(UnknownModelException.class, () -> fornax.pin(missing), missing);
            assertThrows(UnknownModelException.class, () -> fornax.unload(missing), missing);
            assertThrows(UnknownModelException.class, () -> fornax.unpin(missing), missing);
        }
        assertEquals(List.of(), fake.loaded);
    }

    /**
     * An image set that needs a picture to edit loads and pins as an image model, listed with IMAGE_EDIT alone: an
     * {@link ImageEditor}, which a server's /v1/images/edits runs.
     */
    @Test void anEditModelLoadsAndPins() {
        ModelInfo loaded = fornax.load(EDIT);
        assertEquals(ModelInfo.State.LOADED, loaded.state());
        assertEquals(Set.of(Capability.IMAGE_EDIT), loaded.capabilities());
        assertTrue(fornax.pin(EDIT).pinned());
        assertEquals(loaded.capabilities(), listed().get(EDIT).capabilities());
        assertTrue(listed().get(EDIT).pinned());
        assertEquals(List.of("IMAGE:" + EDIT), fake.loaded, "loaded once, as an image model");
    }

    /**
     * A model its provider won't load (an architecture the engine doesn't run: an {@link IllegalArgumentException}) is
     * refused, with the provider's words, as the lookup's refusal is; nothing is left loaded or pinned for it.
     */
    @Test void aModelItsProviderWontLoadIsRefused() {
        fornax.models();   // the provider made, in-process on first use
        String said = CHAT + ": unsupported architecture qwen3vl";
        fake.loadFailure = new IllegalArgumentException(said);
        assertEquals(said, assertThrows(ModelRefusedException.class, () -> fornax.load(CHAT)).getMessage());
        assertEquals(said, assertThrows(ModelRefusedException.class, () -> fornax.pin(CHAT)).getMessage());
        assertEquals(new ModelInfo(CHAT, listed().get(CHAT).capabilities(), ModelInfo.State.NOT_LOADED, 0, size(CHAT),
                disk(CHAT), false, null, WINDOW, WINDOW, "chat"), listed().get(CHAT));
        assertEquals(List.of(), fake.loaded);
    }

    /** A model by an odd path ({@link #odd}) comes through as it is: on a server, its id encoded whole and decoded. */
    @Test void aModelByAnOddPathComesThroughAsItIs() {
        String id = odd().toString();
        ModelInfo pinned = fornax.pin(id);
        assertEquals(id, pinned.id());
        assertTrue(pinned.pinned());
        assertEquals(size(id), pinned.sizeBytes(), "sized by its file too");
        assertEquals(disk(id), pinned.diskBytes());
        assertEquals(pinned, listed().get(id));
        assertFalse(fornax.unpin(id).pinned());
        assertEquals(ModelInfo.State.NOT_LOADED, fornax.unload(id).state());
        assertEquals(List.of("CHAT:" + id), fake.loaded);
    }

    /**
     * Whether a chat model calls tools is listed the same in-process and on a server (fornax4j#540), from one place
     * ({@link LocalModels#traits}): a catalogue model's {@code TOOLS} as the catalogue declares it, its template unread,
     * as the website's Tools segment shows it; any other GGUF's (one by path, listed in-process once loaded) as its
     * template says, read again on each listing.
     */
    @Test void whetherAChatModelCallsToolsIsListedTheSameWhereverItRuns() {
        String id = odd().toString();
        assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.THINKING), listed().get(CHAT).capabilities(),
                "as the catalogue declares it");
        assertEquals(Set.of(Capability.CHAT), fornax.load(id).capabilities(), "a template that says nothing: chat alone");
        assertEquals(Set.of(Capability.CHAT), listed().get(id).capabilities());
        fake.template = gguf -> Set.of(Capability.TOOLS, Capability.GENERIC_TOOLS);
        assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.GENERIC_TOOLS), listed().get(id).capabilities(),
                "its template's");
        assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.THINKING), listed().get(CHAT).capabilities(),
                "still the catalogue's");
        assertEquals(Set.of(Capability.SPEECH), listed().get(SPEECH).capabilities(), "no template to read");
    }

    /** A reranker (a GGUF whose header's pooling is rank) loads and pins as its own use, listed with {@code RERANK} alone. */
    @Test void aRerankerLoadsAndPinsAsItsOwnUse() {
        String id = reranker().toString();
        ModelInfo pinned = fornax.pin(id);
        assertEquals(new ModelInfo(id, Set.of(Capability.RERANK), ModelInfo.State.LOADED, size(id), size(id), disk(id), true,
                null, -1, -1, "rerank", null, List.of(), ModelInfo.GPU), pinned);
        assertTrue(pinned.residentBytes() >= 300 * MB, pinned.toString());
        assertEquals(pinned, listed().get(id));
        assertEquals(ModelInfo.State.NOT_LOADED, fornax.unload(id).state());
        assertEquals(ModelInfo.State.LOADED, fornax.load(id).state());
        assertEquals(List.of("RERANK:" + id, "RERANK:" + id), fake.loaded);
    }

    /**
     * A model is titled by its GGUF's own name ({@code general.name}) in the listing and in each model route's answer
     * alike, on both sides; one whose file names it not, or that isn't a GGUF set's language model, by its id.
     */
    @Test void aModelIsTitledByItsFilesOwnNameWhereverItIsAnswered() throws Exception {
        String id = reranker().toString();
        Files.write(reranker(), org.fornax4j.hub.GgufHeaderTest.gguf("general.architecture", "qwen3",
                "qwen3.pooling_type", 4L, "general.name", " My Scorer "));
        assertEquals("My Scorer", fornax.pin(id).title(), "pin");
        assertEquals("My Scorer", listed().get(id).title(), "listed");
        assertEquals("My Scorer", fornax.unpin(id).title(), "unpin");
        assertEquals("My Scorer", fornax.unload(id).title(), "unload");
        assertEquals("My Scorer", fornax.load(id).title(), "load");
        assertEquals(CHAT, fornax.load(CHAT).title(), "no name in its file");
        assertEquals(CHAT, listed().get(CHAT).title());
        assertEquals(IMAGE, listed().get(IMAGE).title(), "an image set: its id");
    }

    /** A stems model (a GGUF whose header has {@code stems.model}) loads and pins as its own use, listed with {@code STEMS} alone. */
    @Test void aStemsModelLoadsAndPinsAsItsOwnUse() {
        String id = separator().toString();
        ModelInfo pinned = fornax.pin(id);
        assertEquals(new ModelInfo(id, Set.of(Capability.STEMS), ModelInfo.State.LOADED, size(id), size(id), disk(id), true,
                null, -1, -1, "stems", null, List.of(), ModelInfo.GPU), pinned);
        assertEquals(pinned, listed().get(id));
        assertEquals(ModelInfo.State.NOT_LOADED, fornax.unload(id).state());
        assertEquals(ModelInfo.State.LOADED, fornax.load(id).state());
        assertEquals(List.of("STEMS:" + id, "STEMS:" + id), fake.loaded);
    }

    /**
     * Each model is listed with its kind, as a server's {@code GET /v1/models} says it: by its catalogue set, or by its
     * use for a reranker or a file of no set; loaded or not (a reranker's or stems file, listed in-process once loaded).
     */
    @Test void eachModelIsListedWithItsKind() {
        var kinds = Map.of(CHAT, "chat", IMAGE, "image", SPEECH, "speech", TRANSCRIPTION, "transcription", SONG, "song",
                ASR, "transcription", ASR_LARGE, "transcription");
        var listed = listed();
        kinds.forEach((id, kind) -> assertEquals(kind, listed.get(id) == null ? null : listed.get(id).kind(), id));
        assertEquals("chat", fornax.load(CHAT).kind(), "loaded too");
        assertEquals("rerank", fornax.load(reranker().toString()).kind());
        assertEquals("stems", fornax.load(separator().toString()).kind());
    }

    /**
     * A vision set and YuE2's song set are listed with their kinds and capabilities as the catalogue and the engines'
     * wiring give them, on both sides alike: qwen3-vl-4b a vision model, its chat taking images (and tools, as the
     * catalogue declares), loaded for chat; YuE2 a song set, loaded for songs as ACE-Step's are. Loaded, each is listed
     * as the load answers it, with the same kind and capabilities.
     */
    @Test void aVisionSetAndYue2AreListedWithTheirKindsAndCapabilities() throws Exception {
        String vision = "qwen3-vl-4b", yue2 = "yue2";
        onDisk(vision);
        onDisk(yue2);
        var expected = Map.of(vision, Map.entry("vision", Set.of(Capability.CHAT, Capability.VISION, Capability.TOOLS)),
                yue2, Map.entry("song", Set.of(Capability.SONG)));
        var listed = listed();
        expected.forEach((id, kind) -> {
            assertNotNull(listed.get(id), id + " listed");
            assertEquals(kind.getKey(), listed.get(id).kind(), id);
            assertEquals(kind.getValue(), listed.get(id).capabilities(), id);
        });
        for (String id : List.of(vision, yue2)) {
            ModelInfo loaded = fornax.load(id);
            assertEquals(expected.get(id).getKey(), loaded.kind(), id + " loaded");
            assertEquals(expected.get(id).getValue(), loaded.capabilities(), id + " loaded");
            assertEquals(loaded, listed().get(id));
        }
        assertEquals(List.of("CHAT:" + vision, "SONG:" + yue2), fake.loaded);
    }

    /** A song set loads and pins as its own use, listed with {@code SONG} alone. */
    @Test void aSongSetLoadsAndPinsAsItsOwnUse() {
        ModelInfo pinned = fornax.pin(SONG);
        assertEquals(new ModelInfo(SONG, Set.of(Capability.SONG), ModelInfo.State.LOADED, size(SONG), size(SONG), disk(SONG), true,
                null, -1, -1, "song", null, List.of(), ModelInfo.GPU), pinned);
        assertEquals(pinned, listed().get(SONG));
        assertEquals(ModelInfo.State.NOT_LOADED, fornax.unload(SONG).state());
        assertEquals(ModelInfo.State.LOADED, fornax.load(SONG).state());
        assertEquals(List.of("SONG:" + SONG, "SONG:" + SONG), fake.loaded);
    }

    /**
     * Both Qwen3-ASR sets are listed as transcription models, with the transcription trait alone, sized as any model is
     * (their GGUF and mmproj, and what their provider counts besides), and load and pin as their own use (#553).
     */
    @Test void qwen3AsrIsListedAsATranscriptionModelAndLoads() {
        var listed = listed();
        for (String id : List.of(ASR, ASR_LARGE))
            assertEquals(new ModelInfo(id, Set.of(Capability.TRANSCRIPTION), ModelInfo.State.NOT_LOADED, 0, size(id), disk(id),
                    false, null, -1, -1, "transcription"), listed.get(id), id);
        ModelInfo pinned = fornax.pin(ASR);
        assertEquals(new ModelInfo(ASR, Set.of(Capability.TRANSCRIPTION), ModelInfo.State.LOADED, size(ASR), size(ASR),
                disk(ASR), true, null, -1, -1, "transcription", null, List.of(), ModelInfo.GPU), pinned);
        assertEquals(pinned, listed().get(ASR));
        assertEquals(List.of("TRANSCRIPTION:" + ASR), fake.loaded);
    }

    /**
     * Whether a transcription model times its words is listed the same in-process and on a server (#582), from one
     * place ({@link LocalModels#traits}): a Whisper set has {@code WORD_TIMES}, before a load and after, and Qwen3-ASR's
     * sets, which give text alone, haven't; so {@code models(WORD_TIMES)} finds Whisper's alone.
     */
    @Test void whetherATranscriptionModelTimesItsWordsIsListedTheSameWhereverItRuns() {
        var timed = Set.of(Capability.TRANSCRIPTION, Capability.WORD_TIMES, Capability.LANGUAGE);
        assertEquals(timed, listed().get(TRANSCRIPTION).capabilities(), "a Whisper set, before a load");
        for (String id : List.of(ASR, ASR_LARGE))
            assertEquals(Set.of(Capability.TRANSCRIPTION), listed().get(id).capabilities(), id);
        assertEquals(timed, fornax.load(TRANSCRIPTION).capabilities(), "loaded");
        assertEquals(timed, listed().get(TRANSCRIPTION).capabilities());
        assertEquals(List.of(TRANSCRIPTION), fornax.models(Capability.WORD_TIMES).stream().map(ModelInfo::id).toList());
    }

    /**
     * Whether a transcription model takes a language is listed the same in-process and on a server (#691), so a caller
     * can leave one out before the call: a Whisper set has {@code LANGUAGE}, and Qwen3-ASR's sets, which detect it
     * themselves and refuse any, haven't; so {@code models(LANGUAGE)} finds Whisper's alone of these.
     */
    @Test void whetherATranscriptionModelTakesALanguageIsListedTheSameWhereverItRuns() {
        assertTrue(listed().get(TRANSCRIPTION).capabilities().contains(Capability.LANGUAGE), "a Whisper set");
        for (String id : List.of(ASR, ASR_LARGE))
            assertFalse(listed().get(id).capabilities().contains(Capability.LANGUAGE), id);
        assertEquals(List.of(TRANSCRIPTION), fornax.models(Capability.LANGUAGE).stream().map(ModelInfo::id).toList());
    }

    // ---- calls ----

    /**
     * A Qwen3-ASR set transcribes through fornax-api's {@code Transcriber} as text alone, with no language: in-process
     * its provider's handle is called, and on a server its route calls the same handle and answers verbose_json without
     * one (#553).
     */
    @Test void qwen3AsrTranscribesAsTextAlone() {
        var t = fornax.transcriber(ASR).transcribe(new float[16000], 16000);
        assertEquals("Hi.", t.text());
        assertNull(t.language());
        assertEquals(List.of(), t.words(), "no times: no words, rather than an error");
        assertEquals(List.of(ASR + "|16000|16000|null"), fake.heard);
        assertEquals(List.of("TRANSCRIPTION:" + ASR), fake.loaded);
    }

    /**
     * LFM3-Audio's set takes a language through fornax-api's {@code Transcriber} (#608): in-process its handle is given
     * it, and on a server its route passes the same one to the same handle; the transcript is text alone, with no
     * language, as the model doesn't say what it heard.
     */
    @Test void lfm3AudioTakesALanguage() throws Exception {
        onDisk("lfm3-audio-asr");
        var t = fornax.transcriber("lfm3-audio-asr").transcribe(new float[16000], 16000, "de");
        assertEquals("Hi.", t.text());
        assertNull(t.language());
        assertEquals(List.of(), t.words());
        assertEquals(List.of("lfm3-audio-asr|16000|16000|de"), fake.heard);
    }

    /**
     * A Whisper model's transcription carries each word with its start and end, the same in-process as from a server
     * (#579): in-process its provider's transcript is put into fornax-api's terms, and on a server its route sends the
     * same words in verbose_json, which the client reads back, the word without the space whisper puts before it and
     * the times and probability as they were.
     */
    @Test void whisperTranscribesWithItsWordsTimed() {
        var t = fornax.transcriber(TRANSCRIPTION).transcribe(new float[16000], 16000, "en");
        assertEquals(new Transcription("Hi.", "en", List.of(new Transcription.Word("Hi.", 0.1, 0.7, (double) 0.9f))), t);
        assertEquals(List.of("TRANSCRIPTION:" + TRANSCRIPTION), fake.loaded);
    }

    /**
     * transcribeAsync tells the seconds of audio heard and gives the transcription, the same in-process as from a
     * server, which streams it: Whisper's words and all, and Qwen3-ASR's text alone.
     */
    @Test void transcribeAsyncTellsItsProgress() throws Exception {
        for (String model : List.of(TRANSCRIPTION, ASR)) {
            List<org.fornax4j.api.Progress> told = new java.util.concurrent.CopyOnWriteArrayList<>();
            var t = fornax.transcriber(model).transcribeAsync(new float[32000], 16000, null, told::add)
                    .get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(model.equals(ASR) ? new Transcription("Hi.", null)
                    : new Transcription("Hi.", null, List.of(new Transcription.Word("Hi.", 0.1, 0.7, (double) 0.9f))), t);
            assertEquals(List.of(1.0, 2.0), told.stream().filter(p -> p.progress() > 0)
                    .map(org.fornax4j.api.Progress::progress).toList(), model + ": " + told);
            assertEquals("2 s of 2 s", told.getLast().message());
        }
    }

    /**
     * A reranker scores each document, best first, with the tokens it read: the fake scores a document its index over
     * 10, and counts the query's and the document's length and 5 for each pair.
     */
    @Test void aRerankerScoresEachDocumentBestFirst() {
        Ranking r = fornax.reranker(reranker().toString()).rerank("q", List.of("a", "bb", "ccc"));
        assertEquals(List.of(new Ranking.Score(2, 0.2f), new Ranking.Score(1, 0.1f), new Ranking.Score(0, 0f)), r.scores());
        assertEquals((1 + 1 + 5) + (1 + 2 + 5) + (1 + 3 + 5), r.tokens());
        assertThrows(IllegalArgumentException.class, () -> fornax.reranker(reranker().toString()).rerank(" ", List.of("a")),
                "a blank query, refused before anything is sent or loaded");
        assertEquals(List.of("RERANK:" + reranker()), fake.loaded);
    }

    /**
     * An edit model edits the images it is given, at the first image's size where the request names none: the fake
     * makes the n images asked for, each a 1x1 PNG, and says what it was given.
     */
    @Test void anEditModelEditsTheImagesItIsGiven() throws Exception {
        Image picture = Image.of(FornaxServerTest.picture("png", 64, 48));
        List<Image> images = fornax.imageEditor(EDIT).edit(ImageEditRequest.of("make it blue", List.of(picture)).withN(2));
        assertEquals(2, images.size());
        for (Image i : images) {
            assertArrayEquals(Fake.PNG, i.png());
            assertEquals(1, i.width());
        }
        assertEquals(List.of(EDIT + "|1|64x48"), fake.edited);
        assertThrows(UnsupportedCapabilityException.class, () -> fornax.imageEditor(SPEECH));
        assertEquals(List.of("IMAGE:" + EDIT), fake.loaded);
    }

    /**
     * The listing and a song's refusal agree (#557): a song set's language model has no context a client sizes or can
     * count against (the engine's own, shared by the prompt and lyrics with what the LM writes and the song's own
     * tokens), so a song set is listed with neither {@code contextLength} nor {@code maxContextLength}, loaded or not,
     * and takes no size; and a request its LM can't hold is a ContextFullException whose message names the limit
     * itself, the provider's words as they are, in-process and from a server (its 400 context_length_exceeded) alike.
     */
    @Test void aSongSetListsNoContextAndItsRefusalNamesTheLimit() throws Exception {
        onDisk("ace-step");
        onDisk("yue2");
        List<String> songs = List.of(SONG, "ace-step", "yue2");
        for (String id : songs) {
            ModelInfo m = listed().get(id);
            assertEquals(-1, m.contextLength(), id);
            assertEquals(-1, m.maxContextLength(), id);
            assertEquals(ContextLengthException.Reason.CONTEXT_LENGTH_UNSUPPORTED,
                    assertThrows(ContextLengthException.class, () -> fornax.load(id, 8192), id).reason(), id);
        }
        String said = "the song fills the language model's context: ACE-Step's lyric LM has a context of 8192 tokens, "
                + "shared by the prompt and lyrics, the plan it writes and the song's audio codes, up to 5 a second and 100 "
                + "more (250 for 30 seconds): shorten the lyrics or the prompt, or ask for a shorter song";
        fake.failure = new org.fornax4j.ContextFullException(said);
        for (String id : List.of("ace-step", "yue2")) {
            var full = assertThrows(org.fornax4j.api.ContextFullException.class,
                    () -> fornax.songMaker(id).song(SongRequest.of("folk").withLyrics("[verse]\nrain").withSeconds(30)), id);
            assertEquals(said, full.getMessage(), id);
        }
        for (String id : songs) {
            ModelInfo m = fornax.load(id);
            assertEquals(-1, m.contextLength(), id + " loaded");
            assertEquals(-1, m.maxContextLength(), id + " loaded");
            assertEquals(m, listed().get(id), id);
        }
    }

    /**
     * A video set on disk is listed with {@code VIDEO} alone, as a video model, and never as a chat model; it loads and
     * pins as its own use, sized as any model is (#554).
     */
    @Test void aVideoSetIsListedAndLoadsAsItsOwnUse() throws Exception {
        onDisk(VIDEO);
        var listed = fornax.models(Capability.VIDEO);
        assertEquals(List.of(VIDEO), listed.stream().map(ModelInfo::id).toList());
        assertEquals(Set.of(Capability.VIDEO), listed.getFirst().capabilities());
        assertEquals("video", listed.getFirst().kind());
        assertTrue(fornax.models(Capability.CHAT).stream().noneMatch(m -> m.id().equals(VIDEO)));
        ModelInfo pinned = fornax.pin(VIDEO);
        assertEquals(new ModelInfo(VIDEO, Set.of(Capability.VIDEO), ModelInfo.State.LOADED, size(VIDEO), size(VIDEO),
                disk(VIDEO), true, null, -1, -1, "video", null, List.of(), ModelInfo.GPU), pinned);
        assertEquals(List.of("VIDEO:" + VIDEO), fake.loaded);
    }

    /**
     * A clip made through the side's stand-in engine (#554): its caller told how far it has got, sampling among it (the
     * engine waits at its first step until the caller has heard it, as a server's client hears it only when it next
     * polls), and the clip the set's recipe makes, the distilled set's twice the draft, with the seed asked for, as its
     * mp4. On a server, a job polled until it is done, its mp4 fetched then. The request reaches the engine as asked,
     * and a clip waited for comes back alike.
     */
    @Test void aVideoSetMakesTheClipAskedFor() throws Exception {
        onDisk(VIDEO);
        fornax.models();   // the side's provider made, to hold its engine
        var heard = new CountDownLatch(1);
        fake.videoHold = heard;
        List<VideoProgress> told = new CopyOnWriteArrayList<>();
        VideoRequest asked = VideoRequest.of("a kiln at dusk").withSeed(7).withFrames(9);
        Video clip = fornax.videoMaker(VIDEO).videoAsync(asked, p -> {
            told.add(p);
            if (p.phase() == VideoProgress.Phase.GENERATING) heard.countDown();
        }).get(30, TimeUnit.SECONDS);
        assertEquals(List.of(1344, 896, 9, 24), List.of(clip.width(), clip.height(), clip.frames(), clip.fps()));
        assertEquals(7, clip.seed());
        assertTrue(clip.audio());
        assertEquals(9 / 24.0, clip.seconds(), 1e-9);
        assertArrayEquals(Fake.mp4(7), clip.mp4());
        assertTrue(told.stream().anyMatch(p -> p.phase() == VideoProgress.Phase.GENERATING && p.stages() == 2
                && p.step() >= 1), told.toString());
        assertEquals(List.of(asked), fake.filmed);

        fake.videoHold = null;
        Video quiet = fornax.videoMaker(VIDEO).video(VideoRequest.of("a kiln").withSeed(8).withFrames(9).withAudio(false));
        assertFalse(quiet.audio());
        assertArrayEquals(Fake.mp4(8), quiet.mp4());
        assertEquals(List.of("VIDEO:" + VIDEO), fake.loaded, "loaded once");
    }

    /**
     * Cancelling a clip stops its engine between steps, on both sides: in-process the run, on a server by deleting its
     * job, which stops the server's work rather than leaving it to run on for no one (#554).
     */
    @Test void cancellingAClipStopsItsEngine() throws Exception {
        onDisk(VIDEO);
        fornax.models();
        fake.videoHold = new CountDownLatch(1);   // held until stopped
        var sampling = new CountDownLatch(1);
        var clip = fornax.videoMaker(VIDEO).videoAsync(VideoRequest.of("a kiln").withFrames(9), p -> {
            if (p.phase() == VideoProgress.Phase.GENERATING) sampling.countDown();
        });
        assertTrue(sampling.await(30, TimeUnit.SECONDS), "it samples");
        assertTrue(clip.cancel(true));
        assertTrue(fake.videoStopped.await(30, TimeUnit.SECONDS), "the engine stopped");
        assertThrows(CancellationException.class, clip::join);
    }

    /**
     * A clip the engine refuses part-way fails as the refusal, with its words, on both sides: a server's job fails, and
     * its client throws what the job's error stands for.
     */
    @Test void aClipTheEngineRefusesFailsAsTheRefusal() throws Exception {
        onDisk(VIDEO);
        fornax.models();
        fake.videoFailure = new IllegalArgumentException("the first frame doesn't decode");
        var e = assertThrows(ExecutionException.class, () -> fornax.videoMaker(VIDEO)
                .videoAsync(VideoRequest.of("a kiln").withFrames(9), p -> {}).get(30, TimeUnit.SECONDS));
        assertInstanceOf(IllegalArgumentException.class, e.getCause());
        assertEquals("the first frame doesn't decode", e.getCause().getMessage());
    }

    /**
     * A song set makes the song asked for, handed back with its seed through the WAV a server sends: the fake's is a
     * second of silence at 48 kHz but its first sample, the seed in hundredths.
     */
    @Test void aSongSetMakesTheSongAskedFor() {
        Song song = fornax.songMaker(SONG).song(SongRequest.of("lo-fi").withSeed(7).withSeconds(1));
        assertEquals(7, song.seed());
        assertEquals(48000, song.track().sampleRate());
        assertEquals(48000, song.track().left().length);
        assertEquals(Wav.sample16(Wav.pcm16(0.07f)), song.track().left()[0], "on the 16-bit grid, both sides alike");
        assertEquals(song.track().left()[0], song.track().right()[0]);
        assertThrows(IllegalArgumentException.class, () -> fornax.songMaker(SONG).song(SongRequest.of("x").withSeconds(601)),
                "past 10 minutes, refused before anything is sent or loaded");
        assertEquals(List.of("SONG:" + SONG), fake.loaded);
    }

    /**
     * What an edit and a song ask for beside their defaults reaches the engine as it was asked, whichever side runs it:
     * a client's form fields and JSON as a server reads them, and in-process as the provider makes them.
     */
    @Test void anEditAndASongReachTheEngineAsAsked() throws Exception {
        Image picture = Image.of(FornaxServerTest.picture("png", 64, 48));
        fornax.imageEditor(EDIT).edit(ImageEditRequest.of("make it blue", List.of(picture))
                .withSize(128, 64).withN(2).withSteps(3).withCfgScale(1.5).withSeed(9));
        assertEquals(List.of(new ImageRequest("make it blue", 128, 64, 2, 3, 1.5, 9L)), fake.editRequests);
        fornax.songMaker(SONG).song(SongRequest.of("lo-fi").withLyrics("[verse]\nrain").withSeconds(2).withSeed(7).withSteps(4));
        assertEquals(List.of(new Songs.Request("lo-fi", "[verse]\nrain", 2, 7, 4)), fake.sung);
    }

    /**
     * A stems model splits a song into its stems, by name in the model's order, each at the song's rate and length: the
     * fake's "a" is the song, "b" silence. The model separates the song as a client's WAV carries it to a server, and
     * each stem comes back through the WAV a server sends: the same samples on both sides, a sample off the 16-bit grid
     * (0.9) included.
     */
    @Test void aStemsModelSplitsASong() {
        Track song = new Track(new float[] {0.5f, -0.25f, 0.9f}, new float[] {0.25f, 0, -0.9f}, 44100);
        Stems stems = fornax.stemSeparator(separator().toString()).separate(song);
        assertEquals(List.of("a", "b"), stems.names());
        Track sent = Track.of(Track.of(song.wav()).wav());   // to the server in a WAV, and back in another
        assertArrayEquals(sent.left(), stems.get("a").left());
        assertArrayEquals(sent.right(), stems.get("a").right());
        assertNotEquals(Track.of(song.wav()).left()[2], sent.left()[2], "a sample that moves a step on each WAV");
        assertArrayEquals(new float[3], stems.get("b").left());
        assertEquals(44100, stems.get("b").sampleRate());
        assertThrows(IllegalArgumentException.class,
                () -> fornax.stemSeparator(separator().toString()).separate(new Track(new float[0], new float[0], 44100)),
                "no samples, refused before anything is sent or loaded");
        assertThrows(IllegalArgumentException.class,
                () -> fornax.stemSeparator(separator().toString()).separate(new Track(new float[1], new float[1], 4000)),
                "a rate a server's form refuses, refused before anything is sent or loaded");
        assertEquals(List.of("STEMS:" + separator()), fake.loaded);
    }

    /**
     * A detection set finds what the labels name, in the image's pixels, best first: the fake's one box of the whole
     * image for each label, a tenth less for each after the first. Its scores and boxes come back as they were found,
     * through a server's JSON as in-process; a request refused (a blank label, a WebP, a threshold of 0) is refused
     * before anything is sent or loaded, in the same words on both sides, and so is one with no labels, which Grounding
     * DINO can't use. Loaded, it is listed as kind {@code detection}.
     */
    @Test void aDetectionSetFindsWhatTheLabelsName() throws Exception {
        onDisk(DETECTION);
        byte[] png = FornaxServerTest.picture("png", 64, 48);
        Detections found = fornax.detector(DETECTION).detect(png, List.of("cup", "swimming pool"));
        assertEquals(new Detections(64, 48, List.of(new Detections.Detection("cup", 0.9f, 0, 0, 64, 48),
                new Detections.Detection("swimming pool", 0.8f, 0, 0, 64, 48))), found);
        assertEquals(List.of(DETECTION + "|cup,swimming pool"), fake.looked);
        var refused = List.of(DetectRequest.of(png, List.of(" ")),
                DetectRequest.of("RIFF....WEBPVP8 ".getBytes(java.nio.charset.StandardCharsets.US_ASCII), List.of("cup")),
                DetectRequest.of(png, List.of("cup")).withThreshold(0));
        for (DetectRequest r : refused) {
            var e = assertThrows(IllegalArgumentException.class, () -> fornax.detector(DETECTION).detect(r));
            assertEquals(assertThrows(IllegalArgumentException.class,
                    () -> org.fornax4j.api.internal.Requests.detect(r)).getMessage(), e.getMessage());
        }
        assertEquals("labels is required by Grounding DINO tiny", assertThrows(IllegalArgumentException.class,
                () -> fornax.detector(DETECTION).detect(png)).getMessage());
        assertEquals(1, fake.looked.size(), "nothing more sent to the model");
        assertEquals(List.of("DETECTION:" + DETECTION), fake.loaded);
        ModelInfo listed = listed().get(DETECTION);
        assertEquals("detection", listed.kind());
        assertEquals(ModelInfo.State.LOADED, listed.state());
        assertEquals(Set.of(Capability.DETECTION), listed.capabilities());
    }

    /**
     * A detection set that names what it finds itself (Florence-2) takes a request with no labels, and answers with its
     * own labels and no score, through a server's JSON as in-process; a cap keeps the first it wrote. Labels, a threshold
     * or an overlap, which it can't use, are refused before it is loaded, in the same words on both sides; Grounding
     * DINO's requests are as they were.
     */
    @Test void aFlorenceSetFindsWithoutLabelsAndScoresNothing() throws Exception {
        onDisk(FLORENCE);
        byte[] png = FornaxServerTest.picture("png", 64, 48);
        for (DetectRequest r : List.of(DetectRequest.of(png, List.of("cup")), DetectRequest.of(png).withThreshold(0.5f),
                DetectRequest.of(png).withNmsIou(0.5f))) {
            var e = assertThrows(IllegalArgumentException.class, () -> fornax.detector(FLORENCE).detect(r));
            assertTrue(e.getMessage().endsWith(" taken by Florence-2 base"), e.getMessage());
        }
        assertEquals(List.of(), fake.loaded, "refused before it loads");
        Detections found = fornax.detector(FLORENCE).detect(png);
        assertEquals(new Detections(64, 48, List.of(new Detections.Detection("car", null, 0, 0, 64, 48),
                new Detections.Detection("person", null, 0, 0, 64, 48))), found);
        assertEquals(List.of(new Detections.Detection("car", null, 0, 0, 64, 48)),
                fornax.detector(FLORENCE).detect(DetectRequest.of(png).withMaxDetections(1)).detections());
        assertEquals(List.of(FLORENCE + "|", FLORENCE + "|"), fake.looked);
        assertEquals(List.of("DETECTION:" + FLORENCE), fake.loaded);
    }

    /**
     * A load makes room as a call's load does (#733): a fourth model unloads the idle one used longest ago. One that
     * can't fit even with the idle ones unloaded, beside a pinned model, going over the budget breaking the machine's
     * floor, is refused naming the model and the models holding the memory, by id, with their bytes, in the message and
     * as figures; nothing is unloaded for it.
     */
    @Test void aLoadMakesRoomAndOneThatCantIsRefusedNamingItsHolders() throws Exception {
        for (String m : List.of(CHAT, IMAGE, SPEECH, TRANSCRIPTION)) fornax.load(m);
        assertEquals(ModelInfo.State.NOT_LOADED, listed().get(CHAT).state(), "the idle one used longest ago went");
        for (String m : List.of(IMAGE, SPEECH, TRANSCRIPTION)) assertEquals(ModelInfo.State.LOADED, listed().get(m).state(), m);

        fornax.pin(IMAGE);
        fornax.unload(TRANSCRIPTION);
        fake.extra = found -> found.id().equals(TRANSCRIPTION) ? 900 * MB : 300 * MB;
        lowOnMemory();
        var e = assertThrows(NoRoomException.class, () -> fornax.load(TRANSCRIPTION));
        assertEquals(1L << 30, e.budgetBytes());
        assertEquals(-1, e.maxContextLength(), "a model that takes no context size");
        assertEquals(TRANSCRIPTION, e.model());
        assertTrue(e.needed() >= 900 * MB, e.needed() + "");
        assertTrue(e.available() < e.needed());
        assertEquals(List.of(IMAGE), e.holders().stream().map(NoRoomException.Holder::id).toList(),
                "the pinned one: the idle one would be unloaded");
        var h = e.holders().getFirst();
        assertEquals(listed().get(IMAGE).residentBytes(), h.bytes(), h.toString());
        assertTrue(h.pinned());
        assertTrue(e.getMessage().contains(IMAGE + " (pinned, "), e.getMessage());
        assertTrue(e.getMessage().startsWith(TRANSCRIPTION + " needs "), e.getMessage());
        assertTrue(e.getMessage().contains("kept for the rest of it"), e.getMessage());
        assertEquals(listed().get(TRANSCRIPTION).sizeBytes(), e.needed(), "what the listing said it would take");
        assertFalse(e.getMessage().contains("IMAGE:"), "named by id, not pool key: " + e.getMessage());
        assertEquals(ModelInfo.State.NOT_LOADED, listed().get(TRANSCRIPTION).state());
        assertEquals(ModelInfo.State.LOADED, listed().get(SPEECH).state(), "nothing unloaded for it");
    }

    /** The machine left 4 GiB and 100 MiB free: going over the budget by more than 100 MiB would break its floor. */
    void lowOnMemory() throws java.io.IOException {
        Files.writeString(dir.resolve("machine/proc/meminfo"), "MemTotal: " + (16L << 20) + " kB\nMemAvailable: "
                + ((4L << 20) + 100 * 1024) + " kB\n");
    }

    /**
     * A refusal's holders are named as the listing names them, a model served by path too (by its whole path), so
     * that a caller can unload or unpin the models it names.
     */
    @Test void aRefusalsHoldersAreNamedAsTheListingNamesThem() throws Exception {
        String odd = odd().toString();
        fornax.pin(odd);
        fake.extra = found -> found.id().equals(SPEECH) ? 900 * MB : 300 * MB;
        lowOnMemory();
        var e = assertThrows(NoRoomException.class, () -> fornax.load(SPEECH));
        assertEquals(Set.of(odd), e.holders().stream().map(NoRoomException.Holder::id).collect(Collectors.toSet()));
        assertEquals(ModelInfo.State.NOT_LOADED, fornax.unload(odd).state(), "unloaded by the name the refusal gave");
    }

    /** A pin past the pin cap is refused naming the pinned models, and leaves the model unpinned. */
    @Test void aPinPastThePinCapNamesThePinnedModels() {
        fornax.pin(CHAT);
        var e = assertThrows(NoRoomException.class, () -> fornax.pin(IMAGE));
        assertEquals(IMAGE, e.model());
        var chat = e.holders().stream().filter(h -> h.id().equals(CHAT)).findFirst().orElseThrow(() -> new AssertionError(e.holders()));
        assertTrue(chat.pinned());
        assertTrue(e.getMessage().contains(CHAT + " (pinned, "), e.getMessage());
        assertFalse(listed().get(IMAGE).pinned());
    }

    /**
     * The listing says each model's state, resident bytes and pin, the same as the actions answer: a pinned model, one
     * loaded, and one only on disk, which holds nothing.
     */
    @Test void theListingSaysEachModelsStateBytesAndPin() {
        ModelInfo chat = fornax.pin(CHAT), image = fornax.load(IMAGE);
        Map<String, ModelInfo> listed = listed();
        assertEquals(chat, listed.get(CHAT));
        assertEquals(image, listed.get(IMAGE));
        assertTrue(chat.pinned());
        assertFalse(image.pinned());
        assertEquals(ModelInfo.State.LOADED, image.state());
        assertTrue(image.residentBytes() >= 300 * MB);
        ModelInfo speech = listed.get(SPEECH);
        assertEquals(new ModelInfo(SPEECH, speech.capabilities(), ModelInfo.State.NOT_LOADED, 0, size(SPEECH), disk(SPEECH),
                false, null, -1, -1, "speech"), speech);
        assertEquals(Set.of(Capability.SPEECH), speech.capabilities());
        assertEquals(Set.of(Capability.IMAGE, Capability.IMAGE_EDIT), image.capabilities(), "flux2-klein edits too");
    }

    /** A voice pack as a speech model's files might say it: some voices with a language and gender, some without. */
    static final List<Voice> PACK = List.of(new Voice("af_heart", "en-US", "female"), new Voice("bm_george", "en-GB", "male"),
            new Voice("Savannah", null, null), new Voice("x_only_language", "en-US", null));

    /**
     * The listing gives a speech model's voices, as its provider reads them from its files without loading it, in their
     * order, with a language or a gender only where the model says it: the same in-process and from a server, through
     * its listing's {@code voices}. None for a model that has none known. A model route's answer gives them as the
     * listing does.
     */
    @Test void theListingSaysASpeechModelsVoices() {
        listed();   // in-process, the providers are made on first use
        fake.voices = f -> f.use() == Capability.SPEECH ? PACK : List.of();
        Map<String, ModelInfo> listed = listed();
        assertEquals(PACK, listed.get(SPEECH).voices());
        assertEquals(ModelInfo.State.NOT_LOADED, listed.get(SPEECH).state(), "known without loading it");
        assertTrue(fake.loaded.isEmpty(), fake.loaded.toString());
        assertEquals(List.of(), listed.get(CHAT).voices());
        assertEquals(List.of(), listed.get(TRANSCRIPTION).voices());
        ModelInfo loaded = fornax.load(SPEECH);
        assertEquals(PACK, loaded.voices());
        assertEquals(loaded, listed().get(SPEECH));
    }

    /** A provider that can't read a model's voices (a damaged file) lists none for it, and the listing goes on. */
    @Test void voicesThatCantBeReadAreNotKnown() {
        listed();   // in-process, the providers are made on first use
        fake.voices = f -> { throw new IllegalStateException("a damaged header"); };
        Map<String, ModelInfo> listed = listed();
        assertEquals(List.of(), listed.get(SPEECH).voices());
        assertEquals(size(SPEECH), listed.get(SPEECH).sizeBytes(), "the rest of it listed");
    }

    /**
     * The listing says what loading each model on disk takes of the budget and its files' bytes, loaded or not: a
     * catalogue set's files all counted (an image model's several), and what the provider counts besides
     * (a language model's KV cache), so that a caller can order models by size and see what won't fit before a load. A
     * loaded model's size is what it holds.
     */
    @Test void theListingSaysEachModelsSizeLoadedOrNot() {
        ModelInfo chat = fornax.load(CHAT);
        Map<String, ModelInfo> listed = listed();
        for (String id : List.of(CHAT, IMAGE, SPEECH, TRANSCRIPTION)) {
            assertEquals(size(id), listed.get(id).sizeBytes(), id);
            assertEquals(disk(id), listed.get(id).diskBytes(), id);
        }
        assertEquals(chat.residentBytes(), listed.get(CHAT).sizeBytes(), "loaded: what it holds");
        assertEquals(chat.sizeBytes(), listed.get(CHAT).sizeBytes(), "the load's answer says it too");
        assertTrue(ModelCatalog.require(IMAGE).parts().size() > 1, "a set of several files");
    }

    /**
     * What a model takes besides its files is its provider's to say, per model: an image or speech model's provider
     * counts nothing besides, a language model's its KV cache, and the listing gives each its own.
     */
    @Test void aModelsSizeIsWhatItsProviderCountsBesidesItsFiles() {
        fornax.models();   // the provider made, in-process on first use
        fake.extra = found -> found.use() == Capability.CHAT ? 300 * MB : 0;
        Map<String, ModelInfo> listed = listed();
        assertEquals(disk(CHAT) + 300 * MB, listed.get(CHAT).sizeBytes());
        for (String id : List.of(IMAGE, SPEECH)) assertEquals(disk(id), listed.get(id).sizeBytes(), id);
        assertEquals(disk(IMAGE), fornax.load(IMAGE).residentBytes(), "as loading it takes");
    }

    /** A model that can't be sized without a load (its provider can't read it) is listed without sizes, not refused. */
    @Test void aModelThatCantBeSizedIsListedWithoutSizes() {
        fornax.models();
        fake.extra = found -> { throw new IllegalStateException("its header can't be read"); };
        ModelInfo chat = listed().get(CHAT);
        assertEquals(-1, chat.sizeBytes());
        assertEquals(-1, chat.diskBytes());
        assertEquals(ModelInfo.State.NOT_LOADED, chat.state());
    }

    // ---- context sizes ----

    /**
     * A load with a context size loads the model with it, its KV cache for that size counted in what it holds, and
     * lists it so, beside the window it was trained for; the same size again, or a load without one, leaves it as it is.
     */
    @Test void aLoadWithAContextSizeLoadsTheModelWithIt() {
        fornax.models();   // the provider made, in-process on first use
        fake.kv = (f, c) -> c.size() * 1000L;   // 1000 bytes a token
        ModelInfo m = fornax.load(CHAT, 4096);
        assertEquals(4096, m.contextLength());
        assertEquals(WINDOW, m.maxContextLength());
        assertEquals(size(CHAT) + 4096 * 1000L, m.residentBytes(), "its KV cache for that size counted");
        assertEquals(m.residentBytes(), m.sizeBytes(), "sized as it was loaded");
        assertEquals(m, listed().get(CHAT));
        assertEquals(m, fornax.load(CHAT, 4096), "the same size: nothing to do");
        assertEquals(m, fornax.load(CHAT), "without a size: as it is");
        assertEquals(List.of("CHAT:" + CHAT + "@4096"), contextsOf(CHAT), "loaded once, with that size");
    }

    /**
     * A model not loaded is listed with the context a load without a size would give it: the settings' (0 here, the
     * model's own window), its KV cache for it counted, as a load without a size counts it on one slot too.
     */
    @Test void aModelNotLoadedIsListedWithTheContextALoadWouldGiveIt() {
        fornax.models();
        fake.kv = (f, c) -> c.size() * 1000L;
        ModelInfo chat = listed().get(CHAT);
        assertEquals(WINDOW, chat.contextLength());
        assertEquals(WINDOW, chat.maxContextLength());
        assertEquals(size(CHAT) + WINDOW * 1000L, chat.sizeBytes());
        assertEquals(chat.sizeBytes(), fornax.load(CHAT).residentBytes(), "what the load takes");
        assertEquals(List.of("CHAT:" + CHAT + "@" + WINDOW), contextsOf(CHAT));
        ModelInfo image = listed().get(IMAGE);
        assertEquals(-1, image.contextLength(), "an image model has no context");
        assertEquals(-1, image.maxContextLength());
    }

    /** A pin with a context size pins the model loaded with it. */
    @Test void aPinWithAContextSizePinsTheModelWithIt() {
        ModelInfo pinned = fornax.pin(CHAT, 2048);
        assertTrue(pinned.pinned());
        assertEquals(2048, pinned.contextLength());
        assertEquals(pinned, listed().get(CHAT));
        assertEquals(List.of("CHAT:" + CHAT + "@2048"), contextsOf(CHAT));
    }

    /**
     * Sizes are taken on both sides, so a client may offer them: in-process always, and from a server whose health says
     * so. Whether a model takes one is the model's own, refused as below.
     */
    @Test void contextSizesAreTaken() {
        assertTrue(fornax.takesContextSizes(CHAT));
        assertTrue(fornax.takesContextSizes(IMAGE));
    }

    /**
     * How long an idle model stays loaded is said on both sides, alike (fornax4j#542): the runtime's idle timeout, in
     * process as from a server's {@code /health}; empty for one that never unloads an idle model.
     */
    @Test void theIdleTimeoutIsSaid() throws Exception {
        assertTrue(fornax.reportsIdleTimeout(CHAT));
        assertEquals(java.util.Optional.empty(), fornax.idleTimeout(CHAT), "these settings never unload an idle model");
        fornax.close();
        closeSide();
        fornax = open(settings(java.time.Duration.ofMinutes(7)), MemoryReader.linux(dir.resolve("machine")));
        assertTrue(fornax.reportsIdleTimeout(IMAGE));
        assertEquals(java.util.Optional.of(java.time.Duration.ofMinutes(7)), fornax.idleTimeout(IMAGE));
    }

    /** A size past the model's trained window is refused, naming the window; nothing is loaded for it. */
    @Test void aSizePastTheWindowIsRefused() {
        var e = assertThrows(ContextLengthException.class, () -> fornax.load(CHAT, WINDOW + 1));
        assertEquals(WINDOW, e.maxContextLength());
        assertEquals(ContextLengthException.Reason.CONTEXT_TOO_LARGE, e.reason());
        assertTrue(e.getMessage().contains(String.valueOf(WINDOW)), e.getMessage());
        assertEquals(WINDOW, assertThrows(ContextLengthException.class, () -> fornax.pin(CHAT, WINDOW + 1)).maxContextLength());
        assertEquals(ModelInfo.State.NOT_LOADED, listed().get(CHAT).state());
        assertEquals(List.of(), fake.loaded);
    }

    /**
     * A size for a model that takes none (an image model; an embedding model's or a reranker's context is the server's,
     * the most a text takes) is refused rather than ignored, its load and its estimate alike; nothing is loaded.
     */
    @Test void aSizeForAModelThatTakesNoneIsRefused() {
        for (String id : List.of(IMAGE, reranker().toString())) {
            var e = assertThrows(ContextLengthException.class, () -> fornax.load(id, 4096), id);
            assertEquals(-1, e.maxContextLength());
            assertEquals(ContextLengthException.Reason.CONTEXT_LENGTH_UNSUPPORTED, e.reason(), id);
            assertEquals(ContextLengthException.Reason.CONTEXT_LENGTH_UNSUPPORTED,
                    assertThrows(ContextLengthException.class, () -> fornax.pin(id, 4096), id).reason(), id);
            assertEquals(ContextLengthException.Reason.CONTEXT_LENGTH_UNSUPPORTED,
                    assertThrows(ContextLengthException.class, () -> fornax.estimate(id, 4096), id).reason(), id);
        }
        assertEquals(List.of(), fake.loaded);
    }

    /**
     * A size other than the one a model is loaded with is refused, naming the one it has, and the model is kept as it
     * is, unpinned: other callers' calls on it go on. Once unloaded, it loads with the new size.
     */
    @Test void anotherSizeForALoadedModelIsRefusedAndTheModelKept() {
        fornax.load(CHAT, 4096);
        var e = assertThrows(ContextMismatchException.class, () -> fornax.load(CHAT, 8192));
        assertEquals(4096, e.contextLength());
        assertEquals(CHAT, e.model());
        assertThrows(ContextMismatchException.class, () -> fornax.pin(CHAT, 8192));
        ModelInfo chat = listed().get(CHAT);
        assertEquals(ModelInfo.State.LOADED, chat.state());
        assertEquals(4096, chat.contextLength());
        assertFalse(chat.pinned(), "the pin refused too");
        assertTrue(fornax.pin(CHAT).pinned(), "a pin without a size pins it as it is");
        fornax.unload(CHAT);
        assertEquals(8192, fornax.load(CHAT, 8192).contextLength(), "unloaded first, it loads with the new size");
        assertEquals(List.of("CHAT:" + CHAT + "@4096", "CHAT:" + CHAT + "@8192"), contextsOf(CHAT));
    }

    /**
     * Of two loads or pins under way at once asking for different sizes, the second is refused as it would be once the
     * first had loaded, and the model is loaded once, with the first's size: here the first is held inside its load,
     * the pool holding the size it loads with. A third with the first's size joins it.
     */
    @Test void aSecondSizeWhileTheFirstIsLoadingIsRefused() throws Exception {
        fornax.models();
        var inPool = new java.util.concurrent.CountDownLatch(1);
        var go = new java.util.concurrent.CountDownLatch(1);
        logging = s -> {
            if (!s.startsWith("loading " + CHAT)) return;
            inPool.countDown();
            try { go.await(10, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        };
        var first = java.util.concurrent.CompletableFuture.supplyAsync(() -> fornax.load(CHAT, 4096));
        java.util.concurrent.CompletableFuture<ModelInfo> same;
        try {
            assertTrue(inPool.await(10, java.util.concurrent.TimeUnit.SECONDS), "the first is loading");
            logging = s -> {};
            var e = assertThrows(ContextMismatchException.class, () -> fornax.load(CHAT, 8192));
            assertEquals(4096, e.contextLength(), "the size the first loads with");
            assertEquals(4096, assertThrows(ContextMismatchException.class, () -> fornax.pin(CHAT, 8192)).contextLength());
            same = java.util.concurrent.CompletableFuture.supplyAsync(() -> fornax.load(CHAT, 4096));
        } finally { go.countDown(); }
        assertEquals(4096, first.get(10, java.util.concurrent.TimeUnit.SECONDS).contextLength());
        assertEquals(4096, same.get(10, java.util.concurrent.TimeUnit.SECONDS).contextLength());
        assertEquals(List.of("CHAT:" + CHAT + "@4096"), contextsOf(CHAT), "loaded once, with the first's size");
        assertFalse(listed().get(CHAT).pinned(), "the pin refused");
        fornax.unload(CHAT);
        assertEquals(8192, fornax.load(CHAT, 8192).contextLength(), "unloaded, any size");
    }

    /**
     * A model loaded with the default and then loaded with that same size asked for holds what it is listed as taking:
     * its KV cache was counted from its first load, as it depends on the size alone.
     */
    @Test void aSameSizeLoadOfAModelLoadedWithTheDefaultListsWhatItHolds() {
        fornax.models();
        fake.kv = (f, c) -> c.size() * 1000L;
        ModelInfo loaded = fornax.load(CHAT);
        assertEquals(size(CHAT) + WINDOW * 1000L, loaded.residentBytes(), "the default's KV cache counted");
        ModelInfo sized = fornax.load(CHAT, WINDOW);
        assertEquals(sized.residentBytes(), sized.sizeBytes(), "listed as what it holds");
        assertEquals(loaded, sized, "nothing changed");
        assertEquals(List.of("CHAT:" + CHAT + "@" + WINDOW), contextsOf(CHAT), "loaded once");
    }

    /**
     * A load without a size under way is one a load with another size would otherwise join, and be answered with a
     * model it didn't ask for: it is refused as it would be once the first had loaded, and the model loaded once, with
     * the first's size.
     */
    @Test void aSizeWhileALoadWithoutOneIsUnderWayIsRefused() throws Exception {
        fornax.models();
        var inPool = new java.util.concurrent.CountDownLatch(1);
        var go = new java.util.concurrent.CountDownLatch(1);
        logging = s -> {
            if (!s.startsWith("loading " + CHAT)) return;
            inPool.countDown();
            try { go.await(10, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        };
        var first = java.util.concurrent.CompletableFuture.supplyAsync(() -> fornax.load(CHAT));
        java.util.concurrent.CompletableFuture<ModelInfo> sized;
        try {
            assertTrue(inPool.await(10, java.util.concurrent.TimeUnit.SECONDS), "the first is loading");
            logging = s -> {};
            sized = java.util.concurrent.CompletableFuture.supplyAsync(() -> fornax.load(CHAT, 4096));
            Thread.sleep(200);   // for it to reach the pool, if nothing refuses it first
        } finally { go.countDown(); }
        assertEquals(WINDOW, first.get(10, java.util.concurrent.TimeUnit.SECONDS).contextLength());
        var e = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> sized.get(10, java.util.concurrent.TimeUnit.SECONDS));
        assertTrue(e.getCause() instanceof ContextMismatchException, String.valueOf(e.getCause()));
        assertEquals(WINDOW, ((ContextMismatchException) e.getCause()).contextLength());
        assertEquals(List.of("CHAT:" + CHAT + "@" + WINDOW), contextsOf(CHAT), "loaded once, with the first's size");
    }

    /** A size whose KV cache doesn't fit in the budget is refused for want of memory, as any load that doesn't fit is. */
    @Test void aSizeThatDoesntFitIsRefusedForWantOfMemory() {
        fornax.models();
        fake.kv = (f, c) -> c.size() * 100_000L;   // 100 kB a token: the window's 3.1 GB, past the 1 GB budget
        var e = assertThrows(NoRoomException.class, () -> fornax.load(CHAT, WINDOW));
        assertEquals(CHAT, e.model());
        assertEquals(size(CHAT) + WINDOW * 100_000L, e.needed());
        assertEquals(1L << 30, e.budgetBytes(), "the budget it was refused within");
        assertEquals(WINDOW, e.maxContextLength(), "the window, to weigh a smaller size against");
        var pin = assertThrows(NoRoomException.class, () -> fornax.pin(CHAT, WINDOW));
        assertEquals(WINDOW, pin.maxContextLength());
        assertEquals(List.of(), fake.loaded);
        assertEquals(2048, fornax.load(CHAT, 2048).contextLength(), "a smaller one fits");
    }

    /**
     * An estimate says what each size asked about takes (its files and its KV cache, as the load counts them), the budget
     * free for it, and whether it fits, with why not: past the window, or past the budget, which a load then refuses with
     * the same figure. A model pinned beside it holds some of the budget; nothing is loaded for an estimate.
     */
    @Test void anEstimateSaysWhatEachSizeTakesAndWhetherItFits() {
        fornax.models();
        fake.kv = (f, c) -> c.size() * 10_000L;   // 10 kB a token
        var e = fornax.estimate(CHAT, 4096, WINDOW, WINDOW * 2);
        assertEquals(List.of(4096, WINDOW, WINDOW * 2), e.stream().map(ContextEstimate::contextLength).toList(), "in order");
        assertEquals(onDisk(new ContextEstimate(4096, size(CHAT) + 4096 * 10_000L, true, 1L << 30, 1L << 30, null,
                true, null, 1L << 29, 0)), e.get(0), "nothing loaded: the whole budget free");
        assertEquals(onDisk(new ContextEstimate(WINDOW, size(CHAT) + WINDOW * 10_000L, true, 1L << 30, 1L << 30, null,
                false, ContextEstimate.Reason.PIN_CAP_EXCEEDED, 1L << 29, 0)), e.get(1));
        assertEquals(onDisk(new ContextEstimate(WINDOW * 2, size(CHAT) + WINDOW * 2 * 10_000L, false, 1L << 30,
                1L << 30, ContextEstimate.Reason.CONTEXT_TOO_LARGE, false, ContextEstimate.Reason.CONTEXT_TOO_LARGE,
                1L << 29, 0)), e.get(2));

        long image = fornax.pin(IMAGE).residentBytes();   // pinned: an idle one counts as free, as a load unloads it
        assertEquals((1L << 30) - image, fornax.estimate(CHAT, 4096).getFirst().availableBytes(), "less what the image holds");
        assertEquals(1L << 30, fornax.estimate(CHAT, 4096).getFirst().budgetBytes(), "the whole budget");

        fake.kv = (f, c) -> c.size() * MB;   // a MB a token: 4096 tokens are 4 GB
        ContextEstimate over = fornax.estimate(CHAT, 4096).getFirst();
        assertFalse(over.fits());
        assertEquals(ContextEstimate.Reason.INSUFFICIENT_MEMORY, over.reason());
        assertEquals(over.memoryBytes(), assertThrows(NoRoomException.class, () -> fornax.load(CHAT, 4096)).needed(),
                "the load's own figure");
        assertEquals(List.of("IMAGE:" + IMAGE), fake.loaded, "nothing loaded for an estimate");
    }

    /**
     * An estimate says whether a pin at each size would be let in, by the pin's own check (#539), and the pin agrees: a
     * size within the budget but over the pin cap is refused as a pin with the cap ({@link NoRoomException#pinCapBytes})
     * though it would load; one past the window is refused as too large; one within the cap is pinned.
     */
    @Test void anEstimateSaysWhetherAPinFitsAndThePinAgrees() {
        fornax.models();
        fake.kv = (f, c) -> c.size() * 10_000L;   // 10 kB a token: the window is 312.5 MB, over the 512 MB cap with the files
        var e = fornax.estimate(CHAT, 4096, WINDOW, WINDOW * 2);
        ContextEstimate over = e.get(1);
        assertTrue(over.fits(), "it would load");
        assertFalse(over.pinFits(), "but not pin");
        assertEquals(ContextEstimate.Reason.PIN_CAP_EXCEEDED, over.pinReason());
        assertEquals(1L << 29, over.pinCapBytes());
        assertEquals(0, over.pinnedBytes(), "nothing pinned");
        var refused = assertThrows(NoRoomException.class, () -> fornax.pin(CHAT, WINDOW));
        assertEquals(1L << 29, refused.pinCapBytes(), "the pin cap's refusal says the cap");
        assertEquals(over.memoryBytes(), refused.needed(), "the pin's own figure");
        assertEquals(ContextEstimate.Reason.CONTEXT_TOO_LARGE, e.get(2).pinReason());
        assertEquals(ContextLengthException.Reason.CONTEXT_TOO_LARGE,
                assertThrows(ContextLengthException.class, () -> fornax.pin(CHAT, WINDOW * 2)).reason());
        assertEquals(List.of(), fake.loaded, "neither refused pin loaded it");

        assertTrue(e.get(0).pinFits());
        assertNull(e.get(0).pinReason());
        assertTrue(fornax.pin(CHAT, 4096).pinned(), "what fits is pinned");
    }

    /**
     * A pinned model's own pin counts as free for its estimate, as its memory does, and pinning it again is let in;
     * another model's pin holds the cap ({@code pinnedBytes}), and a pin it leaves no room for is refused with the cap.
     */
    @Test void aPinnedModelsOwnPinIsFreeForItsEstimateAndAnothersIsNot() {
        fornax.models();
        fake.kv = (f, c) -> c.size() * 10_000L;
        fornax.pin(CHAT, 4096);
        assertEquals(onDisk(new ContextEstimate(4096, size(CHAT) + 4096 * 10_000L, true, 1L << 30, 1L << 30, null, true,
                null, 1L << 29, 0)), fornax.estimate(CHAT, 4096).getFirst());
        assertTrue(fornax.pin(CHAT, 4096).pinned(), "pinned already: let in");

        fornax.unload(CHAT);
        fornax.pin(IMAGE);
        ContextEstimate beside = fornax.estimate(CHAT, 4096).getFirst();
        assertEquals(size(IMAGE), beside.pinnedBytes(), "the image's pin");
        assertTrue(beside.fits());
        assertFalse(beside.pinFits());
        assertEquals(ContextEstimate.Reason.PIN_CAP_EXCEEDED, beside.pinReason());
        assertEquals(1L << 29, assertThrows(NoRoomException.class, () -> fornax.pin(CHAT, 4096)).pinCapBytes());
    }

    /**
     * A size that doesn't fit the memory free, though within the pin cap, says so for the pin too, and the pin is
     * refused for the budget, not the cap: its refusal has no pin cap.
     */
    @Test void aPinShortOfMemoryIsRefusedForTheBudgetNotTheCap() throws Exception {
        fornax.models();
        fake.kv = (f, c) -> c.size() * 10_000L;
        fake.extra = f -> f.id().equals(TRANSCRIPTION) ? 800 * MB : 300 * MB;
        // a transcription running holds 800 MB of the 1 GB budget: in use, it isn't unloaded to make room (#733)
        fake.block = true;
        var running = java.util.concurrent.CompletableFuture.runAsync(
                () -> fornax.transcriber(TRANSCRIPTION).transcribe(new float[16000], 16000, "en"));
        try {
            assertTrue(fake.started.await(10, TimeUnit.SECONDS), "the transcription is running");
            lowOnMemory();   // and going over the budget would break the machine's floor
            ContextEstimate e = fornax.estimate(CHAT, 1024).getFirst();
            assertFalse(e.fits());
            assertFalse(e.pinFits());
            assertEquals(ContextEstimate.Reason.INSUFFICIENT_MEMORY, e.pinReason());
            assertEquals(0, e.pinnedBytes());
            var refused = assertThrows(NoRoomException.class, () -> fornax.pin(CHAT, 1024));
            assertEquals(-1, refused.pinCapBytes(), "the budget's refusal");
            assertEquals(e.memoryBytes(), refused.needed());
        } finally {
            fake.block = false;
        }
        running.get(10, TimeUnit.SECONDS);
    }

    /** A loaded model's own memory counts as free for its estimate: a client weighing another size unloads it first. */
    @Test void aLoadedModelsOwnMemoryIsFreeForItsEstimate() {
        fornax.load(CHAT, 4096);
        assertEquals(1L << 30, fornax.estimate(CHAT, 8192).getFirst().availableBytes());
    }

    /**
     * Sizes below 1, no sizes or too many are refused before anything is asked; a load of a model not on disk is
     * unknown (its estimate is the catalogue's: {@link #aCatalogueModelNotDownloadedIsSizedFromTheCatalogue}).
     */
    @Test void badSizesAreRefusedAndAModelNotOnDiskIsUnknown() {
        assertThrows(IllegalArgumentException.class, () -> fornax.load(CHAT, 0));
        assertThrows(IllegalArgumentException.class, () -> fornax.pin(CHAT, -1));
        assertThrows(IllegalArgumentException.class, () -> fornax.estimate(CHAT));
        assertThrows(IllegalArgumentException.class, () -> fornax.estimate(CHAT, 4096, 0));
        int[] many = new int[org.fornax4j.api.internal.Requests.MAX_CONTEXT_ESTIMATES + 1];
        java.util.Arrays.fill(many, 4096);
        assertThrows(IllegalArgumentException.class, () -> fornax.estimate(CHAT, many));
        assertThrows(UnknownModelException.class, () -> fornax.load("qwen3-4b", 4096));
        assertEquals(List.of(), fake == null ? List.of() : fake.loaded);
    }

    /** An estimate of a model on disk ({@code e}, as a model on disk's reads): sized from its files, the disk's free bytes. */
    ContextEstimate onDisk(ContextEstimate e) {
        return new ContextEstimate(e.contextLength(), e.memoryBytes(), e.fits(), e.budgetBytes(), e.availableBytes(),
                e.reason(), e.pinFits(), e.pinReason(), e.pinCapBytes(), e.pinnedBytes(), ContextEstimate.Sizing.FILES, 0,
                diskFree, true);
    }

    /** What the catalogue says downloading the set takes: each of its files' sizes. */
    static long download(String id) {
        long n = 0;
        for (var p : ModelCatalog.require(id).parts())
            n += CatalogueFigures.bytes(p.primary().repo(), p.primary().revision(), p.primary().file()).orElseThrow();
        return n;
    }

    /**
     * A catalogue model not downloaded is sized from the catalogue (#1408): its measured peak, for each size up to what
     * the catalogue measured at, weighed against the pool as one on disk is (here, past the 1 GB budget and the pin
     * cap); a size past that can't be sized before the download, and says so as one past a window does. It says how it
     * was sized, what its download takes, the disk's free bytes and that they hold it. Nothing is loaded or downloaded,
     * and a load of it is refused as before.
     */
    @Test void aCatalogueModelNotDownloadedIsSizedFromTheCatalogue() {
        String id = "qwen3-4b";
        long peak = CatalogueFigures.memory(id).orElseThrow().bytes();
        assertTrue(CatalogueFigures.memory(id).orElseThrow().measured(), "measured in the catalogue");
        var e = fornax.estimate(id, 4096, CatalogueFigures.CONTEXT, CatalogueFigures.CONTEXT + 1);
        var memory = ContextEstimate.Reason.INSUFFICIENT_MEMORY;
        var tooLarge = ContextEstimate.Reason.CONTEXT_TOO_LARGE;
        for (int i = 0; i < 2; i++)
            assertEquals(new ContextEstimate(e.get(i).contextLength(), peak, false, 1L << 30, 1L << 30, memory, false,
                    ContextEstimate.Reason.PIN_CAP_EXCEEDED, 1L << 29, 0, ContextEstimate.Sizing.MEASURED, download(id),
                    diskFree, true), e.get(i));
        assertEquals(new ContextEstimate(CatalogueFigures.CONTEXT + 1, -1, false, 1L << 30, 1L << 30, tooLarge, false,
                tooLarge, 1L << 29, 0, ContextEstimate.Sizing.MEASURED, download(id), diskFree, true), e.get(2),
                "past what the catalogue measured");
        assertEquals(ContextEstimate.Sizing.ESTIMATED, fornax.estimate("gpt-oss-120b", 4096).getFirst().sized(),
                "a model the catalogue hasn't measured: its estimate");
        assertThrows(UnknownModelException.class, () -> fornax.load(id, 4096), "still not on disk");
        assertEquals(List.of(), fake == null ? List.of() : fake.loaded, "nothing loaded");
    }

    /**
     * What a download still takes counts only the files not on disk, and a disk without room for it, its reserve kept,
     * says so; a model on disk needs nothing, and fits whatever the disk has.
     */
    @Test void theDiskSaysWhatADownloadStillTakesAndWhetherItFits() throws Exception {
        String vision = "qwen3-vl-4b";
        var parts = ModelCatalog.require(vision).parts();
        Path model = dir.resolve("models").resolve(parts.get(0).primary().file());
        Files.createDirectories(model.getParent());
        Files.write(model, ProviderEnginesTest.header(1024));   // its model on disk, not its mmproj
        long mmproj = CatalogueFigures.bytes(parts.get(1).primary().repo(), parts.get(1).primary().revision(),
                parts.get(1).primary().file()).orElseThrow();
        ContextEstimate e = fornax.estimate(vision, 4096).getFirst();
        assertEquals(mmproj, e.downloadBytes(), "only the mmproj");
        assertTrue(e.diskFits());

        diskFree = mmproj;   // the hub keeps 1 GB free: no room
        reopen(LocalRuntime.Loading.ON_REQUEST);
        e = fornax.estimate(vision, 4096).getFirst();
        assertEquals(mmproj, e.diskFreeBytes());
        assertFalse(e.diskFits(), "the reserve kept");
        ContextEstimate here = fornax.estimate(CHAT, 4096).getFirst();
        assertEquals(List.of(ContextEstimate.Sizing.FILES, 0L, true), List.of(here.sized(), here.downloadBytes(),
                here.diskFits()), "on disk: nothing to download");
    }

    /** A name that is neither on disk nor in the catalogue (a reference not downloaded) is still unknown. */
    @Test void aReferenceNotDownloadedIsStillUnknown() {
        assertThrows(UnknownModelException.class, () -> fornax.estimate("someone/not-here-GGUF:Q8_0", 4096));
    }

    /** The contexts the fake engines loaded {@code id} with: a remote server loads its own models at start too. */
    private List<String> contextsOf(String id) {
        return fake.contexts.stream().filter(c -> c.startsWith("CHAT:" + id + "@")).toList();
    }
}
