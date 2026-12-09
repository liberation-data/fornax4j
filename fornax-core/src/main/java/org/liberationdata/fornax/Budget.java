package org.liberationdata.fornax;

import java.util.Objects;

/**
 * A model pool's budget ({@link ModelPool}), and where it came from, so that a server or Studio can say both at start
 * and in its health. Fornax4j Server, Studio and the in-process providers all take theirs from here, so a model fits
 * the same way in each.
 *
 * <p>Unless one is set, it is worked out from the machine ({@link #of(MemoryReader)}): its memory less the pool's
 * floor ({@link ModelPool#defaultFloorBytes}), and no more than its GPUs may hold ({@link MemoryReader#gpuShare}), as
 * models are meant to run there: on a machine whose GPU shares the system's memory (a Mac, an AMD APU), the GPU's
 * share of it; on one with graphics cards, the cards' own memory. There is no other cap: a 512 GB machine gets a
 * budget near its size. A model larger than the budget may still load, as before, with the memory check's notice.
 * Where the machine's memory can't be read, the budget is {@link ModelPool#DEFAULT_BUDGET_BYTES}, and its reason
 * says so.
 *
 * @param bytes  the budget, more than 0
 * @param source where it came from
 * @param reason how it was arrived at, for a person to read: "set", or the figures it came from
 */
public record Budget(long bytes, Source source, String reason) {
    /** Where a budget came from. */
    public enum Source {
        /** Its owner chose it ({@code --budget-gb}, {@code budgetBytes}, Studio's setting). */
        SET,
        /** Worked out from what was read of the machine. */
        MACHINE,
        /** The machine's memory couldn't be read: {@link ModelPool#DEFAULT_BUDGET_BYTES}. */
        DEFAULT
    }

    public Budget {
        if (bytes <= 0) throw new IllegalArgumentException("a budget must be more than 0, not " + bytes);
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(reason, "reason");
    }

    /** A budget its owner chose. */
    public static Budget set(long bytes) { return new Budget(bytes, Source.SET, "set"); }

    /** This machine's, as {@link #of(MemoryReader)} works it out. Its memory is read each time. */
    public static Budget ofThisMachine() { return of(MemoryReader.thisMachine()); }

    /** The budget for the machine {@code memory} reads (this one, or a test's made-up one). */
    public static Budget of(MemoryReader memory) {
        var installed = memory.installed();
        if (installed.isEmpty() || installed.getAsLong() <= 0)
            return new Budget(ModelPool.DEFAULT_BUDGET_BYTES, Source.DEFAULT, "this machine's memory can't be read, so "
                    + NoRoomException.gb(ModelPool.DEFAULT_BUDGET_BYTES) + " by default");
        long ram = installed.getAsLong(), floor = ModelPool.defaultFloorBytes(memory), host = ram - floor;
        String machine = "this machine's " + NoRoomException.gb(ram) + " less the " + NoRoomException.gb(floor) + " floor";
        var gpu = memory.gpuShare().filter(g -> g.bytes() > 0);
        if (gpu.isEmpty()) return new Budget(host, Source.MACHINE, machine + " (the GPU's memory can't be read)");
        if (gpu.get().bytes() < host)
            return new Budget(gpu.get().bytes(), Source.MACHINE, gpu.get().what() + ", " + NoRoomException.gb(gpu.get().bytes())
                    + ", within " + machine);
        return new Budget(host, Source.MACHINE, machine + ", within " + gpu.get().what() + " ("
                + NoRoomException.gb(gpu.get().bytes()) + ")");
    }

    /** What a log says of it at start: "a 64.7 GB model budget: ...". */
    public String describe() {
        return "a " + NoRoomException.gb(bytes) + " model budget: " + reason;
    }

    /** As a server's health says it: {@code bytes}, {@code source} ({@code set}, {@code machine}, {@code default}) and {@code reason}. */
    public java.util.Map<String, Object> json() {
        var out = new java.util.LinkedHashMap<String, Object>();
        out.put("bytes", bytes);
        out.put("source", source.name().toLowerCase(java.util.Locale.ROOT));
        out.put("reason", reason);
        return out;
    }
}
