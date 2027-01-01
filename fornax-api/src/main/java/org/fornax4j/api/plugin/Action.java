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
 * without it.
 *
 * <p>One kind is asked of the server rather than of a model: {@code observe}, with model {@code (server)}, asked once
 * per call that needs it: a {@code GET /health}, a {@code GET /v1/models/{id}/estimate}, and a request refused for
 * want of memory. It decides whether the caller may see what the server is doing now, which tells of its other
 * callers' work. Refused, or where the policy fails, the answer is the one it would be, with less in it, so a liveness
 * check and an estimate's "would it fit" keep answering: for a policy that hangs, once its time limit
 * ({@link AccessPolicy#TIME_LIMIT}, 5 s) is up, which is longer than a 1 s probe timeout such as Kubernetes' default.
 * What it covers is exactly:
 * <ul>
 *   <li>{@code GET /health}: it drops {@code gpu} (what runs and waits, and the last job), {@code budget}, each
 *       plugin's {@code url}, each device's {@code memory_total} and {@code memory_free}, its {@code label}
 *       then naming no memory, and {@code memory_checked_at}, when that memory was read;</li>
 *   <li>an estimate's server-wide totals: {@code budget_bytes}, {@code available_bytes}, {@code pin_cap_bytes} and
 *       {@code pinned_bytes};</li>
 *   <li>an {@code insufficient_memory} 409's totals, those of the four it has ({@code budget_bytes},
 *       {@code available_bytes}, {@code pin_cap_bytes}), its message quoting none of them: it keeps only the model's
 *       {@code id} and {@code pinned}, {@code needed_bytes}, {@code max_context_length}, {@code limit} and the
 *       {@code holders} listed, and adds {@code visible_holders_bytes}, the sum of the {@code resident_bytes} of the
 *       holders it lists (the pinned ones alone for {@code pin_cap}; those in use too for {@code budget}, so not
 *       strictly what unloading them would free), which the message quotes. It lists only the holders the caller may
 *       know of, so a hidden one's size isn't in that sum.</li>
 * </ul>
 * What stays visible to a caller refused it:
 * <ul>
 *   <li>whether a load fits: an estimate's {@code fits} and {@code pin_fits}, and a 409, always say so. One estimate
 *       asks up to 16 {@code context_length}s and gives each one's {@code memory_bytes} with them, so a single call
 *       narrows the free memory and the pin cap's room to one size step;</li>
 *   <li>a video job's own {@code queue_position};</li>
 *   <li>each device's {@code description}, such as its GPU's model, from which its total memory may be
 *       inferred;</li>
 *   <li>timings: detection's {@code waited_ms} and {@code loaded_ms}, and a stream's comment that its model is
 *       loading, which tell of other callers' use of a model.</li>
 * </ul>
 * Planned, not yet covered: the voice plugin's address on {@code GET /api/voice}, and the video routes' 429s' totals
 * of kept clips and their {@code Retry-After} timing.
 *
 * <p>Each value of {@code kind} and {@code use} below is one this server gives; a later release can add one, so a
 * policy should refuse a value it doesn't know rather than allow it. A policy written before {@code observe} that does
 * so gives its callers the reduced view:
 *
 * <pre>{@code
 * (caller, action) -> switch (action.kind()) {
 *     case "info", "estimate" -> Decision.allow();   // a listing, a size worked out
 *     case "run", "load", "pin", "unpin", "unload", "download", "cancel" ->
 *             mayUse(caller, action.model()) ? Decision.allow() : Decision.refuse("not this model");
 *     case "observe" -> isOperator(caller) ? Decision.allow() : Decision.refuse("not an operator");
 *     default -> Decision.refuse("not a kind this policy knows");
 * }
 * }</pre>
 *
 * @param kind    what is asked: {@code run} (a call on it), {@code load}, {@code pin}, {@code unpin}, {@code unload},
 *                {@code download}, {@code cancel} (a download), {@code estimate}, {@code info} (what its files say
 *                of it, for a listing), or {@code observe} (what the server is doing now, asked of {@code (server)})
 * @param use     what the model is used as, for every kind but {@code observe}: one of {@code chat},
 *                {@code embedding}, {@code rerank}, {@code image}, {@code video}, {@code speech},
 *                {@code transcription}, {@code song}, {@code detection} or {@code stems} (the lower-case names of
 *                {@link org.fornax4j.api.Capability}'s values that a model is resolved for: an image edit is
 *                {@code image}, a {@code POST /v1/decide} or a vision call {@code chat}); null for files run beside
 *                a model (a text encoder, a voice detector), which are always a {@code run}, and for an
 *                {@code observe}
 * @param model   the model's id, as {@code GET /v1/models} lists it (a catalogue alias's catalogue id, a reference, a
 *                path); for files run beside a model, their name; for an {@code observe}, {@code (server)}
 * @param sha256  the SHA-256 of the model's main file, 64 lower-case hex digits: the Hub's, for a file it keeps in LFS,
 *                downloaded or not (a download whose bytes don't match it is refused, so it is what is then on disk);
 *                for any other file on disk, worked out from its bytes. Null for a main file the Hub keeps in git that
 *                isn't downloaded yet, which is decided on again, with its SHA-256, once it is and before it is opened;
 *                for a file whose bytes can't be read; and for an {@code observe}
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
