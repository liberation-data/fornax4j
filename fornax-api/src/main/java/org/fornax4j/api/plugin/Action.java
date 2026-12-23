package org.fornax4j.api.plugin;

import java.util.Objects;

/**
 * What a caller asks of a model, as an {@link AccessPolicy} decides on it and a record ({@link Event}) holds it: asked
 * once the model's name is resolved to its files, and before any is downloaded, loaded or read.
 *
 * <p>A later release may add components at the end. Read it by its accessors, and build one (in a plugin's tests) with
 * a constructor kept for older code; deconstructing it with a record pattern, or calling its canonical constructor,
 * may need changing when one is added.
 *
 * <p>Every kind reaches {@code decide}, for requests and for the server's own callers ({@code (server)},
 * {@code (plugin NAME)}) alike: a listing asks {@code info} for each model it lists, a start with models asks
 * {@code load}, and so on, so a policy answers each kind, not only {@code run}. A request's load of a model the server
 * keeps pinned, and that isn't pinned, loaded and well now, asks {@code pin} as {@code (server)}, with the request's
 * id and a call id of its own: the pin is the server's setting, and one refused leaves the request's load of the model
 * without it. Each value of {@code kind} and {@code use} below is one this server gives; a later release can add one, so a policy should refuse a value it
 * doesn't know rather than allow it:
 *
 * <pre>{@code
 * (caller, action) -> switch (action.kind()) {
 *     case "info", "estimate" -> Decision.allow();   // a listing, a size worked out
 *     case "run", "load", "pin", "unpin", "unload", "download", "cancel" ->
 *             mayUse(caller, action.model()) ? Decision.allow() : Decision.refuse("not this model");
 *     default -> Decision.refuse("not a kind this policy knows");
 * }
 * }</pre>
 *
 * @param kind    what is asked: {@code run} (a call on it), {@code load}, {@code pin}, {@code unpin}, {@code unload},
 *                {@code download}, {@code cancel} (a download), {@code estimate}, or {@code info} (what its files say
 *                of it, for a listing)
 * @param use     what the model is used as, for every kind: one of {@code chat}, {@code embedding}, {@code rerank},
 *                {@code image}, {@code video}, {@code speech}, {@code transcription}, {@code song}, {@code detection}
 *                or {@code stems} (the lower-case names of {@link org.fornax4j.api.Capability}'s values that a model
 *                is resolved for: an image edit is {@code image}, a {@code POST /v1/decide} or a vision call
 *                {@code chat}); null for files run beside a model (a text encoder, a voice detector), which are always
 *                a {@code run}
 * @param model   the model's id, as {@code GET /v1/models} lists it (a catalogue alias's catalogue id, a reference, a
 *                path); for files run beside a model, their name
 * @param sha256  the SHA-256 of the model's main file, 64 lower-case hex digits: the Hub's, for a file it keeps in LFS,
 *                downloaded or not (a download whose bytes don't match it is refused, so it is what is then on disk);
 *                for any other file on disk, worked out from its bytes. Null for a main file the Hub keeps in git that
 *                isn't downloaded yet, which is decided on again, with its SHA-256, once it is and before it is opened;
 *                and for a file whose bytes can't be read
 * @param request the id of the request it is for, as its record has it ({@link Event#request}); never null as the
 *                server gives it: for the server's own work and a plugin's start, the id of that call of its own
 * @param call    the id of the call it is decided for, the same id that call's record has ({@link Event#call}), so a
 *                policy that keeps its own account of what it allowed can settle each call's outcome against its own
 *                decisions, even when several calls under one request, by one caller, decide the same action at once.
 *                Never null as the server gives it. A random UUID, as request ids are, never a counter, so ids kept
 *                across a restart don't repeat. For a request's own call it is the request's id; a call run later or
 *                beside it under the same request (a video's clip, a saved pin decided as {@code (server)}) has an id of
 *                its own, and keeps its request's as {@code request}
 */
public record Action(String kind, String use, String model, String sha256, String request, String call) {
    public Action {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(model, "model");
    }

    /** An action decided for its request's own call: {@code call} is {@code request}. */
    public Action(String kind, String use, String model, String sha256, String request) {
        this(kind, use, model, sha256, request, request);
    }
}
