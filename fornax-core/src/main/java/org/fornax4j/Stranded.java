package org.fornax4j;

import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/**
 * What failed models leave the process with, which only its end clears: the memory of those whose close kept it
 * ({@link FailableModel#keepsMemory()}), and a lost device. One for the process, as both are the process's, however many
 * pools it has.
 * <p>
 * A failed model whose close freed it isn't counted: it costs a reload, and nothing that lasts, so it is loaded again as
 * often as it is asked for. Memory a close kept does last: a request that made a model fail that way could, by asking
 * again, fill the machine. So each key is loaded again once after that, and past a share of the budget, or a number of
 * models, nothing is. A lost device fails every load on it, so after one nothing is loaded at all: each would fail as the
 * last did.
 */
class Stranded {
    /** The process's. Tests have their own. */
    static final Stranded PROCESS = new Stranded();

    /** However small, as their sizes don't say all that they hold. */
    static final int MOST = 4;

    private final Map<String, Integer> kept = new HashMap<>();
    /** Kept for good, as what their native side may still reach must be. */
    private final Set<AutoCloseable> counted = Collections.newSetFromMap(new IdentityHashMap<>());
    private long bytes;
    private int models;
    private String deviceLost;

    /** Counts a model whose close kept its memory, once however often it is met. */
    synchronized void add(String key, AutoCloseable model, long size) {
        if (!counted.add(model)) return;
        kept.merge(key, 1, Integer::sum);
        bytes += size;
        models++;
    }

    synchronized long bytes() { return bytes; }

    /** Notes that the device was lost, with the first message that said so: every refusal from then on is that message. */
    synchronized void deviceLost(String message) {
        if (deviceLost == null) deviceLost = message;
    }

    /** Why no load of key may go ahead, or null when one may. */
    synchronized String refusal(String key, long budget) {
        if (deviceLost != null) return deviceLost;
        if (kept.getOrDefault(key, 0) > 1)
            return key + " failed twice and kept its memory, which isn't given back until the process ends: restart it to load "
                    + key + " again";
        // a size is the weights': what it was computing with, and a half-built graph's, is kept with it and isn't counted
        if (models >= MOST)
            return models + " failed models kept their memory, which isn't given back until the process ends: restart it to load " + key;
        if (models > 1 && bytes > budget / 4)
            return "failed models kept " + bytes + " bytes, which aren't given back until the process ends: restart it to load " + key;
        return null;
    }
}
