package org.fornax4j.tts;

import org.fornax4j.Audio;
import org.fornax4j.LocalModels.Found;
import org.fornax4j.api.SpeedMethod;
import org.fornax4j.api.internal.TimeStretch;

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
     * The architectures whose speed is the model's own pacing, made the rate asked for: Kokoro, whose phonemes' durations
     * are scaled (Fornax's engine patch carries their rounding along, so the whole is the rate). ZONOS3 has a pace of
     * its own too, but a coarse one that comes out unreliably (#993), so its speed is a stretch, as for models without.
     */
    private static final java.util.Set<String> NATIVE_PACE = java.util.Set.of("kokoro");

    /** Whether a GGUF header names an architecture in {@link #NATIVE_PACE}; one without the key (or unreadable) doesn't. */
    static boolean paces(java.util.Map<String, Object> header) {
        return header.get("general.architecture") instanceof String a && NATIVE_PACE.contains(a);
    }

    /** Speech made at a speed, and how: the model's own pace, its own pacing, or a stretch. */
    public record Spoken(Audio audio, SpeedMethod method) {}

    /**
     * The text spoken by the model in {@code voice}, the engine's for the request's
     * ({@link org.fornax4j.api.internal.Requests#voice(String, java.util.List, String)}), at {@code speed}: 0 or 1 for
     * its own pace; another (0.25 to 4) is never ignored. A model that paces itself ({@link TtsModel#pacesNatively})
     * is given it; another speaks at its own pace and its speech is stretched to the speed, keeping its pitch
     * ({@link TimeStretch}). Not streamed, as a server's isn't: the engine decodes it in one go, which a cancel can't
     * stop part-way.
     */
    public static Spoken speak(TtsModel tts, String text, String voice, float speed) {
        return speak(tts, text, voice, speed, TtsModel.Options.DEFAULT);
    }

    /**
     * {@link #speak(TtsModel, String, String, float)} with these options for the rest (a seed, a language); their own
     * speed is set by {@code speed}, as there.
     *
     * @throws IllegalArgumentException for a speed outside 0.25 to 4 (other than 0), before anything is spoken
     */
    public static Spoken speak(TtsModel tts, String text, String voice, float speed, TtsModel.Options options) {
        org.fornax4j.api.internal.Requests.speed(speed);   // before anything is spoken, not after, at the stretch
        TtsModel.Options own = options.withSpeed(0);
        if (speed <= 0 || speed == 1) return new Spoken(tts.speak(text, voice, own, null), SpeedMethod.OWN);
        if (tts.pacesNatively()) return new Spoken(tts.speak(text, voice, own.withSpeed(speed), null), SpeedMethod.NATIVE);
        Audio a = tts.speak(text, voice, own, null);
        // speech is mono (Speech, and a server's WAV, mix the two sides): one stretch of the mix, so both sides keep
        // the same frames, which two stretches, each finding its own, wouldn't
        float[] mono = a.left();
        if (a.right() != a.left() && !java.util.Arrays.equals(a.left(), a.right())) {
            mono = new float[a.left().length];
            for (int i = 0; i < mono.length; i++) mono[i] = (a.left()[i] + a.right()[i]) / 2;
        }
        float[] stretched = TimeStretch.stretch(mono, a.sampleRate(), speed);
        return new Spoken(new Audio(stretched, stretched.clone(), a.sampleRate()), SpeedMethod.STRETCH);
    }
}
