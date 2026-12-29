package org.fornax4j.api;

import org.fornax4j.api.internal.Requests;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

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
 * @param progressEvery how often to tell {@code onProgress} how the stream is keeping up, from 100 ms to 60 s; null,
 *                      with {@code onProgress}, for never
 * @param onProgress    told, every {@code progressEvery} while the stream is open, how far behind the audio it is
 *                      ({@link ListenProgress}): on the thread that gives the stream's events, between them, ahead
 *                      of any still waiting, so it must return quickly as their callback must, and what it throws fails the stream as the
 *                      callback's would. It is told even while the model is stuck in a long read, when no event comes.
 *                      One waiting for the thread is not repeated: a slow listener is told the latest, once. Null for
 *                      none, and then the stream keeps no timer at all
 */
public record ListenOptions(int sampleRate, String language, List<String> vocabulary, Integer endpointingMs,
                            boolean interim, Duration progressEvery, Consumer<ListenProgress> onProgress) {

    /** The bounds of {@link #endpointingMs}: shorter takes a breath for an end, longer keeps a voice agent waiting. */
    public static final int MIN_ENDPOINTING_MS = 100, MAX_ENDPOINTING_MS = 10_000;

    /** {@link #endpointingMs} in {@link #of}: half a second, a pause a person takes as the end of a turn. */
    public static final int DEFAULT_ENDPOINTING_MS = 500;

    /** The bounds of {@link #progressEvery}: often enough for a meter, seldom enough to cost nothing. */
    public static final Duration MIN_PROGRESS_EVERY = Duration.ofMillis(100), MAX_PROGRESS_EVERY = Duration.ofSeconds(60);

    /**
     * @throws IllegalArgumentException for a rate outside 8 kHz to 384 kHz, a language with a NUL in it, a vocabulary
     *         term that is blank or has a NUL, a vocabulary of more than 500 characters, or an endpointing time outside
     *         100 to 10000 ms, or a progress interval outside 100 ms to 60 s, or given without a listener or a listener
     *         without one
     * @throws NullPointerException     for a vocabulary, or a term in it, that is null
     */
    public ListenOptions {
        Requests.sampleRate(sampleRate);
        language = Requests.language(language);
        vocabulary = Requests.vocabulary(Objects.requireNonNull(vocabulary, "vocabulary"));
        if (endpointingMs != null && (endpointingMs < MIN_ENDPOINTING_MS || endpointingMs > MAX_ENDPOINTING_MS))
            throw new IllegalArgumentException("endpointingMs must be from " + MIN_ENDPOINTING_MS + " to "
                    + MAX_ENDPOINTING_MS + " ms, or null for none, not " + endpointingMs);
        if ((progressEvery == null) != (onProgress == null))
            throw new IllegalArgumentException("progressEvery and onProgress go together: both, or neither");
        if (progressEvery != null && (progressEvery.compareTo(MIN_PROGRESS_EVERY) < 0
                || progressEvery.compareTo(MAX_PROGRESS_EVERY) > 0))
            throw new IllegalArgumentException("progressEvery must be from 100 ms to 60 s, or null for none, not "
                    + progressEvery);
    }

    /** As before progress was told: none. */
    public ListenOptions(int sampleRate, String language, List<String> vocabulary, Integer endpointingMs,
                         boolean interim) {
        this(sampleRate, language, vocabulary, endpointingMs, interim, null, null);
    }

    /**
     * Audio at this rate, its language detected, with no vocabulary, speech taken to end after half a second of silence
     * ({@link #DEFAULT_ENDPOINTING_MS}), partial results sent, and no progress told.
     *
     * @throws IllegalArgumentException for a rate outside 8 kHz to 384 kHz
     */
    public static ListenOptions of(int sampleRate) {
        return new ListenOptions(sampleRate, null, List.of(), DEFAULT_ENDPOINTING_MS, true);
    }

    public ListenOptions withSampleRate(int rate) {
        return new ListenOptions(rate, language, vocabulary, endpointingMs, interim, progressEvery, onProgress);
    }
    public ListenOptions withLanguage(String l) {
        return new ListenOptions(sampleRate, l, vocabulary, endpointingMs, interim, progressEvery, onProgress);
    }
    public ListenOptions withVocabulary(List<String> v) {
        return new ListenOptions(sampleRate, language, v, endpointingMs, interim, progressEvery, onProgress);
    }
    public ListenOptions withEndpointingMs(Integer ms) {
        return new ListenOptions(sampleRate, language, vocabulary, ms, interim, progressEvery, onProgress);
    }
    public ListenOptions withInterim(boolean i) {
        return new ListenOptions(sampleRate, language, vocabulary, endpointingMs, i, progressEvery, onProgress);
    }

    /**
     * Tells {@code listener} every {@code every} how the stream is keeping up; both null for never.
     *
     * @throws IllegalArgumentException as the constructor says
     */
    public ListenOptions withProgress(Duration every, Consumer<ListenProgress> listener) {
        return new ListenOptions(sampleRate, language, vocabulary, endpointingMs, interim, every, listener);
    }
}
