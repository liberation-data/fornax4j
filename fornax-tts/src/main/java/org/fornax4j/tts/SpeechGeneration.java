package org.fornax4j.tts;

import org.fornax4j.Audio;
import org.fornax4j.LocalModels.Found;

/**
 * Speaking text with a catalogue speech set, as Fornax4j Server's {@code /v1/audio/speech} and fornax-api's in-process
 * {@link org.fornax4j.api.Speaker} ({@link TtsProvider}) both do it: the same files loaded, the same voice
 * for a request's (OpenAI's names included), and the same pace, so speech made in-process is what a server sends.
 *
 * <p>Internal to Fornax's own modules (the server and this one's provider); it may change in any release.
 */
public final class SpeechGeneration {
    private SpeechGeneration() {}

    /** A catalogue speech set's model: its GGUF and its mmproj (the voices and the audio decoder). */
    public static TtsModel load(Found f) { return new TtsModel(f.file("gguf").toString(), f.file("mmproj").toString()); }

    /**
     * The text spoken by the model in {@code voice}, the engine's for the request's
     * ({@link org.fornax4j.api.internal.Requests#voice(String, java.util.List, String)}), at {@code speed}
     * (0 for its own pace). Not streamed, as a server's isn't: the engine decodes it in one go, which a cancel can't stop
     * part-way.
     */
    public static Audio speak(TtsModel tts, String text, String voice, float speed) {
        TtsModel.Options o = speed > 0 ? TtsModel.Options.DEFAULT.withSpeed(speed) : TtsModel.Options.DEFAULT;
        return tts.speak(text, voice, o, null);
    }
}
