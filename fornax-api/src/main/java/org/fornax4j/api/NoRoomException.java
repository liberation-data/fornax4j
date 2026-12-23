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
        super(message, cause);
        this.pinCapBytes = pinCapBytes;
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

    /** The bytes free for it (of the pin cap, for a pin refused by that): never negative. */
    public long available() { return available; }

    /**
     * The whole memory budget it was refused within, in bytes; -1 where not known: a server that didn't say, as one with
     * rules about models doesn't when some of the models holding the memory are ones its caller may not see, since with
     * {@link #available()} and the {@link #holders()} it would add up to what those hold.
     */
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
     * for any other refusal, or from a server that didn't say (one that hides some of the holders from its caller, as
     * for {@link #budgetBytes()}).
     */
    public long pinCapBytes() { return pinCapBytes; }

    /**
     * The models holding the memory, largest first, pinned ones included; none from a server that didn't say. From a
     * server with rules about models, only those its caller may see, as its listing has them.
     */
    public List<Holder> holders() { return List.of(holders); }
}
