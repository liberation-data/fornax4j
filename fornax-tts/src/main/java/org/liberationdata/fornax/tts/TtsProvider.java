package org.liberationdata.fornax.tts;

import org.liberationdata.fornax.InProcessProvider;
import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.internal.LoadListener;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.Speaker;
import org.liberationdata.fornax.api.Speech;
import org.liberationdata.fornax.api.Voice;
import org.liberationdata.fornax.api.internal.Requests;
import org.liberationdata.fornax.api.internal.Wav;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.hub.ModelCatalog;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * fornax-api's speech in-process, through llama.cpp's audio generation: with fornax-tts on the classpath,
 * {@code Fornax.open()} runs a catalogue speech set ({@code kokoro}, {@code zonos3}, ...) as a {@link Speaker}. Sets
 * load, and text is spoken, as Fornax4j Server does it ({@link SpeechGeneration}), and the speech goes through the WAV
 * a server sends, so the two hand speech back alike ({@link InProcessProvider} has the rest: names, downloads, the pool,
 * closing).
 *
 * <p>Public only for {@link java.util.ServiceLoader}, which finds its {@link Factory}; use it through {@code Fornax}.
 */
public final class TtsProvider extends InProcessProvider {

    /** Makes the provider for a {@code Fornax}: registered in {@code META-INF/services}. */
    public static final class Factory implements LocalProvider.Factory {
        /** For {@link java.util.ServiceLoader}. */
        public Factory() {}

        @Override public LocalProvider create(FornaxConfig config, Shared shared) {
            return new TtsProvider(shared);
        }
    }

    /** Each mmproj's voices ({@link Voices#read}), by its path and {@link LocalModels#stamp}: read again once it changes. */
    private final Map<String, List<Voice>> voices = new ConcurrentHashMap<>();

    TtsProvider(Shared shared) {
        super(shared, EnumSet.of(Capability.SPEECH));
    }

    /**
     * A speech set's voices, from its mmproj's header without loading it ({@link Voices#read}), as the loaded model
     * has them ({@link TtsModel#voiceDetails()}): what the listings give, in-process and from a Fornax4j Server.
     */
    @Override protected List<Voice> voices(Found f) {
        Path mmproj = f.files().get("mmproj");
        if (mmproj == null) return List.of();
        String stamp = LocalModels.stamp(mmproj);
        if (stamp.isEmpty()) return List.of();   // gone, or unreadable: not known, and not kept
        return voices.computeIfAbsent(mmproj + ":" + stamp, k -> {
            try { return Voices.read(mmproj); }
            catch (IOException e) { throw new UncheckedIOException(e); }   // a damaged header: not known, and not kept
        });
    }

    @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits); }

    @Override protected AutoCloseable load(Found f) { return SpeechGeneration.load(f); }

    /** Stops nothing part-way: speech that isn't streamed decodes in one go, so a close waits for it, and then refuses it. */
    @Override protected void stop(AutoCloseable model) { ((TtsModel) model).cancel(); }

    /** A catalogue speech set as a {@link Speaker}. */
    final class Handle extends InProcessProvider.Handle implements Speaker {
        Handle(String id, Set<Capability> traits) { super(id, traits); }

        /** The engine's audio as the server's WAV carries it ({@link Wav#speech}): the samples a server's client reads. */
        @Override public Speech speak(String text, String voice, float speed) {
            need(Capability.SPEECH);
            Requests.speechText(text, "text");
            Requests.voice(voice);
            Requests.speed(speed);
            String name = ModelCatalog.require(id()).id();   // a refusal names it as a server does, whatever its case
            var timing = new LoadListener.Timing();
            Speech speech = call(id(), Capability.SPEECH, timing, (TtsModel m) -> {
                String v = Requests.voice(name, m.voices(), voice);
                return Wav.speech(SpeechGeneration.speak(m, text, v, speed).wav());
            });
            return speech.withTiming(timing.get());
        }
    }
}
