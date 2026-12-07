package org.liberationdata.fornax;

/**
 * A lease or pin that must have the model as one variant found it loaded, or loading, as another
 * ({@link ModelPool#acquire(String, long, int, ModelPool.Admission, Object, boolean, java.util.function.Supplier)}): the
 * model is kept as it is. Its owner says what that means to its caller, as {@link LocalRuntime} says a context size
 * ({@code ContextMismatchException}); public for a pool's other owners, such as Fornax4j Studio's server.
 */
public final class VariantMismatchException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final transient Object held;

    VariantMismatchException(String key, Object held) {
        super(key + " is loaded as " + held);
        this.held = held;
    }

    /** What the model is loaded, or loading, as. */
    public Object held() { return held; }
}
