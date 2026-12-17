package org.fornax4j;

/**
 * {@link ModelPool} was asked for a model that is already loaded ({@link ModelPool.Admission#EXISTING}), and it isn't:
 * it was never loaded, or was unloaded, perhaps while the request waited behind the unload. Nothing was loaded for it. A
 * host that loads models only when told to (a desktop app sharing the machine) asks this way, so that no request
 * quietly loads a large model: the caller loads it first, explicitly, and asks again.
 * <p>
 * It is fornax-api's {@link org.fornax4j.api.NotLoadedException}, so that fornax-api's callers get the same type
 * in-process as from a server's 409, as {@link NoRoomException} is fornax-api's. As the pool throws it, its
 * {@link #model()} is the pool key its message names; {@link #told} names the model by id, as fornax-api's callers are
 * told it.
 */
public final class NotLoadedException extends org.fornax4j.api.NotLoadedException {
    private static final long serialVersionUID = 1L;

    private final String key;

    /**
     * For the model by this pool key, whose load would take {@code sizeBytes}: thrown by the pool, and by a host that
     * refuses a call before it waits its turn (Fornax4j Server's video jobs), so that both say it alike.
     */
    public NotLoadedException(String key, long sizeBytes) {
        this(key + " is not loaded; load it first (it needs " + NoRoomException.gb(sizeBytes) + ")", key, key, sizeBytes,
                null);
    }

    private NotLoadedException(String message, String key, String model, long sizeBytes, Throwable cause) {
        super(message, model, sizeBytes);
        this.key = key;
        if (cause != null) initCause(cause);
    }

    /** The model's pool key. */
    public String key() { return key; }

    /**
     * This refusal of a pool keyed by {@link LocalModels#key} as fornax-api's callers are told it, in-process and by a
     * server alike: the model named by its id rather than its pool key ({@code SPEECH:kokoro} is {@code kokoro}), in
     * the message and {@link #model()}, with this as its cause. Still one of these, with the same {@link #key()}, so a
     * catch of fornax-core's type takes it too. One told already is given as it is.
     */
    public NotLoadedException told() {
        if (!key.equals(model())) return this;   // told already: an id may have a colon of its own
        String id = NoRoomException.id(key);
        return new NotLoadedException(getMessage().replace(key, id), key, id, sizeBytes(), this);
    }
}
