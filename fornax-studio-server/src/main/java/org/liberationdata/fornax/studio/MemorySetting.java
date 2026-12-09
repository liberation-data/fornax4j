package org.liberationdata.fornax.studio;

import org.liberationdata.fornax.Budget;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The model budget chosen in Studio's Settings (fornax4j#638), kept in Studio's home as {@code settings.json}'s
 * {@code budgetGb}, and the budget in force. The pool takes its budget once, at start, so a budget saved applies at the
 * next start; one set by the property or environment ({@code fornax.studio.budget} / {@code FORNAX_STUDIO_BUDGET_GB})
 * wins over it, and the status says so, so Settings can say why a saved one isn't in force. With none saved, the budget
 * is the machine's ({@link Budget#of}: Settings' "Automatic"), and the status says that figure and how it was arrived at.
 *
 * <p>A saved file that can't be read, or whose budget isn't a number of GB above 0, is warned about and passed over,
 * never refused: the start goes on with the machine's budget, as Settings can save a good one again.
 */
final class MemorySetting {

    /** The file in Studio's home that holds what Settings saved. */
    static final String FILE = "settings.json";

    /** The key of the budget in {@link #FILE}, in GB. */
    static final String KEY = "budgetGb";

    /** Who chose the budget in force: a person (property, environment, Settings), or the machine's figure. */
    enum Source {
        PROPERTY("property"), ENVIRONMENT("environment"), SETTINGS("settings"),
        /** Worked out from the machine ({@link Budget.Source#MACHINE}). */
        MACHINE("machine"),
        /** The machine's memory couldn't be read: Fornax's default ({@link Budget.Source#DEFAULT}). */
        DEFAULT("default");

        final String key;

        Source(String key) { this.key = key; }

        /** Who chose a budget no person set: the machine, or the default where it can't be read. */
        static Source of(Budget automatic) { return automatic.source() == Budget.Source.DEFAULT ? DEFAULT : MACHINE; }
    }

    private final Path file;
    private final Budget budget;
    private final Source source;
    private final Budget automatic;

    /**
     * @param file      where Settings saves, or null where there is nowhere to (a test's server): saving is refused
     * @param budget    the pool's budget, as it started with it
     * @param source    who chose it
     * @param automatic the machine's budget, which a start with none set takes
     */
    MemorySetting(Path file, Budget budget, Source source, Budget automatic) {
        this.file = file;
        this.budget = budget;
        this.source = source;
        this.automatic = automatic;
    }

    /** The budget a number of GB is, refusing one that isn't above 0 and finite, as the start setting does. */
    static long bytes(double gb) {
        long bytes = (long) (gb * (1L << 30));
        // a budget too small to be a byte truncates to 0, which no pool takes: refused here, never at the next start
        if (!(gb > 0) || Double.isInfinite(gb) || bytes <= 0)
            throw new IllegalArgumentException("budgetGb is a number of GB above 0");
        return bytes;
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
            err.println("[fornax-studio] WARN: " + file + "'s " + KEY + " isn't a number, so it is passed over");
        } catch (IOException | RuntimeException e) {
            err.println("[fornax-studio] WARN: " + file + " can't be read, so its budget is passed over: " + e.getMessage());
        }
        return null;
    }

    /** The budget in force. */
    Budget budget() { return budget; }

    /**
     * {@code budgetBytes} (in force), {@code source} (who chose it: property, environment, settings, machine or
     * default), {@code savedGb} (what Settings saved, applied at the next start where the property or environment
     * doesn't set one; null for none) and {@code automatic}, the machine's budget a start with none set takes
     * ({@code bytes}, {@code source} and {@code reason}, as health says a budget).
     */
    Map<String, Object> status(PrintStream err) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("budgetBytes", budget.bytes());
        out.put("source", source.key);
        out.put("savedGb", saved(file, err));
        out.put("automatic", automatic.json());
        return out;
    }

    /**
     * Saves {@code gb} for the next start, or clears it (null), keeping anything else the file holds ({@link #update}).
     *
     * @throws IllegalArgumentException for a budget that isn't a number of GB above 0
     * @throws IllegalStateException    where there is nowhere to save
     */
    void save(Double gb) throws IOException {
        if (gb != null) bytes(gb);
        update(file, all -> {
            if (gb == null) all.remove(KEY);
            else all.put(KEY, gb);
        });
    }

    private static final Object SAVES = new Object();

    /**
     * What {@code file} holds, to show: empty when there is no file, or one that can't be read or parsed, as
     * {@link #saved} passes it over.
     */
    static Map<String, Object> read(Path file) {
        try { return readToChange(file); }
        catch (IOException e) { return new LinkedHashMap<>(); }
    }

    /**
     * What {@code file} holds, as a map to change: empty when there is no file, or one that isn't JSON (passed over, as
     * {@link #saved} passes it over), which the change then replaces.
     *
     * @throws IOException for a file that is there but can't be read (its permissions, a disk's error): taken for an
     *                     empty one, the change would be saved over everything else it holds, every note and the budget
     */
    private static Map<String, Object> readToChange(Path file) throws IOException {
        Map<String, Object> all = new LinkedHashMap<>();
        if (file == null || !Files.exists(file)) return all;
        String text;
        try { text = Files.readString(file); }
        catch (IOException e) {
            throw new IOException(file + " can't be read, so it isn't saved over, which would lose what else it holds: " + e, e);
        }
        try { all.putAll(Json.object(text)); }
        catch (RuntimeException e) { /* not JSON: replaced, as saved() passes it over */ }
        return all;
    }

    /**
     * Changes what {@code file} holds and saves it whole ({@link #writeWhole}), keeping every key {@code change} doesn't
     * touch: the budget, the notes on models ({@link ModelAbout}) and anything a later Studio adds share the one file.
     * One change at a time: each reads the file, and all write the same part file before moving it over.
     *
     * @throws IOException           for a file that is there but can't be read, which is left as it is ({@link #readToChange})
     * @throws IllegalStateException where there is nowhere to save ({@code file} null: a test's server)
     */
    static void update(Path file, Consumer<Map<String, Object>> change) throws IOException {
        if (file == null) throw new IllegalStateException("this server has nowhere to save settings");
        synchronized (SAVES) {
            Map<String, Object> all = readToChange(file);
            change.accept(all);
            writeWhole(file, all);
        }
    }

    /**
     * Writes {@code json} to {@code file} whole, to a part file beside it moved over it, so a reader never sees half of
     * one. One write at a time, whoever writes: writers of one file share its part file, and {@link ModelCards} locks
     * only itself, so two on one home would otherwise interleave in it.
     */
    static void writeWhole(Path file, Object json) throws IOException {
        synchronized (SAVES) {
            Files.createDirectories(file.getParent());
            Path part = file.resolveSibling(file.getFileName() + ".part");
            Files.writeString(part, Json.write(json));
            Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
    }
}
