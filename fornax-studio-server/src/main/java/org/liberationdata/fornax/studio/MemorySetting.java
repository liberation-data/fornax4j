package org.liberationdata.fornax.studio;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The model budget chosen in Studio's Settings (fornax4j#638), kept in Studio's home as {@code settings.json}'s
 * {@code budgetGb}, and the budget in force. The pool takes its budget once, at start, so a budget saved applies at the
 * next start; one set by the property or environment ({@code fornax.studio.budget} / {@code FORNAX_STUDIO_BUDGET_GB})
 * wins over it, and the status says so, so Settings can say why a saved one isn't in force.
 *
 * <p>A saved file that can't be read, or whose budget isn't a number of GB above 0, is warned about and passed over,
 * never refused: the start goes on with the default, as Settings can save a good one again.
 */
final class MemorySetting {

    /** The budget where nothing chose one, in GB. */
    static final double DEFAULT_GB = 24;

    /** The file in Studio's home that holds what Settings saved. */
    static final String FILE = "settings.json";

    /** The key of the budget in {@link #FILE}, in GB. */
    static final String KEY = "budgetGb";

    /** Who chose the budget in force. */
    enum Source {
        PROPERTY("property"), ENVIRONMENT("environment"), SETTINGS("settings"), DEFAULT("default");

        final String key;

        Source(String key) { this.key = key; }
    }

    private final Path file;
    private final long budgetBytes;
    private final Source source;

    /**
     * @param file        where Settings saves, or null where there is nowhere to (a test's server): saving is refused
     * @param budgetBytes the pool's budget, as it started with it
     * @param source      who chose it
     */
    MemorySetting(Path file, long budgetBytes, Source source) {
        this.file = file;
        this.budgetBytes = budgetBytes;
        this.source = source;
    }

    /** The budget a number of GB is, refusing one that isn't above 0 and finite, as the start setting does. */
    static long bytes(double gb) {
        if (!(gb > 0) || Double.isInfinite(gb)) throw new IllegalArgumentException("budgetGb is a number of GB above 0");
        return (long) (gb * (1L << 30));
    }

    /**
     * The budget saved in {@code file}, in GB, or null for none; a file that can't be read, or a budget that isn't a
     * number of GB above 0, is warned about on {@code err} and is none.
     */
    static Double saved(Path file, PrintStream err) {
        if (file == null || !Files.exists(file)) return null;
        try {
            Object gb = Json.object(Files.readString(file)).get(KEY);
            if (gb == null) return null;
            if (gb instanceof Number n) {
                bytes(n.doubleValue());
                return n.doubleValue();
            }
            err.println("[fornax-studio] WARN: " + file + "'s " + KEY + " isn't a number; using the default budget");
        } catch (IOException | RuntimeException e) {
            err.println("[fornax-studio] WARN: " + file + " can't be read, so its budget is passed over: " + e.getMessage());
        }
        return null;
    }

    /** The budget in force, in bytes. */
    long budgetBytes() { return budgetBytes; }

    /**
     * {@code budgetBytes} (in force), {@code source} (who chose it: property, environment, settings or default),
     * {@code savedGb} (what Settings saved, applied at the next start where the property or environment doesn't set
     * one; null for none) and {@code defaultGb}.
     */
    Map<String, Object> status(PrintStream err) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("budgetBytes", budgetBytes);
        out.put("source", source.key);
        out.put("savedGb", saved(file, err));
        out.put("defaultGb", DEFAULT_GB);
        return out;
    }

    /**
     * Saves {@code gb} for the next start, or clears it (null), keeping anything else the file holds; written whole
     * to a file beside it and moved over it, so a reader never sees half of one.
     *
     * @throws IllegalArgumentException for a budget that isn't a number of GB above 0
     * @throws IllegalStateException    where there is nowhere to save
     */
    void save(Double gb) throws IOException {
        if (gb != null) bytes(gb);
        if (file == null) throw new IllegalStateException("this server has nowhere to save settings");
        // One save at a time: each reads the file, and all write the same part file before moving it over.
        synchronized (SAVES) { write(gb); }
    }

    private static final Object SAVES = new Object();

    private void write(Double gb) throws IOException {
        Map<String, Object> all = new LinkedHashMap<>();
        if (Files.exists(file)) {
            try { all.putAll(Json.object(Files.readString(file))); }
            catch (RuntimeException e) { /* a file that can't be read is replaced, as saved() passes it over */ }
        }
        if (gb == null) all.remove(KEY);
        else all.put(KEY, gb);
        Files.createDirectories(file.getParent());
        Path part = file.resolveSibling(FILE + ".part");
        Files.writeString(part, Json.write(all));
        Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
