package org.liberationdata.fornax.api;

/**
 * What loading a model with a context size would take, and whether it would fit now ({@link Fornax#estimate}): so that
 * a client can offer context sizes with their cost before it loads one. The same in-process and from a Fornax4j
 * Server, whose {@code GET /v1/models/{id}/estimate?context_length=N} says them by the same names.
 *
 * @param contextLength the context size asked about, in tokens (each slot's, where the model has several)
 * @param memoryBytes   what a load or pin with that size claims of the memory budget: the model's files and its KV
 *                      cache for that many tokens in each of its slots, the figure the load is held to and the
 *                      {@link NoRoomException} of a load that doesn't fit names, worked out by the same code; -1 for
 *                      a size past the trained window too large for the engine to size at all
 * @param fits          whether such a load would be let in now: within the size the model was trained for, and
 *                      {@code memoryBytes} within {@code availableBytes}, with the machine's free-memory floor kept. A
 *                      model loaded now counts as unloaded: its own memory is free for the size asked about
 * @param budgetBytes   the whole memory budget, as an {@code insufficient_memory} refusal's {@code budget_bytes} is
 * @param availableBytes the budget free for it now, which {@code memoryBytes} is measured against (as a refusal's
 *                      {@code available_bytes} is), a model loaded now counted as unloaded
 * @param reason        why it wouldn't fit; null where it would, or where a server gave a reason this client doesn't know
 */
public record ContextEstimate(int contextLength, long memoryBytes, boolean fits, long budgetBytes, long availableBytes,
        Reason reason) {

    /** Why a load with the size wouldn't be let in, each the code its refusal has on a server. */
    public enum Reason {
        /** The size is past the context the model was trained for ({@code context_too_large}). */
        CONTEXT_TOO_LARGE,
        /**
         * It doesn't fit in the memory budget free now, or would break the machine's floor
         * ({@code insufficient_memory}).
         */
        INSUFFICIENT_MEMORY;

        /** The code a server says it by: {@code context_too_large}, {@code insufficient_memory}. */
        public String code() { return name().toLowerCase(java.util.Locale.ROOT); }

        /** The reason a server's code names, or null for a code this client doesn't know. */
        public static Reason of(String code) {
            for (Reason r : values()) if (r.code().equals(code)) return r;
            return null;
        }
    }

    /** @throws IllegalArgumentException for a reason where it fits */
    public ContextEstimate {
        if (fits && reason != null) throw new IllegalArgumentException("an estimate that fits has no reason: " + reason);
    }
}
