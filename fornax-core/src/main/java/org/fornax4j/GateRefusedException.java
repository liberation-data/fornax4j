package org.fornax4j;

/**
 * A {@link Gate}'s refusal of what was asked of a model, or a lease of a model no decision let through: its own type, so
 * that no caller in between takes it for a model that can't be found or sized and goes on without it (a listing's
 * "not known", another model in its place). Every catch in the runtime that turns a failure into something else lets it
 * through as it is.
 */
public class GateRefusedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final transient Resolved model;
    private final Gate.Kind kind;

    /**
     * A refusal of {@code kind} for {@code model}, for a gate to throw.
     *
     * @param model  what was refused; null for a lease of a model no decision let through
     * @param kind   what was asked; null for such a lease
     * @param reason why, for the caller
     */
    public GateRefusedException(Resolved model, Gate.Kind kind, String reason) {
        super(reason);
        this.model = model;
        this.kind = kind;
    }

    /** {@link #GateRefusedException(Resolved, Gate.Kind, String)}, for a gate's own failure, its message the reason. */
    public GateRefusedException(Resolved model, Gate.Kind kind, Throwable cause) {
        super(cause.getMessage(), cause);
        this.model = model;
        this.kind = kind;
    }

    /** What was refused; null for a lease of a model no decision let through. */
    public Resolved model() { return model; }

    /** What was asked; null for such a lease. */
    public Gate.Kind kind() { return kind; }
}
