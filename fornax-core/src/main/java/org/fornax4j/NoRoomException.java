package org.fornax4j;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * {@link ModelPool} won't load a model: making room would mean unloading a model it may not unload (one in use, or
 * pinned), as loading it would leave the machine less free memory than the pool's floor, within the budget or over it (on a Mac, only over it),
 * or go over the budget where it may not, or at all while macOS says its memory is under pressure. Or, for a pin, the pinned models would be over the pool's pin cap. Nothing
 * was unloaded for it, unless unloading idle models gave the machine back less memory than the pool counted on, which
 * it checks once they are gone.
 * <p>
 * It isn't a failure of the model or the request: the same request goes through once memory is freed, by unloading or
 * unpinning a model, or by raising the budget. So its message says how much is needed, how much is free and which models
 * hold the rest, pinned ones included, and the same figures are here for a caller that shows them its own way (a server's
 * 409). An IllegalStateException, as {@link NotEnoughMemoryException} is: the pool's state, not the caller's argument,
 * is why.
 * <p>
 * It is fornax-api's {@link org.fornax4j.api.NoRoomException}, so that fornax-api's callers get the same
 * type in-process as from a server's 409, for a call's load as for {@code Fornax.load} or {@code pin}. As the pool
 * throws it, its {@link #model()} and {@link #holders()} are the pool keys its message names; {@link #told} names them
 * by id, as fornax-api's callers are told it.
 */
public final class NoRoomException extends org.fornax4j.api.NoRoomException {
    private static final long serialVersionUID = 1L;

    private final String key;
    private final long budget, floor;

    /** @param holders by their pool keys, as {@link #model()} is the key */
    NoRoomException(String message, String key, long needed, long available, long budget, long floor, List<Holder> holders) {
        this(message, key, needed, available, budget, floor, -1, holders);
    }

    /**
     * With the pin cap, for a pin refused for it, whose {@code available} is what is left of the cap.
     * @param pinCap the pool's pin cap ({@link #pinCapBytes}); -1 for a refusal that isn't the pin cap's
     */
    NoRoomException(String message, String key, long needed, long available, long budget, long floor, long pinCap,
                    List<Holder> holders) {
        this(message, key, key, needed, available, budget, floor, -1, pinCap, holders, null);
    }

    private NoRoomException(String message, String key, String model, long needed, long available, long budget,
                            long floor, int maxContextLength, long pinCap, List<Holder> holders, Throwable cause) {
        super(message, model, needed, available, budget, maxContextLength, pinCap, holders, cause);
        this.key = key;
        this.budget = budget;
        this.floor = floor;
    }

    /** The pool key of the model refused. */
    public String key() { return key; }

    /** The pool's budget, in bytes. */
    public long budget() { return budget; }

    /** The free memory, in bytes, that the pool leaves the rest of the machine. */
    public long floor() { return floor; }

    /**
     * This refusal of a pool keyed by {@link LocalModels#key} as fornax-api's callers are told it, in-process and by a
     * server alike: the models named by their ids rather than their pool keys ({@code CHAT:qwen3-4b} is
     * {@code qwen3-4b}), in the message, {@link #model()} and the holders, with this as its cause. Still one of these,
     * with the same {@link #key()}, so a catch of fornax-core's type takes it too. One told already is given as it is.
     */
    public NoRoomException told() {
        if (!key.equals(model())) return this;   // told already: an id may have a colon of its own
        List<String> keys = new ArrayList<>();
        keys.add(key);
        for (Holder h : holders()) keys.add(h.id());
        keys.sort(Comparator.comparingInt(String::length).reversed());   // a key inside a longer one is replaced after it
        String message = getMessage();
        for (String k : keys) message = message.replace(k, id(k));
        List<Holder> told = holders().stream().map(h -> new Holder(id(h.id()), h.bytes(), h.pinned(), h.inUse())).toList();
        return new NoRoomException(message, key, id(key), needed(), available(), budget, floor, maxContextLength(),
                pinCapBytes(), told, this);
    }

    /**
     * This refusal of a language model's load or pin with the window it was trained for ({@link #maxContextLength}),
     * which the pool doesn't know: as it is for none (0 or less), else the same refusal, keyed the same, with this as
     * its cause.
     */
    public NoRoomException withMaxContextLength(int window) {
        if (window <= 0 || window == maxContextLength()) return this;
        return new NoRoomException(getMessage(), key, model(), needed(), available(), budget, floor, window,
                pinCapBytes(), holders(), this);
    }

    /** The model's id in its pool key ({@link LocalModels#key}: its use, a colon, its id), or the key if it has none. */
    static String id(String key) { return key.substring(key.indexOf(':') + 1); }

    /**
     * Bytes as the message says them, in GiB as {@code --budget-gb} counts them, so that a 24 GB budget reads "24 GB":
     * one decimal, none when it is whole. Public for a server's own words about such a refusal.
     */
    public static String gb(long bytes) {
        String s = String.format(Locale.ROOT, "%.1f", bytes / (double) (1L << 30));
        return (s.endsWith(".0") ? s.substring(0, s.length() - 2) : s) + " GB";
    }

    /** "llama-8b (pinned, 9 GB)": how the message names a holder. */
    static String said(Holder h) {
        return h.id() + " (" + (h.pinned() ? "pinned" : h.inUse() ? "in use" : "loaded") + ", " + gb(h.bytes()) + ")";
    }

    /**
     * "a (pinned, 9 GB), b (loaded, 8.9 GB) hold it", or "" when nothing does. Public so that a host that names fewer
     * holders than the pool did (a server leaving out models its caller may not know of) finds the part to say again.
     */
    public static String held(List<Holder> holders) {
        if (holders.isEmpty()) return "";
        return ": " + String.join(", ", holders.stream().map(NoRoomException::said).toList())
                + (holders.size() == 1 ? " holds it" : " hold it");
    }
}
