package org.fornax4j.api;

import org.fornax4j.api.internal.Requests;
import org.fornax4j.api.internal.Resampling;
import org.fornax4j.api.internal.SpeechStream;

import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * A model that speaks text ({@link Capability#SPEECH}). Thread-safe; one speech at a time per model, so calls wait their
 * turn.
 *
 * <p>A voice is one of the model's own (Kokoro's {@code af_heart}, {@code am_adam}, ...), or null for its default. An
 * OpenAI voice name ({@code alloy}, {@code nova}, ...), which OpenAI's clients send by default, gets the model's default
 * too, unless the model has a voice by that name. A voice the model hasn't is refused with the ones it has, which is how
 * to find them.
 *
 * <p>{@link #speakAsync} streams it: the text is spoken a sentence at a time, each given as it is made, so that a
 * conversation's first words play while the rest is still being made.
 */
public interface Speaker extends Model {

    /** The text, spoken in the model's default voice at its own pace. */
    default Speech speak(String text) { return speak(text, null, 0); }

    /** The text, spoken in this voice (null for the model's default) at its own pace. */
    default Speech speak(String text, String voice) { return speak(text, voice, 0); }

    /**
     * The text, spoken in this voice (null for the model's default) at this speed: from 0.25 to 4 times its pace, or 0
     * for the model's own. A speed is never ignored: Kokoro paces itself to it, and another model's speech is stretched
     * to it, keeping its pitch; {@link Speech#speedMethod()} says which.
     *
     * @throws IllegalArgumentException before anything is sent or loaded, for blank text, text longer than 4096
     *         characters (split it, as for OpenAI's speech), or with a NUL in it, a speed outside 0.25 to 4 (other than 0),
     *         or a voice that names a file ({@code @clip.wav}) or has a NUL in it; and, once the model is loaded, for a
     *         voice the model hasn't (any but an OpenAI one, for a model that has no voices)
     * @throws ModelFailedException if the model failed part-way, usually on the GPU: not the request's fault, so not to
     *         be sent again as it is; the same message in-process and from a server. The next call loads the model
     *         again, unless the device was lost ({@link ModelFailedException#deviceLost()})
     * @throws ServerRefusedException from a Fornax4j Server that refuses the key (a 401 or 403): not tried again
     * @throws ServerFailedException from a Fornax4j Server that fails the request otherwise, its words its own
     * @throws UnexpectedReplyException from a Fornax4j Server that answers with something that isn't speech (a WAV)
     * @throws ServerUnreachableException for a Fornax4j Server that can't be reached, or is lost during the call
     */
    Speech speak(String text, String voice, float speed);

    /**
     * {@link #speak(String, String, float)}, at this sample rate: from 8 to 48 kHz (for telephony, say, or a browser's
     * audio context), or 0 for the model's own. The speech is resampled (band-limited, so it doesn't alias) and is the
     * same samples in-process and from a Fornax4j Server, which resamples it before sending it.
     *
     * @throws IllegalArgumentException as {@link #speak(String, String, float)} does, and for a rate outside 8000 to
     *         48000 other than 0, before anything is sent or loaded
     */
    default Speech speak(String text, String voice, float speed, int sampleRate) {
        Requests.speechRate(sampleRate);
        return Resampling.speech(speak(text, voice, speed), sampleRate);
    }

    /**
     * The text, spoken as {@link #speak(String, String, float, int)} speaks it, a piece at a time, each given to
     * {@code onChunk} as soon as it is spoken, off the calling thread: so that, for a voice agent, the first sentence
     * plays while the rest is still being made. The pieces are the text's sentences, and a first sentence over 60 characters is
     * cut at its first clause at least 15 characters in, so that the first chunk comes quickly; each chunk says the piece it
     * speaks ({@link SpeechChunk#text()}) and which piece it is, of how many ({@link SpeechChunk#progress()}, for a
     * caller to show how far it has got), and every chunk of a call has the same rate. A model speaks each piece on its
     * own, so a sentence may not run into the next quite as it would in one call.
     *
     * <p>Every call is checked as {@link #speak(String, String, float, int)} checks it, here, before anything is spoken;
     * then each piece is spoken by that method, one after another, so every {@code Speaker} streams, a plugin's or a
     * test's own included. A Fornax4j Server's client streams through the server instead ({@code stream_format: "sse"}).
     *
     * <p>Cancelling the future stops the speech: once {@code cancel} has returned, {@code onChunk} is called no more (a
     * voice agent whose user talks over it can stop at once, and play nothing more); the piece being spoken is dropped,
     * and no other is started. The future completes after the last chunk, or fails with what
     * {@link #speak(String, String, float, int)} throws, with the exception itself rather than a wrapper; an exception
     * {@code onChunk} throws fails it with that exception, and stops the speech.
     *
     * @param onChunk takes each chunk, in order and one at a time; quickly, as a cancel waits for a chunk being given to
     *                be taken: hand it on to a player and return
     * @throws IllegalArgumentException before anything is sent or loaded, as {@link #speak(String, String, float, int)}
     *         throws it: blank text, more than 4096 characters, a NUL, a speed outside 0.25 to 4 (other than 0), a
     *         rate outside 8000 to 48000 (other than 0), or a voice that names a file
     * @throws NullPointerException for a null {@code onChunk}
     */
    default CompletableFuture<Void> speakAsync(String text, String voice, float speed, int sampleRate,
            Consumer<SpeechChunk> onChunk) {
        return SpeechStream.speak(this, text, voice, speed, sampleRate, onChunk);
    }
}
