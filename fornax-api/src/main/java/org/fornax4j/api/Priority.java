package org.fornax4j.api;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * How urgent a call's GPU work is, most urgent first, for when models of different kinds share a GPU: live work (a
 * live transcription's decodes, speech) before interactive work (chat, embeddings) before batch work (images, video,
 * songs, stems) before background work (an index built while nobody waits for it). Each kind of call has its class by
 * default; a caller may lower its calls' class for a while ({@link #where}), never raise it, so that work nobody waits
 * for makes way for work someone does. In-process, Fornax4j's GPU gate schedules by it ({@code GpuGate} in
 * fornax-gpu-arbiter, and "Sharing the GPU" in the model pool guide); a {@link RemoteServer} sends it as the
 * {@value #HEADER} header, for the server to do the same.
 */
public enum Priority {
    /** Never waits: a live transcription's decodes, speech. */
    LIVE,
    /** Never waits either, but live work goes first where it can: chat, embeddings, a whole file's transcription. */
    INTERACTIVE,
    /**
     * Long jobs: one at a time per device, parked between their steps while live or interactive work runs, with a
     * bound so they still advance: images, video, songs, stems.
     */
    BATCH,
    /**
     * Work nobody waits for: as batch work, but after it. A background job waits for the batch jobs queued before or
     * after it, and one already running parks at its next step for a batch job that comes, handing it the device's
     * turn. It has no bound: it stays parked as long as live or interactive work keeps coming.
     */
    BACKGROUND;

    /** The HTTP header a Fornax4j Server reads a request's class from: {@code X-Fornax-Priority: background}. */
    public static final String HEADER = "X-Fornax-Priority";

    /**
     * The class asked for on this thread, by {@link #where}. A {@code ThreadLocal} set and restored around the work
     * rather than a {@code ScopedValue}: the library is built for Java 22, where {@code ScopedValue} is still a
     * preview API, which a library can't use without making its users turn previews on. The scoping is the same: the
     * value holds for the work's extent on its thread, and is the enclosing one's again after, however the work ends.
     */
    private static final ThreadLocal<Priority> REQUESTED = new ThreadLocal<>();

    /**
     * Work that returns a value and may throw, as {@code ScopedValue.CallableOp} is: so a checked exception passes
     * through {@link #where} as it is.
     */
    @FunctionalInterface
    public interface Op<T, X extends Throwable> {
        T call() throws X;
    }

    /**
     * Runs {@code op} on this thread with its Fornax4j calls lowered to {@code priority}:
     * {@code Priority.where(BACKGROUND, () -> fornax.embedder(model).embed(texts))}. A call whose class is already
     * lower keeps it: a class is only ever lowered, so a request can't put itself before work its kind would make way
     * for. For the same reason a {@code where} inside another can only lower it further: a library that asks for
     * {@code INTERACTIVE} inside a caller's {@code BACKGROUND} stays background.
     *
     * <p>The class holds on this thread only. An async call ({@code embedAsync}, a stream) takes it when it is made,
     * so it holds for the call wherever it then runs; a thread this work starts itself doesn't have it.
     */
    public static <T, X extends Throwable> T where(Priority priority, Op<T, X> op) throws X {
        Objects.requireNonNull(priority, "priority");
        Objects.requireNonNull(op, "op");
        Priority before = REQUESTED.get();
        REQUESTED.set(before == null ? priority : lower(before, priority));
        try {
            return op.call();
        } finally {
            if (before == null) REQUESTED.remove();
            else REQUESTED.set(before);
        }
    }

    /** {@link #where(Priority, Op)} for work that returns nothing. */
    public static void where(Priority priority, Runnable op) {
        Objects.requireNonNull(op, "op");
        where(priority, () -> {
            op.run();
            return null;
        });
    }

    /** The class asked for on this thread by {@link #where}, if any. */
    public static Optional<Priority> requested() { return Optional.ofNullable(REQUESTED.get()); }

    /**
     * The class a call whose kind is {@code byDefault} runs at on this thread: {@code byDefault}, lowered to the class
     * asked for ({@link #requested}) if that is lower; never raised.
     */
    public static Priority forCall(Priority byDefault) {
        Objects.requireNonNull(byDefault, "byDefault");
        Priority asked = REQUESTED.get();
        return asked == null ? byDefault : lower(byDefault, asked);
    }

    /** The less urgent of the two. */
    public static Priority lower(Priority a, Priority b) {
        return a.compareTo(Objects.requireNonNull(b, "b")) >= 0 ? a : b;
    }

    /**
     * Its name on the wire, as {@value #HEADER} has it: {@code live}, {@code interactive}, {@code batch} or
     * {@code background}.
     */
    public String wire() { return name().toLowerCase(Locale.ROOT); }

    /**
     * The class {@code name} is on the wire, in any case; empty for a name that is none. Its letters are ASCII's: a
     * dotless {@code ı}, which {@code equalsIgnoreCase} would take for an {@code i}, is none of them, nor a Kelvin sign,
     * which {@code toLowerCase} makes a {@code k}.
     */
    public static Optional<Priority> fromWire(String name) {
        if (name == null) return Optional.empty();
        String stripped = name.strip();
        if (!stripped.chars().allMatch(c -> c < 0x80)) return Optional.empty();
        String asked = stripped.toLowerCase(Locale.ROOT);
        for (Priority p : values())
            if (p.wire().equals(asked)) return Optional.of(p);
        return Optional.empty();
    }
}
