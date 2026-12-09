package org.liberationdata.fornax.studio;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * How each model has been used, as the Models window shows it (fornax4j#678): by key ({@link ModelAbout#key}), how
 * many requests it finished, when it was last used, and for chat and vision its typical speed, in tokens per second
 * and seconds to the first token. Recorded for each request Studio's backend finishes, here or on a Fornax4j Server,
 * and kept in Studio's home ({@link #FILE}); without a home, in memory only.
 *
 * <p>The typical speed is an exponential moving average, each request weighing {@link #WEIGHT} against the average
 * before it: it follows a model that got faster (a new GPU, a smaller context) within a few requests, and one slow
 * request (a cold cache, a busy machine) moves it only a little. It needs no history kept, so the file stays small.
 *
 * <p>Each use is read, added and written in one step on the file itself ({@link MemorySetting#update}), under the lock
 * every writer of Studio's home shares, so nothing is held in memory to fall out of step with it: two keepers of one
 * home add to each other's counts rather than writing over them. A file that isn't JSON is warned about and started
 * afresh, and an entry in it that can't be read is replaced at its model's next use, the others kept as they are. One
 * that is there but can't be read (its permissions, a disk's error) is never saved over: that use goes uncounted,
 * warned about once until a save works again, and the next use is counted once the file can be read.
 */
final class ModelUsage {
    /** The file in Studio's home that keeps the usage, by key. */
    static final String FILE = "usage.json";

    /** How much the newest request weighs in the moving average of a model's speed. */
    static final double WEIGHT = 0.2;

    /** One model's usage: what the page shows, {@code tokensPerSecond} and {@code firstTokenSeconds} null until timed. */
    record Entry(long uses, Instant lastUsed, Double tokensPerSecond, Double firstTokenSeconds) {
        Map<String, Object> json() {
            return Json.obj("uses", uses, "lastUsed", lastUsed.toString(), "tokensPerSecond", tokensPerSecond,
                    "firstTokenSeconds", firstTokenSeconds);
        }

        /** This, used once more at {@code now}, each speed given (null for none) averaged in. */
        Entry used(Instant now, Double tps, Double firstToken) {
            return new Entry(uses + 1, now, average(tokensPerSecond, tps), average(firstTokenSeconds, firstToken));
        }

        private static Double average(Double typical, Double sample) {
            if (sample == null) return typical;
            return typical == null ? sample : typical + WEIGHT * (sample - typical);
        }
    }

    private final Path file;
    private final Clock clock;
    private final PrintStream err;
    /** The usage where there is no home ({@code file} null); with one, the file is all there is. */
    private final Map<String, Entry> inMemory = new LinkedHashMap<>();
    /** Whether the last save failed, so a file that stays unwritable is warned about once, not at every request. */
    private boolean failing;

    /**
     * @param file  where usage is kept ({@link #FILE} in Studio's home), or null to keep it in memory only
     * @param clock what {@code lastUsed} is read from (a test's fixed one)
     * @param err   where a file that isn't JSON, or can't be read or written, is warned about
     */
    ModelUsage(Path file, Clock clock, PrintStream err) {
        this.file = file;
        this.clock = clock;
        this.err = err;
        warnIfNotJson();
    }

    /**
     * Records a finished request on {@code key}: one more use, now, and the speeds it was timed at averaged in (null,
     * or a speed that isn't a number above 0, for none: an image, a song, a reply of one token).
     */
    synchronized void used(String key, Double tokensPerSecond, Double firstTokenSeconds) {
        Instant now = clock.instant();
        Double tps = positive(tokensPerSecond), first = positive(firstTokenSeconds);
        if (file == null) {
            inMemory.put(key, next(inMemory.get(key), now, tps, first));
            return;
        }
        try {
            MemorySetting.update(file, all -> all.put(key, next(entry(all.get(key)), now, tps, first).json()));
            failing = false;
        } catch (IOException e) {
            if (!failing) err.println("[fornax-studio] WARN: model usage isn't counted until " + file + " can be saved: "
                    + e.getMessage());
            failing = true;
        }
    }

    /** {@code key}'s usage, or null when it hasn't been used (or its entry can't be read). */
    synchronized Map<String, Object> of(String key) {
        Entry e = file == null ? inMemory.get(key) : entry(MemorySetting.read(file).get(key));
        return e == null ? null : e.json();
    }

    private static Entry next(Entry before, Instant now, Double tps, Double first) {
        return before == null ? new Entry(1, now, tps, first) : before.used(now, tps, first);
    }

    /** The entry {@code v} keeps, or null for none or one that can't be read. */
    private static Entry entry(Object v) {
        if (!(v instanceof Map<?, ?> m && m.get("uses") instanceof Number uses && m.get("lastUsed") instanceof String last)) {
            return null;
        }
        try {
            return new Entry(uses.longValue(), Instant.parse(last), number(m.get("tokensPerSecond")),
                    number(m.get("firstTokenSeconds")));
        } catch (DateTimeParseException e) { return null; }   // its time can't be read: passed over, replaced at its next use
    }

    /**
     * Warns of a file that is there and isn't JSON: {@link MemorySetting#update} starts it afresh at the next use. One
     * that can't be read isn't started afresh, but left as it is, which {@link #used} warns of.
     */
    private void warnIfNotJson() {
        if (file == null || !Files.isReadable(file)) return;
        String text;
        try { text = Files.readString(file); }
        catch (IOException e) { return; }   // left as it is, never saved over: said at the first use
        try { Json.object(text); }
        catch (RuntimeException e) {
            err.println("[fornax-studio] WARN: " + file + " isn't JSON, so model usage starts afresh: " + e.getMessage());
        }
    }

    private static Double positive(Double d) { return d != null && d > 0 && Double.isFinite(d) ? d : null; }

    private static Double number(Object o) { return o instanceof Number n ? positive(n.doubleValue()) : null; }
}
