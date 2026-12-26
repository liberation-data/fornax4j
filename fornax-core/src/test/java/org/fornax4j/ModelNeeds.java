package org.fornax4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * What the models a test declares ({@link Models}) need, by the catalogue's figures in
 * {@code website/src/data/catalog.json} (which CatalogPage writes from {@code ModelCatalog} and the measured peaks in
 * {@code catalogue-benchmarks.json}): a set's measured peak, else its estimate. A Hub file outside the catalogue needs
 * {@link #ESTIMATE_FACTOR} times the files of its repo the test declares, sized by the catalogue or the Hugging Face
 * cache; a file in neither is of unknown size. A test needs the most any one of them needs, not their sum.
 */
public final class ModelNeeds {
    /** As {@code CatalogPage.ESTIMATE_FACTOR}: what a model the catalogue hasn't measured is taken to need, times its files. */
    public static final double ESTIMATE_FACTOR = 1.2;

    /** One file of the Hub: a repo and a path in it. */
    public record File(String repo, String path) {
        @Override public String toString() { return repo + "/" + path; }
    }

    /** A catalogue set: its names, what it needs and why, and its files with their sizes and revisions. */
    public record Model(String id, List<String> names, long bytes, String note, Map<File, Long> sizes, Map<File, String> revisions) {
        boolean isNamed(String s) { return names.stream().anyMatch(n -> n.equalsIgnoreCase(s)); }

        /** Its largest file, the one that holds most of its weights: a test that declares it uses the set. */
        File largest() { return sizes.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow().getKey(); }
    }

    /**
     * What a test needs: {@code bytes}, unless nothing it declares is of known size ({@link #known} false); why, in
     * words; and whether a file it declares is of unknown size, so that it needs at least that. {@code sets} and
     * {@code files} are what it declared, for the downloads.
     */
    public record Need(long bytes, boolean known, boolean atLeast, String why, List<Model> sets, List<File> files) {
        static final Need NONE = new Need(0, true, false, "loads no model", List.of(), List.of());
    }

    private final List<Model> sets;
    /** The size of a file in the Hugging Face cache, if it is there. */
    private final BiFunction<String, String, OptionalLong> cached;

    ModelNeeds(List<Model> sets, BiFunction<String, String, OptionalLong> cached) {
        this.sets = List.copyOf(sets);
        this.cached = cached;
    }

    /** The catalogue in {@code catalogJson}, with sizes of other files from the cache by {@code cached}. */
    public static ModelNeeds read(Path catalogJson, BiFunction<String, String, OptionalLong> cached) throws IOException {
        return parse(Files.readString(catalogJson), cached);
    }

    @SuppressWarnings("unchecked")
    static ModelNeeds parse(String json, BiFunction<String, String, OptionalLong> cached) {
        List<Model> sets = new ArrayList<>();
        for (Object o : (List<Object>) Json.get(Json.parse(json), "models")) {
            Map<String, Object> m = (Map<String, Object>) o;
            List<String> names = new ArrayList<>();
            names.add((String) m.get("id"));
            names.addAll((List<String>) m.getOrDefault("aliases", List.of()));
            Map<File, Long> sizes = new LinkedHashMap<>();
            Map<File, String> revisions = new LinkedHashMap<>();
            for (Object f : (List<Object>) m.get("files")) {
                var file = new File((String) Json.get(f, "repo"), (String) Json.get(f, "file"));
                sizes.put(file, ((Number) Json.get(f, "bytes")).longValue());
                revisions.put(file, (String) Json.get(f, "revision"));
            }
            sets.add(new Model((String) m.get("id"), List.copyOf(names), ((Number) Json.get(m, "memory", "bytes")).longValue(),
                    (String) Json.get(m, "memory", "note"), sizes, revisions));
        }
        return new ModelNeeds(sets, cached);
    }

    /** The Hub file an entry names, {@code org/repo/path}, if it names one rather than a catalogue set. */
    static Optional<File> file(String entry) {
        int slash = entry.indexOf('/'), second = slash < 0 ? -1 : entry.indexOf('/', slash + 1);
        if (second < 0 || second == entry.length() - 1) return Optional.empty();
        return Optional.of(new File(entry.substring(0, second), entry.substring(second + 1)));
    }

    /** What's wrong with an entry, if anything: a name the catalogue hasn't got. */
    Optional<String> problem(String entry) {
        if (file(entry).isPresent() || named(entry).isPresent()) return Optional.empty();
        return Optional.of("\"" + entry + "\" is no catalogue id or alias, nor an org/repo/path Hub file");
    }

    /** The set with this id or alias. */
    Optional<Model> named(String name) { return sets.stream().filter(m -> m.isNamed(name)).findFirst(); }

    /** A file's size: the catalogue's, else its copy's in the cache. */
    OptionalLong size(File f) {
        var c = sets.stream().filter(m -> m.sizes().containsKey(f)).mapToLong(m -> m.sizes().get(f)).findFirst();
        return c.isPresent() ? c : cached.apply(f.repo(), f.path());
    }

    /** What a test that declares these entries needs. */
    public Need need(Set<String> entries) {
        if (entries.isEmpty()) return Need.NONE;
        Set<Model> used = new LinkedHashSet<>();
        List<File> files = new ArrayList<>();
        for (String e : entries) {
            var f = file(e);
            if (f.isEmpty()) {
                used.add(named(e).orElseThrow(() -> new IllegalArgumentException("@Models: " + problem(e).orElseThrow())));
                continue;
            }
            var set = sets.stream().filter(m -> m.largest().equals(f.get())).findFirst();
            if (set.isPresent()) used.add(set.get()); else files.add(f.get());
        }
        // the other files, by repo: one repo's files are loaded together (a model and its mmproj)
        Map<String, Long> byRepo = new LinkedHashMap<>();
        List<File> unknown = new ArrayList<>();
        for (File f : files) {
            var s = size(f);
            if (s.isPresent()) byRepo.merge(f.repo(), s.getAsLong(), Long::sum); else unknown.add(f);
        }
        var repo = byRepo.entrySet().stream().max(Map.Entry.comparingByValue()).orElse(null);
        Model largest = used.stream().max(Comparator.comparingLong(Model::bytes)).orElse(null);
        if (largest == null && repo == null) return new Need(0, false, true, "files of unknown size: " + unknown, List.of(), files);
        long estimate = repo == null ? 0 : Math.round(repo.getValue() * ESTIMATE_FACTOR);
        long bytes;
        String why;
        if (largest != null && largest.bytes() >= estimate) {
            bytes = largest.bytes();
            why = largest.id() + " (" + largest.note() + ")";
        } else {
            bytes = estimate;
            why = ESTIMATE_FACTOR + " × its files of " + repo.getKey() + " (" + gb(repo.getValue()) + "), not a catalogue model";
        }
        if (!unknown.isEmpty()) why += "; files of unknown size: " + unknown;
        return new Need(bytes, true, !unknown.isEmpty(), why, List.copyOf(used), List.copyOf(files));
    }

    /**
     * The files to download for a test that needs {@code need}, with their revisions where the catalogue pins them
     * ({@code null} otherwise): every file of each set it declares, and each other file.
     */
    public Map<File, String> downloads(Need need) {
        Map<File, String> out = new LinkedHashMap<>();
        for (Model m : need.sets()) out.putAll(m.revisions());
        for (File f : need.files()) {
            out.putIfAbsent(f, sets.stream().filter(m -> m.revisions().containsKey(f)).map(m -> m.revisions().get(f)).findFirst().orElse(null));
        }
        return out;
    }

    static String gb(long bytes) { return String.format(Locale.ROOT, "%.1f GB", bytes / (double) (1L << 30)); }
}
