package org.fornax4j.internal;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * What the catalogue says of its models before they are downloaded: each set's memory figure, and each file's size,
 * as {@code website/src/data/catalog.json} has them. {@code ./gradlew syncCatalog} writes them into
 * {@code catalogue-figures.tsv} beside this class from that file, which a test keeps current; nothing is asked of the
 * Hub at run time. The memory figure is the largest peak {@code catalogue-benchmarks.json} measured for the set (the
 * process's resident set plus the GPU memory it took, at up to {@link #CONTEXT} tokens for a language model), else
 * 1.2 times its download.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because they are several modules.
 * Don't build on it: it may change or go in any release.
 */
public final class CatalogueFigures {
    private CatalogueFigures() {}

    /**
     * The context, in tokens over all of a model's slots, that a language model's memory figure is taken to cover: the
     * longer of the catalogue benchmarks' chat runs, one slot of 10,240 tokens.
     */
    public static final int CONTEXT = 10_240;

    /**
     * A set's memory figure.
     *
     * @param bytes    what it takes to run, in bytes
     * @param measured whether it was measured, rather than estimated from the download
     */
    public record Memory(long bytes, boolean measured) {}

    private record File(String repo, String commit, String path) {}

    private static final String RESOURCE = "catalogue-figures.tsv";
    private static final Map<String, Memory> MEMORY = new HashMap<>();
    private static final Map<File, Long> FILES = new HashMap<>();

    static {
        try (InputStream in = CatalogueFigures.class.getResourceAsStream(RESOURCE)) {
            if (in != null) read(new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)));
        } catch (IOException e) { throw new UncheckedIOException(RESOURCE + ": " + e.getMessage(), e); }
    }

    private static void read(BufferedReader in) throws IOException {
        for (String line; (line = in.readLine()) != null; ) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] f = line.split("\t", -1);
            switch (f[0]) {
                case "memory" -> MEMORY.put(f[1], new Memory(Long.parseLong(f[2]), f[3].equals("measured")));
                case "file" -> FILES.put(new File(f[1], f[2], f[3]), Long.parseLong(f[4]));
                default -> throw new IllegalStateException(RESOURCE + ": a line of no known kind: " + line);
            }
        }
    }

    /** The catalogue's memory figure for the set with this id; empty for an id the catalogue has no figure for. */
    public static Optional<Memory> memory(String id) { return Optional.ofNullable(MEMORY.get(id)); }

    /** The size of the file {@code path} of {@code repo} at {@code commit}, as the Hub gave it; empty where not known. */
    public static OptionalLong bytes(String repo, String commit, String path) {
        Long n = FILES.get(new File(repo, commit, path));
        return n == null ? OptionalLong.empty() : OptionalLong.of(n);
    }
}
