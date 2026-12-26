package org.fornax4j.testmemory;

import org.fornax4j.Json;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * What the catalogue says each model needs, read from {@code website/src/data/catalog.json} (which CatalogPage writes from
 * {@code ModelCatalog} and the measured peaks in {@code catalogue-benchmarks.json}), and what a test that references
 * some models and files needs by it.
 *
 * <p>A test uses a catalogue set when it names it (its id or an alias), or references its largest file, the one that
 * holds most of its weights (a shared VAE or text encoder doesn't count). It needs the most any set it uses needs, or
 * for files that are no set's it uses, {@link #ESTIMATE_FACTOR} times those of one repo (the most of any repo),
 * whichever is more: the estimate the catalogue gives a model it hasn't measured. Needs aren't added up, as a test's
 * models are mostly loaded one after another. A file's size is the catalogue's, else that of its copy in the Hugging
 * Face cache; a file in neither is of unknown size.
 */
public final class Catalogue {
    /** As {@code CatalogPage.ESTIMATE_FACTOR}: what a model the catalogue hasn't measured is taken to need, times its files. */
    public static final double ESTIMATE_FACTOR = 1.2;

    /** One file of the Hub: a repo and a path in it. */
    public record File(String repo, String path) {
        @Override public String toString() { return repo + ":" + path; }
    }

    /** A catalogue set: its names, what it needs and why, and its files with their sizes and revisions. */
    public record Model(String id, List<String> names, long bytes, String note, Map<File, Long> sizes, Map<File, String> revisions) {
        boolean isNamed(String s) { return names.stream().anyMatch(n -> n.equalsIgnoreCase(s)); }

        /** Its largest file: the one that holds most of its weights, which a test that loads it references. */
        File largest() { return sizes.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow().getKey(); }
    }

    /**
     * What a test needs: {@code bytes}, unless nothing it references is known ({@link #known} false); the sets and files
     * that make it up, in words; and whether some file it references is of unknown size, so it needs at least that.
     */
    public record Need(long bytes, boolean known, boolean atLeast, String why, List<String> sets, List<File> files) {
        static Need unknown(List<File> files) {
            return new Need(0, false, true, files.isEmpty() ? "no catalogue model or model file referenced"
                    : "files of unknown size: " + files, List.of(), files);
        }
    }

    private final List<Model> sets;
    /** The size of a file in the Hugging Face cache, if it is there. */
    private final BiFunction<String, String, OptionalLong> cached;

    Catalogue(List<Model> sets, BiFunction<String, String, OptionalLong> cached) {
        this.sets = List.copyOf(sets);
        this.cached = cached;
    }

    /** The catalogue in {@code catalogJson}, with sizes of other files from the cache by {@code cached}. */
    public static Catalogue read(Path catalogJson, BiFunction<String, String, OptionalLong> cached) throws IOException {
        return parse(Files.readString(catalogJson), cached);
    }

    @SuppressWarnings("unchecked")
    static Catalogue parse(String json, BiFunction<String, String, OptionalLong> cached) {
        List<Model> sets = new ArrayList<>();
        for (Object o : (List<Object>) Json.get(Json.parse(json), "models")) {
            Map<String, Object> m = (Map<String, Object>) o;
            List<String> names = new ArrayList<>();
            names.add((String) m.get("id"));
            names.addAll((List<String>) m.getOrDefault("aliases", List.of()));
            Map<File, Long> sizes = new java.util.LinkedHashMap<>();
            Map<File, String> revisions = new java.util.LinkedHashMap<>();
            for (Object f : (List<Object>) m.get("files")) {
                var file = new File((String) Json.get(f, "repo"), (String) Json.get(f, "file"));
                sizes.put(file, ((Number) Json.get(f, "bytes")).longValue());
                revisions.put(file, (String) Json.get(f, "revision"));
            }
            sets.add(new Model((String) m.get("id"), List.copyOf(names), ((Number) Json.get(m, "memory", "bytes")).longValue(),
                    (String) Json.get(m, "memory", "note"), sizes, revisions));
        }
        return new Catalogue(sets, cached);
    }

    /** Whether {@code s} is a repo the catalogue has a file in. */
    boolean isRepo(String s) { return sets.stream().anyMatch(m -> m.sizes().keySet().stream().anyMatch(f -> f.repo().equals(s))); }

    /** The catalogue's size of a file, if a set has it. */
    OptionalLong catalogueSize(File f) {
        return sets.stream().filter(m -> m.sizes().containsKey(f)).mapToLong(m -> m.sizes().get(f)).findFirst();
    }

    /** The catalogue's revision of a file, if a set has it. */
    Optional<String> revision(File f) {
        return sets.stream().filter(m -> m.revisions().containsKey(f)).map(m -> m.revisions().get(f)).findFirst();
    }

    /** A file's size: the catalogue's, else its copy's in the cache. */
    OptionalLong size(File f) {
        var c = catalogueSize(f);
        return c.isPresent() ? c : cached.apply(f.repo(), f.path());
    }

    /** The set with this id or alias. */
    Optional<Model> named(String name) { return sets.stream().filter(m -> m.isNamed(name)).findFirst(); }

    /** What a test that references these strings (a set's names among them) and files needs. */
    public Need need(Set<String> strings, Set<File> files) {
        Set<Model> used = new LinkedHashSet<>();
        for (Model m : sets) if (strings.stream().anyMatch(m::isNamed) || files.contains(m.largest())) used.add(m);
        // the files no set it uses has, by repo: one repo's files are loaded together (a model and its mmproj), another's
        // may be another model, loaded after it
        Map<String, Long> byRepo = new java.util.LinkedHashMap<>();
        List<File> unknown = new ArrayList<>();
        for (File f : files) {
            if (used.stream().anyMatch(m -> m.sizes().containsKey(f))) continue;
            var s = size(f);
            if (s.isPresent()) byRepo.merge(f.repo(), s.getAsLong(), Long::sum); else unknown.add(f);
        }
        var repo = byRepo.entrySet().stream().max(Map.Entry.comparingByValue()).orElse(null);
        Model largest = used.stream().max(java.util.Comparator.comparingLong(Model::bytes)).orElse(null);
        if (largest == null && repo == null) return Need.unknown(unknown);
        long estimate = repo == null ? 0 : Math.round(repo.getValue() * ESTIMATE_FACTOR);
        String why;
        long bytes;
        if (largest != null && largest.bytes() >= estimate) {
            bytes = largest.bytes();
            why = largest.id() + " (" + largest.note() + ")";
        } else {
            bytes = estimate;
            why = ESTIMATE_FACTOR + " × its files of " + repo.getKey() + " (" + gb(repo.getValue()) + "), not a catalogue model";
        }
        if (!unknown.isEmpty()) why += "; files of unknown size: " + unknown;
        return new Need(bytes, true, !unknown.isEmpty(), why, used.stream().map(Model::id).toList(), List.copyOf(files));
    }

    /**
     * The files to download for a test that needs {@code need}, with their revisions where the catalogue pins them
     * ({@code null} otherwise): every file of each set it uses, and every other file it references.
     */
    public Map<File, String> downloads(Need need) {
        Map<File, String> out = new java.util.LinkedHashMap<>();
        for (String id : need.sets()) named(id).ifPresent(m -> out.putAll(m.revisions()));
        for (File f : need.files()) out.putIfAbsent(f, revision(f).orElse(null));
        return out;
    }

    static String gb(long bytes) { return String.format(Locale.ROOT, "%.1f GB", bytes / (double) (1L << 30)); }
}
