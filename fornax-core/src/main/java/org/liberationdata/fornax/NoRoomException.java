package org.liberationdata.fornax;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * {@link ModelPool} won't load a model: it doesn't fit, and making room would mean unloading a model it may not unload
 * (one in use, or pinned), or going over the budget would leave the machine less free memory than the pool's floor. Or,
 * for a pin, the pinned models would be over the pool's pin cap. Nothing was unloaded for it, unless unloading idle
 * models gave the machine back less memory than the pool counted on, which it checks once they are gone.
 * <p>
 * It isn't a failure of the model or the request: the same request goes through once memory is freed, by unloading or
 * unpinning a model, or by raising the budget. So its message says how much is needed, how much is free and which models
 * hold the rest, pinned ones included, and the same figures are here for a caller that shows them its own way (a server's
 * 409). An IllegalStateException, as {@link NotEnoughMemoryException} is: the pool's state, not the caller's argument,
 * is why.
 */
public final class NoRoomException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    /**
     * A model holding some of the pool's memory when the load was refused.
     * @param bytes  what it is counted for: its size, or its reservation while it loads
     * @param pinned whether it is pinned, so that only an unpin or an unload frees it
     * @param inUse  whether a lease holds it, so that it is freed only once that lease is closed
     */
    public record Holder(String key, long bytes, boolean pinned, boolean inUse) implements Serializable {
        private static final long serialVersionUID = 1L;

        /** "llama-8b (pinned, 9 GB)": how the message names it. */
        String said() { return key + " (" + (pinned ? "pinned" : inUse ? "in use" : "loaded") + ", " + gb(bytes) + ")"; }
    }

    private final String key;
    private final long needed, available, budget, floor;
    /** An array, not a List, so that the exception stays serializable as an exception should. */
    private final Holder[] holders;

    NoRoomException(String message, String key, long needed, long available, long budget, long floor, List<Holder> holders) {
        super(message);
        this.key = key;
        this.needed = needed;
        this.available = available;
        this.budget = budget;
        this.floor = floor;
        this.holders = holders.toArray(Holder[]::new);
    }

    /** The pool key of the model refused. */
    public String key() { return key; }

    /** The bytes the model needs: its size as the pool was given it. */
    public long needed() { return needed; }

    /** The bytes of the budget free for it (of the pin cap, for a pin refused by that): never negative. */
    public long available() { return available; }

    /** The pool's budget, in bytes. */
    public long budget() { return budget; }

    /** The free memory, in bytes, that the pool leaves the rest of the machine. */
    public long floor() { return floor; }

    /** The models holding the pool's memory, largest first, pinned ones included. */
    public List<Holder> holders() { return List.of(holders); }

    /**
     * This refusal as fornax-api's callers are told it, in-process and by a server alike: the models named by their ids
     * rather than their pool keys ({@code CHAT:qwen3-4b} is {@code qwen3-4b}), in the message and the holders, with this
     * as its cause.
     */
    public org.liberationdata.fornax.api.NoRoomException told() {
        List<String> keys = new ArrayList<>();
        keys.add(key);
        for (Holder h : holders) keys.add(h.key());
        keys.sort(Comparator.comparingInt(String::length).reversed());   // a key inside a longer one is replaced after it
        String message = getMessage();
        for (String k : keys) message = message.replace(k, id(k));
        List<org.liberationdata.fornax.api.NoRoomException.Holder> told = new ArrayList<>();
        for (Holder h : holders)
            told.add(new org.liberationdata.fornax.api.NoRoomException.Holder(id(h.key()), h.bytes(), h.pinned(), h.inUse()));
        return new org.liberationdata.fornax.api.NoRoomException(message, id(key), needed, available, told, this);
    }

    /** The model's id in its pool key ({@link LocalModels#key}: its use, a colon, its id), or the key if it has none. */
    static String id(String key) { return key.substring(key.indexOf(':') + 1); }

    /**
     * Bytes as the message says them, in GiB as {@code --budget-gb} counts them, so that a 24 GB budget reads "24 GB":
     * one decimal, none when it is whole.
     */
    static String gb(long bytes) {
        String s = String.format(Locale.ROOT, "%.1f", bytes / (double) (1L << 30));
        return (s.endsWith(".0") ? s.substring(0, s.length() - 2) : s) + " GB";
    }

    /** "a (pinned, 9 GB), b (loaded, 8.9 GB) hold it", or "" when nothing does. */
    static String held(List<Holder> holders) {
        if (holders.isEmpty()) return "";
        return ": " + String.join(", ", holders.stream().map(Holder::said).toList())
                + (holders.size() == 1 ? " holds it" : " hold it");
    }
}
