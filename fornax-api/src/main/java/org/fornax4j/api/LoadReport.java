package org.fornax4j.api;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * What a request's load of its model did to make room, and about how long it will take: told as the load begins, so
 * that an application can say why the request waits ("Making room: unloading qwen3-8b; loading takes about 20 s")
 * rather than show a wait it can't explain. The same for any request that loads its model, in-process and from a
 * Fornax4j Server: a streamed chat's {@link ChatDelta.Kind#LOADING} delta has it ({@link ChatDelta#loadReport}), and a
 * clip's {@link VideoProgress.Phase#LOADING} progress ({@link VideoProgress#loadReport}). Counts and times only: nothing
 * of any request is in it.
 *
 * @param model        the model being loaded, by id
 * @param unloaded     the models unloaded to make room for it, in the order they were unloaded (least recently used
 *                     first); empty where there was room. A request's load, an explicit load
 *                     and a pin each make room so. A server names only the models its caller may know of, as an {@code insufficient_memory}
 *                     refusal's holders are named
 * @param expectedLoad about how long the load will take: from the model's own loads, where it has loaded before in
 *                     this process, else an estimate from its size, which files not in the page cache can outlast;
 *                     null where there is nothing to go by. An estimate, not a promise
 */
public record LoadReport(String model, List<Unloaded> unloaded, Duration expectedLoad) {

    /**
     * A model unloaded to make room.
     *
     * @param model    its id
     * @param bytes    what it held of the memory budget, as its listing's {@code size_bytes} says
     * @param reload   about how long it took to load, last it loaded, which loading it again would take; null where that
     *                 isn't known
     * @param expected who expects it back, so that it is loaded again once there is room; null where no one has said
     *                 so: it loads again on its next use
     */
    public record Unloaded(String model, long bytes, Duration reload, Expected expected) {
        /** @throws IllegalArgumentException for negative bytes or a negative reload time */
        public Unloaded {
            Objects.requireNonNull(model, "model");
            if (bytes < 0) throw new IllegalArgumentException("bytes can't be negative: " + bytes);
            if (reload != null && reload.isNegative()) throw new IllegalArgumentException("reload can't be negative");
        }

        /** Expected back by no one: it loads again on its next use. */
        public Unloaded(String model, long bytes, Duration reload) { this(model, bytes, reload, null); }
    }

    /**
     * That a model unloaded is expected back. Reserved: nothing says so yet, so {@link Unloaded#expected} is always
     * null, and a model unloaded loads again on its next use.
     *
     * @param reason why it is expected back, as whoever expects it said
     */
    public record Expected(String reason) {
        public Expected { Objects.requireNonNull(reason, "reason"); }
    }

    /** @throws IllegalArgumentException for a negative expected load time */
    public LoadReport {
        Objects.requireNonNull(model, "model");
        unloaded = unloaded == null ? List.of() : List.copyOf(unloaded);
        if (expectedLoad != null && expectedLoad.isNegative())
            throw new IllegalArgumentException("expectedLoad can't be negative");
    }
}
