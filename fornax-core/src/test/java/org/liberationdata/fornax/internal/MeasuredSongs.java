package org.liberationdata.fornax.internal;

import org.liberationdata.fornax.Json;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.ToLongBiFunction;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The catalogue's song sets as the repository records them, for the song engines' memory tests: each set's file
 * bytes from the website's {@code catalog.json} (which {@code CatalogPageTest} keeps in step with {@link ModelCatalog}
 * and the Hub), and its measured peaks from {@code catalogue-benchmarks.json}. Nothing is downloaded or loaded.
 */
public final class MeasuredSongs {
    private MeasuredSongs() {}

    /** The website's data, from a module's directory, where its tests run. */
    static final Path DATA = Path.of("../website/src/data");
    static final double GIB = 1L << 30;

    /**
     * One measured run: the song's length, and its peak, in bytes, by the memory the pool's budget is for. That is
     * the rise in GPU memory ({@code peakGpuGiB}) where it was measured: on the Strix Halo it is the unified memory
     * the weights and the engine's buffers take. The process's resident set ({@code peakRssGiB}) is mostly the
     * weights' files mapped while they are copied to the GPU (acestep.cpp and yue2.cpp map each file, copy its
     * tensors and unmap it), page cache the weights already account for, so adding it would count them twice. On
     * macOS, where the GPU's figure isn't measured, the resident set is the memory figure ({@code macos-peak-rss}).
     */
    public record Run(String profile, String backend, String metric, long peakBytes, double audioSeconds) {
        /** The song's length as the server asks for it: whole seconds. */
        public int seconds() { return (int) Math.ceil(audioSeconds); }
    }

    /** A catalogue song set with its files' bytes and its measured runs. */
    public record Measured(String id, long fileBytes, List<Run> runs) {
        /** Its largest peak. */
        public long peakBytes() { return runs.stream().mapToLong(Run::peakBytes).max().orElseThrow(); }
    }

    /** Every catalogue song set of this engine ({@link ModelSet#engine}) that catalogue-benchmarks.json measured. */
    public static List<Measured> of(String engine) throws IOException {
        Map<?, ?> catalog = (Map<?, ?>) Json.parse(Files.readString(DATA.resolve("catalog.json")));
        Map<?, ?> measured = (Map<?, ?>) Json.get(Json.parse(Files.readString(DATA.resolve("catalogue-benchmarks.json"))), "models");
        List<Measured> out = new ArrayList<>();
        for (ModelSet set : ModelCatalog.all()) {
            if (set.kind() != ModelSet.Kind.SONG || !set.engine().equals(engine) || !(measured.get(set.id()) instanceof Map<?, ?> m)) continue;
            List<Run> runs = new ArrayList<>();
            for (var profile : ((Map<?, ?>) m.get("results")).entrySet())
                for (var backend : ((Map<?, ?>) profile.getValue()).entrySet()) {
                    Map<?, ?> r = (Map<?, ?>) backend.getValue();
                    boolean gpu = r.get("peakGpuGiB") instanceof Number;
                    double gib = ((Number) r.get(gpu ? "peakGpuGiB" : "peakRssGiB")).doubleValue();
                    double seconds = ((Number) Json.get(r, "audio", "audioSeconds")).doubleValue();
                    runs.add(new Run((String) profile.getKey(), (String) backend.getKey(), gpu ? "peakGpuGiB" : "peakRssGiB",
                            Math.round(gib * GIB), seconds));
                }
            out.add(new Measured(set.id(), fileBytes(catalog, set.id()), runs));
        }
        return out;
    }

    /**
     * Checks this engine's sets against what was measured: every catalogue set of it was; each one's size (its files and
     * {@code working} for the song a run measured) is at least every peak measured for it, and at most {@code margin}
     * times the largest; and its size as its provider sizes it ({@code largest}, for the longest song,
     * {@link Songs#MAX_SECONDS}, and lyrics), is at least that. Prints each figure, so a change's effect on them can be
     * read off the test's output.
     *
     * @param working a set's working memory by its id and the song's seconds, for what the runs asked for
     * @param largest a set's working memory by its id, as its provider sizes it
     */
    public static void check(String engine, double margin, ToLongBiFunction<String, Integer> working,
                             ToLongFunction<String> largest) throws IOException {
        List<Measured> sets = of(engine);
        assertEquals(ModelCatalog.all().stream().filter(s -> s.kind() == ModelSet.Kind.SONG && s.engine().equals(engine))
                .map(ModelSet::id).collect(Collectors.toSet()), sets.stream().map(Measured::id).collect(Collectors.toSet()),
                "every catalogue " + engine + " set measured");
        for (Measured m : sets) {
            int longest = 0;
            for (Run run : m.runs()) {
                long size = m.fileBytes() + working.applyAsLong(m.id(), run.seconds());
                System.out.printf(Locale.ROOT, "%s %s/%s: files %.2f GiB, %s %.2f GiB, size %.2f GiB (%.3f)%n", m.id(),
                        run.profile(), run.backend(), m.fileBytes() / GIB, run.metric(), run.peakBytes() / GIB, size / GIB,
                        (double) size / run.peakBytes());
                assertTrue(size >= run.peakBytes(), m.id() + " on " + run.backend() + ": " + size / GIB + " GiB under its peak");
                longest = Math.max(longest, run.seconds());
            }
            long size = m.fileBytes() + working.applyAsLong(m.id(), longest);
            assertTrue(size <= margin * m.peakBytes(), m.id() + ": " + size / GIB + " GiB, over " + margin + " times its peak");
            long served = m.fileBytes() + largest.applyAsLong(m.id());
            System.out.printf(Locale.ROOT, "%s: %.2f GiB as the provider sizes it%n", m.id(), served / GIB);
            assertTrue(served >= size, m.id());
        }
    }

    private static long fileBytes(Map<?, ?> catalog, String id) {
        for (Object o : (List<?>) catalog.get("models")) {
            Map<?, ?> m = (Map<?, ?>) o;
            if (!id.equals(m.get("id"))) continue;
            long bytes = 0;
            for (Object f : (List<?>) m.get("files")) bytes += ((Number) ((Map<?, ?>) f).get("bytes")).longValue();
            return bytes;
        }
        throw new IllegalStateException(id + " isn't in catalog.json");
    }
}
