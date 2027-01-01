package org.fornax4j.api;

import java.io.Serializable;
import java.util.List;

/**
 * A model won't load in the memory there is now: it doesn't fit in the memory budget, or would leave the machine less
 * free memory than the floor kept for the rest of it, or, for a pin, the pinned models would be over the pin cap.
 * Nothing was unloaded for it. In-process, or a Fornax4j Server's 409 ({@code insufficient_memory}).
 *
 * <p>It isn't a failure of the model or the request: the same call goes through once memory is freed, by unloading or
 * unpinning a model ({@link Fornax#unload}, {@link Fornax#unpin}), so its message says what the model needs, what is
 * free and which models hold the rest, pinned ones included, and the same figures are here for a caller that shows
 * them its own way: a UI that offers to unload the models {@link #holders()} names. An {@link IllegalStateException}:
 * the memory's state, not the caller's argument, is why.
 */
public class NoRoomException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    /** {@link #limit()} for a refusal by the memory budget, the machine's free-memory floor kept. */
    public static final String BUDGET = "budget";
    /** {@link #limit()} for a pin refused because the pinned models with it would be over the pin cap. */
    public static final String PIN_CAP = "pin_cap";

    /**
     * A model holding some of the memory when the load was refused.
     *
     * @param id     its name, as {@link Fornax#models} lists it
     * @param bytes  what it holds: its resident bytes, or its reservation while it loads
     * @param pinned whether it is pinned, so that only an unpin or an unload frees it
     * @param inUse  whether a call is using it, so that it is freed only once that call is done
     */
    public record Holder(String id, long bytes, boolean pinned, boolean inUse) implements Serializable {
        private static final long serialVersionUID = 1L;
    }

    private final String model;
    private final long needed, available, budgetBytes;
    private final int maxContextLength;
    private final long pinCapBytes;
    private final String limit;
    /** An array, not a List, so that the exception stays serializable as an exception should. */
    private final Holder[] holders;

    /**
     * @param model     the model refused, by name
     * @param needed    the bytes it needs
     * @param available the bytes free for it: of the budget, or of the pin cap for a pin refused by that
     * @param holders   the models holding the memory, largest first
     */
    public NoRoomException(String message, String model, long needed, long available, List<Holder> holders) {
        this(message, model, needed, available, holders, null);
    }

    /** With the failure that said so: in-process, the pool's own, which names models by their pool keys. */
    public NoRoomException(String message, String model, long needed, long available, List<Holder> holders,
                           Throwable cause) {
        this(message, model, needed, available, -1, -1, holders, cause);
    }

    /**
     * @param budgetBytes      the whole memory budget it was refused within; -1 where not known
     * @param maxContextLength the longest context the model was trained for, where a load or pin of a language model
     *                         was refused: what a caller asking for a smaller context weighs its next size against
     *                         ({@link Fornax#estimate}); -1 where not known, or for a model that takes none
     */
    public NoRoomException(String message, String model, long needed, long available, long budgetBytes,
                           int maxContextLength, List<Holder> holders, Throwable cause) {
        this(message, model, needed, available, budgetBytes, maxContextLength, -1, holders, cause);
    }

    /**
     * @param pinCapBytes the pin cap, for a pin refused because the pinned models with it would be over that cap
     *                    (then {@code available} is what is left of the cap); -1 for a refusal that isn't the pin cap's
     */
    public NoRoomException(String message, String model, long needed, long available, long budgetBytes,
                           int maxContextLength, long pinCapBytes, List<Holder> holders, Throwable cause) {
        this(message, model, needed, available, budgetBytes, maxContextLength, pinCapBytes,
                pinCapBytes >= 0 ? PIN_CAP : BUDGET, holders, cause);
    }

    /**
     * @param limit what it was refused by: {@link #BUDGET} or {@link #PIN_CAP}, or a value a later server gives; null
     *              for one worked out from {@code pinCapBytes}, as a server from before {@code limit} is read
     */
    public NoRoomException(String message, String model, long needed, long available, long budgetBytes,
                           int maxContextLength, long pinCapBytes, String limit, List<Holder> holders, Throwable cause) {
        super(message, cause);
        this.pinCapBytes = pinCapBytes;
        this.limit = limit != null ? limit : pinCapBytes >= 0 ? PIN_CAP : BUDGET;
        this.model = model;
        this.needed = needed;
        this.available = available;
        this.budgetBytes = budgetBytes;
        this.maxContextLength = maxContextLength;
        this.holders = holders.toArray(Holder[]::new);
    }

    /** The model refused, by name; null from a server that didn't say. */
    public String model() { return model; }

    /** The bytes it needs; 0 from a server that didn't say. */
    public long needed() { return needed; }

    /**
     * The bytes free for it (of the pin cap, for a pin refused by that), never negative where said; -1 from a server
     * that didn't say, as one leaves it out for a caller its access policy doesn't let see the server's memory: not 0
     * free.
     */
    public long available() { return available; }

    /** The whole memory budget it was refused within, in bytes; -1 where not known (a server that didn't say). */
    public long budgetBytes() { return budgetBytes; }

    /**
     * The longest context the model was trained for, in tokens, for a load or pin of a language model refused
     * ({@code max_context_length} from a server); -1 where not known, or for a model that takes no context size.
     */
    public int maxContextLength() { return maxContextLength; }

    /**
     * The pin cap, in bytes, where this is a pin refused because the pinned models with it would be over the cap
     * ({@code pin_cap_bytes} from a server), so that a caller can tell that refusal from one for the budget: unpinning
     * a model, not unloading one, is what makes room for it, and {@link #available()} is what is left of the cap. -1
     * for any other refusal, or from a server that didn't say; {@link #limit()} tells the refusal.
     */
    public long pinCapBytes() { return pinCapBytes; }

    /**
     * What it was refused by, as a server's 409 says it in {@code limit}: {@link #BUDGET}, or {@link #PIN_CAP}, for which
     * unpinning a model, not unloading one, makes room. A later server may give another value, kept as it is. From a
     * server from before {@code limit}, worked out from {@link #pinCapBytes()}, which such a server gives for the pin cap
     * alone; a newer one may leave the figures out for a caller its access policy doesn't let see the server's memory,
     * so this, not whether {@link #pinCapBytes()} is known, tells a pin-cap refusal.
     */
    public String limit() { return limit; }

    /**
     * The models holding the memory, largest first, pinned ones included; none from a server that didn't say. From a
     * server with rules about models, only those its caller may see, as its listing has them.
     */
    public List<Holder> holders() { return List.of(holders); }
}
