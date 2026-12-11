package org.liberationdata.fornax.api;

import org.liberationdata.fornax.api.internal.Requests;

import java.util.List;
import java.util.Objects;

/**
 * How to transcribe live audio ({@link Transcriber#listen}): its rate, and what helps the model hear it. Start from
 * {@link #of(int)} and change what differs with the {@code withX} methods.
 *
 * @param sampleRate    the rate of the audio fed, from 8 kHz to 384 kHz: a telephone's, a microphone's, a browser's
 *                      audio context's. It is resampled to the model's own
 * @param language      the language spoken ({@code en}), or null to detect it. Detected, it is fixed once the model has
 *                      heard two seconds of speech in one piece, so a stream doesn't flip between languages on a short
 *                      word; a model takes one only if it lists {@link Capability#LANGUAGE}
 * @param vocabulary    words to spell as given (names, products, jargon), at most 500 characters in all: a hint the
 *                      model may follow, as it goes in its prompt; an engine with no prompt ignores it. Empty for none
 * @param endpointingMs how long a silence after speech is before the speech is taken to have ended, from 100 to
 *                      10000 ms: its {@link ListenEvent.Final} then says {@code endOfSpeech}, for a voice agent to take
 *                      its turn. Null for none: a caller who wants all of a long talk, without breaks at pauses, has
 *                      it written down in pieces as the model's window fills
 * @param interim       whether to send {@link ListenEvent.Partial}s, the best guess at what is being said, while it is
 *                      said: a caption wants them; a caller that only acts on what is settled saves the model the work
 */
public record ListenOptions(int sampleRate, String language, List<String> vocabulary, Integer endpointingMs,
                            boolean interim) {

    /** The bounds of {@link #endpointingMs}: shorter takes a breath for an end, longer keeps a voice agent waiting. */
    public static final int MIN_ENDPOINTING_MS = 100, MAX_ENDPOINTING_MS = 10_000;

    /** {@link #endpointingMs} in {@link #of}: half a second, a pause a person takes as the end of a turn. */
    public static final int DEFAULT_ENDPOINTING_MS = 500;

    /**
     * @throws IllegalArgumentException for a rate outside 8 kHz to 384 kHz, a language with a NUL in it, a vocabulary
     *         term that is blank or has a NUL, a vocabulary of more than 500 characters, or an endpointing time outside
     *         100 to 10000 ms
     * @throws NullPointerException     for a vocabulary, or a term in it, that is null
     */
    public ListenOptions {
        Requests.sampleRate(sampleRate);
        language = Requests.language(language);
        vocabulary = Requests.vocabulary(Objects.requireNonNull(vocabulary, "vocabulary"));
        if (endpointingMs != null && (endpointingMs < MIN_ENDPOINTING_MS || endpointingMs > MAX_ENDPOINTING_MS))
            throw new IllegalArgumentException("endpointingMs must be from " + MIN_ENDPOINTING_MS + " to "
                    + MAX_ENDPOINTING_MS + " ms, or null for none, not " + endpointingMs);
    }

    /**
     * Audio at this rate, its language detected, with no vocabulary, speech taken to end after half a second of silence
     * ({@link #DEFAULT_ENDPOINTING_MS}), and partial results sent.
     *
     * @throws IllegalArgumentException for a rate outside 8 kHz to 384 kHz
     */
    public static ListenOptions of(int sampleRate) {
        return new ListenOptions(sampleRate, null, List.of(), DEFAULT_ENDPOINTING_MS, true);
    }

    public ListenOptions withSampleRate(int rate) { return new ListenOptions(rate, language, vocabulary, endpointingMs, interim); }
    public ListenOptions withLanguage(String l) { return new ListenOptions(sampleRate, l, vocabulary, endpointingMs, interim); }
    public ListenOptions withVocabulary(List<String> v) { return new ListenOptions(sampleRate, language, v, endpointingMs, interim); }
    public ListenOptions withEndpointingMs(Integer ms) { return new ListenOptions(sampleRate, language, vocabulary, ms, interim); }
    public ListenOptions withInterim(boolean i) { return new ListenOptions(sampleRate, language, vocabulary, endpointingMs, i); }
}
