package org.fornax4j.tts;

import org.fornax4j.Models;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.fornax4j.Audio;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.Speech;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Runs against Kokoro-82M when it's in the Hugging Face cache and the native library is built; skipped otherwise. */
@Models("kokoro")
class TtsModelIT {
    static final TtsModel.Weights W = TtsModel.Weights.KOKORO;
    static final String TEXT = "Fornax runs open generative models inside your Java application.";
    static TtsModel model;

    @BeforeAll
    static void load() {
        assumeTrue(W.downloaded(), "model not downloaded: " + W.downloadCommand());
        model = new TtsModel(W);
    }

    @AfterAll
    static void close() { if (model != null) model.close(); }

    static double rms(float[] x) {
        double s = 0;
        for (float v : x) s += v * v;
        return Math.sqrt(s / Math.max(1, x.length));
    }

    @Test
    void listsItsVoices() {
        assertTrue(model.voices().contains("am_michael"), model.voices().toString());
        assertEquals("af_heart", model.voices().getFirst());
        assertEquals(24000, model.sampleRate());
    }

    /**
     * The loaded model's voices are those its mmproj's header lists without loading it ({@link Voices#read}), in the
     * same order, with the same language and gender: what the listings say of a model not loaded.
     */
    @Test
    void itsVoicesAreThoseItsHeaderLists() throws Exception {
        assertEquals(Voices.read(java.nio.file.Path.of(W.mmproj())), model.voiceDetails());
        assertEquals(model.voices(), model.voiceDetails().stream().map(org.fornax4j.api.Voice::id).toList());
        assertEquals(new org.fornax4j.api.Voice("bm_george", "en-GB", "male"),
                model.voiceDetails().get(model.voices().indexOf("bm_george")));
    }

    @Test
    @Tag("basic")
    void speaksASentence() {
        Audio a = model.speak(TEXT, "bm_george");
        // 9 words at a narrator's 2-3.5 words a second
        assertTrue(a.seconds() > 2 && a.seconds() < 8, "seconds: " + a.seconds());
        assertTrue(rms(a.left()) > 0.01, "rms: " + rms(a.left()));
    }

    @Test
    void streamsTheSameAudio() {
        List<Audio> chunks = new ArrayList<>();
        Audio a = model.speak(TEXT, "af_heart", TtsModel.Options.DEFAULT.withSeed(1), chunks::add);
        assertFalse(chunks.isEmpty());
        assertEquals(a.left().length, chunks.stream().mapToInt(c -> c.left().length).sum());
        assertTrue(rms(a.left()) > 0.01);
    }

    /** Through fornax-api, the speech says where its call's time went: its first call loads the model, the next doesn't. */
    @Test
    void fornaxApisSpeechIsTimed() {
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            Speech cold = fornax.speaker("kokoro").speak("Hello.");
            assertTrue(cold.timing().loaded().isPositive(), "loaded by its call: " + cold.timing());
            assertTrue(cold.timing().ran().isPositive(), cold.timing().toString());
            Speech warm = fornax.speaker("kokoro").speak("Hello.");
            assertEquals(Duration.ZERO, warm.timing().loaded(), "loaded already: " + warm.timing());
        }
    }

    /** The alias brings its mmproj; a reference to the model needs a reference (or path) to the mmproj too. */
    @Test
    void loadsByAliasOrReference() {
        try (var byAlias = new TtsModel("kokoro")) {
            assertEquals(model.voices(), byAlias.voices());
        }
        try (var mmprojByAlias = new TtsModel("kokoro", "kokoro")) {   // the alias's mmproj, not its model
            assertEquals(model.voices(), mmprojByAlias.voices());
        }
        String repo = TtsModel.Weights.KOKORO.repo;
        try (var byRef = new TtsModel(repo + ":F32", repo + ":mmproj-Kokoro-82M-F16.gguf")) {
            assertTrue(byRef.speak("Hello.", "af_heart").seconds() > 0.3);
        }
        var e = assertThrows(NullPointerException.class, () -> new TtsModel(repo + ":F32", null));
        assertTrue(e.getMessage().contains("needs its mmproj"), e.getMessage());
        // refused before the model is fetched: a repo that isn't in the cache (or on the Hub) fails the same way
        e = assertThrows(NullPointerException.class, () -> new TtsModel("fornax-test/not-a-tts-GGUF:F32", null));
        assertTrue(e.getMessage().contains("needs its mmproj"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> new TtsModel("whisper-base.en"));
    }

    /** A wrong mmproj is refused before the model is fetched: this model isn't in the cache (or on the Hub). */
    @Test
    void refusesAWrongMmprojBeforeFetchingTheModel() {
        var e = assertThrows(IllegalArgumentException.class, () -> new TtsModel("fornax-test/not-a-tts-GGUF:F32", "qwen3-0.6b"));
        assertEquals("qwen3-0.6b is a chat model (llama.cpp); TtsModel loads text-to-speech models", e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> new TtsModel("fornax-test/not-a-tts-GGUF:F32",
                "https://huggingface.co/ggml-org/Kokoro-82M-GGUF/blob/main/mmproj-Kokoro-82M-F16.gguf"));
        assertTrue(e.getMessage().contains("ggml-org/Kokoro-82M-GGUF:mmproj-Kokoro-82M-F16.gguf"), e.getMessage());
    }

    @Test
    void rejectsAnUnknownVoice() {
        var e = assertThrows(IllegalStateException.class, () -> model.speak(TEXT, "nobody"));
        assertTrue(e.getMessage().contains("am_michael"), e.getMessage());
    }

    @Test
    void aThrowingChunkConsumerSurfacesInsteadOfCrashing() {
        var boom = new IllegalStateException("the consumer broke");
        assertSame(boom, assertThrows(IllegalStateException.class, () -> model.speak(TEXT, "af_heart", chunk -> { throw boom; })));
        assertTrue(model.speak("Still here.", "af_heart").seconds() > 0.3, "the model still works");
    }

    /** Records chunks; cancels its subscription after cancelAfter of them (or never, for -1). */
    static class Chunks implements Flow.Subscriber<Audio> {
        final List<Audio> items = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch done = new CountDownLatch(1);
        final int cancelAfter;
        Flow.Subscription subscription;
        volatile Throwable error;

        Chunks(int cancelAfter) { this.cancelAfter = cancelAfter; }

        @Override public void onSubscribe(Flow.Subscription s) { subscription = s; s.request(Long.MAX_VALUE); }
        @Override public void onNext(Audio a) { items.add(a); if (items.size() == cancelAfter) subscription.cancel(); }
        @Override public void onError(Throwable t) { error = t; done.countDown(); }
        @Override public void onComplete() { done.countDown(); }
    }

    @Test
    void speakAsyncStreamsTheSameAudioToASubscriber() throws Exception {
        var chunks = new Chunks(-1);
        Audio a = model.speakAsync(TEXT, "af_heart", TtsModel.Options.DEFAULT.withSeed(1), chunks).get(60, TimeUnit.SECONDS);
        assertTrue(chunks.done.await(30, TimeUnit.SECONDS));
        assertNull(chunks.error);
        assertFalse(chunks.items.isEmpty());
        assertEquals(a.left().length, chunks.items.stream().mapToInt(c -> c.left().length).sum());
        assertTrue(model.speakAsync(TEXT, "bm_george", TtsModel.Options.DEFAULT).get(60, TimeUnit.SECONDS).seconds() > 2);
    }
}
