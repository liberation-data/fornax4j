package org.liberationdata.fornax.api;

import java.util.Objects;

/**
 * One of a speech model's own voices, as {@link ModelInfo#voices()} lists them, in-process and from a Fornax4j Server
 * alike: so that a client can offer a choice of voice without loading the model, or speaking with it to be refused.
 *
 * <p>{@code language} and {@code gender} are what the model says of the voice, never a guess: each is null where it
 * doesn't say, as many speech models' voices are plain names. Kokoro's names say both (its {@code af_heart} is
 * American English, female; {@code bm_george} British English, male).
 *
 * @param id       the voice's name, what {@link Speaker#speak(String, String)} takes as its {@code voice}
 * @param language its language and region as a BCP 47 tag ({@code en-US}, {@code en-GB}, {@code ja-JP}), or null
 *                 where the model doesn't say
 * @param gender   {@code "female"} or {@code "male"}, or null where the model doesn't say
 */
public record Voice(String id, String language, String gender) {
    public Voice {
        Objects.requireNonNull(id, "id");
    }
}
