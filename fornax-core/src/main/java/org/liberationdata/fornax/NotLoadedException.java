package org.liberationdata.fornax;

/**
 * {@link ModelPool} was asked for a model that is already loaded ({@link ModelPool.Admission#EXISTING}), and it isn't:
 * it was never loaded, or was unloaded, perhaps while the request waited behind the unload. Nothing was loaded for it. A
 * host that loads models only when told to (a desktop app sharing the machine) asks this way, so that no request
 * quietly loads a large model: the caller loads it first, explicitly, and asks again.
 */
public final class NotLoadedException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private final String key;
    private final long sizeBytes;

    /**
     * For the model by this pool key, whose load would take {@code sizeBytes}: thrown by the pool, and by a host that
     * refuses a call before it waits its turn (Fornax4j Server's video jobs), so that both say it alike.
     */
    public NotLoadedException(String key, long sizeBytes) {
        super(key + " is not loaded; load it first (it needs " + NoRoomException.gb(sizeBytes) + ")");
        this.key = key;
        this.sizeBytes = sizeBytes;
    }

    /** The model's pool key. */
    public String key() { return key; }

    /** The bytes loading it would take, as the pool was given them: what a caller deciding whether to load it weighs. */
    public long sizeBytes() { return sizeBytes; }
}
