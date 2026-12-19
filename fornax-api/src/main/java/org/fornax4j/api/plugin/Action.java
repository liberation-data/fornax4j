package org.fornax4j.api.plugin;

import java.util.Objects;

/**
 * What a caller asks of a model, as an {@link AccessPolicy} decides on it and a record ({@link Event}) holds it: asked
 * once the model's name is resolved to its files, and before any is downloaded, loaded or read.
 *
 * @param kind    what is asked: {@code run} (a call on it; {@code use} says which), {@code load}, {@code pin},
 *                {@code unpin}, {@code unload}, {@code download}, {@code cancel} (a download), {@code estimate}, or
 *                {@code info} (what its files say of it, for a listing)
 * @param use     for a run, what the call does ({@code chat}, {@code embedding}, {@code image}, ... as
 *                {@code GET /v1/models} names capabilities); null for files run beside a model (a text encoder, a
 *                voice detector) and for the other kinds
 * @param model   the model's id, as {@code GET /v1/models} lists it (a catalogue alias's catalogue id, a reference, a
 *                path); for files run beside a model, their name
 * @param sha256  the SHA-256 of the model's main file, 64 lower-case hex digits, where it is on disk and known; else null
 *                (a file not downloaded yet, which is decided on again once it is)
 * @param request the id of the request it is for, as its record has it ({@link Event#request}); null for none
 */
public record Action(String kind, String use, String model, String sha256, String request) {
    public Action {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(model, "model");
    }
}
