package org.liberationdata.fornax.whisper.internal;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.api.Transcription;
import org.liberationdata.fornax.api.internal.Languages;
import org.liberationdata.fornax.whisper.Transcript;

import java.util.List;

/**
 * A whisper transcription whole, for Fornax4j Server's {@code /v1/audio/transcriptions}: its segments and word times
 * (for {@code verbose_json}, {@code srt} and {@code vtt}), with an initial prompt, from stereo audio that whisper mixes
 * down itself. fornax-api's {@link org.liberationdata.fornax.api.Transcriber} gives only the text, the language and the
 * words, so the server runs its transcriptions through this instead, on the same in-process provider
 * ({@link org.liberationdata.fornax.whisper.WhisperProvider}), its pool and its {@code close()}.
 *
 * <p>Here rather than in fornax-api or fornax-core, which can't name whisper's {@link Transcript}: fornax-api is the
 * JDK-only API, and neither depends on fornax-whisper.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because the server is another module.
 * Don't build on it: it may change or go in any release. Applications transcribe through
 * {@link org.liberationdata.fornax.api.Transcriber}, or with {@link org.liberationdata.fornax.whisper.WhisperModel}.
 */
public interface Transcripts {

    /**
     * The model by this name transcribing the audio. The model is found for transcription whatever its name says, as
     * the server finds it: a whisper model's path or reference needn't have "whisper" in it, which {@code open} would
     * need to know it as one.
     *
     * @param language a language whisper knows ({@code en}), or null to detect it
     * @param prompt   text that comes before the audio, to steer spelling and style, or null for none
     * @throws IllegalArgumentException as the provider's calls throw: {@code ModelRefusedException} for a model the
     *                                  lookup refuses, {@code UnknownModelException} for one not here, and a plain one
     *                                  from whisper, for a language it doesn't know or audio that is no sound
     * @throws IllegalStateException    "this Fornax is closed", once the provider is closed or it cut the call off
     */
    Transcript transcript(String model, Audio audio, String language, String prompt);

    /**
     * A transcript as fornax-api's {@link Transcription}, as in-process Whisper gives it and a server's client reads it
     * from {@code verbose_json}: its text stripped; its language put through the server's name for it and back, so the
     * two say the same; and its {@link #words}.
     */
    static Transcription transcription(Transcript t) {
        return new Transcription(t.text().strip(), Languages.code(Languages.name(t.language())), words(t));
    }

    /**
     * A transcript's words as fornax-api's, each without the space whisper puts before it: what a server's
     * {@code verbose_json} sends as {@code words} ({@code word}, {@code start}, {@code end}), and in-process Whisper gives.
     */
    static List<Transcription.Word> words(Transcript t) {
        return t.words().stream().map(w -> new Transcription.Word(w.text().strip(), w.start(), w.end())).toList();
    }
}
