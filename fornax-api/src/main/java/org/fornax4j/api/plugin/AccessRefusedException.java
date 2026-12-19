package org.fornax4j.api.plugin;

/**
 * A call a plugin made on the server's models ({@link PluginContext#fornax}) that the server's access rules refused
 * ({@link AccessPolicy}, or its allowed-models list), or couldn't decide: nothing ran. Its message is the rule's
 * reason (status 403), or a generic one (503) where the rules couldn't be asked. An {@link IllegalStateException}, as
 * a server's refusal of a call is ({@code ServerRefusedException}).
 */
public class AccessRefusedException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private final int status;

    /**
     * @param status  403 for a refusal, 503 for rules that couldn't be asked
     * @param message the refusal's reason, or a generic message
     */
    public AccessRefusedException(int status, String message) {
        super(message);
        this.status = status;
    }

    /** 403 for a refusal by the rules, 503 for rules that couldn't be asked. */
    public int status() { return status; }
}
