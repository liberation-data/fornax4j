package org.fornax4j.server;

import com.sun.net.httpserver.HttpExchange;
import org.fornax4j.api.Speech;
import org.fornax4j.api.SpeedMethod;
import org.fornax4j.api.internal.SpeechStream;
import org.fornax4j.api.internal.Wav;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Base64;
import java.util.function.BiConsumer;

/**
 * Where a streamed speech reply ({@code stream_format}) goes, one implementation per encoding, so that each owns all
 * of its reply: its status and headers, how a piece is written, how the reply ends and what a failure does once the
 * status is out. Kept apart because the rules differ where they meet: an SSE stream can still tell its client of a
 * failure (an error event), a raw one can't, and must be cut off unended rather than end as if whole.
 *
 * <p>The caller {@link #start}s it with the first piece's speech, when the rate is known, so that a request that fails
 * before then gets an error status; then {@link #piece} for each piece, {@link #end}, and {@link #close} whatever
 * happened. After a failure once started, the caller hands it to {@link #fail}.
 */
sealed interface SpeechSink extends AutoCloseable {
    /**
     * The status and headers, sent (or, for SSE, sent with the first event), with the rate the speech is at in
     * {@link SpeechStream#SAMPLE_RATE_HEADER}, exposed to a page from an allowed origin ({@code --cors}): CORS hides a
     * header not exposed.
     */
    void start(HttpExchange ex, int sampleRate, SpeedMethod method) throws IOException;

    /**
     * One piece's speech, the text it speaks, and which piece it is ({@code piece}, from 1) of how many
     * ({@code pieces}): how far the speech has got, for an encoding with somewhere to say it.
     */
    void piece(Speech speech, String text, int piece, int pieces) throws IOException;

    /** The end of a whole reply. */
    void end() throws IOException;

    /**
     * A failure after {@link #start}: true if the client has been told of it in the reply; false if the caller must
     * throw it as it is; or throws what the reply must end with instead.
     */
    boolean fail(Throwable failure);

    @Override void close();

    /**
     * The headers every encoding's reply has: its rate, and how its speed was made ({@link SpeedMethod#HEADER}), the
     * same for every piece of a request, as one model speaks them all at one speed.
     */
    private static void rate(HttpExchange ex, int sampleRate, SpeedMethod method) {
        ex.getResponseHeaders().set(SpeechStream.SAMPLE_RATE_HEADER, String.valueOf(sampleRate));
        if (method != null) ex.getResponseHeaders().set(SpeedMethod.HEADER, method.wire());
        ex.getResponseHeaders().set("Access-Control-Expose-Headers", SpeechStream.SAMPLE_RATE_HEADER + ", " + SpeedMethod.HEADER);
    }

    /**
     * {@code stream_format: "sse"}: OpenAI's speech events, {@code data: {"type": "speech.audio.delta", "audio": ...}}
     * of base64 16-bit little-endian mono PCM, with Fornax4j's own beside OpenAI's fields (which OpenAI's clients pass
     * over): {@code text}, the piece it speaks, {@code piece} and {@code pieces}, which piece it is of how many, and
     * {@code speed_method} ({@link SpeedMethod#wire()}); then
     * {@code {"type": "speech.audio.done"}}. No {@code [DONE]}: OpenAI's speech stream has none. A failure once started
     * is an error event, as a chat stream's is; an Error is thrown on and the stream closed without one, as chat's is.
     */
    final class Events implements SpeechSink {
        private final Runnable onGone;
        private final BiConsumer<Sse, RuntimeException> streamError;
        private Sse sse;

        /**
         * {@code onGone} runs when a write finds the client gone; {@code streamError} sends a failure's error event
         * (the server's, so that SSE replies report failures one way).
         */
        Events(Runnable onGone, BiConsumer<Sse, RuntimeException> streamError) {
            this.onGone = onGone;
            this.streamError = streamError;
        }

        @Override public void start(HttpExchange ex, int sampleRate, SpeedMethod method) {
            rate(ex, sampleRate, method);
            sse = new Sse(ex, onGone);
        }

        @Override public void piece(Speech speech, String text, int piece, int pieces) {
            String audio = Base64.getEncoder().encodeToString(Wav.pcm16le(speech.samples()));
            sse.data(speech.speedMethod() == null
                    ? Json.obj("type", "speech.audio.delta", "audio", audio, "text", text, "piece", piece, "pieces", pieces)
                    : Json.obj("type", "speech.audio.delta", "audio", audio, "text", text, "piece", piece, "pieces", pieces,
                            "speed_method", speech.speedMethod().wire()));
        }

        @Override public void end() { sse.data(Json.obj("type", "speech.audio.done")); }

        @Override public boolean fail(Throwable failure) {
            if (!(failure instanceof RuntimeException e) || sse.abandon()) return false;
            streamError.accept(sse, e);
            return true;
        }

        @Override public void close() { if (sse != null) sse.close(); }
    }

    /**
     * {@code stream_format: "audio"}: the raw bytes, chunked. As 16-bit PCM ({@code audio/pcm}, OpenAI's {@code pcm}),
     * or as a WAV whose length isn't known ({@link Wav#streamedHeader}), then its samples, stereo as the whole WAV is,
     * so that the bytes are those that WAV would have but for its two sizes. A failure once started cuts the reply off
     * unended ({@link Base64Json.Cut}), whatever it is: the exchange's close would end the chunks as if the speech were
     * whole, and a client must never take a cut reply for that.
     */
    final class Raw implements SpeechSink {
        private final Runnable onGone;
        private final boolean wav;
        private OutputStream out;

        /** {@code onGone} runs when a write finds the client gone; {@code wav} for a WAV, else PCM. */
        Raw(Runnable onGone, boolean wav) {
            this.onGone = onGone;
            this.wav = wav;
        }

        @Override public void start(HttpExchange ex, int sampleRate, SpeedMethod method) throws IOException {
            rate(ex, sampleRate, method);
            ex.getResponseHeaders().set("Content-Type", wav ? "audio/wav" : "audio/pcm");
            // as an SSE stream's (EventStream): never stored, and not held back or recompressed by a proxy
            ex.getResponseHeaders().set("Cache-Control", "no-store, no-transform");
            ex.getResponseHeaders().set("X-Accel-Buffering", "no");
            ex.sendResponseHeaders(200, 0);
            out = ex.getResponseBody();
            if (wav) out.write(Wav.streamedHeader(sampleRate, 2));
        }

        /**
         * Throws a {@link Base64Json.Cut} for a write that fails (the client gone), once the work is stopped. The text
         * and the piece's number aren't sent: raw audio is nothing but samples, with nowhere to put them.
         */
        @Override public void piece(Speech speech, String text, int piece, int pieces) {
            try {
                if (!wav) out.write(Wav.pcm16le(speech.samples()));
                else {
                    byte[] whole = Wav.stereo16(speech);
                    out.write(whole, 44, whole.length - 44);   // its samples, without the header sent first
                }
                out.flush();
            } catch (IOException e) {
                onGone.run();
                throw new Base64Json.Cut(e);
            }
        }

        @Override public void end() throws IOException { out.close(); }   // the last chunk: the speech is whole

        @Override public boolean fail(Throwable failure) { throw new Base64Json.Cut(failure); }   // handle logs it

        /** Nothing: a cut reply's exchange must be left open, and a whole one has been closed by {@link #end}. */
        @Override public void close() {}
    }
}
