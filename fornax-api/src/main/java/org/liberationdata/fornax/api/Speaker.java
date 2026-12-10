package org.liberationdata.fornax.api;

import org.liberationdata.fornax.api.internal.Requests;
import org.liberationdata.fornax.api.internal.Resampling;

/**
 * A model that speaks text ({@link Capability#SPEECH}). Thread-safe; one speech at a time per model, so calls wait their
 * turn.
 *
 * <p>A voice is one of the model's own (Kokoro's {@code af_heart}, {@code am_adam}, ...), or null for its default. An
 * OpenAI voice name ({@code alloy}, {@code nova}, ...), which OpenAI's clients send by default, gets the model's default
 * too, unless the model has a voice by that name. A voice the model hasn't is refused with the ones it has, which is how
 * to find them.
 */
public interface Speaker extends Model {

    /** The text, spoken in the model's default voice at its own pace. */
    default Speech speak(String text) { return speak(text, null, 0); }

    /** The text, spoken in this voice (null for the model's default) at its own pace. */
    default Speech speak(String text, String voice) { return speak(text, voice, 0); }

    /**
     * The text, spoken in this voice (null for the model's default) at this speed: from 0.25 to 4 times its pace, or 0
     * for the model's own (most speech models take only that, and ignore another).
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
}
