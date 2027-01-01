package org.fornax4j;

import org.fornax4j.api.RefusedException;

/**
 * A {@link Gate}'s refusal of what was asked of a model, or a lease of a model no decision let through: its own type, so
 * that no caller in between takes it for a model that can't be found or sized and goes on without it (a listing's
 * "not known", another model in its place). Every catch in the runtime that turns a failure into something else lets it
 * through as it is.
 *
 * <p>fornax-api's {@link RefusedException}, so that a caller that sees fornax-api alone (a server's plugin) can catch
 * it: a refusal ({@value RefusedException#REFUSED}, {@link #FORBIDDEN}) unless the gate's failure said otherwise, as a
 * {@code RefusedException} of its own or through {@link #GateRefusedException(Resolved, Gate.Kind, Throwable, int,
 * String)}: a gate that couldn't decide ({@value RefusedException#UNDECIDED}), which no listing takes for a refusal.
 */
public class GateRefusedException extends RefusedException {
    private static final long serialVersionUID = 1L;

    /** A refusal's code, as a Fornax4j Server's 403s have it. */
    public static final String FORBIDDEN = "forbidden";

    private final transient Resolved model;
    private final Gate.Kind kind;

    /**
     * A refusal of {@code kind} for {@code model}, for a gate to throw: a 403, {@link #FORBIDDEN}.
     *
     * @param model  what was refused; null for a lease of a model no decision let through
     * @param kind   what was asked; null for such a lease
     * @param reason why, for the caller
     */
    public GateRefusedException(Resolved model, Gate.Kind kind, String reason) {
        super(REFUSED, FORBIDDEN, reason);
        this.model = model;
        this.kind = kind;
    }

    /**
     * {@link #GateRefusedException(Resolved, Gate.Kind, String)}, for a gate's own failure, its message the reason: with
     * its status and code where it is a {@link RefusedException}, else a 403, {@link #FORBIDDEN}.
     */
    public GateRefusedException(Resolved model, Gate.Kind kind, Throwable cause) {
        this(model, kind, cause, cause instanceof RefusedException r ? r.status() : REFUSED,
                cause instanceof RefusedException r ? r.code() : FORBIDDEN);
    }

    /**
     * {@link #GateRefusedException(Resolved, Gate.Kind, Throwable)}, with the status and code {@code cause} carries in
     * a type of the host's own: a server's error, say, which a caller seeing fornax-api alone can't load.
     *
     * @param status {@value RefusedException#REFUSED} for a refusal; {@value RefusedException#UNDECIDED} where the gate
     *               couldn't decide
     * @param code   the host's error code
     */
    public GateRefusedException(Resolved model, Gate.Kind kind, Throwable cause, int status, String code) {
        super(status, code, cause.getMessage(), cause);
        this.model = model;
        this.kind = kind;
    }

    /** What was refused; null for a lease of a model no decision let through. */
    public Resolved model() { return model; }

    /** What was asked; null for such a lease. */
    public Gate.Kind kind() { return kind; }
}
