package org.fornax4j.whisper.internal;

import org.fornax4j.Audio;
import org.fornax4j.api.Progress;
import org.fornax4j.api.Transcription;
import org.fornax4j.api.internal.Languages;
import org.fornax4j.whisper.Transcript;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * A whisper transcription whole, for Fornax4j Server's {@code /v1/audio/transcriptions}: its segments and word times
 * (for {@code verbose_json}, {@code srt} and {@code vtt}), with an initial prompt, from stereo audio that whisper mixes
 * down itself. fornax-api's {@link org.fornax4j.api.Transcriber} gives only the text, the language and the
 * words, so the server runs its transcriptions through this instead, on the same in-process provider
 * ({@link org.fornax4j.whisper.WhisperProvider}), its pool and its {@code close()}.
 *
 * <p>Here rather than in fornax-api or fornax-core, which can't name whisper's {@link Transcript}: fornax-api is the
 * JDK-only API, and neither depends on fornax-whisper.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because the server is another module.
 * Don't build on it: it may change or go in any release. Applications transcribe through
 * {@link org.fornax4j.api.Transcriber}, or with {@link org.fornax4j.whisper.WhisperModel}.
 */
public interface Transcripts {

    /**
     * The model by this name transcribing the audio, off the calling thread, telling {@code progress} how far it has got
     * in seconds of the audio heard, as fornax-api's {@code Transcriber.transcribeAsync} tells it: while the call waits
     * for the model, as it loads it, and from whisper's percent. The model is found for transcription whatever its name
     * says, as the server finds it: a whisper model's path or reference needn't have "whisper" in it, which
     * {@code open} would need to know it as one. Cancelling the future stops whisper at its next computation step
     * (whisper.cpp's abort callback), so a streamed reply whose client hangs up frees the model.
     *
     * <p>The future fails with the exception itself, as the provider's calls do: {@code ModelRefusedException} for a
     * model the lookup refuses, {@code UnknownModelException} for one not here, a plain IllegalArgumentException from
     * whisper, for a language it doesn't know or audio that is no sound, and IllegalStateException "this Fornax is
     * closed" once the provider cut the call off.
     *
     * @param language a language whisper knows ({@code en}), or null to detect it
     * @param prompt   text that comes before the audio, to steer spelling and style, or null for none
     * @throws IllegalStateException "this Fornax is closed", once the provider is closed
     */
    CompletableFuture<Transcript> transcriptAsync(String model, Audio audio, String language, String prompt,
                                                  Consumer<Progress> progress);

    /**
     * What a hold on the budget while transcribing {@code audio} is called, after the model's key, for a refusal to name
     * ("transcribing 60 s of audio"): the server's and Fornax4j Studio's alike (#670).
     */
    static String transcribing(Audio audio) {
        return String.format(java.util.Locale.ROOT, "transcribing %.0f s of audio", audio.seconds());
    }

    /**
     * About what transcribing {@code audio} takes beside the model (#460), held against the budget while it runs, by
     * the server's provider and Fornax4j Studio's own Whisper alike (#670): its mono mix, the 16 kHz copy, that copy's
     * again for the engine, and whisper.cpp's spectrogram of it (up to 128 bands every 10 ms). An hour of 48 kHz audio
     * is about 1.2 GB. Here rather than on {@link org.fornax4j.whisper.WhisperModel}, whose class loads
     * the native library: this is arithmetic, worked out (and tested) without it.
     */
    static long workingBytes(Audio audio) { return workingBytes(audio.left().length, audio.sampleRate()); }

    /** {@link #workingBytes(Audio)} for audio of {@code frames} at {@code sampleRate}. */
    static long workingBytes(long frames, int sampleRate) {
        long at16k = (long) Math.ceil(frames * (double) org.fornax4j.whisper.WhisperModel.SAMPLE_RATE / sampleRate);
        return Float.BYTES * (frames + 2 * at16k + 128 * (at16k / 160 + 1));
    }

    /**
     * A transcript as fornax-api's {@link Transcription}, as in-process Whisper gives it and a server's client reads it
     * from {@code verbose_json}: its text stripped; its language put through the server's name for it and back, so the
     * two say the same; and its {@link #words}.
     */
    static Transcription transcription(Transcript t) {
        return new Transcription(t.text().strip(), Languages.code(Languages.name(t.language())), words(t));
    }

    /**
     * A transcript's words as fornax-api's, each without the space whisper puts before it and with whisper's
     * probability: what a server's {@code verbose_json} sends as {@code words} ({@code word}, {@code start},
     * {@code end}, {@code probability}), and in-process Whisper gives.
     */
    static List<Transcription.Word> words(Transcript t) {
        return t.words().stream().map(w -> new Transcription.Word(w.text().strip(), w.start(), w.end(),
                (double) w.probability())).toList();
    }
}
