package org.fornax4j.api;

/**
 * What loading a model with a context size would take, and whether it would fit now ({@link Fornax#estimate}), as a
 * load and as a pin: so that a client can offer context sizes with their cost before it loads or pins one. The same
 * in-process and from a Fornax4j Server, whose {@code GET /v1/models/{id}/estimate?context_length=N} says them by the
 * same names.
 *
 * @param contextLength the context size asked about, in tokens (each slot's, where the model has several)
 * @param memoryBytes   what a load or pin with that size claims of the memory budget: the model's files and its KV
 *                      cache for that many tokens in each of its slots, the figure the load is held to and the
 *                      {@link NoRoomException} of a load that doesn't fit names, worked out by the same code; -1 for
 *                      a size past the trained window too large for the engine to size at all
 * @param fits          whether such a load would be let in now: within the size the model was trained for, and
 *                      {@code memoryBytes} within {@code availableBytes}, or over the budget with the machine's
 *                      free-memory floor kept, as a load is let in (never while macOS says its memory is under
 *                      pressure). A model loaded now counts as unloaded: its own memory is free for the size asked about
 * @param budgetBytes   the whole memory budget, as an {@code insufficient_memory} refusal's {@code budget_bytes} is; -1
 *                      from a server that didn't say
 * @param availableBytes the budget free for it now, which {@code memoryBytes} is measured against (as a refusal's
 *                      {@code available_bytes} is): the idle models that aren't pinned, which a load unloads to make
 *                      room, counted as free, and a model loaded now counted as unloaded; -1 from a server that didn't
 *                      say
 * @param reason        why it wouldn't fit; null where it would, or where a server gave a reason this client doesn't know
 * @param pinFits       whether a pin with that size would be let in now, by the pin's own check: as a load that fits,
 *                      and with {@code memoryBytes} beside {@code pinnedBytes} within {@code pinCapBytes}. A model
 *                      pinned now counts as unpinned: its own pin is free for the size asked about
 * @param pinReason     why the pin wouldn't be let in, in the order the pin checks: past the window
 *                      ({@link Reason#CONTEXT_TOO_LARGE}), over the pin cap ({@link Reason#PIN_CAP_EXCEEDED}), then
 *                      the memory ({@link Reason#INSUFFICIENT_MEMORY}); null where it would, or where a server gave a
 *                      reason this client doesn't know
 * @param pinCapBytes   the most the pinned models may take together; a pin refused by it has it as
 *                      {@link NoRoomException#pinCapBytes}; -1 from a server that didn't say
 * @param pinnedBytes   what the other pinned models hold of the pin cap now, the model asked about not counted; -1
 *                      from a server that didn't say
 * @param sized         how {@code memoryBytes} was worked out: from the model's files on disk ({@link Sizing#FILES}),
 *                      or, for a catalogue model not downloaded yet, from the catalogue's figure for it, measured
 *                      ({@link Sizing#MEASURED}) or estimated from its download ({@link Sizing#ESTIMATED}). Null for a
 *                      way a server gave that this client doesn't know
 * @param downloadBytes what downloading the model still takes, in bytes: the catalogue's size of each of its files not
 *                      on disk, less what an interrupted download of it left; 0 for a model on disk
 * @param diskFreeBytes the bytes free on the disk the model cache is on; -1 from a server that didn't say
 * @param diskFits      whether a download of the model would find room on that disk now, by the download's own check
 *                      ({@code downloadBytes} within the free bytes, a reserve kept); true for a model on disk
 *
 * <p>The catalogue's figure for a model not downloaded doesn't grow with the context: it covers a language model's
 * load at up to 10,240 tokens over all its slots, which the catalogue's measurements ran at. A size past that is answered
 * as one too large to size: {@code memoryBytes} -1, neither a load nor a pin fitting, {@link Reason#CONTEXT_TOO_LARGE}.
 * Once the model is downloaded, every size is sized from its files. A measured figure is the peak a whole process took
 * running the model, so it is more than a load of it is held to, never less. The disk figures are the same for each
 * size of one estimate.
 *
 * <p>A server leaves out {@code budgetBytes}, {@code availableBytes}, {@code pinCapBytes}, {@code pinnedBytes} and
 * {@code diskFreeBytes} for a caller its access policy doesn't let see the server's memory ({@code observe}); they read
 * as -1 then, not known, never 0, which would say nothing is free. The other figures are always given.
 */
public record ContextEstimate(int contextLength, long memoryBytes, boolean fits, long budgetBytes, long availableBytes,
        Reason reason, boolean pinFits, Reason pinReason, long pinCapBytes, long pinnedBytes, Sizing sized,
        long downloadBytes, long diskFreeBytes, boolean diskFits) {

    /**
     * An estimate of a model on disk, sized from its files, with nothing to download: as an estimate was before it said
     * how it was sized and what the disk has.
     */
    public ContextEstimate(int contextLength, long memoryBytes, boolean fits, long budgetBytes, long availableBytes,
            Reason reason, boolean pinFits, Reason pinReason, long pinCapBytes, long pinnedBytes) {
        this(contextLength, memoryBytes, fits, budgetBytes, availableBytes, reason, pinFits, pinReason, pinCapBytes,
                pinnedBytes, Sizing.FILES, 0, -1, true);
    }

    /** How an estimate's {@code memoryBytes} was worked out, each as a server says it. */
    public enum Sizing {
        /** From the model's files on disk, as its load works it out ({@code files}). */
        FILES,
        /** From the catalogue's measured peak for a model not downloaded yet ({@code measured}). */
        MEASURED,
        /** From the catalogue's estimate for a model not downloaded yet, from its download's size ({@code estimated}). */
        ESTIMATED;

        /** The code a server says it by: {@code files}, {@code measured}, {@code estimated}. */
        public String code() { return name().toLowerCase(java.util.Locale.ROOT); }

        /** The way a server's code names, or null for a code this client doesn't know. */
        public static Sizing of(String code) {
            for (Sizing s : values()) if (s.code().equals(code)) return s;
            return null;
        }
    }

    /** Why a load or pin with the size wouldn't be let in, each the code its refusal has on a server. */
    public enum Reason {
        /** The size is past the context the model was trained for ({@code context_too_large}). */
        CONTEXT_TOO_LARGE,
        /**
         * It doesn't fit in the memory budget free now, or would break the machine's floor
         * ({@code insufficient_memory}).
         */
        INSUFFICIENT_MEMORY,
        /**
         * A pin only: the pinned models with it would be over the pin cap ({@code pin_cap_exceeded}). Its refusal is an
         * {@code insufficient_memory} 409 whose {@link NoRoomException#limit} is {@code pin_cap}, and whose
         * {@link NoRoomException#pinCapBytes} says the cap where the server says it.
         */
        PIN_CAP_EXCEEDED;

        /**
         * The code a server says it by: {@code context_too_large}, {@code insufficient_memory},
         * {@code pin_cap_exceeded}.
         */
        public String code() { return name().toLowerCase(java.util.Locale.ROOT); }

        /** The reason a server's code names, or null for a code this client doesn't know. */
        public static Reason of(String code) {
            for (Reason r : values()) if (r.code().equals(code)) return r;
            return null;
        }
    }

    /** @throws IllegalArgumentException for a reason where it fits, or a pin's reason where the pin fits */
    public ContextEstimate {
        if (fits && reason != null) throw new IllegalArgumentException("an estimate that fits has no reason: " + reason);
        if (pinFits && pinReason != null)
            throw new IllegalArgumentException("an estimate whose pin fits has no pin reason: " + pinReason);
    }
}
