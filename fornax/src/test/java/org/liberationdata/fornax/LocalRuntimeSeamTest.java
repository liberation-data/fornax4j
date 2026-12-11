package org.liberationdata.fornax;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.ModelInfo;
import org.liberationdata.fornax.api.internal.SharedState;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.demucs.DemucsProvider;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelFolders;
import org.liberationdata.fornax.hub.PullListener;
import org.liberationdata.fornax.llama.LlamaModel;
import org.liberationdata.fornax.llama.LlamaProvider;
import org.liberationdata.fornax.sd.DiffusionProvider;
import org.liberationdata.fornax.tts.TtsProvider;
import org.liberationdata.fornax.whisper.WhisperProvider;

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Every engine's provider over one {@link LocalRuntime}: {@code Fornax.open()}'s, with the settings the providers had
 * before there was a choice, and a server's own, put in before the providers are made. No model is loaded.
 */
public class LocalRuntimeSeamTest {
    @TempDir Path dir;

    /** What a Fornax gave its providers, seen from a provider of the test's own among them. */
    static volatile LocalProvider.Shared seen;

    /** Registered for one test only ({@link #withSpy}): sees the Fornax's shared state, and runs nothing. */
    public static final class Spy implements LocalProvider.Factory {
        @Override public LocalProvider create(FornaxConfig config, LocalProvider.Shared shared) {
            seen = shared;
            return new LocalProvider() {
                @Override public Set<Capability> capabilities() { return Set.of(); }
                @Override public Model open(String id) { return null; }
                @Override public List<ModelInfo> models() { return List.of(); }
                @Override public void close() {}
            };
        }
    }

    /**
     * {@code Fornax.open()} as an application calls it: its providers share one runtime, with today's settings exactly:
     * the server's default budget and idle timeout, llama.cpp's chat context and one slot, no models of its own,
     * downloads on first use, the standard hub, fornax-llama's embedding model, and refusals worded for an application.
     */
    @Test
    void fornaxOpenRunsEveryEngineOnOneRuntimeWithTodaysDefaults() throws Exception {
        withSpy(() -> {
            try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
                assertNotNull(fornax.chat("qwen3-4b"), "makes the providers; loads nothing");
                LocalRuntime r = LocalRuntime.in(seen);
                // DETECTION: fornax-onnx's provider, on the test classpath with fornax-server, which depends on it (#751)
                assertEquals(EnumSet.of(Capability.CHAT, Capability.EMBEDDING, Capability.RERANK, Capability.TRANSCRIPTION, Capability.IMAGE,
                        Capability.VIDEO, Capability.SPEECH, Capability.STEMS, Capability.SONG, Capability.DETECTION), r.leasable(),
                        "every engine's provider on this one runtime, so one pool");
                var s = r.settings();
                assertEquals(Budget.ofThisMachine().bytes(), s.budgetBytes());
                assertEquals(Duration.ofMinutes(15), s.idleTimeout());
                assertEquals(LlamaModel.defaultContext(LlamaModel.Mode.CHAT), s.contextSize());
                assertEquals(8192, s.contextSize());
                assertEquals(1, s.parallel());
                assertEquals(List.of(), s.models());
                assertTrue(s.allowDownloads());
                assertEquals(FornaxHub.standard().cacheRoot(), s.hub().cacheRoot());
                assertEquals(LocalRuntime.EMBEDDINGS, s.embeddings());
                assertSame(LocalModels.Wording.IN_PROCESS, s.wording());
            }
        });
    }

    /**
     * Transcription runs on two engines' providers, found through ServiceLoader in whatever order: Qwen3-ASR's sets open on
     * fornax-llama's, and Whisper's sets and a whisper.cpp file by path on fornax-whisper's (#553). Nothing loads.
     */
    @Test
    void eachTranscriptionModelOpensOnTheProviderForItsEngine() throws Exception {
        Path file = Files.writeString(dir.resolve("ggml-whisper-tiny.bin"), "x");
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            for (String id : List.of("qwen3-asr-0.6b", "qwen3-asr-1.7b"))
                assertTrue(fornax.transcriber(id).getClass().getName().startsWith(
                        org.liberationdata.fornax.llama.SpeechRecognitionProvider.class.getName()), id);
            for (String id : List.of("whisper-base.en", file.toString()))
                assertTrue(fornax.transcriber(id).getClass().getName().startsWith(WhisperProvider.class.getName()), id);
        }
    }

    /**
     * A server makes its runtime, puts it in a fresh state, and makes each engine's provider from its factory over
     * that state, without ServiceLoader: they all run on its runtime, and find models with its settings (its models,
     * no downloads, its wording).
     */
    @Test
    void aServerMakesTheProvidersOverItsOwnRuntime() {
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(true).token(null).build();
        var wording = new LocalModels.Wording("this server", (name, download) -> "Start it with -m " + name, "GET /v1/models lists what is here");
        var runtime = new LocalRuntime(new LocalRuntime.Settings(hub, 1L << 30, null, 2048, 2, List.of("qwen3-4b"), false,
                LocalRuntime.EMBEDDINGS, LocalRuntime.EMBEDDING_SHA256, wording, PullListener.NONE, s -> {}));
        List<LocalProvider> providers = new ArrayList<>();
        try (var state = new SharedState()) {
            state.put(LocalRuntime.class, runtime);
            for (LocalProvider.Factory f : List.of(new LlamaProvider.Factory(), new WhisperProvider.Factory(),
                    new DiffusionProvider.Factory(), new TtsProvider.Factory(), new DemucsProvider.Factory()))
                providers.add(f.create(FornaxConfig.local(), state));
            assertSame(runtime, LocalRuntime.in(state));
            assertEquals(EnumSet.of(Capability.CHAT, Capability.EMBEDDING, Capability.RERANK, Capability.TRANSCRIPTION, Capability.IMAGE,
                    Capability.SPEECH, Capability.STEMS), runtime.leasable());
            assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.DECIDE), providers.getFirst().open("qwen3-4b").capabilities(),
                    "one it was started with, with what the catalogue declares before it is downloaded");
            var e = assertThrows(UnknownModelException.class, () -> providers.get(3).open("kokoro"));
            assertTrue(e.getMessage().contains("Start it with -m kokoro"), e.getMessage());
            for (LocalProvider p : providers) p.close();
        }
        assertTrue(runtime.closed(), "closed with the state");
    }

    /** Registers {@link Spy} after the engines' own factories, for {@code body}, then puts things back. */
    void withSpy(ThrowingRunnable body) throws Exception {
        Path services = dir.resolve("spy/META-INF/services/" + LocalProvider.Factory.class.getName());
        Files.createDirectories(services.getParent());
        Files.writeString(services, Spy.class.getName() + "\n");
        Thread t = Thread.currentThread();
        ClassLoader old = t.getContextClassLoader();
        try (var loader = new URLClassLoader(new java.net.URL[] {dir.resolve("spy").toUri().toURL()}, old)) {
            t.setContextClassLoader(loader);
            body.run();
        } finally {
            t.setContextClassLoader(old);
            seen = null;
        }
    }

    interface ThrowingRunnable {
        void run() throws Exception;
    }
}
