package org.fornax4j.api;

/**
 * The gate a host runs its models behind refused what was asked of a model, or couldn't decide on it: a Fornax4j
 * Server's own rules, its allowed-models file or an access policy, deciding on a plugin's in-process call, or any gate
 * an in-process host sets. What was asked wasn't done. Its {@link #status} says which, as the
 * server's answer to the same call over HTTP would: a 403 for a refusal, decided, which the same call gets again; a 503
 * where the gate couldn't decide ({@link #isUndecided}: a policy that failed or was late, or work bound to no request),
 * which may pass once asked again. Its {@link #code} is the server's error code ({@code forbidden},
 * {@code server_error}), or fornax-core's own for a refusal.
 *
 * <p>A plugin or an in-process caller that answers clients of its own tells them apart: a refusal as a model not
 * available to them (the server's 403, or a listing without it), and an undecided one as a 503, "the server couldn't
 * decide just now: try again", never as a model that isn't there. A listing leaves out a model whose information is
 * refused, and fails with an undecided one, as the server's {@code GET /v1/models} does.
 *
 * <p>Its message is the gate's reason alone: never what the request held. An {@link IllegalStateException}, as a
 * refused key ({@link ServerRefusedException}) is, so code that catches that catches a refusal too. Not final:
 * fornax-core's own {@code org.fornax4j.GateRefusedException}, which the in-process runtime throws, is one, so that a
 * plugin, which sees fornax-api alone, can catch it.
 */
public class RefusedException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    /** The status of a refusal, decided: the same call is refused again. */
    public static final int REFUSED = 403;
    /** The status of a gate that couldn't decide: the call may pass once asked again. */
    public static final int UNDECIDED = 503;

    private final int status;
    private final String code;

    /**
     * @param status {@link #REFUSED} or {@link #UNDECIDED}
     * @param code   the error code, as a Fornax4j Server's error body gives it ({@code forbidden}, {@code server_error})
     * @param reason the gate's reason, for the caller: never what the request held
     */
    public RefusedException(int status, String code, String reason) {
        super(reason);
        this.status = status;
        this.code = code;
    }

    /** {@link #RefusedException(int, String, String)}, with the gate's own failure or refusal that said so. */
    public RefusedException(int status, String code, String reason, Throwable cause) {
        super(reason, cause);
        this.status = status;
        this.code = code;
    }

    /** 403 ({@link #REFUSED}) for a refusal, decided; 503 ({@link #UNDECIDED}) where the gate couldn't decide. */
    public int status() { return status; }

    /**
     * The error code: a Fornax4j Server's ({@code forbidden}, {@code server_error}), or a refusal's own; null where the
     * gate that threw it gave none, which a server's and fornax-core's own refusals never do.
     */
    public String code() { return code; }

    /** Whether the gate couldn't decide (a 503), rather than refused: the call may pass once asked again. */
    public boolean isUndecided() { return status == UNDECIDED; }
}
