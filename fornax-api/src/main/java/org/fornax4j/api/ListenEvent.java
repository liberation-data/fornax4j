package org.fornax4j.api;

import java.util.Objects;

/**
 * What a live transcription ({@link Transcriber#listen}) tells its caller, in order. Times are seconds from the start of
 * the stream: counted in the audio fed, never the clock, so they are the same however fast the audio arrives or the
 * model runs.
 *
 * <p>Speech starts and ends as the voice detector hears it; a {@link Partial} is a guess at the speech so far, which the
 * next may change; a {@link Final} is settled, and never taken back. A {@link Failed} ends the stream.
 */
public sealed interface ListenEvent {

    /**
     * Speech began, at {@code at}: a voice agent stops talking over its caller here. Sent whether or not the speech
     * turns out to have words in it.
     *
     * @throws IllegalArgumentException for a time that is negative or not finite
     */
    record SpeechStarted(double at) implements ListenEvent {
        public SpeechStarted { Times.at(at, "at"); }
    }

    /**
     * The best guess at what is being said, from {@code start} to {@code end}: its words agreed by two guesses in a row
     * first, then the latest guess's. For a caption; the next Partial, or the Final, may say it differently. A caller
     * that falls behind is given only the latest.
     *
     * @throws IllegalArgumentException for a time that is negative or not finite, or an end before the start
     */
    record Partial(String text, double start, double end) implements ListenEvent {
        public Partial {
            Objects.requireNonNull(text, "text");
            Times.span(start, end);
        }
    }

    /**
     * What was said from {@code start} to {@code end}, settled: its words timed from the start of the stream, as
     * {@link #start} and {@link #end} are. Every Final is given, unless the caller falls so far behind that the stream
     * fails ({@link Failed}). Only a Final that ends a turn ({@code endOfSpeech}) may have empty text: for a turn whose
     * speech had no words in it (a cough), or whose words a window cut or a finish() settled already. Elsewhere, audio
     * with no words in it gives no Final.
     *
     * @param endOfSpeech true where the speaker stopped for {@link ListenOptions#endpointingMs}: their turn is over.
     *                    False where it was cut for the model's window, in a long stretch of speech, or settled by
     *                    {@link TranscriptionStream#finish()}
     * @throws IllegalArgumentException for a time that is negative or not finite, or an end before the start
     */
    record Final(Transcription transcription, double start, double end, boolean endOfSpeech) implements ListenEvent {
        public Final {
            Objects.requireNonNull(transcription, "transcription");
            Times.span(start, end);
        }
    }

    /**
     * Speech stopped, at {@code at}: the start of the silence after it. A {@link Final} with {@code endOfSpeech} follows
     * if the silence lasts for {@link ListenOptions#endpointingMs}; speech may start again before then.
     *
     * @throws IllegalArgumentException for a time that is negative or not finite
     */
    record SpeechEnded(double at) implements ListenEvent {
        public SpeechEnded { Times.at(at, "at"); }
    }

    /**
     * The stream failed, and this is its last event: the model failed ({@link ModelFailedException}), the
     * transcription fell too far behind the audio to keep it, the callback fell too far behind the events (a thousand
     * waiting for it), or the caller's own callback or {@link ListenOptions#onProgress} listener threw ({@code error} is
     * what it threw). Audio fed afterwards is ignored, and {@link TranscriptionStream#finish()}'s futures fail with
     * {@code error}, those asked for before and after alike.
     */
    record Failed(Throwable error) implements ListenEvent {
        public Failed { Objects.requireNonNull(error, "error"); }
    }
}
