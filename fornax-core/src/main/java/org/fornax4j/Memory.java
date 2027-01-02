package org.fornax4j;

import java.util.Optional;

/**
 * Whether a model fits in the memory there is, asked before its weights are read. It is an estimate of what will be
 * used and not a reservation: another program can take the memory a second later.
 *
 * <p>A guess never refuses. {@link Need#atLeast} is what can't be wrong (a language model's layers on the GPU), and only that makes
 * the answer {@link Answer#NEVER} or {@link Answer#NOT_NOW}. Where memory can't be read, or only in part, the answer
 * is {@link Answer#UNKNOWN}, or the room counted is the most it could be.
 *
 * <p>The room is read by {@link MemoryReader}, whose readers say how far their figures can be trusted ({@link Trust}).
 */
final class Memory {
    private Memory() {}

    enum Answer {
        /** More than the machine has. */
        NEVER,
        /** More than is free now. */
        NOT_NOW,
        /** It may not fit, or leaves less than the reserve. */
        JUST,
        FITS,
        /** The memory can't be read here. */
        UNKNOWN
    }

    /**
     * What a load takes: the bytes it can't do without, the likely figure, guesses included, and about what of that is
     * wanted on the GPU (0 where that isn't known).
     */
    record Need(long atLeast, long likely, long onGpu) {
        Need {
            if (atLeast < 0 || likely < atLeast || onGpu < 0) throw new IllegalArgumentException("likely must be at least atLeast, and none negative");
        }

        Need(long atLeast, long likely) { this(atLeast, likely, 0); }
    }

    /**
     * What an engine could use: free now, and if nothing else ran; and, of what is free, what is had without squeezing
     * other programs. A Mac compresses theirs, so there much more is free than is free easily. limited: a cgroup's limit,
     * which may not count what a GPU maps, is why easily is no more. vram: what of it is graphics memory, null where
     * the GPU has only the system's. trust: how far free can be trusted, as the readers it came from say.
     */
    record Room(long free, long total, long easily, boolean limited, Vram vram, Trust trust) {
        Room(long free, long total, long easily, boolean limited, Vram vram) { this(free, total, easily, limited, vram, Trust.FIRM); }
        Room(long free, long total, long easily, boolean limited) { this(free, total, easily, limited, null); }
        Room(long free, long total, long easily) { this(free, total, easily, false); }
        Room(long free, long total) { this(free, total, free); }

        /** Kept free for the rest of the machine: an eighth of the system's memory, at least 2 GiB and at most 16 GiB. A card's isn't the rest's to use. */
        long reserve() { return Math.clamp((vram == null ? total : total - vram.total) / 8, 2L << 30, 16L << 30); }

        /** What of the reserve can be kept: it is of the system's memory, and no more than is had of that. */
        long kept() { return Math.min(reserve(), Math.max(0, vram == null ? easily : easily - vram.free)); }

        /** Whether it runs over the memory of the graphics cards themselves. It may run all the same, partly from the system's. */
        boolean overCards(Need need) { return vram != null && need.onGpu > vram.cardsFree; }

        Room trusted(Trust t) { return new Room(free, total, easily, limited, vram, t); }
    }

    /**
     * How far a reader's figure of what is free can be trusted, which decides whether being over it refuses. The total
     * is always taken as read: what is more than the machine has is refused wherever it is read.
     */
    enum Trust {
        /** What reads as free is free, near enough: a load that needs more is refused. */
        FIRM,
        /**
         * It may read low: more may be had than it says. A Mac's does while Metal has a model's file mapped, as those
         * pages count as in use, but are given up when they are wanted. A load over it has a notice, and goes on.
         */
        MAY_READ_LOW;

        /** The less trusted of the two: a figure made of both is no firmer than its weaker part. */
        Trust and(Trust other) { return this == FIRM ? other : this; }
    }

    /**
     * How hard the OS says its memory is pressed, where it says: macOS's {@code kern.memorystatus_vm_pressure_level}
     * (1, 2, 4). Under pressure the OS is already compressing or swapping to make room, so a load would take memory it
     * hasn't got.
     */
    enum Pressure {
        /** Memory is had without squeezing anything much. */
        NORMAL("normal"),
        /** The OS compresses and swaps to make room: a load is refused. */
        WARNING("warning"),
        /** The OS is short, and kills programs to make room: a load is refused. */
        CRITICAL("critical");

        final String said;

        Pressure(String said) { this.said = said; }

        /** Whether a load is refused under it: at warning and past it. */
        boolean refuses() { return this != NORMAL; }
    }

    /**
     * Graphics memory, free and in all, which a room with cards counts in. cardsFree: what of it is free on cards with memory of their own, as
     * the layers of a model are spread over those and not over a GPU beside them that has the system's. kindRead: false
     * when a GPU counts as a card only because its kind couldn't be read.
     */
    record Vram(long free, long total, long cardsFree, boolean kindRead) {}

    static Answer answer(Need need, Optional<Room> room) {
        if (room.isEmpty()) return Answer.UNKNOWN;
        Room r = room.get();
        if (need.atLeast > r.total) return Answer.NEVER;
        if (need.atLeast > r.free) return Answer.NOT_NOW;
        // without cards, less free than the reserve is always a notice; with them, a model may be on the card alone
        if (need.likely > (r.vram == null ? r.easily - r.reserve() : r.easily - r.kept()) || r.overCards(need)) return Answer.JUST;
        return Answer.FITS;
    }
}
